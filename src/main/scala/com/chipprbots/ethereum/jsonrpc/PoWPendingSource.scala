package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.http.scaladsl.HttpsConnectionContext
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO
import cats.effect.unsafe.IORuntime
import cats.syntax.parallel.*

import scala.concurrent.duration.FiniteDuration

import com.chipprbots.ethereum.consensus.mining.CoinbaseProvider
import com.chipprbots.ethereum.consensus.pow.PoWMining
import com.chipprbots.ethereum.consensus.pow.WorkNotifier
import com.chipprbots.ethereum.consensus.pow.miners.SettledHeadBuild
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.tls.OutboundTls
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.TransactionPicker
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The pending block of a PoW node (B-624, B-652): the block `eth_getWork` serves and the `pending` tag shows, built on
  * the head from the pool's transactions and the ommers pool's ommers.
  *
  * It works as core-geth's miner worker does (`miner/worker.go`, `newWorkLoop` and `commitWork`):
  *   - a template is built when the node starts and on every new head (`blockTopic`'s `NewBlockImported`), without a
  *     reader asking for it, and the last one built is the pending snapshot, kept until the next is built: `pending`,
  *     `template` and `peek` answer none only before the first build. A reader that comes as the head moves waits
  *     briefly for the build under way and is otherwise given the previous snapshot;
  *   - nothing is built while the node is syncing (`commitWork` returns early while the downloader runs): the snapshot
  *     stays;
  *   - the work notifiers (`mining.notify-urls`) are told of each new template, once (`notifyWork` runs when new work
  *     is made, and not when a miner reads it), and only while the node has an etherbase to give work for;
  *   - the coinbase of the block is the node's etherbase when it has one (chosen by an operator, or the node mines),
  *     and the zero address otherwise: core-geth sets the coinbase only when it mines, and the snapshot it keeps for
  *     `pending` then has none.
  *
  * With `mining.recommit-interval` above 0 a template is also built again when it is that old (core-geth's
  * `--miner.recommit`), on the first read after. The build is made on the head read under its generation and kept only
  * if the head stayed settled for the whole of it (spec 018 B-293, [[SettledHeadBuild]]): on the unified layout a move
  * of the head in place steps it through blocks it may not stay on, and a block built on one of them would be wasted.
  *
  * The block is cached by [[com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator]] as every block it builds
  * is, so `eth_submitWork` finds it there by its header hash.
  *
  * @param blockTopic
  *   where the importer tells of each new head; none (a test) means nothing is built until a reader asks
  * @param syncing
  *   whether the node is syncing, as `eth_syncing` says it
  * @param workNotifyTls
  *   the client context of the `https` work notifiers (spec 030 FR-044)
  * @param snapshotWait
  *   how long a reader waits for the build on a new head before it is given the previous snapshot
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
    runtime: IORuntime,
    blockTopic: Option[TypedActorRef[Topic.Command[NewBlockImported]]] = None,
    syncing: SyncingProbe = SyncingProbe.Never,
    workNotifyTls: HttpsConnectionContext = OutboundTls.pekkoHttpsContext(javax.net.ssl.SSLContext.getDefault),
    snapshotWait: FiniteDuration = PendingSource.SnapshotWait
) extends HeadBoundPendingSource(
      blockchainReader,
      ethash.config.generic.recommitInterval,
      runtime,
      snapshotWait = snapshotWait
    )
    with TransactionPicker:

  override def servesWork: Boolean = true
  override protected def servesLastSnapshot: Boolean = true
  import HeadBoundPendingSource.Built

  override lazy val scheduler: Scheduler = system.toTyped.scheduler

  private val settledHead =
    new SettledHeadBuild(blockchainReader, PoWPendingSource.SettleWaitMillis, SettledHeadBuild.Builds)

  // The work package last told to the notify URLs: a template is new once, and its sealhash is told once (core-geth's
  // notifyWork runs for each new work)
  private val lastNotified = new AtomicReference[ByteString](ByteString.empty)

  /** The etherbase the node gives work for: the one an operator set, in `mining.coinbase` or by `miner_setEtherbase`
    * ([[CoinbaseProvider.ownBlocksEtherbase]]), whether or not the built-in miner runs. None: no etherbase is set (the
    * shipped default counts as none), and core-geth refuses to give work ("Refusing to mine without etherbase").
    */
  def etherbase: Option[Address] = coinbaseProvider.ownBlocksEtherbase(miningEnabled = false)

  // the coinbase of the pending block: the etherbase, else the zero address (core-geth's snapshot has a coinbase only
  // when it mines)
  private def pendingCoinbase: Address = etherbase.getOrElse(Address(0))

  // the block built for an etherbase is not the one to serve once the etherbase is another (miner_setEtherbase)
  override protected def isCurrent(built: Built): Boolean = built.madeFor.forall(_ == pendingCoinbase)

  protected def build: IO[Either[String, Built]] =
    syncing.isSyncing.flatMap {
      // core-geth's commitWork returns early while the downloader syncs: the snapshot stays as it is
      case true  => IO.pure(Left(PoWPendingSource.Syncing))
      case false => buildOnTheHead
    }

  private def buildOnTheHead: IO[Either[String, Built]] =
    settledHead { parent =>
      // read as the build begins: SettledHeadBuild keeps the build only if the head is still on this generation
      val generation = blockchainReader.headGeneration
      val coinbase = pendingCoinbase
      // the ommers and the transactions are those of the parent the build is made on (forge)
      (getOmmersFromPool(parent.hash.value), getTransactionsFromPool).parMapN { case (ommers, pendingTxs) =>
        (
          generation,
          coinbase,
          ethash.blockGenerator.generateBlock(
            parent,
            pendingTxs.pendingTransactions.map(_.stx.tx),
            coinbase,
            ommers.headers,
            None
          )(using blockchainConfig)
        )
      }
    }.map(_.map { case (parent, (generation, coinbase, block)) =>
      Built(parent.hash, generation, block, madeFor = Some(coinbase))
    })

  // core-geth's notifyWork, for each new template and not for each read: the notify URLs are told of the work, once for
  // a sealhash, and only for work that is given (the node has an etherbase)
  override protected def onNewTemplate(built: Built): Unit =
    val notifyUrls = ethash.config.generic.notifyUrls
    // only a template made for the etherbase there is now: one begun before `miner_setEtherbase` was made for the zero
    // address (forge review of B-652)
    if notifyUrls.nonEmpty && built.madeFor.exists(made => etherbase.contains(made)) then
      val work = EthMiningService.workPackage(
        built.block.pendingBlock.block.header,
        blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong
      )
      if lastNotified.getAndSet(work.powHeaderHash) != work.powHeaderHash then
        WorkNotifier.notify(notifyUrls, work, workNotifyTls)(using system)

  private def getOmmersFromPool(parentBlockHash: ByteString): IO[OmmersPool.Ommers] =
    val askTimeout = Timeout(ethash.config.specific.ommerPoolQueryTimeout)
    IO.fromFuture(
      IO(ommersPool.ask[OmmersPool.Ommers](OmmersPool.GetOmmers(parentBlockHash, _))(using askTimeout, scheduler))
    ).handleError { ex =>
      log.error("failed to get ommer, mining block with empty ommers list", ex)
      OmmersPool.Ommers(Nil)
    }

  // core-geth's newWorkLoop: a build when it starts, and one on every new head (with no topic, as in a test, a build is
  // made when a reader asks)
  // spawned under the system guardian, which a classic system (the node's) and a typed one with its own user guardian
  // (a test kit's, which refuses top-level actors from outside) both allow
  blockTopic.foreach { topic =>
    system.toTyped.systemActorOf(
      PoWPendingSource.HeadWatcher(topic, () => headMoved()),
      s"pow-pending-source-heads-${java.util.UUID.randomUUID()}"
    )
    headMoved()
  }

object PoWPendingSource:

  /** How long a build waits for a move of the head to end: pools ask again within a second or so (forge). */
  val SettleWaitMillis: Long = 1000L

  /** Why no template is built: the node is syncing. */
  private[jsonrpc] val Syncing: String = "the node is syncing"

  /** Tells `onHead` of each new head the importer publishes: the head of a move, not the blocks adopted below it. */
  private[jsonrpc] object HeadWatcher:
    def apply(topic: TypedActorRef[Topic.Command[NewBlockImported]], onHead: () => Unit): Behavior[NewBlockImported] =
      Behaviors.setup { ctx =>
        topic ! Topic.Subscribe(ctx.self)
        Behaviors.receiveMessage { event =>
          if event.head then onHead()
          Behaviors.same
        }
      }
