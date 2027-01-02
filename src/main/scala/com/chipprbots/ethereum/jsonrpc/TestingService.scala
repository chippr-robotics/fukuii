package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.util.ByteString

import cats.effect.IO

import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal

import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.consensus.engine.BlobsBundleData
import com.chipprbots.ethereum.consensus.engine.BlobsBundleFault
import com.chipprbots.ethereum.consensus.engine.BuiltBlock
import com.chipprbots.ethereum.consensus.engine.EngineApiService
import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.engine.ForkChoiceState
import com.chipprbots.ethereum.consensus.engine.PayloadAttributes
import com.chipprbots.ethereum.consensus.validators.std.StdBlockValidator
import com.chipprbots.ethereum.db.storage.pathstate.StateBusy
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.ledger.BlockExecutionError
import com.chipprbots.ethereum.transactions.BlobSidecar
import com.chipprbots.ethereum.transactions.TxAdmission
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.vm.EvmThreads

/** The execution-apis `testing_*` namespace.
  *
  * Two methods, both block producers, differing only in where the block goes:
  *   - `testing_buildBlockV1` builds on an ARBITRARY parent and returns the payload. Read-only: no block is stored, the
  *     canonical head does not move.
  *   - `testing_commitBlockV1` builds on the CURRENT canonical head, stores the block, advances the head, emits the
  *     new-head chain event, and returns the new head hash.
  *
  * Spec: execution-apis `src/testing/testing_buildBlockV1.yaml` and `src/testing/testing_commitBlockV1.yaml`.
  *
  * Testing-only surface. The spec says it SHOULD be disabled by default, and it is: `testing` is not in
  * `network.rpc.apis` in any shipped config, so an operator has to opt in explicitly.
  *
  * Both methods go through [[EngineApiService.buildBlockOnParent]], the same builder `engine_forkchoiceUpdated` uses,
  * so a block committed here is bit-identical to the one the CL-driven path would have produced for the same
  * attributes.
  */
object TestingService:

  final case class BuildBlockRequest(
      parentBlockHash: ByteString,
      payloadAttributes: PayloadAttributes,
      // None encodes JSON `null` — "MAY build from the local mempool". Some(Nil) is an explicit
      // empty block. The distinction is load-bearing and must survive decoding.
      transactions: Option[Seq[ByteString]],
      extraData: Option[ByteString]
  )

  final case class BuildBlockResponse(
      block: Block,
      receipts: Seq[Receipt],
      // None => pre-Prague, the `executionRequests` field must be absent from the response entirely.
      executionRequests: Option[Seq[ByteString]],
      blobsBundle: BlobsBundleData,
      // EIP-7928: the canonical RLP of the access list the build produced. Some for an Amsterdam block, None before.
      blockAccessList: Option[ByteString] = None
  )

  final case class CommitBlockRequest(
      payloadAttributes: PayloadAttributes,
      transactions: Option[Seq[ByteString]],
      extraData: Option[ByteString]
  )

  final case class CommitBlockResponse(blockHash: ByteString)

  /** How a block that was built is committed on the unified state layout: by the import that adopts a block in the
    * batch that writes its state (the one a chain file is imported by), on the weight of its parent. `Left` says why
    * the block was refused; nothing is written then, and the head does not move.
    */
  def importInPlace(
      blockchainReader: BlockchainReader,
      blockExecution: com.chipprbots.ethereum.ledger.BlockExecution
  )(using BlockchainConfig): Block => Either[String, Unit] = block =>
    blockchainReader.getChainWeightByHash(block.header.parentHash) match
      case None =>
        val parent = org.bouncycastle.util.encoders.Hex.toHexString(block.header.parentHash.value.toArray)
        Left(s"the weight of its parent 0x$parent is not known")
      case Some(parentWeight) =>
        blockExecution.executeAndValidateBlocks(List(block), parentWeight, adoptEachBlock = true) match
          // no verdict on the block: thrown as the state fault it is, as it was before it was a way for a batch to end
          case (_, Some(BlockExecutionError.StateFaulted(fault))) => throw fault
          case (_, Some(error))                                   => Left(error.describe)
          case (Nil, None)                                        => Left("the import took no block")
          case (_, None)                                          => Right(())

