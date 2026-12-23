package com.chipprbots.ethereum.db.storage.pathstate

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.DecodedNodeCache
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.RawNodeRead
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.CorruptNodeException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.mpt.NibblePath
import com.chipprbots.ethereum.mpt.PositionTestKit.RawTrieWalk
import com.chipprbots.ethereum.testing.Tags.*

/** B-1140: the unified layout's cache of verified nodes by position ([[PathNodeCache]]). It answers only what the row
  * on disk holds now; every write of the clock evicts what it writes; the readers that look for what is on disk read
  * the rows; and an import with it gives the same bytes and the same answers as one without.
  */
class PathNodeCacheSpec extends AnyFlatSpec with Matchers with LayerChains with PlannedMoves:

  import HeadMovePlan.*
  import PathStateStorage.*
  import PathStateTestKit.*

  // ---- the cache alone ----

  private def nodeOf(bytes: Array[Byte]): MptNode = MptStorage.decodeNode(bytes, kec256(bytes))

  /** Every stored node of a small state, by position: what the cache is filled with below. */
  private lazy val sample: Seq[(PositionKey, Array[Byte])] =
    val chain = new Chain(nodeCache = None)
    RawTrieWalk
      .statePositions(chain.first.stateRoot.toArray, chain.hashed.nodes.load)
      .toSeq
      .flatMap((trie, rows) => rows.map((hp, node) => PositionKey(trie, hp) -> node.toArray))

  "The node cache" should "answer a position only with the node of the hash it is asked for, and only at that position" taggedAs UnitTest in {
    val cache = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    val (position, bytes) = sample.find(_._1.owner.isDefined).get
    val hash = kec256(bytes)
    cache.put(position, hash, nodeOf(bytes))
    cache.get(position, hash) should not be null
    // another hash at that position: the row there is another node now
    cache.get(position, kec256(bytes ++ Array[Byte](1))) shouldBe null
    // the same node at the same path of another trie: the two rows are two rows, and that one was not read
    cache.get(PositionKey(Some(ByteString(kec256("another owner".getBytes))), position.hp), hash) shouldBe null
    cache.get(PositionKey(None, position.hp), hash) shouldBe null
    cache.remove(position)
    cache.get(position, hash) shouldBe null
  }

  it should "forget every entry at a clear, and keep the stores on one budget apart" taggedAs UnitTest in {
    val cache = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    sample.foreach((p, b) => cache.put(p, kec256(b), nodeOf(b)))
    sample.foreach((p, b) => cache.get(p, kec256(b)) should not be null)
    cache.clear()
    sample.foreach((p, b) => cache.get(p, kec256(b)) shouldBe null)
    // two stores on one budget never see each other's entries
    val other = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    val (p, b) = sample.head
    other.put(p, kec256(b), nodeOf(b))
    cache.get(p, kec256(b)) shouldBe null
  }

  it should "stay within its budget, and keep the account trie's top levels while deeper nodes churn" taggedAs UnitTest in {
    val top = sample.filter((p, _) => PathNodeCache.withOwnBudget(1L).isUpper(p))
    // an upper part that holds the top levels with room to spare, and a lower part a fraction of the flood below
    val topWeight = top.map((_, b) => DecodedNodeCache.weigh(nodeOf(b)) + PathNodeCache.EntryOverhead).sum
    val budget = (topWeight * 1.5 / PathNodeCache.UpperShare).toLong
    val cache = PathNodeCache.withOwnBudget(budget)
    top should not be empty
    top.foreach((p, b) => cache.put(p, kec256(b), nodeOf(b)))
    // a flood of storage-trie positions, many times the budget
    val (_, leaf) = sample.find(_._1.owner.isDefined).get
    (1 to 5000).foreach { i =>
      val owner = ByteString(kec256(BigInt(i).toByteArray))
      cache.put(PositionKey(Some(owner), NibblePath.Empty.key), kec256(leaf), nodeOf(leaf))
    }
    val (bytes, entries, evictions) = PathNodeCache.usage(cache)
    bytes should be <= budget
    entries should be > 0L
    evictions should be > 0L
    top.foreach((p, b) => withClue(p.show)(cache.get(p, kec256(b)) should not be null))
  }

  it should "keep a deep node as its row's bytes, weighed as such, and give back the same node on a hit" taggedAs UnitTest in {
    val cache = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    val (deep, bytes) = sample.find((p, _) => !cache.isUpper(p)).get
    val (top, topBytes) = sample.find((p, _) => cache.isUpper(p)).get
    cache.put(deep, kec256(bytes), nodeOf(bytes))
    PathNodeCache.usage(cache)._1 shouldBe bytes.length + PathNodeCache.RawOverhead
    val hit = cache.get(deep, kec256(bytes))
    hit should not be null
    hit.nn.encode.toSeq shouldBe bytes.toSeq
    hit.nn.hash.toSeq shouldBe kec256(bytes).toSeq
    hit.nn shouldBe nodeOf(bytes)
    // the top levels are kept decoded: the very node that was put
    val node = nodeOf(topBytes)
    cache.put(top, kec256(topBytes), node)
    (cache.get(top, kec256(topBytes)) should be).theSameInstanceAs(node)
  }

  it should "give each of the account trie's 4,369 top positions a slot of its own, the same by path and by position" taggedAs UnitTest in {
    val paths = (0 to PathNodeCache.FrontDepth).flatMap { depth =>
      (0 until (1 << (4 * depth))).map(v =>
        NibblePath.fromNibbles((0 until depth).map(i => ((v >> (4 * (depth - 1 - i))) & 0xf).toByte).toArray)
      )
    }
    paths.size shouldBe PathNodeCache.FrontSlots
    val slots = paths.map { path =>
      val byPath = PathNodeCache.frontSlotOf(path)
      PathNodeCache.frontSlotOf(PositionKey.at(None, path)) shouldBe byPath
      byPath
    }
    slots.toSet shouldBe (0 until PathNodeCache.FrontSlots).toSet
    // below the front, and any storage trie: no slot
    PathNodeCache.frontSlotOf(NibblePath.fromNibbles(Array[Byte](1, 2, 3, 4))) shouldBe -1
    PathNodeCache.frontSlotOf(PositionKey.at(Some(owner(alice)), NibblePath.Empty)) shouldBe -1
  }

  it should "answer a top position by path as it does by position, and forget it the same way" taggedAs UnitTest in {
    val cache = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    val (top, bytes) = sample.find((p, _) => cache.isFront(p)).get
    val hash = kec256(bytes)
    cache.getAccountAt(top.path, hash) shouldBe null
    cache.put(top, hash, nodeOf(bytes))
    (cache.getAccountAt(top.path, hash) should be).theSameInstanceAs(cache.get(top, hash))
    cache.getAccountAt(top.path, kec256(bytes ++ Array[Byte](0))) shouldBe null
    cache.evict(Seq(top))
    cache.getAccountAt(top.path, hash) shouldBe null
    cache.put(top, hash, nodeOf(bytes))
    cache.clear()
    cache.getAccountAt(top.path, hash) shouldBe null
  }

  "A read of the account trie's top levels" should "be answered from the front only on an unmoved view of the rows, for its own hash" taggedAs UnitTest in {
    val cache = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    val chain = new Chain(nodeCache = Some(cache))
    val root = PositionKey.AccountRoot
    val rootHash = chain.first.stateRoot.toArray
    val rootBytes = positionsOf(chain, chain.first)(root)
    // a node that is not the root, put in the root's slot: whoever is answered from the slot gets it
    val (_, otherBytes) = sample.find((p, _) => p != root).get
    val poison = nodeOf(otherBytes)
    def readRoot(storage: MptStorage, hash: Array[Byte]): ByteString =
      ByteString(storage.forOwner(None).getAt(NibblePath.Empty, hash).encode)

    // the slot does answer: an unmoved view of the rows, the hash the slot holds
    val anchorView = chain.state.view(chain.first)
    cache.put(root, rootHash, poison)
    readRoot(PathMptStorage.readOnly(anchorView, Some(cache)), rootHash) shouldBe ByteString(otherBytes)

    // another hash: the row
    cache.put(root, kec256(rootBytes.toArray ++ Array[Byte](1)), poison)
    readRoot(PathMptStorage.readOnly(anchorView, Some(cache)), rootHash) shouldBe rootBytes

    // a layered view: its layer
    val layered = chain.on(chain.first)(fourBlocks.head*)
    layered.layered()
    val layeredView = chain.state.view(layered.ref)
    layeredView.layered shouldBe true
    cache.put(root, layered.ref.stateRoot.toArray, poison)
    readRoot(PathMptStorage.readOnly(layeredView, Some(cache)), layered.ref.stateRoot.toArray) should not be
      ByteString(otherBytes)
    readRoot(PathMptStorage.readOnly(layeredView, Some(cache)), layered.ref.stateRoot.toArray) shouldBe
      chain.rowsOf(layered.ref.stateRoot)._1(root.hp)

    // a view the disk has moved past: what the row held for it, from the log of moves
    val movedView = chain.state.view(chain.first)
    val next = chain.on(chain.first)(fourBlocks(1)*)
    next.inPlace()
    movedView.unmoved shouldBe false
    cache.put(root, rootHash, poison)
    readRoot(PathMptStorage.readOnly(movedView, Some(cache)), rootHash) shouldBe rootBytes
  }

  it should "give every reader of many threads the node of the hash it asked for" taggedAs UnitTest in {
    // one that holds the whole sample, so that hits do not rest on how the threads were scheduled; and one that
    // evicts all the time, for the bound
    hammered(PathNodeCache.withOwnBudget(64L * 1024 * 1024)) should be > 0L
    val small = PathNodeCache.withOwnBudget(32L * 1024)
    hammered(small)
    PathNodeCache.usage(small)._1 should be <= 32L * 1024
    small.frontUsage._1 should be <= PathNodeCache.FrontMaxBytes
  }

  it should "be on in this build's tests, as in the node" taggedAs UnitTest in {
    PathNodeCache.forStorage() shouldBe defined
  }

  /** Eight threads that read, fill, remove and clear one cache; the hits, each checked against the hash asked for. */
  private def hammered(cache: PathNodeCache): Long =
    val pool = Executors.newFixedThreadPool(8)
    val start = new CountDownLatch(1)
    val wrong = new ConcurrentLinkedQueue[String]()
    val hits = new AtomicLong
    try
      val done = (0 until 8).map { t =>
        pool.submit[Unit] { () =>
          start.await()
          (0 until 4000).foreach { i =>
            val (p, b) = sample((i * 7 + t) % sample.size)
            val hash = kec256(b)
            val got = cache.get(p, hash)
            if got != null then
              hits.incrementAndGet()
              if !java.util.Arrays.equals(got.hash, hash) then wrong.add(p.show)
            else cache.put(p, hash, nodeOf(b))
            if i % 13 == t then cache.remove(p)
            if i == 2000 && t == 0 then cache.clear()
          }
        }
      }
      start.countDown()
      done.foreach(_.get(60, TimeUnit.SECONDS))
    finally pool.shutdownNow()
    wrong.asScala shouldBe empty
    hits.get

  // ---- the cache in front of the rows ----

  private def warmed(chain: Chain, ref: BlockRef): MptStorage =
    val storage = chain.state.readOnly(ref)
    chain.readThrough(storage, ref)
    storage

  private def positionsOf(chain: Chain, ref: BlockRef): Map[PositionKey, ByteString] =
    RawTrieWalk
      .statePositions(ref.stateRoot.toArray, chain.hashed.nodes.load)
      .toSeq
      .flatMap((trie, rows) => rows.map((hp, node) => PositionKey(trie, hp) -> node))
      .toMap

  private def read(storage: MptStorage, position: PositionKey, node: ByteString): MptNode =
    storage.forOwner(position.owner).getAt(position.path, kec256(node.toArray))

  /** A read that must not be answered: the row is gone or another node. */
  private def refused(storage: MptStorage, position: PositionKey, node: ByteString): Unit =
    val thrown = intercept[RuntimeException](read(storage, position, node))
    withClue(s"${position.show}: ${thrown.getClass.getSimpleName}: ") {
      (thrown.isInstanceOf[MissingNodeException] || thrown.isInstanceOf[CorruptNodeException]) shouldBe true
    }

  /** A chain grown and then moved to a fork and back, as two chains: the same blocks, the same reads. */
  private def history(nodeCache: Option[PathNodeCache]): (Chain, Seq[BlockRef]) =
    val chain = new Chain(nodeCache = nodeCache)
    val links = mutable.Map(chain.first.hash -> Link(chain.first, hashOf("block 0")))
    def noted(block: chain.Executed): BlockRef =
      links(block.ref.hash) = Link(block.ref, block.parent.hash)
      block.ref
    def inPlace(parent: BlockRef, txs: Seq[Tx]): BlockRef =
      val block = chain.on(parent)(txs*)
      block.inPlace()
      noted(block)
    def onFork(parent: BlockRef, txs: Seq[Tx]): BlockRef =
      val block = chain.onAny(parent)(txs*)
      block.layered()
      noted(block)
    def moveTo(target: BlockRef): Unit =
      chain.state.moveHead(target, links.get, chunk => chain.pointer(chunk.head)) match
        case _: MoveOutcome.Moved => ()
        case other                => fail(s"not moved to ${target.show}: $other")

    warmed(chain, chain.first)
    val ours = fourBlocks.foldLeft(Vector(chain.first)) { (done, txs) =>
      val next = inPlace(done.last, txs)
      warmed(chain, next)
      done :+ next
    }
    val theirs = fourBlocks.reverse.take(3).foldLeft(Vector(ours(1)))((done, txs) => done :+ onFork(done.last, txs))
    // a reorg onto the fork, with every row of the old head warm
    moveTo(theirs.last)
    warmed(chain, theirs.last)
    // and back down to the block the two share, then on again
    moveTo(ours(1))
    warmed(chain, ours(1))
    val again = inPlace(ours(1), fourBlocks(2))
    warmed(chain, again)
    (chain, ours ++ theirs.tail :+ again)

  "An import through the node cache" should "store every byte and give every answer an import without it does, across a reorg and back" taggedAs
    (UnitTest, ConsensusTest) in {
      val (cached, blocksA) = history(Some(PathNodeCache.withOwnBudget(64L * 1024 * 1024)))
      val (plain, blocksB) = history(None)
      blocksA shouldBe blocksB
      cached.everything shouldBe plain.everything
      cached.disk shouldBe cached.rowsOf(blocksA.last.stateRoot)
      // every node of the head, through each: the same encoding
      val head = cached.state.anchor.get
      positionsOf(cached, head).foreach { (position, node) =>
        val a = read(cached.state.readOnly(head), position, node).encode
        val b = read(plain.state.readOnly(head), position, node).encode
        withClue(position.show)(ByteString(a) shouldBe ByteString(b))
      }
      // and every account and slot, through a world over each
      val worldA = worldOver(cached.state.readOnly(head), head.stateRoot, cached.hashed.codes)
      val worldB = worldOver(plain.state.readOnly(head), head.stateRoot, plain.hashed.codes)
      (Seq(alice, bob, carol, dave, eve) ++ crowd).foreach { address =>
        worldA.getAccount(address) shouldBe worldB.getAccount(address)
        (manySlots ++ otherSlots ++ (1 to 50).map(_ -> 0)).foreach { (slot, _) =>
          worldA.getStorage(address).load(BigInt(slot)) shouldBe worldB.getStorage(address).load(BigInt(slot))
        }
      }
    }

  "A row a move rewrites" should "be read from the disk by the next view, never from what was kept of it" taggedAs UnitTest in {
    val chain = new Chain(nodeCache = Some(PathNodeCache.withOwnBudget(64L * 1024 * 1024)))
    val before = positionsOf(chain, chain.first)
    warmed(chain, chain.first)
    // a block that replaces alice's storage trie whole, and changes accounts
    val block = chain.on(chain.first)(fourBlocks.head*)
    block.inPlace()
    val after = positionsOf(chain, block.ref)
    val storage = chain.state.readOnly(block.ref)
    val gone = before.filter((p, node) => !after.get(p).contains(node))
    gone should not be empty
    // what the old state had at a position this block rewrote or deleted is not answered on the new one
    gone.foreach((position, node) => refused(storage, position, node))
    chain.readThrough(storage, block.ref)
  }

  "A move of the head" should "evict every row it writes: the old head's nodes there are refused on the new head" taggedAs UnitTest in {
    for (named, settings) <- Seq(
        "logged" -> PathStateStorage.CommitSettings(),
        // every move above its bound of prior values is a barrier, which empties the cache
        "a barrier" -> PathStateStorage.CommitSettings(maxMovePreBytes = 1L)
      )
    do
      withClue(s"$named: ") {
        val chain = new Chain(settings, nodeCache = Some(PathNodeCache.withOwnBudget(64L * 1024 * 1024)))
        val links = mutable.Map(chain.first.hash -> Link(chain.first, hashOf("block 0")))
        def noted(block: chain.Executed): BlockRef =
          links(block.ref.hash) = Link(block.ref, block.parent.hash)
          block.ref
        val ours = fourBlocks.take(2).foldLeft(Vector(chain.first)) { (done, txs) =>
          val block = chain.on(done.last)(txs*)
          block.inPlace()
          done :+ noted(block)
        }
        val fork = chain.onAny(chain.first)(fourBlocks(3)*)
        fork.layered()
        val target = noted(fork)
        val old = positionsOf(chain, ours.last)
        warmed(chain, ours.last)
        chain.state.moveHead(target, links.get, chunk => chain.pointer(chunk.head)) shouldBe a[MoveOutcome.Moved]
        val now = positionsOf(chain, target)
        val storage = chain.state.readOnly(target)
        val rewritten = old.filter((p, node) => !now.get(p).contains(node))
        rewritten should not be empty
        rewritten.foreach((p, node) => refused(storage, p, node))
        chain.readThrough(storage, target)
        chain.disk shouldBe chain.rowsOf(target.stateRoot)
      }
  }

  "A destruction of the state" should "leave nothing of it to be answered from" taggedAs UnitTest in {
    val cache = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    val chain = new Chain(PathStateStorage.CommitSettings(allowsStateDestruction = true), nodeCache = Some(cache))
    warmed(chain, chain.first)
    val kept = positionsOf(chain, chain.first)
    kept.foreach((p, node) => cache.get(p, kec256(node.toArray)) should not be null)
    chain.state.destroyStateForNewGenesis() should be > 0
    kept.foreach((p, node) => cache.get(p, kec256(node.toArray)) shouldBe null)
  }

  "A storage trie replaced whole" should "have its old rows refused and its new ones read, with its old entries warm" taggedAs UnitTest in {
    val chain = new Chain(nodeCache = Some(PathNodeCache.withOwnBudget(64L * 1024 * 1024)))
    warmed(chain, chain.first)
    val trie = Some(owner(alice))
    val old = positionsOf(chain, chain.first).filter(_._1.owner == trie)
    old should not be empty
    // destroyed and made again in one block: the trie is the block's own
    val block = chain.on(chain.first)(delete(alice), slots(alice, 1 -> 1, 2 -> 2))
    block.inPlace()
    val now = positionsOf(chain, block.ref).filter(_._1.owner == trie)
    val storage = chain.state.readOnly(block.ref)
    old.filter((p, node) => !now.get(p).contains(node)).foreach((p, node) => refused(storage, p, node))
    now.foreach((p, node) => ByteString(read(storage, p, node).encode) shouldBe node)
  }

  "A row changed outside the writers" should "still be found by the readers that look at the disk, and read again once a repair writes it" taggedAs UnitTest in {
    val chain = new Chain(nodeCache = Some(PathNodeCache.withOwnBudget(64L * 1024 * 1024)))
    val head = chain.first
    warmed(chain, head)
    val (position, node) = positionsOf(chain, head).find((p, _) => p.owner.isDefined && p.hp.length > 1).get
    val hash = ByteString(kec256(node.toArray))
    def corrupt(row: Option[ByteString]): Unit = chain.source.update(chain.rows.rowUpdates(Seq(position -> row)))

    // a hole made behind the store's back
    corrupt(None)
    // the cache answers what this process read and verified: the node the parent names, by its hash
    ByteString(read(chain.state.readOnly(head), position, node).encode) shouldBe node
    // what reads the disk sees the hole
    chain.state.rawRowsAt(Seq(position -> hash)) shouldBe Seq(RawNodeRead.Absent)
    chain.state.readOnly(head).forOwner(position.owner).holdsNodeAt(position.path, hash) shouldBe false
    a[MissingNodeException] should be thrownBy
      read(DirectRowMptStorage(chain.state, head.stateRoot), position, node)
    // a repair writes the row through the clock, and evicts it
    chain.state.repairNodeAt(
      position,
      hash,
      node.toArray
    ) shouldBe com.chipprbots.ethereum.db.storage.RepairOutcome.Written
    ByteString(read(chain.state.readOnly(head), position, node).encode) shouldBe node

    // bytes that are no node, behind the store's back
    corrupt(Some(ByteString(Array.fill[Byte](40)(7))))
    a[CorruptNodeException] should be thrownBy
      read(DirectRowMptStorage(chain.state, head.stateRoot), position, node)
    chain.state.deleteBadNodeAt(position, hash) shouldBe com.chipprbots.ethereum.db.storage.BadEntryDelete.Deleted
    // the delete went through the clock: the hole is the row's answer now
    a[MissingNodeException] should be thrownBy read(chain.state.readOnly(head), position, node)
  }

  "A clear of the state" should "leave nothing of the old state to be answered from" taggedAs UnitTest in {
    val cache = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    val chain = new Chain(nodeCache = Some(cache))
    warmed(chain, chain.first)
    val kept = positionsOf(chain, chain.first)
    kept.foreach((p, node) => cache.get(p, kec256(node.toArray)) should not be null)
    chain.state.clearForResync(hashOf("genesis"), 0L, escalation = None)
    kept.foreach((p, node) => cache.get(p, kec256(node.toArray)) shouldBe null)
  }

  "A small budget" should "bound what is kept, and change no answer" taggedAs UnitTest in {
    val budget = 48L * 1024
    val cache = PathNodeCache.withOwnBudget(budget)
    val chain = new Chain(nodeCache = Some(cache))
    val ref = fourBlocks.foldLeft(chain.first) { (parent, txs) =>
      warmed(chain, parent)
      val block = chain.on(parent)(txs*)
      block.inPlace()
      block.ref
    }
    warmed(chain, ref)
    PathNodeCache.usage(cache)._1 should be <= budget
    PathNodeCache.usage(cache)._3 should be > 0L
    cache.frontUsage._1 should be <= PathNodeCache.FrontMaxBytes
    chain.disk shouldBe chain.rowsOf(ref.stateRoot)
  }

  "Readers of many threads" should "read each view's own state while blocks are committed under them" taggedAs UnitTest in {
    // what each state is, worked out on a chain of its own before anything runs
    val reference = new Chain(nodeCache = None)
    val refs = fourBlocks.foldLeft(Vector(reference.first)) { (done, txs) =>
      val block = reference.on(done.last)(txs*)
      block.inPlace()
      done :+ block.ref
    }
    val expected: Map[ByteString, Map[PositionKey, ByteString]] =
      refs.map(ref => ref.stateRoot -> positionsOf(reference, ref)).toMap

    val chain = new Chain(nodeCache = Some(PathNodeCache.withOwnBudget(64L * 1024 * 1024)))
    val writing = new AtomicBoolean(true)
    val wrong = new ConcurrentLinkedQueue[String]()
    val reads = new AtomicLong
    val firstPass = new CountDownLatch(4)
    val pool = Executors.newFixedThreadPool(4)
    def pass(): Unit =
      chain.state.anchor.foreach { ref =>
        try
          val storage = chain.state.readOnly(ref)
          expected(ref.stateRoot).foreach { (position, node) =>
            val got = ByteString(read(storage, position, node).encode)
            reads.incrementAndGet()
            if got != node then wrong.add(s"block ${ref.number}, ${position.show}")
          }
        catch case _: StateFault => () // the view went stale, or the head moved as it was made: asked again
      }
    try
      val readers = (0 until 4).map { _ =>
        pool.submit[Unit] { () =>
          try
            pass()
            firstPass.countDown()
            while writing.get do pass()
          catch case e: Throwable => wrong.add(s"${e.getClass.getSimpleName}: ${e.getMessage}")
        }
      }
      firstPass.await(60, TimeUnit.SECONDS) shouldBe true
      refs.tail.zip(fourBlocks).foldLeft(chain.first) { case (parent, (ref, txs)) =>
        val block = chain.on(parent)(txs*)
        block.ref shouldBe ref
        block.inPlace()
        block.ref
      }
      writing.set(false)
      readers.foreach(_.get(60, TimeUnit.SECONDS))
    finally pool.shutdownNow()
    wrong.asScala shouldBe empty
    reads.get should be > 0L
    chain.disk shouldBe chain.rowsOf(refs.last.stateRoot)
  }

  // ---- eviction, seen in the cache itself: a hash check alone would refuse a stale entry and hide a missing evict ----

  /** The old state's nodes at the positions `to` holds otherwise: each must be gone from the cache, by its OLD hash,
    * right after the write and before anything reads the new state.
    */
  private def evicted(cache: PathNodeCache, from: Map[PositionKey, ByteString], to: Map[PositionKey, ByteString]): Int =
    val changed = from.filter((p, node) => !to.get(p).contains(node))
    changed.foreach((p, node) => withClue(p.show)(cache.get(p, kec256(node.toArray)) shouldBe null))
    changed.size

  /** Every position of `ref`'s state in `cache`: each kept. */
  private def warm(chain: Chain, cache: PathNodeCache, ref: BlockRef): Map[PositionKey, ByteString] =
    warmed(chain, ref)
    val held = positionsOf(chain, ref)
    held.foreach((p, node) => withClue(p.show)(cache.get(p, kec256(node.toArray)) should not be null))
    held

  "Each writer of rows" should "evict, by position, every row it writes: an in-place commit, its deletes, a replaced trie" taggedAs UnitTest in {
    val cache = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    val chain = new Chain(nodeCache = Some(cache))
    val before = warm(chain, cache, chain.first)
    // alice's storage trie destroyed and made again (its rows listed: the default bound), crowd(3) deleted
    val block =
      chain.on(chain.first)(delete(alice), slots(alice, 1 -> 1, 2 -> 2), delete(crowd(3)), account(dave, 9, 9))
    block.inPlace()
    val after = positionsOf(chain, block.ref)
    val deleted = before.keySet -- after.keySet
    deleted should not be empty
    deleted.exists(_.owner.contains(owner(alice))) shouldBe true
    deleted.exists(_.owner.isEmpty) shouldBe true
    evicted(cache, before, after) should be > deleted.size
  }

  it should "evict the rows of a move of the head, reversed and applied" taggedAs UnitTest in {
    val cache = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    val chain = new Chain(nodeCache = Some(cache))
    val links = mutable.Map(chain.first.hash -> Link(chain.first, hashOf("block 0")))
    def moveTo(target: BlockRef): Unit =
      chain.state.moveHead(target, links.get, chunk => chain.pointer(chunk.head)) shouldBe a[MoveOutcome.Moved]
    val ours = fourBlocks.take(2).foldLeft(Vector(chain.first)) { (done, txs) =>
      val block = chain.on(done.last)(txs*)
      block.inPlace()
      links(block.ref.hash) = Link(block.ref, block.parent.hash)
      done :+ block.ref
    }
    // reversed: down to the first block
    val atHead = warm(chain, cache, ours.last)
    moveTo(chain.first)
    evicted(cache, atHead, positionsOf(chain, chain.first)) should be > 0
    // applied: up again by the records
    val atFirst = warm(chain, cache, chain.first)
    moveTo(ours.last)
    evicted(cache, atFirst, positionsOf(chain, ours.last)) should be > 0
    // applied from a layer
    val layered = chain.on(ours.last)(fourBlocks(2)*)
    layered.layered()
    links(layered.ref.hash) = Link(layered.ref, layered.parent.hash)
    val atTop = warm(chain, cache, ours.last)
    moveTo(layered.ref)
    evicted(cache, atTop, positionsOf(chain, layered.ref)) should be > 0
  }

  it should "empty the cache at a barrier, unchanged rows too" taggedAs UnitTest in {
    val cache = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    val chain = new Chain(PathStateStorage.CommitSettings(maxMovePreBytes = 1L), nodeCache = Some(cache))
    val before = warm(chain, cache, chain.first)
    chain.on(chain.first)(fourBlocks.head*).inPlace()
    before.foreach((p, node) => withClue(p.show)(cache.get(p, kec256(node.toArray)) shouldBe null))
  }

  it should "evict the row a repair writes" taggedAs UnitTest in {
    val cache = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    val chain = new Chain(nodeCache = Some(cache))
    val held = warm(chain, cache, chain.first)
    val (position, node) = held.find((p, _) => p.owner.isDefined && p.hp.length > 1).get
    val hash = kec256(node.toArray)
    chain.source.update(chain.rows.rowUpdates(Seq(position -> None)))
    cache.get(position, hash) should not be null
    chain.state.repairNodeAt(position, ByteString(hash), node.toArray) shouldBe
      com.chipprbots.ethereum.db.storage.RepairOutcome.Written
    cache.get(position, hash) shouldBe null
    // and only that row
    held.removed(position).foreach((p, n) => withClue(p.show)(cache.get(p, kec256(n.toArray)) should not be null))
  }

  it should "evict the rows a genesis writes" taggedAs UnitTest in {
    val cache = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    val chain = new Chain(PathStateStorage.CommitSettings(allowsStateDestruction = true), nodeCache = Some(cache))
    chain.state.destroyStateForNewGenesis() should be > 0
    // a genesis state built on its layer, and the same on the hash store, which says where its rows are
    val layer = chain.state.genesisLayer()
    // accounts and a storage trie, and nothing removed: a genesis replaces no trie
    val txs: Seq[Tx] = Seq(slots(alice, manySlots*), account(dave, 1, 1)) ++ crowd.take(20).map(account(_, 1, 1))
    def run(world: World): World = txs.foldLeft(world)((w, tx) => InMemoryWorldStateProxy.persistState(tx(w)))
    val root = run(worldOver(layer.storage, EmptyRoot, chain.hashed.codes)).stateRootHash
    run(chain.hashed.world(EmptyRoot)).stateRootHash shouldBe root
    val genesis = BlockRef(hashOf("a new genesis"), 0, root)
    val rows = positionsOf(chain, genesis)
    rows should not be empty
    // entries at those positions, as a store that had them would hold
    rows.foreach((p, node) => cache.put(p, kec256(node.toArray), nodeOf(node.toArray)))
    chain.state.commitGenesis(layer, genesis, None)
    rows.foreach((p, node) => withClue(p.show)(cache.get(p, kec256(node.toArray)) shouldBe null))
  }

  // ---- the seam between a reader's put and a writer's evict (StateMoveLog.publish / settled) ----

  final private class Seam:
    val cache: PathNodeCache = PathNodeCache.withOwnBudget(64L * 1024 * 1024)
    val (position, bytes) = sample.find(_._1.owner.isDefined).get
    val hash: Array[Byte] = kec256(bytes)
    val anchor: BlockRef = block(1, EmptyRoot)
    val clock = new StateMoveLog(8, Some(anchor), nodeCache = Some(cache))
    // the view a reader read the row through, made at rest
    val view = new StateView(
      anchor,
      clock.epoch,
      clock,
      new com.chipprbots.ethereum.db.storage.PathNodeStorage(
        com.chipprbots.ethereum.db.dataSource.EphemDataSource()
      )
    )
    val move: StateMove = StateMove(block(2, EmptyRoot), Map(position -> None))
    var looks = 0

    /** `view.unmoved`, with `between` run after the first look: what happens between the reader's two looks. */
    def unmoved(between: () => Unit): () => Boolean = () =>
      looks += 1
      val now = view.unmoved
      if looks == 1 then between()
      now
    def put(between: () => Unit): Unit = cache.putChecked(position, hash, nodeOf(bytes), unmoved(between))
    def kept: Boolean = cache.get(position, hash) != null

  "A reader's put and a writer's evict" should "leave no entry when the batch is published after the read and before the put" taggedAs UnitTest in {
    val seam = new Seam
    // read at epoch e; publish (which evicts: nothing is there yet); then the put; then the recheck
    seam.put(() => seam.clock.publish(seam.move))
    seam.looks shouldBe 2
    seam.kept shouldBe false
    seam.clock.settled()
    seam.kept shouldBe false
  }

  it should "leave no entry when the put lands before the batch is published" taggedAs UnitTest in {
    val seam = new Seam
    // the put and its recheck both at epoch e: the entry is there
    seam.put(() => ())
    seam.kept shouldBe true
    // then the batch: published, which evicts what it writes
    seam.clock.publish(seam.move)
    seam.kept shouldBe false
    seam.clock.settled()
    seam.kept shouldBe false
  }

  it should "leave no entry when a clear comes between the read and the put, though the put lands in the new era" taggedAs UnitTest in {
    val seam = new Seam
    // the clear is only ever made with the epoch moved: a barrier, whose batch is written in between
    seam.put(() => seam.clock.inFlightBarrier(seam.anchor)(()))
    seam.kept shouldBe false
    // the put itself, with no recheck, would have been found: what removed it was the recheck
    seam.cache.put(seam.position, seam.hash, nodeOf(seam.bytes))
    seam.kept shouldBe true
  }
