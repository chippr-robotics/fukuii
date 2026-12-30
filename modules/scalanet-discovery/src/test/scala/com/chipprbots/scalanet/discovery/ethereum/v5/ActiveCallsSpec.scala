package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.{InetAddress, InetSocketAddress}

import scala.concurrent.Await
import scala.concurrent.duration.*

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global
import com.chipprbots.scalanet.discovery.crypto.PublicKey
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scodec.bits.ByteVector

class ActiveCallsSpec extends AnyFlatSpec with Matchers:

  private def contact(n: Int, host: String = "192.0.2.1"): Contact =
    Contact(PublicKey(ByteVector.fromInt(n).padLeft(64).bits), address(host))
  private def address(host: String, port: Int = 30303) = new InetSocketAddress(InetAddress.getByName(host), port)
  private def nonce(n: Int): ByteVector = ByteVector.fromInt(n).padLeft(12)
  private def requestId(n: Int): ByteVector = ByteVector.fromInt(n)

  private def ping(n: Int, to: Contact): Call =
    Call(to, Payload.Ping(requestId(n), enrSeq = 1L), nonce(n)).unsafeRunSync()
  private def pong(n: Int): Payload.Pong = Payload.Pong(requestId(n), 1L, ByteVector.low(4), 30303)
  private def nodes(n: Int): Payload.Nodes = Payload.Nodes(requestId(n), total = 1, enrs = Nil)

  private def nothingWaits(call: Call): Unit =
    TestControl.executeEmbed(call.next.map(Option(_)).timeoutTo(1.hour, IO.none)).unsafeRunSync() shouldBe None
    ()

  behavior.of("ActiveCalls")

  it should "have one call to a node at a time, and no more than its cap" in {
    val calls = new ActiveCalls(maxCalls = 2)
    val first = ping(1, contact(1))
    calls.register(first) shouldBe true
    calls.register(ping(2, contact(1))) shouldBe false
    // The same node at another address is still the same node.
    calls.register(ping(2, contact(1, "192.0.2.9"))) shouldBe false
    calls.register(ping(3, contact(3))) shouldBe true
    calls.register(ping(4, contact(4))) shouldBe false
    calls.size shouldBe 2

    calls.remove(first)
    calls.register(ping(4, contact(4))) shouldBe true
  }

  it should "remove only the very call it is given" in {
    val calls = new ActiveCalls
    val current = ping(1, contact(1))
    calls.register(current)
    calls.remove(ping(2, contact(1)))
    calls.size shouldBe 1
    calls.remove(current)
    calls.remove(current)
    calls.size shouldBe 0
    calls.challengeableCount shouldBe 0
  }

  it should "give the right to answer a challenge once" in {
    val calls = new ActiveCalls
    val call = ping(1, contact(1))
    calls.register(call)
    calls.takeChallenge(nonce(2), call.peer.udpAddress) shouldBe None
    calls.takeChallenge(nonce(1), call.peer.udpAddress) shouldBe Some(call)
    calls.takeChallenge(nonce(1), call.peer.udpAddress) shouldBe None
    // It still waits for its answer.
    calls.answered(call.peer.sessionId, pong(1)) shouldBe true
  }

  it should "keep that right when the challenge comes from elsewhere" in {
    val calls = new ActiveCalls
    val call = ping(1, contact(1))
    calls.register(call)
    calls.takeChallenge(nonce(1), address("192.0.2.2")) shouldBe None
    calls.takeChallenge(nonce(1), address("192.0.2.1", 30304)) shouldBe None
    calls.takeChallenge(nonce(1), address("192.0.2.1")) shouldBe Some(call)
  }

  it should "know no challenge or answer to a call that is over" in {
    val calls = new ActiveCalls
    val call = ping(1, contact(1))
    calls.register(call)
    calls.remove(call)
    calls.takeChallenge(nonce(1), call.peer.udpAddress) shouldBe None
    calls.answered(call.peer.sessionId, pong(1)) shouldBe false
    nothingWaits(call)
  }

  it should "take an answer only by its request id, type, node and address" in {
    val calls = new ActiveCalls
    val call = ping(1, contact(1))
    calls.register(call)
    calls.answered(call.peer.sessionId, pong(2)) shouldBe false
    calls.answered(call.peer.sessionId, nodes(1)) shouldBe false
    calls.answered(contact(2).sessionId, pong(1)) shouldBe false
    calls.answered(contact(1, "192.0.2.2").sessionId, pong(1)) shouldBe false
    nothingWaits(call)
    calls.answered(call.peer.sessionId, pong(1)) shouldBe true
    call.next.unsafeRunSync() shouldBe CallEvent.Answer(pong(1))
  }

  it should "drop packets when more come than an answer may have" in {
    val calls = new ActiveCalls
    val call = Call(contact(1), Payload.FindNode(requestId(1), List(1)), nonce(1)).unsafeRunSync()
    calls.register(call)
    val taken = (1 to 20).map(_ => calls.answered(call.peer.sessionId, nodes(1)))
    taken.count(identity) shouldBe DiscoveryNetwork.MaxNodesPackets + 1
    taken.last shouldBe false
  }

  it should "wake a waiting fiber from a thread outside of the runtime" in {
    val calls = new ActiveCalls
    val call = ping(1, contact(1))
    calls.register(call)
    val waiting = call.next.unsafeToFuture()
    val network = new Thread(() =>
      calls.answered(call.peer.sessionId, pong(1)); ()
    )
    network.start()
    Await.result(waiting, 60.seconds) shouldBe CallEvent.Answer(pong(1))
    network.join()
  }
