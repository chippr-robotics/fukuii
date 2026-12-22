package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** B-871: the per-peer frame validation debt ([[FrameDebt]]), the queue of frame transactions waiting for claim
  * verification ([[FrameEvaluationQueue]]) and their configuration ([[FrameEvaluationConfig]]). Time is a hand-moved
  * clock, in milliseconds, as the pool's is.
  */
class FrameDebtSpec extends AnyFlatSpec with Matchers:

  private val ms = 1_000_000L

  private class Clock(var now: Long = 1_000_000L):
    def apply(): Long = now
    def advance(d: FiniteDuration): Unit = now += d.toMillis

  private def debt(config: FrameEvaluationConfig = FrameEvaluationConfig.Default) =
    val clock = new Clock
    (new FrameDebt(config, () => clock()), clock)

  "the frame debt" should "charge a peer, and decay one for one with the pool's clock" taggedAs UnitTest in {
    val (d, clock) = debt()
    d.owedBy("a") shouldBe 0L
    d.charge("a", 300 * ms)
    d.owedBy("a") shouldBe 300 * ms
    clock.advance(100.millis)
    d.owedBy("a") shouldBe 200 * ms
    d.charge("a", 50 * ms)
    d.owedBy("a") shouldBe 250 * ms
    clock.advance(1.second)
    d.owedBy("a") shouldBe 0L
    // another peer's debt is its own
    d.owedBy("b") shouldBe 0L
  }

  it should "withhold a peer only above the ceiling, and release it as the debt decays" taggedAs UnitTest in {
    val (d, clock) = debt(FrameEvaluationConfig.Default.copy(nodeShare = 0))
    d.charge("a", 10_000 * ms)
    d.withholds("a") shouldBe false // at the ceiling, not above it (go-ethereum: `> frameDebtCeiling`)
    d.charge("a", 1 * ms)
    d.withholds("a") shouldBe true
    d.withholds("b") shouldBe false
    clock.advance(1.millis)
    d.withholds("a") shouldBe false
  }

  it should "charge the node its share of every charge, and withhold every peer while the node is above the ceiling" taggedAs UnitTest in {
    val (d, clock) = debt()
    // go-ethereum's frameNodeRejectThrottle / frameRejectThrottle
    FrameEvaluationConfig.Default.nodeShare shouldBe 1.0 / 8
    (1 to 9).foreach(i => d.charge(s"peer-$i", 9_000 * ms))
    d.owedByNode shouldBe 9 * 9_000 * ms / 8
    // no peer is above the ceiling, but the node is: all are withheld, including one never charged
    (1 to 9).foreach(i => d.withholds(s"peer-$i") shouldBe true)
    d.withholds("never-charged") shouldBe true
    clock.advance((d.owedByNode - 10_000 * ms).nanos + 1.millis)
    d.withholds("never-charged") shouldBe false
  }

  it should "remember at most max-debtors, forgetting the least recently charged" taggedAs UnitTest in {
    val (d, clock) = debt(FrameEvaluationConfig.Default.copy(maxDebtors = 3, nodeShare = 0))
    d.charge("a", 1_000 * ms)
    d.charge("b", 1_000 * ms)
    d.charge("c", 1_000 * ms)
    d.charge("a", 1 * ms) // a is now the most recently charged
    d.charge("d", 1_000 * ms) // b, the least recently charged, goes
    d.size shouldBe 3
    d.owedBy("b") shouldBe 0L
    d.owedBy("a") shouldBe 1_001 * ms
    d.owedBy("c") shouldBe 1_000 * ms
    d.owedBy("d") shouldBe 1_000 * ms
    clock.advance(1.millis) // keep the clock honest; nothing else changes
    d.size shouldBe 3
  }

  it should "forget a debtor whose debt has decayed, so that the table holds only debtors who owe" taggedAs UnitTest in {
    val (d, clock) = debt(FrameEvaluationConfig.Default.copy(nodeShare = 0))
    d.charge("a", 10 * ms)
    d.charge("b", 1_000 * ms)
    clock.advance(20.millis)
    d.charge("c", 1 * ms)
    d.size shouldBe 2 // a, decayed, was dropped when c was charged
    d.owedBy("a") shouldBe 0L
  }

  it should "outlive nothing but decay: a debt owed is the debtor's whatever it does meanwhile" taggedAs UnitTest in {
    val (d, _) = debt()
    d.charge("node-1", 5_000 * ms)
    // the pool keys debt by node id, so a reconnection (a new connection id, the same node id) owes the same
    d.owedBy("node-1") shouldBe 5_000 * ms
    d.charge("node-1", 0L) // a zero charge changes nothing
    d.owedBy("node-1") shouldBe 5_000 * ms
  }

  "the charge for one refusal" should "be the floor, or the measured time times the factor when that is more" taggedAs UnitTest in {
    val c = FrameEvaluationConfig.Default
    c.chargeFloor shouldBe 40.millis // go-ethereum's frameRejectThrottle, here the least charged
    c.chargeFactor shouldBe 10.0
    c.charge(0L) shouldBe 40 * ms
    c.charge(1 * ms) shouldBe 40 * ms
    c.charge(23 * ms) shouldBe 230 * ms // 32 secp256k1 claims on the B-865 host, after B-870
    c.charge(-5L) shouldBe 40 * ms
    c.copy(chargeFactor = 0).charge(23 * ms) shouldBe 40 * ms // go-ethereum's fixed charge
    c.copy(chargeFactor = 1e30).charge(Long.MaxValue) shouldBe Long.MaxValue
  }

  "the charge for a refusal at the verdict (B-858 S4)" should "follow the table: signer cap measured, moved pool the floor, a head change nothing" taggedAs UnitTest in {
    import TxAdmission.Rejection
    val c = FrameEvaluationConfig.Default
    val elapsed = 1_000 * ms // 1 s measured, against the 40 ms floor
    val signerCap = Rejection.FrameSignerCap(Address(1), 4)
    val moved = Seq(
      Rejection.FramePayerExposure(Address(2), 1, 1, 1),
      Rejection.FramePaymasterCap(Address(3), 1),
      Rejection.FrameCapacityUnderpriced,
      Rejection.FrameSenderPending,
      Rejection.ReplaceUnderpriced,
      Rejection.ReplaceUnderpricedDetail("bump"),
      Rejection.InflightTxLimitReached,
      Rejection.AlreadyReserved
    )
    // the EIP-8151 signer cap: the prefix chose what it recovers, charged the time measured, factor 1 (B-858 review W6:
    // its share is the pool's state at the verdict, which the peer did not choose)
    c.admissionCharge(signerCap, elapsed, headMoved = false) shouldBe 1_000 * ms
    c.admissionCharge(signerCap, 1 * ms, headMoved = false) shouldBe 40 * ms // floor as today
    // the pool moved while the job ran: the floor, go-ethereum's flat frameRejectThrottle, or nothing with the knob off
    moved.foreach(r => c.admissionCharge(r, elapsed, headMoved = false) shouldBe 40 * ms)
    moved.foreach(r => c.copy(chargeMovedPool = false).admissionCharge(r, elapsed, headMoved = false) shouldBe 0L)
    c.copy(chargeMovedPool = false).admissionCharge(signerCap, elapsed, headMoved = false) shouldBe 1_000 * ms
    // the head moved since the job: nothing, whatever the refusal (go-ethereum charges ErrHeadChanged)
    (signerCap +: moved).foreach(r => c.admissionCharge(r, elapsed, headMoved = true) shouldBe 0L)
    // a refusal the dry run before the job made already, the node's own, or one a verdict cannot meet: nothing
    Seq(Rejection.NonceTooLow(1, 0), Rejection.FrameRetry("unreconciled"), Rejection.AlreadyKnown).foreach { r =>
      c.admissionCharge(r, elapsed, headMoved = false) shouldBe 0L
    }
  }

  "the charge for a verdict's refusal (B-858 S3, P1)" should "follow the table: claims and static trace rules the factor, other simulated refusals and crashes measured once" taggedAs UnitTest in {
    import TxAdmission.Rejection
    val c = FrameEvaluationConfig.Default
    val elapsed = 100 * ms // 1 s at the factor, 100 ms measured once, both above the 40 ms floor
    // a claim's refusal (not simulated), or a verifier that threw on the bytes: the factor, unchanged
    c.verdictCharge(Rejection.FrameClaim(0), elapsed, simulated = false, crashed = false) shouldBe 1_000 * ms
    c.verdictCharge(Rejection.FrameClaim(0), elapsed, simulated = false, crashed = true) shouldBe 1_000 * ms
    // a trace rule the relayer could check on the code alone: the factor
    val static = Seq(
      "banned opcode SLOAD",
      "banned opcode BLOCKHASH",
      "timestamp outside canonical expiry verifier",
      "gas not followed by call",
      "value-bearing call or creation",
      "creation outside deploy frame",
      "creation outside sender deploy",
      "storage write outside sender deploy",
      "foreign storage read",
      "frame gas usage read"
    )
    static.foreach { rule =>
      FrameEvaluationConfig.staticTraceRule(rule) shouldBe true
      c.verdictCharge(Rejection.FrameTrace(rule), elapsed, simulated = true, crashed = false) shouldBe 1_000 * ms
      // the same rule from a simulation that crashed: once
      c.verdictCharge(Rejection.FrameTrace(rule), elapsed, simulated = true, crashed = true) shouldBe 100 * ms
    }
    // a trace rule that depends on the state the prefix met (the code at a target, a nested call's gas, a deploy's
    // result): once
    val stateful = Seq(
      "delegated nested target",
      "empty nested target",
      "out of gas in nested call",
      "unpaired call exit",
      "deploy sender already has code",
      "delegated deploy factory",
      "deploy installed no sender code",
      "banned opcodeX" // not the prefix's form: no static rule by accident
    )
    stateful.foreach { rule =>
      FrameEvaluationConfig.staticTraceRule(rule) shouldBe false
      c.verdictCharge(Rejection.FrameTrace(rule), elapsed, simulated = true, crashed = false) shouldBe 100 * ms
    }
    // any other simulated refusal (a VERIFY frame that reverted, no approval): once, and the floor below it
    c.verdictCharge(Rejection.FramePrefixInvalid("no approval"), elapsed, simulated = true, crashed = false) shouldBe
      100 * ms
    c.verdictCharge(Rejection.FramePrefixInvalid("no approval"), 1 * ms, simulated = true, crashed = false) shouldBe
      40 * ms
    c.verdictCharge(Rejection.FramePrefixInvalid("threw"), elapsed, simulated = true, crashed = true) shouldBe 100 * ms
  }

  "txPool.frame-evaluation" should "default to go-ethereum's numbers where it has the knob, and read every key" taggedAs UnitTest in {
    val shipped = FrameEvaluationConfig(ConfigFactory.load().getConfig("fukuii.txPool"))
    shipped shouldBe FrameEvaluationConfig.Default
    shipped.debtCeiling shouldBe 10.seconds // frameDebtCeiling
    shipped.maxDebtors shouldBe 4096 // maxFrameDebtors
    FrameEvaluationConfig(ConfigFactory.parseString("x = 1")) shouldBe FrameEvaluationConfig.Default
    val set = FrameEvaluationConfig(
      ConfigFactory.parseString(
        """frame-evaluation {
          |  debt-ceiling = 3.seconds
          |  max-debtors = 7
          |  node-share = 0.5
          |  charge-floor = 2.millis
          |  charge-factor = 4
          |  parallelism = 2
          |  max-queued = 9
          |  max-queued-bytes = 1 KiB
          |  max-queued-per-peer = 5
          |  charge-moved-pool = false
          |  peer-expiry-margin = 6.seconds
          |  expiry-charge-window = 0
          |  job-timeout = 5.seconds
          |}""".stripMargin
      )
    )
    set shouldBe FrameEvaluationConfig(
      3.seconds,
      7,
      0.5,
      2.millis,
      4.0,
      2,
      9,
      1024L,
      5,
      false,
      6.seconds,
      Duration.Zero,
      5.seconds
    )
    // B-892: the watchdog's bound, fukuii policy
    shipped.jobTimeout shouldBe 30.seconds
    an[IllegalArgumentException] should be thrownBy FrameEvaluationConfig.Default.copy(jobTimeout = 999.millis)
    // B-858: moved-pool refusals charged by default
    shipped.chargeMovedPool shouldBe true
    // B-858 S3: the expiry rules, fukuii policy
    shipped.peerExpiryMargin shouldBe 12.seconds
    shipped.expiryChargeWindow shouldBe 96.seconds
    set.chargesExpiry(1) shouldBe false // the window 0 disables it
    shipped.chargesExpiry(96) shouldBe true
    shipped.chargesExpiry(97) shouldBe false
    shipped.peerExpiryMarginSeconds shouldBe BigInt(12)
    an[IllegalArgumentException] should be thrownBy FrameEvaluationConfig.Default.copy(peerExpiryMargin = (-1).second)
    an[IllegalArgumentException] should be thrownBy FrameEvaluationConfig.Default.copy(expiryChargeWindow = (-1).second)
    an[IllegalArgumentException] should be thrownBy FrameEvaluationConfig.Default.copy(parallelism = 0)
    an[IllegalArgumentException] should be thrownBy FrameEvaluationConfig.Default.copy(nodeShare = 2)
  }

  // --- the queue -------------------------------------------------------------------------------------------------

  private def job(
      debtor: String,
      n: Int,
      bytes: Long = 100,
      peer: Option[String] = None,
      sender: Option[Int] = None
  ): FrameEvaluation.Job =
    val tx = FrameTransaction(1, Vector.empty, n, Address(sender.getOrElse(n) + 1), Vector.empty, 0, 0, Nil)
    FrameEvaluation.Job(
      SignedTransactionWithSender(SignedTransaction(tx), tx.sender),
      tx,
      PeerId(peer.getOrElse(debtor)),
      debtor,
      bytes,
      FramePoolAdmission.ClaimRules(warmAccess = 100),
      com.chipprbots.ethereum.Fixtures.Blocks.ValidBlock.header,
      com.chipprbots.ethereum.domain.Account.empty()
    )

  "the evaluation queue" should "take one debtor at a time, round robin, and run no more than parallelism" taggedAs UnitTest in {
    val q = new FrameEvaluationQueue(FrameEvaluationConfig.Default.copy(parallelism = 2))
    val a = (1 to 3).map(job("a", _))
    val b = (11 to 12).map(job("b", _))
    (a ++ b).foreach(j => q.offer(j) shouldBe Right(()))
    q.queued shouldBe 5
    val first = q.next().get
    q.start(first, ticket = 0, startedAt = 0)
    val second = q.next().get
    q.start(second, ticket = 0, startedAt = 0)
    Seq(first, second) shouldBe Seq(a(0), b(0))
    q.next() shouldBe None // two run
    q.holds(a(0).payloadHash) shouldBe true
    q.finish(first, ticket = 0)
    q.holds(a(0).payloadHash) shouldBe false
    val third = q.next().get
    third shouldBe a(1)
    q.discard(third)
    q.next() shouldBe Some(b(1))
  }

  it should "put a re-dispatched job first: ahead of its debtor's waiting jobs, its debtor first in the round robin (B-858 S3, M1)" taggedAs UnitTest in {
    val q = new FrameEvaluationQueue(FrameEvaluationConfig.Default.copy(parallelism = 1))
    val a = (1 to 2).map(job("a", _))
    val b = (11 to 12).map(job("b", _))
    // b waited longest; a's 1 is waiting, a's 2 is the re-dispatch
    Seq(b(0), a(0), b(1)).foreach(j => q.offer(j) shouldBe Right(()))
    q.offerFirst(a(1)) shouldBe Right(())
    q.queued shouldBe 4
    def take(): FrameEvaluation.Job =
      val j = q.next().get
      q.discard(j)
      j
    // then a goes to the back as after any turn: b, then a's waiting one, then b's
    Seq.fill(4)(take()) shouldBe Seq(a(1), b(0), a(0), b(1))
    // the same bounds as offer
    val full = new FrameEvaluationQueue(FrameEvaluationConfig.Default.copy(maxQueued = 1))
    full.offer(job("a", 1)) shouldBe Right(())
    full.offerFirst(job("b", 2)) shouldBe Left(full.Refusal.Full)
    full.offerFirst(job("a", 3, sender = Some(1))) shouldBe Left(full.Refusal.SenderQueued)
  }

  it should "refuse past its count, its bytes, and a debtor's share, counting a running job in the share" taggedAs UnitTest in {
    val q = new FrameEvaluationQueue(
      FrameEvaluationConfig.Default.copy(maxQueued = 3, maxQueuedBytes = 250, maxQueuedPerPeer = 2)
    )
    q.offer(job("a", 1)) shouldBe Right(())
    q.offer(job("a", 2)) shouldBe Right(())
    q.offer(job("a", 3)) shouldBe Left(q.Refusal.PeerShareFull)
    q.offer(job("b", 4, bytes = 51)) shouldBe Left(q.Refusal.Full) // 251 bytes
    q.offer(job("b", 5, bytes = 50)) shouldBe Right(())
    q.offer(job("c", 6, bytes = 0)) shouldBe Left(q.Refusal.Full) // three queued
    val running = q.next().get
    q.start(running, ticket = 0, startedAt = 0)
    running.debtor shouldBe "a"
    // a's running job still counts against its share; c now fits in the count
    q.offer(job("a", 7, bytes = 0)) shouldBe Left(q.Refusal.PeerShareFull)
    q.offer(job("c", 8, bytes = 0)) shouldBe Right(())
    q.finish(running, ticket = 0)
    // a's share has room again, the count has not: a2, b5 and c8 wait
    q.offer(job("a", 9, bytes = 0)) shouldBe Left(q.Refusal.Full)
    q.clearWaiting() shouldBe 3
    (q.queued, q.bytes, q.inFlight) shouldBe (0, 0L, 0)
    q.offer(job("a", 10)) shouldBe Right(())
  }

  it should "be untouched by a finish for a job it does not run" taggedAs UnitTest in {
    val q = new FrameEvaluationQueue(FrameEvaluationConfig.Default.copy(maxQueuedPerPeer = 1))
    q.offer(job("a", 1)) shouldBe Right(())
    q.finish(job("a", 2), ticket = 0) shouldBe false
    q.offer(job("a", 3)) shouldBe Left(q.Refusal.PeerShareFull)
    q.holds(ByteString(1)) shouldBe false
  }

  it should "name the jobs started at or before a time, and release a slot once per ticket (B-892)" taggedAs UnitTest in {
    val q = new FrameEvaluationQueue(FrameEvaluationConfig.Default.copy(parallelism = 2, maxQueuedPerPeer = 1))
    val (early, late) = (job("a", 1), job("b", 2))
    Seq(early, late).foreach(j => q.offer(j) shouldBe Right(()))
    q.start(q.next().get, ticket = 1, startedAt = 1_000)
    q.start(q.next().get, ticket = 2, startedAt = 5_000)
    q.overdue(999) shouldBe empty
    q.overdue(1_000) shouldBe Seq(early -> 1L)
    q.overdue(5_000).toSet shouldBe Set(early -> 1L, late -> 2L)
    // given up under its ticket: released, its debtor's share free again
    q.finish(early, 1) shouldBe true
    (q.inFlight, q.heldFor("a")) shouldBe (1, 0)
    q.overdue(5_000) shouldBe Seq(late -> 2L)
    // its late completion releases nothing more
    q.finish(early, 1) shouldBe false
    // nor does a completion under another ticket, while the same hash runs again under a new one
    q.offer(early) shouldBe Right(())
    q.start(q.next().get, ticket = 3, startedAt = 6_000)
    q.finish(early, 1) shouldBe false
    (q.inFlight, q.heldFor("a"), q.holds(early.payloadHash)) shouldBe (2, 1, true)
    q.offer(job("a", 4)) shouldBe Left(q.Refusal.PeerShareFull)
    q.finish(early, 3) shouldBe true
    (q.inFlight, q.heldFor("a")) shouldBe (1, 0)
  }

  it should "be given tickets drawn process-wide, so no two pool incarnations hand out the same one (B-892, beacon N2)" taggedAs UnitTest in {
    val drawn = Vector.fill(3)(PendingTransactionsManager.nextFrameTicket())
    drawn shouldBe drawn.sorted
    drawn.distinct.size shouldBe 3
  }

  it should "queue one job per sender per debtor, and take a second once the first is released" taggedAs UnitTest in {
    val q = new FrameEvaluationQueue(FrameEvaluationConfig.Default)
    val first = job("a", 1, sender = Some(7))
    q.offer(first) shouldBe Right(())
    q.holdsSender("a", first.sender) shouldBe true
    q.holdsSender("b", first.sender) shouldBe false
    // the same debtor, the same sender, at another nonce: not queued, and not counted against a's share
    q.offer(job("a", 2, sender = Some(7))) shouldBe Left(q.Refusal.SenderQueued)
    q.heldFor("a") shouldBe 1
    // another debtor's transaction of that sender is queued: a's job cannot turn it away
    val other = job("b", 3, sender = Some(7))
    q.offer(other) shouldBe Right(())
    val running = q.next().get
    q.start(running, ticket = 0, startedAt = 0)
    running shouldBe first
    q.offer(job("a", 4, sender = Some(7))) shouldBe Left(q.Refusal.SenderQueued) // running counts too
    q.finish(running, ticket = 0)
    q.holdsSender("a", first.sender) shouldBe false
    q.holdsSender("b", first.sender) shouldBe true
    q.offer(job("a", 5, sender = Some(7))) shouldBe Right(())
    // removePeer and clearWaiting release the pair as well
    q.removePeer(PeerId("b")) shouldBe 1
    q.holdsSender("b", first.sender) shouldBe false
    q.clearWaiting() shouldBe 1
    q.holdsSender("a", first.sender) shouldBe false
  }

  it should "forget a disconnected connection's waiting jobs, by connection, and keep its running ones" taggedAs UnitTest in {
    val q = new FrameEvaluationQueue(FrameEvaluationConfig.Default.copy(parallelism = 1))
    // one node (debtor n) on two connections, and another peer
    val n1 = (1 to 3).map(i => job("n", i, peer = Some("conn-1")))
    val n2 = (11 to 12).map(i => job("n", i, peer = Some("conn-2")))
    val other = job("o", 21)
    (n1 ++ n2 :+ other).foreach(j => q.offer(j) shouldBe Right(()))
    val running = q.next().get
    q.start(running, ticket = 0, startedAt = 0)
    running shouldBe n1.head
    (q.queued, q.heldFor("n"), q.bytes) shouldBe (5, 5, 500L)
    q.removePeer(PeerId("conn-1")) shouldBe 2 // n1(1) and n1(2) waited; n1(0) runs
    (q.queued, q.heldFor("n"), q.bytes, q.inFlight) shouldBe (3, 3, 300L, 1)
    n1.drop(1).foreach { j =>
      q.holds(j.payloadHash) shouldBe false
      q.holdsSender(j.debtor, j.sender) shouldBe false
    }
    q.holds(running.payloadHash) shouldBe true
    q.removePeer(PeerId("conn-9")) shouldBe 0
    q.finish(running, ticket = 0)
    q.heldFor("n") shouldBe 2
    // the rest still come out, round robin
    Iterator.continually(q.next()).takeWhile(_.isDefined).flatten.toVector.foreach(q.discard)
    (q.queued, q.heldFor("n"), q.heldFor("o"), q.bytes) shouldBe (0, 0, 0, 0L)
  }

  // --- the evaluator: the promise is completed on every exit ------------------------------------------------------

  /** Runs a task on the calling thread and keeps what it throws, as a pool thread's handler would see it. */
  final private class Inline extends scala.concurrent.ExecutionContext:
    var thrown: Option[Throwable] = None
    def execute(r: Runnable): Unit =
      try r.run()
      catch case t: Throwable => thrown = Some(t)
    def reportFailure(t: Throwable): Unit = thrown = Some(t)

  private def verdictOf(f: scala.concurrent.Future[FrameEvaluation.Verdict]) = f.value.getOrElse(fail("not completed"))

  "the claim evaluator" should "fail its future, not hang, when the ticker throws before the verification" taggedAs UnitTest in {
    val ec = new Inline
    val evaluator = FrameClaimEvaluator.onExecutor(ec, () => throw new IllegalStateException("ticker"), _ => None)
    verdictOf(evaluator.evaluate(job("a", 1))).failed.get.getMessage shouldBe "ticker"
    ec.thrown shouldBe None
  }

  it should "fail its future, and rethrow, when a fatal error is thrown while the crash verdict is built" taggedAs UnitTest in {
    val ec = new Inline
    var calls = 0
    val ticker = () =>
      calls += 1
      if calls == 1 then 0L else throw new LinkageError("ticker") // the second call is inside the crash handler
    val evaluator = FrameClaimEvaluator.onExecutor(ec, ticker, _ => throw new IllegalArgumentException("verifier"))
    val result = verdictOf(evaluator.evaluate(job("a", 1)))
    result.isFailure shouldBe true
    ec.thrown.map(_.getMessage) shouldBe Some("ticker")
  }

  it should "fail its future when a non-fatal error is thrown while the crash verdict is built" taggedAs UnitTest in {
    val ec = new Inline
    var calls = 0
    val ticker = () =>
      calls += 1
      if calls == 1 then 0L else throw new IllegalStateException("ticker")
    val evaluator = FrameClaimEvaluator.onExecutor(ec, ticker, _ => throw new IllegalArgumentException("verifier"))
    verdictOf(evaluator.evaluate(job("a", 1))).failed.get.getMessage shouldBe "ticker"
    ec.thrown shouldBe None
  }

  it should "still give a crash verdict for a verifier that throws, and a verdict for one that answers" taggedAs UnitTest in {
    val ec = new Inline
    var t = 0L
    val ticker = () =>
      t += 5; t
    val crashing = FrameClaimEvaluator.onExecutor(ec, ticker, _ => throw new IllegalArgumentException("verifier"))
    val crash = verdictOf(crashing.evaluate(job("a", 1))).get
    (crash.rejection.isDefined, crash.elapsedNanos, crash.crash.isDefined) shouldBe (true, 5L, true)
    val answering = FrameClaimEvaluator.onExecutor(ec, ticker, _ => None)
    verdictOf(answering.evaluate(job("a", 1))).get shouldBe FrameEvaluation.Verdict(None, 5L)
  }
