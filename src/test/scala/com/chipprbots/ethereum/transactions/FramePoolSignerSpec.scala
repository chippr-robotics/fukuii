package com.chipprbots.ethereum.transactions

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.util.ByteString

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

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
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.jsonrpc.NewPendingTransaction
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.defaultByteArraySerializable
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.FrameSignerLimit.Share
import com.chipprbots.ethereum.transactions.FrameSignerLimit.SignerUse
import com.chipprbots.ethereum.transactions.FrameTestTxs.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.TxPoolConfig

/** Spec 033 T007 slice P7: EIP-8151's signer dependencies and pending limit in the pool (EIP-8151 @ 78597b80, "Public
  * Mempool": "Signer Dependencies", "Pending Transaction Limit"):
  *   - each address a pooled prefix's ECRECOVER recovers counts against a share of its own limit: the reserved share
  *     for recoveries over the transaction's signature hash, the smaller one for any other digest, and the same two
  *     again, per paymaster, for recoveries in a `pay` frame;
  *   - a transaction's count is released by every way out of the pool;
  *   - at a new head a prefix is re-simulated when a signer's code class changed, either way, and not when nothing it
  *     recorded changed.
  *
  * Shares here are 2 (signature hash) and 1 (other digest), so that a few wallets fill them. Each wallet's code
  * recovers the signer's address from a signature the signer made over a digest, then approves. No reference client
  * publishes pool vectors, and go-ethereum's framepool (hegota-devnet-0 @ 94a7e8fa) has no per-signer limit: each
  * expectation is read off the EIP text.
  */
class FramePoolSignerSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers with Eventually:

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 5.seconds, interval = 20.millis)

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

  private val Rich = BigInt(10).pow(24)
  private val Approve = "60035f5faa"
  private val ApprovePayment = "60015f5faa"
  private val Helper = Address(Hex.decode("0000000000000000000000000000000000001e1b"))

  private def code(hex: String) = ByteString(Hex.decode(hex))

  /** A fixed key: the private key is the Keccak-256 of `label`, so every run signs the same bytes. */
  private def keyOf(label: String): AsymmetricCipherKeyPair = crypto.keyPairFromPrvKey(crypto.kec256(label.getBytes))

  private val signerKey = keyOf("fukuii P7 pool signer")
  private val Signer = Address(signerKey)

  /** A second recovered address: the gate a wallet's code checks before it recovers the signer. */
  private val gateKey = keyOf("fukuii P7 pool gate")
  private val Gate = Address(gateKey)
  private val OtherDigest = ByteString(crypto.kec256("a digest anyone can reuse".getBytes))

  type State = Map[Address, (Account, Option[ByteString])]

  private def withCode(hex: String, balance: BigInt = Rich): (Account, Option[ByteString]) =
    (Account(balance = UInt256(balance), codeHash = CodeHash(crypto.kec256(code(hex)))), Some(code(hex)))

  private val expiryVerifier: (Account, Option[ByteString]) = withCode(
    Hex.toHexString(FramePoolAdmission.ExpiryVerifierCode.toArray),
    balance = 0
  )

  /** Wallet `i`'s address. */
  private def wallet(i: Int): Address = Address(BigInt(0xa11e700) + i)

  /** A wallet's frame tx: a secp256k1 proof by the wallet's own fixed key, `before` (an expiry frame), then
    * `self_verify` run by the wallet's code, then `after` (the body).
    */
  private def walletTx(
      i: Int,
      tip: BigInt = 2 * Gwei,
      before: Seq[Frame] = Nil,
      maxFee: BigInt = Gwei * 1_000_000,
      after: Seq[Frame] = Seq(call())
  ): FrameTransaction =
    signed(
      keyOf(s"fukuii P7 wallet $i proof"),
      chainId,
      (before :+ selfVerify(exec = 60_000)) ++ after,
      sender = Some(wallet(i)),
      tip = tip,
      maxFee = maxFee
    )

  /** Wallet code that recovers the signer from its signature over `digest` (the tx's own signature hash by default),
    * ignores the result, and approves.
    */
  private def recovering(tx: FrameTransaction, digest: Option[ByteString] = None): String =
    ecRecoverCode(digest.getOrElse(FrameTransaction.signatureHash(tx)), signerKey) + Approve

  /** Wallet code that recovers [[Gate]] over [[OtherDigest]] and, only if that returned a word (the code check passed
    * Gate), recovers the signer over `digest` too; then approves. Gate adopting or dropping code changes what the
    * prefix recovers, and so its signer uses, at a head.
    */
  private def gated(digest: ByteString): String =
    val first = ecRecoverCode(OtherDigest, gateKey)
    val rest = ecRecoverCode(digest, signerKey)
    // RETURNDATASIZE ISZERO PUSH2 <dest> JUMPI <rest> JUMPDEST: 6 bytes before `rest`
    val dest = first.length / 2 + 6 + rest.length / 2
    first + f"3d1561$dest%04x57" + rest + "5b" + Approve

  /** The state where wallet `i` of each `(i, tx, code)` holds its code, with the expiry verifier and `extra`. */
  private def stateOf(wallets: Seq[(Int, String)], extra: State = Map.empty): State =
    wallets.map { case (i, c) => wallet(i) -> withCode(c) }.toMap +
      (FrameTransaction.ExpiryVerifier -> expiryVerifier) ++ extra

  def poolConfig: TxPoolConfig = new TxPoolConfig:
    override val txPoolSize: Int = 300
    override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val frameSigners: FrameSignerConfig = FrameSignerConfig(sigHashShare = 2, otherDigestShare = 1)

  /** An execution context whose tasks run only when the test says, on the test's thread (a held revalidation batch). */
  final class Manual:
    private val queued = new java.util.concurrent.ConcurrentLinkedQueue[Runnable]()
    val ec: ExecutionContext = new ExecutionContext:
      def execute(r: Runnable): Unit = queued.add(r)
      def reportFailure(t: Throwable): Unit = ()
    def pending: Int = queued.size
    def runNext(): Unit = queued.poll().run()

  /** A pool for `cfg` over `state` at the head, with the node's prefix simulator; `revalidation`, if given, the
    * revalidation's execution context.
    */
  class Pool(
      state: State,
      cfg: BlockchainConfig = bogota,
      frameSlots: Int = PendingTransactionsManager.FrameSlots,
      revalidation: ExecutionContext = null
  ):
    given BlockchainConfig = cfg
    private val stateStorage = StateStorage.createTestStateStorage(EphemDataSource())._1
    private val codeStorage = new EvmCodeStorage(EphemDataSource())

    private def blockOver(s: State, number: BigInt, ts: Long): Block =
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
        ethHead.copy(
          number = BlockNumber(number),
          unixTimestamp = Timestamp(ts),
          stateRoot = TrieRoot(ByteString(root)),
          // each head a child of the last, so that a batch's head is on the chain of a newer one
          parentHash = Option(best).map(_.header.hash).getOrElse(ethHead.parentHash)
        ),
        BlockBody.empty
      )

    @volatile private var best: Block = null
    best = blockOver(state, ethHead.number.value, headTs)
    val reader: BlockchainReader = new BlockchainReader(null, null, null, stateStorage, null, null, null, null):
      override def getBestBlockHeader: Option[BlockHeader] = Some(best.header)
      override def getBestBlock: Option[Block] = Some(best)
    val simulator = new FramePrefixSimulator(reader, codeStorage)
    val metrics = new TxPoolMetrics
    val ref: ActorRef[Command] = spawn(
      PendingTransactionsManager(
        poolConfig,
        createTestProbe[PeerManagerActor.Command]().ref,
        createTestProbe[NetworkPeerManagerActor.Command]().ref,
        createTestProbe[PeerEventBusActor.Command]().ref,
        spawn(Topic[NewPendingTransaction](s"pending-${java.util.UUID.randomUUID()}")),
        blockchainReader = reader,
        stateStorage = stateStorage,
        chainConfig = cfg,
        metrics = metrics,
        codeByHash = hash => codeStorage.get(hash.value),
        framePrefixSimulator = Some(simulator),
        frameSlots = frameSlots,
        frameRevalidationExecutor = Option(revalidation)
      )
    )

    def head: BlockHeader = best.header

    /** eth_sendRawTransaction's path (`EthTxService`): local admission at the head the RPC read (`at`, the pool's head
      * unless given), then the pool's decision, with the dependency set the admission's simulation recorded.
      */
    def submit(tx: FrameTransaction, at: BlockHeader = head): Either[Rejection, Unit] =
      TxAdmission
        .admitLocal(
          SignedTransaction(tx),
          None,
          at,
          reader.accountAt(at, _),
          hash => codeStorage.get(hash.value),
          Some(simulator)
        )
        .flatMap { a =>
          val probe = createTestProbe[Either[Rejection, Unit]]()
          ref ! SubmitLocalTransaction(
            SignedTransaction(tx),
            a.sender,
            a.account,
            at,
            None,
            probe.ref,
            a.frameDependencies
          )
          probe.receiveMessage(5.seconds)
        }

    /** A new head over `next`, whose block held `included`; returns once the pool has processed it. */
    def moveTo(next: State, included: Seq[FrameTransaction] = Nil): Unit =
      best = blockOver(next, best.header.number.value + 1, best.header.unixTimestamp.toLong + 12)
      ref ! HeadReset(if included.isEmpty then Nil else Seq(included.map(SignedTransaction(_))), Nil)
      settled()

    /** A reorganisation onto a head over `next` that takes `reinject` back. */
    def reorgTo(next: State, reinject: Seq[FrameTransaction]): Unit =
      best = blockOver(next, best.header.number.value + 1, best.header.unixTimestamp.toLong + 12)
      ref ! HeadReset(Nil, reinject.map(SignedTransaction(_)))
      settled()

    /** A new head over `next` that takes `reinject` back, without waiting for its revalidation. */
    def moveHeld(next: State, reinject: Seq[FrameTransaction] = Nil): Unit =
      best = blockOver(next, best.header.number.value + 1, best.header.unixTimestamp.toLong + 12)
      ref ! HeadReset(Nil, reinject.map(SignedTransaction(_)))
      bookkeeping

    /** Wait until the head's frame revalidation, run off the actor since B-858 S5, has been applied. */
    def settled(): Unit = eventually(bookkeeping.revalidating shouldBe false)

    def pooled: Set[SignedTransaction] =
      val probe = createTestProbe[PendingTransactionsResponse]()
      ref ! GetPendingTransactionsReq(probe.ref)
      probe.receiveMessage(5.seconds).pendingTransactions.map(_.stx.tx).toSet

    /** `tx` from a peer (B-858 S3): its claims and its prefix evaluated off the actor, by the pool's own evaluator. */
    def relay(tx: FrameTransaction, peer: String = "p1"): Unit =
      ref ! ProperSignedTransactions(Set(SignedTransactionWithSender(SignedTransaction(tx), tx.sender)), PeerId(peer))

    def holds(txs: FrameTransaction*): Boolean = txs.map(SignedTransaction(_)).toSet.subsetOf(pooled)

    def rejected: Map[String, Long] = metrics.snapshot.rejected

    /** The hashes the pool keeps a dependency set for, and those it counts signer uses for. */
    def bookkeeping: FrameBookkeeping =
      val probe = createTestProbe[FrameBookkeeping]()
      ref ! GetFrameBookkeepingReq(probe.ref)
      probe.receiveMessage(5.seconds)

  private def sigHashFull(signer: Address = Signer) = Left(Rejection.FrameSignerCap(signer, "signature-hash", 2))
  private val otherFull = Left(Rejection.FrameSignerCap(Signer, "other-digest", 1))

  // --- the cap per recovered address, and its release -----------------------------------------------------------------

  "the pool" should "cap the pending txs recovering one signer over their signature hash" taggedAs UnitTest in {
    val txs = (1 to 3).map(walletTx(_))
    val pool = new Pool(stateOf(txs.zipWithIndex.map((tx, i) => (i + 1) -> recovering(tx))))
    pool.submit(txs(0)) shouldBe Right(())
    pool.submit(txs(1)) shouldBe Right(())
    pool.submit(txs(2)) shouldBe sigHashFull()
    pool.rejected.get("FrameSignerCap") shouldBe Some(1L)
    pool.holds(txs(0), txs(1)) shouldBe true
    // a refused submission leaves no dependency set and no signer uses behind (W1)
    val pooledHashes = txs.take(2).map(SignedTransaction(_).hash.value).toSet
    pool.bookkeeping shouldBe FrameBookkeeping(pooledHashes, pooledHashes)
    TxAdmission.dropsPeer(Rejection.FrameSignerCap(Signer, "signature-hash", 2)) shouldBe false
    sigHashFull().value.message shouldBe
      s"in-flight transaction limit reached for recovered signer $Signer (signature-hash share, limit 2)"
  }

  it should "release a tx's count when it is mined" taggedAs UnitTest in {
    val txs = (1 to 3).map(walletTx(_))
    val state = stateOf(txs.zipWithIndex.map((tx, i) => (i + 1) -> recovering(tx)))
    val pool = new Pool(state)
    txs.take(2).foreach(pool.submit(_) shouldBe Right(()))
    pool.moveTo(state, included = Seq(txs(0)))
    pool.submit(txs(2)) shouldBe Right(())
    // and once no frame tx is pooled, nothing is kept for any (the sweep runs at a head with none pooled, too)
    pool.moveTo(state, included = txs.drop(1))
    pool.pooled shouldBe empty
    pool.bookkeeping shouldBe FrameBookkeeping(Set.empty, Set.empty)
  }

  it should "release it when the tx is evicted at a head that invalidates it" taggedAs UnitTest in {
    val txs = (1 to 3).map(walletTx(_))
    val codes = txs.zipWithIndex.map((tx, i) => (i + 1) -> recovering(tx))
    val pool = new Pool(stateOf(codes))
    txs.take(2).foreach(pool.submit(_) shouldBe Right(()))
    // wallet 1's code now reverts
    pool.moveTo(stateOf(codes.updated(0, 1 -> "5f5ffd")))
    pool.holds(txs(0)) shouldBe false
    pool.submit(txs(2)) shouldBe Right(())
  }

  it should "release it when the tx is replaced" taggedAs UnitTest in {
    val txs = (1 to 3).map(walletTx(_))
    val pool = new Pool(stateOf(txs.zipWithIndex.map((tx, i) => (i + 1) -> recovering(tx))))
    txs.take(2).foreach(pool.submit(_) shouldBe Right(()))
    // wallet 1 replaces its tx: the signature hash changes, so its code's recovery is over another digest now
    val replacement = walletTx(1, tip = 3 * Gwei, maxFee = Gwei * 2_000_000)
    pool.submit(replacement) shouldBe Right(())
    pool.holds(txs(0)) shouldBe false
    pool.submit(txs(2)) shouldBe Right(())
  }

  it should "pool a peer's tx whose prefix runs code with the set its job recorded, and cap its signer as a local one's (B-858 S3)" taggedAs UnitTest in {
    val txs = (1 to 3).map(walletTx(_))
    val pool = new Pool(stateOf(txs.zipWithIndex.map((tx, i) => (i + 1) -> recovering(tx))))
    pool.relay(txs(0))
    eventually(pool.holds(txs(0)) shouldBe true)
    // simulated once, in its job, off the actor; the set kept is the job's, at the pool's head
    pool.simulator.simulations shouldBe 1L
    pool.bookkeeping.dependencies should contain(SignedTransaction(txs(0)).hash.value)
    pool.submit(txs(1)) shouldBe Right(())
    // the signer's share is full: a peer's third is refused by the cap, and leaves no set behind
    pool.relay(txs(2))
    eventually(pool.rejected.get("FrameSignerCap") shouldBe Some(1L))
    pool.holds(txs(2)) shouldBe false
    pool.bookkeeping.dependencies should not contain SignedTransaction(txs(2)).hash.value
  }

  it should "not count a peer's replacement against its own predecessor's uses (B-889)" taggedAs UnitTest in {
    // wallet 1's code recovers the signer over a digest anyone can reuse: the other-digest share, of one here
    val first = walletTx(1)
    val pool = new Pool(stateOf(Seq(1 -> recovering(first, Some(OtherDigest)))))
    pool.submit(first) shouldBe Right(())
    // its replacement recovers the same signer the same way, and ranks below it (it has an expiry), so the full share
    // could not make room for it by evicting the tx it replaces: only the credit admits it
    val replacement =
      walletTx(1, tip = 3 * Gwei, maxFee = Gwei * 1_100_000, before = Seq(expiry(headTs + 100)))
    pool.relay(replacement)
    eventually(pool.holds(replacement) shouldBe true)
    pool.holds(first) shouldBe false
    pool.rejected shouldBe empty
    // the replaced tx's set and uses went with it; the replacement's are its job's
    val hash = SignedTransaction(replacement).hash.value
    pool.bookkeeping shouldBe FrameBookkeeping(Set(hash), Set(hash))
  }

  it should "release it when the tx expires" taggedAs UnitTest in {
    val expiring = walletTx(1, before = Seq(expiry(headTs + 5)))
    val txs = Seq(expiring, walletTx(2), walletTx(3))
    val state = stateOf(txs.zipWithIndex.map((tx, i) => (i + 1) -> recovering(tx)))
    val pool = new Pool(state)
    txs.take(2).foreach(pool.submit(_) shouldBe Right(()))
    pool.submit(txs(2)) shouldBe sigHashFull()
    pool.moveTo(state) // 12 seconds later: past the deadline
    pool.holds(expiring) shouldBe false
    pool.rejected.get("FrameExpired") shouldBe Some(1L)
    pool.submit(txs(2)) shouldBe Right(())
  }

  it should "count a tx a reorganisation takes back, and refuse it when the share is full" taggedAs UnitTest in {
    val txs = (1 to 4).map(walletTx(_))
    val state = stateOf(txs.zipWithIndex.map((tx, i) => (i + 1) -> recovering(tx)))
    val pool = new Pool(state)
    txs.take(2).foreach(pool.submit(_) shouldBe Right(()))
    pool.reorgTo(state, Seq(txs(2)))
    pool.holds(txs(2)) shouldBe false
    pool.rejected.get("FrameSignerCap") shouldBe Some(1L)
    // the refused one's dependency set, written by its simulation, is not kept (W1)
    pool.bookkeeping.dependencies should not contain SignedTransaction(txs(2)).hash.value
    // and one that fits is taken back, counted: a fourth wallet's own tx is refused after it
    pool.moveTo(state, included = Seq(txs(0)))
    pool.reorgTo(state, Seq(txs(2)))
    pool.holds(txs(1), txs(2)) shouldBe true
    pool.submit(txs(3)) shouldBe sigHashFull()
    pool.rejected.get("FrameSignerCap") shouldBe Some(2L)
  }

  // --- the two shares ---------------------------------------------------------------------------------------------------

  it should "keep the two shares apart: neither fills the other" taggedAs UnitTest in {
    val other = walletTx(1)
    val sig = Seq(walletTx(2), walletTx(3), walletTx(4))
    val other2 = walletTx(5)
    val pool = new Pool(
      stateOf(
        Seq(1 -> recovering(other, Some(OtherDigest)), 5 -> recovering(other2, Some(OtherDigest))) ++
          sig.zipWithIndex.map((tx, i) => (i + 2) -> recovering(tx))
      )
    )
    // the other-digest share (1) full does not touch the reserved share (2)
    pool.submit(other) shouldBe Right(())
    pool.submit(sig(0)) shouldBe Right(())
    pool.submit(sig(1)) shouldBe Right(())
    // the reserved share full refuses a sig-hash recovery, and a full other-digest share an other-digest one at no
    // higher rank
    pool.submit(sig(2)) shouldBe sigHashFull()
    pool.submit(other2) shouldBe otherFull
    pool.holds(other, sig(0), sig(1)) shouldBe true
  }

  it should "let a higher-ranked tx displace the lowest from a full other-digest share, never the reserved one" taggedAs UnitTest in {
    val low = walletTx(1, tip = 2 * Gwei)
    val high = walletTx(2, tip = 5 * Gwei)
    val sig = Seq(walletTx(3, tip = 1 * Gwei), walletTx(4, tip = 1 * Gwei), walletTx(5, tip = 9 * Gwei))
    val pool = new Pool(
      stateOf(
        Seq(1 -> recovering(low, Some(OtherDigest)), 2 -> recovering(high, Some(OtherDigest))) ++
          sig.zipWithIndex.map((tx, i) => (i + 3) -> recovering(tx))
      )
    )
    pool.submit(low) shouldBe Right(())
    pool.submit(high) shouldBe Right(())
    pool.holds(low) shouldBe false
    pool.holds(high) shouldBe true
    pool.rejected.get("FrameSignerCap") shouldBe Some(1L) // the eviction, counted by its reason
    // the reserved share is not for sale: a higher tip is refused there
    pool.submit(sig(0)) shouldBe Right(())
    pool.submit(sig(1)) shouldBe Right(())
    pool.submit(sig(2)) shouldBe sigHashFull()
  }

  // --- pay frames -----------------------------------------------------------------------------------------------------

  private val Paymaster1 = Address(Hex.decode("00000000000000000000000000000000000009a7"))
  private val Paymaster2 = Address(Hex.decode("00000000000000000000000000000000000009a8"))

  /** `[proof by k, only_verify, pay to paymaster, call]` from k's address (no code: the default code verifies). */
  private def sponsored(k: AsymmetricCipherKeyPair, paymaster: Address, payExec: BigInt = 10_000): FrameTransaction =
    signedBy(Seq(k), chainId, onlyVerifyThenPay(paymaster, payExec) :+ call())

  it should "count a pay frame's recoveries per paymaster, apart from the other frames'" taggedAs UnitTest in {
    val (k1, k2) = (keyOf("fukuii P7 sponsor 1"), keyOf("fukuii P7 sponsor 2"))
    val viaPm1 = sponsored(k1, Paymaster1)
    val viaPm2 = sponsored(k2, Paymaster2)
    val fromWallet = walletTx(1)
    val pmCode = ecRecoverCode(OtherDigest, signerKey) + ApprovePayment
    val pool = new Pool(
      stateOf(
        Seq(1 -> recovering(fromWallet, Some(OtherDigest))),
        Map(
          Address(k1) -> (Account(balance = UInt256(Rich)), None),
          Address(k2) -> (Account(balance = UInt256(Rich)), None),
          Paymaster1 -> withCode(pmCode),
          Paymaster2 -> withCode(pmCode)
        )
      )
    )
    // the pay-frame other-digest tally (1) holds Paymaster1; the wallet's own recovery is in the other frames' tally
    pool.submit(viaPm1) shouldBe Right(())
    pool.submit(fromWallet) shouldBe Right(())
    // a second paymaster recovering the same signer: the pay tally is full (equal rank, nothing displaced)
    pool.submit(viaPm2) shouldBe Left(Rejection.FrameSignerCap(Signer, "pay-frame other-digest", 1))
    pool.holds(viaPm1, fromWallet) shouldBe true
  }

  it should "count a recovery the paymaster's code makes through a helper it calls in the paymaster's tally" taggedAs UnitTest in {
    val (k1, k2) = (keyOf("fukuii P7 sponsor 1"), keyOf("fukuii P7 sponsor 2"))
    // the relay call and the recovery's code check cost more than the 10,000 the other pay frames get: run out of gas
    // in the nested call and the trace rule refuses the prefix ("out of gas in nested call")
    val viaPm1 = sponsored(k1, Paymaster1, payExec = 40_000)
    val viaPm2 = sponsored(k2, Paymaster2, payExec = 40_000)
    val fromWallet = walletTx(1)
    val Relay = Address(Hex.decode("0000000000000000000000000000000000000e1a"))
    // the paymaster STATICCALLs the relay, whose code recovers the signer (depth 2, inside the pay frame)
    val pmCode = s"5f5f5f5f73${Hex.toHexString(Relay.toArray)}5afa50" + ApprovePayment
    val pool = new Pool(
      stateOf(
        Seq(1 -> recovering(fromWallet, Some(OtherDigest))),
        Map(
          Address(k1) -> (Account(balance = UInt256(Rich)), None),
          Address(k2) -> (Account(balance = UInt256(Rich)), None),
          Relay -> withCode(ecRecoverCode(OtherDigest, signerKey) + "00"),
          Paymaster1 -> withCode(pmCode),
          Paymaster2 -> withCode(pmCode)
        )
      )
    )
    pool.submit(viaPm1) shouldBe Right(())
    // the wallet's own recovery is in the other frames' tally, which the relayed one did not fill
    pool.submit(fromWallet) shouldBe Right(())
    pool.submit(viaPm2) shouldBe Left(Rejection.FrameSignerCap(Signer, "pay-frame other-digest", 1))
    pool.holds(viaPm1, fromWallet) shouldBe true
  }

  // --- revalidation by code class ---------------------------------------------------------------------------------------

  it should "re-simulate at a head only when a signer's class changed, either way" taggedAs UnitTest in {
    val tx = walletTx(1)
    def state(signer: Option[(Account, Option[ByteString])]) =
      stateOf(Seq(1 -> recovering(tx)), signer.map(Signer -> _).toMap)
    val pool = new Pool(state(None))
    pool.submit(tx) shouldBe Right(())
    pool.simulator.simulations shouldBe 1L // local admission's
    // nothing it recorded changed: not re-simulated (before slice P7 a prefix that called ECRECOVER ran at every head)
    pool.moveTo(state(None))
    pool.simulator.simulations shouldBe 1L
    // the signer touched, class unchanged: a balance, then an EIP-7702 delegation
    pool.moveTo(state(Some((Account(balance = UInt256(7)), None))))
    pool.simulator.simulations shouldBe 1L
    pool.moveTo(state(Some(withCode("ef0100" + Hex.toHexString(Helper.toArray)))))
    pool.simulator.simulations shouldBe 1L
    // permitted to rejected: the signer adopts code. Re-simulated; this wallet ignores the result, so it stays
    pool.moveTo(state(Some(withCode("00"))))
    pool.simulator.simulations shouldBe 2L
    // other code, still rejected: not re-simulated
    pool.moveTo(state(Some(withCode("5f00"))))
    pool.simulator.simulations shouldBe 2L
    // rejected to permitted: the code is gone (a reorganisation back)
    pool.moveTo(state(None))
    pool.simulator.simulations shouldBe 3L
    pool.holds(tx) shouldBe true
  }

  it should "evict a tx whose prefix depends on the signer's class, when the class changes" taggedAs UnitTest in {
    val tx = walletTx(1)
    // the wallet approves only if ECRECOVER returned a word, else reverts:
    // RETURNDATASIZE PUSH1 32 EQ PUSH1 <dest> JUMPI PUSH0 PUSH0 REVERT JUMPDEST APPROVE
    val prefix = ecRecoverCode(FrameTransaction.signatureHash(tx), signerKey)
    val dest = prefix.length / 2 + 10
    val walletCode = prefix + f"3d60201460$dest%02x575f5ffd5b" + Approve
    val pool = new Pool(stateOf(Seq(1 -> walletCode)))
    pool.submit(tx) shouldBe Right(())
    pool.moveTo(stateOf(Seq(1 -> walletCode), Map(Signer -> withCode("00"))))
    pool.holds(tx) shouldBe false
    pool.rejected.get("FramePrefixInvalid") shouldBe Some(1L)
  }

  it should "refuse retryably a set admitted at an older RPC head that the pool's head changed (N-W1)" taggedAs UnitTest in {
    val tx = walletTx(1)
    // the wallet approves only if ECRECOVER returned a word (as in the test above)
    val prefix = ecRecoverCode(FrameTransaction.signatureHash(tx), signerKey)
    val dest = prefix.length / 2 + 10
    val walletCode = prefix + f"3d60201460$dest%02x575f5ffd5b" + Approve
    val pool = new Pool(stateOf(Seq(1 -> walletCode)))
    val rpcHead = pool.head
    // the pool moves on: the signer adopts code
    val adopted = stateOf(Seq(1 -> walletCode), Map(Signer -> withCode("00")))
    pool.moveTo(adopted)
    // the RPC admitted the tx at the head it read, where the signer had no code: its set no longer holds at the
    // pool's head, and the pool does not simulate it again on its actor (B-858 S3, beacon's N-W1)
    pool.submit(tx, at = rpcHead).left.map(_.getClass.getSimpleName) shouldBe Left("FrameRetry")
    pool.simulator.simulations shouldBe 1L
    pool.holds(tx) shouldBe false
    pool.bookkeeping.dependencies should not contain SignedTransaction(tx).hash.value
  }

  it should "take a set admitted at an older RPC head that the pool's head left unchanged (N-W1)" taggedAs UnitTest in {
    val tx = walletTx(1)
    val prefix = ecRecoverCode(FrameTransaction.signatureHash(tx), signerKey)
    val dest = prefix.length / 2 + 10
    val walletCode = prefix + f"3d60201460$dest%02x575f5ffd5b" + Approve
    val state = stateOf(Seq(1 -> walletCode))
    val pool = new Pool(state)
    val rpcHead = pool.head
    pool.moveTo(state)
    pool.head should not be rpcHead
    pool.submit(tx, at = rpcHead) shouldBe Right(())
    pool.simulator.simulations shouldBe 1L
    pool.holds(tx) shouldBe true
    pool.bookkeeping.dependencies should contain(SignedTransaction(tx).hash.value)
  }

  // --- a head's overflow, and one admission's victims ------------------------------------------------------------------

  /** Wallet 1 recovers the signer over the other digest; wallet 2 only once [[Gate]] has no code. A head where Gate
    * drops its code re-simulates wallet 2 alone, which then needs room in the signer's other-digest share (1), held by
    * wallet 1.
    */
  private def gateScenario(tip1: BigInt, tip2: BigInt) =
    val (one, two) = (walletTx(1, tip = tip1), walletTx(2, tip = tip2))
    val codes = Seq(1 -> recovering(one, Some(OtherDigest)), 2 -> gated(OtherDigest))
    val pool = new Pool(stateOf(codes, Map(Gate -> withCode("00"))))
    pool.submit(one) shouldBe Right(())
    pool.submit(two) shouldBe Right(()) // it recovers only Gate here, whose code the check rejects
    pool.simulator.simulations shouldBe 2L
    pool.moveTo(stateOf(codes))
    // Gate's class changed (rejected to permitted): wallet 2 re-simulated, wallet 1 not
    pool.simulator.simulations shouldBe 3L
    (pool, one, two)

  it should "evict at a head the lowest-ranked tx a re-simulation pushed past a share" taggedAs UnitTest in {
    val (pool, one, two) = gateScenario(tip1 = 2 * Gwei, tip2 = 5 * Gwei)
    // wallet 2 outranks the incumbent: wallet 1 leaves, counted by the tally it overran
    pool.holds(one) shouldBe false
    pool.holds(two) shouldBe true
    pool.rejected.get("FrameSignerCap") shouldBe Some(1L)
    pool.bookkeeping.signerUses shouldBe Set(SignedTransaction(two).hash.value)
  }

  it should "on equal rank at a head, keep the tx that held its uses before it" taggedAs UnitTest in {
    val (pool, one, two) = gateScenario(tip1 = 2 * Gwei, tip2 = 2 * Gwei)
    // equal rank: wallet 1 held the share before this head, wallet 2 gained its use by re-simulation, whatever the
    // hashes are
    pool.holds(one) shouldBe true
    pool.holds(two) shouldBe false
    pool.rejected.get("FrameSignerCap") shouldBe Some(1L)
  }

  it should "not count as an incumbent at a head a tx pooled after that head's batch was snapshotted (B-858 review W1)" taggedAs UnitTest in {
    val two = walletTx(2)
    // a newcomer of equal rank whose hash is below wallet 2's: on a tie neither held, the higher hash stays
    val (i, newcomer) = (3 to 40).iterator
      .map(i => i -> walletTx(i))
      .find((_, tx) =>
        java.util.Arrays.compareUnsigned(
          SignedTransaction(tx).hash.value.toArray,
          SignedTransaction(two).hash.value.toArray
        ) < 0
      )
      .getOrElse(fail("no newcomer hashes below wallet 2's"))
    val codes = Seq(2 -> gated(OtherDigest), i -> recovering(newcomer, Some(OtherDigest)))
    val manual = new Manual
    val pool = new Pool(stateOf(codes, Map(Gate -> withCode("00"))), revalidation = manual.ec)
    pool.submit(two) shouldBe Right(()) // it recovers only Gate here
    // head A: Gate permitted, so A's batch will re-simulate wallet 2, which then recovers Signer too
    pool.moveHeld(stateOf(codes))
    eventually(manual.pending shouldBe 1)
    // head B, A's child, takes the newcomer back while A's batch is out: Signer's other-digest share (1) has room
    pool.moveHeld(stateOf(codes), reinject = Seq(newcomer))
    pool.holds(two, newcomer) shouldBe true
    // A's batch applies: wallet 2 and the newcomer tie for one place. The newcomer did not hold it when A's batch
    // was snapshotted, so the hash decides: wallet 2 stays
    manual.runNext()
    eventually(manual.pending shouldBe 1) // B's batch
    manual.runNext()
    pool.settled()
    pool.holds(two) shouldBe true
    pool.holds(newcomer) shouldBe false
    pool.rejected.get("FrameSignerCap") shouldBe Some(1L)
  }

  it should "admit all or nothing: a tally that would give up a victim evicts nothing when a later one refuses" taggedAs UnitTest in {
    // the tallies are taken in address order: the first signer's other-digest share is full of a lower-ranked tx, the
    // second's signature-hash share is full
    val (firstKey, secondKey) =
      if Signer.toUnprefixedString < Gate.toUnprefixedString then (signerKey, gateKey) else (gateKey, signerKey)
    val low = walletTx(1, tip = 1 * Gwei)
    val sigs = Seq(walletTx(2, tip = 1 * Gwei), walletTx(3, tip = 1 * Gwei))
    val newcomer = walletTx(4, tip = 9 * Gwei)
    def sigHashOf(tx: FrameTransaction) = FrameTransaction.signatureHash(tx)
    val pool = new Pool(
      stateOf(
        Seq(1 -> (ecRecoverCode(OtherDigest, firstKey) + Approve)) ++
          sigs.zipWithIndex.map((tx, i) => (i + 2) -> (ecRecoverCode(sigHashOf(tx), secondKey) + Approve)) :+
          (4 -> (ecRecoverCode(OtherDigest, firstKey) + ecRecoverCode(sigHashOf(newcomer), secondKey) + Approve))
      )
    )
    pool.submit(low) shouldBe Right(())
    sigs.foreach(pool.submit(_) shouldBe Right(()))
    pool.submit(newcomer) shouldBe sigHashFull(Address(secondKey))
    // nothing evicted: the refusal is the only count, and every pooled tx stays
    pool.holds(low +: sigs*) shouldBe true
    pool.rejected.get("FrameSignerCap") shouldBe Some(1L)
    pool.bookkeeping.dependencies should not contain SignedTransaction(newcomer).hash.value
  }

  it should "not count a signer victim again for room: one admission evicts each tx once, for its own reason" taggedAs UnitTest in {
    // three slots: the signer's other-digest share (1) held by `held` (tip 3); two plain wallets (tips 1 and 2). The
    // newcomer (ranked above all three, two slots) displaces `held` from the share, and then needs one slot more, not two: the room
    // `held` leaves is counted, so only the lowest plain wallet goes ("leaving")
    val held = walletTx(1, tip = 3 * Gwei)
    val lowest = walletTx(2, tip = 1 * Gwei)
    val middle = walletTx(3, tip = 2 * Gwei)
    // 40,000 bytes of calldata: two slots of FrameSlotSize; the limit covers any calldata floor (EIP-7623, EIP-7976)
    val big = Frame(Frame.ModeSender, 0, Some(Address(0x42)), 3_000_000, 0, 0, ByteString(new Array[Byte](40_000)))
    // EIP-8141 "Fee budget": `tip` is the transaction's whole priority fee, divided by its max gas to rank it, and
    // `max_fee` must cover max gas at the base fee: the newcomer's 3.2 M gas needs both scaled up to outrank `held`
    val newcomer = walletTx(4, tip = 1_000 * Gwei, maxFee = Gwei * 1_000_000_000, after = Seq(big))
    val pool = new Pool(
      stateOf(
        Seq(
          1 -> recovering(held, Some(OtherDigest)),
          2 -> Approve,
          3 -> Approve,
          4 -> recovering(newcomer, Some(OtherDigest))
        )
      ),
      frameSlots = 3
    )
    Seq(held, lowest, middle).foreach(pool.submit(_) shouldBe Right(()))
    pool.submit(newcomer) shouldBe Right(())
    pool.holds(newcomer, middle) shouldBe true
    pool.holds(held) shouldBe false
    pool.holds(lowest) shouldBe false
    pool.rejected.get("FrameSignerCap") shouldBe Some(1L)
    pool.rejected.get("FrameCapacityUnderpriced") shouldBe Some(1L)
  }

  // --- the policy alone -------------------------------------------------------------------------------------------------

  "FrameSignerLimit" should "count a pay tally once per paymaster, not once per tx" taggedAs UnitTest in {
    val config = FrameSignerConfig(sigHashShare = 2, otherDigestShare = 1)
    def pooled(i: Int, pm: Address) =
      val tx = walletTx(i)
      FrameSignerLimit.Pooled(
        ByteString(crypto.kec256(Array(i.toByte))),
        wallet(i),
        Set(SignerUse(Signer, Share.OtherDigest, Some(pm))),
        tx
      )
    val held = Seq(pooled(1, Paymaster1), pooled(2, Paymaster1))
    val newcomer = walletTx(3)
    def admit(pm: Address) = FrameSignerLimit.admission(
      ByteString(crypto.kec256(Array(3.toByte))),
      wallet(3),
      Set(SignerUse(Signer, Share.OtherDigest, Some(pm))),
      newcomer,
      held,
      Gwei,
      config
    )
    admit(Paymaster1) shouldBe Right(Nil)
    admit(Paymaster2) shouldBe Left(Rejection.FrameSignerCap(Signer, "pay-frame other-digest", 1))
    // at a head both of Paymaster1's are one unit, and nothing overflows
    FrameSignerLimit.overflow(held, Gwei, config) shouldBe Nil
  }

  it should "keep the highest-ranked at a head, and evict the rest with the tally they overran" taggedAs UnitTest in {
    val config = FrameSignerConfig(sigHashShare = 2, otherDigestShare = 1)
    val txs = Seq(walletTx(1, tip = 3 * Gwei), walletTx(2, tip = 1 * Gwei), walletTx(3, tip = 2 * Gwei))
    val pooled = txs.zipWithIndex.map { (tx, i) =>
      FrameSignerLimit.Pooled(
        ByteString(crypto.kec256(Array(i.toByte))),
        wallet(i + 1),
        Set(SignerUse(Signer, Share.SigHash, None)),
        tx
      )
    }
    FrameSignerLimit.overflow(pooled, Gwei, config) shouldBe
      Seq(pooled(1).hash -> Rejection.FrameSignerCap(Signer, "signature-hash", 2))
  }

  it should "on equal rank, keep the tx that held its uses before the head, and only then decide by hash" taggedAs UnitTest in {
    val config = FrameSignerConfig(sigHashShare = 2, otherDigestShare = 1)
    val use = Set(SignerUse(Signer, Share.OtherDigest, None))
    val tx = walletTx(1) // one tx for both: equal rank
    val lowHash = FrameSignerLimit.Pooled(ByteString(Array.fill[Byte](32)(1)), wallet(1), use, tx)
    val highHash = FrameSignerLimit.Pooled(ByteString(Array.fill[Byte](32)(2)), wallet(2), use, tx)
    // no history: the higher hash keeps the other-digest share
    FrameSignerLimit.overflow(Seq(lowHash, highHash), Gwei, config) shouldBe Seq(lowHash.hash -> otherFull.value)
    // the lower hash held it before this head, the higher gained it by re-simulation: the incumbent keeps it
    FrameSignerLimit.overflow(
      Seq(lowHash, highHash),
      Gwei,
      config,
      before = Map(lowHash.hash -> use, highHash.hash -> Set.empty)
    ) shouldBe Seq(highHash.hash -> otherFull.value)
    // and a pay tally overflows by paymaster, the same way
    val payUse = (pm: Address) => Set(SignerUse(Signer, Share.OtherDigest, Some(pm)))
    FrameSignerLimit.overflow(
      Seq(lowHash.copy(uses = payUse(Paymaster1)), highHash.copy(uses = payUse(Paymaster2))),
      Gwei,
      config
    ) shouldBe Seq(lowHash.hash -> Rejection.FrameSignerCap(Signer, "pay-frame other-digest", 1))
  }

  it should "refuse a newcomer with no victims when any of its tallies refuses" taggedAs UnitTest in {
    val config = FrameSignerConfig(sigHashShare = 2, otherDigestShare = 1)
    val (first, second) = if Signer.toUnprefixedString < Gate.toUnprefixedString then (Signer, Gate) else (Gate, Signer)
    def pooled(i: Int, uses: Set[SignerUse]) =
      FrameSignerLimit.Pooled(ByteString(crypto.kec256(Array(i.toByte))), wallet(i), uses, walletTx(i, tip = Gwei))
    val low = pooled(1, Set(SignerUse(first, Share.OtherDigest, None)))
    val sigs = Seq(2, 3).map(pooled(_, Set(SignerUse(second, Share.SigHash, None))))
    def admit(uses: Set[SignerUse]) = FrameSignerLimit.admission(
      ByteString(crypto.kec256(Array(4.toByte))),
      wallet(4),
      uses,
      walletTx(4, tip = 9 * Gwei),
      low +: sigs,
      Gwei,
      config
    )
    val firstOther = SignerUse(first, Share.OtherDigest, None)
    // alone, the first tally gives up `low`
    admit(Set(firstOther)) shouldBe Right(Seq(low.hash -> Rejection.FrameSignerCap(first, "other-digest", 1)))
    // with the second, full, the newcomer is refused and the victim chosen in the first tally is dropped
    admit(Set(firstOther, SignerUse(second, Share.SigHash, None))) shouldBe
      Left(Rejection.FrameSignerCap(second, "signature-hash", 2))
  }

  "FrameSignerConfig" should "read txPool.frame-signers, default what it leaves out, and refuse a share split the EIP forbids" taggedAs UnitTest in {
    FrameSignerConfig(ConfigFactory.parseString("x = 1")) shouldBe FrameSignerConfig.Default
    FrameSignerConfig.Default shouldBe FrameSignerConfig(16, 4)
    FrameSignerConfig(ConfigFactory.parseString("frame-signers { other-digest-share = 2 }")) shouldBe
      FrameSignerConfig(16, 2)
    an[IllegalArgumentException] should be thrownBy FrameSignerConfig(4, 4)
    an[IllegalArgumentException] should be thrownBy FrameSignerConfig(4, 0)
    // the shipped base configuration carries the defaults
    TxPoolConfig(ConfigFactory.load().getConfig("fukuii")).frameSigners shouldBe FrameSignerConfig.Default
  }

  // --- chains without Bogotá --------------------------------------------------------------------------------------------

  "the pool on shipped Sepolia" should "refuse a wallet's frame tx at the type gate, as before" taggedAs UnitTest in {
    val tx = walletTx(1)
    new Pool(stateOf(Seq(1 -> recovering(tx))), sepolia).submit(tx) shouldBe Left(
      Rejection.TypeNotSupported(6, "Bogota")
    )
  }
