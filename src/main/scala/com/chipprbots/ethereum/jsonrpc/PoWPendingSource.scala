package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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

import scala.concurrent.duration.*

import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.mining.CoinbaseProvider
import com.chipprbots.ethereum.consensus.pow.PoWMining
import com.chipprbots.ethereum.consensus.pow.WorkNotifier
import com.chipprbots.ethereum.consensus.pow.blocks.TimestampedBlockGenerator
import com.chipprbots.ethereum.consensus.pow.miners.SettledHeadBuild
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.tls.OutboundTls
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.TransactionPicker
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.FenceState

/** The pending block of a PoW node (B-624, B-652): the block `eth_getWork` serves and the `pending` tag shows, built on
  * the head from the pool's transactions and the ommers pool's ommers.
  *
  * It works as core-geth's miner worker does (`miner/worker.go`, `newWorkLoop`, `mainLoop` and `commitWork`):
  *   - a template is built when the node starts and on every new head (`blockTopic`'s `NewBlockImported`), without a
  *     reader asking for it, and the last one built is the pending snapshot, kept until the next is built: `pending`,
  *     `template` and `peek` answer none only before the first build. A reader that comes as the head moves waits
  *     briefly for the build under way and is otherwise given the previous snapshot;
  *   - nothing is built while the node is syncing (`commitWork` returns early while the downloader runs), and no reader
  *     begins a build then either: the snapshot is let go at the first refusal, as it holds the state it was built on
  *     and is stale (B-657), and `pending` answers none, at once, until the node is not syncing (B-640);
  *   - the pool's new transactions are built into the template again (`pendingTxTopic`). While work is served (an
  *     `eth_getWork` read within `miner-active-timeout`, the built-in miner mining, or notify URLs and an etherbase, as
  *     [[servingWork]] has it: core-geth's `isRunning`) that is done at the recommit interval,
  *     `mining.recommit-interval` (core-geth's `--miner.recommit`, 2 s, not less than 1 s), and only if transactions
  *     were announced since the template began, with the template's timestamp and so its difficulty (B-627). While it
  *     is not it is done so that a reader of `pending` sees them (core-geth's `mainLoop` applies each batch to its
  *     pending block), at most once in [[PoWPendingSource.PendingRefreshGap]] (B-650);
  *   - every block built on a head has the timestamp of the first (B-681): core-geth's `newWorkLoop` reads the clock
  *     when a head comes (or the worker starts) and hands that `timestamp` to every commit on it, so that the template
  *     built again for new transactions, after the block was let go (B-659) or for another etherbase, and the one a
  *     reader builds, all have the first's difficulty. A new head takes the clock's second, and no block is dated at or
  *     before its parent (B-671);
  *   - the clock's second is taken again when work serving begins (B-688), as core-geth's worker does on `startCh`:
  *     when the built-in miner is started (`miner_start`), when `miner_setEtherbase` makes a node with notify URLs push
  *     its work, and when a miner reads `eth_getWork` where none was served for `miner-active-timeout` (and the head's
  *     timestamp is a second old or more). The block kept is then built again, and the notify URLs are told of it;
  *   - a build that fails is remembered for a second, for the head it was made on, so that the readers that come
  *     meanwhile are answered as it was and do not each begin one that fails the same way (B-644);
  *   - the work notifiers (`mining.notify-urls`) are told of each new template, once (`notifyWork` runs when new work
  *     is made, and not when a miner reads it), and only while the node has an etherbase to give work for; a node with
  *     notify URLs and an etherbase serves work to a miner that only listens to them, recommits included (B-672);
  *   - the coinbase of the block is the node's etherbase when it has one (chosen by an operator, or the node mines),
  *     and the zero address otherwise: core-geth sets the coinbase only when it mines, and the snapshot it keeps for
  *     `pending` then has none.
  *
  * The build is made on the head read under its generation and kept only if the head stayed settled for the whole of it
  * (spec 018 B-293, [[SettledHeadBuild]]): on the unified layout a move of the head in place steps it through blocks it
  * may not stay on, and a block built on one of them would be wasted.
  *
  * The block is cached by [[com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator]] as every block it builds
  * is, so `eth_submitWork` finds it there by its header hash, for as long as work on it can be taken (B-637).
  *
  * @param blockTopic
  *   where the importer tells of each new head; none (a test) means nothing is built until a reader asks
  * @param syncing
  *   whether the node is syncing, as `eth_syncing` says it
  * @param workNotifyTls
  *   the client context of the `https` work notifiers (spec 030 FR-044)
  * @param snapshotWait
  *   how long a reader waits for the build on a new head before it is given the previous snapshot
  * @param pendingTxTopic
  *   where the pool tells of each transaction it takes in; none (a test) means no template is built again for new
  *   transactions
  * @param pendingRefreshGap
  *   the least time between two builds for new transactions while no miner works on the template
  * @param nanoTime
  *   the clock of the age of a template and of how long a miner counts as active
  * @param builtInMinerRuns
  *   whether the built-in miner is mining, where that is not what its coordinator records (a test)
  * @param fence
  *   the node's fence (spec 023 S5b-2): while it is up nothing is built or served, as while the node syncs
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
    snapshotWait: FiniteDuration = PendingSource.SnapshotWait,
    pendingTxTopic: Option[TypedActorRef[Topic.Command[NewPendingTransaction]]] = None,
    pendingRefreshGap: FiniteDuration = PoWPendingSource.PendingRefreshGap,
    nanoTime: () => Long = () => System.nanoTime(),
    builtInMinerRuns: Option[() => Boolean] = None,
    fence: FenceState = FenceState.Never
) extends HeadBoundPendingSource(
      blockchainReader,
      Duration.Zero,
      runtime,
      snapshotWait = snapshotWait,
      nanoTime = nanoTime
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

  // core-geth's `newWorkLoop` takes the recommit interval as it is given, and not less than its `minRecommitInterval`
  private val recommit: FiniteDuration =
    PoWPendingSource.recommitIntervalOf(ethash.config.generic.recommitInterval)
  if recommit != ethash.config.generic.recommitInterval then
    log.warn(
      "Sanitizing miner recommit interval: provided={} updated={}",
      ethash.config.generic.recommitInterval,
      recommit
    )

  // The pool announcements seen, core-geth's `w.newTxs` as a count that only grows: a template carries the count it
  // began under, and the pool has announced more since if the count is higher
  private val newTxs = new AtomicLong(0L)

  // a round of building the template again for new transactions is under way
  private val txRebuildScheduled = new AtomicBoolean(false)

  // when an external miner was last given work, and for how long it counts as active
  private val minerSeen = new AtomicReference[Option[PoWPendingSource.MinerSeen]](None)

  // The timestamp of the first block built on the head, core-geth's `timestamp` of `newWorkLoop` (B-681): set when a
  // head comes and by the first build on it, and kept through every build on that head, whatever the reason (the block
  // let go, the etherbase changed, new transactions, the recommit). It is the timestamp the generator gave the first
  // block, so one already past its parent's (B-671).
  private val headTimestamp = new AtomicReference[Option[PoWPendingSource.HeadTimestamp]](None)

  // How many times work serving began since the source did (B-688): the miner was started, an etherbase made the node
  // push its work, a miner came when none was served. A block built under an earlier count is not the one to serve
  // (see isCurrent), and the head's timestamp of an earlier count is not taken.
  private val workStarts = new AtomicLong(0L)

  /** An `eth_getWork` was answered: a miner works on the template, for `activeFor`. A miner that comes when work was
    * not served (the first one, or the first after the last one's `activeFor` lapsed) begins the serving, as the start
    * of core-geth's worker does (B-688): the template it is given has the clock's timestamp, and not the one of the
    * head's first block, however long ago that was (see [[refreshStaleTimestamp]]).
    */
  override def minerActive(activeFor: FiniteDuration): Unit =
    val now = nanoTime()
    // atomic, so that of two miners that come together only the first finds none served
    val before = minerSeen.getAndSet(Some(PoWPendingSource.MinerSeen(now, activeFor)))
    if !(servedWithoutPolling || before.exists(seen => now - seen.at < seen.window.toNanos)) then
      refreshStaleTimestamp(now)

  /** Whether work is served, core-geth's `isRunning`: the built-in miner is mining, an external miner has been given
    * work lately (`eth_getWork`), or the node pushes its work to `mining.notify-urls` (B-672).
    */
  private[jsonrpc] def servingWork: Boolean =
    servedWithoutPolling || minerSeen.get.exists(seen => nanoTime() - seen.at < seen.window.toNanos)

  // work is served whether or not a miner reads `eth_getWork`: the built-in miner mines, or the node pushes its work
  private def servedWithoutPolling: Boolean =
    pushesWork || builtInMinerRuns.fold(ethash.hasInternalMiner && ethash.isMinerRunning)(runs => runs())

  /** Whether the node pushes the work it makes to miners that never read `eth_getWork` (B-672): it has notify URLs and
    * an etherbase to give work for. core-geth's `notifyWork` posts each new work to its `--miner.notify` endpoints, the
    * recommits included, so a miner that only listens is served as one that polls: the template is built again at the
    * recommit interval, and each such template is pushed. A node with URLs and no etherbase gives no work
    * ([[etherbase]]), and pushes none.
    */
  private def pushesWork: Boolean = ethash.config.generic.notifyUrls.nonEmpty && etherbase.isDefined

  /** The etherbase the node gives work for: the one an operator set, in `mining.coinbase` or by `miner_setEtherbase`
    * ([[CoinbaseProvider.workEtherbase]]), whether or not the built-in miner runs. None: no etherbase is set (the
    * shipped default and the zero address count as none), and core-geth refuses to give work ("Refusing to mine without
    * etherbase").
    */
  def etherbase: Option[Address] = coinbaseProvider.workEtherbase

  // whether the node pushed its work when it started, or when an etherbase was last set: that beginning is the start of
  // a worker for the miners that only listen to the notify URLs (B-688)
  private val wasPushing = new AtomicBoolean(pushesWork)

  // the coinbase of the pending block: the etherbase, else the zero address (core-geth's snapshot has a coinbase only
  // when it mines)
  private def pendingCoinbase: Address = etherbase.getOrElse(Address(0))

  // the block built for an etherbase is not the one to serve once the etherbase is another (miner_setEtherbase), nor
  // once work serving began again (B-688)
  override protected def isCurrent(built: Built): Boolean =
    built.madeFor.forall(_ == pendingCoinbase) && built.epoch == workStarts.get

  /** `miner_start` (B-688): core-geth's `worker.start` sends `startCh`, whose handler is that of a new head: the
    * clock's timestamp and a commit at once. So here: the head's timestamp is not taken again, the block kept is not
    * the one to serve, and a block is built, and told to the work notifiers.
    */
  override def minerStarted(): Unit = workStarted()

  /** `miner_setEtherbase` (B-688): where it makes a node with `mining.notify-urls` push its work, for want of an
    * etherbase until now, that is the start of a worker for the miners that listen to the URLs, and it is as
    * `miner_start`. An etherbase set on a node that served work already changes the block's coinbase only, with the
    * head's timestamp (B-681), as it does in core-geth.
    */
  override def etherbaseChanged(): Unit =
    val pushes = pushesWork
    if wasPushing.getAndSet(pushes) != pushes && pushes then workStarted()

  // The start of the worker: the count moves, and with it the head's timestamp is no longer the one to take, and the
  // block kept is no longer the one to serve; the build on the head is begun, and takes the clock's second.
  private def workStarted(): Unit =
    workStarts.incrementAndGet()
    headMoved()

  /** The clock's second for the block a miner is given, when it comes to a source that served none (B-688). The count
    * moves, so that the head's timestamp is not taken and the block built with it is not the one to serve, unless that
    * timestamp was fixed less than [[PoWPendingSource.TimestampStaleAfter]] ago: it is then the clock's second as it
    * is, and a block built again would carry it. The build is the call for work that follows, which waits for it.
    */
  private def refreshStaleTimestamp(now: Long): Unit =
    val epoch = workStarts.get
    val stale = headTimestamp.get
      .filter(_.epoch == epoch)
      .exists(h => now - h.fixedAt >= PoWPendingSource.TimestampStaleAfter.toNanos)
    // the count is moved from the one read, so that of two miners that come together only one moves it
    if stale then
      workStarts.compareAndSet(epoch, epoch + 1)
      ()

  // core-geth's commitWork returns early while the downloader syncs: no build is begun, for a head or for a reader, and
  // the block kept is let go (B-640, B-657). The fence (spec 023 S5b-2) refuses first, without asking the sync: no
  // build for a head, a reader, a recommit or the notify URLs.
  override protected def refusal: IO[Option[String]] =
    refusedOutright match
      case Some(fenced) => IO.pure(Some(fenced))
      case None         => syncing.isSyncing.map(isSyncing => Option.when(isSyncing)(PoWPendingSource.Syncing))

  // The block kept is let go on a refusal. For the fence too: it is no work to give while fenced (a fenced head does not
  // move, so it would stay "fresh"), and on the unified layout it would hold its state layer for the whole fence. The
  // first read after the unfence builds one on the head as it is then.
  override protected def refusalDropsLastBlock: Boolean = true

  // Spec 023 S5b-2: while the node is fenced no block is served, not even the one kept: eth_getWork answers that there
  // is no work, the built-in miner finds no template, and `pending` answers none, as while it syncs.
  override protected def refusedOutright: Option[String] =
    Option.when(fence.isFenced)(PoWPendingSource.Fenced)

  // a block for a reader, or for a head: it is told to the work notifiers
  protected def build: IO[Either[String, Built]] = buildOnTheHead(announce = true)

  // core-geth's recommit; the block is told to the work notifiers only where work is served, and is otherwise made for
  // the readers of `pending`
  override protected def rebuild: IO[Either[String, Built]] =
    IO.defer(buildOnTheHead(announce = servingWork))

  // Every block built on a head takes the head's timestamp once there is one, as every commit of core-geth's
  // `newWorkLoop` does (B-681): a block built again after `discard` or an etherbase change took the clock's second, and
  // so a difficulty other than the one the miners were given.
  private def buildOnTheHead(announce: Boolean): IO[Either[String, Built]] =
    IO.defer {
      // read before the pool is asked: a transaction announced after it may not be in this block
      val mark = newTxs.get
      // read before the head's timestamp is: the timestamp of an earlier count is not used (B-688)
      val epoch = workStarts.get
      settledHead { parent =>
        // read as the build begins: SettledHeadBuild keeps the build only if the head is still on this generation
        val generation = blockchainReader.headGeneration
        val coinbase = pendingCoinbase
        // the timestamp of the first block built on this head since work serving began, if one was; the generator raises
        // it to past the parent's where it is not (B-671), which the one it gave the first block is already
        val timestamp: Option[Timestamp] =
          headTimestamp.get.filter(h => h.parent == parent.hash && h.epoch == epoch).map(_.at)
        // the ommers and the transactions are those of the parent the build is made on (forge)
        (getOmmersFromPool(parent.hash.value), getTransactionsFromPool).parTupled.flatMap { case (ommers, pendingTxs) =>
          // The build executes the block and reads the node's stores, and waits on them (the state layers' locks, the
          // disk): on a blocking thread, not on a thread of the compute pool that block import and every other effect
          // of the node share (B-660), as the Engine API's pending build runs (`EngineApiService.buildPendingBlock`).
          IO.blocking(
            (
              generation,
              coinbase,
              generate(parent, pendingTxs.pendingTransactions.map(_.stx.tx), coinbase, ommers.headers, timestamp)
            )
          )
        }
      }.map(_.map { case (parent, (generation, coinbase, block)) =>
        // only a block kept fixes the head's timestamp: the first one kept on it, the clock's, and the others its own
        fixTimestamp(parent.hash, block.pendingBlock.block.header.unixTimestamp, epoch)
        Built(
          parent.hash,
          generation,
          block,
          madeFor = Some(coinbase),
          poolMark = mark,
          announce = announce,
          epoch = epoch
        )
      })
    }

  // The head `parent` has the timestamp `at` for every block built on it from now on, under the count `epoch`, unless it
  // has one already: one of the same count or a later is kept, so that a build begun before work serving began and ended
  // after it does not give the old timestamp back (B-688).
  private def fixTimestamp(parent: BlockHash, at: Timestamp, epoch: Long): Unit =
    headTimestamp.updateAndGet(
      _.filter(h => h.parent == parent && h.epoch >= epoch)
        .orElse(Some(PoWPendingSource.HeadTimestamp(parent, at, epoch, nanoTime())))
    )
    ()

  /** The importer told of a new head, or the source began: the next block built is the first on a head, and takes the
    * clock's second (core-geth's `newWorkLoop` reads the clock when a head comes), and the build on it begins.
    */
  private def newHead(): Unit =
    headTimestamp.set(None)
    headMoved()

  // with the timestamp given, where the generator can take one, and the clock's otherwise
  private def generate(
      parent: Block,
      transactions: Seq[SignedTransaction],
      coinbase: Address,
      ommers: Seq[BlockHeader],
      timestamp: Option[Timestamp]
  ): PendingBlockAndState =
    (timestamp, ethash.blockGenerator) match
      case (Some(at), generator: TimestampedBlockGenerator) =>
        generator.generateBlockAt(parent, transactions, coinbase, ommers, None, at)(using blockchainConfig)
      case (_, generator) =>
        generator.generateBlock(parent, transactions, coinbase, ommers, None)(using blockchainConfig)

  // core-geth's notifyWork, for each new template and not for each read: the notify URLs are told of the work, once for
  // a sealhash, and only for work that is given (the node has an etherbase)
  override protected def onNewTemplate(built: Built): Unit =
    // transactions announced while this block was built may not be in it
    scheduleTxRebuild()
    val notifyUrls = ethash.config.generic.notifyUrls
    // only a template made for the etherbase there is now: one begun before `miner_setEtherbase` was made for the zero
    // address (forge review of B-652)
    if built.announce && notifyUrls.nonEmpty && built.madeFor.exists(made => etherbase.contains(made)) then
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

  /** How long the template kept is left as it is before it is built again for the transactions announced since it
    * began: at the recommit interval while a miner works on it, core-geth's `newWorkLoop` timer, and at the bounded
    * rate of the refresh of the pending block while none does.
    */
  private def refreshGap: FiniteDuration = if servingWork then recommit else pendingRefreshGap

  /** How many transactions the pool has announced to this source since it began. */
  private[jsonrpc] def poolAnnouncements: Long = newTxs.get

  /** The pool took in a transaction (core-geth's `txsCh`): a round of building the template again is begun, unless one
    * is under way.
    */
  private def txArrived(): Unit =
    newTxs.incrementAndGet()
    scheduleTxRebuild()

  private def scheduleTxRebuild(): Unit =
    if txRebuildScheduled.compareAndSet(false, true) then
      // a fault outside the build (reading the head at shutdown, a storage fault) must not leave the round claimed, or no
      // recommit or refresh would run again (forge review)
      txRebuilds
        .handleErrorWith(fault =>
          IO(log.warn("The pending block's rebuild round failed", fault)) *> IO(txRebuildScheduled.set(false))
        )
        .unsafeRunAndForget()(using runtime)

  /** How long until the template kept is built again, when it stands on the head and the pool has announced
    * transactions since it began (core-geth's recommit timer fires only when `newTxs > 0`); none when there is nothing
    * to build for.
    */
  private def untilTxRebuild: Option[FiniteDuration] =
    keptOnTheHead.collect {
      case (built, age) if newTxs.get > built.poolMark => (refreshGap - age).max(Duration.Zero)
    }

  // One round: wait for the time left, build again, and look again, until there is nothing to build for. A build that
  // makes no block (the node is syncing, the head is not settled, the build failed) is not tried again before its
  // failure is forgotten, so that the round does not spin on a failure it is told of.
  private def txRebuilds: IO[Unit] =
    IO(untilTxRebuild).flatMap {
      case Some(wait) if wait > Duration.Zero => IO.sleep(wait) >> txRebuilds
      case Some(_) =>
        rebuildKept().attempt.flatMap {
          case Right(Right(_)) => txRebuilds
          case Right(Left(why)) =>
            IO(log.debug("The pending block was not built again for new transactions: {}", why)) >> pause
          case Left(fault) =>
            IO(log.warn("The pending block could not be built again for new transactions", fault)) >> pause
        }
      case None =>
        // the claim is let go, and the pool is looked at again: a transaction announced since the last look is not lost
        IO(txRebuildScheduled.set(false)) >> IO.defer(
          if untilTxRebuild.isDefined && txRebuildScheduled.compareAndSet(false, true) then txRebuilds else IO.unit
        )
    }

  // after a build that made no block, not before the failure is forgotten (B-644), so that the round is no spin on it
  private def pause: IO[Unit] =
    IO.defer(IO.sleep(refreshGap.max(HeadBoundPendingSource.FailureBackoff))) >> txRebuilds

  // core-geth's txsCh: the pool's new transactions (with no topic, as in a test, no template is built again for them)
  // spawned as the head watcher is, under the system guardian
  pendingTxTopic.foreach { topic =>
    system.toTyped.systemActorOf(
      PoWPendingSource.TxWatcher(topic, () => txArrived()),
      s"pow-pending-source-txs-${java.util.UUID.randomUUID()}"
    )
  }

  // core-geth's newWorkLoop: a build when it starts, and one on every new head (with no topic, as in a test, a build is
  // made when a reader asks)
  // spawned under the system guardian, which a classic system (the node's) and a typed one with its own user guardian
  // (a test kit's, which refuses top-level actors from outside) both allow
  blockTopic.foreach { topic =>
    system.toTyped.systemActorOf(
      PoWPendingSource.HeadWatcher(topic, () => newHead()),
      s"pow-pending-source-heads-${java.util.UUID.randomUUID()}"
    )
    newHead()
  }

