package com.chipprbots.ethereum.db.storage.pathstate

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.util.ByteString

import scala.util.Failure
import scala.util.Success
import scala.util.Try

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.DataSource.Namespace
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.RawNodeRead
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.CorruptNodeException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.mpt.PositionTestKit.RawTrieWalk
import com.chipprbots.ethereum.mpt.byteStringSerializer
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 data-model 15.2 and 15.9 (B-1149): the state of a block behind an archive's head, as the node's readers are
  * given it, held to a full copy of the state after each block.
  */
class HistoryReadsSpec extends AnyFlatSpec with Matchers with ArchiveChains:

  import PathStateStorage.*
  import PathStateTestKit.*

  /** What the reads told. */
  final private class Told extends CommitObserver:
    val seeks, live, holes, damaged, indexes, rows = new AtomicLong
    override def historySought(ofTheLiveRow: Boolean): Unit =
      seeks.incrementAndGet()
      if ofTheLiveRow then live.incrementAndGet(): Unit
    override def historyFault(hole: Boolean): Unit = (if hole then holes else damaged).incrementAndGet(): Unit
    override def indexBuilt(bytes: Long): Unit = indexes.incrementAndGet(): Unit
    override def historyWritten(written: Long, bytes: Long): Unit = rows.addAndGet(written): Unit

  /** The records lead one block back, so that whatever is read further behind is not read by them. */
  private def byHistoryAlone(told: Told): CommitSettings = archive.copy(maxReverseHops = 1, observer = told)

  /** An in-memory source that runs `beforeSeek` and `afterSeek` around each seek of the history. */
  final private class Hooked extends EphemDataSource(Map.empty):
    @volatile var beforeSeek: () => Unit = () => ()
    @volatile var afterSeek: () => Unit = () => ()
    @volatile var aroundUpdate: (() => Unit) => Unit = write => write()
    override def update(updates: Seq[DataUpdate]): Unit = aroundUpdate(() => super.update(updates))
    override def firstInRange(
        namespace: Namespace,
        from: Array[Byte],
        until: Array[Byte]
    ): Option[(Array[Byte], Array[Byte])] =
      beforeSeek()
      val found = super.firstInRange(namespace, from, until)
      afterSeek()
      found

  /** The root of `address`' storage trie in the state of `ref`, as the hash store has it. */
  private def storageRoot(net: Net, ref: BlockRef, address: com.chipprbots.ethereum.domain.Address): ByteString =
    net.hashed.world(ref.stateRoot).getAccount(address).get.storageRoot.value

  private def rootOf(address: com.chipprbots.ethereum.domain.Address): PositionKey =
    PositionKey.at(Some(owner(address)), com.chipprbots.ethereum.mpt.NibblePath.Empty)

  private def nodeAt(storage: MptStorage, position: PositionKey, hash: ByteString): ByteString =
    ByteString(storage.forOwner(position.owner).getAt(position.path, hash.toArray).encode)

  "The state of a block behind an archive's head" should "be read out of the history alone, as it was, whatever was replaced since" taggedAs
    (UnitTest, ConsensusTest) in {
      val blocks = replacing.flatMap(_._2)
      for promoted <- Seq(false, true) do
        withClue(if promoted then "by promotion: " else "in place: ") {
          val told = new Told
          val net = new Net(byHistoryAlone(told))
          blocks.foreach { txs =>
            if promoted then net.promote(net.layer(net.anchor, txs*)) else net.commit(txs*)
          }
          net.anchor.number - net.first.number should be > BigInt(15)
          net.isReadAsTheCopies()
          // the one a peer is served the block right behind the head by; a reader of RPC makes none
          told.indexes.get shouldBe 1
          told.seeks.get should be > 0L
          told.live.get should ((be > 0L).and(be < told.seeks.get))
          told.rows.get shouldBe (net.held.y.size + net.held.z.size)
          // every account and slot through a world, as eth_getBalance and eth_getStorageAt read them
          net.pathTo(net.anchor).init.foreach { block =>
            net.reading(block.ref) { storage =>
              val was = net.hashed.world(block.ref.stateRoot)
              val now = worldOver(storage, block.ref.stateRoot, net.hashed.codes)
              (Seq(alice, bob, carol, dave) ++ crowd.take(5)).foreach { address =>
                now.getAccount(address) shouldBe was.getAccount(address)
                if was.getAccount(address).isDefined then
                  (1 to 45).foreach { slot =>
                    now.getStorage(address).load(BigInt(slot)) shouldBe was.getStorage(address).load(BigInt(slot))
                  }
              }
              // no permit of the reads that hold an index: one of the reads that hold a thread
              (net.state.readsBehindInFlight, net.state.readsNearHeadInFlight) shouldBe ((0, 0))
              net.state.historyReadsInFlight shouldBe 1
            }
          }
        }
    }

  it should "not be answered where the history is not read, on the same chain" taggedAs UnitTest in {
    // the control of the test above: the records alone lead one block back
    val told = new Told
    val net = new Net(byHistoryAlone(told).copy(keepsHistory = false))
    replacing.head._2.foreach(txs => net.commit(txs*))
    val behind = net.pathTo(net.anchor).init.last.ref
    net.reading(behind)(nodeAt(_, PositionKey.AccountRoot, behind.stateRoot))
    a[StateUnavailable] should be thrownBy net.reading(net.first)(_ => ())
    (told.seeks.get, told.indexes.get) shouldBe ((0L, 1L))
  }

  it should "be read so on every data source, whatever way the head went" taggedAs (
    UnitTest,
    ConsensusTest,
    DatabaseTest
  ) in dataSources.zipWithIndex.foreach { case ((named, on), n) =>
    withClue(s"$named: ")(
      on { source =>
        val net = new Net(archive.copy(maxBlocksPerMove = 1 + n), source)
        wander(net, 200 + n, steps = 16, reads = true)
      }
    )
  }

  it should "cost one seek a node, and the root none after the first" taggedAs UnitTest in {
    val told = new Told
    val net = new Net(archive.copy(observer = told))
    net.commit(slots(bob, 1 -> 5))
    net.commit(slots(bob, 1 -> 6))
    net.reading(net.first) { storage =>
      val opening = told.seeks.get
      opening shouldBe 1
      val world = worldOver(storage, net.first.stateRoot, net.hashed.codes)
      world.getAccount(bob)
      val account = told.seeks.get
      // the levels of the account trie down to bob, the root among them: looked for once more, and known from then on
      account - opening should be <= 5L
      world.getStorage(bob).load(BigInt(1)) shouldBe BigInt(7919)
      val slot = told.seeks.get
      slot - account should be <= 4L
      world.getAccount(bob)
      world.getStorage(bob).load(BigInt(1))
      told.seeks.get shouldBe slot
    }
  }

  // ---- which blocks are served ----

  it should "be refused below the beginning of the history, exactly, with a message that names it" taggedAs UnitTest in {
    val net = new Net(CommitSettings())
    val basic = Seq(1, 2, 3).map(i => net.commit(slots(alice, 1 -> i * 11)))
    net.reopen(archive)
    net.start shouldBe Some(ArchiveStart.at(basic.last))
    net.commit(slots(alice, 1 -> 77))
    net.commit(slots(alice, 1 -> 78))
    // the block it begins at is served, and the one below it is not
    net.reading(basic.last)(s => worldOver(s, basic.last.stateRoot, net.hashed.codes).getAccount(alice)) should
      not be empty
    val refused = the[StateUnavailable] thrownBy net.reading(basic(1))(_ => ())
    refused.cause shouldBe Some(UnavailableCause.BeforeHistory(basic.last.number))
    refused.reason should include(s"begins at block ${basic.last.number} ")
    refused.askAgain shouldBe false
    // a peer is served by the records, which lead further back here
    nodeAt(net.state.readOnlyForPeer(net.first), PositionKey.AccountRoot, net.first.stateRoot)
  }

  // ---- the lowest block that is served, as it is reported (spec 040, eth_capabilities) ----

  /** Whether a JSON-RPC reader is given the state of `ref`: its root is read, which is the view's own check. */
  private def isServed(net: Net, ref: BlockRef): Unit =
    net.reading(ref)(nodeAt(_, PositionKey.AccountRoot, ref.stateRoot)) should not be empty

  it should "report the block its history begins at as the lowest it serves" taggedAs UnitTest in {
    // a history from the first state the datadir held
    val whole = new Net()
    whole.commit(slots(alice, 1 -> 1))
    whole.commit(slots(alice, 1 -> 2))
    whole.state.oldestStateServed shouldBe Some(whole.first.number)
    isServed(whole, whole.first)

    // a history that begins later than the state does
    val net = new Net(CommitSettings())
    val before = Seq(1, 2, 3).map(i => net.commit(slots(alice, 1 -> i * 11)))
    net.reopen(archive)
    net.commit(slots(alice, 1 -> 77))
    net.commit(slots(alice, 1 -> 78))
    net.state.oldestStateServed shouldBe Some(before.last.number)
    // exactly: the reported block is served, and the one below it is refused as before the history
    isServed(net, before.last)
    (the[StateUnavailable] thrownBy net.reading(before(1))(_ => ())).cause shouldBe
      Some(UnavailableCause.BeforeHistory(before.last.number))
  }

  it should "report, with no history, the lowest block its records lead back to" taggedAs UnitTest in {
    val reach = 2
    val net = new Net(CommitSettings(maxReverseHops = reach))
    // nothing leads anywhere yet: the block the disk holds is all there is
    net.state.oldestStateServed shouldBe Some(net.first.number)
    var blocks = net.first +: Seq(1, 2, 3, 4).map(i => net.commit(slots(alice, 1 -> i)))
    def exact(): Unit =
      val lowest = blocks(blocks.size - 1 - reach)
      net.state.oldestStateServed shouldBe Some(lowest.number)
      isServed(net, lowest)
      (the[StateUnavailable] thrownBy net.reading(blocks(blocks.size - 2 - reach))(_ => ())).cause shouldBe
        Some(UnavailableCause.RecordsReach(reach))
    // by the window the first question built and kept, moved on by the commits since
    exact()
    blocks = blocks :+ net.commit(slots(alice, 1 -> 5))
    exact()
    // and by one walked from the records after a start
    net.reopen(CommitSettings(maxReverseHops = reach))
    exact()
  }

  it should "report, with no history, the block the first record leads to" taggedAs UnitTest in {
    // retention that keeps a few blocks: an import then commits the blocks below `recordsFrom` with no record
    val net = new Net(CommitSettings(retention = new RetentionPolicy((_, _) => 8)))
    // as an import commits them: no records below height 4
    val without = Seq(1, 2).map(i => net.imported(BigInt(4), slots(alice, 1 -> i)))
    val recorded = Seq(3, 4).map(i => net.imported(BigInt(4), slots(alice, 1 -> i)))
    recorded.head.number shouldBe BigInt(4)
    // the record of block 4 leads to block 3, and block 3 has none
    val lowest = without.last
    net.state.oldestStateServed shouldBe Some(lowest.number)
    isServed(net, lowest)
    a[StateUnavailable] should be thrownBy net.reading(without.head)(_ => ())
  }

  it should "report no lowest block on a datadir that holds no state" taggedAs UnitTest in {
    val source = EphemDataSource()
    new PathStateStorage(new PathNodeStorage(source), new AppStateStorage(source), 8).oldestStateServed shouldBe None
  }

  it should "be refused for a block that is not of the chain, and outside a scope" taggedAs UnitTest in {
    val net = new Net()
    val fork = net.commit(slots(alice, 1 -> 2))
    val left = net.commit(slots(alice, 1 -> 3))
    net.commit(slots(alice, 1 -> 4))
    val kept = net.layer(fork, slots(alice, 1 -> 5))
    def cause(ref: BlockRef) =
      val refused = the[StateUnavailable] thrownBy net.reading(ref)(_ => ())
      // asking again finds the same
      refused.askAgain shouldBe false
      refused.cause
    val notOnTheChain = Some(UnavailableCause.NotOnTheChain)
    // an executed block kept beside the disk, at the height of one of the chain
    cause(kept) shouldBe notOnTheChain
    // above the head, and beside it
    cause(net.layer(net.anchor, slots(alice, 1 -> 9))) shouldBe notOnTheChain
    cause(net.anchor.copy(hash = kept.hash)) shouldBe notOnTheChain
    // one the head left; and served again when it is back
    val tip = net.anchor
    net.reading(left)(nodeAt(_, PositionKey.AccountRoot, left.stateRoot))
    net.move(kept) shouldBe a[MoveOutcome.Moved]
    net.commit(slots(alice, 1 -> 6))
    cause(left) shouldBe notOnTheChain
    net.move(tip) shouldBe a[MoveOutcome.Moved]
    net.reading(left)(nodeAt(_, PositionKey.AccountRoot, left.stateRoot))
    // one state is one state: another block's with the root of the chain's block at its height
    net.reading(left.copy(hash = kept.hash))(nodeAt(_, PositionKey.AccountRoot, left.stateRoot))
    // the head needs no scope, and what is behind it does
    net.state.readOnlyInScope(net.anchor)
    a[StateUnavailable] should be thrownBy net.state.readOnlyInScope(left)
    a[StateUnavailable] should be thrownBy net.state.throwawayInScope(left)
  }

  // ---- while the disk moves ----

  /** A chain with one block above the first, so that the first is read out of the history. */
  private def overHooks(): (Hooked, Told, Net) =
    val (source, told) = (new Hooked, new Told)
    val net = new Net(archive.copy(observer = told), source)
    net.commit(account(dave, 1, 1))
    (source, told, net)

  /** `body` on a thread of its own, to its end: what it throws is thrown here. */
  private def elsewhere(body: => Any): Unit =
    RecordReads.onThread("a writer")(body).ended.get
    ()

  it should "be read rightly over a block committed between the seek and the read of the live row" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val (source, told, net) = overHooks()
    val (position, root) = (rootOf(bob), storageRoot(net, net.first, bob))
    net.reading(net.first) { storage =>
      val once = new AtomicBoolean(false)
      source.afterSeek = () => if once.compareAndSet(false, true) then elsewhere(net.commit(slots(bob, 1 -> 1)))
      val before = told.seeks.get
      ByteString(kec256(nodeAt(storage, position, root).toArray)) shouldBe root
      once.get shouldBe true
      // looked for again, and the root with it; the block that was committed gave it a row
      told.seeks.get - before shouldBe 3
      (told.holes.get, told.damaged.get) shouldBe ((0L, 0L))
    }
    // and one that destroys the trie
    net.reading(net.refAt(2)) { storage =>
      val now = storageRoot(net, net.refAt(2), carol)
      val once = new AtomicBoolean(false)
      source.afterSeek = () => if once.compareAndSet(false, true) then elsewhere(net.commit(delete(carol)))
      ByteString(kec256(nodeAt(storage, rootOf(carol), now).toArray)) shouldBe now
    }
  }

  it should "be stale once its block is reversed, between the two reads too, and not be given out again" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val (source, told, net) = overHooks()
    val gone = net.commit(slots(bob, 1 -> 1))
    net.commit(account(dave, 2, 2))
    val root = storageRoot(net, gone, bob)
    net.reading(gone) { storage =>
      val once = new AtomicBoolean(false)
      source.afterSeek = () => if once.compareAndSet(false, true) then elsewhere(net.move(net.first))
      a[StaleStateViewException] should be thrownBy nodeAt(storage, rootOf(bob), root)
      a[StaleStateViewException] should be thrownBy storage
        .forOwner(Some(owner(bob)))
        .rawNodesAt(Seq(rootOf(bob).path -> root))
    }
    a[StateUnavailable] should be thrownBy net.reading(gone)(_ => ())
    (told.holes.get, told.damaged.get) shouldBe ((0L, 0L))
  }

  it should "give up when the disk moves at every look, and say so" taggedAs UnitTest in {
    val (source, told, net) = overHooks()
    val below = net.anchor
    val above = net.commit(slots(bob, 1 -> 1))
    val root = storageRoot(net, net.first, bob)
    net.move(below)
    net.reading(net.first) { storage =>
      // no row when it is looked for, and the live row is a later one when that is read
      source.beforeSeek = () => if net.anchor == above then elsewhere(net.move(below))
      source.afterSeek = () => elsewhere(net.move(above))
      val stale = the[StaleStateViewException] thrownBy nodeAt(storage, rootOf(bob), root)
      stale.getMessage should include(s"${PastState.MaxLooks} looks")
      source.beforeSeek = () => ()
      source.afterSeek = () => ()
      // the same state answers when it has come to rest
      ByteString(kec256(nodeAt(storage, rootOf(bob), root).toArray)) shouldBe root
    }
    (told.holes.get, told.damaged.get) shouldBe ((0L, 0L))
  }

  it should "be read while a batch is being written, before its bytes are there and after" taggedAs UnitTest in {
    for written <- Seq(false, true) do
      withClue(s"written: $written: ") {
        val (source, _, net) = overHooks()
        val root = storageRoot(net, net.first, bob)
        net.reading(net.first) { storage =>
          val (inTheBatch, letGo) = (new CountDownLatch(1), new CountDownLatch(1))
          source.aroundUpdate = write =>
            if written then write()
            inTheBatch.countDown()
            letGo.await(60, TimeUnit.SECONDS)
            if !written then write()
          val writer = RecordReads.onThread("a writer")(net.commit(slots(bob, 1 -> 1), delete(carol)))
          try
            inTheBatch.await(60, TimeUnit.SECONDS) shouldBe true
            net.state.clock.epoch % 2 shouldBe 1
            ByteString(kec256(nodeAt(storage, rootOf(bob), root).toArray)) shouldBe root
          finally letGo.countDown()
          writer.ended.get
          source.aroundUpdate = write => write()
        }
        net.isReadAsTheCopies()
      }
  }

  it should "be right or refused, never wrong, beside a head that is moved on and back" taggedAs (
    UnitTest,
    ConsensusTest,
    DatabaseTest
  ) in dataSources.tail.foreach { (named, on) =>
    withClue(s"$named: ")(on { source =>
      // the chain and its states are worked out first: the readers share nothing with the writer but the store
      val plan = new Net()
      val made = replacing.flatMap(_._2).map(txs => plan.commit(txs*)).map(ref => plan.made(ref.hash)).toVector
      val states = (plan.first +: made.map(_.ref)).map { ref =>
        ref -> RawTrieWalk.statePositions(ref.stateRoot.toArray, plan.hashed.nodes.load)
      }
      val told = new Told
      val net = new Net(archive.copy(observer = told, maxBlocksPerMove = 2), source)
      val over = new AtomicBoolean(false)
      val (right, refused) = (new AtomicLong, new AtomicLong)
      def readAll(from: Int): Unit =
        var n = from
        while !over.get || n < from + states.size do
          val (ref, tries) = states(n % states.size)
          n += 1
          val outcome = Try(net.reading(ref) { storage =>
            for (trie, rows) <- tries; (hp, node) <- rows do
              val read = nodeAt(storage, PositionKey(trie, hp), ByteString(kec256(node.toArray)))
              if read != node then throw new AssertionError(s"block ${ref.show}: another node was given")
          })
          outcome match
            case Success(_)                                                               => right.incrementAndGet()
            case Failure(_: StaleStateViewException | _: StateUnavailable | _: StateBusy) => refused.incrementAndGet()
            case Failure(wrong)                                                           => throw wrong
      val readers = (0 to 2).map(i => RecordReads.onThread(s"reader $i")(readAll(i * 5)))
      try
        made.zipWithIndex.foreach { (block, i) =>
          net.commitMade(block)
          if i % 4 == 3 then
            net.move(made(i - 3).ref) shouldBe a[MoveOutcome.Moved]
            net.move(block.ref) shouldBe a[MoveOutcome.Moved]
        }
      finally over.set(true)
      readers.foreach(_.ended.get)
      // at rest again, every state of the chain is read whole
      val (before, refusedBefore) = (right.get, refused.get)
      readAll(0)
      (right.get - before, refused.get - refusedBefore) shouldBe ((states.size.toLong, 0L))
      (told.holes.get, told.damaged.get) shouldBe ((0L, 0L))
      info(s"$named: ${right.get} states read whole, ${refused.get} refused")
    })
  }

  // ---- what is not there ----

  private def rewrite(net: Net, namespace: Namespace, key: Array[Byte], value: Option[Array[Byte]]): Unit =
    net.source.update(
      Seq(
        DataSourceUpdateOptimized(
          namespace,
          if value.isEmpty then Seq(key) else Nil,
          value.toSeq.map(key -> _)
        )
      )
    )

  /** The read of a node that is not there says so with no place, so that nobody goes to repair the head's row. */
  private def isUnplaced(read: => Any): Unit =
    val missing = the[MissingNodeException] thrownBy read
    missing shouldBe a[MerklePatriciaTrie.Unplaced]
    missing should not be a[CorruptNodeException]
    missing.location shouldBe None

  "A history row that is gone or damaged" should "fail the read with no place, and leave the live row alone" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val other = Array.fill[Byte](40)(0xe7.toByte)
    val faults: Seq[(String, Option[Array[Byte]])] = Seq(
      "gone" -> None,
      "another node" -> Some(other),
      "a reserved first byte" -> Some(Array[Byte](1, 2, 3)),
      "nothing" -> Some(Array.emptyByteArray)
    )
    faults.foreach { (what, value) =>
      withClue(s"$what: ") {
        val told = new Told
        val net = new Net(archive.copy(observer = told))
        val root = storageRoot(net, net.first, bob)
        val changed = net.commit(slots(bob, 1 -> 1))
        rewrite(net, Namespaces.StorageTrieHistoryNamespace, StateHistory.key(rootOf(bob), changed.number), value)
        val before = net.held
        net.reading(net.first) { storage =>
          isUnplaced(nodeAt(storage, rootOf(bob), root))
          isUnplaced(storage.get(root.toArray)) // by its hash alone only the state's root is found
          isUnplaced(worldOver(storage, net.first.stateRoot, net.hashed.codes).getStorage(bob).load(BigInt(2)))
          storage.forOwner(Some(owner(bob))).rawNodesAt(Seq(rootOf(bob).path -> root)) shouldBe Seq(RawNodeRead.Absent)
          // the other tries of the state are read
          nodeAt(storage, rootOf(alice), storageRoot(net, net.first, alice))
        }
        (told.holes.get, told.damaged.get) shouldBe ((0L, 3L))
        net.held shouldBe before
        net.state.anchor shouldBe Some(changed)
      }
    }
  }

  "A hole the sync left" should "fail the read as a hole, also once its trie was replaced, and be repaired by nobody" taggedAs
    (UnitTest, ConsensusTest) in {
      val told = new Told
      val net = new Net(archive.copy(observer = told))
      beganAt(net.appState, net.first)
      val root = storageRoot(net, net.first, bob)
      rewrite(net, Namespaces.StorageTriePathNamespace, rootOf(bob).rowKey, None)
      net.commit(account(dave, 1, 1))
      net.reading(net.first)(storage => isUnplaced(nodeAt(storage, rootOf(bob), root)))
      told.holes.get shouldBe 1
      // replaced before anything repaired it (B3): the history has its row, which says that nothing was there
      net.commit(delete(bob), slots(bob, 1 -> 1))
      val before = net.held
      net.reading(net.first)(storage => isUnplaced(nodeAt(storage, rootOf(bob), root)))
      (told.holes.get, told.damaged.get) shouldBe ((2L, 0L))
      net.held shouldBe before
      // the trie that took its place is read
      net.commit(account(dave, 2, 2))
      val behind = net.refAt(3)
      net.reading(behind)(nodeAt(_, rootOf(bob), storageRoot(net, behind, bob)))
    }

  "A view of the history" should "give no position's bytes unverified" taggedAs UnitTest in {
    val source = EphemDataSource()
    val clock = new StateMoveLog(8, Some(block(3, EmptyRoot)))
    val of = block(1, EmptyRoot)
    val rows = new PathNodeStorage(source)
    val silent = new PastState.Watcher:
      override def sought(live: Boolean): Unit = ()
      override def fault(block: BlockRef, position: PositionKey, fault: PastState.Fault): Unit = ()
    val past = new PastState(of, clock, rows, new StateHistory(source), () => None, silent)
    past.hasTheRoot shouldBe true // the empty trie has no row
    val view = new StateView(of, 0L, clock, rows, past = Some(past))
    view.layered shouldBe true
    view.isAnchorViewNow shouldBe false
    an[IllegalStateException] should be thrownBy view.read(PositionKey.AccountRoot)
    an[IllegalStateException] should be thrownBy view.fromDisk(PositionKey.AccountRoot)
  }

  // ---- nodes that are stored at one height and embedded in their parent at another ----

  "Proofs at every height" should "be the hash store's, of slots that are there and that are not, over nodes stored and embedded by turns" taggedAs
    (UnitTest, ConsensusTest) in {
      type Trie = MerklePatriciaTrie[ByteString, ByteString]
      val hashed = new ChosenState
      val source = EphemDataSource()
      val first = block(1, hashed.root)
      seedPositions(source, RawTrieWalk.statePositions(hashed.root.toArray, hashed.load), first)
      val told = new Told
      val state =
        new PathStateStorage(new PathNodeStorage(source), new AppStateStorage(source), 8, byHistoryAlone(told))
      state.settleHistory(drop = false)

      def storageTrie(storage: MptStorage, root: ByteString): Trie =
        MerklePatriciaTrie[ByteString, ByteString](root.toArray, storage.forOwner(Some(hashed.small)))
      def accountTrie(storage: MptStorage, root: ByteString) =
        MerklePatriciaTrie[ByteString, Account](root.toArray, storage.forOwner(None))
      def accountIn(storage: MptStorage, root: ByteString): Account = accountTrie(storage, root).get(hashed.small).get

      /** The state at `root` with `changes` made to the storage of `small`: a value, or none to remove the slot. */
      def changed(storage: MptStorage, root: ByteString, changes: Seq[(ByteString, Option[ByteString])]): ByteString =
        val account = accountIn(storage, root)
        val trie = changes.foldLeft(storageTrie(storage, account.storageRoot.value)) {
          case (trie, (slot, Some(value))) => trie.put(slot, value)
          case (trie, (slot, None))        => trie.remove(slot)
        }
        ByteString(
          accountTrie(storage, root)
            .put(hashed.small, account.copy(storageRoot = TrieRoot(ByteString(trie.getRootHash))))
            .getRootHash
        )

      val (short, long) = (ByteString(9.toByte), ByteString(Array.fill[Byte](33)(5)))
      val Seq(slotA, slotB, slotC, slotD, slotE) = hashed.slotKeys: @unchecked
      val sibling = chosenKey("7777", 3)
      val blocks: Seq[Seq[(ByteString, Option[ByteString])]] = Seq(
        Seq(slotA -> Some(long)), // its leaf, its branch and the extension above it are stored now
        Seq(slotA -> Some(short)), // and embedded again
        Seq(slotA -> Some(long), slotB -> Some(long)),
        Seq(slotB -> None), // the branch collapses into the leaf that is left
        Seq(slotB -> Some(short), sibling -> Some(long)),
        Seq(slotA -> None, sibling -> None),
        Seq(slotC -> None, slotD -> None, slotE -> None), // one leaf, the root
        Seq(slotC -> Some(short), slotA -> Some(short)),
        Seq(slotD -> Some(long), slotE -> Some(short))
      )
      val refs = blocks.zipWithIndex.scanLeft(first) { case (parent, (changes, i)) =>
        val root = changed(hashed.nodes, parent.stateRoot, changes)
        hashed.nodes.persist()
        val staged = state.stage(parent)
        changed(staged.storage, parent.stateRoot, changes) shouldBe root
        val ref = block(i + 2, root)
        state.commitCanonical(Some(staged), ref, None) shouldBe a[CommitOutcome.Applied]
        ref
      }
      // it is what the test is of: positions that come and go below the root
      val z = family(source, Namespaces.StorageTrieHistoryNamespace)
      z.values.count(_.isEmpty) should be > 3
      z.values.count(_.nonEmpty) should be > 8

      val asked = hashed.slotKeys ++ Seq(sibling, chosenKey("7777", 9), chosenKey("77f0", 0), chosenKey("81", 0))
      refs.init.foreach { ref =>
        ReadScope.run {
          val storage = state.readOnlyInScope(ref)
          val root = accountIn(hashed.nodes, ref.stateRoot).storageRoot.value
          accountIn(storage, ref.stateRoot).storageRoot.value shouldBe root
          def proofIn(storage: MptStorage, slot: ByteString) =
            storageTrie(storage, root).getProof(slot).map(_.map(node => ByteString(node.encode)))
          asked.foreach { slot =>
            withClue(s"block ${ref.number}, slot ${slot.take(2)}..${slot.last}: ") {
              storageTrie(storage, root).get(slot) shouldBe storageTrie(hashed.nodes, root).get(slot)
              proofIn(storage, slot) shouldBe proofIn(hashed.nodes, slot)
            }
          }
          (hashed.accounts.map(_._1) ++ Seq(chosenKey("d00e", 0), chosenKey("1111", 7))).foreach { account =>
            def proofIn(storage: MptStorage) =
              accountTrie(storage, ref.stateRoot).getProof(account).map(_.map(node => ByteString(node.encode)))
            proofIn(storage).shouldBe(proofIn(hashed.nodes))
          }
        }
      }
      (told.indexes.get, told.holes.get, told.damaged.get) shouldBe ((0L, 0L, 0L))
    }
