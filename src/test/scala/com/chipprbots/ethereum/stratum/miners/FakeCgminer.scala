package com.chipprbots.ethereum.stratum.miners

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.StandardSocketOptions
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

import scala.jdk.CollectionConverters.*
import scala.util.Try

import org.json4s.*
import org.json4s.native.JsonMethods

/** A cgminer API on 127.0.0.1, an ephemeral port, for the client's tests (spec 031 FR-068). Each connection is one
  * request, read to the end of its JSON object (as cgminer reads it: the client does not half-close), and one answer
  * from `answer`, which may stall, drip, flood, reset, or close without a word. Every command it was sent is kept, in
  * order, with its parameter.
  *
  * The read replies are the lab ASIC's, recorded once with its read-only commands and scrubbed
  * (`src/test/resources/stratum/cgminer`). No write was ever sent to it: the write replies here are synthetic, in the
  * form cgminer's `api.c` gives them.
  */
final class FakeCgminer(answer: FakeCgminer.Request => FakeCgminer.Answer) extends AutoCloseable:
  import FakeCgminer.*

  /** The port may be held by [[held]] too, which never listens: no other suite gets it while nothing answers there. */
  private def listen(port: Int): ServerSocket =
    val s = new ServerSocket()
    s.setOption(StandardSocketOptions.SO_REUSEPORT, java.lang.Boolean.TRUE)
    s.bind(new InetSocketAddress(InetAddress.getLoopbackAddress, port), 50)
    s
  @volatile private var server = listen(0)
  private val held = new Socket()
  private val seen = new ConcurrentLinkedQueue[Request]()
  private val open = new ConcurrentLinkedQueue[Socket]()

  /** Released by [[close]]: a stalled answer waits on it, never on a clock. */
  private val closing = new CountDownLatch(1)

  val port: Int = server.getLocalPort
  held.setOption(StandardSocketOptions.SO_REUSEPORT, java.lang.Boolean.TRUE)
  held.bind(new InetSocketAddress(InetAddress.getLoopbackAddress, port))

  /** The commands received, in order. */
  def requests: Vector[Request] = seen.asScala.toVector
  def commands: Vector[String] = requests.map(_.command)

  /** Forgets the commands received so far: a test's first poll is not what it checks. */
  def forget(): Unit = seen.clear()

  @volatile private var acceptor = accepting(server)

  /** Refuses every connection from when this returns; one that is open still gets its answer. The port listens on until
    * the thread in `accept` has left it, so this waits for that thread.
    */
  def hangUp(): Unit =
    server.close()
    acceptor.join()

  /** Answers again, on the same port. */
  def pickUp(): Unit =
    server = listen(port)
    acceptor = accepting(server)

  private def accepting(on: ServerSocket): Thread =
    val t = new Thread(() => serve(on), "fake-cgminer")
    t.setDaemon(true)
    t.start()
    t

  private def serve(on: ServerSocket): Unit =
    while !on.isClosed do
      Try(on.accept()).toOption.foreach { socket =>
        open.add(socket)
        val t = new Thread(() => handle(socket), "fake-cgminer-conn")
        t.setDaemon(true)
        t.start()
      }

  private def handle(socket: Socket): Unit =
    try
      val raw = readRequest(socket.getInputStream)
      val request = parse(raw)
      seen.add(request)
      val out = socket.getOutputStream
      answer(request) match
        case Answer.Reply(body) =>
          out.write(body.getBytes(StandardCharsets.UTF_8))
          out.write(0)
        case Answer.Raw(bytes) => out.write(bytes)
        case Answer.Stall      => closing.await()
        case Answer.Drip(body) =>
          // a byte at a time, each after the client asked for more: the stall between them is the latch's
          body.getBytes(StandardCharsets.UTF_8).foreach { b =>
            out.write(b.toInt)
            out.flush()
            closing.await(50, java.util.concurrent.TimeUnit.MILLISECONDS): Unit
          }
        case Answer.Close => ()
        case Answer.Reset =>
          // a close with SO_LINGER 0 sends RST: the client's read fails, as a miner restarting may make it
          socket.setSoLinger(true, 0)
      out.flush()
    catch case _: Exception => ()
    finally Try(socket.close()): Unit

  override def close(): Unit =
    closing.countDown()
    Try(server.close()): Unit
    Try(held.close()): Unit
    open.asScala.foreach(s => Try(s.close()): Unit)

