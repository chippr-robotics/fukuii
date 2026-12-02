package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO
import cats.effect.unsafe.IORuntime
import cats.syntax.parallel.*

import scala.concurrent.duration.FiniteDuration

import com.chipprbots.ethereum.consensus.mining.CoinbaseProvider
import com.chipprbots.ethereum.consensus.pow.PoWMining
import com.chipprbots.ethereum.consensus.pow.miners.SettledHeadBuild
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.TransactionPicker
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The pending block of a PoW node (B-624): the block `eth_getWork` serves and the `pending` tag shows, built on the
  * head from the pool's transactions and the ommers pool's ommers, as `eth_getWork` built a block on every call before.
  *
  * It is built again when the head moves, and, with `mining.recommit-interval` above 0, when it is that old:
  * core-geth's `--miner.recommit`, which rebuilds the work to take in the transactions that came since. The build is
  * made on the head read under its generation and kept only if the head stayed settled for the whole of it (spec 018
  * B-293, [[SettledHeadBuild]]): on the unified layout a move of the head in place steps it through blocks it may not
  * stay on, and a block built on one of them would be wasted.
  *
  * The block is cached by [[com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator]] as every block it builds
  * is, so `eth_submitWork` finds it there by its header hash.
  */
final class PoWPendingSource(
    blockchainReader: BlockchainReader,
    ethash: PoWMining,
    ommersPool: TypedActorRef[OmmersPool.Command],
    val pendingTransactionsManager: TypedActorRef[PendingTransactionsManager.Command],
    val getTransactionFromPoolTimeout: FiniteDuration,
    coinbaseProvider: CoinbaseProvider,
    system: ActorSystem,
    blockchainConfig: BlockchainConfig,
    runtime: IORuntime
) extends HeadBoundPendingSource(blockchainReader, ethash.config.generic.recommitInterval, runtime)
    with TransactionPicker:

  override def servesWork: Boolean = true
  import HeadBoundPendingSource.Built

  override lazy val scheduler: Scheduler = system.toTyped.scheduler

  private val settledHead =
    new SettledHeadBuild(blockchainReader, PoWPendingSource.SettleWaitMillis, SettledHeadBuild.Builds)

  protected def build: IO[Either[String, Built]] =
    settledHead { parent =>
      // read as the build begins: SettledHeadBuild keeps the build only if the head is still on this generation
      val generation = blockchainReader.headGeneration
      // the ommers and the transactions are those of the parent the build is made on (forge)
      (getOmmersFromPool(parent.hash.value), getTransactionsFromPool).parMapN { case (ommers, pendingTxs) =>
        generation -> ethash.blockGenerator.generateBlock(
          parent,
          pendingTxs.pendingTransactions.map(_.stx.tx),
          coinbaseProvider.get(),
          ommers.headers,
          None
        )(using blockchainConfig)
      }
    }.map(_.map { case (parent, (generation, block)) => Built(parent.hash, generation, block) })

  private def getOmmersFromPool(parentBlockHash: ByteString): IO[OmmersPool.Ommers] =
    val askTimeout = Timeout(ethash.config.specific.ommerPoolQueryTimeout)
    IO.fromFuture(
      IO(ommersPool.ask[OmmersPool.Ommers](OmmersPool.GetOmmers(parentBlockHash, _))(using askTimeout, scheduler))
    ).handleError { ex =>
      log.error("failed to get ommer, mining block with empty ommers list", ex)
      OmmersPool.Ommers(Nil)
    }

object PoWPendingSource:

  /** How long a build waits for a move of the head to end: pools ask again within a second or so (forge). */
  val SettleWaitMillis: Long = 1000L
