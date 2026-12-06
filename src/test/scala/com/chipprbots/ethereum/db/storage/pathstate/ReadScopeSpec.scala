package com.chipprbots.ethereum.db.storage.pathstate

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 Track C, C4a part 4: the reads of a state behind the head that are in flight are counted, and bounded.
  *
  * A state behind the block the disk holds is made from the changeset records, and what is made lives as long as
  * anything reads through it. So such a state is handed out only inside a [[ReadScope]], which says when its reader is
  * done, and to no more blocks' readers at once than the settings say. The state of the block the disk holds is handed
  * out as ever.
  */
class ReadScopeSpec extends AnyFlatSpec with Matchers with LayerChains:

  import PathStateStorage.*
  import PathStateTestKit.*
  import RecordReads.onThread

  final private class Rig(
      blocks: Int = 8,
      reads: Int = 2,
      hops: Int = 1024,
      sharers: Int = 16,
      near: Int = 0,
      nearReads: Int = 16
  ):
    val source = new RecordReads.Watched
    val refused = new AtomicInteger(0)
    val built = new AtomicInteger(0)
    private val observer = new CommitObserver:
      override def readRefused(): Unit = refused.incrementAndGet()
      override def indexBuilt(bytes: Long): Unit = built.incrementAndGet()
    val chain =
      new Chain(
        CommitSettings(
          observer = observer,
          maxReadsBehindHead = reads,
          maxReverseHops = hops,
          maxSharersPerBlockBehindHead = sharers,
          nearHeadBlocks = near,
          maxReadsNearHead = nearReads
        ),
        source = source
      )
    val refs: Vector[BlockRef] = (1 to blocks).foldLeft(Vector(chain.first)) { (done, n) =>
      val next = chain.on(done.last)(slots(alice, n -> (n + 1), (n + 40) -> n), account(dave, n, n))
      next.inPlace()
      done :+ next.ref
    }
    val head: BlockRef = refs.last
    def state: PathStateStorage = chain.state
    def inFlight: Int = state.readsBehindInFlight

    /** The record reads `body` makes. */
    def recordReads(body: => Any): Int =
      val count = new AtomicInteger(0)
      source.onRecordRead = () => count.incrementAndGet()
      try body
      finally source.onRecordRead = () => ()
      count.get

  "The state of the block the disk holds" should "be handed out with no scope and no count, inside a scope or outside" taggedAs
    UnitTest in {
      val rig = new Rig
      import rig.*
      chain.readThrough(state.readOnlyInScope(head), head)
      chain.readThrough(state.throwawayInScope(head), head)
      ReadScope.run {
        chain.readThrough(state.readOnlyInScope(head), head)
        inFlight shouldBe 0
      }
      inFlight shouldBe 0
    }

  "The state of a block behind it" should "be handed out to no caller that is in no scope" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig
      import rig.*
      ReadScope.isOpen shouldBe false
      Seq[BlockRef => Any](state.readOnlyInScope, state.throwawayInScope).foreach { door =>
        val refusal = the[StateUnavailable] thrownBy door(refs(3))
        // asking again changes nothing: this caller reads the head
        refusal.askAgain shouldBe false
      }
      // and it cost no walk of the records
      recordReads(a[StateUnavailable] should be thrownBy state.readOnlyInScope(refs(3))) shouldBe 0
      inFlight shouldBe 0
      refused.get shouldBe 0
    }

  it should "be read inside a scope, counted once for each block while the scope lasts, and no more when it ends" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig
      import rig.*
      ReadScope.run {
        ReadScope.isOpen shouldBe true
        chain.readThrough(state.readOnlyInScope(refs(3)), refs(3))
        inFlight shouldBe 1
        // the same block again, by either door: the scope is counted for it already
        chain.readThrough(state.throwawayInScope(refs(3)), refs(3))
        chain.readThrough(state.readOnlyInScope(refs(3)), refs(3))
        inFlight shouldBe 1
        // another block is another count
        chain.readThrough(state.readOnlyInScope(refs(5)), refs(5))
        inFlight shouldBe 2
      }
      ReadScope.isOpen shouldBe false
      inFlight shouldBe 0
      // one after another, as many blocks as there are: each scope gives back what it took
      (1 to 7).foreach(n => ReadScope.run(chain.readThrough(state.readOnlyInScope(refs(n)), refs(n))))
      inFlight shouldBe 0
      refused.get shouldBe 0
    }

  it should "be given back when the scope ends by an exception, and with the outer scope when scopes are nested" taggedAs
    UnitTest in {
      val rig = new Rig
      import rig.*
      an[IllegalArgumentException] should be thrownBy ReadScope.run {
        state.readOnlyInScope(refs(3))
        inFlight shouldBe 1
        throw new IllegalArgumentException("the read failed")
      }
      inFlight shouldBe 0
      ReadScope.isOpen shouldBe false

      ReadScope.run {
        ReadScope.run {
          state.readOnlyInScope(refs(3))
          inFlight shouldBe 1
        }
        // the inner one was part of this one: what it took is held still, and the storage may be read through
        ReadScope.isOpen shouldBe true
        inFlight shouldBe 1
        state.readOnlyInScope(refs(3))
        inFlight shouldBe 1
      }
      inFlight shouldBe 0
    }

  it should "be refused to one reader more than may read at once, before any record is walked, and to be asked again" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig(reads = 2)
      import rig.*
      val reading = new CountDownLatch(2)
      val letGo = new CountDownLatch(1)
      val readers = Seq(2, 3).map { n =>
        onThread(s"a reader of block $n") {
          ReadScope.run {
            val storage = state.readOnlyInScope(refs(n))
            reading.countDown()
            letGo.await(60, TimeUnit.SECONDS)
            // read after the others came and went: through what this scope was handed
            chain.readThrough(storage, refs(n))
          }
        }
      }
      reading.await(60, TimeUnit.SECONDS) shouldBe true
      inFlight shouldBe 2

      ReadScope.run {
        val refusal = the[StateUnavailable] thrownBy state.readOnlyInScope(refs(4))
        refusal.askAgain shouldBe true
        refusal.getMessage should include("Ask again")
        recordReads(a[StateUnavailable] should be thrownBy state.throwawayInScope(refs(5))) shouldBe 0
        // the head's state is not a read behind it
        chain.readThrough(state.readOnlyInScope(head), head)
      }
      refused.get shouldBe 2
      inFlight shouldBe 2
      // a peer is not a caller: it is served, as an execution is executed
      chain.readThrough(state.readOnlyBehind(refs(4), Reader.Peer), refs(4))
      chain.onAny(refs(4))(slots(bob, 7 -> 7))

      letGo.countDown()
      readers.foreach(_.ended.get)
      inFlight shouldBe 0
      ReadScope.run(chain.readThrough(state.readOnlyInScope(refs(4)), refs(4)))
      refused.get shouldBe 2
    }

  it should "be counted when the disk moves on under a scope that read the block while the disk held it" taggedAs
    UnitTest in {
      val rig = new Rig
      import rig.*
      ReadScope.run {
        chain.readThrough(state.readOnlyInScope(head), head)
        inFlight shouldBe 0
        chain.on(head)(slots(alice, 3 -> 0)).inPlace()
        // the block is behind the disk now: a state of it is made from the records
        chain.readThrough(state.readOnlyInScope(head), head)
        inFlight shouldBe 1
      }
      inFlight shouldBe 0
    }

  // B-598: the scopes that read one block share the one permit that block takes

  /** `count` threads, each in a scope of its own holding the state of each of `blocks`, until `release` is counted
    * down.
    */
  private def holding(rig: Rig, count: Int, blocks: Seq[Int], release: CountDownLatch): Seq[RecordReads.Running[?]] =
    val inside = new CountDownLatch(count)
    val readers = (0 until count).map { i =>
      onThread(s"reader $i of blocks $blocks") {
        ReadScope.run {
          blocks.foreach(n => rig.state.readOnlyInScope(rig.refs(n)))
          inside.countDown()
          release.await(60, TimeUnit.SECONDS): Unit
        }
      }
    }
    inside.await(60, TimeUnit.SECONDS) shouldBe true
    readers

  "The reads of one block behind the head" should "share one permit: eight scopes get in under a cap of four" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig(reads = 4)
      import rig.*
      val letGo = new CountDownLatch(1)
      val readers = holding(rig, 8, Seq(3), letGo)
      // eight scopes, one block: one permit, counted as one block in flight
      inFlight shouldBe 1
      refused.get shouldBe 0
      // three more blocks fill the cap, and a fifth is refused to be asked again
      val others = new CountDownLatch(1)
      val three = holding(rig, 1, Seq(4, 5, 6), others)
      inFlight shouldBe 4
      ReadScope.run {
        // the block the eight read is no further count
        chain.readThrough(state.readOnlyInScope(refs(3)), refs(3))
        inFlight shouldBe 4
        val refusal = the[StateUnavailable] thrownBy state.readOnlyInScope(refs(7))
        refusal.askAgain shouldBe true
        refusal.getMessage should include("Ask again shortly")
      }
      others.countDown()
      three.foreach(_.ended.get)
      refused.get shouldBe 1
      inFlight shouldBe 1
      letGo.countDown()
      readers.foreach(_.ended.get)
      inFlight shouldBe 0
    }

  it should "refuse the fifth distinct block, and the last reader of a block to leave gives its permit back" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig(reads = 4)
      import rig.*
      val release = (2 to 5).map(_ -> new CountDownLatch(1)).toMap
      // block n is read by two scopes, each of which ends when its latch is counted down
      val ended = (2 to 5).map { n =>
        n -> (0 until 2).map { i =>
          val inside = new CountDownLatch(1)
          val reader = onThread(s"reader $i of block $n") {
            ReadScope.run {
              state.readOnlyInScope(refs(n))
              inside.countDown()
              release(n).await(60, TimeUnit.SECONDS)
            }
          }
          inside.await(60, TimeUnit.SECONDS) shouldBe true
          reader
        }
      }.toMap
      inFlight shouldBe 4
      val refusal = the[StateUnavailable] thrownBy ReadScope.run(state.readOnlyInScope(refs(6)))
      refusal.askAgain shouldBe true

      // both readers of block 2 leave: its permit is back, and one more block gets in
      release(2).countDown()
      ended(2).foreach(_.ended.get)
      inFlight shouldBe 3
      ReadScope.run(chain.readThrough(state.readOnlyInScope(refs(6)), refs(6)))
      inFlight shouldBe 3
      (3 to 5).foreach(n => release(n).countDown())
      ended.values.flatten.foreach(_.ended.get)
      inFlight shouldBe 0
    }

  it should "keep the permit until the last of the scopes that read the block has ended" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig(reads = 1)
      import rig.*
      val (firstOut, lastOut) = (new CountDownLatch(1), new CountDownLatch(1))
      val first = holding(rig, 1, Seq(3), firstOut)
      val last = holding(rig, 1, Seq(3), lastOut)
      inFlight shouldBe 1
      firstOut.countDown()
      first.foreach(_.ended.get)
      // one of the two is gone: the block is still read, and no other block gets in
      inFlight shouldBe 1
      (the[StateUnavailable] thrownBy ReadScope.run(state.readOnlyInScope(refs(4)))).askAgain shouldBe true
      lastOut.countDown()
      last.foreach(_.ended.get)
      inFlight shouldBe 0
      // the last to leave gave it back: another block gets in
      ReadScope.run(chain.readThrough(state.readOnlyInScope(refs(4)), refs(4)))
      inFlight shouldBe 0
    }

  it should "give a permit back once, and take none for a reader that was refused: a stress of a leave against a new reader" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig(reads = 1)
      import rig.*
      (1 to 200).foreach { round =>
        val (holdsIt, mayEnd, start) = (new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(2))
        // the holder takes the only permit, and ends as the other reader arrives
        val holder = onThread(s"holder $round") {
          ReadScope.run {
            state.readOnlyInScope(refs(3))
            holdsIt.countDown()
            mayEnd.await(60, TimeUnit.SECONDS)
          }
        }
        holdsIt.await(60, TimeUnit.SECONDS) shouldBe true
        val arriving = onThread(s"arriving reader $round") {
          start.countDown()
          start.await(60, TimeUnit.SECONDS)
          // the same block: with the permit shared, or given back and taken again, never refused
          ReadScope.run {
            state.readOnlyInScope(refs(3))
            inFlight
          }
        }
        // the holder ends only when the reader is on its way
        start.countDown()
        mayEnd.countDown()
        holder.ended.get
        arriving.ended.get shouldBe 1
        inFlight shouldBe 0
      }
      refused.get shouldBe 0
    }

  it should "refuse a sharer beyond the cap of sharers of one block, to ask again, and let it in when one has left" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig(reads = 4, sharers = 2)
      import rig.*
      val (firstOut, secondOut) = (new CountDownLatch(1), new CountDownLatch(1))
      val first = holding(rig, 1, Seq(3), firstOut)
      val second = holding(rig, 1, Seq(3), secondOut)
      inFlight shouldBe 1
      // a third scope of the same block: the block has its sharers, though the cap of blocks is not reached
      val refusal = the[StateUnavailable] thrownBy ReadScope.run(state.readOnlyInScope(refs(3)))
      refusal.askAgain shouldBe true
      refused.get shouldBe 1
      // another block is not held back by it
      ReadScope.run(chain.readThrough(state.readOnlyInScope(refs(4)), refs(4)))
      firstOut.countDown()
      first.foreach(_.ended.get)
      inFlight shouldBe 1
      ReadScope.run(chain.readThrough(state.readOnlyInScope(refs(3)), refs(3)))
      secondOut.countDown()
      second.foreach(_.ended.get)
      inFlight shouldBe 0
    }

  it should "keep every shared permit of a scope that reads several blocks until that scope ends" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig(reads = 4)
      import rig.*
      val (aOut, bOut) = (new CountDownLatch(1), new CountDownLatch(1))
      val a = holding(rig, 1, Seq(3, 4), aOut)
      val b = holding(rig, 1, Seq(4, 5), bOut)
      inFlight shouldBe 3
      aOut.countDown()
      a.foreach(_.ended.get)
      // block 3 was read by a alone, block 4 is read by b still
      inFlight shouldBe 2
      bOut.countDown()
      b.foreach(_.ended.get)
      inFlight shouldBe 0
    }

  it should "count a nested scope as part of the outer one, beside another thread's scope of the same block" taggedAs
    UnitTest in {
      val rig = new Rig(reads = 1)
      import rig.*
      val out = new CountDownLatch(1)
      val other = holding(rig, 1, Seq(3), out)
      ReadScope.run {
        state.readOnlyInScope(refs(3))
        ReadScope.run(state.readOnlyInScope(refs(3)))
        inFlight shouldBe 1
      }
      // the other thread's scope holds the permit still
      inFlight shouldBe 1
      out.countDown()
      other.foreach(_.ended.get)
      inFlight shouldBe 0
    }

  it should "give the permit of a scope back when it throws after taking it, leaving the other sharers' alone" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig(reads = 1)
      import rig.*
      val out = new CountDownLatch(1)
      val holder = holding(rig, 1, Seq(3), out)
      an[IllegalArgumentException] should be thrownBy ReadScope.run {
        state.readOnlyInScope(refs(3))
        throw new IllegalArgumentException("the read failed")
      }
      inFlight shouldBe 1
      out.countDown()
      holder.foreach(_.ended.get)
      inFlight shouldBe 0
      // and alone: the permit is back at once
      an[IllegalArgumentException] should be thrownBy ReadScope.run {
        state.readOnlyInScope(refs(4))
        throw new IllegalArgumentException("the read failed")
      }
      inFlight shouldBe 0
    }

  // B-616: the reads of blocks a few behind the head are not weighed against the deep ones

  "The reads of blocks a few behind the head" should "be served beyond the cap of deep reads: eight traces at a head that moves (B-616)" taggedAs
    (UnitTest, ConsensusTest) in {
      // a trace of the head's block reads its parent's state: one behind. While a catch-up moves the head, each of eight
      // traces is of another block, and they are in flight together. Five distinct blocks under a cap of four were the
      // fifth refused with -32005 (EG-16, v0.13.30).
      val rig = new Rig(blocks = 12, reads = 4, near = 8)
      import rig.*
      val letGo = new CountDownLatch(1)
      val inside = new CountDownLatch(8)
      // each enters after the one before it is in: the store builds no more than two reverse indexes at once and tells a
      // third to ask again (B-598, #2183), and readers started together would race those builds
      val entered = Vector.fill(8)(new CountDownLatch(1))
      val readers = (0 until 8).map { i =>
        val target = refs(refs.size - 2 - i) // anchor - 1 - i
        onThread(s"trace $i of ${target.number}") {
          if i > 0 then entered(i - 1).await(60, TimeUnit.SECONDS)
          ReadScope.run {
            chain.readThrough(state.readOnlyInScope(target), target)
            entered(i).countDown()
            inside.countDown()
            letGo.await(60, TimeUnit.SECONDS)
          }
        }
      }
      try
        inside.await(60, TimeUnit.SECONDS) shouldBe true
        state.readsNearHeadInFlight shouldBe 8
        // none of them took a deep permit
        inFlight shouldBe 0
        refused.get shouldBe 0
      finally letGo.countDown()
      readers.foreach(_.ended.get)
      state.readsNearHeadInFlight shouldBe 0
      refused.get shouldBe 0
    }

  it should "leave the deep reads their cap, and be bounded by a cap of their own" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = new Rig(blocks = 12, reads = 2, near = 3, nearReads = 2)
    import rig.*
    val letGo = new CountDownLatch(1)
    val inside = new CountDownLatch(4)
    // two deep blocks, and two near ones: more than 2 of either would be refused
    val entered = Vector.fill(4)(new CountDownLatch(1))
    val readers = Seq(refs(2), refs(3), refs(refs.size - 2), refs(refs.size - 3)).zipWithIndex.map { (target, i) =>
      onThread(s"read of ${target.number}") {
        // in turn, as above: the builds of reverse indexes are bounded
        if i > 0 then entered(i - 1).await(60, TimeUnit.SECONDS)
        ReadScope.run {
          chain.readThrough(state.readOnlyInScope(target), target)
          entered(i).countDown()
          inside.countDown()
          letGo.await(60, TimeUnit.SECONDS)
        }
      }
    }
    try
      inside.await(60, TimeUnit.SECONDS) shouldBe true
      (inFlight, state.readsNearHeadInFlight) shouldBe (2, 2)
      // a third deep block is refused, and a third near block is refused: each pool is full of its own
      Seq(refs(4), refs(refs.size - 4)).foreach { target =>
        val refusal = the[StateUnavailable] thrownBy ReadScope.run(state.readOnlyInScope(target))
        refusal.askAgain shouldBe true
      }
      refused.get shouldBe 2
      (inFlight, state.readsNearHeadInFlight) shouldBe (2, 2)
    finally letGo.countDown()
    readers.foreach(_.ended.get)
    (inFlight, state.readsNearHeadInFlight) shouldBe (0, 0)
  }

  it should "be counted deep when the setting is 0, as before" taggedAs UnitTest in {
    val rig = new Rig(blocks = 12, reads = 4, near = 0)
    import rig.*
    val target = refs(refs.size - 2)
    ReadScope.run {
      chain.readThrough(state.readOnlyInScope(target), target)
      (inFlight, state.readsNearHeadInFlight) shouldBe (1, 0)
    }
  }

  "An execution that commits nothing, in a scope" should "run on the state of a block behind the head and write nothing" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig
      import rig.*
      val before = chain.everything
      val change: Tx = slots(alice, 3 -> 0, 77 -> 7).andThen(account(eve, 1, 1))
      val root = ReadScope.run {
        val world = worldOver(state.throwawayInScope(refs(2)), refs(2).stateRoot, chain.hashed.codes)
        InMemoryWorldStateProxy.persistState(change(world)).stateRootHash
      }
      root shouldBe chain.hashed.change(refs(2).stateRoot)(change)
      chain.everything shouldBe before
      state.overlayUsage.layers shouldBe 0
      // an executed block that is kept beside the chain is no block of it, in a scope or not
      val beside = chain.onAny(refs(2))(slots(bob, 7 -> 7))
      beside.layered()
      ReadScope.run {
        a[StateUnavailable] should be thrownBy state.readOnlyInScope(beside.ref)
        a[StateUnavailable] should be thrownBy state.throwawayInScope(beside.ref)
      }
      inFlight shouldBe 0
    }

  "A scope" should "be the thread's own: another thread is in none" taggedAs UnitTest in {
    val rig = new Rig
    import rig.*
    ReadScope.run {
      state.readOnlyInScope(refs(3))
      val other = onThread("another thread") {
        val refusal = the[StateUnavailable] thrownBy state.readOnlyInScope(refs(3))
        (ReadScope.isOpen, refusal.askAgain)
      }
      other.ended.get shouldBe (false, false)
    }
  }

  it should "be counted once for a block it reads again after the disk moved on, though the state is made anew" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig
      import rig.*
      ReadScope.run {
        chain.readThrough(state.readOnlyInScope(refs(3)), refs(3))
        (inFlight, built.get) shouldBe (1, 1)
        chain.on(head)(slots(alice, 3 -> 0)).inPlace()
        // the same block, from another block on disk: another index, and the same count. What the scope took before
        // is the caller's to let go.
        chain.readThrough(state.readOnlyInScope(refs(3)), refs(3))
        (inFlight, built.get) shouldBe (1, 2)
      }
      inFlight shouldBe 0
    }

  it should "stay counted for a block whose state turned out not to be held, until it ends" taggedAs UnitTest in {
    // a view reaches three blocks behind the disk
    val rig = new Rig(hops = 3, reads = 4)
    import rig.*
    val (edge, past) = (refs(refs.size - 4), refs(refs.size - 5))
    ReadScope.run {
      chain.readThrough(state.readOnlyInScope(edge), edge)
      inFlight shouldBe 1
      val refusal = the[StateUnavailable] thrownBy state.readOnlyInScope(past)
      // not held: asking again changes nothing
      refusal.askAgain shouldBe false
      a[StateUnavailable] should be thrownBy state.throwawayInScope(past)
      inFlight shouldBe 2
    }
    inFlight shouldBe 0
    refused.get shouldBe 0
  }

  it should "refuse itself one block more than may be read at once, for good and not to be asked again" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig(reads = 2)
      import rig.*
      ReadScope.run {
        state.readOnlyInScope(refs(2))
        state.readOnlyInScope(refs(3))
        val refusal = the[StateUnavailable] thrownBy state.readOnlyInScope(refs(4))
        refusal.askAgain shouldBe false
        refusal.getMessage should include("more than 2 blocks")
        // the blocks it has are its own still
        chain.readThrough(state.readOnlyInScope(refs(3)), refs(3))
      }
      refused.get shouldBe 1
      inFlight shouldBe 0
    }

  it should "keep its count across a read that is run again inside it because the state moved" taggedAs UnitTest in {
    import com.chipprbots.ethereum.jsonrpc.StateRead
    val rig = new Rig
    import rig.*
    var runs = 0
    ReadScope.run {
      StateRead.attempting {
        val storage = state.readOnlyInScope(refs(3))
        runs += 1
        if runs < 3 then throw new StaleStateViewException(refs(3), 0L, 2L, "the disk moved on")
        chain.readThrough(storage, refs(3))
      } shouldBe Right(())
      // the attempts were part of this scope: one count, held still
      inFlight shouldBe 1
    }
    runs shouldBe 3
    inFlight shouldBe 0
  }

  "What a scope holds" should "all be given back when one giving back fails, and the read's own failure is the one told" taggedAs
    UnitTest in {
      val pool = new Object
      var givenBack = 0
      def taking(): Unit =
        val scope = ReadScope.ambient.get
        scope.leave(pool, ByteString(1))(Some(() => throw new IllegalStateException("not given back"))) shouldBe true
        scope.leave(pool, ByteString(2))(Some(() => givenBack += 1)) shouldBe true
        scope.holds(pool) shouldBe 2
        scope.holds(new Object) shouldBe 0
      // the body ends well: the failure to give back is what the caller is told
      an[IllegalStateException] should be thrownBy ReadScope.run(taking())
      givenBack shouldBe 1
      ReadScope.isOpen shouldBe false
      // the body fails: its failure is told, and the other goes with it
      val failure = the[IllegalArgumentException] thrownBy ReadScope.run {
        taking()
        throw new IllegalArgumentException("the read failed")
      }
      failure.getSuppressed.map(_.getMessage).toSeq shouldBe Seq("not given back")
      givenBack shouldBe 2
      ReadScope.isOpen shouldBe false
    }
