package com.chipprbots.ethereum.nodebuilder

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.admin.BlockRef
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.engine.ForkChoiceState
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.InstanceConfig

/** B-1336: what readiness reads in the real node cake (`StdNode`). */
class ReadinessWiringSpec extends AnyFlatSpec with Matchers with Eventually:

  private given IORuntime = IORuntime.global
  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(5, Millis))

  private class Started(chain: String, settings: String = "") extends StdNode with EphemBlockchainTestSetup:
    // the fixture's traits set it to the shared configuration
    override lazy val instanceConfig: InstanceConfig =
      new InstanceConfig(ConfigFactory.parseString(settings).withFallback(Config.config).resolve())
    override lazy val ioRuntime: IORuntime = IORuntime.global
    implicit override def blockchainConfig: BlockchainConfig = Config.blockchains.blockchains(chain)
    def stored(header: BlockHeader): BlockHeader =
      storagesInstance.storages.blockHeadersStorage.put(header.hash.value, header).commit()
      header

  private def withNode[A](chain: String, settings: String = "")(body: Started => A): A =
    val node = new Started(chain, settings)
    try body(node)
    finally node.classicSystem.terminate(): Unit

  private def header(number: Int, seed: Int): BlockHeader =
    Fixtures.Blocks.ValidBlock.header
      .copy(number = BlockNumber(number), parentHash = BlockHash(ByteString(Array.fill(32)(seed.toByte))))

  "the node's readiness" should "take the operator's setting over the chain's, and the chain's over the family's" taggedAs
    UnitTest in {
      withNode("eth")(_.healthSources.readiness.limits.maxHeadAge shouldBe Some(48.seconds))
      withNode("sepolia")(_.healthSources.readiness.limits.maxHeadAge shouldBe Some(2.minutes))
      withNode("eth", "network.rpc.health { max-head-age = 7.minutes, ready-after = 11.seconds }") { node =>
        val limits = node.healthSources.readiness.limits
        (limits.maxHeadAge, limits.readyAfter) shouldBe (Some(7.minutes), 11.seconds)
      }
      withNode("eth", "network.rpc.health.max-head-age = 0")(_.healthSources.readiness.limits.maxHeadAge shouldBe None)
    }

  it should "go by the rules of 1.0.x only where the Engine API is on and not on loopback" taggedAs UnitTest in {
    import com.chipprbots.ethereum.admin.ReadinessRules.*
    def rules(chain: String, settings: String) = withNode(chain, settings)(_.healthSources.readinessRules)
    def engine(interface: String, on: Boolean = true) =
      s"""network.engine-api { enabled = $on, interface = "$interface" }"""
    List("localhost", "127.0.0.1", "::1").foreach(i => withClue(i)(rules("sepolia", engine(i)) shouldBe Strict))
    List("0.0.0.0", "192.0.2.1", "::").foreach { i =>
      withClue(i)(rules("sepolia", engine(i)) shouldBe AsBefore(advise = true))
    }
    rules("mordor", engine("0.0.0.0", on = false)) shouldBe Strict
    rules("sepolia", engine("0.0.0.0") + "\nnetwork.rpc.health.strict-ready = on") shouldBe Strict
    rules("sepolia", engine("127.0.0.1") + "\nnetwork.rpc.health.strict-ready = off") shouldBe AsBefore(advise = false)
  }

  it should "measure the named head from the head it is given, which need not have been read before" taggedAs
    UnitTest in {
      withNode("sepolia") { node =>
        val best = node.stored(header(100, 1))
        val ref = BlockRef(100, best.hash.value)
        node.storagesInstance.storages.blockNumberMappingStorage.put(100, best.hash.value).commit()
        def named(hash: ByteString): Option[Long] =
          node.forkChoiceManager.notifyBeaconHead(
            ForkChoiceState(hash, ForkChoiceManager.ZeroHash, ForkChoiceManager.ZeroHash)
          )
          // no `head()` before it
          node.healthSources.behindNamedHead(ref)
        node.healthSources.behindNamedHead(ref) shouldBe None // none named yet
        named(node.stored(header(105, 2)).hash.value) shouldBe Some(5L)
        named(best.hash.value) shouldBe Some(0L)
        named(node.stored(header(100, 3)).hash.value) shouldBe None // a sibling of the head
        named(ByteString(Array.fill(32)(9.toByte))) shouldBe None // not stored
      }
    }

  it should "see a call to the Engine API the node serves" taggedAs UnitTest in {
    val secretHex = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
    val dir = Files.createTempDirectory("readiness-wiring")
    val secret: Path = Files.createFile(
      dir.resolve("jwt.hex"),
      PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
    )
    Files.writeString(secret, secretHex)
    val settings =
      s"""datadir = "$dir"
         |network.engine-api { enabled = true, interface = "127.0.0.1", port = 0, jwt-secret-path = "$secret" }""".stripMargin
    try
      withNode("sepolia", settings) { node =>
        node.healthSources.engineApiEnabled shouldBe true
        val listener = node.engineApiListener.getOrElse(fail("no Engine API"))
        val port = listener.bind().unsafeRunSync().localAddress.getPort
        try
          val before = node.healthSources.monotonic()
          val request = HttpRequest
            .newBuilder(URI.create(s"http://127.0.0.1:$port/"))
            .header("Authorization", s"Bearer ${token(secretHex)}")
            .header("Content-Type", "application/json")
            .POST(
              HttpRequest.BodyPublishers
                .ofString("""{"jsonrpc":"2.0","id":1,"method":"engine_exchangeCapabilities","params":[[]]}""")
            )
            .build()
          HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode shouldBe 200
          // noted beside the answer, so perhaps a moment after it
          eventually {
            node.healthSources.consensusClient().lastCallAt.getOrElse(Long.MinValue) should be >= before
          }
        finally listener.shutdown(5.seconds).attempt.unsafeRunSync(): Unit
      }
    finally
      Files.deleteIfExists(secret)
      Files.deleteIfExists(dir): Unit
  }

  private def token(secretHex: String): String =
    def b64(bytes: Array[Byte]): String = Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)
    val input = Seq("""{"alg":"HS256","typ":"JWT"}""", s"""{"iat":${Instant.now().getEpochSecond}}""")
      .map(t => b64(t.getBytes(UTF_8)))
      .mkString(".")
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(secretHex.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray, "HmacSHA256"))
    s"$input.${b64(mac.doFinal(input.getBytes(UTF_8)))}"