object PoWPendingSource:

  /** How long a build waits for a move of the head to end: pools ask again within a second or so (forge). */
  val SettleWaitMillis: Long = 1000L

  /** Why no template is built: the node is syncing. */
  private[jsonrpc] val Syncing: String = "the node is syncing"

  /** Why no template is built or served: the node is fenced (spec 023 S5b-2). */
  private[jsonrpc] val Fenced: String = "the node is fenced"

  /** core-geth's `minRecommitInterval` (miner/worker.go): the recommit interval is not less. */
  val MinRecommitInterval: FiniteDuration = 1.second

  /** The least time between two builds of the pending block for the pool's new transactions while no miner works on it
    * (B-650): core-geth adds a batch of transactions to its pending block as the pool announces it, and a build here is
    * the whole block over, so the rate is bounded.
    */
  val PendingRefreshGap: FiniteDuration = 500.millis

  /** The recommit interval of a node whose `mining.recommit-interval` is `configured`: core-geth sanitizes an interval
    * below one second to one second, and does not take 0 as off.
    */
  def recommitIntervalOf(configured: FiniteDuration): FiniteDuration = configured.max(MinRecommitInterval)

  /** An external miner was given work at `at` (the source's clock), and counts as active for `window`. */
  final private[jsonrpc] case class MinerSeen(at: Long, window: FiniteDuration)

  /** The timestamp `at` of the first block built on the head `parent` since work serving began for the `epoch`th time,
    * which every block built on it takes (B-681, B-688); `fixedAt` is when it was fixed, by the source's clock.
    */
  final private[jsonrpc] case class HeadTimestamp(parent: BlockHash, at: Timestamp, epoch: Long, fixedAt: Long)

  /** How old the head's timestamp is when a miner comes to a source that served none before it is let go for the
    * clock's (B-688). The timestamps are whole seconds: one fixed less than a second ago is the clock's second, bar the
    * turn of it, and no block built again would carry another.
    */
  val TimestampStaleAfter: FiniteDuration = 1.second

  /** Tells `onTx` of each transaction the pool takes in. */
  private[jsonrpc] object TxWatcher:
    def apply(
        topic: TypedActorRef[Topic.Command[NewPendingTransaction]],
        onTx: () => Unit
    ): Behavior[NewPendingTransaction] =
      Behaviors.setup { ctx =>
        topic ! Topic.Subscribe(ctx.self)
        Behaviors.receiveMessage { _ =>
          onTx()
          Behaviors.same
        }
      }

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
