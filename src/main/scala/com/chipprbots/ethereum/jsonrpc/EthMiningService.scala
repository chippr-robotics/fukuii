package com.chipprbots.ethereum.jsonrpc

import java.time.Duration
import java.util.Date
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.util.ByteString

import cats.effect.IO

import scala.annotation.unused
import scala.collection.concurrent.Map as ConcurrentMap
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration

import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.mining.CoinbaseProvider
import com.chipprbots.ethereum.consensus.mining.Mining
import com.chipprbots.ethereum.consensus.mining.ifEthash
import com.chipprbots.ethereum.consensus.pow.EthashUtils
import com.chipprbots.ethereum.consensus.pow.PoWMiningMetrics
import com.chipprbots.ethereum.consensus.pow.WorkNotifier
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGeneratorImpl
import com.chipprbots.ethereum.consensus.pow.miners.MinerProtocol
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.utils.ByteStringUtils
import com.chipprbots.ethereum.utils.ByteUtils
import com.chipprbots.ethereum.utils.FenceState
import com.chipprbots.ethereum.utils.Logger

object EthMiningService:

  /** What `eth_getWork` answers while the head is moved and no block could be built on a settled one (spec 018 B-293),
    * while the node is syncing (B-649) and while it has no etherbase (B-648): geth's and core-geth's words for work not
    * there yet, which pool software takes as passing.
    */
  val NoWorkYet: String = "no mining work available yet"

  /** The coinbase of a pending block built while no etherbase is set (B-648): work for it is refused. The generator
    * keeps no work for such a block (B-678), so a solution for it finds none; the refusal in `eth_submitWork` is for a
    * generator that does.
    */
  private[jsonrpc] val ZeroCoinbase: ByteString = PoWBlockGeneratorImpl.ZeroCoinbase

  /** Why there is no work on a node with no etherbase (B-648): core-geth's "Refusing to mine without etherbase", in the
    * words of this node's two ways of setting one. Logged, not sent: the pool is told [[NoWorkYet]].
    */
  private[jsonrpc] val NoEtherbase: String =
    "Refusing to give mining work without an etherbase: set mining.coinbase or call miner_setEtherbase"

  /** How often the refusal for want of an etherbase is logged at most: a pool asks for work several times a second. */
  private[jsonrpc] val NoEtherbaseLogEvery: FiniteDuration = 1.minute

  /** What the built-in miner names itself as it reports its hash rate (`Miner.submitHashRate`). */
  val BuiltInMinerId: ByteString = ByteString("fukuii-miner")

  private val Two256: BigInt = BigInt(2).pow(256)

  /** The boundary of `eth_getWork`'s third element, 2^256 / difficulty, as 32 bytes: core-geth's
    * `common.BytesToHash(new(big.Int).Div(two256, diff).Bytes())` (consensus/ethash/sealer.go makeWork), left-padded
    * with zeros, and cropped from the left above 32 bytes as `BytesToHash` does (spec 031 Phase 0, D-3).
    */
  def workTarget(difficulty: BigInt): ByteString =
    val bytes = ByteString(ByteUtils.bigIntToUnsignedByteArray(Two256 / difficulty))
    ByteUtils.padLeft(bytes, 32).takeRight(32)

  /** The work package of a template: what `eth_getWork` answers and the notify URLs are posted (core-geth's
    * `makeWork`): the hash of the header without its nonce, the seed of its epoch, the target and its number.
    */
  def workPackage(header: BlockHeader, ecip1099BlockNumber: Long): WorkNotifier.WorkPackage =
    WorkNotifier.WorkPackage(
      powHeaderHash = ByteString(kec256(BlockHeader.getEncodedWithoutNonce(header))),
      dagSeed = EthashUtils.seed(header.number.value.toLong, ecip1099BlockNumber),
      target = workTarget(header.difficulty.value),
      blockNumber = header.number.value
    )

  case class GetMiningRequest()
  case class GetMiningResponse(isMining: Boolean)

  case class GetWorkRequest()
  case class GetWorkResponse(powHeaderHash: ByteString, dagSeed: ByteString, target: ByteString, blockNumber: BigInt)

  case class SubmitWorkRequest(nonce: ByteString, powHeaderHash: ByteString, mixHash: ByteString)
  case class SubmitWorkResponse(success: Boolean)

  case class GetCoinbaseRequest()
  case class GetCoinbaseResponse(address: Address)

  case class SubmitHashRateRequest(hashRate: BigInt, id: ByteString)
  case class SubmitHashRateResponse(success: Boolean)

  case class GetHashRateRequest()
  case class GetHashRateResponse(hashRate: BigInt)

  case class StartMinerRequest()
  case class StartMinerResponse(success: Boolean)

  case class StopMinerRequest()
  case class StopMinerResponse(success: Boolean)

  case class GetMinerStatusRequest()
  case class GetMinerStatusResponse(
      isMining: Boolean,
      coinbase: Address,
      hashRate: BigInt,
      blocksMinedCount: Option[Long]
  )

  case class SetEtherbaseRequest(address: Address)
  case class SetEtherbaseResponse(success: Boolean)

