package com.chipprbots.ethereum.jsonrpc

import java.time.Duration
import java.util.Date
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.util.ByteString

import cats.effect.IO

import scala.annotation.unused
import scala.collection.concurrent.Map as ConcurrentMap
import scala.collection.concurrent.TrieMap

import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.mining.CoinbaseProvider
import com.chipprbots.ethereum.consensus.mining.Mining
import com.chipprbots.ethereum.consensus.mining.ifEthash
import com.chipprbots.ethereum.consensus.pow.EthashUtils
import com.chipprbots.ethereum.consensus.pow.PoWMiningMetrics
import com.chipprbots.ethereum.consensus.pow.WorkNotifier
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
import com.chipprbots.ethereum.utils.Logger

object EthMiningService:

  /** What `eth_getWork` answers while the head is moved and no block could be built on a settled one (spec 018 B-293):
    * geth's and core-geth's words for work not there yet, which pool software takes as passing.
    */
  val NoWorkYet: String = "no mining work available yet"

  /** Why there is no work on a node whose pending block is not proof-of-work (an Engine-API node). */
  private[jsonrpc] val NoProofOfWork: String = "this node's pending block is not proof-of-work"

  private val Two256: BigInt = BigInt(2).pow(256)

  /** The boundary of `eth_getWork`'s third element, 2^256 / difficulty, as 32 bytes: core-geth's
    * `common.BytesToHash(new(big.Int).Div(two256, diff).Bytes())` (consensus/ethash/sealer.go makeWork), left-padded
    * with zeros, and cropped from the left above 32 bytes as `BytesToHash` does (spec 031 Phase 0, D-3).
    */
  def workTarget(difficulty: BigInt): ByteString =
    val bytes = ByteString(ByteUtils.bigIntToUnsignedByteArray(Two256 / difficulty))
    ByteUtils.padLeft(bytes, 32).takeRight(32)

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
  * transactions and the ommers pool's ommers are the source's, which builds it once for a head.
  */
