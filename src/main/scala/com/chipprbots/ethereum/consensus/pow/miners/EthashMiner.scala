package com.chipprbots.ethereum.consensus.pow.miners

import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.Future
import scala.util.Random

import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.mining.CoinbaseProvider
import com.chipprbots.ethereum.consensus.pow.EthashUtils
import com.chipprbots.ethereum.consensus.pow.PoWBlockCreator
import com.chipprbots.ethereum.consensus.pow.PoWMiningCoordinator
import com.chipprbots.ethereum.consensus.pow.PoWMiningCoordinator.CoordinatorProtocol
import com.chipprbots.ethereum.consensus.pow.miners.MinerProtocol.*
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.jsonrpc.EthMiningService
import com.chipprbots.ethereum.utils.BigIntExtensionMethods.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ByteStringUtils
import com.chipprbots.ethereum.utils.ByteUtils
import com.chipprbots.ethereum.utils.Logger

/** Implementation of Ethash CPU mining worker. Could be started by switching configuration flag "mining.mining-enabled"
  * to true Implementation explanation at https://eth.wiki/concepts/ethash/ethash
  *
  * It seals the node's one template (B-626): the block the pending source builds on the head, which `eth_getWork`
  * serves and the `pending` tag shows. core-geth's worker hands the block it committed to its sealer (`miner/worker.go`
  * `taskLoop` → `engine.Seal`), the same block its remote sealer gives as work; the built-in miner built a block of its
  * own, with another coinbase and another timestamp, beside the template. The pending source builds on a settled head
  * (spec 018 B-293), on the node's etherbase, and builds nothing while the node syncs.
  *
  * @param work
  *   the template to seal now: the pending source's `work`, a block on the head now for the node's etherbase, or why
  *   there is none
  * @param etherbase
  *   the etherbase an operator chose, if any: the template is sealed only if it was made for it
  */
class EthashMiner(
    dagManager: EthashDAGManager,
    blockCreator: PoWBlockCreator,
    syncController: TypedActorRef[com.chipprbots.ethereum.blockchain.sync.SyncController.Command],
    ethMiningService: EthMiningService,
    work: () => IO[Either[String, PendingBlockAndState]],
    etherbase: () => Option[Address]
)(implicit scheduler: IORuntime)
    extends Miner
    with Logger:

  import EthashMiner.*

  def processMining(
      bestBlock: Block
  )(implicit blockchainConfig: BlockchainConfig): Future[CoordinatorProtocol] =
    work()
      .map {
        case Left(why) =>
          // before the nonce search, so no work is lost (forge): the coordinator waits for a turn
          PoWMiningCoordinator.NoTemplate(why)
        case Right(PendingBlockAndState(PendingBlock(block, _), _)) =>
          sealable(block, etherbase()) match
            case Some(why) => PoWMiningCoordinator.NoTemplate(why)
            case None =>
              log.debug("Mining block {} on parent {}", block.number, bestBlock.number)
              minedOn(block)
      }
      .handleError { ex =>
        log.error("Error occurred while mining: ", ex)
        // B-428: told apart from a search that found no nonce, so the coordinator backs off before the next round
        PoWMiningCoordinator.MiningFailed(ex.toString)
      }
      .unsafeToFuture()

  private def minedOn(block: Block)(implicit blockchainConfig: BlockchainConfig): CoordinatorProtocol =
    val (startTime, miningResult) = doMining(block.header.number.toLong, block)
    val elapsedNanos = System.nanoTime() - startTime
    submitHashRate(ethMiningService, elapsedNanos, miningResult)
    handleMiningResult(miningResult, syncController, block, elapsedNanos / 1_000_000L)

  private def doMining(blockNumber: Long, block: Block)(implicit
      blockchainConfig: BlockchainConfig
  ): (Long, MiningResult) =
    val epoch =
      EthashUtils.epoch(blockNumber, blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong)
    val (dag, dagSize) = dagManager.calculateDagSize(blockNumber, epoch)
    val headerHash = crypto.kec256(BlockHeader.getEncodedWithoutNonce(block.header))
    val startTime = System.nanoTime()
    val mineResult =
      mineEthash(headerHash, block.header.difficulty.value, dagSize, dag, blockCreator.miningConfig.mineRounds)
    (startTime, mineResult)

  private def mineEthash(
      headerHash: Array[Byte],
      difficulty: BigInt,
      dagSize: Long,
      dag: MappedDag,
      numRounds: Int
  ): MiningResult =
    val initNonce = BigInt(NumBits, new Random())

    (0 to numRounds).iterator
      .map { round =>
        val nonce = (initNonce + round) % MaxNounce
        val nonceBytes = ByteUtils.padLeft(ByteString(nonce.toUnsignedByteArray), 8)
        val pow = EthashUtils.hashimoto(headerHash, nonceBytes.toArray[Byte], dagSize, dag.item)
        (EthashUtils.checkDifficulty(difficulty, pow), pow, nonceBytes, round)
      }
      .collectFirst { case (true, pow, nonceBytes, n) => MiningSuccessful(n + 1, pow.mixHash, nonceBytes) }
      .getOrElse(MiningUnsuccessful(numRounds))

object EthashMiner:
  final val BlockForgerDispatcherId = "fukuii.async.dispatchers.block-forger"

  /** Why `template` is not sealed, if it is not (B-626, B-648): no etherbase is chosen (core-geth: "Refusing to mine
    * without etherbase"), or the template was made for another coinbase (a `miner_setEtherbase` that came after it was
    * built).
    */
  def sealable(template: Block, etherbase: Option[Address]): Option[String] =
    etherbase match
      case None => Some(NoEtherbase)
      // the zero address is no etherbase (core-geth: "Refusing to mine without etherbase"); a template paying it is the
      // pending block of the readers of `pending`, never sealed
      case Some(base) if base == CoinbaseProvider.ZeroAddress => Some(NoEtherbase)
      case Some(base) if template.header.beneficiary != base.bytes =>
        Some(
          s"the template was made for coinbase ${ByteStringUtils.hash2string(template.header.beneficiary)} and the " +
            s"etherbase is now $base"
        )
      case Some(_) => None

  /** Why the built-in miner does not mine with no etherbase chosen. */
  final val NoEtherbase: String =
    "no etherbase is chosen: refusing to mine without etherbase (set mining.coinbase, or miner_setEtherbase)"

  // scalastyle:off magic.number
  final val MaxNounce: BigInt = BigInt(2).pow(64) - 1

  final val NumBits: Int = 64

  final val DagFilePrefix: ByteString = ByteString(Array(0xfe, 0xca, 0xdd, 0xba, 0xad, 0xde, 0xe1, 0xfe).map(_.toByte))