class TestingService(
    engineApiService: EngineApiService,
    blockchainReader: BlockchainReader,
    blockchainWriter: BlockchainWriter,
    forkChoiceManager: ForkChoiceManager,
    blockTopic: Option[ActorRef[Topic.Command[NewBlockImported]]],
    gasLimitTarget: BigInt,
    // On the unified state layout a build writes no state, so a block that was built is committed by importing it:
    // executed again and written with its state in one batch ([[TestingService.importInPlace]]). `None` with the
    // in-development guard off, where the build's own writes to the hash store are the block's state.
    importInPlace: Option[Block => Either[String, Unit]] = None,
    // spec 023 S5b-4 (beacon W2): the store and the head's move are made under the fence's barrier, and refused with
    // -32021 when the fence came up after the request passed the controller's gate
    fence: com.chipprbots.ethereum.utils.FenceState = com.chipprbots.ethereum.utils.FenceState.Never
)(implicit blockchainConfig: BlockchainConfig)
    extends Logger:

  import TestingService.*

  private val MaxExtraData: Int = com.chipprbots.ethereum.consensus.validators.BlockHeaderValidator.MaxExtraDataSize

  /** testing_buildBlockV1 — build on the given parent and return the payload. MUST NOT touch the canonical chain. */
  def buildBlock(req: BuildBlockRequest): ServiceResponse[BuildBlockResponse] =
    blockchainReader.getBlockByHash(BlockHash(req.parentBlockHash)) match
      case None =>
        IO.pure(
          Left(
            JsonRpcError.InvalidParams(
              s"unknown parent block ${hex(req.parentBlockHash)}"
            )
          )
        )
      case Some(parent) =>
        buildOn(parent, req.payloadAttributes, req.transactions, req.extraData).map(_.map { case (built, bundle) =>
          val requests =
            if blockchainConfig.isPragueTimestamp(built.block.header.unixTimestamp) then Some(built.executionRequests)
            else None
          BuildBlockResponse(built.block, built.receipts, requests, bundle, built.blockAccessList.map(_.toBytes))
        })

  /** testing_commitBlockV1 — build on the canonical head, insert, and advance the head.
    *
    * A request that is refused leaves the head where it was: the block is only stored after `buildBlockOnParent` has
    * returned Right, and the head only moves after the store succeeds. One failure is past that point (B-1214): on the
    * unified state layout the import makes the block the head, and the fork choice asked next can still refuse or
    * throw. The method then answers the error with the head on the block, says so, and the pool and the events follow
    * the head ([[followTheHead]]).
    */
  def commitBlock(req: CommitBlockRequest): ServiceResponse[CommitBlockResponse] =
    blockchainReader.getBestBlock match
      case None =>
        IO.pure(Left(JsonRpcError.LogicError("no canonical head block")))
      // A commit inserts the block, so the header rule on extraData applies (go-ethereum inserts through the chain's
      // verification, consensus/beacon: "extra-data longer than 32 bytes (%d)"). Refused before anything is built: on the hash layout the block was
      // stored and made the head with no rule applied; on the unified layout import refused it after the build (B-1193)
      case Some(_) if req.extraData.exists(_.length > MaxExtraData) =>
        IO.pure(
          Left(
            JsonRpcError.LogicError(
              s"extra-data longer than $MaxExtraData bytes (${req.extraData.fold(0)(_.length)})"
            )
          )
        )
      case Some(head) =>
        buildOn(head, req.payloadAttributes, req.transactions, req.extraData).map(_.flatMap { case (built, _) =>
          val block = built.block
          val hash = block.header.hash

          // EIP-7934, from Osaka. The build does not size a list a caller handed in (it must include every
          // transaction given, and go-ethereum's returns the block too), so the commit does, as go-ethereum's insert
          // does (core/block_validator.go, ErrBlockOversized). Without it the unified layout's import refused the
          // block and the answer blamed this node; the hash layout committed it (B-1211).
          StdBlockValidator
            .validateBlockRLPSize(block)
            .left
            .map {
              case StdBlockValidator.BlockRLPSizeError(size, cap) =>
                JsonRpcError.LogicError(s"block RLP-encoded size exceeds maximum: $size > $cap")
              case other => JsonRpcError.LogicError(other.toString)
            }
            .flatMap { _ =>
              // The pool and the events follow the head as the write left it, whether the fork choice took the block,
              // refused it or threw (B-1214): on the unified layout the import has made the block the head before
              // the fork choice is asked, and a pool left on the head before it would re-queue its transactions.
              // The fork choice's lock first, then the fence's (the head's, the chain's): the order every fork choice
              // takes them in. Asked inside the fence's alone, the fork choice was two locks taken backwards (B-1225).
              val written =
                try
                  forkChoiceManager.exclusively {
                    FencedChainWrite(fence, s"testing_commitBlockV1 of block ${block.header.number}")(
                      storeAndFollow(block, hash, built)
                    )
                  }
                catch
                  case NonFatal(thrown) =>
                    // the write's own failure is the one reported; one from the bookkeeping rides on it
                    try followTheHead(block)
                    catch case NonFatal(also) => thrown.addSuppressed(also)
                    throw thrown
              followTheHead(block)
              written
            }
            .map { _ =>
              log.info(
                "testing_commitBlockV1: committed block {} (number={}, txs={})",
                hex(hash.value),
                block.header.number,
                block.body.transactionList.size
              )
              CommitBlockResponse(hash.value)
            }
        })

  /** testing_commitBlockV1's writes: the block stored (or imported, on the unified layout), then the head moved onto
    * it. Under the fence's barrier ([[FencedChainWrite]]).
    */
  private def storeAndFollow(block: Block, hash: BlockHash, built: BuiltBlock): Either[JsonRpcError, Unit] =
    val stored: Either[JsonRpcError, Unit] = importInPlace match
      case Some(importBlock) =>
        // The unified state layout: the block, its receipts, its access list, the head and its state are one
        // batch, written by the import that executes it. A block the builder made and import refuses is a
        // difference between the two, which is this node's fault and never the caller's.
        // Refused, with nothing written, because another thread's adoption holds the head (B-294): no fault
        // of this node and no difference between builder and import. Answered as a state to ask for again
        // (B-462); any other state fault is thrown, and answered by the controllers' backstop
        try
          importBlock(block).left.map { refused =>
            log.error(
              "testing_commitBlockV1: the block that was built ({}, number={}) was refused by import: {}",
              hex(hash.value),
              block.header.number,
              refused
            )
            JsonRpcError.LogicError(s"the block that was built was refused by import: $refused")
          }
        catch
          case busy: StateBusy =>
            log.warn(
              "[STATE-BUSY] testing_commitBlockV1: the block that was built was not committed: {}",
              busy.getMessage
            )
            Left(JsonRpcError.HeadBusy)
      case None =>
        // The block and its receipts are stored, then the head is promoted, as engine_newPayload and
        // engine_forkchoiceUpdated do for a canonical-extending payload. The world state is already persisted:
        // buildBlockOnParent ran executeForProposer, which writes it straight through to the hash store. Its
        // code it does not write (B-230): that goes in the ONE batch that stores the block, its receipts and,
        // on an Amsterdam block, the access list the header commits to (EIP-7928; engine_getPayloadBodies*V2
        // and eth/71 serve it), so a kill leaves all of them or none (B-466).
        val records = blockchainWriter.storeBlock(block).and(blockchainWriter.storeReceipts(hash, built.receipts))
        val withList =
          built.blockAccessList.fold(records)(bal => records.and(blockchainWriter.storeBlockAccessList(hash, bal)))
        engineApiService.builtCodeWrite(built).fold(withList)(_.and(withList)).commit()
        Right(())
    stored.flatMap { _ =>
      forkChoiceManager.applyForkChoiceState(
        ForkChoiceState(
          headBlockHash = hash.value,
          // no safe or finalized block: this namespace has no beacon chain behind it. A finalized block
          // names what a move of the head must not reverse on the unified layout (spec 018 C4d part 1), and
          // naming each committed head would refuse every later rewind (beacon).
          safeBlockHash = ForkChoiceManager.ZeroHash,
          finalizedBlockHash = ForkChoiceManager.ZeroHash
        )
      ) match
        // The method's success is a head that was set. A refusal here was only logged, and the hash was answered
        // (B-1214). It is this node's fault, not the caller's: -32603, which the namespace lists for it.
        case Left(err) =>
          log.error(
            "testing_commitBlockV1: block {} (number={}) was stored, but the fork choice did not follow it: {}",
            hex(hash.value),
            block.header.number,
            err.describe
          )
          // Whether the block is the head tells the caller what a retry builds on: the import of the unified layout
          // has made it the head, the hash layout's store has not.
          val isHead = blockchainReader.getBestBlock.exists(_.header.hash == hash)
          Left(
            JsonRpcError(
              -32603,
              s"block ${hex(hash.value)} (number ${block.header.number}) was stored, but the fork choice did not " +
                s"follow it (${if isHead then "it is the head" else "it is not the head"}): ${err.describe}",
              None
            )
          )
        case Right(()) => Right(())
    }

  /** After the write of `block`, whatever it did: the pool and the chain events follow the head as it is now.
    *
    * The pool is reset onto the block when it is the head, as engine_forkchoiceUpdated resets it (B-253, B-498): the
    * committed transactions leave it, so the next build does not re-queue them (they would fail with
    * NONCE_MISMATCH_TOO_LOW), and the head is recorded as the pool's in the node's one record of it (B-515). A bare
    * removal left that record on the head before, and the next fork choice or import reset the pool from there, taking
    * back the transactions of the blocks committed here.
    *
    * "emit the same chain events it would for any new head": BlockImporter publishes NewBlockImported on the same
    * topic; eth_subscribe newHeads/logs read it from there. Published here only for a block the import committed in
    * place, when it is on the canonical chain at or below the head, and as the head only when it is. On the hash
    * layout's arm the fork choice is what makes the block canonical, and it tells the topic itself (the node's
    * `onNewCanonical`): a publish here was a second one, and a subscriber saw the block twice (B-1224). A fork choice
    * that finds the head already there, as after the import in place, tells nothing.
    *
    * A write that was refused before anything was stored (the fence, a block import refuses) leaves neither true.
    */
  private def followTheHead(block: Block): Unit =
    val hash = block.header.hash
    val head = blockchainReader.getBestBlock.map(_.header)
    if head.exists(_.hash == hash) then engineApiService.resetThePoolOnto(hash.value)
    val canonical = head.exists(_.number.value >= block.header.number.value) &&
      blockchainReader.getBlockHeaderByNumber(block.header.number.value).exists(_.hash == hash)
    if importInPlace.isDefined && canonical then
      blockTopic.foreach(_ ! Topic.Publish(NewBlockImported(block, head = head.exists(_.hash == hash))))

  /** Shared body of both methods: resolve the transaction list, then build. */
  private def buildOn(
      parent: Block,
      attrs: PayloadAttributes,
      rawTransactions: Option[Seq[ByteString]],
      extraData: Option[ByteString]
  ): IO[Either[JsonRpcError, (BuiltBlock, BlobsBundleData)]] =
    // go-ethereum's miner refuses a forced timestamp that is not after the parent's (miner/worker.go prepareWork:
    // "invalid timestamp, parent %d given %d"), and so the testing namespace answers -32000. Without this a build
    // returned a block no node accepts, and a commit on the hash layout made it the head (B-1193).
    if Timestamp(attrs.timestamp) <= parent.header.unixTimestamp then
      IO.pure(
        Left(
          JsonRpcError.LogicError(
            s"invalid timestamp, parent ${parent.header.unixTimestamp} given ${Timestamp(attrs.timestamp)}"
          )
        )
      )
    else
      attributesForTheFork(attrs) match
        case Left(refused) => IO.pure(Left(refused))
        case Right(fitted) => buildAfter(parent, fitted, rawTransactions, extraData)

  /** The attributes as the fork at their timestamp has them, or why they cannot be built from (B-1210). The methods
    * take one structure on every fork, so what a fork does not have, or must have, is settled here, as go-ethereum's
    * miner settles it (miner/worker.go `generateWork` and `prepareWork`; each refusal is a plain error there, -32000):
    *
    *   - withdrawals before Shanghai, the empty list too: refused, "unexpected withdrawals before shanghai". They were
    *     copied into the body and credited, and a commit on the hash layout made that block the head;
    *   - withdrawals absent from Shanghai on: the empty list, as there. The body carried none, which import refuses, so
    *     a commit go-ethereum makes failed here;
    *   - a beacon root absent from Cancun on: refused, "header is missing beaconRoot". go-ethereum refuses that on
    *     insert and returns the block from a build; this node's Cancun header cannot leave the field out (it carried 32
    *     zero bytes, and the EIP-4788 call was made with them), so the build is refused too.
    *
    * A beacon root before Cancun and a slot number before Amsterdam are ignored, as there; a slot number absent from
    * Amsterdam on is refused by the builder ("no slot number set post-amsterdam").
    */
  private def attributesForTheFork(attrs: PayloadAttributes): Either[JsonRpcError, PayloadAttributes] =
    val timestamp = Timestamp(attrs.timestamp)
    val shanghai = blockchainConfig.isShanghaiTimestamp(timestamp)
    if !shanghai && attrs.withdrawals.isDefined then
      Left(JsonRpcError.LogicError("unexpected withdrawals before shanghai"))
    else if blockchainConfig.isCancunTimestamp(timestamp) && attrs.parentBeaconBlockRoot.isEmpty then
      Left(JsonRpcError.LogicError("header is missing beaconRoot"))
    else if shanghai && attrs.withdrawals.isEmpty then Right(attrs.copy(withdrawals = Some(Nil)))
    else Right(attrs)

  private def buildAfter(
      parent: Block,
      attrs: PayloadAttributes,
      rawTransactions: Option[Seq[ByteString]],
      extraData: Option[ByteString]
  ): IO[Either[JsonRpcError, (BuiltBlock, BlobsBundleData)]] =
    // the build executes a block: on an EVM thread, as the Engine API's builds run (B-916, B-1057)
    resolveTransactions(parent.header, attrs, rawTransactions).flatMap(resolved =>
      EvmThreads.blocking(resolved.flatMap { case (txs, bundleOf) =>
        // go-ethereum's miner converges the gas limit toward --miner.gaslimit via core.CalcGasLimit.
        // The execution-apis fixtures are generated against it (hive's rpc-compat sets
        // HIVE_TARGET_GAS_LIMIT=60000000 explicitly "so all clients build the same next-block gas
        // limit"), so a proposer that simply inherits the parent's gas limit produces a different
        // block hash on every fixture. The engine path moves toward the same ceiling (enginePayloadGasLimit).
        //
        // From Amsterdam, PayloadAttributesV4's `targetGasLimit`, when given, replaces that configured target, exactly
        // as go-ethereum's miner does (`prepareWork`, which the testing API reaches with `TargetGasLimit` from the
        // attributes) and as engine_forkchoiceUpdatedV4 does here (enginePayloadGasLimit). The Amsterdam rpc-compat
        // vectors name 200,000,000 — the parent's own limit — so building toward the configured 60,000,000 instead would
        // change the gas limit, and with it every hash, of each built block.
        val target =
          attrs.targetGasLimit
            .filter(_ => blockchainConfig.isAmsterdamTimestamp(Timestamp(attrs.timestamp)))
            // core.CalcGasLimit raises a desired limit below the minimum first, as enginePayloadGasLimit does.
            .map(_.max(com.chipprbots.ethereum.consensus.validators.BlockHeaderValidator.MinGasLimit))
            .getOrElse(gasLimitTarget)
        val gasLimit = engineApiService.proposerGasLimit(
          parent.header,
          parent.header.number.value + 1,
          Timestamp(attrs.timestamp),
          Some(target)
        )
        engineApiService
          .buildBlockOnParent(
            parent,
            attrs,
            txs,
            // "If `extraData` is provided, the client MUST set the `extraData` field of the
            // resulting payload to this value." Absent/null -> empty, matching go-ethereum's
            // testing namespace, NOT the miner's configured header-extra-data.
            extraData.getOrElse(ByteString.empty),
            gasLimit,
            strict = true
          )
          .left
          .map { err =>
            // -32000 (not -32603): go-ethereum reports an unapplicable transaction as a generic
            // server error, and the execution-apis fixtures record that code. hive's rpc-compat
            // redacts `message` before comparing but NOT `code`, so the code has to match.
            JsonRpcError.LogicError(err)
          }
          .flatMap { built =>
            // Every sidecar handed in passed decodeTransactions' full check, and the pool's were taken before the build,
            // so a bundle that cannot be built is this node's fault (-32603), not the caller's (B-754).
            try Right((built, bundleOf(built.block.body.transactionList)))
            catch case fault: BlobsBundleFault => Left(bundleFailed(fault))
          }
      })
    )

  /** `null` -> mempool; `[]` -> empty block; non-empty -> exactly these, in order, no mempool txs. With the
    * transactions, how the blobs bundle of the block built from them is made.
    *
    * From the mempool, a blob tx whose share of the bundle cannot be given for its own sidecar's sake is left out with
    * its sender's later transactions, and the pool is told to drop it, as the Engine API build does (B-903, B-915).
    * Before, one such pooled tx made every call answer -32603. That is the only leniency here: the block is still built
    * strictly, so a pooled tx that fails execution refuses the whole call with -32000, where go-ethereum's
    * `fillTransactions` skips its sender and builds the rest (B-918). And unlike `fillTransactions`, the blamed tx is
    * removed from the pool although testing_buildBlockV1 commits nothing, as the Engine API build removes it. A share
    * that faults for no tx's sake (c-kzg without its trusted setup) still answers -32603 ([[bundleFailed]]). A list the
    * caller hands in is built exactly or refused, as go-ethereum's `overrideTxs` are (miner/worker.go `generateWork`).
    */
  private def resolveTransactions(
      parent: BlockHeader,
      attrs: PayloadAttributes,
      rawTransactions: Option[Seq[ByteString]]
  ): IO[Either[JsonRpcError, (Seq[SignedTransaction], Seq[SignedTransaction] => BlobsBundleData)]] =
    rawTransactions match
      case None =>
        engineApiService
          .selectBundleableMempoolTransactions(parent, Timestamp(attrs.timestamp), attrs.withdrawals)
          .map((txs, parts) => Right((txs, built => engineApiService.blobsBundleOf(built, parts))))
          // a fault no tx explains is thrown by the selection, before the build: the same answer as after it
          .recover { case fault: BlobsBundleFault => Left(bundleFailed(fault)) }
      case Some(raws) =>
        IO.pure(
          decodeTransactions(raws, Timestamp(attrs.timestamp))
            .flatMap((txs, sidecars) => withinTheBlobLimit(txs, Timestamp(attrs.timestamp)).map(_ => (txs, sidecars)))
            .map((txs, sidecars) => (txs, built => engineApiService.blobsBundleFor(built, sidecars)))
        )

  /** The block's blob limit, on a list a caller handed in (B-1211): only the pool's selection counted the blobs, so a
    * list of transactions each within its own limit built a block over the block's, and the hash layout's commit stored
    * it. go-ethereum's miner refuses such a list with this text (miner/worker.go `commitBlobTransaction`), counting the
    * blobs of each type-3 transaction's sidecar. Here the count is import's: the versioned hashes of every transaction
    * that has them, so an EIP-8141 frame transaction (type 6, which that go-ethereum does not have) and one handed in
    * without its sidecar are counted too. From Cancun: before it there is no limit to compare with, and a blob
    * transaction is refused as one.
    */
  private def withinTheBlobLimit(txs: Seq[SignedTransaction], timestamp: Timestamp): Either[JsonRpcError, Unit] =
    if !blockchainConfig.isCancunTimestamp(timestamp) then Right(())
    else
      val blobGas = BigInt(txs.map(stx => Transaction.blobVersionedHashes(stx.tx).size).sum) * BlobGasUtils.GAS_PER_BLOB
      if blobGas > BlobGasUtils.maxBlobGasPerBlock(timestamp, blockchainConfig) then
        Left(JsonRpcError.LogicError("max data blobs reached"))
      else Right(())

  /** A blobs bundle that could not be built: this node's fault (-32603), said at ERROR. */
  private def bundleFailed(fault: BlobsBundleFault): JsonRpcError =
    log.error("testing_*: the blobs bundle of the block that was built failed: {}", fault.getMessage)
    JsonRpcError(-32603, s"the blobs bundle could not be built: ${fault.getMessage}", None)

  /** The transactions a caller handed in, and the sidecar each network-wrapped blob tx brought. A sidecar goes into the
    * block's blobs bundle only after [[sidecarRefusal]]'s full check, for type 3 and a blob-carrying EIP-8141 frame tx
    * alike: it is the caller's, and nothing else checks it (B-754).
    */
  private def decodeTransactions(
      raws: Seq[ByteString],
      timestamp: Timestamp
  ): Either[JsonRpcError, (Seq[SignedTransaction], Map[ByteString, ByteString])] =
    import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
    val decoded = raws.zipWithIndex.map { case (raw, idx) =>
      Try(raw.toArray.toSignedTransactionWithSidecar) match
        case Success((stx, sidecar)) =>
          if SignedTransaction.getSender(stx).isEmpty then
            Left(JsonRpcError.InvalidParams(s"transaction at index $idx has an unrecoverable sender"))
          else Right((stx, sidecar))
        case Failure(e) =>
          Left(JsonRpcError.InvalidParams(s"transaction at index $idx is not decodable: ${e.getMessage}"))
    }
    decoded.collectFirst { case Left(err) => err } match
      case Some(err) => Left(err)
      case None =>
        val ok = decoded.collect { case Right(v) => v }
        // Only network-wrapped blob txs (0x03 || rlp([tx, blobs, commitments, proofs])) carry a
        // sidecar. A blob tx supplied in its canonical form has none, and its blobsBundle will be
        // empty — there is nothing to reconstruct it from. That is a property of the input, not a
        // bug here; callers that need the bundle must send the wrapped form.
        val refused = ok.iterator.zipWithIndex.collectFirst(Function.unlift { case ((stx, form), idx) =>
          form.flatMap(sidecarRefusal(stx, _, idx, timestamp))
        })
        refused match
          case Some(err) => Left(err)
          case None =>
            val sidecars = ok.collect { case (stx, Some(raw)) => stx.hash.value -> ByteString(raw) }.toMap
            Right((ok.map(_._1), sidecars))

  /** Why the sidecar `form` the caller wrapped transaction `idx` in cannot go into a block at `timestamp`:
    * [[TxAdmission.sidecarRejection]], every proof verified, under the payload's per-transaction blob cap. -32602, as
    * for any transaction the caller got wrong; -32603 when this node cannot run the KZG verifier.
    */
  private def sidecarRefusal(
      stx: SignedTransaction,
      form: Array[Byte],
      idx: Int,
      timestamp: Timestamp
  ): Option[JsonRpcError] =
    BlobSidecar.fromNetworkForm(form) match
      case Left(problem) =>
        Some(JsonRpcError.InvalidParams(s"transaction at index $idx: its blob sidecar does not decode: $problem"))
      case Right(sidecar) =>
        TxAdmission
          .sidecarRejection(
            Transaction.blobVersionedHashes(stx.tx).map(_.value),
            sidecar,
            BlobGasUtils.maxBlobsPerTx(timestamp, blockchainConfig)
          )
          .map {
            case unavailable: TxAdmission.Rejection.KzgUnavailable =>
              JsonRpcError(-32603, s"the blob sidecar could not be checked: ${unavailable.message}", None)
            case rejection =>
              JsonRpcError.InvalidParams(
                s"transaction at index $idx: its blob sidecar is refused: ${rejection.message}"
              )
          }

  private def hex(bs: ByteString): String = "0x" + bs.map("%02x".format(_)).mkString
