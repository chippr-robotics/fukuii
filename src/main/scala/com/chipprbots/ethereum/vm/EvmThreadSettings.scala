package com.chipprbots.ethereum.vm

/** What the EVM threads ([[EvmThreads]]) are made with, and when their pool is reported as large (B-1054).
  *
  * A separate object, with no state of its own, so that startup can check `-Dfukuii.evm.thread-stack-size` and refuse a
  * bad value with a message before anything initialises [[EvmThreads]], whose initialiser would otherwise fail on first
  * use with an `ExceptionInInitializerError`.
  */
object EvmThreadSettings:

  /** The system property that sets the stack of an EVM thread, in bytes. */
  val StackSizeProperty: String = "fukuii.evm.thread-stack-size"

  /** The stack of an EVM thread, in bytes, unless [[StackSizeProperty]] says otherwise.
    *
    * Measured (`EvmStackSizeSpec`, in a child JVM run with `-Xint`): the interpreter's frames are the largest a JVM
    * makes, and a compiled frame that is deoptimised in the middle of a deep execution becomes one. 1,025 frames of the
    * EVM needed at most 2,688 KiB there when this was set (B-1054), the most of the frame kinds and of a precompile at
    * the leaf, and 1,856 KiB in January 2027. 16 MiB is about six times the larger, and costs address space, not
    * memory: a thread's stack is reserved when it starts and committed as it is used, so a thread that never runs a
    * deep execution uses as little as any other.
    */
  val DefaultStackSize: Long = 16L * 1024 * 1024

  /** The least stack [[StackSizeProperty]] may set: 12 MiB, more than four times the worst case measured (4 times 2,688
    * KiB is 10.5 MiB), so that an operator who lowers it keeps a margin for a JVM whose frames are larger than the
    * measuring one's. `EvmStackSizeSpec` holds it to that. It was 8 MiB, about three times, before B-1057.
    */
  val LeastStackSize: Long = 12L * 1024 * 1024

  /** The largest stack [[StackSizeProperty]] may set: 256 MiB, about a hundred times the worst case measured. No
    * execution can use more, as the EVM bounds its depth, so a larger value is a mistake (a digit too many, a size in
    * the wrong unit): every thread would reserve that much address space, and a pool of [[LargePoolThreads]] of them
    * already reserves 64 GiB at this size.
    */
  val MostStackSize: Long = 256L * 1024 * 1024

  /** The stack [[StackSizeProperty]] sets, read from the system properties now: [[DefaultStackSize]] when it is not
    * set, and the reason when its value cannot be used.
    */
  def configuredStackSize: Either[String, Long] = parseStackSize(Option(System.getProperty(StackSizeProperty)))

  /** [[configuredStackSize]] for a value of the property, `None` when it is not set. */
  def parseStackSize(value: Option[String]): Either[String, Long] =
    value match
      case None => Right(DefaultStackSize)
      case Some(raw) =>
        raw.trim.toLongOption match
          case None =>
            Left(s"-D$StackSizeProperty is '$raw': it must be a whole number of bytes, e.g. $DefaultStackSize")
          case Some(size) if size < LeastStackSize =>
            Left(
              s"-D$StackSizeProperty is $size bytes: it must be at least $LeastStackSize (12 MiB, raised from 8 MiB). " +
                s"Set a larger value, or remove the option for the default, $DefaultStackSize (16 MiB)"
            )
          case Some(size) if size > MostStackSize =>
            Left(
              s"-D$StackSizeProperty is $size bytes: it must be at most $MostStackSize (256 MiB). Set a smaller value, " +
                s"or remove the option for the default, $DefaultStackSize (16 MiB)"
            )
          case Some(size) => Right(size)

  /** Why a process does not start on a stack size it cannot use, given [[configuredStackSize]]'s reason. */
  def refusal(reason: String): String = s"$reason. Refusing to start (B-1054)"

  /** What a `main` that does not run `FatalErrors.prepareProcess` runs first (B-1057): a value of [[StackSizeProperty]]
    * that cannot be used is said on stderr and ends the process with status 1, as the node says and ends it, not later
    * and only if an execution happens to need the EVM threads. It opens no log file, and installs no runtime, which a
    * one-shot tool has no use for.
    */
  def checkOrExit(exit: Int => Unit = code => sys.exit(code)): Unit =
    configuredStackSize.left.foreach { reason =>
      System.err.println(refusal(reason))
      exit(1)
    }

  /** How many live EVM threads make the pool worth a WARN. The pool has no bound of its own: one thread per caller that
    * waits for an execution, so a count above this says that many executions run at once.
    */
  val LargePoolThreads: Int = 256

  /** The least time between two of those WARNs, in nanoseconds: one a minute. */
  val LargePoolWarnEveryNanos: Long = 60L * 1000 * 1000 * 1000

  /** Whether a new thread that makes the pool `live` threads large is reported, at `now` (`System.nanoTime`), when the
    * last report was at `lastWarned` (`None`: never).
    */
  def warnLargePool(live: Int, now: Long, lastWarned: Option[Long]): Boolean =
    live > LargePoolThreads && lastWarned.forall(last => now - last >= LargePoolWarnEveryNanos)
