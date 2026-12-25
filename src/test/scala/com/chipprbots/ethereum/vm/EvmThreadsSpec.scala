package com.chipprbots.ethereum.vm

import java.util.concurrent.atomic.AtomicReference

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.domain.CanonicalHeadLock
import com.chipprbots.ethereum.ledger.ChainInsertLock
import com.chipprbots.ethereum.testing.Tags.*

/** B-1054: the EVM runs on [[EvmThreads]], whatever thread asks for an execution, and runs there exactly as it ran on
  * the caller.
  */
class EvmThreadsSpec extends AnyFlatSpec with Matchers:

  /** `body` on a new thread of `stackSize` bytes: what it returned, or what it threw. */
  private def onThread[A](stackSize: Long)(body: => A): Either[Throwable, A] =
    val outcome = new AtomicReference[Either[Throwable, A]](Left(new IllegalStateException("did not run")))
    val work: Runnable = () =>
      try outcome.set(Right(body))
      catch case e: Throwable => outcome.set(Left(e))
    val thread = new Thread(null, work, "small-stack-caller", stackSize)
    thread.start()
    thread.join()
    outcome.get

  private val SmallStack: Long = 256L * 1024

  "EvmThreads.run" should "run the body on an EVM thread when the caller is not one, and inline when it is" taggedAs (
    UnitTest,
    VMTest
  ) in {
    EvmThreads.onEvmThread shouldBe false
    val (outer, inner) = EvmThreads.run {
      val here = Thread.currentThread()
      (here, EvmThreads.run(Thread.currentThread()))
    }
    outer shouldBe a[EvmThreads.EvmThread]
    outer.getName should startWith("fukuii-evm-")
    inner shouldBe theSameInstanceAs(outer)
    (Thread.currentThread() should not).be(theSameInstanceAs(outer))
  }

  it should "rethrow the body's throwable on the caller, the same instance" taggedAs (UnitTest, VMTest) in {
    val thrown = new IllegalStateException("from the body")
    val caught = intercept[IllegalStateException](EvmThreads.run(throw thrown))
    caught shouldBe theSameInstanceAs(thrown)
    val fatal = new StackOverflowError("from the body")
    intercept[StackOverflowError](EvmThreads.run(throw fatal)) shouldBe theSameInstanceAs(fatal)
  }

  it should "carry the caller's read scope, and leave none on the EVM thread" taggedAs (UnitTest, VMTest) in {
    EvmThreads.run(ReadScope.isOpen) shouldBe false
    ReadScope.run {
      val scope = ReadScope.carried
      scope should not be empty
      EvmThreads.run(ReadScope.carried) shouldBe scope
    }
    EvmThreads.run(ReadScope.isOpen) shouldBe false
  }

  it should "finish the body when the waiting caller is interrupted, and keep the interrupt" taggedAs (
    UnitTest,
    VMTest
  ) in {
    Thread.currentThread().interrupt()
    EvmThreads.run(Thread.currentThread().isInterrupted) shouldBe false
    Thread.interrupted() shouldBe true
  }

  "VM.run" should "execute 1,025 frames of every kind from a caller with a 256 KiB stack" taggedAs (
    UnitTest,
    VMTest
  ) in {
    for kind <- DeepCalls.Kind.values do
      withClue(s"$kind: ") {
        val tracer = new DeepCalls.DepthTracer
        val result = onThread(SmallStack)(DeepCalls.run(kind, tracer))
        result.left.toOption shouldBe None
        result.toOption.get.error shouldBe None
        tracer.deepest shouldBe EvmConfig.MaxCallDepth
      }
  }

  // Why: a tracer sends every frame through the watched loop of `VM.exec`, so the test above says nothing of the stack
  // the unwatched loop needs, which is the one a block import runs (B-1167).
  it should "execute 1,025 untraced frames of every kind from there, to the result of the traced ones" taggedAs (
    UnitTest,
    VMTest
  ) in {
    for kind <- DeepCalls.Kind.values do
      withClue(s"$kind: ") {
        val untraced =
          onThread(SmallStack)(new VM[MockWorldState, MockStorage](None).run(DeepCalls.context(kind)))
        untraced.left.toOption shouldBe None
        // nothing watches the untraced depth: the traced run reports it, and the gas left shows both went as deep
        val tracer = new DeepCalls.DepthTracer
        val traced = DeepCalls.run(kind, tracer)
        tracer.deepest shouldBe EvmConfig.MaxCallDepth
        traced.error shouldBe None
        untraced.toOption.get shouldBe traced
      }
  }

  it should "give the result an execution on the caller's own stack gives, byte for byte" taggedAs (
    UnitTest,
    VMTest
  ) in {
    for kind <- DeepCalls.Kind.values do
      withClue(s"$kind: ") {
        // through VM.run, from a thread that is no EVM thread: on an EVM thread
        val hopped = DeepCalls.run(kind, new DeepCalls.DepthTracer)
        // on a thread with a stack deep enough of its own, with no hop: as the EVM ran before B-1054
        val direct =
          onThread(EvmThreads.StackSize)(DeepCalls.runHere(kind, Some(new DeepCalls.DepthTracer))).toOption.get
        hopped.error shouldBe direct.error
        hopped.gasRemaining shouldBe direct.gasRemaining
        hopped.gasRefund shouldBe direct.gasRefund
        hopped.returnData shouldBe direct.returnData
        hopped.logs shouldBe direct.logs
        hopped.addressesToDelete shouldBe direct.addressesToDelete
        hopped.world shouldBe direct.world
      }
  }

  // Why: a caller may wait in VM.run holding the chain's locks (the Engine API's newPayload holds ChainInsertLock and
  // executes each transaction through VM.run). The execution runs on an EVM thread, for which those reentrant locks are
  // another thread's, so an execution that took one would wait for its own caller forever.
  "VM.run" should "finish while its caller holds the head's lock and the chain insert lock" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val outcome = new AtomicReference[Either[Throwable, List[Int]]](Left(new IllegalStateException("did not finish")))
    val work: Runnable = () =>
      try
        // the head's lock first: the chain insert lock is taken inside it, never the other way round
        val depths = CanonicalHeadLock.held("EvmThreadsSpec") {
          ChainInsertLock.shared {
            DeepCalls.Kind.values.toList.map { kind =>
              val tracer = new DeepCalls.DepthTracer
              val result = DeepCalls.run(kind, tracer)
              result.error shouldBe None
              tracer.deepest
            }
          }
        }
        outcome.set(Right(depths))
      catch case e: Throwable => outcome.set(Left(e))
    // a daemon, joined with a bound: a regression would block it forever, and must fail this test, not hang the run
    val caller = new Thread(null, work, "lock-holding-caller", SmallStack)
    caller.setDaemon(true)
    caller.start()
    caller.join(60_000L)
    withClue("VM.run did not finish within 60 s while its caller held the head's lock and the chain insert lock: ") {
      caller.isAlive shouldBe false
    }
    outcome.get match
      case Right(depths) => all(depths) shouldBe EvmConfig.MaxCallDepth
      case Left(e)       => throw e
  }