object FakeCgminer:

  final case class Request(command: String, parameter: Option[String], raw: String)

  enum Answer:
    /** The body, then the NUL cgminer ends every reply with. */
    case Reply(body: String)

    /** Exactly these bytes, then the connection closes. */
    case Raw(bytes: Array[Byte])

    /** Nothing, until the server closes. */
    case Stall

    /** The body a byte at a time, slower than any deadline the tests set. */
    case Drip(body: String)

    /** The connection closes with no answer. */
    case Close

    /** The connection is reset (RST) with no answer. */
    case Reset

  /** One request: its bytes up to the end of its JSON object, or of the stream. */
  private def readRequest(in: java.io.InputStream): String =
    val bytes = new java.io.ByteArrayOutputStream()
    var depth = 0
    var started = false
    var inString = false
    var escaped = false
    var done = false
    while !done do
      val b = in.read()
      if b < 0 then done = true
      else
        bytes.write(b)
        val c = b.toChar
        if inString then
          if escaped then escaped = false
          else if c == '\\' then escaped = true
          else if c == '"' then inString = false
        else if c == '"' then inString = true
        else if c == '{' then
          depth += 1
          started = true
        else if c == '}' then
          depth -= 1
          if started && depth == 0 then done = true
    new String(bytes.toByteArray, StandardCharsets.UTF_8)

  private def parse(raw: String): Request =
    Try(JsonMethods.parse(raw)).toOption match
      case Some(o: JObject) =>
        val command = o.obj.collectFirst { case ("command", JString(c)) => c }.getOrElse("")
        val parameter = o.obj.collectFirst { case ("parameter", JString(p)) => p }
        Request(command, parameter, raw)
      case _ => Request("", None, raw)

  /** A recorded reply of the lab ASIC, scrubbed. */
  def recorded(command: String): String =
    val in = getClass.getResourceAsStream(s"/stratum/cgminer/$command.json")
    try new String(in.readAllBytes(), StandardCharsets.UTF_8).trim
    finally in.close()

  /** cgminer's success for a write (synthetic). */
  def success(code: Int, msg: String): String =
    s"""{"STATUS":[{"STATUS":"S","When":1,"Code":$code,"Msg":"$msg","Description":"cgminer 4.11.1"}],"id":1}"""

  /** cgminer's refusal (synthetic): 45 is access denied to a privileged command. */
  def error(code: Int, msg: String): String =
    s"""{"STATUS":[{"STATUS":"E","When":1,"Code":$code,"Msg":"$msg","Description":"cgminer 4.11.1"}],"id":1}"""

  /** A miner whose pools are `pools` (url, user), the first active; writes change them as cgminer does. */
  final class Pools(initial: Seq[(String, String)]):
    private val state = new AtomicReference[(Vector[(String, String)], Int)]((initial.toVector, 0))

    def list: Vector[(String, String)] = state.get()._1
    def active: Int = state.get()._2

    def json: String =
      val (pools, act) = state.get()
      val entries = pools.zipWithIndex.map { case ((url, user), i) =>
        s"""{"POOL":$i,"URL":"$url","Status":"Alive","Priority":$i,"Accepted":0,"Rejected":0,"Stale":0,""" +
          s""""User":"$user","Stratum Active":${i == act}}"""
      }
      s"""{"STATUS":[{"STATUS":"S","When":1,"Code":7,"Msg":"${pools.size} Pool(s)","Description":"cgminer 4.11.1"}],""" +
        s""""POOLS":[${entries.mkString(",")}],"id":1}"""

    def add(url: String, user: String): Unit =
      val _ = state.updateAndGet((p, a) => (p :+ (url -> user), a))

    def switch(i: Int): Boolean =
      val (p, _) = state.get()
      if i < 0 || i >= p.size then false
      else
        state.set((p, i))
        true

    /** cgminer refuses to remove the pool it works for. */
    def remove(i: Int): Boolean =
      val (p, a) = state.get()
      if i < 0 || i >= p.size || i == a then false
      else
        state.set((p.patch(i, Nil, 1), if a > i then a - 1 else a))
        true

    /** The answers of a cgminer with these pools: reads from the recording, the pools and writes from `state`. */
    def answer(overrides: PartialFunction[Request, Answer] = PartialFunction.empty): Request => Answer = r =>
      overrides.applyOrElse(
        r,
        (req: Request) =>
          req.command match
            case "pools" => Answer.Reply(json)
            case "addpool" =>
              val Array(url, user, _) = req.parameter.getOrElse(",,").split(",", 3): @unchecked
              add(url, user)
              Answer.Reply(success(55, s"Added pool ${list.size - 1}: '$url'"))
            case "switchpool" =>
              val i = req.parameter.flatMap(_.toIntOption).getOrElse(-1)
              Answer.Reply(if switch(i) then success(27, s"Switching to pool $i") else error(26, s"Invalid pool id $i"))
            case "removepool" =>
              val i = req.parameter.flatMap(_.toIntOption).getOrElse(-1)
              Answer.Reply(
                if remove(i) then success(68, s"Removed pool $i") else error(67, s"Cannot remove active pool $i")
              )
            case other => Answer.Reply(recorded(other))
      )
