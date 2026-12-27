package com.chipprbots.ethereum.blockchain.sync.snap

import java.net.InetSocketAddress

import org.apache.pekko.actor.testkit.typed.scaladsl.TestInbox
import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.snap.StorageRootRefresh.Decision
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** The bookkeeping of the storage download's root refresh. What the coordinator does with it is in
  * `StorageRootRefreshDownloadSpec`.
  */
class StorageRootRefreshSpec extends AnyFlatSpec with Matchers:

  private def hash(name: String): ByteString = kec256(ByteString(name))
  private def key(b: Int): ByteString = ByteString(Array.fill[Byte](32)(b.toByte))
  private def range(account: String, from: Int = 0, to: Int = 0xff): StorageTask =
    StorageTask(hash(account), hash(s"$account-old-root"), key(from), key(to))
  private def peer(id: String): Peer =
    Peer(PeerId(id), new InetSocketAddress("127.0.0.1", 30303), TestInbox[PeerActor.Command]().ref, false)

  private val stateRoot = hash("state-1")
  private val nextStateRoot = hash("state-2")

  "StorageRootRefresh" should "give an account's ranges back with the root that was found" taggedAs UnitTest in {
    val refresh = new StorageRootRefresh
    val (low, high) = (range("a", 0x10, 0x1f), range("a", 0x20, 0x2f))
    refresh.decide(low.accountHash, stateRoot) shouldBe Decision.Ask
    refresh.park(low)
    refresh.park(high.copy(pending = true))
    refresh.park(high) // a range is held once
    refresh.rangeCount shouldBe 2
    refresh.isParked(low.accountHash) shouldBe true

    val root = hash("a-new-root")
    refresh.settle(low.accountHash, root, Some(stateRoot)) shouldBe
      Seq(low.copy(storageRoot = root), high.copy(storageRoot = root))

    refresh.isEmpty shouldBe true
    // A range that was in flight meanwhile gets the new root too.
    refresh.current(high) shouldBe high.copy(storageRoot = root)
    refresh.current(range("other")) shouldBe range("other")
  }

  it should "not ask again at the state root that proved the storage root, but at the next one" taggedAs UnitTest in {
    val refresh = new StorageRootRefresh
    val task = range("a")
    refresh.park(task)
    refresh.settle(task.accountHash, task.storageRoot, Some(stateRoot)) should have size 1
    refresh.decide(task.accountHash, stateRoot) shouldBe Decision.Confirmed
    refresh.decide(task.accountHash, nextStateRoot) shouldBe Decision.Ask
  }

  it should "stop asking after a number of refreshes without progress, and go on as long as there is some" taggedAs UnitTest in {
    val refresh = new StorageRootRefresh
    val task = range("a")
    def refreshAt(i: Int): Unit =
      refresh.decide(task.accountHash, stateRoot) shouldBe Decision.Ask
      refresh.park(task)
      refresh.settle(task.accountHash, hash(s"root-$i"), Some(hash(s"at-$i"))) should have size 1

    (1 to 20).foreach { i =>
      refreshAt(i)
      refresh.advanced(task, key(i))
    }
    // Served again up to where it was: a pivot dropped what had been served.
    (1 to StorageRootRefresh.MaxWithoutProgress).foreach { i =>
      refreshAt(20 + i)
      refresh.advanced(task, key(20))
    }
    refresh.decide(task.accountHash, stateRoot) shouldBe Decision.Exhausted
    refresh.forget(task.accountHash) shouldBe None
    refresh.decide(task.accountHash, stateRoot) shouldBe Decision.Ask
  }

  it should "take it for progress when any range of the account gets further, not the lowest alone" taggedAs UnitTest in {
    val refresh = new StorageRootRefresh
    val (low, high) = (range("a", 0x10, 0x1f), range("a", 0x20, 0x2f))
    def refreshAt(i: Int): Unit =
      refresh.decide(low.accountHash, stateRoot) shouldBe Decision.Ask
      refresh.park(low)
      refresh.settle(low.accountHash, hash(s"root-$i"), Some(hash(s"at-$i"))) should have size 1

    (1 until StorageRootRefresh.MaxWithoutProgress).foreach(refreshAt)
    refresh.advanced(low, key(0x18))
    (1 until StorageRootRefresh.MaxWithoutProgress).foreach(refreshAt)
    refresh.advanced(high, key(0x21)) // the low range has not moved
    (1 until StorageRootRefresh.MaxWithoutProgress).foreach(refreshAt)
    refresh.advanced(high, key(0x22))
    (1 to StorageRootRefresh.MaxWithoutProgress).foreach(refreshAt)
    refresh.decide(low.accountHash, stateRoot) shouldBe Decision.Exhausted
  }

  it should "not count a round that nobody answered" taggedAs UnitTest in {
    val refresh = new StorageRootRefresh
    val task = range("a")
    def round(i: Int, answered: Boolean): Unit =
      refresh.decide(task.accountHash, stateRoot) shouldBe Decision.Ask
      refresh.park(task)
      refresh.settle(task.accountHash, task.storageRoot, Option.when(answered)(hash(s"at-$i"))) should have size 1

    (1 to 3 * StorageRootRefresh.MaxWithoutProgress).foreach(round(_, answered = false))
    (1 until StorageRootRefresh.MaxWithoutProgress).foreach(round(_, answered = true))
    round(100, answered = false) // nor does it take back what was counted
    round(101, answered = true)
    refresh.decide(task.accountHash, stateRoot) shouldBe Decision.Exhausted
  }

  it should "bound the accounts it holds and the requests it has in flight" taggedAs UnitTest in {
    val refresh = new StorageRootRefresh
    (1 to StorageRootRefresh.MaxParkedAccounts).foreach { i =>
      refresh.decide(hash(s"a$i"), stateRoot) shouldBe Decision.Ask
      refresh.park(range(s"a$i"))
    }
    refresh.decide(hash("one-more"), stateRoot) shouldBe Decision.Full

    val p = peer("p")
    (1 to StorageRootRefresh.MaxInFlight).foreach { i =>
      val account = refresh.nextToAsk.get
      refresh.sent(BigInt(i), p, account, stateRoot)
    }
    refresh.nextToAsk shouldBe None
    refresh.inFlightCount shouldBe StorageRootRefresh.MaxInFlight
    refresh.inFlightFor(p) shouldBe StorageRootRefresh.MaxInFlight
    refresh.inFlightFor(peer("q")) shouldBe 0
  }

  it should "ask again after an unanswered request, a lost peer and a new state root, and count only the first" taggedAs UnitTest in {
    val refresh = new StorageRootRefresh
    val account = hash("a")
    refresh.park(range("a"))
    (1 until StorageRootRefresh.MaxUnanswered).foreach { i =>
      refresh.sent(BigInt(i), peer("p"), account, stateRoot)
      refresh.nextToAsk shouldBe None
      refresh.unanswered(BigInt(i)) shouldBe false
      refresh.nextToAsk shouldBe Some(account)
    }
    refresh.sent(BigInt(100), peer("p"), account, stateRoot)
    refresh.peerGone("q") shouldBe empty
    refresh.peerGone("p") shouldBe Seq(BigInt(100))
    refresh.nextToAsk shouldBe Some(account)

    refresh.sent(BigInt(101), peer("p"), account, stateRoot)
    refresh.pivotMoved() shouldBe Seq(BigInt(101))
    refresh.asked(BigInt(101)) shouldBe None
    refresh.isParked(account) shouldBe true
    // At the new root the count starts again.
    (1 to StorageRootRefresh.MaxUnanswered).foreach { i =>
      refresh.sent(BigInt(200 + i), peer("p"), account, nextStateRoot)
      refresh.unanswered(BigInt(200 + i)) shouldBe (i == StorageRootRefresh.MaxUnanswered)
    }
  }

  it should "count empty replies over all the ranges of an account until one is served" taggedAs UnitTest in {
    val refresh = new StorageRootRefresh
    refresh.emptyReply(hash("a")) shouldBe 1
    refresh.emptyReply(hash("a")) shouldBe 2
    refresh.emptyReply(hash("b")) shouldBe 1
    refresh.served(hash("a"))
    refresh.emptyReply(hash("a")) shouldBe 1
  }

  it should "drop what it knows of completed accounts, and everything when told to" taggedAs UnitTest in {
    val refresh = new StorageRootRefresh
    Seq("done", "open").foreach { name =>
      refresh.park(range(name))
      refresh.settle(hash(name), hash(s"$name-root"), Some(stateRoot)) should have size 1
    }
    refresh.forgetComplete(_ == hash("open"))
    refresh.current(range("done")) shouldBe range("done")
    refresh.current(range("open")).storageRoot shouldBe hash("open-root")

    refresh.park(range("open"))
    refresh.sent(BigInt(1), peer("p"), hash("open"), nextStateRoot)
    refresh.clear() shouldBe Seq(BigInt(1))
    refresh.isEmpty shouldBe true
    refresh.current(range("open")) shouldBe range("open")
  }
