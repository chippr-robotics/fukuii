package com.chipprbots.ethereum.vm

import java.util.concurrent.atomic.AtomicReference

/** The child-JVM side of EvmStackSizeSpec (B-1054): for each kind of [[DeepCalls]] execution, the least stack a thread
  * must be made with to run it on its own stack (`VM.runTopLevel`, no hop, no tracer), found by doubling from 256 KiB
  * and then halving the gap four times. Run with `-Xint`, so that every frame is an interpreter frame, the largest kind
  * a JVM makes: a compiled frame that is deoptimised in the middle of a deep execution becomes one.
  *
  * Prints one line per kind, `MIN <kind> <bytes> <deepest call depth>`, and `AT-1M <kind> <overflow|ok>` for a thread
  * of 1 MiB, the stack `-Xss1M` gives every other thread; then, for each kind run through `VM.run` on an EVM thread
  * made with the stack the parent's `-Dfukuii.evm.thread-stack-size` sets, `EVM-THREAD <stack> <kind> ok`; then `DONE`.
  */
object EvmStackProbe:

  private val Floor: Long = 256L * 1024
  private val Ceiling: Long = 1024L * 1024 * 1024
  private val Granule: Long = 64L * 1024

  /** `body` on a new thread of `size` bytes: its result, or None when the thread's stack overflowed. */
  private def onStack[A](size: Long, name: String)(body: => A): Option[A] =
    val outcome = new AtomicReference[Either[Throwable, Option[A]]](Right(None))
    val work: Runnable = () =>
      try outcome.set(Right(Some(body)))
      catch
        case _: StackOverflowError => outcome.set(Right(None))
        case e: Throwable          => outcome.set(Left(e))
    val thread = new Thread(null, work, name, size)
    thread.start()
    thread.join()
    outcome.get match
      case Left(e)       => throw e
      case Right(result) => result

  /** The deepest call depth `kind` reaches, traced, on a stack far deeper than it needs. It runs first, so that every
    * class and call site the execution uses is initialised and linked on a deep stack: one that overflowed a small
    * attempt's stack while it was initialised would stay unusable for the rest of this JVM, and every later attempt
    * would fail for that, not for its stack.
    */
  private def warmUp(kind: DeepCalls.Kind): Int =
    unwindOnce(kind)
    val tracer = new DeepCalls.DepthTracer
    val result = onStack(Ceiling, s"warm-up-$kind")(DeepCalls.runHere(kind, Some(tracer)))
      .getOrElse(throw new IllegalStateException(s"$kind overflowed a stack of $Ceiling bytes"))
    require(result.error.isEmpty, s"$kind ended in ${result.error}")
    tracer.deepest

  /** Thrown by [[unwindOnce]]'s tracer. */
  private object Unwind extends RuntimeException("unwinding the warm-up")

  /** Links the call sites only an exception reaches (B-1138). scalac compiles a `finally` block twice, for a frame that
    * returns and for one an exception leaves, each copy with its own `invokedynamic`. [[warmUp]]'s execution returns
    * from every frame, so without this the second copy would first be linked by an overflow, at the bottom of the stack
    * it overflowed; a link that fails there ends in a `BootstrapMethodError`, for the rest of this JVM.
    */
  private def unwindOnce(kind: DeepCalls.Kind): Unit =
    val tracer = new DeepCalls.DepthTracer:
      override def onStepStart[W <: WorldStateProxy[W, S], S <: Storage[S]](
          opCode: OpCode,
          state: ProgramState[W, S]
      ): Unit =
        if state.env.callDepth >= 2 then throw Unwind
    val unwound = onStack(Ceiling, s"unwind-$kind") {
      try
        val _ = DeepCalls.runHere(kind, Some(tracer))
        false
      catch case Unwind => true
    }
    require(unwound.contains(true), s"$kind did not unwind from call depth 2")

  /** Whether `kind` runs on a thread of `size` bytes, untraced, as block import runs it. Untraced also because a
    * tracer's exit hook runs in the `finally` of every frame an overflow unwinds, at the bottom of the stack.
    */
  private def fits(kind: DeepCalls.Kind, size: Long): Boolean =
    onStack(size, s"probe-$kind-$size") {
      val result = DeepCalls.runHere(kind, None)
      require(result.error.isEmpty, s"$kind ended in ${result.error}")
    }.isDefined

  private def roundUp(size: Long): Long = (size + Granule - 1) / Granule * Granule

  /** The least size found for `kind`. */
  private def least(kind: DeepCalls.Kind): Long =
    var failed = 0L
    var size = Floor
    while !fits(kind, size) do
      failed = size
      size = size * 2
      require(size <= Ceiling, s"$kind overflowed a stack of $Ceiling bytes")
    var enough = size
    var step = 0
    while step < 4 && enough - failed > Granule do
      val mid = roundUp((failed + enough) / 2)
      if fits(kind, mid) then enough = mid else failed = mid
      step += 1
    enough

  def main(args: Array[String]): Unit =
    val kinds = DeepCalls.Kind.values.toSeq
    val results = new java.util.concurrent.ConcurrentHashMap[DeepCalls.Kind, (Long, Int)]()
    val failures = new java.util.concurrent.ConcurrentLinkedQueue[Throwable]()
    val depths = kinds.map(kind => kind -> warmUp(kind)).toMap
    // one search per kind, side by side: each runs its attempts one at a time
    val searches = kinds.map { kind =>
      // A named Runnable: a lambda ending in try/catch followed by the thread name parses ambiguously (FatalErrors).
      val work: Runnable = () =>
        try
          val _ = results.put(kind, (least(kind), depths(kind)))
        catch
          case e: Throwable =>
            val _ = failures.add(e)
      val search = new Thread(work, s"search-$kind")
      search.start()
      search
    }
    searches.foreach(_.join())
    failures.forEach(e => e.printStackTrace())
    kinds.foreach { kind =>
      Option(results.get(kind)).foreach((bytes, depth) => println(s"MIN $kind $bytes $depth"))
    }
    val at1M = fits(DeepCalls.Kind.Call, 1024L * 1024)
    println(s"AT-1M ${DeepCalls.Kind.Call} ${if at1M then "ok" else "overflow"}")
    kinds.foreach { kind =>
      val result = new VM[MockWorldState, MockStorage](None).run(DeepCalls.context(kind))
      require(result.error.isEmpty, s"$kind ended in ${result.error}")
      println(s"EVM-THREAD ${EvmThreads.StackSize} $kind ok")
    }
    println("DONE")
    System.out.flush()
    sys.exit(if failures.isEmpty then 0 else 1)
