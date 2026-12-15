package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO

import scala.annotation.unused
import scala.concurrent.duration.FiniteDuration
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.mining.Mining
import com.chipprbots.ethereum.crypto.KzgCellProofs
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage
import com.chipprbots.ethereum.db.storage.pathstate.StateFault
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Blockchain
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps.*
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.transactions.BlobSidecar
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.PendingTransaction
import com.chipprbots.ethereum.transactions.TransactionPicker
import com.chipprbots.ethereum.transactions.TxAdmission
import com.chipprbots.ethereum.transactions.TxIngressMetrics
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.FenceState
import com.chipprbots.ethereum.utils.Logger

object EthTxService:
  case class GetTransactionByHashRequest(txHash: ByteString) // rename to match request
  case class GetTransactionByHashResponse(txResponse: Option[TransactionResponse])
  case class GetTransactionByBlockHashAndIndexRequest(blockHash: ByteString, transactionIndex: BigInt)
  case class GetTransactionByBlockHashAndIndexResponse(transactionResponse: Option[TransactionResponse])
  case class GetTransactionByBlockNumberAndIndexRequest(block: BlockParam, transactionIndex: BigInt)
  case class GetTransactionByBlockNumberAndIndexResponse(transactionResponse: Option[TransactionResponse])
  case class GetGasPriceRequest()
  case class GetGasPriceResponse(price: BigInt)
  case class SendRawTransactionRequest(data: ByteString)
  case class SendRawTransactionResponse(transactionHash: ByteString)
  case class EthPendingTransactionsRequest()
  case class EthPendingTransactionsResponse(pendingTransactions: Seq[PendingTransaction])

  /** `eth_pendingTransactions`' answer: the pool's transactions sent by one of the node's own accounts, as transaction
    * objects (go-ethereum `TransactionAPI.PendingTransactions`).
    */
  case class OwnPendingTransactionsResponse(transactions: Seq[TransactionResponse])
  case class GetTransactionReceiptRequest(txHash: ByteString)
  case class GetTransactionReceiptResponse(txResponse: Option[TransactionReceiptResponse])
  case class RawTransactionResponse(transactionResponse: Option[SignedTransaction])

  /** A local transaction that passed [[EthTxService.admitLocal]]: its sender, the sender's account at `head` and the
    * head it was checked against, which the pool's own rules read; for a frame transaction whose prefix was simulated,
    * the prefix's dependency set, which the pool keeps (its EIP-8151 signers among them, spec 033 T007 P7).
    */
  case class LocalAdmission(
      sender: Address,
      account: Account,
      head: BlockHeader,
      frameDependencies: Option[com.chipprbots.ethereum.ledger.FramePrefixSimulator.Dependencies] = None
  )

  /** go-ethereum `TxPool.PoolNonce` over `pooled`: `stateNonce` advanced over `sender`'s pooled transactions with
    * consecutive nonces from it ([[TxAdmission.executableRun]]).
    */
  def nextPoolNonce(pooled: Seq[PendingTransaction], sender: Address, stateNonce: BigInt): BigInt =
    val senderTxs = pooled.collect { case pt if pt.stx.senderAddress == sender => pt.stx.tx.tx }
    stateNonce + TxAdmission.executableRun(senderTxs, stateNonce).size

