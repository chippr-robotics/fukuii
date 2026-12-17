package com.chipprbots.ethereum.vm

import java.util.concurrent.Callable
import java.util.concurrent.Executors

import org.apache.pekko.util.ByteString

import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*
import scala.util.Random
import scala.util.control.NonFatal

import com.chipprbots.ethereum.crypto.kec256ZeroPadded
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.vm.oracle.ImmutableMemory

/** Spec 021 S4, GT-2 for memory (T083, T089; research R-12 "S4's memory differential", quickstart §2b, data-model §9):
  * generated operation sequences applied to the oracle, `vm.oracle.ImmutableMemory` (today's `Memory`, verbatim), and
  * to the memory under test through [[SubjectMemory]], compared after every operation.
  *
  * Shared by the fast suite (`MemoryDifferentialSpec`, `VMTest`, >= 10^3 sequences) and the full suite
  * (`MemoryDifferentialFullSpec`, `DifferentialTest`, >= 10^6).
  *
  * '''The operations''' (S4's API, contracts/memory.md §2), each given its S4 meaning on the oracle: `write`,
  * `writePadded`, the word and byte stores, `loadWord` (MLOAD: expands), `copyOut`, `view` and `hashRegion` (read only:
  * `size` unchanged), `expand(end)`, `move` (MCOPY: `size` covers both regions) and `snapshot`.
  *
  * '''Compared after every operation''':
  *   - `size`, and the materialised length (`written`: the oracle's `underlying.length`, read reflectively so the
  *     oracle stays verbatim) whenever the subject has a buffer;
  *   - every byte returned; a word by value; `hashRegion` against the oracle's streamed digest;
  *   - isolation (M06): every earlier `copyOut` result still holds the bytes it was taken with; a `view` equals
  *     `copyOut` of the same region when taken (it is not expected to survive a later write: Rule M7);
  *   - (T089, B7) the heap: the buffer is longer than `written`, and no longer than 1.5 × `written` + 1 KiB.
  *
  * At the end of each sequence: every snapshot still equals the oracle as it was when the snapshot was taken (size,
  * content, `toString`), and `equals`, `hashCode` and `toString` agree with the oracle's (M12), also against a memory
  * with the same content materialised differently.
  *
  * '''Offsets''' (R-12): near `written`, at the growth points 1 KiB × 1.5^k, at 32-byte boundaries, at the 1 MiB zero
  * page's edge, small, and (in one sequence in 32, a "big" one) up to 4 MiB materialised. `expand` and the reads reach
  * about 1.5 GB of logical size without writing. Sizes stay mostly small because the oracle copies its whole prefix on
  * every store.
  *
  * '''Determinism''': sequence `i` of a run draws from `Random(seed ^ i * K)`, so the set does not depend on the core
  * count; batches only run in parallel.
  */
