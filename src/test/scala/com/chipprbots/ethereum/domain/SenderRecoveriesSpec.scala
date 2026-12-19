package com.chipprbots.ethereum.domain

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.generateKeyPair
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** B-1050: a sender recovered ahead of the import is the one the import gets, recovered once: the import joins a
  * recovery in flight, runs one no worker started, and recovers inline only what was never prewarmed. An unrecoverable
  * signature gives None either way.
  */
class SenderRecoveriesSpec extends AnyFlatSpec with Matchers with SecureRandomBuilder:

  private given config: BlockchainConfig = Config.blockchains.blockchainConfig.copy(chainId = ChainId(61))

  private val keyPair: AsymmetricCipherKeyPair = generateKeyPair(secureRandom)
  private val signer: Address = Address(keyPair)

  private def tx(n: Int): SignedTransaction =
    SignedTransaction.sign(
      LegacyTransaction(
        nonce = n,
        gasPrice = GasPrice(1),
        gasLimit = GasAmount(21000),
        receivingAddress = Some(Address(123)),
        value = 0,
        payload = ByteString.empty
      ),
      keyPair,
      Some(config.chainId.value)
    )

  // r = 0: no public key is recovered from it (ECDSASignature.recoverPubBytes)
  private def unrecoverable(n: Int): SignedTransaction =
    val stx = tx(n)
    stx.copy(signature = TxSignature.Ecdsa(stx.ecdsaSignature.get.copy(r = 0)))

  private def body(txs: SignedTransaction*): BlockBody = BlockBody(txs.toList, Nil)

  /** Counts the recoveries it runs; recovers as the inline path does. */
  private class CountingRecover:
    val calls = new AtomicInteger(0)
    val recover: (SignedTransaction, BlockchainConfig) => Option[Address] = (stx, c) =>
      calls.incrementAndGet()
      SignedTransaction.getSender(stx)(using c)

  private class HeldExecutor extends Executor:
    val tasks: mutable.Queue[Runnable] = mutable.Queue.empty
    override def execute(r: Runnable): Unit = tasks.enqueue(r)
    def runAll(): Unit = while tasks.nonEmpty do tasks.dequeue().run()

  private val direct: Executor = (r: Runnable) => r.run()

  private def recoveries(
      counting: CountingRecover,
      urgent: Executor = direct,
      ahead: Executor = direct,
      capacity: Int = 1000
  ): SenderRecoveries =
    new SenderRecoveries(urgent, ahead, capacity, recoveredCapacity = 1000, recover = counting.recover, chunkSize = 2)

  "SenderRecoveries" should "give the sender a worker recovered, without recovering it again" taggedAs (UnitTest) in {
    val counting = new CountingRecover
    val r = recoveries(counting)
    r.prewarm(Seq(body(tx(1), tx(2)), body(tx(3))), isUrgent = false) shouldBe 3
    counting.calls.get shouldBe 3
    Seq(tx(1), tx(2), tx(3)).map(t => r.sender(t)) shouldBe Seq(Some(signer), Some(signer), Some(signer))
    Seq(tx(1), tx(2), tx(3)).map(t => r.sender(t)) shouldBe Seq(Some(signer), Some(signer), Some(signer))
    counting.calls.get shouldBe 3
    r.held shouldBe 0
  }

  it should "recover on the caller a cell no worker started, and the worker then skips it" taggedAs (UnitTest) in {
    val counting = new CountingRecover
    val ahead = new HeldExecutor
    val r = recoveries(counting, ahead = ahead)
    r.prewarm(Seq(body(tx(1), tx(2))), isUrgent = false) shouldBe 2
    counting.calls.get shouldBe 0
    r.sender(tx(1)) shouldBe Some(signer) // no worker yet: recovered here
    counting.calls.get shouldBe 1
    ahead.runAll() // tx(1)'s cell was asked for and is gone; tx(2)'s is recovered
    counting.calls.get shouldBe 2
    r.sender(tx(2)) shouldBe Some(signer)
    counting.calls.get shouldBe 2
  }

  it should "make the caller join a recovery a worker is running, not run it again" taggedAs (UnitTest) in {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val calls = new AtomicInteger(0)
    val blocking: (SignedTransaction, BlockchainConfig) => Option[Address] = (stx, c) =>
      calls.incrementAndGet()
      entered.countDown()
      val _ = release.await(30, TimeUnit.SECONDS)
      SignedTransaction.getSender(stx)(using c)
    val worker = Executors.newSingleThreadExecutor()
    val importer = Executors.newSingleThreadExecutor()
    try
      val r = new SenderRecoveries(worker, worker, 1000, 1000, blocking)
      r.prewarm(Seq(body(tx(7))), isUrgent = true) shouldBe 1
      entered.await(30, TimeUnit.SECONDS) shouldBe true // the worker is recovering it
      val asked = Future(r.sender(tx(7)))(using ExecutionContext.fromExecutor(importer))
      release.countDown()
      Await.result(asked, 30.seconds) shouldBe Some(signer)
      calls.get shouldBe 1
    finally
      worker.shutdownNow()
      importer.shutdownNow()
  }

  it should "recover inline, as before, a transaction never prewarmed" taggedAs (UnitTest) in {
    val counting = new CountingRecover
    val r = recoveries(counting)
    r.sender(tx(9)) shouldBe Some(signer)
    r.sender(tx(9)) shouldBe Some(signer) // kept
    counting.calls.get shouldBe 1
  }

  it should "give None for an unrecoverable signature, prewarmed or not, as the inline path does" taggedAs (UnitTest) in {
    val bad = unrecoverable(5)
    SignedTransaction.getSender(bad) shouldBe None

    val counting = new CountingRecover
    val r = recoveries(counting)
    r.prewarm(Seq(body(bad, tx(6))), isUrgent = true) shouldBe 2
    r.sender(bad) shouldBe None // the worker's None, not recovered again
    counting.calls.get shouldBe 2
    r.sender(bad) shouldBe None // a None is not kept, as before: recovered again
    counting.calls.get shouldBe 3

    val fresh = recoveries(new CountingRecover)
    fresh.sender(bad) shouldBe None
  }

  it should "keep a sender per chain id (#1629): a cell prewarmed under one is not used under another" taggedAs (
    UnitTest
  ) in {
    val counting = new CountingRecover
    val ahead = new HeldExecutor
    val r = recoveries(counting, ahead = ahead)
    r.prewarm(Seq(body(tx(11))), isUrgent = false) shouldBe 1
    val other: BlockchainConfig = config.copy(chainId = ChainId(63))
    r.sender(tx(11))(using other) shouldBe SignedTransaction.getSender(tx(11))(using other)
    counting.calls.get shouldBe 1 // recovered inline under chain 63
    r.held shouldBe 1 // chain 61's cell is untouched
    r.sender(tx(11)) shouldBe Some(signer)
  }

  it should "skip what is recovered or in flight, admit look-ahead only below capacity, and let urgent work evict" taggedAs (
    UnitTest
  ) in {
    val counting = new CountingRecover
    val urgent = new HeldExecutor
    val ahead = new HeldExecutor
    val r = recoveries(counting, urgent = urgent, ahead = ahead, capacity = 2)
    r.sender(tx(20)) shouldBe Some(signer) // recovered inline: not prewarmed again
    r.prewarm(Seq(body(tx(20), tx(21), tx(22), tx(23))), isUrgent = false) shouldBe 2 // tx(23) refused: full
    r.held shouldBe 2
    r.prewarm(Seq(body(tx(22))), isUrgent = false) shouldBe 0 // in flight
    r.prewarm(Seq(body(tx(23))), isUrgent = true) shouldBe 1 // the batch being imported drops the oldest, tx(21)
    r.held shouldBe 2
    ahead.runAll()
    urgent.runAll()
    counting.calls.get shouldBe 3 // tx(20) inline, tx(22) and tx(23) by workers; the dropped cell is not recovered
    r.sender(tx(21)) shouldBe Some(signer) // dropped: recovered inline
    counting.calls.get shouldBe 4
  }

  it should "move a look-ahead cell to the urgent executor when its batch is picked, and recover it once" taggedAs (
    UnitTest
  ) in {
    val counting = new CountingRecover
    val urgent = new HeldExecutor
    val ahead = new HeldExecutor
    val r = recoveries(counting, urgent = urgent, ahead = ahead)
    r.prewarm(Seq(body(tx(40))), isUrgent = false) shouldBe 1
    r.prewarm(Seq(body(tx(40))), isUrgent = true) shouldBe 0 // no new cell ...
    urgent.tasks.size shouldBe 1 // ... but the held one is queued as urgent work too
    urgent.runAll()
    ahead.runAll()
    counting.calls.get shouldBe 1
    r.sender(tx(40)) shouldBe Some(signer)
    counting.calls.get shouldBe 1
  }

  it should "release the cells of blocks the fetcher discarded" taggedAs (UnitTest) in {
    val counting = new CountingRecover
    val ahead = new HeldExecutor
    val r = recoveries(counting, ahead = ahead)
    r.prewarm(Seq(body(tx(50), tx(51))), isUrgent = false) shouldBe 2
    r.release(Seq(body(tx(50))))
    r.held shouldBe 1
    ahead.runAll()
    counting.calls.get shouldBe 1 // tx(51) only
    r.sender(tx(50)) shouldBe Some(signer) // released: recovered inline
    counting.calls.get shouldBe 2
  }

  it should "run urgent work on the urgent executor and look-ahead work on the other" taggedAs (UnitTest) in {
    val counting = new CountingRecover
    val urgent = new HeldExecutor
    val ahead = new HeldExecutor
    val r = recoveries(counting, urgent = urgent, ahead = ahead)
    r.prewarm(Seq(body(tx(30), tx(31), tx(32))), isUrgent = true)
    r.prewarm(Seq(body(tx(33))), isUrgent = false)
    urgent.tasks.size shouldBe 2 // chunks of 2
    ahead.tasks.size shouldBe 1
  }
