package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.{InetAddress, InetSocketAddress}
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scodec.bits.ByteVector

class SessionStoreSpec extends AnyFlatSpec with Matchers:

  private def nodeId(n: Int): NodeId = NodeId(ByteVector.fromInt(n).padLeft(32))

  private def id(n: Int, host: String = "192.0.2.1"): Session.SessionId =
    Session.SessionId(nodeId(n), new InetSocketAddress(InetAddress.getByName(host), 30303))

  private def keys(n: Int): Session.Keys =
    Session.Keys(writeKey = ByteVector.fromInt(n).padLeft(16), readKey = ByteVector.fromInt(-n).padLeft(16))

  private def challenge(n: Int): SessionStore.Challenge =
    SessionStore.Challenge(data = ByteVector.fromInt(n), wire = ByteVector.fromInt(n), record = None)

  private class Fixture(maxSessions: Int = 3, maxChallenges: Int = 3):
    val clock = new AtomicLong(0L)
    val store = new SessionStore(maxSessions, maxChallenges, challengeTtl = 1.second, nanoTime = () => clock.get)
    def advance(by: FiniteDuration): Unit =
      clock.addAndGet(by.toNanos)
      ()

  behavior.of("SessionStore")

  it should "drop the least recently used session when it is full" in new Fixture:
    (1 to 3).foreach(n => store.startSession(id(n), keys(n)))
    store.session(id(1)) should not be empty // a use
    store.startSession(id(4), keys(4))

    store.sessionCount shouldBe 3
    store.session(id(2)) shouldBe empty
    List(1, 3, 4).foreach(n => store.session(id(n)).map(_.keys) shouldBe Some(keys(n)))

  it should "keep the session with a node when one at another address starts" in new Fixture:
    store.startSession(id(1), keys(1))
    store.session(id(1, "192.0.2.2")) shouldBe empty

    store.useSession(id(1, "192.0.2.2"), store.newSession(keys(2), None))
    store.session(id(1)).map(_.keys) shouldBe Some(keys(1))
    store.session(id(1, "192.0.2.2")).map(_.keys) shouldBe Some(keys(2))

    store.startSession(id(1), keys(3))
    store.session(id(1)).map(_.keys) shouldBe Some(keys(3))
    store.sessionCount shouldBe 2

  it should "hold only a few sessions with one node, the most recently used" in new Fixture(maxSessions = 100):
    store.startSession(id(2), keys(2))
    (1 to 50).foreach { n =>
      store.startSession(id(1, s"192.0.2.$n"), keys(n))
      store.session(id(1, "192.0.2.1")) should not be empty // in use all the time
    }
    store.sessionCount shouldBe SessionStore.MaxSessionsPerNode + 1
    store.session(id(1, "192.0.2.50")) should not be empty
    store.session(id(2)) should not be empty

  it should "forget a challenge after its time, which looking it up does not extend" in new Fixture:
    store.openChallenge(id(1), challenge(1))
    advance(999.millis)
    store.challenge(id(1)) shouldBe Some(challenge(1))
    advance(1.milli)
    store.challenge(id(1)) shouldBe empty
    store.challengeCount shouldBe 0

  it should "drop the oldest challenge when it is full" in new Fixture:
    (1 to 4).foreach(n => store.openChallenge(id(n), challenge(n)))
    store.challengeCount shouldBe 3
    store.challenge(id(1)) shouldBe empty
    store.challenge(id(4)) shouldBe Some(challenge(4))

  it should "end the challenge when a session starts" in new Fixture:
    store.openChallenge(id(1), challenge(1))
    store.startSession(id(1), keys(1))
    store.challenge(id(1)) shouldBe empty

  it should "use no session from before a renewal for a request, but still read and answer with it" in new Fixture:
    (1 to 2).foreach(n => store.startSession(id(n), keys(n)))
    store.sessionForRequest(id(1)).map(_.keys) shouldBe Some(keys(1))
    store.renewSessions()
    (1 to 2).foreach { n =>
      store.sessionForRequest(id(n)) shouldBe empty
      store.session(id(n)).map(_.keys) shouldBe Some(keys(n))
    }
    // One that starts after it is not affected.
    store.useSession(id(1), store.newSession(keys(3), None))
    store.sessionForRequest(id(1)).map(_.keys) shouldBe Some(keys(3))

  it should "never repeat a nonce under a key, nor pass its cap, while sessions are replaced" in {
    // The random part is constant, so only the counter can tell two nonces apart.
    val store = new SessionStore(maxSessions = 2, randomBytes = size => ByteVector.low(size.toLong))
    store.startSession(id(1), keys(1))
    val rounds = 5000
    val pool = Executors.newFixedThreadPool(3)
    given ExecutionContext = ExecutionContext.fromExecutor(pool)
    val start = new CountDownLatch(1)

    def takeNonces() = Future {
      start.await(60, TimeUnit.SECONDS)
      (1 to rounds).flatMap(_ => store.session(id(1)).map(s => (s.keys.writeKey, s.nextNonce())))
    }
    try
      val takers = Future.sequence(List(takeNonces(), takeNonces()))
      val replacer = Future {
        start.await(60, TimeUnit.SECONDS)
        (2 to rounds).map { n =>
          store.startSession(id(1), keys(n))
          store.startSession(id(n), keys(-n))
          store.sessionCount
        }.max
      }
      start.countDown()
      val taken = Await.result(takers, 60.seconds).flatten
      taken should not be empty
      taken.distinct should have size taken.size.toLong
      all(taken.map(_._2.size)) shouldBe 12L
      Await.result(replacer, 60.seconds) should be <= 2
    finally pool.shutdownNow()
  }
