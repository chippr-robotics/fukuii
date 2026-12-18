package com.chipprbots.ethereum.jsonrpc.server.ipc

import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeoutException

import cats.effect.unsafe.IORuntime

import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.util.Try

import org.json4s.*
import org.json4s.JsonAST.JValue
import org.json4s.native
import org.json4s.native.JsonMethods.*
import org.json4s.native.Serialization
import org.scalasbt.ipcsocket.UnixDomainServerSocket

import com.chipprbots.ethereum.admin.RpcGate
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.jsonrpc.RpcCallStats
import com.chipprbots.ethereum.jsonrpc.serialization.JsonDepthGuard
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSyntax
import com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController
import com.chipprbots.ethereum.jsonrpc.server.ipc.JsonRpcIpcServer.JsonRpcIpcServerConfig
import com.chipprbots.ethereum.utils.Logger

class JsonRpcIpcServer(
    jsonRpcController: JsonRpcBaseController,
    config: JsonRpcIpcServerConfig,
    // spec 023 S5a: whether the node takes new requests, and the requests in flight a drain waits on
    rpcGate: RpcGate = RpcGate.Open
) extends Logger:

  given runtime: IORuntime = IORuntime.global

  // None until run() assigns; close() is a no-op when None.
  var serverSocket: Option[ServerSocket] = None

  def run(): Unit =
    log.info(s"Starting IPC server: ${config.socketFile}")

    removeSocketFile()

    val socket =
      try new UnixDomainServerSocket(config.socketFile)
      catch
        case e: Exception =>
          // It will not listen: said for the dashboard's RPC view (spec 029 FR-039).
          RpcCallStats.Node.listening(RpcCallStats.Ipc, isListening = false)
          throw e
    // The socket file is what protects IPC, which serves more namespaces than HTTP and WebSocket by default, so it is
    // restricted to its owner as soon as it is bound; if that cannot be done, the server does not start.
    try JsonRpcIpcServer.restrictToOwner(Paths.get(config.socketFile))
    catch
      case e: Exception =>
        Try(socket.close())
        removeSocketFile()
        RpcCallStats.Node.listening(RpcCallStats.Ipc, isListening = false)
        throw e
    serverSocket = Some(socket)
    // Bound, for the dashboard's RPC view (spec 029 FR-039).
    RpcCallStats.Node.listening(RpcCallStats.Ipc, isListening = true)
    new Thread:
      override def run(): Unit =
        while !socket.isClosed do
          val clientSocket = socket.accept()
          // Note: consider using a thread pool to limit the number of connections/requests
          new ClientThread(jsonRpcController, clientSocket).start()
    .start()

  def close(): Unit =
    serverSocket.foreach(s => Try(s.close()))
    serverSocket = None
    RpcCallStats.Node.listening(RpcCallStats.Ipc, isListening = false)
    removeSocketFile()

  private def removeSocketFile(): Unit =
    val socketFile = new File(config.socketFile)
    if socketFile.exists() then socketFile.delete()

  class ClientThread(jsonRpcController: JsonRpcBaseController, clientSocket: Socket) extends Thread:

    native.Serialization
    implicit private val formats: Formats = JsonSerializers.formats

    private val out = clientSocket.getOutputStream
    private val in = new BufferedReader(new InputStreamReader(clientSocket.getInputStream))

    private val awaitTimeout = 5.minutes

    private var running = true

    override def run(): Unit =
      try while running do handleNextRequest()
      finally clientSocket.close()

    /** The next message: `Left(())` for one that is not JSON or is nested too deep to parse, which is answered -32700,
      * not parsed; the connection stays open, as the reader has found where the next message begins. A message json4s
      * could not parse used to read as the end of the stream, and closed the connection (B-1000).
      */
    private def readNextMessage(): Option[Either[Unit, JValue]] =
      JsonRpcIpcServer.readJsonValue(in).map { text =>
        if JsonDepthGuard.withinDepth(text) && JsonSyntax.isOneValue(text) then parseOpt(text).toRight(())
        else Left(())
      }

    private def write(response: JsonRpcResponse): Unit =
      out.write((Serialization.write(response) + '\n').getBytes())
      out.flush()

    private def handleNextRequest(): Unit =
      readNextMessage() match
        case Some(Left(())) =>
          // -32700 with a null id, as the spec has it for a request that cannot be read; the connection stays open
          write(JsonRpcResponse("2.0", None, Some(JsonRpcError.ParseError), JNull))
        case Some(Right(nextMsgJson)) =>
          // An array is answered as one invalid request: batches are not served over IPC yet (B-1000 follow-up).
          JsonRpcRequest.fromJson(nextMsgJson) match
            case Left(answer)   => answer.foreach(write)
            case Right(request) =>
              // A draining or stopping node answers the JSON-RPC error of the HTTP listener's 503 body; the connection
              // stays open and ends with the node's stop. A notification is never answered, that error included.
              if !rpcGate.enter() then
                if !request.isNotification then
                  write(
                    JsonRpcResponse(
                      "2.0",
                      None,
                      Some(JsonRpcError(RpcGate.DrainingCode, RpcGate.DrainingMessage, None)),
                      request.id.getOrElse(JNull)
                    )
                  )
              else
                try answer(request)
                finally rpcGate.exit()
        case None =>
          running = false

    private def answer(request: JsonRpcRequest): Unit =
      val responseF = jsonRpcController.handleRequest(request)
      try
        val response = responseF.timeout(awaitTimeout).unsafeRunSync()
        if !request.isNotification then write(response)
      catch
        case _: TimeoutException if request.isNotification => ()
        case _: TimeoutException                           =>
          // Send JSON-RPC error response for timeout
          val errorResponse = JsonRpcResponse(
            "2.0",
            None,
            Some(JsonRpcError(-32000, "Request timed out", None)),
            request.id.getOrElse(JNull)
          )
          out.write((Serialization.write(errorResponse) + '\n').getBytes())
          out.flush()

