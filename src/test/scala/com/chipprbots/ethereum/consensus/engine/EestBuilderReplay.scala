package com.chipprbots.ethereum.consensus.engine

import org.apache.pekko.util.ByteString

import scala.util.Try

import org.bouncycastle.util.encoders.Hex
import org.json4s.*

import com.chipprbots.ethereum.blockchain.data.GenesisAccount
import com.chipprbots.ethereum.blockchain.data.GenesisData
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.EphemOnTheHashLayout
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.consensus.validators.Validators
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.Block.toBlock
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.ledger.EestBlockchainReplay
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.ledger.VMImpl
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.transactions.TxAdmission
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Rebuilds the blocks of one execution-specs `blockchain_test` fixture with the proposer's builder,
  * [[EngineApiService.buildBlockOnParent]], and compares each with the block execution-specs produced.
  *
  * Every block the fixture accepts is built on its parent from the inputs a CL and a pool give a proposer — the
  * attributes (timestamp, prevRandao, fee recipient, withdrawals, parent beacon root and, from Amsterdam, the slot),
  * the transactions in order, the extra data and the gas limit, all read off the fixture block — and must come out with
  * execution-specs' block hash. The hash covers every field the builder derives rather than copies: the header's shape,
  * the state, receipts and transactions roots, the logs bloom, gasUsed (from Amsterdam EIP-8037's maximum of two
  * dimensions), the blob gas, the requestsHash (EIP-8282's builder requests included) and the blockAccessListHash
  * (EIP-7928). The gas limit is the one input handed over verbatim: choosing it is the proposer's policy, not header
  * derivation, and is covered separately. A block execution-specs rejects (`expectException`) is not built.
  *
  * Only fields that are byte-for-byte the release's are read, as in [[EestBlockchainReplay]]: `network`,
  * `config.chainid`, `pre`, `genesisRLP`, `blocks[].rlp`, `blocks[].expectException`, `lastblockhash`. The genesis is
  * loaded exactly as [[EestBlockchainReplay.replay]] loads it.
  */
object EestBuilderReplay:

  /** How one fixture went: the blocks rebuilt, and every divergence (none means the builder reproduced the fixture). */
  final case class Outcome(blocksRebuilt: Int, divergences: Seq[String])

  private def hx(s: String): Array[Byte] = Hex.decode(s.stripPrefix("0x"))
  private def bi(s: String): BigInt = if s.stripPrefix("0x").isEmpty then 0 else BigInt(s.stripPrefix("0x"), 16)
  private def str(v: JValue): String = v.values.toString

  private class Env extends EphemBlockchainTestSetup:
    override lazy val validators: Validators = ValidatorsExecutor(Protocol.EngineApi)
    override lazy val vm: VMImpl = new VMImpl

  /** The header fields `built` and `fixture` disagree on, for a hash mismatch's message. */
  private def differingFields(built: BlockHeader, fixture: BlockHeader): String =
    built.productElementNames
      .zip(built.productIterator.zip(fixture.productIterator))
      .collect { case (name, (b, f)) if b != f => s"$name: built $b, execution-specs $f" }
      .mkString("; ")

  /** A chain on the fixture's genesis, with the proposer's service over it. */
  final private case class Chain(
      env: EphemBlockchainTestSetup,
      config: BlockchainConfig,
      blockExecution: BlockExecution,
      service: EngineApiService,
      commit: BuiltBlock => Either[String, Unit]
  )

  /** The fixture's genesis loaded on a fresh node, or why it could not be. */
  private def setUp(t: JValue, onPositions: Boolean): Either[Seq[String], Chain] =
    val env: EphemBlockchainTestSetup =
      if onPositions then
        new EestBlockchainReplay.EnvOver(com.chipprbots.ethereum.db.dataSource.EphemDataSource(), guard = true)
      else new Env with EphemOnTheHashLayout
    import env.{blockQueue, blockchain, blockchainReader, blockchainWriter, mining, storagesInstance}
    val chainId = (t \ "config" \ "chainid").toOption.map(v => bi(str(v))).getOrElse(BigInt(1))
    EestBlockchainReplay
      .configFor(env.blockchainConfig, str(t \ "network"), chainId)
      .flatMap(EestBlockchainReplay.withFixtureBlobSchedule(_, t)) match
      case Left(unmodelled) => Left(Seq(unmodelled))
      case Right(config) =>
        given BlockchainConfig = config

        val genesis = hx(str(t \ "genesisRLP")).toBlock
        val JObject(pre) = t \ "pre": @unchecked
        val alloc = pre.map { case (address, acc) =>
          val code = ByteString(hx(str(acc \ "code")))
          val JObject(storage) = acc \ "storage": @unchecked
          address.stripPrefix("0x") -> GenesisAccount(
            precompiled = None,
            balance = UInt256(bi(str(acc \ "balance"))),
            code = Option.when(code.nonEmpty)(code),
            nonce = Some(UInt256(bi(str(acc \ "nonce")))),
            storage = Option.when(storage.nonEmpty)(storage.map { case (k, v) =>
              UInt256(bi(k)) -> UInt256(bi(str(v)))
            }.toMap)
          )
        }.toMap
        val gh = genesis.header
        val genesisLoaded: Either[String, Unit] =
          if onPositions then EestBlockchainReplay.loadFixtureGenesis(env, t, genesis)
          else
            new GenesisDataLoader(
              blockchainReader,
              blockchainWriter,
              storagesInstance.storages.evmCodeStorage,
              storagesInstance.storages.stateStorage
            ).loadGenesisData(
              GenesisData(
                nonce = gh.nonce,
                mixHash = Some(gh.mixHash.value),
                difficulty = gh.difficulty.value.toString,
                extraData = gh.extraData,
                gasLimit = gh.gasLimit.value.toString,
                coinbase = gh.beneficiary,
                timestamp = gh.unixTimestamp.toString,
                alloc = alloc,
                baseFeePerGas = gh.baseFee.map(_.toString),
                excessBlobGas = gh.excessBlobGas.map(_.toString),
                blobGasUsed = gh.blobGasUsed.map(_.toString)
              )
            ).get
            val loadedRoot = blockchainReader.getBlockHeaderByNumber(0).map(_.stateRoot)
            if !loadedRoot.contains(gh.stateRoot) then Left(s"genesis state root $loadedRoot != ${gh.stateRoot}")
            else
              blockchainWriter.save(genesis, Nil, ChainWeight.zero.increase(gh), saveAsBestBlock = true)
              Right(())
        if genesisLoaded.isLeft then Left(genesisLoaded.left.toSeq)
        // on the unified layout the genesis is the block whose state is held, before anything is built on it
        else if onPositions && EestBlockchainReplay.notOnPositions(env).nonEmpty then
          Left(EestBlockchainReplay.notOnPositions(env).map(fault => s"genesis: $fault"))
        else
          val blockExecution = new BlockExecution(
            blockchain,
            blockchainReader,
            blockchainWriter,
            storagesInstance.storages.evmCodeStorage,
            mining.blockPreparator,
            new BlockValidation(mining, blockchainReader, blockQueue)
          )
          // No pool, no scheduler: buildBlockOnParent is handed the transactions.
          val service = new EngineApiService(
            blockchainReader,
            blockchainWriter,
            blockExecution,
            new ForkChoiceManager(blockchainReader, blockchainWriter),
            None,
            // on the unified layout the node tells the Engine API the block whose state is held, as NodeBuilder does
            stateHeldInPlace = storagesInstance.storages.pathStateStorage.map(state => () => state.anchor.map(_.hash))
          )(using config, null)

          // What makes a block that was built the head. On the hash store the build wrote its trie nodes, and the block
          // is saved over them with the build's code. On the unified layout a build writes nothing: the block is
          // imported.
          val commit: BuiltBlock => Either[String, Unit] = built =>
            val header = built.block.header
            val weight = blockchainReader.getChainWeightByHash(header.parentHash).getOrElse(ChainWeight.zero)
            if onPositions then
              blockExecution.executeAndValidateBlocks(List(built.block), weight, adoptEachBlock = true) match
                case (List(_), None)  => Right(())
                case (_, Some(error)) => Left(s"import refused the block that was built: ${error.describe}")
                case (other, None)    => Left(s"import took ${other.size} blocks of one")
            else
              // as testing_commitBlockV1 on the hash store: the build wrote its trie nodes and no code (B-230), so the
              // code it deployed is written before the block that refers to it, or a later block cannot run it
              service.writeBuiltCode(built)
              blockchainWriter.save(built.block, built.receipts, weight.increase(header), saveAsBestBlock = true)
              Right(())
          Right(Chain(env, config, blockExecution, service, commit))

  /** @param onPositions
    *   on the unified state layout (spec 018 Track C, C3c): the genesis is committed there by the node's loader, each
    *   block is built on a view of its parent's state, and a block that comes out with the fixture's hash is then
    *   IMPORTED, which executes it again and commits it with its state. On the hash store the block is saved as it was
    *   built, the build having written its state.
    */
  def rebuild(t: JValue, onPositions: Boolean = true, throughPool: Boolean = false): Outcome =
    setUp(t, onPositions) match
      case Left(why) => Outcome(0, why)
      case Right(Chain(env, config, _, service, commit)) =>
        given BlockchainConfig = config
        val blockchainReader = env.blockchainReader
        val simulator = new FramePrefixSimulator(blockchainReader, env.storagesInstance.storages.evmCodeStorage)
        val JArray(blocks) = t \ "blocks": @unchecked
        val outcomes: Seq[Either[String, Unit]] = blocks.zipWithIndex.flatMap { case (b, i) =>
          if (b \ "expectException").toOption.isDefined then None
          else
            Some(
              Try(hx(str(b \ "rlp")).toBlock).toEither.left
                .map(e => s"block[$i]: the fixture's RLP does not decode: $e")
                .flatMap(block => rebuildOne(service, blockchainReader, simulator, commit, i, block, throughPool))
            )
        }
        val head = blockchainReader.getBestBlock.map(b => "0x" + Hex.toHexString(b.header.hash.value.toArray))
        val expectedHead = str(t \ "lastblockhash")
        Outcome(
          outcomes.count(_.isRight),
          outcomes.collect { case Left(divergence) =>
            divergence
          } ++
            (if head.contains(expectedHead) then Nil else Seq(s"head $head != $expectedHead")) ++
            (if onPositions then EestBlockchainReplay.notOnPositions(env) else Nil)
        )

  /** Builds block `i` on its parent from the fixture block's inputs; on a match the built block becomes the head. */
  private def rebuildOne(
      service: EngineApiService,
      blockchainReader: BlockchainReader,
      simulator: FramePrefixSimulator,
      commit: BuiltBlock => Either[String, Unit],
      i: Int,
      fixture: Block,
      throughPool: Boolean
  )(using BlockchainConfig): Either[String, Unit] =
    val h = fixture.header
    blockchainReader.getBlockByHash(h.parentHash).toRight(s"block[$i]: parent ${h.parentHash} was not built").flatMap {
      parent =>
        // `throughPool` (spec 033 T007 P3): the block's transactions reach the builder as a proposer's do, admitted by
        // the pool's local rules at the parent (TxAdmission.validateLocal, eth_sendRawTransaction's path) and chosen by
        // the pool selection (selectFromPool), not handed over.
        val txs: Either[String, Seq[SignedTransaction]] =
          if !throughPool then Right(fixture.body.transactionList)
          else
            fixture.body.transactionList.zipWithIndex
              .foldLeft[Either[String, Vector[PendingTransaction]]](Right(Vector.empty)) { case (acc, (stx, j)) =>
                acc.flatMap { pooled =>
                  admit(blockchainReader, simulator, parent.header, stx, j).left
                    .map(why => s"block[$i]: the pool refuses tx $j: $why")
                    .map(pooled :+ _)
                }
              }
              .map(pooled => selectAt(service, parent.header, fixture, pooled))
        txs.flatMap { selected =>
          service
            .buildBlockOnParent(parent, attributesOf(fixture), selected, h.extraData, h.gasLimit, strict = true)
            .left
            .map(err => s"block[$i]: the builder failed: $err")
            .flatMap { built =>
              val header = built.block.header
              if header.hash != h.hash then
                Left(
                  s"block[$i]: built ${header.hashAsHexString} != ${h.hashAsHexString}: ${differingFields(header, h)}"
                )
              else if header.blockAccessListHash != built.blockAccessList.map(_.hash) then
                Left(s"block[$i]: the access list the builder keeps does not hash to its header's blockAccessListHash")
              else commit(built).left.map(refused => s"block[$i]: $refused")
            }
        }
    }

  /** The pool's local admission of `stx` at `parent` (TxAdmission.validateLocal, eth_sendRawTransaction's path, with
    * the node's prefix simulator since spec 033 T007 P5), or the refusal's text. The tip floor is the operator's
    * (txpool.pricelimit), not a rule of the fork; fixtures fill tips of 0.
    */
  private def admit(
      blockchainReader: BlockchainReader,
      simulator: FramePrefixSimulator,
      parent: BlockHeader,
      stx: SignedTransaction,
      arrival: Long
  )(using config: BlockchainConfig): Either[String, PendingTransaction] =
    TxAdmission
      .validateLocal(stx, None, parent, blockchainReader.accountAt(parent, _), _ => None, Some(simulator))(using
        config.copy(minTip = 0)
      )
      .left
      .map(_.message)
      .map((sender, _) => PendingTransaction(SignedTransactionWithSender(stx, sender), arrival))

  /** The proposer's pool selection (`selectFromPool`) for `fixture`'s block on `parent`. */
  private def selectAt(
      service: EngineApiService,
      parent: BlockHeader,
      fixture: Block,
      pooled: Seq[PendingTransaction]
  ): Seq[SignedTransaction] =
    service
      .selectFromPool(
        PendingTransactionsResponse(pooled),
        parent,
        fixture.header.unixTimestamp,
        fixture.body.withdrawals
      )
      ._1

  /** The payload attributes a CL hands the proposer of `fixture`'s block, read off it. */
  private def attributesOf(fixture: Block): PayloadAttributes =
    val h = fixture.header
    PayloadAttributes(
      timestamp = h.unixTimestamp.toLong,
      prevRandao = h.mixHash.value,
      suggestedFeeRecipient = Address(h.beneficiary),
      withdrawals = fixture.body.withdrawals,
      parentBeaconBlockRoot = h.parentBeaconBlockRoot.map(_.value),
      slotNumber = h.slotNumber
    )

  /** What the pool and the lenient build made of the one transaction of a block execution-specs rejects. */
  enum InvalidTxOutcome:
    /** The pool's local admission refused it (`reason`, the refusal's text). */
    case Refused(reason: String)

    /** Admitted; the proposer's selection left it out, and the payload built without it imports. */
    case NotSelected

    /** Admitted and selected; the lenient build left it out, and the payload built without it imports. */
    case LeftOutByBuild

    /** Anything else: the transaction in the payload, a payload that does not import, a fixture that cannot be set up.
      */
    case Wrong(why: String)

  /** A single-block fixture whose block execution-specs rejects (`expectException`) and carries one transaction: that
    * transaction goes to the pool at the genesis, and, if the pool admits it, through the proposer's selection and the
    * LENIENT build engine_forkchoiceUpdated runs (`buildBlockOnParent(strict = false)`) with the fixture block's
    * attributes and gas limit. An admitted transaction must stay out of the payload, and the payload must import on the
    * node that built it (`executeAndValidateBlocks`, as the replays import).
    */
  def throughPoolAndLenientBuild(t: JValue): InvalidTxOutcome =
    import InvalidTxOutcome.*
    setUp(t, onPositions = true) match
      case Left(why) => Wrong(s"set-up: ${why.mkString("; ")}")
      case Right(Chain(env, config, blockExecution, service, _)) =>
        given BlockchainConfig = config
        val blockchainReader = env.blockchainReader
        t \ "blocks" match
          case JArray(List(b)) =>
            Try(hx(str(b \ "rlp")).toBlock).toEither.left.map(e => s"undecodable: $e") match
              case Left(why) => Wrong(why)
              case Right(fixture) =>
                fixture.body.transactionList match
                  case Seq(stx) =>
                    blockchainReader.getBlockByHash(fixture.header.parentHash) match
                      case None => Wrong(s"parent ${fixture.header.parentHash} is not the genesis")
                      case Some(parent) =>
                        val simulator =
                          new FramePrefixSimulator(blockchainReader, env.storagesInstance.storages.evmCodeStorage)
                        admit(blockchainReader, simulator, parent.header, stx, 0L) match
                          case Left(why) => Refused(why)
                          case Right(pooled) =>
                            val selected = selectAt(service, parent.header, fixture, Seq(pooled))
                            service.buildBlockOnParent(
                              parent,
                              attributesOf(fixture),
                              selected,
                              fixture.header.extraData,
                              fixture.header.gasLimit,
                              strict = false
                            ) match
                              case Left(why) => Wrong(s"the lenient build answered Left: $why")
                              case Right(built) if built.block.body.transactionList.exists(_.hash == stx.hash) =>
                                Wrong(s"the payload carries the transaction ${stx.hash.toHex}")
                              case Right(built) =>
                                val weight =
                                  blockchainReader.getChainWeightByHash(parent.header.hash).getOrElse(ChainWeight.zero)
                                blockExecution.executeAndValidateBlocks(
                                  List(built.block),
                                  weight,
                                  adoptEachBlock = true
                                ) match
                                  case (List(_), None)  => if selected.isEmpty then NotSelected else LeftOutByBuild
                                  case (_, Some(error)) => Wrong(s"the payload does not import: ${error.describe}")
                                  case (other, None)    => Wrong(s"import took ${other.size} blocks of one")
                  case other => Wrong(s"${other.size} transactions, not one")
          case _ => Wrong("not a single-block fixture")
