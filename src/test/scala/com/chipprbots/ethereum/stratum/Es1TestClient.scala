package com.chipprbots.ethereum.stratum

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Flow
import org.apache.pekko.stream.scaladsl.Keep
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString

import scala.collection.concurrent.TrieMap
import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.parse
import org.json4s.native.JsonMethods.render

import com.chipprbots.ethereum.consensus.pow.EthashUtils
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.stratum.protocol.Es1Codec
import com.chipprbots.ethereum.stratum.share.Difficulty

/** A scripted EthereumStratum/1.0.0 (NiceHash) client (spec 031 S5, T055): it speaks the dialect as
  * `contracts/stratum.md` gives it, for the tests, the IntegrationTest dev chain (`StratumDevChainSpec`) and the live
  * window (T056/T057), where it is the ES1 miner beside an EthProxy ASIC.
  *
  * A reader thread takes every line the server writes: an answer completes the request with its id, `set_difficulty`
  * sets the share target (the exact quotient `diff1Target / D`, floored, as [[Difficulty.targetOfEs1]]),
  * `set_extranonce` the extranonce, and each `notify` is queued as an [[Es1TestClient.Es1Job]] with the target and
  * extranonce it came under. Requests may be sent from any thread; each waits for its answer up to `timeout`.
  *
  * [[Es1TestClient.main]] runs it against a live node with a real light-hashimoto search; see there.
  */
final class Es1TestClient(transport: Es1TestClient.Transport, timeout: FiniteDuration = 30.seconds):
  import Es1TestClient.*

  private val ids = new AtomicInteger(0)
  private val waiting = new ConcurrentHashMap[Int, Promise[JValue]]()
  private val jobs = new LinkedBlockingQueue[Es1Job]()
  private val target = new AtomicReference[Option[BigInt]](None)
  private val extranonceNow = new AtomicReference[ByteString](ByteString.empty)
  @volatile private var open = true

  /** The last `mining.set_difficulty` received. */
  @volatile var difficulty: Option[Double] = None

  private val reader = new Thread(() => read(), "es1-test-client-reader")
  reader.setDaemon(true)
  reader.start()

  /** The extranonce the server gave (or moved the client to). */
  def extranonce: ByteString = extranonceNow.get

  /** The share target of the last `set_difficulty`, as a miner derives it. */
  def shareTarget: Option[BigInt] = target.get

  def isOpen: Boolean = open

  /** Sends `method` with `params` and waits for its answer. */
  def request(method: String, params: JValue*): JValue =
    val id = ids.incrementAndGet()
    val answer = Promise[JValue]()
    waiting.put(id, answer)
    transport.send(
      compact(render(JObject("id" -> JInt(id), "method" -> JString(method), "params" -> JArray(params.toList))))
    )
    Await.result(answer.future, timeout)

  /** `mining.subscribe`: the extranonce. Fails where the server answers an error. */
  def subscribe(agent: String = "fukuii-es1-test/1.0", version: String = Es1Codec.Version): ByteString =
    val answer = request("mining.subscribe", JString(agent), JString(version))
    (answer \ "result") match
      case JArray(List(JArray(JString("mining.notify") :: _), JString(hex))) =>
        val value = ByteString(Hex.decode(hex))
        extranonceNow.set(value)
        value
      case _ => throw new IOException(s"mining.subscribe refused: ${compact(render(answer))}")

  def extranonceSubscribe(): Boolean = request("mining.extranonce.subscribe") \ "result" == JBool(true)

  /** `mining.authorize`: the answer, `true` or an error. */
  def authorize(login: String, password: String = "x"): JValue =
    request("mining.authorize", JString(login), JString(password))

  /** The next job notified, in order; fails after `timeout`. */
  def nextJob(): Es1Job =
    Option(jobs.poll(timeout.toMillis, TimeUnit.MILLISECONDS))
      .getOrElse(throw new IOException(s"no mining.notify within $timeout"))

  /** The newest job notified, without waiting: the older ones queued are dropped. */
  def latestJob(): Option[Es1Job] =
    var last: Option[Es1Job] = None
    var next = jobs.poll()
    while next != null do
      last = Some(next)
      next = jobs.poll()
    last

  /** `mining.submit` of `minerNonce` (its `8 − len(extranonce)` bytes) on `job`: the answer. */
  def submit(worker: String, job: Es1Job, minerNonce: ByteString): JValue =
    request("mining.submit", JString(worker), JString(job.jobId), JString(Hex.toHexString(minerNonce.toArray)))

  def close(): Unit =
    open = false
    transport.close()

  private def read(): Unit =
    try
      Iterator.continually(transport.receive()).takeWhile(_.isDefined).flatten.foreach { line =>
        val json = parse(line)
        json \ "method" match
          case JString("mining.set_difficulty") =>
            json \ "params" match
              case JArray(JDouble(d) :: _)  => setDifficulty(d)
              case JArray(JInt(d) :: _)     => setDifficulty(d.toDouble)
              case JArray(JDecimal(d) :: _) => setDifficulty(d.toDouble)
              case _                        => ()
          case JString("mining.set_extranonce") =>
            json \ "params" match
              case JArray(JString(hex) :: _) => extranonceNow.set(ByteString(Hex.decode(hex)))
              case _                         => ()
          case JString("mining.notify") =>
            json \ "params" match
              case JArray(JString(jobId) :: JString(seed) :: JString(header) :: JBool(clean) :: _) =>
                jobs.put(
                  Es1Job(
                    jobId,
                    ByteString(Hex.decode(seed)),
                    ByteString(Hex.decode(header)),
                    clean,
                    // a notify before any set_difficulty: no share meets a zero target
                    target.get.getOrElse(BigInt(0)),
                    extranonceNow.get
                  )
                )
              case _ => ()
          case _ =>
            json \ "id" match
              case JInt(id) => Option(waiting.remove(id.toInt)).foreach(_.trySuccess(json))
              case _        => ()
      }
    catch case _: IOException => ()
    finally
      open = false
      waiting.values.forEach(_.tryFailure(new IOException("the connection closed")): Unit)

  private def setDifficulty(d: Double): Unit =
    difficulty = Some(d)
    if d > 0 && !d.isInfinite && !d.isNaN then target.set(Some(Difficulty.targetOfEs1(d)))

