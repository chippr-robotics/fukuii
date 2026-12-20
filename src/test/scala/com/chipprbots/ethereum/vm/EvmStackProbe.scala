package com.chipprbots.ethereum.vm

import java.util.concurrent.atomic.AtomicReference

/** The child-JVM side of EvmStackSizeSpec (B-1054): for each kind of [[DeepCalls]] execution, the least stack a thread
  * must be made with to run it on its own stack (`VM.runTopLevel`, no hop), found by doubling from 256 KiB and then
  * halving the gap four times. Run with `-Xint`, so that every frame is an interpreter frame, the largest kind a JVM
  * makes: a compiled frame that is deoptimised in the middle of a deep execution becomes one.
  *
  * Prints one line per kind, `MIN <kind> <bytes> <deepest call depth>`, and `AT-1M <kind> <overflow|ok>` for a thread
  * of 1 MiB, the stack `-Xss1M` gives every other thread; then `DONE`.
  */
object EvmStackProbe:

  private val Floor: Long = 256L * 1024
  private val Ceiling: Long = 1024L * 1024 * 1024
  private val Granule: Long = 64L * 1024

  /** The deepest call depth reached on a thread of `size` bytes, or None when its stack overflowed. */
  private def attempt(kind: DeepCalls.Kind, size: Long): Option[Int] =
    val outcome = new AtomicReference[Either[Throwable, Option[Int]]](Right(None))
    val work: Runnable = () =>
      val tracer = new DeepCalls.DepthTracer
      try
        val result = DeepCalls.runHere(kind, tracer)
        if result.error.isDefined then outcome.set(Left(new IllegalStateException(s"$kind ended in ${result.error}")))
        else outcome.set(Right(Some(tracer.deepest)))
      catch
        case _: StackOverflowError => outcome.set(Right(None))
        case e: Throwable          => outcome.set(Left(e))
    val thread = new Thread(null, work, s"probe-$kind-$size", size)
    thread.start()
    thread.join()
    outcome.get match
      case Left(e)      => throw e
      case Right(depth) => depth

  private def roundUp(size: Long): Long = (size + Granule - 1) / Granule * Granule

  /** The least size found for `kind`, and the depth reached with it. */
  private def least(kind: DeepCalls.Kind): (Long, Int) =
    var failed = 0L
    var size = Floor
    var reached = attempt(kind, size)
    while reached.isEmpty do
      failed = size
      size = size * 2
      require(size <= Ceiling, s"$kind overflowed a stack of $Ceiling bytes")
      reached = attempt(kind, size)
    var enough = size
    var depth = reached.get
    var step = 0
    while step < 4 && enough - failed > Granule do
      val mid = roundUp((failed + enough) / 2)
      attempt(kind, mid) match
        case Some(d) =>
          enough = mid
          depth = d
        case None => failed = mid
      step += 1
    (enough, depth)

  def main(args: Array[String]): Unit =
    val kinds = DeepCalls.Kind.values.toSeq
    val results = new java.util.concurrent.ConcurrentHashMap[DeepCalls.Kind, (Long, Int)]()
    val failures = new java.util.concurrent.ConcurrentLinkedQueue[Throwable]()
    // Every kind once on a stack far deeper than it needs, first: each class the execution loads is initialised here.
    // A class initialiser that overflowed a small attempt's stack would leave its class unusable for the rest of this
    // JVM (NoClassDefFoundError), and every later attempt would fail for that, not for its stack.
    kinds.foreach(kind => require(attempt(kind, Ceiling).isDefined, s"$kind overflowed a stack of $Ceiling bytes"))
    // one search per kind, side by side: each runs its attempts one at a time
    val searches = kinds.map { kind =>
      // A named Runnable: a lambda ending in try/catch followed by the thread name parses ambiguously (FatalErrors).
      val work: Runnable = () =>
        try
          val _ = results.put(kind, least(kind))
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
    val at1M = attempt(DeepCalls.Kind.Call, 1024L * 1024)
    println(s"AT-1M ${DeepCalls.Kind.Call} ${if at1M.isEmpty then "overflow" else "ok"}")
    println("DONE")
    System.out.flush()
    sys.exit(if failures.isEmpty then 0 else 1)
