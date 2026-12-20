package com.chipprbots.ethereum.vm

import java.util.concurrent.atomic.AtomicReference

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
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