class EthTxService(
    val blockchain: Blockchain,
    val blockchainReader: BlockchainReader,
    val mining: Mining,
    val pendingTransactionsManager: ActorRef[PendingTransactionsManager.Command],
    val getTransactionFromPoolTimeout: FiniteDuration,
    transactionMappingStorage: TransactionMappingStorage,
    val scheduler: Scheduler,
    val rpcTxSubmission: RpcTxSubmission = RpcTxSubmission.Default,
    // NodeBuilder passes the node's one oracle (shared with EthBlocksService); tests get their own
    gasPriceOracleOpt: Option[GasPriceOracle] = None,
    private val _forkChoiceManagerOpt: Option[ForkChoiceManager] = None,
    // where "pending" comes from (B-624): NodeBuilder passes the node's one source
    val pendingSource: PendingSource = PendingSource.Unavailable,
    // the code store, for the rule on the sender's code at admission (TxAdmission.senderCodeRejection, B-859).
    // NodeBuilder passes the node's; a service built without it reads no code, so it refuses no sender for its code
    codeByHash: CodeHash => Option[ByteString] = _ => None,
    // the simulation of an EIP-8141 validation prefix that runs code (spec 033 T007 P5). NodeBuilder passes the node's;
    // a service built without it refuses such a frame transaction
    framePrefixSimulator: Option[FramePrefixSimulator] = None,
    // spec 023 S5b-4 (T066): while the node is fenced, every local submission answers -32021 "ingest is fenced"
    fence: FenceState = FenceState.Never,
    // B-901: whether a blob-carrying EIP-8141 frame transaction is taken with its sidecar
    // (txPool.local-blob-frame-transactions). NodeBuilder passes the node's; a service built without it refuses one
    localBlobFrames: Boolean = false
)(implicit val blockchainConfig: BlockchainConfig)
    extends TransactionPicker
    with ResolveBlock
    with Logger:

  // "safe" and "finalized" are the consensus client's, as in EthBlocksService (B-489)
  final override def forkChoiceManagerOpt: Option[ForkChoiceManager] = _forkChoiceManagerOpt
  import EthTxService.*
  // blockchainConfig is taken as an implicit constructor parameter so callers (NodeBuilder) supply the chain's config
  // explicitly rather than every service reading the global Config.blockchains.blockchainConfig singleton; a test that
  // builds the service for another chain then gets that chain's EIP-155 sender recovery.

  /** Implements the eth_getRawTransactionByHash - fetch raw transaction data of a transaction with the given hash.
    *
    * The tx requested will be fetched from the pending tx pool or from the already executed txs (depending on the tx
    * state)
    *
    * @param req
    *   with the tx requested (by it's hash)
    * @return
    *   the raw transaction hask or None if the client doesn't have the tx
    */
  def getRawTransactionByHash(req: GetTransactionByHashRequest): ServiceResponse[RawTransactionResponse] =
    getTransactionDataByHash(req.txHash).map(asRawTransactionResponse)

  /** eth_getRawTransactionByBlockHashAndIndex returns raw transaction data of a transaction with the block hash and
    * index of which it was mined
    *
    * @return
    *   the tx requested or None if the client doesn't have the block or if there's no tx in the that index
    */
  def getRawTransactionByBlockHashAndIndex(
      req: GetTransactionByBlockHashAndIndexRequest
  ): ServiceResponse[RawTransactionResponse] =
    getTransactionByBlockHashAndIndex(req.blockHash, req.transactionIndex)
      .map(_.map(td => RawTransactionResponse(td.map(_.stx))))

  private def asRawTransactionResponse(txResponse: Option[TransactionData]): Right[Nothing, RawTransactionResponse] =
    Right(RawTransactionResponse(txResponse.map(_.stx)))

  /** Implements the eth_getTransactionByHash method that fetches a requested tx. The tx requested will be fetched from
    * the pending tx pool or from the already executed txs (depending on the tx state)
    *
    * @param req
    *   with the tx requested (by it's hash)
    * @return
    *   the tx requested or None if the client doesn't have the tx
    */
  def getTransactionByHash(req: GetTransactionByHashRequest): ServiceResponse[GetTransactionByHashResponse] =
    val eventualMaybeData = getTransactionDataByHash(req.txHash)
    eventualMaybeData.map(txResponse => Right(GetTransactionByHashResponse(txResponse.map(TransactionResponse(_)))))

  /** Chain first, then the pool, as go-ethereum's `GetTransaction` then `GetPoolTransaction` do (internal/ethapi
    * GetTransactionByHash). The chain answer needs the lookup's block to be canonical at its number
    * ([[CanonicalTxLookup]]): a stale lookup left by a reorg falls through to the pool, and to null if the pool lacks
    * it.
    */
  private def getTransactionDataByHash(txHash: ByteString): IO[Option[TransactionData]] =
    IO(CanonicalTxLookup(transactionMappingStorage, blockchainReader, txHash)).flatMap {
      case Some(CanonicalTxLookup.Found(Block(header, body), txIndex)) =>
        IO.pure(Some(TransactionData(body.transactionList(txIndex), Some(header), Some(txIndex))))
      case None =>
        getTransactionsFromPool.map {
          _.pendingTransactions.map(_.stx.tx).find(_.hash.value == txHash).map(TransactionData(_))
        }
    }

  def getTransactionReceipt(req: GetTransactionReceiptRequest): ServiceResponse[GetTransactionReceiptResponse] =
    IO {
      val result: Option[TransactionReceiptResponse] = for
        CanonicalTxLookup.Found(Block(header, body), txIndex) <- CanonicalTxLookup(
          transactionMappingStorage,
          blockchainReader,
          req.txHash
        )
        blockHash = header.hash.value
        // Only surface receipts for CANONICAL transactions. Under engine-API, a block
        // may be stored (with receipts + tx-location mapping) immediately after newPayload
        // but not promoted to canonical until a subsequent forkchoiceUpdated — hive's
        // 'Transaction Re-Org' test expects eth_getTransactionReceipt to return nil
        // in that window. Require BOTH (a) the block lives at its number in the canonical
        // index, AND (b) its number is <= the client's best-block pointer (i.e. FCU has
        // advanced past it). (a) alone is true right after newPayload's storeBlock but
        // (b) flips only when the subsequent FCU updates saveBestKnownBlocks.
        bestNum = blockchainReader.getBestBlockNumber if header.number.value <= bestNum
        stx <- body.transactionList.lift(txIndex)
        receipts <- blockchainReader.getReceiptsByHash(BlockHash(blockHash))
        receipt: Receipt <- receipts.lift(txIndex)
        // another possibility would be to throw an exception and fail hard, as if we cannot calculate sender for transaction
        // included in blockchain it means that something is terribly wrong
        sender <- SignedTransaction.getSender(stx)
      yield

        val gasUsed =
          if txIndex == 0 then receipt.cumulativeGasUsed
          else receipt.cumulativeGasUsed - receipts(txIndex - 1).cumulativeGasUsed

        // Compute cumulative log index from prior receipts in the block
        val baseLogIndex = receipts.take(txIndex).map(_.logs.size).sum

        TransactionReceiptResponse(
          receipt = receipt,
          stx = stx,
          signedTransactionSender = sender,
          transactionIndex = txIndex,
          blockHeader = header,
          gasUsedByTransaction = gasUsed,
          baseLogIndex = baseLogIndex
        )

      Right(GetTransactionReceiptResponse(result))
    }

  /** eth_getTransactionByBlockHashAndIndex that returns information about a transaction by block hash and transaction
    * index position.
    *
    * @return
    *   the tx requested or None if the client doesn't have the block or if there's no tx in the that index
    */
  def getTransactionByBlockHashAndIndex(
      req: GetTransactionByBlockHashAndIndexRequest
  ): ServiceResponse[GetTransactionByBlockHashAndIndexResponse] =
    getTransactionByBlockHashAndIndex(req.blockHash, req.transactionIndex)
      .map(_.map(td => GetTransactionByBlockHashAndIndexResponse(td.map(TransactionResponse(_)))))

  /** 4444 for a block below the history cutoff (spec 018 C9 d7; the raw variant too, a listed departure, Cd-C2). */
  private def getTransactionByBlockHashAndIndex(
      blockHash: ByteString,
      transactionIndex: BigInt
  ): IO[Either[JsonRpcError, Option[TransactionData]]] =
    IO {
      cutoffFirstByHash(blockHash).map { _ =>
        for
          blockWithTx <- blockchainReader.getBlockByHash(BlockHash(blockHash))
          blockTxs = blockWithTx.body.transactionList if transactionIndex >= 0 && transactionIndex < blockTxs.size
          transaction <- blockTxs.lift(transactionIndex.toInt)
        yield TransactionData(transaction, Some(blockWithTx.header), Some(transactionIndex.toInt))
      }
    }

  /** The gas price oracle behind eth_gasPrice, eth_maxPriorityFeePerGas and the send/sign/fill fee defaults. Lazy so a
    * mocked service (constructed with null arguments) does not build one.
    */
  lazy val gasPriceOracle: GasPriceOracle =
    gasPriceOracleOpt.getOrElse(new GasPriceOracle(blockchainReader, GasPriceOracle.defaultConfig))

  /** go-ethereum `EthereumAPI.GasPrice`: the oracle's tip plus the head's base fee, or the tip alone when the head has
    * no base fee (ETC/Mordor before ETC Fork 1, ETH before London), where it is the legacy gas price suggestion.
    */
  private[jsonrpc] def suggestGasPrice(): BigInt = gasPriceOracle.suggestGasPrice()

  def getGetGasPrice(@unused req: GetGasPriceRequest): ServiceResponse[GetGasPriceResponse] =
    IO(Right(GetGasPriceResponse(suggestGasPrice())))

  def sendRawTransaction(req: SendRawTransactionRequest): ServiceResponse[SendRawTransactionResponse] =
    // spec 023 T066: refused before it is decoded, as a forwarded one from a replica is (data-model §6)
    if fence.isFenced then IO.pure(Left(refusedWhileFenced("eth_sendRawTransaction")))
    else
      // spec 023 SC-006: the ingest's admission time, decoding to the pool's answer (`txpool.admission.duration`)
      IO(System.nanoTime()).flatMap { start =>
        sendRawTransactionUnfenced(req).flatTap { answer =>
          IO(TxIngressMetrics.admissionTook(System.nanoTime() - start, accepted = answer.isRight))
        }
      }

  /** -32021 "ingest is fenced" (spec 023 data-model §6). Said at debug: a client retrying through a long fence would
    * flood the log, and the fence itself is said where it is raised.
    */
  /** -32021 where the node is fenced, for a submission that signs before it reaches [[admitLocal]]
    * (`eth_sendTransaction`, `personal_sendTransaction`, `personal_signAndSendTransaction`): checked at their entry, so
    * that the fence answers before a passphrase or argument error does (S5b-4 review, conduit W3).
    */
  private[jsonrpc] def fencedRefusal(method: String): Option[JsonRpcError] =
    Option.when(fence.isFenced)(refusedWhileFenced(method))

  private def refusedWhileFenced(method: String): JsonRpcError =
    log.debug(s"$method refused: the node is fenced")
    JsonRpcError.IngestFenced

  private def sendRawTransactionUnfenced(req: SendRawTransactionRequest): ServiceResponse[SendRawTransactionResponse] =
    import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*

    // The sidecar of a network-form blob tx is parsed with the tx: a wrapper whose parts are not byte-string lists is
    // as undecodable as a malformed tx.
    Try {
      val (stx, rawBytesOpt) = req.data.toArray.toSignedTransactionWithSidecar
      val sidecar =
        rawBytesOpt.map(raw => BlobSidecar.fromNetworkForm(raw).fold(e => throw new RuntimeException(e), identity))
      (stx, rawBytesOpt, sidecar)
    } match
      case Success((signedTransaction, rawBytesOpt, sidecar)) =>
        IO(sidecarForHead(signedTransaction, rawBytesOpt.map(ByteString(_)), sidecar)).flatMap {
          case Left(error) => IO.pure(Left(error))
          case Right((networkForm, headSidecar)) =>
            IO(admitLocal(signedTransaction, headSidecar)).flatMap {
              case Left(error) => IO.pure(Left(error))
              case Right(admission) =>
                submitToPool(pendingTransactionsManager, signedTransaction, admission, networkForm)
                  .map(_.map(SendRawTransactionResponse.apply))
            }
        }
      case Failure(e) =>
        // Keep the wire response exactly as before (-32600), but do NOT swallow the cause:
        // a raw-tx decode failure previously surfaced as a bare "not a valid Request object",
        // which is indistinguishable from a malformed JSON envelope and cost real debugging
        // time on the EIP-7594 blob wrapper. The decoder's message is the only signal here.
        log.debug(s"eth_sendRawTransaction could not decode the supplied raw transaction: ${e.getMessage}", e)
        IO.pure(Left(JsonRpcError.InvalidRequest))

  /** go-ethereum `SendRawTransaction` (internal/ethapi/api.go:1738-1756): once Osaka is active at the head, a blob
    * transaction sent with a version-0 sidecar (one blob proof per blob) has it converted to version 1 (cell proofs
    * computed from the blobs, `BlobTxSidecar.ToV1`) before submission; the pool then verifies the computed proofs
    * against the commitments. Returns the network form and sidecar to submit.
    */
  private def sidecarForHead(
      stx: SignedTransaction,
      networkForm: Option[ByteString],
      sidecar: Option[BlobSidecar]
  ): Either[JsonRpcError, (Option[ByteString], Option[BlobSidecar])] =
    sidecar match
      case Some(sc)
          if sc.version == BlobSidecar.Version0 &&
            blockchainReader.getBestBlockHeader.exists(h => blockchainConfig.isOsakaTimestamp(h.unixTimestamp)) =>
        try
          val cellProofs =
            sc.blobs.flatMap(b => KzgCellProofs.computeCellsAndKzgProofs(b.toArray)._2.map(ByteString(_)))
          val converted = BlobSidecar(BlobSidecar.Version1, sc.blobs, sc.commitments, cellProofs)
          val wrapper =
            BlobTxSidecar(BlobTxSidecar.Version1, sc.blobs.toList, sc.commitments.toList, cellProofs.toList)
          Right((Some(wrapper.networkEncoding(stx)), Some(converted)))
        catch
          case e @ (_: Exception | _: LinkageError) =>
            Left(
              JsonRpcError.LogicError(
                s"blob sidecar conversion failed: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}"
              )
            )
      case _ => Right((networkForm, sidecar))

  /** Admission of a locally submitted transaction, in go-ethereum's `SubmitTransaction` order (api.go:1640-1651):
    *
    *   1. the RPC layer ([[RpcTxSubmission.submissionRejection]]): the transaction-fee cap, then replay protection
    *      unless unprotected transactions are allowed;
    *   1. the pool's rules against the chain head, the rules a peer's transaction meets and go-ethereum's
    *      `txpool.ValidateTransaction` applies (type active at the head, chain ID, intrinsic gas and floor, initcode
    *      size, gas caps, tip, blob sidecar), then the sender's nonce and balance in the head's state
    *      ([[TxAdmission.validateLocal]]).
    *
    * The pool's rules against what it already holds follow in [[submitToPool]]. A rejected transaction never reaches
    * the pool, so it is never announced.
    *
    * Every rejection is -32000 with go-ethereum's message, except initcode over EIP-3860's limit, which keeps the
    * -32602 INITCODE_SIZE_EXCEEDED that hive's withdrawals "Max Initcode Size" test was matched against (07f0bc608).
    *
    * Shared with eth_sendTransaction / personal_sendTransaction (PersonalService.submitLocal, #1629 S2), so every local
    * submission meets the same gate.
    */
  private[jsonrpc] def admitLocal(
      stx: SignedTransaction,
      sidecar: Option[BlobSidecar]
  ): Either[JsonRpcError, LocalAdmission] =
    // spec 023 T066: eth_sendTransaction and personal_sendTransaction come here too
    if fence.isFenced then Left(refusedWhileFenced("a local transaction submission"))
    else
      rpcTxSubmission.submissionRejection(stx) match
        case Some(message) =>
          log.debug(s"eth_sendRawTransaction rejected ${stx.hash.toHex}: $message")
          Left(JsonRpcError.LogicError(message))
        case None => admitAtHead(stx, sidecar)

  private def admitAtHead(stx: SignedTransaction, sidecar: Option[BlobSidecar]): Either[JsonRpcError, LocalAdmission] =
    blockchainReader.getBestBlockHeader match
      case None       => Left(JsonRpcError.LogicError("cannot validate transaction: no chain head"))
      case Some(head) =>
        // In a scope of reads (spec 018, B-238): the head read above may be a block the disk has moved past since, whose
        // state is handed out only inside one; and a view that moves under the read is read again.
        def admitted = TxAdmission.admitLocal(
          stx,
          sidecar,
          head,
          address => blockchainReader.accountAt(head, address),
          codeByHash,
          framePrefixSimulator,
          localBlobFrames
        )
        try
          StateRead
            .attemptingOrThrow(admitted)
            .left
            .map {
              case TxAdmission.Rejection.InitCodeTooLarge(size, max) =>
                JsonRpcError.InvalidParams(s"INITCODE_SIZE_EXCEEDED: initcode size $size exceeds max $max")
              case rejection =>
                log.debug(s"eth_sendRawTransaction rejected ${stx.hash.toHex}: ${rejection.message}")
                JsonRpcError.LogicError(rejection.message)
            }
            .map(a => LocalAdmission(a.sender, a.account, head, a.frameDependencies))
        catch
          // a missing node, or (on the unified layout) a state that is not held or that moved under the read: either
          // way the transaction cannot be judged against the head, and it is refused with the same answer
          case e @ (_: MissingNodeException | _: StateFault) =>
            Left(
              JsonRpcError.LogicError(
                s"cannot validate transaction: state at head ${head.number.value} is not available (${e.getMessage})"
              )
            )

  /** Hand an admitted local transaction to `pool` and wait for its decision: the pool applies its own rules against
    * what it holds (already known, overdraft, delegation limit, subpool reservation, replacement price bump;
    * [[TxAdmission.poolRejection]]) and pools it, under one message, as go-ethereum holds its pool lock across both. A
    * refusal is -32000 with go-ethereum's message. Returns the transaction hash.
    */
  private[jsonrpc] def submitToPool(
      pool: ActorRef[PendingTransactionsManager.Command],
      stx: SignedTransaction,
      admission: LocalAdmission,
      blobTxRawBytes: Option[ByteString]
  ): IO[Either[JsonRpcError, ByteString]] =
    given timeout: Timeout = Timeout(getTransactionFromPoolTimeout)
    given sc: Scheduler = scheduler
    pool
      .askForTyped[Either[TxAdmission.Rejection, Unit]](
        PendingTransactionsManager.SubmitLocalTransaction(
          stx,
          admission.sender,
          admission.account,
          admission.head,
          blobTxRawBytes,
          _,
          admission.frameDependencies
        )
      )
      .map {
        case Right(()) => Right(stx.hash.value)
        case Left(rejection) =>
          log.debug(s"Pool refused local tx ${stx.hash.toHex}: ${rejection.message}")
          Left(JsonRpcError.LogicError(rejection.message))
      }

  /** eth_getTransactionByBlockNumberAndIndex Returns the information about a transaction with the block number and
    * index of which it was mined.
    *
    * @param req
    *   block number and index
    * @return
    *   transaction
    */
  def getTransactionByBlockNumberAndIndex(
      req: GetTransactionByBlockNumberAndIndexRequest
  ): ServiceResponse[GetTransactionByBlockNumberAndIndexResponse] = IO {
    getTransactionDataByBlockNumberAndIndex(req.block, req.transactionIndex)
      .map(_.map(TransactionResponse(_)))
      .map(GetTransactionByBlockNumberAndIndexResponse.apply)
  }

  /** eth_getRawTransactionByBlockNumberAndIndex Returns raw transaction data of a transaction with the block number and
    * index of which it was mined.
    *
    * @param req
    *   block number and ordering in which a transaction is mined within its block
    * @return
    *   raw transaction data
    */
  def getRawTransactionByBlockNumberAndIndex(
      req: GetTransactionByBlockNumberAndIndexRequest
  ): ServiceResponse[RawTransactionResponse] = IO {
    getTransactionDataByBlockNumberAndIndex(req.block, req.transactionIndex)
      .map(x => x.map(_.stx))
      .map(RawTransactionResponse.apply)
  }

  private def getTransactionDataByBlockNumberAndIndex(block: BlockParam, transactionIndex: BigInt) =
    cutoffFirst(block).flatMap(_ => transactionDataByBlockNumberAndIndex(block, transactionIndex))

  private def transactionDataByBlockNumberAndIndex(block: BlockParam, transactionIndex: BigInt) =
    resolveBlock(block)
      .map { blockWithTx =>
        val blockTxs = blockWithTx.block.body.transactionList
        if transactionIndex >= 0 && transactionIndex < blockTxs.size then
          Some(
            TransactionData(
              blockTxs(transactionIndex.toInt),
              Some(blockWithTx.block.header),
              Some(transactionIndex.toInt)
            )
          )
        else None
      }
      .left
      .flatMap(_ => Right(None))

  /** Every transaction in the pool, whoever sent it. GraphQL's `Pending` reads this; `eth_pendingTransactions` answers
    * from [[pendingTransactionsFrom]] instead.
    *
    * @param req
    *   request
    * @return
    *   pending transactions
    */
  def ethPendingTransactions(
      @unused req: EthPendingTransactionsRequest
  ): ServiceResponse[EthPendingTransactionsResponse] =
    getTransactionsFromPool.map { resp =>
      Right(EthPendingTransactionsResponse(resp.pendingTransactions))
    }

  /** The pool's executable transactions whose sender is one of `accounts`, as transaction objects, in pool order.
    *
    * go-ethereum's `TransactionAPI.PendingTransactions` answers `eth_pendingTransactions` this way: it walks
    * `GetPoolTransactions` (the pool's `Pending()` set, i.e. per sender the run of consecutive nonces starting at the
    * sender's state nonce; nonce-gapped "queued" transactions are not in it), keeps those sent from an account of the
    * node's wallets and renders each with `NewRPCPendingTransaction`, which has no block fields and reports a
    * fee-market transaction's fee cap as its `gasPrice`. A `TransactionResponse` built without a block header is that
    * object. fukuii's pool holds gapped transactions alongside executable ones, so the run is cut here, against the
    * head state.
    *
    * @param accounts
    *   the node's own accounts (the keystore's)
    */
  def pendingTransactionsFrom(accounts: Set[Address]): ServiceResponse[OwnPendingTransactionsResponse] =
    getTransactionsFromPool.map { resp =>
      val own = resp.pendingTransactions.filter(pt => accounts.contains(pt.stx.senderAddress))
      // the head's state, read in a scope (spec 018, B-238): the disk may have moved past the head read here
      StateRead.attempting {
        val head = blockchainReader.getBestBlockHeader
        def stateNonce(sender: Address): BigInt =
          head
            .flatMap(header => blockchainReader.accountAt(header, sender))
            .map(_.nonce.toBigInt)
            .getOrElse(blockchainConfig.accountStartNonce.toBigInt)
        val executable: Map[Address, Set[BigInt]] = own
          .groupBy(_.stx.senderAddress)
          .map { case (sender, txs) =>
            sender -> TxAdmission.executableRun(txs.map(_.stx.tx.tx), stateNonce(sender)).map(_.nonce).toSet
          }
        OwnPendingTransactionsResponse(
          own
            .filter(pt => executable.get(pt.stx.senderAddress).exists(_.contains(pt.stx.tx.tx.nonce)))
            .map(pt => TransactionResponse(pt.stx.tx))
        )
      }
    }

  /** The sender's next nonce with the pool's executable transactions applied: go-ethereum `TxPool.PoolNonce`
    * (legacypool `pendingNonces`, blobpool `Nonce`), which `eth_getTransactionCount(addr, "pending")`, GraphQL's
    * `pending { account { transactionCount } }` and `eth_sendTransaction`'s nonce filling answer from. The account's
    * nonce at `head` advanced over its pooled transactions with consecutive nonces from it; a nonce-gapped (queued)
    * transaction does not count. core-geth answers the same (its `TxPool.Nonce`).
    *
    * A pool that does not answer fails the call rather than falling back to the state nonce, which would hand out a
    * nonce already pooled.
    */
  def poolNonce(address: Address, head: BlockHeader): IO[BigInt] =
    given timeout: Timeout = Timeout(getTransactionFromPoolTimeout)
    given sc: Scheduler = scheduler
    pendingTransactionsManager
      .askForTyped[PendingTransactionsManager.PendingTransactionsResponse](
        PendingTransactionsManager.GetPendingTransactionsReq(_)
      )
      .map { resp =>
        // in a scope (spec 018, B-238): `head` may be a block the disk has moved past since the caller read it
        val stateNonce = StateRead.attemptingOrThrow(
          blockchainReader
            .accountAt(head, address)
            .map(_.nonce.toBigInt)
            .getOrElse(blockchainConfig.accountStartNonce.toBigInt)
        )
        EthTxService.nextPoolNonce(resp.pendingTransactions, address, stateNonce)
      }

  /** [[poolNonce]] at the best block. */
  def poolNonceAtHead(address: Address): IO[Either[JsonRpcError, BigInt]] =
    IO.defer {
      blockchainReader.getBestBlockHeader match
        case Some(head) =>
          poolNonce(address, head).map(Right(_)).recover { case _: MissingNodeException =>
            Left(JsonRpcError.NodeNotFound)
          }
        case None => IO.pure(Left(JsonRpcError.LogicError("chain head not available")))
    }
