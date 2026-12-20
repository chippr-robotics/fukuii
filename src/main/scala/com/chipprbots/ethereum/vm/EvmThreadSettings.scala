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
    * EVM need at most 2,688 KiB there, the most of the six frame kinds, with a precompile at the leaf. 16 MiB is about
    * six times that, and costs address space, not memory: a thread's stack is reserved when it starts and committed as
    * it is used, so a thread that never runs a deep execution uses as little as any other.
    */
  val DefaultStackSize: Long = 16L * 1024 * 1024

  /** The least stack [[StackSizeProperty]] may set: 8 MiB, about three times the measured worst case, so that an
    * operator who lowers it keeps a margin for a JVM whose frames are larger than the measuring one's.
    */
  val LeastStackSize: Long = 8L * 1024 * 1024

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
            Left(s"-D$StackSizeProperty is $size bytes: it must be at least $LeastStackSize (8 MiB)")
          case Some(size) => Right(size)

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