// scalastyle:off magic.number
object MemoryDifferentialRows:

  // ── The operations ──────────────────────────────────────────────────────────────────────────────────────────────

  enum MemOp:
    case Write(offset: Int, data: ByteString)
    case WritePadded(offset: Int, size: Int, src: ByteString, from: Int, len: Int)
    case StoreWord(offset: Int, word: UInt256)
    case StoreByte(offset: Int, b: Byte)
    case LoadWord(offset: Int)
    case CopyOut(offset: Int, n: Int)
    case View(offset: Int, n: Int)
    case HashRegion(offset: Int, n: Int)
    case Expand(end: Int)
    case Move(dst: Int, src: Int, n: Int)
    case Snapshot

    override def toString: String = this match
      case Write(o, d)                  => s"write($o, ${d.length} bytes)"
      case WritePadded(o, s, src, f, l) => s"writePadded($o, $s, ${src.length} bytes, $f, $l)"
      case StoreWord(o, w)              => s"storeWord($o, ${w.toHexString})"
      case StoreByte(o, b)              => s"storeByte($o, $b)"
      case LoadWord(o)                  => s"loadWord($o)"
      case CopyOut(o, n)                => s"copyOut($o, $n)"
      case View(o, n)                   => s"view($o, $n)"
      case HashRegion(o, n)             => s"hashRegion($o, $n)"
      case Expand(e)                    => s"expand($e)"
      case Move(d, s, n)                => s"move($d, $s, $n)"
      case Snapshot                     => "snapshot"

  import MemOp.*

  // ── The oracle, with S4's meanings ──────────────────────────────────────────────────────────────────────────────

  private val underlyingField =
    val f = classOf[ImmutableMemory].getDeclaredField("underlying")
    f.setAccessible(true)
    f

  /** The oracle's materialised bytes (today's `underlying`). */
  def storedOf(o: ImmutableMemory): ByteString = underlyingField.get(o).asInstanceOf[ByteString]

  /** `toString` with the class name removed, so the oracle's and the subject's compare. */
  def body(s: String): String = s.substring(s.indexOf('('))

  final class OracleMemory:
    var o: ImmutableMemory = ImmutableMemory.empty
    def size: Int = o.size
    def written: Int = storedOf(o).length

    def apply(op: MemOp): Any = op match
      case Write(off, data) =>
        o = o.store(UInt256(off), data)
      case WritePadded(off, size, src, from, len) =>
        if size > 0 then
          val data = src.slice(from, from + math.min(len, size))
          o = o.store(UInt256(off), data ++ ByteString(new Array[Byte](size - data.length)))
      case StoreWord(off, w) => o = o.store(UInt256(off), w)
      case StoreByte(off, b) => o = o.store(UInt256(off), b)
      case LoadWord(off) =>
        val (w, o1) = o.load(UInt256(off))
        o = o1
        w
      case CopyOut(off, n) => o.load(UInt256(off), UInt256(n))._1
      case View(off, n)    => o.load(UInt256(off), UInt256(n))._1
      case HashRegion(off, n) =>
        val (prefix, zeroTail, _) = o.loadZeroPadded(UInt256(off), UInt256(n))
        ByteString(kec256ZeroPadded(prefix.toArray, zeroTail))
      case Expand(end) => o = o.expand(UInt256.Zero, UInt256(end))
      case Move(dst, src, n) =>
        if n > 0 then
          val (data, o1) = o.load(UInt256(src), UInt256(n))
          o = o1.store(UInt256(dst), data)
      case Snapshot => o

  def applySubject(s: SubjectMemory, op: MemOp): Any = op match
    case Write(off, data)                       => s.write(off, data)
    case WritePadded(off, size, src, from, len) => s.writePadded(off, size, src, from, len)
    case StoreWord(off, w)                      => s.storeWord(off, w)
    case StoreByte(off, b)                      => s.storeByte(off, b)
    case LoadWord(off)                          => s.loadWord(off)
    case CopyOut(off, n)                        => s.copyOut(off, n)
    case View(off, n)                           => s.view(off, n)
    case HashRegion(off, n)                     => ByteString(s.hashRegion(off, n))
    case Expand(end)                            => s.expand(end)
    case Move(dst, src, n)                      => s.move(dst, src, n)
    case Snapshot                               => s.snapshot()

  // ── The heap bound (T089, B7) ───────────────────────────────────────────────────────────────────────────────────

  /** None when the bound holds, else why not. A memory with no buffer yet (nothing written) holds it trivially. */
  def heapViolation(s: SubjectMemory): Option[String] = s.heap match
    case None => Some("the memory under test reports no buffer (written, capacity): the immutable Memory has none")
    case Some((written, capacity)) =>
      if capacity == 0 && written == 0 then None
      else if capacity <= written then Some(s"capacity $capacity <= written $written: a view could be the whole array")
      else if capacity.toLong > written.toLong * 3 / 2 + 1024 then
        Some(s"capacity $capacity > 1.5 × written $written + 1 KiB")
      else None

  // ── Running one sequence ────────────────────────────────────────────────────────────────────────────────────────

  private val MaxRetained = 4
  private val MaxRetainedBytes = 4096

  /** Runs `ops` on both sides. Returns the first difference, or None. `checkHeap` adds T089's heap check. */
  def runSequence(ops: Seq[MemOp], checkHeap: Boolean): Option[String] =
    val oracle = new OracleMemory
    val subject = SubjectMemory.empty
    val escaped = ArrayBuffer.empty[(ByteString, ByteString, Int)] // (subject's result, expected bytes, op index)
    val snapshots = ArrayBuffer.empty[(Memory, ImmutableMemory, Int)]
    def fail(i: Int, what: String): Option[String] =
      Some(s"op $i of ${ops.size} (${ops(i)}): $what; ops so far: ${ops.take(i + 1).mkString(", ")}")
    var i = 0
    var failure: Option[String] = None
    while failure.isEmpty && i < ops.size do
      val op = ops(i)
      val expected = oracle(op)
      val actual = applySubject(subject, op)
      failure = (op, expected, actual) match
        case (_: View, e: ByteString, a: ByteString) =>
          val viaCopy = subject.copyOut(op.asInstanceOf[View].offset, op.asInstanceOf[View].n)
          if a != e then fail(i, s"view differs from the oracle's bytes (length ${a.length} vs ${e.length})")
          else if a != viaCopy then fail(i, "view differs from copyOut of the same region")
          else None
        case (_, e: ByteString, a: ByteString) =>
          if a != e then fail(i, s"bytes differ (length ${a.length} vs ${e.length})")
          else
            if op.isInstanceOf[CopyOut] && a.length <= MaxRetainedBytes then
              if escaped.size >= MaxRetained then escaped.remove(0)
              escaped += ((a, e, i))
            None
        case (_, e: UInt256, a: UInt256) =>
          if a != e then fail(i, s"word ${a.toHexString} != ${e.toHexString}") else None
        case (Snapshot, e: ImmutableMemory, a: Memory) =>
          if snapshots.size >= 2 then snapshots.remove(0)
          snapshots += ((a, e, i))
          None
        case (_, (), ()) => None
        case (_, e, a)   => fail(i, s"result kinds differ: $a vs $e")
      if failure.isEmpty && subject.size != oracle.size then
        failure = fail(i, s"size ${subject.size} != oracle ${oracle.size}")
      if failure.isEmpty then
        subject.heap.foreach { (written, _) =>
          if written != oracle.written then failure = fail(i, s"written $written != oracle ${oracle.written}")
        }
      if failure.isEmpty && checkHeap then failure = heapViolation(subject).flatMap(v => fail(i, v))
      if failure.isEmpty then
        failure = escaped.collectFirst {
          case (a, e, k) if a != e => s"op $i (${ops(i)}): the copyOut result of op $k (${ops(k)}) changed"
        }
      i += 1
    if failure.isEmpty then
      failure = snapshots.collectFirst {
        case (a, e, k) if a.size != e.size || body(a.toString) != body(e.toString) =>
          s"the snapshot of op $k changed by the end of the sequence: ${ops.mkString(", ")}"
      }
    if failure.isEmpty then failure = identityDifference(subject, oracle).map(d => s"$d; ops: ${ops.mkString(", ")}")
    failure

  /** M12: `equals`, `hashCode` and `toString` against the oracle's, and `equals` against the same content materialised
    * differently (only its non-zero prefix written, then expanded).
    */
  def identityDifference(subject: SubjectMemory, oracle: OracleMemory): Option[String] =
    val m = subject.memory
    val stored = storedOf(oracle.o)
    var end = stored.length
    while end > 0 && stored(end - 1) == 0 do end -= 1
    val rebuilt = SubjectMemory.empty
    rebuilt.write(0, stored.take(end))
    rebuilt.expand(oracle.size)
    if m.hashCode != oracle.o.hashCode then Some(s"hashCode ${m.hashCode} != oracle ${oracle.o.hashCode}")
    else if body(m.toString) != body(oracle.o.toString) then Some(s"toString $m != oracle ${oracle.o}")
    else if m != rebuilt.memory then Some("not equal to the same content materialised differently")
    else if m.hashCode != rebuilt.memory.hashCode then Some("hashCode depends on how much is materialised")
    else if m != m then Some("not equal to itself")
    else None

  // ── Generators ──────────────────────────────────────────────────────────────────────────────────────────────────

  private val MaxInt = Int.MaxValue
  private val ZeroPage = 1 << 20
  private val GrowthPoints: Array[Int] =
    Iterator.iterate(1024.0)(_ * 1.5).takeWhile(_ < 4.5e6).map(_.toInt).toArray

  final private class Gen(r: Random, big: Boolean):
    var written = 0
    var size = 0
    private val writeLimit = if big then 4 << 20 else 64 << 10
    private val readLimit = if big then 2 << 20 else 64 << 10

    def bytes(n: Int): ByteString =
      val a = new Array[Byte](n)
      r.nextBytes(a)
      // some zero bytes, so trailing-zero trimming (M12) and zero-over-data are exercised
      if r.nextInt(4) == 0 then java.util.Arrays.fill(a, r.nextInt(n + 1), n, 0.toByte)
      ByteString(a)

    private def near(x: Int): Int = math.max(0L, math.min(x.toLong + r.nextInt(129) - 64, MaxInt.toLong)).toInt

    /** An offset at which a write of `n` bytes stays within the write limit. */
    def writeOffset(n: Int): Int =
      val o = r.nextInt(8) match
        case 0 | 1 => near(written)
        case 2     => near(GrowthPoints(r.nextInt(GrowthPoints.length)))
        case 3     => r.nextInt(writeLimit / 32 + 1) * 32
        case 4     => near(ZeroPage)
        case 5     => near(size)
        case _     => r.nextInt(4096)
      math.min(o, writeLimit - n).max(0)

    /** An offset for a read of `n` bytes: anywhere a region of `n` fits below 2^31. */
    def readOffset(n: Int): Int =
      val o = r.nextInt(8) match
        case 0 => near(written)
        case 1 => near(GrowthPoints(r.nextInt(GrowthPoints.length)))
        case 2 => near(ZeroPage)
        case 3 => r.nextInt(MaxInt - n)
        case 4 => MaxInt - n
        case 5 => near(size)
        case _ => r.nextInt(math.max(written, 4096) + 64)
      math.min(o, MaxInt - n).max(0)

    def readSize(): Int = r.nextInt(8) match
      case 0 => 0
      case 1 => 32
      case 2 => r.nextInt(readLimit + 1)
      case 3 => r.nextInt(33)
      case _ => r.nextInt(300)

    def op(): MemOp =
      val result = r.nextInt(20) match
        case 0 | 1 | 2 =>
          val n = if r.nextInt(16) == 0 then r.nextInt(8192) else r.nextInt(101)
          Write(writeOffset(n), bytes(n))
        case 3 =>
          val src = bytes(r.nextInt(101))
          val from = r.nextInt(src.length + 1)
          val len = r.nextInt(src.length - from + 1)
          val sz = if r.nextInt(8) == 0 then 0 else r.nextInt(201)
          WritePadded(writeOffset(sz), sz, src, from, len)
        case 4 | 5 =>
          val w = r.nextInt(4) match
            case 0 => UInt256.Zero
            case 1 => UInt256.MaxValue
            case _ => UInt256(BigInt(256, r))
          StoreWord(writeOffset(32), w)
        case 6 => StoreByte(writeOffset(1), r.nextInt(256).toByte)
        case 7 | 8 =>
          val o = if r.nextBoolean() then readOffset(32) else near(written).min(MaxInt - 32)
          LoadWord(o)
        case 9 | 10 =>
          val n = readSize()
          CopyOut(readOffset(n), n)
        case 11 =>
          val n = readSize()
          View(readOffset(n), n)
        case 12 =>
          val n = readSize()
          HashRegion(readOffset(n), n)
        case 13 =>
          val e = r.nextInt(6) match
            case 0 => 1_500_000_000 + r.nextInt(64)
            case 1 => ((r.nextLong() & Long.MaxValue) % (size.toLong + 1)).toInt // at or below size: a no-op (M04)
            case 2 => MaxInt - r.nextInt(64)
            case _ => near(math.min(size.toLong + r.nextInt(4096), MaxInt - 64L).toInt)
          Expand(e)
        case 14 | 15 | 16 =>
          val n = r.nextInt(6) match
            case 0 => 0
            case 1 => 32
            case 2 => r.nextInt(if big then 1 << 20 else 8192)
            case _ => r.nextInt(300)
          val dst = writeOffset(n)
          val src = r.nextInt(6) match
            case 0 => near(dst) // overlapping, either direction
            case 1 => dst
            case 2 => near(written) // straddling `written`
            case 3 => near(written + 2048) // past `written` (and often past the capacity)
            case 4 => readOffset(n)
            case _ => r.nextInt(math.max(written, 64) + 64)
          Move(dst, math.min(src, MaxInt - n).max(0), n)
        case 17 => Snapshot
        case _ =>
          val n = r.nextInt(64)
          Write(near(written).min(writeLimit - n).max(0), bytes(n))
      track(result)
      result

    /** Follows the oracle's `written` and `size` closely enough to aim the next offsets. */
    private def track(op: MemOp): Unit = op match
      case Write(o, d) if d.nonEmpty           => grow(o + d.length, write = true)
      case WritePadded(o, s, _, _, _) if s > 0 => grow(o + s, write = true)
      case StoreWord(o, _)                     => grow(o + 32, write = true)
      case StoreByte(o, _)                     => grow(o + 1, write = true)
      case LoadWord(o)                         => grow(o + 32, write = false)
      case Expand(e)                           => grow(e, write = false)
      case Move(d, s, n) if n > 0              => grow(d + n, write = true); grow(s + n, write = false)
      case _                                   => ()

    private def grow(end: Int, write: Boolean): Unit =
      size = math.max(size, end)
      if write then written = math.max(written, end)

  /** Sequence `index` of the run seeded `seed`: 1 to 64 operations, one sequence in 32 a big one. */
  def sequence(seed: Long, index: Long): Seq[MemOp] =
    val r = new Random(seed ^ (index * 0x9e3779b97f4a7c15L))
    val g = new Gen(r, big = r.nextInt(32) == 0)
    Seq.fill(1 + r.nextInt(64))(g.op())

  final case class RunResult(sequences: Long, operations: Long, failures: Vector[String])

  /** Runs sequences `[from, from + count)` of `seed` on `workers` threads, in batches of `batch`. At most 20 failures
    * are kept. Logs one line per batch through `report`.
    */
  def runSequences(seed: Long, count: Long, checkHeap: Boolean, batch: Int = 10_000, from: Long = 0L)(
      report: String => Unit
  ): RunResult =
    val batches = ((count + batch - 1) / batch).toInt
    val until = from + count
    val workers = math.max(1, Runtime.getRuntime.availableProcessors)
    val pool = Executors.newFixedThreadPool(workers)
    try
      val tasks = (0 until batches).map { b =>
        new Callable[(Long, Long, Vector[String])]:
          def call(): (Long, Long, Vector[String]) =
            var ops = 0L
            var seqs = 0L
            val failures = Vector.newBuilder[String]
            var failed = 0
            var k = from + b.toLong * batch
            val end = math.min(until, k + batch)
            while k < end do
              val s = sequence(seed, k)
              ops += s.size
              seqs += 1
              val f =
                try runSequence(s, checkHeap)
                catch case NonFatal(e) => Some(s"threw $e on ${s.mkString(", ")}")
              f.foreach { msg =>
                if failed < 20 then failures += s"sequence $k (seed ${seed.toHexString}): $msg"
                failed += 1
              }
              k += 1
            val fs = failures.result()
            report(
              f"memory batch=$b sequences=$seqs ops=$ops seed=${seed.toHexString} diffs=${fs.size}"
            )
            (seqs, ops, fs)
      }
      val results = pool.invokeAll(tasks.asJava).asScala.map(_.get())
      RunResult(results.map(_._1).sum, results.map(_._2).sum, results.flatMap(_._3).take(20).toVector)
    finally pool.shutdownNow()
