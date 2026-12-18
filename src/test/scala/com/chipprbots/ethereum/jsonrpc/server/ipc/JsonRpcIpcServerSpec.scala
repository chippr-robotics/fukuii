package com.chipprbots.ethereum.jsonrpc.server.ipc

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

import scala.jdk.CollectionConverters.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.server.http.MockableJsonRpcController
import com.chipprbots.ethereum.jsonrpc.server.ipc.JsonRpcIpcServer.JsonRpcIpcServerConfig
import com.chipprbots.ethereum.testing.Tags.*

/** The IPC socket is what protects the IPC endpoint, which serves more namespaces than HTTP and WebSocket by default,
  * so the node sets it to read and write for its owner only (0600) when it binds it, as go-ethereum does. The expected
  * permissions are absolute, and the wide starting permissions of the first test are set explicitly, so the tests do
  * not depend on the umask they run under.
  */
class JsonRpcIpcServerSpec extends AnyFlatSpec with Matchers:

  private val ownerOnly: java.util.Set[PosixFilePermission] = PosixFilePermissions.fromString("rw-------")

  private def posixFileSystem: Boolean = FileSystems.getDefault.supportedFileAttributeViews.contains("posix")

  private def withTempDir[T](body: Path => T): T =
    val dir = Files.createTempDirectory("fukuii-ipc")
    try body(dir)
    finally
      Files.list(dir).iterator.asScala.foreach(Files.deleteIfExists(_))
      Files.deleteIfExists(dir)

  private def ipcConfig(socket: Path): JsonRpcIpcServerConfig = new JsonRpcIpcServerConfig:
    override val enabled: Boolean = true
    override val socketFile: String = socket.toString

  "JsonRpcIpcServer.restrictToOwner" should "reduce any permissions to read and write for the owner" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    assume(posixFileSystem, "needs a POSIX file system")
    withTempDir { dir =>
      Seq("rwxrwxrwx", "rw-rw-rw-", "r--r--r--", "rwxr-x---", "---------").foreach { start =>
        val file = Files.createTempFile(dir, "wide", ".sock")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(start))
        JsonRpcIpcServer.restrictToOwner(file)
        withClue(s"from $start: ")(Files.getPosixFilePermissions(file) shouldBe ownerOnly)
      }
    }
  }

  it should "fail loudly when the permissions cannot be set on a POSIX file system" taggedAs (UnitTest, RPCTest) in {
    assume(posixFileSystem, "needs a POSIX file system")
    withTempDir { dir =>
      val error = intercept[IllegalStateException](JsonRpcIpcServer.restrictToOwner(dir.resolve("missing.ipc")))
      error.getMessage should include("Cannot restrict the IPC socket")
      error.getMessage should include("missing.ipc")
    }
  }

  private def ipcListening: Option[Boolean] =
    import com.chipprbots.ethereum.jsonrpc.RpcCallStats
    RpcCallStats.Node.snapshot.listening.get(RpcCallStats.Ipc)

  "JsonRpcIpcServer.run" should "bind a socket that only its owner can read and write" taggedAs (UnitTest, RPCTest) in {
    assume(posixFileSystem, "needs a POSIX file system")
    withTempDir { dir =>
      val socket = dir.resolve("fukuii.ipc")
      // a unix socket path is limited to about 100 characters
      assume(socket.toString.length < 100, s"temp dir path too long for a socket: $socket")
      val server = new JsonRpcIpcServer(new MockableJsonRpcController, ipcConfig(socket))
      try
        server.run()
        Files.exists(socket) shouldBe true
        Files.getPosixFilePermissions(socket) shouldBe ownerOnly
        // Spec 029 FR-039: the server says it is bound, for the dashboard's RPC view, and that it closed.
        ipcListening shouldBe Some(true)
      finally server.close()
      ipcListening shouldBe Some(false)
    }
  }

  it should "answer a request with the draining error, over the open connection, once the node drains (spec 023 T067)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    assume(posixFileSystem, "needs a POSIX file system")
    import com.chipprbots.ethereum.admin.LifecycleController
    import com.chipprbots.ethereum.utils.Role
    withTempDir { dir =>
      val socket = dir.resolve("fukuii.ipc")
      assume(socket.toString.length < 100, s"temp dir path too long for a socket: $socket")
      val lifecycle = new LifecycleController(Role.Ingest)
      val server = new JsonRpcIpcServer(new MockableJsonRpcController, ipcConfig(socket), lifecycle)
      server.run()
      val client = new org.scalasbt.ipcsocket.UnixDomainSocket(socket.toString)
      try
        lifecycle.beginDrain()
        client.getOutputStream.write("""{"jsonrpc":"2.0","id":9,"method":"eth_blockNumber","params":[]}""".getBytes)
        client.getOutputStream.flush()
        val reply = new java.io.BufferedReader(new java.io.InputStreamReader(client.getInputStream)).readLine()
        import org.json4s.*
        import org.json4s.native.JsonMethods.parse
        val json = parse(reply)
        (json \ "error" \ "code") shouldBe JInt(-32000)
        (json \ "error" \ "message") shouldBe JString("node is draining")
        (json \ "id") shouldBe JInt(9)
        lifecycle.inFlight shouldBe 0
      finally
        client.close()
        server.close()
    }
  }

  it should "answer a request nested far deeper than any request with -32700 and keep the connection usable" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    assume(posixFileSystem, "needs a POSIX file system")
    import org.json4s.*
    import org.json4s.native.JsonMethods.parse
    withTempDir { dir =>
      val socket = dir.resolve("fukuii.ipc")
      assume(socket.toString.length < 100, s"temp dir path too long for a socket: $socket")
      val server = new JsonRpcIpcServer(new MockableJsonRpcController, ipcConfig(socket))
      server.run()
      val client = new org.scalasbt.ipcsocket.UnixDomainSocket(socket.toString)
      try
        val deep = """{"jsonrpc":"2.0","id":1,"method":"eth_blockNumber","params":""" + "[" * 20000 + "]" * 20000 + "}"
        client.getOutputStream.write(deep.getBytes)
        client.getOutputStream.flush()
        val reader = new java.io.BufferedReader(new java.io.InputStreamReader(client.getInputStream))
        val refusal = parse(reader.readLine())
        (refusal \ "error" \ "code") shouldBe JInt(-32700)
        (refusal \ "id") shouldBe JNull
        // the same connection answers the next, shallow request (a nested one that is within the bound)
        val shallow = """{"jsonrpc":"2.0","id":2,"method":"nope_nope","params":[[[[1]]]]}"""
        client.getOutputStream.write(shallow.getBytes)
        client.getOutputStream.flush()
        val next = parse(reader.readLine())
        (next \ "id") shouldBe JInt(2)
      finally
        client.close()
        server.close()
    }
  }

  it should "answer text that is not JSON -32700, no notification, and a 1.0 request as invalid (B-1000)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    assume(posixFileSystem, "needs a POSIX file system")
    import org.json4s.*
    import org.json4s.native.JsonMethods.parse
    withTempDir { dir =>
      val socket = dir.resolve("fukuii.ipc")
      assume(socket.toString.length < 100, s"temp dir path too long for a socket: $socket")
      val server = new JsonRpcIpcServer(new MockableJsonRpcController, ipcConfig(socket))
      server.run()
      val client = new org.scalasbt.ipcsocket.UnixDomainSocket(socket.toString)
      try
        val out = client.getOutputStream
        // text json4s reads but that is not JSON, a notification, then a 1.0 request, then a call: the answers are
        // -32700, the 1.0 request's and the call's, on the one connection
        out.write("""{"jsonrpc":"2.0","id":4,"method":"nope_nope",}""".getBytes)
        out.write("""{"jsonrpc":"2.0","method":"nope_nope","params":[]}""".getBytes)
        out.write("""{"jsonrpc":"1.0","id":5,"method":"nope_nope","params":[]}""".getBytes)
        out.write("""{"jsonrpc":"2.0","id":6,"method":"nope_nope","params":[]}""".getBytes)
        out.flush()
        val reader = new java.io.BufferedReader(new java.io.InputStreamReader(client.getInputStream))
        val notJson = parse(reader.readLine())
        (notJson \ "error" \ "code") shouldBe JInt(-32700)
        (notJson \ "id") shouldBe JNull
        val versionOne = parse(reader.readLine())
        (versionOne \ "id") shouldBe JInt(5)
        (versionOne \ "error" \ "code") shouldBe JInt(-32600)
        val call = parse(reader.readLine())
        (call \ "id") shouldBe JInt(6)
        (call \ "jsonrpc") shouldBe JString("2.0")
      finally
        client.close()
        server.close()
    }
  }

  // ---- reading requests -----------------------------------------------------------------------------------------

  private def values(input: String): List[String] =
    val in = new java.io.StringReader(input)
    Iterator.continually(JsonRpcIpcServer.readJsonValue(in)).takeWhile(_.isDefined).flatten.toList

  "JsonRpcIpcServer.readJsonValue" should "read a request longer than any buffer whole (spec 030 S11)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val enode = "enode://" + "cd" * 64 + "@127.0.0.1:30305"
    val request = s"""{"jsonrpc":"2.0","id":1,"method":"admin_addNodesToAllowlist","params":[["$enode"]]}"""
    values(request + "\n") shouldBe List(request)
    values(request) shouldBe List(request) // no newline after it, as web3 IPC providers send
  }

  it should "read two requests sent back to back, with or without whitespace between them" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val a = """{"jsonrpc":"2.0","id":1,"method":"eth_blockNumber","params":[]}"""
    val b = """[{"jsonrpc":"2.0","id":2,"method":"net_version","params":[]}]"""
    values(a + b) shouldBe List(a, b)
    values(s"$a\n\n  $b\r\n") shouldBe List(a, b)
  }

  it should "not end a value at a bracket or quote inside a string" taggedAs (UnitTest, RPCTest) in {
    val tricky = """{"id":1,"method":"x","params":["}]{[", "a \"quoted\" }", "back\\slash\\"]}"""
    values(tricky + "{}") shouldBe List(tricky, "{}")
  }

  it should "answer nothing for a request cut off by the end of the stream" taggedAs (UnitTest, RPCTest) in {
    values("""{"jsonrpc":"2.0","id":1,"method":"eth_""") shouldBe Nil
  }

  it should "refuse a request longer than the limit" taggedAs (UnitTest, RPCTest) in {
    intercept[java.io.IOException](JsonRpcIpcServer.readJsonValue(new java.io.StringReader("[" + "1," * 50), 20))
  }