object JsonRpcIpcServer extends Logger:

  /** Reads one whole top-level JSON value (an object or an array) from `in`, whitespace and newlines between values
    * skipped, and returns its text; `None` at the end of the stream, a message cut off included. The end is found by
    * counting brackets outside strings, so a request with no newline after it, one longer than any buffer, and two sent
    * back to back are each read whole.
    *
    * It replaced a reader that took 32 characters at a time and stopped at the first prefix json4s would parse, so a
    * long request (an `admin_addNodesToAllowlist` with an enode, spec 030 S11's quickstart run) was cut and answered
    * from a fragment with `id: null`.
    */
  def readJsonValue(in: java.io.Reader, maxChars: Int = MaxMessageChars): Option[String] =
    val text = new java.lang.StringBuilder
    @tailrec def loop(depth: Int, inString: Boolean, escaped: Boolean): Option[String] =
      val c = in.read()
      if c == -1 then None
      else
        val ch = c.toChar
        if depth == 0 && Character.isWhitespace(ch) then loop(0, false, false)
        else if text.length >= maxChars then throw new IOException(s"IPC request longer than $maxChars characters")
        else
          text.append(ch)
          if inString then
            if escaped then loop(depth, true, false)
            else if ch == '\\' then loop(depth, true, true)
            else loop(depth, ch != '"', false)
          else
            ch match
              case '"'       => loop(depth, true, false)
              case '{' | '[' => loop(depth + 1, false, false)
              case '}' | ']' =>
                if depth == 1 then Some(text.toString) else loop(depth - 1, false, false)
              case _ if depth == 0 => Some(text.toString) // not an object or array: json4s answers it as invalid
              case _               => loop(depth, false, false)
    loop(0, false, false)

  /** The longest IPC request read (64 MiB of characters): a longer one closes the connection. */
  val MaxMessageChars: Int = 64 * 1024 * 1024

  /** Sets `path` to read and write for its owner only (0600), as go-ethereum does for its IPC socket, whatever the
    * umask the process runs under. A file system without POSIX permissions (Windows) is skipped with a log line. On a
    * POSIX file system a failure is an error: the socket would be open to other users, so the caller must not serve it.
    */
  def restrictToOwner(path: Path): Unit =
    Option(Files.getFileAttributeView(path, classOf[PosixFileAttributeView])) match
      case None =>
        log.info(s"IPC socket permissions not set: the file system of $path has no POSIX permissions")
      case Some(_) =>
        try
          Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
          ()
        catch
          case e: IOException =>
            throw new IllegalStateException(s"Cannot restrict the IPC socket $path to its owner: ${e.getMessage}", e)

  trait JsonRpcIpcServerConfig:
    val enabled: Boolean
    val socketFile: String

  object JsonRpcIpcServerConfig:
    import com.typesafe.config.Config as TypesafeConfig

    def apply(fukuiiConfig: TypesafeConfig): JsonRpcIpcServerConfig =
      val rpcIpcConfig = fukuiiConfig.getConfig("network.rpc.ipc")

      new JsonRpcIpcServerConfig:
        override val enabled: Boolean = rpcIpcConfig.getBoolean("enabled")
        override val socketFile: String = rpcIpcConfig.getString("socket-file")
