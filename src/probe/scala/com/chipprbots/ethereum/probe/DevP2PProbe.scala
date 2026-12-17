package com.chipprbots.ethereum.probe

import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Random
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer
import scala.collection.mutable.LinkedHashMap
import scala.util.Try
import scala.util.boundary

import org.json4s.*
import org.json4s.native.JsonMethods

import com.chipprbots.ethereum.network.p2p.messages.Capability

/** The devp2p, RLPx, eth, snap and discovery hostile-input probe (spec 037 S7, research R10).
  *
  * It runs against a throwaway node started by `scripts/probe/start_node.sh`. A control peer (a well-behaved peer that
  * completed auth, Hello and Status) must stay connected for the whole run; each case opens its own connection from its
  * own loopback source address with its own node key, sends one hostile thing and waits for the node's verdict, which
  * is compared with the outcome the node's code prescribes. A crash, a hang, a lost control peer, a new ERROR line in
  * the node's log or a different outcome fails the run.
  *
  * The result goes to `--out` (stdout by default) as a JSON object in the report's terms, reproducers included IN
  * CLEAR: it is the input of `scripts/probe/devp2p_probe.py`, which writes the public report and encrypts the
  * reproducers. Do not store it. Run the Python wrapper, not this class, anywhere a run's files are kept.
  *
  * {{{
  * sbt "Probe / runMain com.chipprbots.ethereum.probe.DevP2PProbe --profile etc --seed 1 --budget-seconds 300 \
  *       --rpc http://127.0.0.1:18561 --node-pid <pid> --node-log <run-dir>/node.log"
  * }}}
  */
