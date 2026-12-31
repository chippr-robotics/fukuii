package com.chipprbots.ethereum.transactions

import java.nio.file.Files
import java.nio.file.Path

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import org.bouncycastle.util.encoders.Hex
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.BlobPoolStore.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.TxPoolConfig

class BlobPoolStoreSpec extends AnyFlatSpec with Matchers with ScalaFutures:
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 10.seconds, interval = 10.millis)

  private def hash(n: Int): ByteString = ByteString(Array.fill[Byte](32)(n.toByte))
  private def entry(n: Int, form: Int = 1000): Entry =
    Entry(
      local = n % 2 == 1,
      arrival = 1000L + n,
      ByteString(Array.fill[Byte](100)(n.toByte)),
      ByteString(new Array[Byte](form))
    )

  private def inDirectory(test: Path => Any): Unit =
    val parent = Files.createTempDirectory("blob-pool-store")
    try test(parent.resolve("blobpool"))
    finally Files.walk(parent).iterator.asScala.toVector.reverse.foreach(Files.delete)

  private def store(dir: Path, maxBytes: Long = MaxBytes, queued: Long = MaxQueuedBytes, free: Long = Long.MaxValue) =
    new BlobPoolStore(dir, maxBytes, queued, usableSpace = _ => free)

  private def close(store: BlobPoolStore): Unit = store.close(10.seconds) shouldBe true
  private def names(dir: Path): Set[String] =
    if Files.exists(dir) then Files.list(dir).iterator.asScala.map(_.getFileName.toString).toSet else Set.empty
  private def file(dir: Path, n: Int): Path = dir.resolve(Hex.toHexString(hash(n).toArray))

  "The blob pool store" should "give back after a restart what it was given" taggedAs UnitTest in inDirectory { dir =>
    val before = store(dir)
    Seq(1, 2).foreach(n => before.put(hash(n), entry(n)))
    close(before)
    val after = store(dir)
    after.stored().futureValue.toSet shouldBe
      Set(1, 2).map(n => Stored(hash(n), n == 1, 1000L + n, entry(n).tx, 1000))
    after.read(Seq(hash(2), hash(3), hash(1))).futureValue shouldBe Seq(hash(2) -> entry(2), hash(1) -> entry(1))
    close(after)
  }

  it should "make no directory until there is something to write" taggedAs UnitTest in inDirectory { dir =>
    val empty = store(dir)
    empty.delete(hash(1))
    empty.clear()
    empty.stored().futureValue shouldBe empty.read(Seq(hash(1))).futureValue
    close(empty)
    Files.exists(dir) shouldBe false
  }

  it should "be made for the chains with blob transactions only, and not where it is turned off" taggedAs UnitTest in {
    val shipped = com.typesafe.config.ConfigFactory.load()
    def made(chain: String, pool: TxPoolConfig): Boolean =
      val config = BlockchainConfig.fromRawConfig(shipped.getConfig(s"fukuii.blockchains.$chain"))
      BlobPoolStore.forNode(Path.of("unused"), pool, config).isDefined
    val pool = TxPoolConfig(shipped.getConfig("fukuii"))
    Seq("etc", "mordor").filter(made(_, pool)) shouldBe empty
    Seq("eth", "sepolia").filterNot(made(_, pool)) shouldBe empty
    val off = TxPoolConfig(
      com.typesafe.config.ConfigFactory
        .parseString("txPool.persist-blobs = false")
        .withFallback(shipped.getConfig("fukuii"))
    )
    made("sepolia", off) shouldBe false
  }

  it should "follow a link to its directory, on another disk" taggedAs UnitTest in inDirectory { dir =>
    val elsewhere = Files.createDirectory(dir.resolveSibling("elsewhere"))
    Files.createSymbolicLink(dir, elsewhere)
    val before = store(dir)
    before.put(hash(1), entry(1))
    before.put(hash(2), entry(2))
    before.delete(hash(2))
    close(before)
    names(elsewhere) should have size 1
    val after = store(dir)
    after.read(Seq(hash(1))).futureValue shouldBe Seq(hash(1) -> entry(1))
    after.clear()
    close(after)
    names(elsewhere) shouldBe empty
  }

  it should "write a transaction again when its origin or age changed" taggedAs UnitTest in inDirectory { dir =>
    val s = store(dir)
    s.put(hash(2), entry(2))
    s.put(hash(2), entry(2).copy(local = true, arrival = 7))
    s.stored().futureValue.map(e => (e.local, e.arrival)) shouldBe Seq((true, 7L))
    close(s)
  }

  it should "do puts and deletes of a transaction in their order" taggedAs UnitTest in inDirectory { dir =>
    val s = store(dir)
    s.put(hash(1), entry(1))
    s.delete(hash(1))
    s.put(hash(2), entry(2))
    s.delete(hash(2))
    s.put(hash(2), entry(4))
    s.stored().futureValue.map(e => e.hash -> e.arrival) shouldBe Seq(hash(2) -> 1004L)
    s.clear()
    close(s)
    names(dir) shouldBe empty
  }

  it should "drop a damaged file, whichever of its bytes is wrong, and keep the others" taggedAs UnitTest in inDirectory {
    dir =>
      val before = store(dir)
      (1 to 6).foreach(n => before.put(hash(n), entry(n)))
      close(before)
      def change(n: Int)(f: Array[Byte] => Array[Byte]): Unit =
        Files.write(file(dir, n), f(Files.readAllBytes(file(dir, n)))): Unit
      change(1)(_.dropRight(1))
      change(2)(_ => Array.emptyByteArray)
      change(3)(b => b.updated(b.length / 2, 1))
      change(4)(b => b.updated(b.length - 1, (b.last ^ 1).toByte))
      change(5)(b => b.updated(4, 9)) // another version
      val after = store(dir)
      after.stored().futureValue
      after.read((1 to 6).map(hash)).futureValue shouldBe Seq(hash(6) -> entry(6))
      close(after)
      names(dir) shouldBe Set(file(dir, 6).getFileName.toString)
  }

  it should "delete what a stop left half written, and no file that is not its own" taggedAs UnitTest in inDirectory {
    dir =>
      Files.createDirectories(dir)
      val outside = Files.write(dir.resolveSibling("outside"), Array[Byte](1))
      Files.write(dir.resolve(s"${"ab" * 32}.tmp"), Array[Byte](1))
      Files.write(dir.resolve("notes.txt"), Array[Byte](1))
      Files.write(dir.resolve("other.tmp"), Array[Byte](1))
      Files.createDirectory(dir.resolve("cd" * 32))
      Files.createSymbolicLink(file(dir, 7), outside)
      val s = store(dir)
      s.stored().futureValue shouldBe empty
      s.clear()
      close(s)
      names(dir) shouldBe Set("notes.txt", "other.tmp", "cd" * 32, file(dir, 7).getFileName.toString)
      Files.readAllBytes(outside) shouldBe Array[Byte](1)
  }

  it should "leave out what is past its limit, and take again once there is room" taggedAs UnitTest in inDirectory {
    dir =>
      val s = store(dir, maxBytes = 2500)
      (1 to 3).foreach(n => s.put(hash(n), entry(n)))
      s.stored().futureValue.map(_.hash).toSet shouldBe Set(hash(1), hash(2))
      s.notWritten shouldBe 1
      s.delete(hash(1))
      s.put(hash(3), entry(3))
      s.put(hash(3), entry(3)) // in its own place
      s.stored().futureValue.map(_.hash).toSet shouldBe Set(hash(2), hash(3))
      s.notWritten shouldBe 1
      close(s)
      // what an earlier run left counts
      val again = store(dir, maxBytes = 2500)
      again.put(hash(1), entry(1))
      again.stored().futureValue.map(_.hash).toSet shouldBe Set(hash(2), hash(3))
      close(again)
  }

  it should "leave out what would wait behind too much, or fill the disk" taggedAs UnitTest in inDirectory { dir =>
    val narrow = store(dir, queued = 100)
    narrow.put(hash(1), entry(1))
    narrow.notWritten shouldBe 1
    close(narrow)
    val full = store(dir, free = MinFreeBytes)
    full.put(hash(1), entry(1))
    full.stored().futureValue shouldBe empty
    full.notWritten shouldBe 1
    close(full)
    names(dir) shouldBe empty
  }

  it should "survive a directory it cannot make, and calls after it is closed" taggedAs UnitTest in inDirectory { dir =>
    Files.write(dir, Array[Byte](1)) // a file in its place
    val s = store(dir)
    s.put(hash(1), entry(1))
    s.delete(hash(1))
    s.stored().futureValue shouldBe empty
    s.notWritten shouldBe 1
    close(s)
    s.put(hash(1), entry(1))
    s.delete(hash(1))
    Files.readAllBytes(dir) shouldBe Array[Byte](1)
  }
