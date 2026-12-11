package com.chipprbots.ethereum.stratum

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import scala.util.Random

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.events.*
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S7 (T074, Q9, SC-006): a consumer of the event stream survives the node's crashes and its own.
  *
  * A child JVM stands in for the node's stratum side: it judges shares into the outbox over its own RocksDB store at
  * `<dir>`, as the sessions do (each one counted by its WorkerStats, `pool_workers`' source, and appended as a
  * `share.accepted`), and streams the outbox to its stdout from the seq the consumer asks for (`pool_subscribe` with
  * `fromSeq`). Both are killed at random: the node with `kill -9` at a different point each round, and the consumer,
  * which forgets the lines it had not yet recorded, at the same moment. Each round the consumer resumes from the last
  * seq it recorded.
  *
  * Pass: every seq is delivered once, in order, the replay after a crash continuing at the seq after the last one
  * recorded (no gap, no duplicate, no seq reused for another event); every event a consumer saw is in the store byte
  * for byte; and, in a last incarnation that stops cleanly, the consumer's count of its shares equals `pool_workers`'.
  */
class EventConsumerRestartSpec extends AnyFlatSpec with Matchers:

  private val java = Path.of(System.getProperty("java.home"), "bin", "java").toString
  private val classpath = System.getProperty("java.class.path")

  private def child(dir: Path, fromSeq: Long, mode: String, worker: String): Process =
    new ProcessBuilder(
      java,
      // the forked test JVMs' JDK-8385993 flags (build.sbt): Unlock before the diagnostic flag, Ignore for JDK 21
      "-XX:+IgnoreUnrecognizedVMOptions",
      "-XX:+UnlockDiagnosticVMOptions",
      "-XX:-ReduceAllocationMerges",
      "-cp",
      classpath,
      EventProducerChild.getClass.getName.stripSuffix("$"),
      dir.toString,
      fromSeq.toString,
      mode,
      worker
    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()

  // the longest a line may take: a child that hangs fails the test instead of holding it
  private val ReadTimeout = 2.minutes

  /** The child's stdout, a line at a time, each read bounded by [[ReadTimeout]]; None at its end. */
  private final class Lines(p: Process):
    private val queue = new LinkedBlockingQueue[Option[String]]()
    private val reader = new Thread(() =>
      val in = new BufferedReader(new InputStreamReader(p.getInputStream))
      try Iterator.continually(in.readLine()).takeWhile(_ != null).foreach(l => queue.put(Some(l)))
      catch case _: IOException => ()
      finally queue.put(None)
    )
    reader.setDaemon(true)
    reader.start()
    def next(): Option[String] =
      val line = queue.poll(ReadTimeout.toMillis, TimeUnit.MILLISECONDS)
      if line == null then fail(s"the child wrote nothing for $ReadTimeout")
      line
    def all: Iterator[String] = Iterator.continually(next()).takeWhile(_.isDefined).flatten

  "A consumer of the event stream" should "resume after crashes with no gap, no duplicate and no seq reused" taggedAs (
    IntegrationTest,
    SlowTest
  ) in {
    val dir = Files.createTempDirectory("pool-events-restart")
    val random = new Random(0x0c0ffeeL)
    // what the consumer recorded: seq -> envelope, and its next seq to ask for
    val seen = mutable.LinkedHashMap.empty[Long, String]
    var next = EventOutbox.FirstSeq
    def record(line: String): Unit =
      val Array(_, seqText, json) = line.split(" ", 3)
      val seq = seqText.toLong
      withClue(s"after seq ${next - 1}: ")(seq shouldBe next)
      seen.update(seq, json)
      next = seq + 1

    (1 to 5).foreach { round =>
      val p = child(dir, next, "kill", s"rig$round")
      val out = new Lines(p)
      // the node dies after a number of events that differs each round: mid-commit, mid-replay or mid-stream
      val take = 50 + random.nextInt(1500)
      val before = seen.size
      out.all.filter(_.startsWith("EV ")).take(take).foreach(record)
      // every round streams what it was asked for: a child that ends early is a failure, not a short round
      withClue(s"round $round: ")(seen.size - before shouldBe take)
      p.destroyForcibly()
      p.waitFor()
    }
    seen.size should be > 250

    // the last incarnation stops cleanly, and says what pool_workers counts for it
    val last = child(dir, next, "clean:700", "final")
    val out = new Lines(last)
    var workers: Option[Long] = None
    out.all.foreach { line =>
      if line.startsWith("EV ") then record(line)
      else if line.startsWith("WORKERS ") then workers = Some(line.stripPrefix("WORKERS ").toLong)
    }
    last.waitFor() shouldBe 0

    val finalShares =
      seen.values.count(json => json.contains("\"type\":\"share.accepted\"") && json.contains("\"worker\":\"final\""))
    workers shouldBe Some(finalShares.toLong)
    finalShares shouldBe 700

    // every event the consumer saw is in the store, byte for byte, and the store holds no seq it skipped
    val store = RocksDbDataSource(EventOutbox.storeConfig(dir), EventOutbox.Namespaces)
    val outbox = EventOutbox
      .open(
        store,
        EventProducerChild.NodeId,
        EventProducerChild.Chain,
        EventProducerChild.Settings,
        startWriter = false
      )
      .fold(why => fail(why), identity)
    val stored = Iterator
      .unfold(EventOutbox.FirstSeq) { from =>
        val page = outbox.read(from, EventOutbox.ReadPage).fold(e => fail(e.toString), identity)
        Option.when(page.events.nonEmpty)((page.events, page.events.last.seq + 1))
      }
      .flatten
      .map(e => e.seq -> e.json)
      .toVector
    stored.map(_._1) shouldBe (EventOutbox.FirstSeq until next).toVector
    stored.toMap shouldBe seen.toMap
    outbox.close()
  }

/** The node's stand-in for [[EventConsumerRestartSpec]]: `<dir> <fromSeq> <kill | clean:N> <worker>`. Judges shares
  * into the outbox as fast as the writer takes them (forever, or `N` then a clean close), and prints each event its
  * subscription from `fromSeq` delivers as `EV <seq> <envelope>`; a clean run then prints `WORKERS <accepted>`.
  */
object EventProducerChild:

  val NodeId: String = "c0ffee" * 2
  val Chain: BigInt = BigInt(63)
  val Settings: OutboxSettings = OutboxSettings(retentionCount = 50_000_000L, retentionAge = 7.days)

  private val login = Address("0x00000000000000000000000000000000000c0ffe")

  def main(args: Array[String]): Unit =
    val Array(dir, from, mode, worker) = args
    val store = RocksDbDataSource(EventOutbox.storeConfig(Path.of(dir)), EventOutbox.Namespaces)
    val outbox = EventOutbox.open(store, NodeId, Chain, Settings).fold(why => sys.error(why), identity)
    val stats = new WorkerStats(1.hour)
    val subscription = outbox.subscribe(Some(from.toLong), buffer = 1_000_000)
    val target = mode.stripPrefix("clean:").toIntOption
    // this incarnation's shares the printer has streamed
    val streamed = new java.util.concurrent.atomic.AtomicInteger(0)
    val mine = s"\"worker\":\"$worker\""
    val printer = new Thread(() =>
      given ExecutionContext = ExecutionContext.global
      var go = true
      while go do
        Await.result(subscription.next(), 1.minute) match
          case Right(e) =>
            println(s"EV ${e.seq} ${e.json}")
            Console.flush()
            if e.json.contains(mine) then streamed.incrementAndGet(): Unit
          case Left(_) => go = false
    )
    // a daemon: a child that fails exits, closing its stdout, so the test's read ends rather than waits
    printer.setDaemon(true)
    printer.start()
    val key = stats.opened(login, worker).get
    var n = 0
    while target.forall(n < _) do
      val share = PoolEventBody.ShareAccepted(
        s"s-$worker",
        login,
        worker,
        f"$n%016x",
        BigInt(n),
        BigInt(4000),
        BigInt(10).pow(9),
        false
      )
      outbox.append(share) match
        case Right(()) =>
          stats.judged(key, SubmitOutcome.Share, BigInt(4000))
          n += 1
        case Left(OutboxError.Full) => Thread.onSpinWait()
        case Left(other)            => sys.error(s"append: $other")
    // a clean stop: every share committed and streamed, then the store closed
    val deadline = System.nanoTime() + 60.seconds.toNanos
    while streamed.get() < n do
      if System.nanoTime() > deadline then sys.error(s"only ${streamed.get()} of $n shares streamed in 60 s")
      Thread.onSpinWait()
    val accepted = stats.of(login).map(_.accepted).sum
    outbox.close()
    printer.join()
    println(s"WORKERS $accepted")
    Console.flush()
