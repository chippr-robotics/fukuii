package com.chipprbots.ethereum.transactions

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import com.typesafe.config.ConfigFactory
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Timeouts
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.jsonrpc.NewPendingTransaction
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.defaultByteArraySerializable
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.FrameTestTxs.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.TxPoolConfig

/** B-858 slice S5: the head's revalidation of the pooled frame transactions (EIP-8141 @ 2a8d5a46 "Revalidation") runs
  * off the pool actor, on a thread of its own ([[FrameRevalidation]]):
  *   - the actor answers while a head's batch runs, and the batch runs on a `fukuii-frame-revalidation-` thread;
  *   - a batch a newer head superseded is discarded, and the newer head's decides;
  *   - the batch's result is applied in the synchronous revalidation's order: the invalid evicted first, then each
  *     payer's accounting over what is left (the EIP-8151 signer tallies after the dependency sets are rebuilt are
  *     pinned by [[FramePoolSignerSpec]]'s "evict at a head the lowest-ranked tx a re-simulation pushed past a share");
  *   - a batch that fails (the head's state unavailable) evicts nothing, and the next head's batch decides.
  *
  * The batch is held where it reads the head's state: the reader below blocks the revalidation thread's first read on a
  * latch the test opens, or throws there, and records the thread of every read. No sleeps: the test waits on the latch
  * or polls the pool's answers.
  */
class FramePoolRevalidationSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with Eventually
    with SecureRandomBuilder:

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 10.seconds, interval = 20.millis)

  private val sepolia: BlockchainConfig =
    BlockchainConfig.fromRawConfig(ConfigFactory.load().getConfig("fukuii.blockchains.sepolia"))
  private val amsterdamTs: Long = sepolia.forkTimestamps.amsterdamTimestamp.getOrElse(fail("no amsterdam-timestamp"))
  private val bogota: BlockchainConfig =
    sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(amsterdamTs + 1_000)))
  private val chainId: BigInt = sepolia.chainId.value
  private val headTs: Long = amsterdamTs + 1_012

  private val ethHead: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
    number = BlockNumber(9_000_000),
    unixTimestamp = Timestamp(headTs),
    gasLimit = GasAmount(60_000_000),
    extraFields = HefPostOlympia(Gwei)
  )

  private val MaxFee: BigInt = Gwei * 1_000_000
  private val Rich = BigInt(10).pow(24)
  private val Paymaster = Address(Hex.decode("00000000000000000000000000000000000009a7"))
  private val ApprovePayment = "60015f5faa"

  private def code(hex: String) = ByteString(Hex.decode(hex))
  private def newKey(): AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)

  type State = Map[Address, (Account, Option[ByteString])]

  private def eoa(balance: BigInt = 1, nonce: Int = 0): (Account, Option[ByteString]) =
    (Account(nonce = UInt256(nonce), balance = UInt256(balance)), None)

  private def withCode(hex: String, balance: BigInt = Rich): (Account, Option[ByteString]) =
    (Account(balance = UInt256(balance), codeHash = CodeHash(crypto.kec256(code(hex)))), Some(code(hex)))

  /** `[proof by k (and by the sponsor's key), only_verify, pay to payer, call]` from k's address. */
  private def sponsored(
      k: AsymmetricCipherKeyPair,
      payer: Address,
      sponsorKey: Option[AsymmetricCipherKeyPair] = None,
      tip: BigInt = 2 * Gwei
  ): FrameTransaction =
    signedBy(k +: sponsorKey.toSeq, chainId, onlyVerifyThenPay(payer) :+ call(), tip = tip)

  private def stx(txs: FrameTransaction*): Set[SignedTransaction] = txs.map(SignedTransaction(_)).toSet

  private def poolConfig(unpaidBuilds: Int): TxPoolConfig = new TxPoolConfig:
    override val frameUnpaidBuilds: Int = unpaidBuilds
    override val txPoolSize: Int = 300
    override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout

  private def onRevalidationThread: Boolean = Thread.currentThread.getName.startsWith("fukuii-frame-revalidation-")

  /** What the reader does to the revalidation thread's next read of the head's state, once: hold it on a latch (any
    * read); throw `StateUnavailable` from the simulator's view of the head (`scratchStateAt`), as a pruned state does;
    * throw the hash scheme's `MissingNodeException` from either view (`scratch`: the simulator's, else the batch's own
    * `stateAt`); overflow the stack in the simulator's view (one transaction's simulation); or throw a fatal
    * `LinkageError` from the batch's own `stateAt` (the whole batch).
    */
  enum Trap:
    case Hold, Throw, Overflow, Fatal
    case Missing(scratch: Boolean)

  /** A pool over `state` at the head, with the node's prefix simulator and the pool's own revalidation thread. */
  class Pool(state: State, unpaidBuilds: Int = TxPoolConfig.DefaultFrameUnpaidBuilds):
    given BlockchainConfig = bogota
    private val stateStorage = StateStorage.createTestStateStorage(EphemDataSource())._1
    private val codeStorage = new EvmCodeStorage(EphemDataSource())

    /** The threads that read the head's state through `stateAt` or `scratchStateAt`. */
    val readers = new ConcurrentLinkedQueue[String]()
    private val trap = new java.util.concurrent.atomic.AtomicReference[Option[Trap]](None)
    @volatile private var held = new CountDownLatch(1)
    val sprung = new AtomicBoolean(false)

    /** The revalidation thread's next read is held until [[release]], or its next simulator read throws. */
    def arm(t: Trap): Unit =
      held = new CountDownLatch(1)
      sprung.set(false)
      trap.set(Some(t))

    def release(): Unit = held.countDown()

    private def spring(scratch: Boolean): Unit =
      readers.add(Thread.currentThread.getName)
      if onRevalidationThread then
        trap.get match
          case Some(Trap.Hold) =>
            trap.set(None)
            sprung.set(true)
            // bounded, so that a failing run does not hang the suite
            val _ = held.await(30, TimeUnit.SECONDS)
          case Some(Trap.Throw) if scratch =>
            trap.set(None)
            sprung.set(true)
            throw new StateUnavailable("pruned, as the spec says")
          case Some(Trap.Overflow) if scratch =>
            trap.set(None)
            sprung.set(true)
            throw new StackOverflowError("a prefix deep enough")
          case Some(Trap.Fatal) if !scratch =>
            trap.set(None)
            sprung.set(true)
            throw new LinkageError("fatal on the revalidation thread")
          case Some(Trap.Missing(where)) if where == scratch =>
            trap.set(None)
            sprung.set(true)
            throw new MerklePatriciaTrie.MissingNodeException(ByteString(Array.fill[Byte](32)(9)))
          case _ => ()

    private def blockOver(s: State, number: BigInt, ts: Long, parent: ByteString = ethHead.parentHash.value): Block =
      s.values.foreach { case (account, c) => c.foreach(codeStorage.put(account.codeHash.value, _).commit()) }
      val root = s
        .foldLeft(
          MerklePatriciaTrie[Array[Byte], Account](stateStorage.getBackingStorage(0))(using
            defaultByteArraySerializable,
            Account.accountSerializer
          )
        ) { case (trie, (address, (account, _))) => trie.put(crypto.kec256(address.toArray), account) }
        .getRootHash
      Block(
        ethHead
          .copy(
            number = BlockNumber(number),
            unixTimestamp = Timestamp(ts),
            stateRoot = TrieRoot(ByteString(root)),
            parentHash = BlockHash(parent)
          ),
        BlockBody.empty
      )

    @volatile private var best: Block = blockOver(state, ethHead.number.value, headTs)

    /** Set: the reader has no best block to give (its body missing), as a head reset can meet. */
    @volatile var noHead: Boolean = false
    val reader: BlockchainReader = new BlockchainReader(null, null, null, stateStorage, null, null, null, null):
      override def getBestBlockHeader: Option[BlockHeader] = Some(best.header)
      override def getBestBlock: Option[Block] = if noHead then None else Some(best)
      override def stateAt(header: BlockHeader): MptStorage =
        spring(scratch = false)
        super.stateAt(header)
      override def scratchStateAt(header: BlockHeader): MptStorage =
        spring(scratch = true)
        super.scratchStateAt(header)
    val simulator = new FramePrefixSimulator(reader, codeStorage)
    val metrics = new TxPoolMetrics
    val ref: ActorRef[Command] = spawn(
      PendingTransactionsManager(
        poolConfig(unpaidBuilds),
        createTestProbe[PeerManagerActor.Command]().ref,
        createTestProbe[NetworkPeerManagerActor.Command]().ref,
        createTestProbe[PeerEventBusActor.Command]().ref,
        spawn(Topic[NewPendingTransaction](s"pending-${java.util.UUID.randomUUID()}")),
        blockchainReader = reader,
        stateStorage = stateStorage,
        chainConfig = bogota,
        metrics = metrics,
        codeByHash = hash => codeStorage.get(hash.value),
        framePrefixSimulator = Some(simulator)
      )
    )

    def head: BlockHeader = best.header

    /** eth_sendRawTransaction's path: local admission at the head, then the pool's decision. */
    def submit(tx: FrameTransaction): Either[Rejection, Unit] = submitAsync(tx).receiveMessage(5.seconds)

    /** [[submit]] without waiting for the pool's answer: the probe it comes to. */
    def submitAsync(
        tx: FrameTransaction
    ): org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[Either[Rejection, Unit]] =
      val probe = createTestProbe[Either[Rejection, Unit]]()
      TxAdmission
        .validateLocal(
          SignedTransaction(tx),
          None,
          head,
          reader.accountAt(head, _),
          hash => codeStorage.get(hash.value),
          Some(simulator)
        ) match
        case Left(r) => probe.ref ! Left(r)
        case Right((sender, account)) =>
          ref ! SubmitLocalTransaction(SignedTransaction(tx), sender, account, head, None, probe.ref)
      probe

    /** A new head over `next`, a child of the current one, or with `fork` of a block the pool never saw (a
      * reorganisation); returns once the pool has handled the reset, not its revalidation.
      */
    def moveTo(
        next: State,
        fork: Boolean = false,
        included: Seq[SignedTransaction] = Nil,
        reinject: Seq[SignedTransaction] = Nil
    ): Unit =
      val parent = if fork then ByteString(crypto.kec256(best.header.hash.toArray)) else best.header.hash.value
      best = blockOver(next, best.header.number.value + 1, best.header.unixTimestamp.toLong + 12, parent)
      ref ! HeadReset(Seq(included), reinject)
      bookkeeping

    def snapshot: TxPoolMetrics.Snapshot = metrics.snapshot

    /** Once the head's revalidation has been applied (or discarded, or has failed). */
    def settled(): Unit = eventually(bookkeeping.revalidating shouldBe false)

    def bookkeeping: FrameBookkeeping =
      val probe = createTestProbe[FrameBookkeeping]()
      ref ! GetFrameBookkeepingReq(probe.ref)
      probe.receiveMessage(5.seconds)

    def pooled: Set[SignedTransaction] =
      val probe = createTestProbe[PendingTransactionsResponse]()
      ref ! GetPendingTransactionsReq(probe.ref)
      probe.receiveMessage(5.seconds).pendingTransactions.map(_.stx.tx).toSet

    def rejected: Map[String, Long] = metrics.snapshot.rejected

  "a head's revalidation" should "run on a revalidation thread while the actor answers, and apply when it returns" taggedAs UnitTest in {
    val a = newKey()
    val (s, sponsor) =
      val k = newKey(); (k, Address(k))
    val state: State = Map(Address(a) -> eoa(), sponsor -> eoa(Rich))
    val pool = new Pool(state)
    val tx = sponsored(a, sponsor, Some(s))
    pool.submit(tx) shouldBe Right(())
    pool.arm(Trap.Hold)
    // the sender's nonce is spent at the new head: the batch will evict it
    pool.moveTo(state + (Address(a) -> eoa(nonce = 1)))
    eventually(pool.sprung.get shouldBe true)
    // the batch is held reading the head's state; the actor answers, and still holds the tx, its revalidation out
    pool.pooled shouldBe stx(tx)
    pool.bookkeeping.revalidating shouldBe true
    pool.rejected shouldBe empty
    pool.release()
    pool.settled()
    pool.pooled shouldBe empty
    pool.rejected shouldBe Map("NonceTooLow" -> 1L)
    // every read of the revalidation was on its thread, none on the actor's or a claim verifier's
    val names = pool.readers.asScala.toSeq
    names.exists(_.startsWith("fukuii-frame-revalidation-")) shouldBe true
    names.filter(_.startsWith("fukuii-frame-evaluation-")) shouldBe empty
  }

  it should "drop a batch whose head a reorganisation left, and decide by the new head's" taggedAs UnitTest in {
    val a = newKey()
    val (s, sponsor) =
      val k = newKey(); (k, Address(k))
    val state: State = Map(Address(a) -> eoa(), sponsor -> eoa(Rich))
    val pool = new Pool(state)
    val tx = sponsored(a, sponsor, Some(s))
    pool.submit(tx) shouldBe Right(())
    pool.arm(Trap.Hold)
    // head A spends the nonce; its batch is held after it started, so it decides "invalid" at A
    pool.moveTo(state + (Address(a) -> eoa(nonce = 1)))
    eventually(pool.sprung.get shouldBe true)
    // head B, on another chain (a reorganisation back), arrives before A's batch returns; B's waits behind A's
    pool.moveTo(state, fork = true)
    pool.release()
    pool.settled()
    // A's verdict was dropped whole; B's kept the tx
    pool.pooled shouldBe stx(tx)
    pool.rejected shouldBe empty
    pool.snapshot.frameRevalidationDropped shouldBe 1L
    pool.snapshot.frameRevalidationApplied shouldBe 1L
  }

  it should "apply a batch whose head a newer head extends, though the newer head arrived meanwhile (B-858 W4)" taggedAs UnitTest in {
    val a = newKey()
    val (s, sponsor) =
      val k = newKey(); (k, Address(k))
    val state: State = Map(Address(a) -> eoa(), sponsor -> eoa(Rich))
    val pool = new Pool(state)
    val tx = sponsored(a, sponsor, Some(s))
    pool.submit(tx) shouldBe Right(())
    pool.arm(Trap.Hold)
    val spent = state + (Address(a) -> eoa(nonce = 1))
    pool.moveTo(spent)
    eventually(pool.sprung.get shouldBe true)
    // B, A's child, arrives while A's batch runs: A's result is applied (as go-ethereum's serialised Reset), not dropped
    pool.moveTo(spent)
    pool.release()
    pool.settled()
    pool.pooled shouldBe empty
    pool.rejected shouldBe Map("NonceTooLow" -> 1L)
    pool.snapshot.frameRevalidationApplied shouldBe 1L // A's; B's snapshot held no frame tx
    pool.snapshot.frameRevalidationDropped shouldBe 0L
  }

  it should "run one batch and keep only the latest head waiting, which decides last (B-858 W4)" taggedAs UnitTest in {
    val a = newKey()
    val (s, sponsor) =
      val k = newKey(); (k, Address(k))
    val state: State = Map(Address(a) -> eoa(), sponsor -> eoa(Rich))
    val pool = new Pool(state)
    val tx = sponsored(a, sponsor, Some(s))
    pool.submit(tx) shouldBe Right(())
    pool.arm(Trap.Hold)
    pool.moveTo(state) // A: the tx stays valid; its batch is held
    eventually(pool.sprung.get shouldBe true)
    pool.moveTo(state) // B waits
    pool.moveTo(state) // C replaces B
    pool.moveTo(state + (Address(a) -> eoa(nonce = 1))) // D replaces C: only D's head spends the nonce
    pool.bookkeeping.revalidating shouldBe true
    pool.snapshot.frameRevalidationCoalesced shouldBe 2L
    pool.release()
    pool.settled()
    // A's batch kept it, then D's (not B's or C's) evicted it
    pool.pooled shouldBe empty
    pool.rejected shouldBe Map("NonceTooLow" -> 1L)
    pool.snapshot.frameRevalidationApplied shouldBe 2L
    pool.snapshot.frameRevalidationRuns shouldBe 2L
  }

  it should "touch no tx removed while its batch ran (ClearPendingTransactions), nor its new pooling (B-858 W4)" taggedAs UnitTest in {
    val a = newKey()
    val (s, sponsor) =
      val k = newKey(); (k, Address(k))
    val state: State = Map(Address(a) -> eoa(), sponsor -> eoa(Rich))
    val pool = new Pool(state)
    val tx = sponsored(a, sponsor, Some(s))
    pool.submit(tx) shouldBe Right(())
    pool.arm(Trap.Hold)
    // A spends the nonce: its batch, held, decides the snapshotted entry invalid
    pool.moveTo(state + (Address(a) -> eoa(nonce = 1)))
    eventually(pool.sprung.get shouldBe true)
    pool.ref ! ClearPendingTransactions
    pool.pooled shouldBe empty
    // B, A's child, takes the tx back (a reorganisation reinjects it): pooled again, a new entry, valid at B
    pool.moveTo(state, reinject = Seq(SignedTransaction(tx)))
    pool.pooled shouldBe stx(tx)
    pool.release()
    pool.settled()
    // A's result applied (B extends A), and its "invalid" was for the entry it snapshotted, which is gone
    pool.pooled shouldBe stx(tx)
    pool.rejected shouldBe empty
    pool.snapshot.frameRevalidationApplied shouldBe 2L
  }

  it should "touch no tx a block mined while its batch ran" taggedAs UnitTest in {
    val a = newKey()
    val (s, sponsor) =
      val k = newKey(); (k, Address(k))
    val state: State = Map(Address(a) -> eoa(), sponsor -> eoa(Rich))
    val pool = new Pool(state)
    val tx = sponsored(a, sponsor, Some(s))
    pool.submit(tx) shouldBe Right(())
    pool.arm(Trap.Hold)
    pool.moveTo(state + (sponsor -> eoa(1))) // A: the sponsor cannot pay, so A's batch evicts it
    eventually(pool.sprung.get shouldBe true)
    pool.moveTo(state + (Address(a) -> eoa(nonce = 1)), included = Seq(SignedTransaction(tx))) // B mines it
    pool.pooled shouldBe empty
    pool.release()
    pool.settled()
    pool.rejected shouldBe empty // mined, not evicted
  }

  it should "make one tx whose simulation overflows the stack invalid, and apply the rest of the batch (B-858 C1)" taggedAs UnitTest in {
    val (a, b) = (newKey(), newKey())
    val (p1, p2) = (Address(0x9a8), Address(0x9a9))
    val state: State = Map(
      Address(a) -> eoa(),
      Address(b) -> eoa(),
      p1 -> withCode(ApprovePayment),
      p2 -> withCode(ApprovePayment)
    )
    val pool = new Pool(state)
    val (ta, tb) = (sponsored(a, p1), sponsored(b, p2))
    pool.submit(ta) shouldBe Right(())
    pool.submit(tb) shouldBe Right(())
    pool.arm(Trap.Overflow)
    // both paymasters' balances change: both prefixes are simulated again, the first of them overflows
    pool.moveTo(state + (p1 -> withCode(ApprovePayment, Rich + 1)) + (p2 -> withCode(ApprovePayment, Rich + 1)))
    pool.settled()
    pool.sprung.get shouldBe true
    pool.pooled.size shouldBe 1
    pool.rejected shouldBe Map("FramePrefixInvalid" -> 1L)
    pool.bookkeeping.unreconciled shouldBe false
  }

  it should "fail a batch that dies of a fatal error, evict nothing, and refuse frame txs retryably until one applies (B-858 C1, W1)" taggedAs UnitTest in {
    val (a, c) = (newKey(), newKey())
    val (s, sponsor) =
      val k = newKey(); (k, Address(k))
    val state: State = Map(Address(a) -> eoa(), Address(c) -> eoa(), sponsor -> eoa(Rich))
    val pool = new Pool(state)
    val tx = sponsored(a, sponsor, Some(s))
    pool.submit(tx) shouldBe Right(())
    pool.arm(Trap.Fatal)
    val spent = state + (Address(a) -> eoa(nonce = 1))
    pool.moveTo(spent)
    // the batch's future completes (not left waiting forever): the pool is unreconciled, not revalidating
    pool.settled()
    pool.sprung.get shouldBe true
    pool.bookkeeping.unreconciled shouldBe true
    pool.snapshot.frameRevalidationFailed shouldBe 1L
    pool.pooled shouldBe stx(tx)
    // a local frame submission meanwhile is refused retryably, uncounted as a rule of the tx's
    pool.submit(sponsored(c, sponsor, Some(s))) match
      case Left(Rejection.FrameRetry(why)) => why should include("could not revalidate")
      case other                           => fail(s"expected FrameRetry, got $other")
    // the next head's batch applies: reconciled, and it evicts
    pool.moveTo(spent)
    pool.settled()
    pool.bookkeeping.unreconciled shouldBe false
    pool.pooled shouldBe empty
    pool.rejected shouldBe Map("FrameRetry" -> 1L, "NonceTooLow" -> 1L)
    pool.submit(sponsored(c, sponsor, Some(s))) shouldBe Right(())
  }

  it should "hold a local frame submission while a batch runs and answer it after the apply (B-858 K3)" taggedAs UnitTest in {
    val (a, c) = (newKey(), newKey())
    val (s, sponsor) =
      val k = newKey(); (k, Address(k))
    val state: State = Map(Address(a) -> eoa(), Address(c) -> eoa(), sponsor -> eoa(Rich))
    val pool = new Pool(state)
    pool.submit(sponsored(a, sponsor, Some(s))) shouldBe Right(())
    pool.arm(Trap.Hold)
    pool.moveTo(state)
    eventually(pool.sprung.get shouldBe true)
    val later = sponsored(c, sponsor, Some(s))
    val answer = pool.submitAsync(later)
    answer.expectNoMessage(200.millis) // held, not refused
    pool.release()
    pool.settled()
    answer.receiveMessage(5.seconds) shouldBe Right(())
    pool.pooled should contain(SignedTransaction(later))
    pool.rejected shouldBe empty
  }

  it should "fail the batch when the head's own state cannot be opened, evicting and remembering nothing (B-858 W2, K1)" taggedAs UnitTest in {
    val a = newKey()
    val state: State = Map(Address(a) -> eoa(), Paymaster -> withCode(ApprovePayment))
    val pool = new Pool(state)
    val tx = sponsored(a, Paymaster)
    pool.submit(tx) shouldBe Right(())
    val broken = state + (Paymaster -> withCode("00"))
    pool.arm(Trap.Missing(scratch = false))
    pool.moveTo(broken)
    pool.settled()
    pool.sprung.get shouldBe true
    pool.pooled shouldBe stx(tx)
    pool.rejected shouldBe empty
    pool.bookkeeping.unreconciled shouldBe true
    pool.snapshot.frameRevalidationFailed shouldBe 1L
    pool.moveTo(broken)
    pool.settled()
    pool.pooled shouldBe empty
    pool.rejected shouldBe Map("FramePrefixInvalid" -> 1L)
  }

  /** Two pooled txs: `ta`, whose prefix runs paymaster `p1`'s code, and `tb`, sponsored, whose sender's nonce the next
    * head spends. Returns the pool, the two, the state, and the next head's state (p1's balance changed, so `ta`'s
    * prefix is compared or simulated again).
    */
  private def holeScenario(unpaidBuilds: Int = TxPoolConfig.DefaultFrameUnpaidBuilds) =
    val (a, b) = (newKey(), newKey())
    val (s, sponsor) =
      val k = newKey(); (k, Address(k))
    val p1 = Address(0x9a8)
    val state: State =
      Map(Address(a) -> eoa(), Address(b) -> eoa(), p1 -> withCode(ApprovePayment), sponsor -> eoa(Rich))
    val pool = new Pool(state, unpaidBuilds)
    val (ta, tb) = (sponsored(a, p1), sponsored(b, sponsor, Some(s)))
    pool.submit(ta) shouldBe Right(())
    pool.submit(tb) shouldBe Right(())
    val next = state + (p1 -> withCode(ApprovePayment, Rich + 1)) + (Address(b) -> eoa(nonce = 1))
    (pool, ta, tb, state, next)

  it should "leave a tx whose simulation meets a missing node undecided, the gate open and the rest decided (B-858 K1)" taggedAs UnitTest in {
    val (pool, ta, _, _, next) = holeScenario()
    pool.arm(Trap.Missing(scratch = true)) // ta's simulation (no set was handed over: it is simulated)
    pool.moveTo(next)
    pool.settled()
    pool.sprung.get shouldBe true
    pool.bookkeeping.unreconciled shouldBe false
    pool.snapshot.frameRevalidationFailed shouldBe 0L
    pool.snapshot.frameRevalidationUndecided shouldBe 1L
    pool.pooled shouldBe stx(ta) // kept; tb decided invalid
    pool.rejected shouldBe Map("NonceTooLow" -> 1L)
    // the gate is open: nothing is held or refused for the batch
    pool.bookkeeping.revalidating shouldBe false
  }

  it should "leave a tx whose dependency comparison meets a missing node undecided, its set kept (B-858 K1)" taggedAs UnitTest in {
    val (pool, ta, _, state, next) = holeScenario()
    pool.moveTo(state) // ta simulated here, its set recorded
    pool.settled()
    val hash = SignedTransaction(ta).hash.value
    pool.bookkeeping.dependencies should contain(hash)
    pool.arm(Trap.Missing(scratch = true)) // now the comparison of that set reads the hole
    pool.moveTo(next)
    pool.settled()
    pool.sprung.get shouldBe true
    pool.bookkeeping.unreconciled shouldBe false
    pool.snapshot.frameRevalidationUndecided shouldBe 1L
    pool.pooled shouldBe stx(ta)
    pool.bookkeeping.dependencies should contain(hash)
    pool.rejected shouldBe Map("NonceTooLow" -> 1L)
  }

  it should s"evict, unremembered, a tx left undecided at ${TxPoolConfig.DefaultFrameUnpaidBuilds} applied batches in a row (B-858 K1)" taggedAs UnitTest in {
    val (pool, ta, _, _, next) = holeScenario()
    (1 to TxPoolConfig.DefaultFrameUnpaidBuilds).foreach { i =>
      pool.arm(Trap.Missing(scratch = true))
      pool.moveTo(next)
      pool.settled()
      pool.sprung.get shouldBe true
      if i < TxPoolConfig.DefaultFrameUnpaidBuilds then pool.pooled shouldBe stx(ta)
    }
    pool.pooled shouldBe empty
    pool.snapshot.frameRevalidationUndecided shouldBe TxPoolConfig.DefaultFrameUnpaidBuilds.toLong
    // evicted as the node's own refusal, retryable: not remembered, and taken again once its state reads
    pool.rejected shouldBe Map("NonceTooLow" -> 1L, "FrameRetry" -> 1L)
    pool.submit(ta) shouldBe Right(())
  }

  it should "evict a tx left undecided at a configured frame-unpaid-builds (5), not at the default (B-878)" taggedAs UnitTest in {
    val (pool, ta, _, _, next) = holeScenario(unpaidBuilds = 5)
    (1 to 5).foreach { i =>
      pool.arm(Trap.Missing(scratch = true))
      pool.moveTo(next)
      pool.settled()
      pool.sprung.get shouldBe true
      if i < 5 then pool.pooled shouldBe stx(ta)
    }
    pool.pooled shouldBe empty
    pool.snapshot.frameRevalidationUndecided shouldBe 5L
    pool.rejected shouldBe Map("NonceTooLow" -> 1L, "FrameRetry" -> 1L)
  }

  it should "stay unreconciled after a head reset that finds no head, until a head's batch applies" taggedAs UnitTest in {
    val (a, c) = (newKey(), newKey())
    val (s, sponsor) =
      val k = newKey(); (k, Address(k))
    val state: State = Map(Address(a) -> eoa(), Address(c) -> eoa(), sponsor -> eoa(Rich))
    val pool = new Pool(state)
    pool.submit(sponsored(a, sponsor, Some(s))) shouldBe Right(())
    pool.arm(Trap.Hold)
    pool.moveTo(state)
    eventually(pool.sprung.get shouldBe true)
    pool.noHead = true
    pool.moveTo(state) // no head read at this reset
    pool.release()
    pool.settled()
    pool.noHead = false
    // the batch decided at the previous head applied, but the gate stays shut: refused at once, retryably
    pool.submit(sponsored(c, sponsor, Some(s))) match
      case Left(Rejection.FrameRetry(why)) => why should include("could not revalidate")
      case other                           => fail(s"expected FrameRetry, got $other")
    pool.moveTo(state)
    pool.settled()
    pool.submit(sponsored(c, sponsor, Some(s))) shouldBe Right(())
  }

  it should "evict the invalid before each payer's accounting, which then counts only what is left" taggedAs UnitTest in {
    val (a, b) = (newKey(), newKey())
    val (s, sponsor) =
      val k = newKey(); (k, Address(k))
    val state: State = Map(Address(a) -> eoa(), Address(b) -> eoa(), sponsor -> eoa(2 * MaxFee))
    val pool = new Pool(state)
    val (high, low) = (sponsored(a, sponsor, Some(s), tip = 5 * Gwei), sponsored(b, sponsor, Some(s), tip = 2 * Gwei))
    pool.submit(high) shouldBe Right(())
    pool.submit(low) shouldBe Right(())
    pool.arm(Trap.Hold)
    // the new head spends `high`'s nonce and leaves the sponsor one max_fee and a half
    pool.moveTo(state + (Address(a) -> eoa(nonce = 1)) + (sponsor -> eoa(MaxFee * 3 / 2)))
    eventually(pool.sprung.get shouldBe true)
    // nothing applied before the batch returns
    pool.pooled shouldBe stx(high, low)
    pool.release()
    pool.settled()
    // `high` leaves as invalid; the sponsor's one remaining reservation fits, so `low` stays (counted with `high`,
    // the accounting would have evicted the lower tip)
    pool.pooled shouldBe stx(low)
    pool.rejected shouldBe Map("NonceTooLow" -> 1L)
  }

  it should "evict nothing when its batch fails, and decide at the next head" taggedAs UnitTest in {
    val a = newKey()
    val state: State = Map(Address(a) -> eoa(), Paymaster -> withCode(ApprovePayment))
    val pool = new Pool(state)
    val tx = sponsored(a, Paymaster)
    pool.submit(tx) shouldBe Right(())
    // the paymaster's code no longer approves, and the head's state cannot be read for the prefix's simulation (the
    // submission handed no dependency set over, so the batch simulates it)
    val broken = state + (Paymaster -> withCode("00"))
    pool.arm(Trap.Throw)
    pool.moveTo(broken)
    pool.settled()
    pool.sprung.get shouldBe true
    pool.pooled shouldBe stx(tx)
    pool.rejected shouldBe empty
    // a StateUnavailable is the whole view's (K1): the batch failed, the tx was not left undecided
    pool.snapshot.frameRevalidationFailed shouldBe 1L
    pool.snapshot.frameRevalidationUndecided shouldBe 0L
    // the next head's batch reads it again, and evicts it
    pool.moveTo(broken)
    pool.settled()
    pool.pooled shouldBe empty
    pool.rejected shouldBe Map("FramePrefixInvalid" -> 1L)
  }