object DevP2PProbe:

  final case class Config(
      profile: String,
      host: String,
      port: Int,
      nodePubKey: Option[String],
      rpc: Option[String],
      pid: Option[Long],
      log: Option[Path],
      seed: Long,
      budgetSeconds: Int,
      out: String,
      sourceSubnet: String,
      families: Set[String],
      only: Option[String],
      maxRounds: Int,
      list: Boolean
  )

  private val Defaults = Map("etc" -> (30361, "http://127.0.0.1:18561"), "eth" -> (30403, "http://127.0.0.1:18545"))
  private val CheckEvery = 10
  private val PerCaseLimitSeconds = 60L

  def parse(args: Array[String]): Either[String, Config] = boundary(parseArgs(args))

  private def parseArgs(args: Array[String])(using boundary.Label[Either[String, Config]]): Either[String, Config] =
    val m = mutable.Map.empty[String, String]
    var i = 0
    var list = false
    while i < args.length do
      args(i) match
        case "--list" =>
          list = true
          i += 1
        case k if k.startsWith("--") && i + 1 < args.length =>
          m(k.drop(2)) = args(i + 1)
          i += 2
        case other => boundary.break(Left(s"unexpected argument: $other"))
    val profile = m.getOrElse("profile", "")
    if !Defaults.contains(profile) then Left("--profile etc|eth is required")
    else
      val (defPort, defRpc) = Defaults(profile)
      val (host, port) = m.get("target") match
        case Some(t) if t.contains(':') => (t.take(t.lastIndexOf(':')), t.drop(t.lastIndexOf(':') + 1).toInt)
        case Some(t)                    => (t, defPort)
        case None                       => ("127.0.0.1", defPort)
      Right(
        Config(
          profile,
          host,
          port,
          m.get("node-pubkey").map(_.toLowerCase.stripPrefix("0x")),
          Some(m.getOrElse("rpc", defRpc)).filter(_ != "none"),
          m.get("node-pid").map(_.toLong),
          m.get("node-log").map(Paths.get(_)),
          m.get("seed").map(_.toLong).getOrElse(1L),
          m.get("budget-seconds").map(_.toInt).getOrElse(300),
          m.getOrElse("out", "-"),
          m.getOrElse("source-subnet", "127.7"),
          m.get("families").map(_.split(',').toSet).getOrElse(Set("handshake", "framing", "eth-snap", "discovery")),
          m.get("only"),
          m.get("max-rounds").map(_.toInt).getOrElse(Int.MaxValue),
          list
        )
      )

  final case class Finding(caseId: String, failure: String, request: String, observed: String)

  final private class Tally:
    val failures: LinkedHashMap[String, Int] = mutable.LinkedHashMap.empty[String, Int]
    val findings: ArrayBuffer[Finding] = mutable.ArrayBuffer.empty[Finding]
    val byFamily: LinkedHashMap[String, Array[Int]] =
      mutable.LinkedHashMap.empty[String, Array[Int]] // run, passed, failed, inconclusive
    val harnessErrors: ArrayBuffer[String] = mutable.ArrayBuffer.empty[String]
    var cases = 0
    var inconclusive = 0
    var controlLost = 0

    def fail(c: String, cls: String, request: Array[Byte], observed: String): Unit =
      failures(cls) = failures.getOrElse(cls, 0) + 1
      if findings.size < 200 && findings.count(f => f.caseId == c && f.failure == cls) < 3 then
        findings += Finding(c, cls, Hexes.clipped(request), observed.take(2000))

    def family(f: String): Array[Int] = byFamily.getOrElseUpdate(f, new Array[Int](4))

  private def log(msg: String): Unit = System.err.println(s"[devp2p-probe] $msg")

  def main(args: Array[String]): Unit =
    parse(args) match
      case Left(err) =>
        System.err.println(s"devp2p-probe: $err")
        sys.exit(2)
      case Right(cfg) => sys.exit(run(cfg))

  private def run(cfg: Config): Int = boundary(runBody(cfg))

  private def runBody(cfg: Config)(using boundary.Label[Int]): Int =
    val health = new NodeHealth(cfg.rpc, cfg.pid, cfg.log)
    val nodeId = cfg.nodePubKey.orElse(health.nodeInfo().map(_._1)) match
      case Some(id) if id.length == 128 => id
      case _ =>
        System.err.println(
          "devp2p-probe: the node's public key is unknown: pass --node-pubkey, or --rpc of a node with the admin namespace"
        )
        boundary.break(2)

    val base = Target(cfg.host, cfg.port, nodeId, cfg.profile)
    val tally = new Tally

    val aliveBefore = health.alive()
    val headBefore = health.head()
    health.newErrorLines() // what the node logged up to now is not this run's
    if !aliveBefore then
      System.err.println("devp2p-probe: the node does not answer JSON-RPC before the run")
      boundary.break(3)

    // what the node offers: a probe peer asks for eth/69 and snap/1 and reads the Hello it gets back
    val caps = RlpxSession.handshake(
      base,
      RlpxSession.newKey(Seeds.secure(cfg.seed)),
      Seeds.secure(cfg.seed + 1),
      None,
      69,
      offerSnap = true
    )
    val target = caps match
      case Right(s) =>
        val hello = s.nodeHello
        s.close()
        val eths = hello.capabilities.collect {
          case Capability.ETH68 => 68
          case Capability.ETH69 => 69
        }.toSet
        base.copy(
          ethVersions = if eths.isEmpty then Set(69) else eths,
          snap = hello.capabilities.contains(Capability.SNAP1)
        )
      case Left(e) =>
        System.err.println(s"devp2p-probe: a plain handshake with the node failed: ${e.show}")
        boundary.break(3)
    log(
      s"target ${target.host}:${target.port} profile=${target.profile} eth=${target.ethVersions.toSeq.sorted} snap=${target.snap} seed=${cfg.seed}"
    )

    val all: Seq[ProbeCase] =
      (cfg.families.toSeq
        .flatMap {
          case "handshake" => HandshakeCases.all
          case "framing"   => FramingCases.all
          case "eth-snap"  => EthSnapCases.all
          case "discovery" => DiscoveryCases.all
          case _           => Nil
        })
        .filter(c => cfg.only.forall(c.id.contains))
    if cfg.list then
      all.foreach(c => println(s"${c.id}\t${c.expect.describe}${if c.oncePerRun then "\tonce" else ""}"))
      boundary.break(0)

    val controlEth = if target.ethVersions.contains(69) then 69 else 68
    val control = new ControlPeer(target, Seeds.secure(cfg.seed + 2), controlEth)
    control.start() match
      case Left(e) =>
        System.err.println(s"devp2p-probe: the control peer could not connect: $e")
        boundary.break(3)
      case Right(()) => log("control peer connected")

    val pool = Executors.newCachedThreadPool(
      new ThreadFactory:
        def newThread(r: Runnable): Thread =
          val t = new Thread(r, "probe-case")
          t.setDaemon(true)
          t
    )

    val started = System.nanoTime()
    def elapsed: Double = (System.nanoTime() - started) / 1e9
    var sourceCounter = 0
    var lastReport = 0.0
    var nodeGone = false
    var controlKept = true

    def sourceIp(): Option[InetAddress] =
      sourceCounter += 1
      val n = sourceCounter
      Try(InetAddress.getByName(s"${cfg.sourceSubnet}.${(n / 250) % 250}.${n % 250 + 1}")).toOption

    def healthCheck(caseId: String): Unit =
      if !health.processAlive() then
        nodeGone = true
        tally.fail(caseId, "crash", Array.empty, "the node process is gone")
      else if !health.alive() then
        Thread.sleep(2000)
        if !health.processAlive() then
          nodeGone = true
          tally.fail(caseId, "crash", Array.empty, "the node process is gone")
        else if !health.alive() then
          tally.fail(caseId, "hang", Array.empty, "JSON-RPC does not answer (web3_clientVersion, 2 s, twice)")
      if !nodeGone && controlKept then
        if !control.isOpen || !control.roundTrip(3000) then
          controlKept = false
          tally.controlLost += 1
          tally.fail(caseId, "control_peer_lost", Array.empty, s"control peer ended: ${control.endedWith}")
          log(s"control peer lost after $caseId (${control.endedWith})")

    var round = 0
    var stop = false
    while !stop && elapsed < cfg.budgetSeconds && round < cfg.maxRounds do
      val rng = new Random(Seeds.forCase(cfg.seed, round, "order"))
      val pending = all.filter(c => round == 0 || !c.oncePerRun)
      val order = new Random(rng.nextLong())
      val shuffled = scala.util.Random.javaRandomToRandom(order).shuffle(pending)
      val it = shuffled.iterator
      while !stop && it.hasNext && elapsed < cfg.budgetSeconds do
        val c = it.next()
        val caseSeed = Seeds.forCase(cfg.seed, round, c.id)
        val env = new CaseEnv(target, new Random(caseSeed), Seeds.secure(caseSeed), sourceIp(), round)
        val fam = tally.family(c.family)
        val result: Option[CaseResult] =
          val f = pool.submit(
            new Callable[CaseResult]:
              def call(): CaseResult = c.body(env)
          )
          try Some(f.get(PerCaseLimitSeconds, TimeUnit.SECONDS))
          catch
            case _: TimeoutException =>
              f.cancel(true)
              tally.harnessErrors += s"${c.id}: no result in ${PerCaseLimitSeconds}s"
              None
            case e: ExecutionException =>
              tally.harnessErrors += s"${c.id}: ${Option(e.getCause).getOrElse(e).getClass.getSimpleName}"
              None
        tally.cases += 1
        fam(0) += 1
        result match
          case None => fam(3) += 1
          case Some(r) =>
            val expected = r.expected.getOrElse(c.expect)
            r.outcome match
              case Outcome.Inconclusive(why) =>
                tally.inconclusive += 1
                fam(3) += 1
              case o if expected.accepts(o) => fam(1) += 1
              case o =>
                fam(2) += 1
                val cls = if o == Outcome.Stuck then "hang" else "disconnect_reason"
                tally.fail(
                  c.id,
                  cls,
                  r.request,
                  s"round=$round seed=${cfg.seed} expected=${expected.describe} got=${o.show} ${r.observed}"
                )
        // the node's log: what it wrote since the last case belongs to this one (given a moment to flush)
        Thread.sleep(120)
        health
          .newErrorLines()
          .foreach(line =>
            tally.fail(
              c.id,
              "log_error",
              result.map(_.request).getOrElse(Array.empty),
              s"round=$round seed=${cfg.seed} $line"
            )
          )
        if tally.cases % CheckEvery == 0 then healthCheck(c.id)
        if nodeGone then stop = true
        if elapsed - lastReport > 30 then
          lastReport = elapsed
          log(
            f"t=${elapsed}%.0fs round=$round cases=${tally.cases} failures=${tally.failures.toMap} inconclusive=${tally.inconclusive}"
          )
      round += 1

    // the end: the node still answers, the control peer is still there, the head moved, the log is quiet
    Thread.sleep(500)
    health.newErrorLines().foreach(line => tally.fail("end-of-run", "log_error", Array.empty, line))
    if !nodeGone then healthCheck("end-of-run")
    val aliveAfter = !nodeGone && health.alive()
    val headAfter = health.head()
    val controlAtEnd = controlKept && control.isOpen
    for (b, a) <- headBefore.zip(headAfter) if a <= b && cfg.budgetSeconds >= 120 && aliveAfter do
      tally.fail("end-of-run", "hang", Array.empty, s"the head did not advance during the run ($b to $a)")
    val blacklisted = health
      .rpc("net_listBlacklistedPeers")
      .map(j =>
        (j \ "result") match
          case JArray(xs) => xs.collect { case o: JObject => o }
          case _          => Nil
      )
      .getOrElse(Nil)
    // Nothing in network/ blacklists a peer for a disconnect the node itself sent (PeerClosedConnectionCmd has no sender),
    // so a probe peer's address on the list means a path the case table does not know about.
    val probeBlacklisted = blacklisted.count(o =>
      (o \ "id") match
        case JString(id) => id.startsWith(cfg.sourceSubnet + ".")
        case _           => false
    )
    if probeBlacklisted > 0 then
      tally.fail(
        "end-of-run",
        "penalty",
        Array.empty,
        s"$probeBlacklisted probe source addresses are on net_listBlacklistedPeers"
      )

    control.stop()
    pool.shutdownNow()

    val json = render(cfg, target, tally, elapsed, aliveBefore, aliveAfter, headBefore, headAfter, controlAtEnd, round)
    if cfg.out == "-" then println(json) else Files.write(Paths.get(cfg.out), json.getBytes(StandardCharsets.UTF_8))
    log(
      f"done in ${elapsed}%.0fs: ${tally.cases} cases, failures=${tally.failures.toMap}, inconclusive=${tally.inconclusive}, harness errors=${tally.harnessErrors.size}"
    )
    if tally.harnessErrors.nonEmpty then 4 else 0

  private def render(
      cfg: Config,
      target: Target,
      t: Tally,
      elapsed: Double,
      aliveBefore: Boolean,
      aliveAfter: Boolean,
      headBefore: Option[Long],
      headAfter: Option[Long],
      controlKept: Boolean,
      rounds: Int
  ): String =
    def num(o: Option[Long]): JValue = o.map(v => JInt(v): JValue).getOrElse(JNull)
    val json = JObject(
      "probe" -> JString("devp2p"),
      "family" -> JString(cfg.profile),
      "seed" -> JInt(cfg.seed),
      "budget_seconds" -> JInt(cfg.budgetSeconds),
      "elapsed_seconds" -> JDouble(elapsed),
      "cases" -> JInt(t.cases),
      "rounds" -> JInt(rounds),
      "inconclusive" -> JInt(t.inconclusive),
      "health" -> JObject(
        "alive_before" -> JBool(aliveBefore),
        "alive_after" -> JBool(aliveAfter),
        "head_before" -> num(headBefore),
        "head_after" -> num(headAfter),
        "control_peer_kept" -> JBool(controlKept)
      ),
      "failures" -> JObject(t.failures.toList.filter(_._1 != "control_peer_lost").map { case (k, v) =>
        k -> (JInt(v): JValue)
      }),
      "control_peer_lost" -> JInt(t.controlLost),
      "by_family" -> JObject(
        t.byFamily.toList.map { case (f, a) =>
          f -> (JObject(
            "run" -> JInt(a(0)),
            "passed" -> JInt(a(1)),
            "failed" -> JInt(a(2)),
            "inconclusive" -> JInt(a(3))
          ): JValue)
        }
      ),
      "harness_errors" -> JArray(t.harnessErrors.toList.map(JString(_))),
      "negotiated" -> JObject(
        "eth" -> JArray(target.ethVersions.toList.sorted.map(v => JInt(v): JValue)),
        "snap" -> JBool(target.snap)
      ),
      "reproducers" -> JArray(
        t.findings.toList.map(f =>
          JObject(
            "case" -> JString(f.caseId),
            "failure" -> JString(f.failure),
            "request" -> JString(f.request),
            "observed" -> JString(f.observed)
          )
        )
      )
    )
    JsonMethods.compact(JsonMethods.render(json))