/** The mining RPC. The work it gives is the pending block of the node ([[PendingSource]], B-624): the pool's
  * transactions and the ommers pool's ommers are the source's, which builds it on each new head, and tells the notify
  * URLs of it (B-652).
  *
  * It gives work only to a node that has an etherbase (B-648) and is not syncing (B-649), as core-geth does.
  *
  * @param syncing
  *   whether the node is syncing, as `eth_syncing` says it; a node that is never taken as syncing is the default of a
  *   test
  * @param nanoTime
  *   the clock of the log of a refusal for want of an etherbase
  * @param onBlockMined
  *   told once for each sealhash a solution was taken for (B-639): the node's counter of the blocks mined
  * @param fence
  *   the node's fence (spec 023 S5b-2): while it is up no work is given, and a solution or a start of the miner is
  *   refused with -32021
  * @param held
  *   whether the node waits for its operator on a chain that is not the one to follow (an archive, B-1149): work
  *   submitted meanwhile is answered false. No work is given either, by `syncing`
  */
class EthMiningService(
    blockchainReader: BlockchainReader,
    mining: Mining,
    jsonRpcConfig: JsonRpcConfig,
    syncingController: TypedActorRef[SyncController.Command],
    configBuilder: BlockchainConfigBuilder,
    coinbaseProvider: CoinbaseProvider,
    pendingSource: PendingSource,
    syncing: SyncingProbe = SyncingProbe.Never,
    nanoTime: () => Long = () => System.nanoTime(),
    onBlockMined: () => Unit = () => PoWMiningMetrics.recordBlockMined(0L), // duration tracked at coordinator level
    fence: FenceState = FenceState.Never,
    held: () => Boolean = () => false
) extends Logger:
  import configBuilder.*
  import EthMiningService.*

  val hashRate: ConcurrentMap[ByteString, (BigInt, Date)] = new TrieMap[ByteString, (BigInt, Date)]()
  val lastActive = new AtomicReference[Option[Date]](None)

  /** When a miner other than the built-in one last asked for work, handed some in or reported its hash rate: the
    * built-in one reports through this service too, which moves `lastActive`.
    */
  val externalLastActive = new AtomicReference[Option[Date]](None)

  // when the refusal for want of an etherbase was last logged, by `nanoTime`
  private val noEtherbaseLoggedAt = new AtomicReference[Option[Long]](None)

  // The solutions taken, each with the number of its block, so that one is taken once (B-639): core-geth's worker skips
  // a result for a block the chain holds (`HasBlock`, "duplicate result caused by resubmitting"), and a sealhash is
  // counted as mined once. They are let go with the work, when it can no longer be taken (the stale threshold).
  private val takenSolutions = new TrieMap[ByteString, BigInt]()
  private val countedWork = new TrieMap[ByteString, BigInt]()

  def getMining(@unused req: GetMiningRequest): ServiceResponse[GetMiningResponse] =
    mining.ifEthash[ServiceResponse[GetMiningResponse]] { ethash =>
      val externalActive = lastActive.updateAndGet { (e: Option[Date]) =>
        e.filter { time =>
          Duration.between(time.toInstant, (new Date).toInstant).toMillis < jsonRpcConfig.minerActiveTimeout.toMillis
        }
      }.isDefined
      // B-279: the built-in miner's own state, at once, not only "an external miner asked for work recently", which
      // lagged a start or a stop by minerActiveTimeout. B-583: this node's miner, not a JVM-wide flag.
      IO.pure(Right(GetMiningResponse(externalActive || (ethash.hasInternalMiner && ethash.isMinerRunning))))
    }(IO.pure(Left(JsonRpcError.MiningIsNotEthash)))

  def getWork(req: GetWorkRequest): ServiceResponse[GetWorkResponse] = workFor(req)

  // Spec 023 S5b-2: refused while fenced before the work is looked up (`getPrepared`), so no solution is recorded as
  // taken and no `true` is answered for a block the import sink would refuse. Not counted as a miner being active.
  def submitWork(req: SubmitWorkRequest): ServiceResponse[SubmitWorkResponse] =
    mining.ifEthash[ServiceResponse[SubmitWorkResponse]] { _ =>
      if fence.isFenced then
        IO {
          log.warn(
            "Work submitted while the node is fenced is refused (sealhash {})",
            ByteStringUtils.hash2string(req.powHeaderHash)
          )
          Left(JsonRpcError.IngestFenced)
        }
      else workSubmitted(req)
    }(IO.pure(Left(JsonRpcError.MiningIsNotEthash)))

  // The work is the pending block (B-624; core-geth: the block handed to `Seal` is the worker's pending block): the one
  // block built on each head, which the `pending` tag shows too, and built again, with its timestamp, at
  // `mining.recommit-interval` while a miner works on it and the pool has new transactions (B-627), not on every call.
  // `eth_submitWork` finds it in the generator's prepared work by its header hash, for as long as work on it can be taken
  // (B-637). How it is built on the head read under its generation (spec 018 B-293), and the notify URLs told of it
  // once for each new template (B-652, core-geth's `notifyWork`), is the source's.
  private def workFor(@unused req: GetWorkRequest): ServiceResponse[GetWorkResponse] =
    mining.ifEthash[ServiceResponse[GetWorkResponse]] { _ =>
      PoWMiningMetrics.recordGetWork()
      if !pendingSource.servesWork then
        // An Engine-API (proof-of-stake) node runs on the PoW mining infrastructure (its `mining` is Ethash's), but its
        // pending block is a proof-of-stake block (B-624, EnginePendingSource): there is no work to seal, and go-ethereum
        // has no eth_getWork after the merge. Answered before anything is built (beacon review), as such a node answered
        // before it had a pending block.
        reportActive()
        IO.pure(Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet)))
      else if coinbaseProvider.workEtherbase.isEmpty then
        // core-geth refuses to mine without an etherbase, and gives no work (B-648): no one is to be paid for a block
        // found for the shipped default, which no one owns, or the zero address. Only an etherbase the operator set
        // counts, whether or not the built-in miner runs (the user's decision, 2026-12-02). Not counted as a miner
        // being active.
        warnNoEtherbase()
        IO.pure(Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet)))
      else if fence.isFenced then
        // spec 023 S5b-2: a fenced node gives no work, as while it syncs (the pending source refuses too); a pool takes
        // the answer as passing. Not counted as a miner being active.
        IO(log.debug("No work is given while the node is fenced")).as(
          Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
        )
      else
        syncing.isSyncing.flatMap {
          case true =>
            // core-geth's commitWork returns early while its downloader syncs, and OpenEthereum answers no_work (B-649)
            IO(log.debug("No work is given while the node is syncing")).as(
              Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
            )
          case false =>
            reportActive()
            // a miner works on the template now: it is built again for new transactions at the recommit interval (B-627)
            pendingSource.minerActive(jsonRpcConfig.minerActiveTimeout)
            pendingSource.work
              .map {
                case Left(why) =>
                  log.info("No work is given: {}", why)
                  Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
                case Right(PendingBlockAndState(pb, _)) =>
                  val work =
                    EthMiningService.workPackage(
                      pb.block.header,
                      blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong
                    )
                  Right(GetWorkResponse(work.powHeaderHash, work.dagSeed, work.target, work.blockNumber))
              }
              .handleErrorWith {
                // only the missing best block (forge): another fault of the build is raised as it was
                case _: com.chipprbots.ethereum.consensus.pow.miners.SettledHeadBuild.NoBestBlock =>
                  log.error("Getting current best block failed")
                  IO.pure(Left(JsonRpcError.InternalError))
                case other => IO.raiseError(other)
              }
        }
    }(IO.pure(Left(JsonRpcError.MiningIsNotEthash)))

  // the refusal for want of an etherbase, logged once a minute: a pool asks for work several times a second
  private def warnNoEtherbase(): Unit =
    val now = nanoTime()
    val last = noEtherbaseLoggedAt.get
    val due = last.forall(at => now - at >= EthMiningService.NoEtherbaseLogEvery.toNanos)
    if due && noEtherbaseLoggedAt.compareAndSet(last, Some(now)) then log.warn(EthMiningService.NoEtherbase)

  private def workSubmitted(req: SubmitWorkRequest): ServiceResponse[SubmitWorkResponse] =
    mining.ifEthash[ServiceResponse[SubmitWorkResponse]] { ethash =>
      reportActive()
      // B-1149: an archive that waits for its operator is on a chain that is not the one to follow, and imports no block
      // sealed on it: false, as for any work that is not taken, and nothing is counted. It gives no work either
      if held() then
        log.warn(
          "Work submitted (sealhash {}) and not taken: this archive waits for its operator, see [STATE-HOLD]",
          ByteStringUtils.hash2string(req.powHeaderHash)
        )
        IO.pure(Right(SubmitWorkResponse(false)))
      else
        IO {
          ethash.blockGenerator.getPrepared(req.powHeaderHash) match
            case Some(pendingBlock) if pendingBlock.block.header.beneficiary == EthMiningService.ZeroCoinbase =>
              // a pending block built while no etherbase was set pays the zero address; it is never handed out as work,
              // and core-geth's works map holds only blocks its miner sealed for an etherbase (forge review of B-652).
              // The node's generator keeps no work for one (B-678): this refusal is for a generator that does
              log.warn(
                "Work submitted for block {} with no etherbase (sealhash {}): refused",
                pendingBlock.block.header.number,
                ByteStringUtils.hash2string(req.powHeaderHash)
              )
              Right(SubmitWorkResponse(false))
            case Some(pendingBlock) =>
              import pendingBlock.*
              val sealedHeader = block.header.copy(nonce = req.nonce, mixHash = BlockHash(req.mixHash))
              // core-geth reference: consensus/ethash/sealer.go remoteSealer.submitWork, in its order: the seal is
              // verified first, and a submit that fails it answers false (spec 031 Phase 0, D-1). The protocol's own
              // header check: on PoW the Ethash seal; the mocked and restricted variants keep their own rules.
              ethash.validators.blockHeaderValidator.validateHeaderOnly(sealedHeader)(using blockchainConfig) match
                case Left(error) =>
                  log.warn(
                    "Invalid proof-of-work submitted for block {} (sealhash {}): {}",
                    sealedHeader.number,
                    ByteStringUtils.hash2string(req.powHeaderHash),
                    error
                  )
                  Right(SubmitWorkResponse(false))
                case Right(_) =>
                  // then the age: core-geth takes the solution while `number + staleThreshold > currentBlock.number`,
                  // where currentBlock is the latest work, a block on the head (head + 1). The former `best - number >
                  // threshold` took work two blocks older than core-geth does (forge, Phase 0 review).
                  val currentWorkNumber = blockchainReader.getBestBlockNumber + 1
                  val staleThreshold = ethash.config.generic.staleThreshold
                  if sealedHeader.number.value + staleThreshold <= currentWorkNumber then
                    log.warn(
                      "Work submitted is too old: block {}, current work {}, threshold {}",
                      sealedHeader.number,
                      currentWorkNumber,
                      staleThreshold
                    )
                    PoWMiningMetrics.recordStaleShare()
                    Right(SubmitWorkResponse(false))
                  else
                    // a solution sent again is answered true, as core-geth answers it (the works map still holds the
                    // block), and is neither imported nor counted again (B-639): the import is told once for a sealed
                    // block, the block mined once for a sealhash
                    val number = sealedHeader.number.value
                    forgetStaleSolutions(currentWorkNumber, staleThreshold)
                    val first = takenSolutions.putIfAbsent(sealedHeader.hash.value, number).isEmpty &&
                      blockchainReader.getBlockHeaderByHash(sealedHeader.hash).isEmpty
                    if first then
                      syncingController ! SyncController.WrappedSyncProtocol(
                        SyncProtocol.MinedBlock(block.copy(header = sealedHeader))
                      )
                    else
                      log.debug(
                        "Work submitted again for block {} (sealhash {}): taken once",
                        sealedHeader.number,
                        ByteStringUtils.hash2string(req.powHeaderHash)
                      )
                    if countedWork.putIfAbsent(req.powHeaderHash, number).isEmpty then onBlockMined()
                    Right(SubmitWorkResponse(true))
            case _ =>
              Right(SubmitWorkResponse(false))
        }
    }(IO.pure(Left(JsonRpcError.MiningIsNotEthash)))

  // the solutions of work that can no longer be taken are let go: core-geth prunes its works the same way
  private def forgetStaleSolutions(currentWorkNumber: BigInt, staleThreshold: Int): Unit =
    def stale(number: BigInt): Boolean = number + staleThreshold <= currentWorkNumber
    takenSolutions.filterInPlace((_, number) => !stale(number))
    countedWork.filterInPlace((_, number) => !stale(number))

  def getCoinbase(@unused req: GetCoinbaseRequest): ServiceResponse[GetCoinbaseResponse] =
    IO.pure(Right(GetCoinbaseResponse(coinbaseProvider.get())))

  def submitHashRate(req: SubmitHashRateRequest): ServiceResponse[SubmitHashRateResponse] =
    whenEthash(req) { req =>
      if req.id == BuiltInMinerId then lastActive.set(Some(new Date)) else reportActive()
      val now = new Date
      removeObsoleteHashrates(now)
      hashRate.put(req.id, req.hashRate -> now)
      PoWMiningMetrics.updateHashrate(hashRate.map { case (_, (hr, _)) => hr }.sum)
      SubmitHashRateResponse(true)
    }

  def getHashRate(req: GetHashRateRequest): ServiceResponse[GetHashRateResponse] =
    whenEthash(req) { _ =>
      removeObsoleteHashrates(new Date)
      // sum all reported hashRates
      GetHashRateResponse(hashRate.map { case (_, (hr, _)) => hr }.sum)
    }

  // B-279: with no built-in miner (mining disabled, an Engine API node) the message went nowhere and the call still
  // answered success. It is refused instead, and says why.
  private def noInternalMiner(ethash: com.chipprbots.ethereum.consensus.pow.PoWMining): JsonRpcError =
    JsonRpcError.LogicError(
      if ethash.miningEnabled then "the built-in miner has not started yet"
      else "this node runs no built-in miner: mining is disabled in its configuration"
    )

  def startMiner(@unused req: StartMinerRequest): ServiceResponse[StartMinerResponse] =
    mining.ifEthash[ServiceResponse[StartMinerResponse]] { ethash =>
      IO {
        if !ethash.hasInternalMiner then Left(noInternalMiner(ethash))
        // spec 023 S5b-2: the fence stopped the miner, and the unfence restarts it if it ran; none starts it between
        else if fence.isFenced then
          log.warn("miner_start refused: the node is fenced")
          Left(JsonRpcError.IngestFenced)
        else
          ethash.sendMiner(MinerProtocol.StartMining)
          // core-geth's worker.start: the clock's timestamp for the template, and a block built at once (B-688)
          pendingSource.minerStarted()
          log.info("Mining started via RPC")
          Right(StartMinerResponse(true))
      }
    }(IO.pure(Left(JsonRpcError.MiningIsNotEthash)))

  def stopMiner(@unused req: StopMinerRequest): ServiceResponse[StopMinerResponse] =
    mining.ifEthash[ServiceResponse[StopMinerResponse]] { ethash =>
      IO {
        if !ethash.hasInternalMiner then Left(noInternalMiner(ethash))
        else
          ethash.sendMiner(MinerProtocol.StopMining)
          log.info("Mining stopped via RPC")
          Right(StopMinerResponse(true))
      }
    }(IO.pure(Left(JsonRpcError.MiningIsNotEthash)))

  /** Returns comprehensive mining status information.
    *
    * Provides a consolidated view of the mining state including:
    *   - Whether the node is actively mining (based on recent activity)
    *   - The coinbase address receiving mining rewards
    *   - Current aggregate hashrate from all connected miners
    *   - Blocks mined count (currently reserved for future implementation)
    *
    * Note: blocksMinedCount is always None in the current implementation. Future versions may track and report this
    * metric.
    */
  def getMinerStatus(req: GetMinerStatusRequest): ServiceResponse[GetMinerStatusResponse] =
    whenEthash(req) { _ =>
      val now = new Date
      val isMining = lastActive.updateAndGet { (e: Option[Date]) =>
        e.filter { time =>
          Duration.between(time.toInstant, now.toInstant).toMillis < jsonRpcConfig.minerActiveTimeout.toMillis
        }
      }.isDefined

      removeObsoleteHashrates(now)
      val currentHashRate = hashRate.map { case (_, (hr, _)) => hr }.sum

      GetMinerStatusResponse(
        isMining = isMining,
        coinbase = coinbaseProvider.get(),
        hashRate = currentHashRate,
        blocksMinedCount = None // Reserved for future implementation - would require tracking mined blocks
      )
    }

  def setEtherbase(req: SetEtherbaseRequest): ServiceResponse[SetEtherbaseResponse] =
    whenEthash(req) { request =>
      coinbaseProvider.update(request.address)
      // a node with notify URLs that now has an etherbase begins to push its work: the start of a worker (B-688)
      pendingSource.etherbaseChanged()
      log.info("Updated miner coinbase to {}", request.address)
      SetEtherbaseResponse(success = true)
    }

  // NOTE This is called from places that guarantee we are running Ethash consensus.
  private def removeObsoleteHashrates(now: Date): Unit =
    hashRate.filterInPlace { case (_, (_, reported)) =>
      Duration.between(reported.toInstant, now.toInstant).toMillis < jsonRpcConfig.minerActiveTimeout.toMillis
    }

  private def reportActive(): Option[Date] =
    val now = new Date()
    externalLastActive.set(Some(now))
    lastActive.updateAndGet(_ => Some(now))

  // Not named `ifEthash` (B-087): that name shadowed the imported `Mining.ifEthash` extension inside this class.
  private[jsonrpc] def whenEthash[Req, Res](req: Req)(f: Req => Res): ServiceResponse[Res] =
    mining.ifEthash[ServiceResponse[Res]](_ => IO.pure(Right(f(req))))(
      IO.pure(Left(JsonRpcError.MiningIsNotEthash))
    )