class EthMiningService(
    blockchainReader: BlockchainReader,
    mining: Mining,
    jsonRpcConfig: JsonRpcConfig,
    syncingController: TypedActorRef[SyncController.Command],
    configBuilder: BlockchainConfigBuilder,
    coinbaseProvider: CoinbaseProvider,
    system: ActorSystem,
    pendingSource: PendingSource,
    workNotifyTls: org.apache.pekko.http.scaladsl.HttpsConnectionContext =
      com.chipprbots.ethereum.tls.OutboundTls.pekkoHttpsContext(javax.net.ssl.SSLContext.getDefault)
) extends Logger:
  import configBuilder.*
  import EthMiningService.*

  val hashRate: ConcurrentMap[ByteString, (BigInt, Date)] = new TrieMap[ByteString, (BigInt, Date)]()
  val lastActive = new AtomicReference[Option[Date]](None)

  // The work package last told to the notify URLs: the work is one block for a head now, and a miner that asks again
  // is given the same one, which is not told again (core-geth's notifyWork runs once for each new work)
  private val lastNotified = new AtomicReference[ByteString](ByteString.empty)

  def getMining(@unused req: GetMiningRequest): ServiceResponse[GetMiningResponse] =
    mining.ifEthash[ServiceResponse[GetMiningResponse]] { ethash =>
      val externalActive = lastActive.updateAndGet { (e: Option[Date]) =>
        e.filter { time =>
          Duration.between(time.toInstant, (new Date).toInstant).toMillis < jsonRpcConfig.minerActiveTimeout.toMillis
        }
      }.isDefined
      // B-279: the built-in miner's own state, at once, not only "an external miner asked for work recently", which
      // lagged a start or a stop by minerActiveTimeout.
      IO.pure(Right(GetMiningResponse(externalActive || (ethash.hasInternalMiner && PoWMiningMetrics.isMinerRunning))))
    }(IO.pure(Left(JsonRpcError.MiningIsNotEthash)))

  def getWork(req: GetWorkRequest): ServiceResponse[GetWorkResponse] = workFor(req)

  def submitWork(req: SubmitWorkRequest): ServiceResponse[SubmitWorkResponse] = workSubmitted(req)

  // The work is the pending block (B-624; core-geth: the block handed to `Seal` is the worker's pending block): the one
  // block built on the head, which the `pending` tag shows too. Built once for a head, and again after
  // `mining.recommit-interval` where that is set, not on every call. `eth_submitWork` finds it in the generator's cache
  // by its header hash, as it found each of the blocks built on every call. How it is built on the head read under its
  // generation (spec 018 B-293) is the source's.
  private def workFor(@unused req: GetWorkRequest): ServiceResponse[GetWorkResponse] =
    mining.ifEthash { ethash =>
      PoWMiningMetrics.recordGetWork()
      reportActive()
      // An Engine-API (proof-of-stake) node runs on the PoW mining infrastructure (its `mining` is Ethash's), but its
      // pending block is a proof-of-stake block (B-624, EnginePendingSource): there is no work to seal, and go-ethereum
      // has no eth_getWork after the merge. Answered before anything is built (beacon review), as such a node answered
      // before it had a pending block.
      val template =
        if pendingSource.servesWork then pendingSource.template
        else IO.pure(Left(EthMiningService.NoProofOfWork))
      template
        .map {
          case Left(EthMiningService.NoProofOfWork) =>
            Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
          case Left(why) =>
            log.info("No work is given: {}", why)
            Left(JsonRpcError.LogicError(EthMiningService.NoWorkYet))
          case Right(PendingBlockAndState(pb, _)) =>
            val powHeaderHash = ByteString(kec256(BlockHeader.getEncodedWithoutNonce(pb.block.header)))
            val dagSeed = EthashUtils
              .seed(
                pb.block.header.number.value.toLong,
                blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong
              )
            val target = EthMiningService.workTarget(pb.block.header.difficulty.value)
            val blockNumber = pb.block.header.number.value
            val workResponse = GetWorkResponse(powHeaderHash, dagSeed, target, blockNumber)
            // only for work that is kept, and that is new
            val notifyUrls = ethash.config.generic.notifyUrls
            if notifyUrls.nonEmpty && lastNotified.getAndSet(powHeaderHash) != powHeaderHash then
              WorkNotifier.notify(
                notifyUrls,
                WorkNotifier.WorkPackage(powHeaderHash, dagSeed, target, blockNumber),
                workNotifyTls
              )(using system)
            Right(workResponse)
        }
        .handleErrorWith {
          // only the missing best block (forge): another fault of the build is raised as it was
          case _: com.chipprbots.ethereum.consensus.pow.miners.SettledHeadBuild.NoBestBlock =>
            log.error("Getting current best block failed")
            IO.pure(Left(JsonRpcError.InternalError))
          case other => IO.raiseError(other)
        }
    }(IO.pure(Left(JsonRpcError.MiningIsNotEthash)))

  private def workSubmitted(req: SubmitWorkRequest): ServiceResponse[SubmitWorkResponse] =
    mining.ifEthash[ServiceResponse[SubmitWorkResponse]] { ethash =>
      reportActive()
      IO {
        ethash.blockGenerator.getPrepared(req.powHeaderHash) match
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
                  syncingController ! SyncController.WrappedSyncProtocol(
                    SyncProtocol.MinedBlock(block.copy(header = sealedHeader))
                  )
                  PoWMiningMetrics.recordBlockMined(0L) // duration tracked at coordinator level
                  Right(SubmitWorkResponse(true))
          case _ =>
            Right(SubmitWorkResponse(false))
      }
    }(IO.pure(Left(JsonRpcError.MiningIsNotEthash)))

  def getCoinbase(@unused req: GetCoinbaseRequest): ServiceResponse[GetCoinbaseResponse] =
    IO.pure(Right(GetCoinbaseResponse(coinbaseProvider.get())))

  def submitHashRate(req: SubmitHashRateRequest): ServiceResponse[SubmitHashRateResponse] =
    ifEthash(req) { req =>
      reportActive()
      val now = new Date
      removeObsoleteHashrates(now)
      hashRate.put(req.id, req.hashRate -> now)
      PoWMiningMetrics.updateHashrate(hashRate.map { case (_, (hr, _)) => hr }.sum)
      SubmitHashRateResponse(true)
    }

  def getHashRate(req: GetHashRateRequest): ServiceResponse[GetHashRateResponse] =
    ifEthash(req) { _ =>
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
        else
          ethash.sendMiner(MinerProtocol.StartMining)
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
    ifEthash(req) { _ =>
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
    ifEthash(req) { request =>
      coinbaseProvider.update(request.address)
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
    lastActive.updateAndGet(_ => Some(now))

  private[jsonrpc] def ifEthash[Req, Res](req: Req)(f: Req => Res): ServiceResponse[Res] =
    mining.ifEthash[ServiceResponse[Res]](_ => IO.pure(Right(f(req))))(
      IO.pure(Left(JsonRpcError.MiningIsNotEthash))
    )