object Es1TestClient:

  /** A job as the client was sent it: with the share target and the extranonce in force when it came. */
  final case class Es1Job(
      jobId: String,
      seedHash: ByteString,
      headerHash: ByteString,
      clean: Boolean,
      shareTarget: BigInt,
      extranonce: ByteString
  ):
    /** The miner's part of the nonce is this many bytes. */
    def minerNonceBytes: Int = 8 - extranonce.length

    /** The full nonce of `minerNonce`: the extranonce high-order, then the miner's part. */
    def fullNonce(minerNonce: ByteString): ByteString = extranonce ++ minerNonce

    /** `n` as the miner's part of the nonce, big-endian. */
    def minerNonce(n: Long): ByteString =
      ByteString((0 until minerNonceBytes).map(i => (n >>> (8 * (minerNonceBytes - 1 - i))).toByte).toArray)

  /** Lines out and in. `receive` blocks for the next line (without its newline); None once the connection is closed. */
  trait Transport:
    def send(line: String): Unit
    def receive(): Option[String]
    def close(): Unit

  /** Over a TCP socket: the live window. */
  final class SocketTransport(host: String, port: Int, connectTimeout: FiniteDuration = 10.seconds) extends Transport:
    private val socket = new Socket()
    socket.setKeepAlive(true)
    socket.connect(new InetSocketAddress(host, port), connectTimeout.toMillis.toInt)
    private val in = new BufferedReader(new InputStreamReader(socket.getInputStream, StandardCharsets.UTF_8))
    private val out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream, StandardCharsets.UTF_8))

    def send(line: String): Unit = synchronized {
      out.write(line + "\n")
      out.flush()
    }
    def receive(): Option[String] = Option(in.readLine())
    def close(): Unit = socket.close()

  /** Over a connection's flow, in a test (`StratumConnection.flow`): each element it writes is one line. */
  def streamTransport(flow: Flow[ByteString, ByteString, ?])(using Materializer): Transport =
    val (in, out) = Source
      .queue[ByteString](64)
      .via(flow)
      .toMat(Sink.queue[ByteString]())(Keep.both)
      .run()
    new Transport:
      def send(line: String): Unit = synchronized(in.offer(ByteString(line + "\n")): Unit)
      def receive(): Option[String] =
        try Await.result(out.pull(), Duration.Inf).map(_.utf8String.stripSuffix("\n"))
        catch case _: Exception => None
      def close(): Unit = in.complete()

  // ── the light-hashimoto search, for live runs ──────────────────────────────

  /** The most 30,000-block epochs [[epochOfSeed]] walks: past block 120 M. */
  val MaxSeedEpochs: Int = 4096

  /** The epoch whose cache and DAG size a job of seed hash `seed` uses: the 30,000-block index `k` with keccak^k(0) =
    * `seed`, and with ECIP-1099 (`etchash`, both ETC chains today) k / 2, its 60,000-block epoch (`EthashUtils.seed`:
    * an ECIP-1099 epoch's seed is that of its first 30,000-block epoch). None where no index up to [[MaxSeedEpochs]]
    * gives it.
    */
  def epochOfSeed(seed: ByteString, etchash: Boolean): Option[Long] =
    var current = ByteString(new Array[Byte](32))
    var k = 0
    while k <= MaxSeedEpochs && current != seed do
      current = kec256(current)
      k += 1
    Option.when(k <= MaxSeedEpochs)(if etchash then k / 2L else k.toLong)

  /** The light cache of an epoch and its DAG size. */
  final case class LightCache(epoch: Long, cache: Array[Int], dagSize: Long)

  /** The light cache of a job's seed, made once per seed (a Mordor epoch's takes tens of seconds). */
  final class LightCaches(etchash: Boolean):
    private val bySeed = TrieMap.empty[ByteString, LightCache]
    def of(seed: ByteString): LightCache =
      bySeed.getOrElseUpdate(
        seed, {
          val epoch = epochOfSeed(seed, etchash).getOrElse(throw new IOException(s"no epoch has seed ${hex(seed)}"))
          LightCache(epoch, EthashUtils.makeCache(epoch, seed), EthashUtils.dagSize(epoch))
        }
      )

  /** The result (the hashimoto's 32-byte boundary, as an integer) of `job` and miner nonce `n`, from `cache`. */
  def lightResult(job: Es1Job, n: Long, cache: LightCache): BigInt =
    val proof = EthashUtils.hashimotoLight(
      job.headerHash.toArray,
      job.fullNonce(job.minerNonce(n)).toArray,
      cache.dagSize,
      cache.cache
    )
    Difficulty.resultOf(proof.difficultyBoundary)

  private def hex(bytes: ByteString): String = Hex.toHexString(bytes.toArray)

  /** The settings of a live run. */
  final case class Run(
      host: String = "127.0.0.1",
      port: Int = 8008,
      login: String = "",
      password: String = "x",
      difficultyHashes: Option[BigInt] = None,
      threads: Int = 2,
      duration: FiniteDuration = 10.minutes,
      maxShares: Int = 0,
      etchash: Boolean = true
  ):
    /** The password sent: `password`, with `d=` for `difficultyHashes` (in NiceHash units) where it is set. */
    def authorizePassword: String =
      difficultyHashes.fold(password)(d => s"$password,d=${Difficulty.es1Wire(d)}")

  val Usage: String =
    """Es1TestClient: a scripted EthereumStratum/1.0.0 miner with a CPU light-hashimoto search (spec 031 S5).
      |
      |  --host H               the stratum listener's address (127.0.0.1)
      |  --port P               its port; the listener must list es1 (8008)
      |  --login ADDR.WORKER    the login, whose address the blocks pay (required)
      |  --password TEXT        the authorize password (x)
      |  --difficulty-hashes N  ask for share difficulty N expected hashes (sent as d= in NiceHash units); the node
      |                         still clamps it to difficulty.min and the listener's min-share-difficulty
      |  --threads T            search threads (2); each light hashimoto takes some 3 ms of a core
      |  --duration SECONDS     stop after this long (600)
      |  --max-shares N         stop after N accepted shares (0: no limit)
      |  --ethash               the chain's epochs are 30,000 blocks (no ECIP-1099); ETC and Mordor use ECIP-1099
      |""".stripMargin

  def parseArgs(args: List[String], run: Run = Run()): Either[String, Run] = args match
    case Nil                    => Either.cond(run.login.nonEmpty, run, "--login is required")
    case "--host" :: v :: rest  => parseArgs(rest, run.copy(host = v))
    case "--port" :: v :: rest  => v.toIntOption.toRight(s"--port $v").flatMap(p => parseArgs(rest, run.copy(port = p)))
    case "--login" :: v :: rest => parseArgs(rest, run.copy(login = v))
    case "--password" :: v :: rest => parseArgs(rest, run.copy(password = v))
    case "--difficulty-hashes" :: v :: rest =>
      scala.util
        .Try(BigInt(v))
        .toOption
        .filter(_ >= 1)
        .toRight(s"--difficulty-hashes $v")
        .flatMap(d => parseArgs(rest, run.copy(difficultyHashes = Some(d))))
    case "--threads" :: v :: rest =>
      v.toIntOption.filter(_ >= 1).toRight(s"--threads $v").flatMap(t => parseArgs(rest, run.copy(threads = t)))
    case "--duration" :: v :: rest =>
      v.toLongOption
        .filter(_ >= 1)
        .toRight(s"--duration $v")
        .flatMap(s => parseArgs(rest, run.copy(duration = s.seconds)))
    case "--max-shares" :: v :: rest =>
      v.toIntOption.filter(_ >= 0).toRight(s"--max-shares $v").flatMap(n => parseArgs(rest, run.copy(maxShares = n)))
    case "--ethash" :: rest => parseArgs(rest, run.copy(etchash = false))
    case other :: _         => Left(s"unknown argument $other")

  /** Mines against a live node: subscribe, `mining.extranonce.subscribe`, authorize, then `threads` threads search the
    * newest job's miner nonces with the light hashimoto and submit each result within the share target. Each submit and
    * its answer is a line on stdout, and every 30 s a summary (hashes per second, accepted, rejected). It stops at
    * `--duration` or `--max-shares`, or when the node closes the connection; the exit code is 0 where at least one
    * share was accepted and nothing was rejected.
    *
    * Run it with plain `java` on the test classpath (no sbt beside a running node). Once, with no node running:
    * {{{
    * flock /home/dontpanic/work/.sbt.lock sbt -Dsbt.log.noformat=true "export Test/fullClasspath" | tail -1 > /tmp/es1-cp.txt
    * }}}
    * then, in the window (JDK 25 needs `-XX:-ReduceAllocationMerges`, as every fukuii JVM does):
    * {{{
    * java -XX:-ReduceAllocationMerges -cp "$(cat /tmp/es1-cp.txt)" com.chipprbots.ethereum.stratum.Es1TestClient \
    *   --host 127.0.0.1 --port 8009 --login 0x…c0ffe.cpu1 --difficulty-hashes 2000 --threads 4 --duration 1200
    * }}}
    * The node must let the session's difficulty down that far: `difficulty.min` at or below it, and no
    * `min-share-difficulty` above it on the listener the client uses.
    */
  def main(args: Array[String]): Unit =
    parseArgs(args.toList) match
      case Left(error) =>
        System.err.println(s"$error\n\n$Usage")
        sys.exit(2)
      case Right(run) => sys.exit(mine(run))

  /** [[main]]'s run, over the transport `connect` opens (a socket to `run.host:run.port`; a test's own). The exit code:
    * 0 where at least one share was accepted and none rejected.
    */
  def mine(run: Run, connect: Run => Transport = r => new SocketTransport(r.host, r.port)): Int =
    def say(text: String): Unit = println(s"${Instant.now()} $text")
    val client = new Es1TestClient(connect(run))
    val extranonce = client.subscribe()
    client.extranonceSubscribe()
    val authorized = client.authorize(run.login, run.authorizePassword)
    say(s"subscribed, extranonce ${hex(extranonce)}; authorize ${run.login}: ${compact(render(authorized))}")
    if authorized \ "result" != JBool(true) then
      client.close()
      1
    else
      val caches = new LightCaches(run.etchash)
      val current = new AtomicReference[Option[Es1Job]](None)
      val accepted = new AtomicLong(0)
      val rejected = new AtomicLong(0)
      val hashes = new AtomicLong(0)
      val deadline = System.nanoTime() + run.duration.toNanos
      def done = !client.isOpen || System.nanoTime() >= deadline ||
        (run.maxShares > 0 && accepted.get >= run.maxShares)
      // the job pump: the newest notify is the current job
      val pump = new Thread(() =>
        while !done do
          try
            val job = client.nextJob()
            val cache = caches.of(job.seedHash)
            if !current.get.contains(job) then
              say(
                f"job ${job.jobId} epoch ${cache.epoch} clean ${job.clean} share difficulty ${client.difficulty.getOrElse(0.0)}%.6g (${Difficulty.difficultyOf(job.shareTarget.max(1).min(Difficulty.MaxTarget))} hashes)"
              )
            current.set(Some(job))
          catch case _: IOException => ()
      )
      pump.setDaemon(true)
      pump.start()
      val workers = (0 until run.threads).map { t =>
        val thread = new Thread(
          () =>
            val random = new java.util.Random()
            while !done do
              current.get match
                case None => java.util.concurrent.locks.LockSupport.parkNanos(10000000L)
                case Some(job) =>
                  val cache = caches.of(job.seedHash)
                  val span = if job.minerNonceBytes >= 8 then Long.MaxValue else 1L << (8 * job.minerNonceBytes)
                  var n = (random.nextLong() & Long.MaxValue) % span
                  var tried = 0
                  while tried < 64 && current.get.contains(job) && !done do
                    hashes.incrementAndGet()
                    if lightResult(job, n, cache) <= job.shareTarget then
                      val answer = client.submit(run.login, job, job.minerNonce(n))
                      if answer \ "result" == JBool(true) then accepted.incrementAndGet()
                      else rejected.incrementAndGet()
                      say(
                        s"share job ${job.jobId} nonce ${hex(job.fullNonce(job.minerNonce(n)))}: ${compact(render(answer))}"
                      )
                    n = (n + 1) % span
                    tried += 1
          ,
          s"es1-search-$t"
        )
        thread.setDaemon(true)
        thread.start()
        thread
      }
      var last = System.nanoTime()
      var lastHashes = 0L
      while !done do
        val remaining = (deadline - System.nanoTime()).max(0L)
        workers.head.join((remaining / 1000000L).min(30000L).max(1L))
        val now = System.nanoTime()
        if now - last >= 30.seconds.toNanos || done then
          val h = hashes.get
          say(
            f"${(h - lastHashes) * 1e9 / (now - last).max(1L)}%.1f H/s, accepted ${accepted.get}, rejected ${rejected.get}"
          )
          last = now
          lastHashes = h
      client.close()
      say(s"done: accepted ${accepted.get}, rejected ${rejected.get}")
      if accepted.get > 0 && rejected.get == 0 then 0 else 1
