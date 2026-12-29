package com.chipprbots.ethereum.db.storage.pathstate

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.util.ByteString

import scala.jdk.CollectionConverters.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger as LogbackLogger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.storage.BlockNumberMappingStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.PositionTestKit.RawTrieWalk
import com.chipprbots.ethereum.mpt.PositionTestKit.Rows
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 data-model 15.2 and 15.9 (B-1149, the review of its second part): what a reader of an archive is told while
  * the head is moved and after it was, how many may read at once, and how damage is told from a reorganisation.
  */
class HistoryReadsUnderMovesSpec extends AnyFlatSpec with Matchers with ArchiveChains:

  import PathStateStorage.*
  import PathStateTestKit.*

  final private class Told extends CommitObserver:
    val holes, damaged, refused = new AtomicLong
    override def historyFault(hole: Boolean): Unit = (if hole then holes else damaged).incrementAndGet(): Unit
    override def readRefused(): Unit = refused.incrementAndGet(): Unit

    /** Run once, when the next row of the history has been read and before anything is made of it. */
    val onNextSought = new java.util.concurrent.atomic.AtomicReference[() => Unit](() => ())
    override def historySought(live: Boolean): Unit = onNextSought.getAndSet(() => ())()

  private def root(storage: MptStorage, of: BlockRef): ByteString =
    ByteString(kec256(storage.forOwner(None).getAt(PositionKey.AccountRoot.path, of.stateRoot.toArray).encode))

  private def reads(net: Net, ref: BlockRef): Unit = net.reading(ref)(root(_, ref)) shouldBe ref.stateRoot

  private def elsewhere(body: => Any): Unit =
    RecordReads.onThread("another thread")(body).ended.get
    ()

  // ---- the head leaves the block ----

  "A block the head left while it was asked for" should "be stale in that request, and not held in the next" taggedAs
    (UnitTest, ConsensusTest) in {
      val net = new Net()
      val fork = net.commit(slots(alice, 1 -> 2))
      val left = net.commit(slots(alice, 1 -> 3))
      net.commit(slots(alice, 1 -> 4))
      val other =
        net.layer(net.layer(net.layer(fork, slots(alice, 1 -> 5)), slots(alice, 1 -> 6)), slots(alice, 1 -> 7))
      ReadScope.run {
        // the request finds `left` by its number, and the head goes over to the other branch
        elsewhere(net.move(other))
        a[StaleStateViewException] should be thrownBy net.state.readOnlyInScope(left)
        a[StaleStateViewException] should be thrownBy net.state.throwawayInScope(left)
        root(net.state.readOnlyInScope(fork), fork) shouldBe fork.stateRoot
      }
      // whoever still names it, by its hash, is told that it is not held
      val refused = the[StateUnavailable] thrownBy net.reading(left)(_ => ())
      (refused.askAgain, refused.cause) shouldBe ((false, Some(UnavailableCause.NotOnTheChain)))
      // the block that took its place is read
      reads(net, net.refAt(left.number))
    }

  "A block above the one a move of the head stands on" should "be asked for again while it lasts, and what is below it read" taggedAs
    (UnitTest, ConsensusTest) in {
      val net = new Net(archive.copy(maxBlocksPerMove = 1))
      val fork = net.commit(slots(alice, 1 -> 2))
      val chain = Seq(3, 4, 5).map(value => net.commit(slots(alice, 1 -> value)))
      val branch =
        (6 to 9).scanLeft(fork)((on, value) => net.layer(on, slots(alice, 1 -> value))).tail
      var steps = 0
      net.move(
        branch.last,
        chunk =>
          if chunk.from != chain.last then
            steps += 1
            // in requests that began after the last block was left
            (chain ++ branch).filter(_.number > net.anchor.number).foreach { above =>
              withClue(s"at ${net.anchor.show}, block ${above.show}: ") {
                a[StateBusy] should be thrownBy net.reading(above)(_ => ())
              }
            }
            (net.first +: net.pathTo(net.anchor).init.map(_.ref)).foreach(reads(net, _))
            net.isReadAsTheCopies()
      ) shouldBe a[MoveOutcome.Moved]
      steps should be > 4
      // it is over: what the head left is not held, for good
      chain.foreach { left =>
        (the[StateUnavailable] thrownBy net.reading(left)(_ => ())).askAgain shouldBe false
      }
      a[StateUnavailable] should be thrownBy net.reading(net.anchor.copy(number = net.anchor.number + 1))(_ => ())
      net.isReadAsTheCopies()
    }

  "A reorganisation below the beginning of the history" should "leave it read from the block it was lowered to, and refused below that" taggedAs
    (UnitTest, ConsensusTest) in {
      for perBatch <- Seq(1, 2, 256) do
        withClue(s"$perBatch blocks in a batch: ") {
          val net = new Net(CommitSettings())
          val basic = (1 to 5).map(i => net.commit(slots(alice, 1 -> i * 11), account(dave, i, i)))
          net.reopen(archive.copy(maxBlocksPerMove = perBatch))
          net.start shouldBe Some(ArchiveStart.at(basic.last))
          net.commit(slots(alice, 1 -> 77))
          net.commit(delete(alice))
          a[StateUnavailable] should be thrownBy net.reading(basic(2))(_ => ())
          val lowest = basic(2)
          val tip =
            (1 to 6).foldLeft(lowest)((on, i) => net.layer(on, slots(bob, i -> 5), slots(alice, i -> 0, 2 -> i)))
          // at each stop too: the node's readers, from the block it begins at then
          net.move(
            tip,
            _ => if net.start.exists(_.number < net.anchor.number) then net.isReadAsTheCopies()
          ) shouldBe a[MoveOutcome.Moved]
          net.start shouldBe Some(ArchiveStart.at(lowest))
          // F, every node of it, and the blocks above it
          reads(net, lowest)
          net.isReadAsTheCopies()
          // F - 1, also for a peer once the records do not lead there
          val refused = the[StateUnavailable] thrownBy net.reading(basic(1))(_ => ())
          (refused.askAgain, refused.cause) shouldBe ((false, Some(UnavailableCause.BeforeHistory(lowest.number))))
          net.reopen(archive.copy(maxReverseHops = 1))
          reads(net, lowest)
          a[StateUnavailable] should be thrownBy net.state.readOnlyForPeer(basic(1))
        }
    }

  "States of two branches" should "be right or refused, never wrong, while the head goes from one to the other" taggedAs
    (UnitTest, ConsensusTest, DatabaseTest) in dataSources.tail.foreach { (named, on) =>
      withClue(s"$named: ")(on { source =>
        // worked out first: the readers share nothing with the writer but the store
        val plan = new Net()
        val common = Seq(plan.commit(slots(bob, 1 -> 3)), plan.commit(slots(alice, 1 -> 3), account(dave, 3, 3)))
        def branch(seed: Int, blocks: Seq[Seq[Tx]]): Vector[BlockRef] =
          blocks.scanLeft(common.last)((on, txs) => plan.layer(on, txs :+ account(dave, seed, seed)*)).tail.toVector
        val one = branch(11, replacing.take(3).flatMap(_._2))
        val two = branch(12, replacing.takeRight(3).flatMap(_._2))
        val states = (common ++ one ++ two).map { ref =>
          ref -> RawTrieWalk.statePositions(ref.stateRoot.toArray, plan.hashed.nodes.load)
        }.toVector

        val told = new Told
        val net = new Net(archive.copy(observer = told, maxBlocksPerMove = 2), source)
        net.remember(plan.made.values)
        common.foreach(ref => net.commitMade(plan.made(ref.hash)))
        one.foreach(ref => net.commitMade(plan.made(ref.hash)))
        two.foreach(ref => net.layer(plan.made(ref.hash).parent, plan.made(ref.hash).transactions*) shouldBe ref)

        val over = new AtomicBoolean(false)
        val right = Array.fill(states.size)(new AtomicLong)
        val refused = new AtomicLong
        def readOnce(n: Int): Boolean =
          val (ref, tries) = states(n)
          Try(net.reading(ref) { storage =>
            for (trie, rows) <- tries; (hp, node) <- rows do
              val position = PositionKey(trie, hp)
              val read = storage.forOwner(trie).getAt(position.path, kec256(node.toArray)).encode
              if ByteString(read) != node then throw new AssertionError(s"block ${ref.show}: another node was given")
          }) match
            case Success(_) =>
              right(n).incrementAndGet()
              true
            case Failure(_: StaleStateViewException | _: StateUnavailable | _: StateBusy) =>
              refused.incrementAndGet()
              false
            case Failure(wrong) => throw wrong
        val readers = (0 to 2).map { i =>
          RecordReads.onThread(s"reader $i") {
            var n = i * 5
            while !over.get do
              readOnce(n % states.size)
              n += 1
          }
        }
        try
          (1 to 12).foreach { turn =>
            val tip = if turn % 2 == 1 then two.last else one.last
            net.move(tip) shouldBe a[MoveOutcome.Moved]
          }
        finally over.set(true)
        readers.foreach(_.ended.get)
        info(s"$named: ${right.map(_.get).sum} states read whole while the head moved, ${refused.get} refused")
        // at rest on the first branch: its states are read, and the other's are not
        states.indices.foreach { n =>
          withClue(s"block ${states(n)._1.show}: ")(readOnce(n) shouldBe !two.contains(states(n)._1))
        }
        net.move(two.last) shouldBe a[MoveOutcome.Moved]
        states.indices.foreach { n =>
          withClue(s"block ${states(n)._1.show}: ")(readOnce(n) shouldBe !one.contains(states(n)._1))
        }
        // before the oracle, which also asks for nodes that are not there
        (told.holes.get, told.damaged.get) shouldBe ((0L, 0L))
        net.isReadAsTheCopies()
      })
    }

  // ---- the beginning of the history is raised under a reader (spec 040, FR-012) ----

  /** The beginning of the history raised to `to`, durably, as it is before any row is deleted (spec 040, plan D3). */
  private def raiseTo(net: Net, to: BlockRef): Unit = net.appState.putArchiveStart(ArchiveStart.at(to)).commitSync()

  /** Deletes of `namespaces` the rows no block from `to` on is read by: those of a height of `to`'s or below it. */
  private def prune(net: Net, to: BlockRef, namespaces: IndexedSeq[Byte]*): Unit =
    namespaces.foreach { namespace =>
      val rows =
        family(net.source, namespace).keys.toSeq.filter(key => BigInt(1, key.takeRight(8).toArray) <= to.number)
      net.source.update(Seq(DataSourceUpdateOptimized(namespace, rows.map(_.toArray), Nil)))
    }

  private type Tries = Seq[(Option[ByteString], Rows)]

  private def triesOf(net: Net, ref: BlockRef): Tries =
    RawTrieWalk
      .statePositions(ref.stateRoot.toArray, net.hashed.nodes.load)
      .toSeq

  /** Every node of `tries`, asked of `storage` by its place and hash: right, or why not. */
  private def askedFor(storage: MptStorage, tries: Tries): Seq[Try[Unit]] =
    for (owner, rows) <- tries; (hp, node) <- rows.toSeq yield Try {
      val position = PositionKey(owner, hp)
      ByteString(storage.forOwner(owner).getAt(position.path, kec256(node.toArray)).encode) shouldBe node
      ()
    }

  private def isBefore(start: BlockRef)(read: Try[Any]): Boolean = read match
    case Failure(refused: StateUnavailable) =>
      !refused.askAgain && refused.cause.contains(UnavailableCause.BeforeHistory(start.number))
    case _ => false

  /** By what is where a row of block 2's state was, once the start is raised to block 3 and the row deleted: the
    * transactions of block 3, and those of block 4.
    */
  private val overtaken: Seq[(String, Seq[Tx], Seq[Tx])] = Seq(
    ("a later row", Seq(slots(alice, 1 -> 3)), Seq(slots(alice, 1 -> 4))),
    ("the live row", Seq(slots(alice, 1 -> 3)), Seq(account(dave, 9, 9))),
    // a slot cleared: a destroyed account would not do, whose rows stay on an archive and go on being read (15.5)
    ("nothing", Seq(slots(alice, 777 -> 0)), Seq(account(dave, 9, 9)))
  )

  "A reader the beginning of the history overtakes" should "be told so, and nothing be told of damage" taggedAs
    (UnitTest, ConsensusTest) in overtaken.foreach { (now, at, after) =>
      withClue(s"where the row was there is $now: ") {
        val told = new Told
        val net = new Net(archive.copy(observer = told))
        val read = net.commit(slots(alice, 1 -> 2, 777 -> 7), account(dave, 1, 1))
        val start = net.commit(at*)
        net.commit(after*)
        val (accounts, storages) = triesOf(net, read).partition(_._1.isEmpty)
        net.reading(read) { storage =>
          all(askedFor(storage, accounts).map(_.isSuccess)) shouldBe true
          raiseTo(net, start)
          // the root's row is still there: the state looks whole, and a node of it is another than is named
          prune(net, start, Namespaces.StorageTrieHistoryNamespace)
          val reads = askedFor(storage, storages)
          reads.count(isBefore(start)) should be > 0
          // a node that is the one asked for is right whatever the start has become: bob's and carol's are as they were
          reads.count(_.isSuccess) should be > 0
          reads.filterNot(_.isSuccess).filterNot(isBefore(start)) shouldBe empty
        }
        (told.holes.get, told.damaged.get) shouldBe ((0L, 0L))
        // whoever asks next is told at once, and the start itself is read
        isBefore(start)(Try(net.reading(read)(_ => ()))) shouldBe true
        reads(net, start)
      }
    }

  it should "be told so where the root of its state is gone, and not that the block left the chain" taggedAs
    (UnitTest, ConsensusTest) in {
      val told = new Told
      val net = new Net(archive.copy(observer = told))
      val read = net.commit(slots(alice, 1 -> 2))
      val start = net.commit(slots(alice, 1 -> 3))
      net.commit(slots(alice, 1 -> 4))
      net.reading(read) { storage =>
        raiseTo(net, start)
        prune(net, start, Namespaces.AccountTrieHistoryNamespace, Namespaces.StorageTrieHistoryNamespace)
        isBefore(start)(Try(root(storage, read))) shouldBe true
      }
      (told.holes.get, told.damaged.get) shouldBe ((0L, 0L))
    }

  it should "be told so where it is overtaken while its state is opened" taggedAs (UnitTest, ConsensusTest) in
    Seq(true, false).foreach { canonical =>
      withClue(s"canonical: $canonical: ") {
        val told = new Told
        val net = new Net(archive.copy(observer = told))
        val read = net.commit(slots(alice, 1 -> 2))
        val start = net.commit(slots(alice, 1 -> 3))
        net.commit(slots(alice, 1 -> 4))
        if canonical then new BlockNumberMappingStorage(net.source).put(read.number, read.hash).commit()
        // What the reader sees when a pass runs between its look at the start and its look at the root: the start as it
        // was, then a root that is not there. A pass raises the start first; here it is raised after the delete, and before what
        // was read is judged, which the reader cannot tell apart.
        prune(net, start, Namespaces.AccountTrieHistoryNamespace)
        told.onNextSought.set(() => raiseTo(net, start))
        isBefore(start)(Try(net.reading(read)(_ => ()))) shouldBe true
        told.damaged.get shouldBe 0
      }
    }

  it should "be refused where the history was given up meanwhile" taggedAs (UnitTest, ConsensusTest) in {
    val told = new Told
    val net = new Net(archive.copy(observer = told))
    val read = net.commit(slots(alice, 1 -> 2))
    val head = net.commit(slots(alice, 1 -> 3))
    net.reading(read) { storage =>
      net.appState.removeArchiveStart().commitSync()
      prune(net, head, Namespaces.AccountTrieHistoryNamespace, Namespaces.StorageTrieHistoryNamespace)
      val refused = the[StateUnavailable] thrownBy root(storage, read)
      (refused.askAgain, refused.cause) shouldBe ((false, None))
    }
    told.damaged.get shouldBe 0
  }

  "A row that is gone from a block the history still serves" should "be told as damage" taggedAs
    (UnitTest, ConsensusTest) in {
      val told = new Told
      val net = new Net(archive.copy(observer = told))
      val read = net.commit(slots(alice, 1 -> 2))
      val later = net.commit(slots(alice, 1 -> 3))
      net.commit(slots(alice, 1 -> 4))
      val storages = triesOf(net, read).filter(_._1.isDefined)
      net.reading(read) { storage =>
        // the start is not raised: nobody said these rows were not needed
        prune(net, later, Namespaces.StorageTrieHistoryNamespace)
        val failed = askedFor(storage, storages).filterNot(_.isSuccess)
        failed should not be empty
        failed.filterNot(_.failed.get.isInstanceOf[MerklePatriciaTrie.MissingNodeException]) shouldBe empty
      }
      told.damaged.get should be > 0L
    }

  // The order the refusals above rest on (spec 040, plan D5): the start is durable before any row is deleted, so whoever
  // finds a row gone finds the start raised when it looks.
  "Readers of every height" should "be right or told the history begins later, while its beginning is raised" taggedAs
    (UnitTest, ConsensusTest, DatabaseTest) in dataSources.tail.foreach { (named, on) =>
      withClue(s"$named: ")(on { source =>
        val told = new Told
        val net = new Net(archive.copy(observer = told), source)
        val chain = net.first +: replacing.flatMap(_._2).zipWithIndex.map { (txs, i) =>
          net.commit(txs :+ account(dave, i + 1, i + 1)*)
        }
        val states = chain.map(ref => ref -> triesOf(net, ref)).toVector
        val over = new AtomicBoolean(false)
        val right, before = new AtomicLong
        // so that the readers are at work while the start is raised, and one of them is overtaken before they stop
        val reading, overtaken = new CountDownLatch(1)
        def readOnce(n: Int): Unit =
          val (ref, tries) = states(n)
          Try(net.reading(ref)(askedFor(_, tries).foreach(_.get))) match
            case Success(_) =>
              right.incrementAndGet()
              reading.countDown()
            case Failure(refused: StateUnavailable) if refused.cause.exists {
                  case UnavailableCause.BeforeHistory(first) => first > ref.number
                  case _                                     => false
                } =>
              before.incrementAndGet()
              overtaken.countDown()
            case Failure(wrong) => throw new AssertionError(s"block ${ref.show}", wrong)
        val readers = (0 to 2).map { i =>
          RecordReads.onThread(s"reader $i") {
            var n = i * 5
            while !over.get do
              readOnce(n % states.size)
              n += 1
          }
        }
        try
          reading.await(60, TimeUnit.SECONDS) shouldBe true
          chain.tail.init.foreach { start =>
            raiseTo(net, start)
            prune(net, start, Namespaces.AccountTrieHistoryNamespace, Namespaces.StorageTrieHistoryNamespace)
          }
          overtaken.await(60, TimeUnit.SECONDS) shouldBe true
        finally over.set(true)
        readers.foreach(_.ended.get)
        info(s"$named: ${right.get} states read whole while the start was raised, ${before.get} refused")
        (told.holes.get, told.damaged.get) shouldBe ((0L, 0L))
        // at rest: the two blocks that are left are read whole, and every other is refused
        val start = chain.init.last
        states.foreach { (ref, tries) =>
          withClue(s"block ${ref.show}: ") {
            val read = Try(net.reading(ref)(askedFor(_, tries).foreach(_.get)))
            if ref.number < start.number then isBefore(start)(read) shouldBe true else read.get
          }
        }
      })
    }

  // ---- how many read at once ----

  "The requests that read the history" should "be counted each once, bounded, and those near the head apart" taggedAs
    UnitTest in {
      val told = new Told
      val net = new Net(
        archive.copy(
          observer = told,
          maxHistoryReads = 2,
          nearHeadBlocks = 1,
          maxReadsNearHead = 1,
          maxSharersPerBlockBehindHead = 1
        )
      )
      val blocks = (1 to 5).map(i => net.commit(slots(alice, 1 -> i)))
      val (near, deep) = (blocks(3), net.first +: blocks.take(3))
      val (reading, letGo) = (new CountDownLatch(2), new CountDownLatch(1))
      // each reads every block there is, and holds one permit for them all
      val holders = (1 to 2).map { i =>
        RecordReads.onThread(s"holder $i")(ReadScope.run {
          deep.foreach(ref => root(net.state.readOnlyInScope(ref), ref) shouldBe ref.stateRoot)
          reading.countDown()
          letGo.await(60, TimeUnit.SECONDS)
        })
      }
      try
        reading.await(60, TimeUnit.SECONDS) shouldBe true
        net.state.historyReadsInFlight shouldBe 2
        val refused = the[StateUnavailable] thrownBy net.reading(deep.head)(_ => ())
        refused.askAgain shouldBe true
        told.refused.get shouldBe 1
        // near the head there is room, for one; and the head itself is no read of the history
        ReadScope.run {
          root(net.state.readOnlyInScope(near), near) shouldBe near.stateRoot
          elsewhere {
            (the[StateUnavailable] thrownBy net.reading(near)(_ => ())).askAgain shouldBe true
            net.reading(net.anchor)(root(_, net.anchor)) shouldBe net.anchor.stateRoot
          }
        }
      finally letGo.countDown()
      holders.foreach(_.ended.get)
      net.state.historyReadsInFlight shouldBe 0
      reads(net, deep.head)
    }

  // ---- damage, told from a reorganisation ----

  "A damaged root" should "be told from a block that is not on the chain: at ERROR once a block, and counted each time" taggedAs
    (UnitTest, ConsensusTest) in {
      val told = new Told
      val net = new Net(archive.copy(observer = told))
      val blocks = (1 to 4).map(i => net.commit(slots(alice, 1 -> i)))
      val index = new BlockNumberMappingStorage(net.source)
      blocks.foreach(ref => index.put(ref.number, ref.hash).commit())
      val bad = Seq(blocks(0), blocks(1))
      // the row that says what the root was in the state of each
      bad.foreach { ref =>
        val key = StateHistory.key(PositionKey.AccountRoot, ref.number + 1)
        net.source.update(
          Seq(DataSourceUpdateOptimized(Namespaces.AccountTrieHistoryNamespace, Nil, Seq(key -> Array[Byte](1, 2, 3))))
        )
      }
      val appender = new ListAppender[ILoggingEvent]()
      appender.start()
      val logger = LoggerFactory.getLogger(classOf[PathStateStorage]).asInstanceOf[LogbackLogger]
      val before = logger.getLevel
      logger.setLevel(Level.ERROR)
      logger.addAppender(appender)
      try
        for _ <- 1 to 3; ref <- bad do
          val refused = the[StateUnavailable] thrownBy net.reading(ref)(_ => ())
          (refused.askAgain, refused.cause) shouldBe ((false, Some(UnavailableCause.RootDamaged)))
        // of a block that is not canonical nothing is said
        val beside = bad.head.copy(hash = ByteString(kec256("beside".getBytes)))
        (the[StateUnavailable] thrownBy net.reading(beside)(_ => ())).cause shouldBe
          Some(UnavailableCause.NotOnTheChain)
      finally
        logger.detachAppender(appender)
        logger.setLevel(before)
      told.damaged.get shouldBe 6
      told.holes.get shouldBe 0
      val said = appender.list.asScala.map(_.getFormattedMessage).filter(_.contains("[STATE-HISTORY]")).toSeq
      said should have size 2
      bad.foreach(ref => said.count(_.contains(ref.show)) shouldBe 1)
      reads(net, blocks(2))
    }
