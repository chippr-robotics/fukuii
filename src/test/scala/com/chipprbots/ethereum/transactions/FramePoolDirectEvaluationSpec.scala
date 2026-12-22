package com.chipprbots.ethereum.transactions

import java.net.InetSocketAddress

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Timeouts
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.jsonrpc.NewPendingTransaction
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.defaultByteArraySerializable
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.network.handshaker.Handshaker.HandshakeResult
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.BlobSidecarFixtures.shapeOnlyV1
import com.chipprbots.ethereum.transactions.FrameTestTxs.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.TxPoolConfig
import com.chipprbots.ethereum.vm.EvmConfig

/** Spec 033 T007 slice P3: the pool takes EIP-8141 frame transactions (EIP-8141 @ 2a8d5a46 "Mempool") whose validation
  * prefix it can evaluate directly — protocol-verifier proof frames, an optional canonical expiry frame and the
  * sender's `self_verify` by the default code, on a sender without code that pays for itself — from local submission,
  * one pending per sender, and drops them at a new head that makes them invalid. Slice P4 (T009): it takes a blob-less
  * one from a peer through the same admission, announces and serves what it admits, fetches an announced type-6 hash
  * only while type 6 is active, and neither drops the peer for a refusal nor fetches a refused or evicted hash again.
  * On a chain without Bogotá nothing changes: shipped Sepolia and Mordor refuse type 0x06 from RPC and from a peer with
  * the rejection they gave before, and fetch no type-6 hash.
  */
class FramePoolDirectEvaluationSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with Eventually
    with SecureRandomBuilder:

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 5.seconds, interval = 20.millis)

  private val shipped = ConfigFactory.load()
  private def chain(name: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(shipped.getConfig(s"fukuii.blockchains.$name"))
  private val sepolia: BlockchainConfig = chain("sepolia")
  private val mordor: BlockchainConfig = chain("mordor")

  private val amsterdamTs: Long =
    sepolia.forkTimestamps.amsterdamTimestamp.getOrElse(fail("Sepolia's amsterdam-timestamp is not configured"))
  private val bogotaTs: Long = amsterdamTs + 1_000

  /** Sepolia with Bogotá scheduled after its Amsterdam. */
  private val bogota: BlockchainConfig =
    sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(bogotaTs)))
  private val chainId: BigInt = sepolia.chainId.value

  private val Rich = BigInt(10).pow(24)
  private val headTs: Long = bogotaTs + 12

  private val ethHead: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
    number = BlockNumber(9_000_000),
    unixTimestamp = Timestamp(headTs),
    gasLimit = GasAmount(60_000_000),
    extraFields = HefPostOlympia(Gwei)
  )
  private val amsterdamHead: BlockHeader = ethHead.copy(unixTimestamp = Timestamp(amsterdamTs + 12))
  private val mordorHead: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(10_000_000))

  private def newKey(): AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)

  private def funded(nonce: BigInt = 0, balance: BigInt = Rich, code: Option[ByteString] = None): Account =
    Account(
      nonce = UInt256(nonce),
      balance = UInt256(balance),
      codeHash = code.map(c => CodeHash(crypto.kec256(c))).getOrElse(Account.EmptyCodeHash)
    )

  /** The canonical expiry verifier, deployed (its code hash is what the pool reads). */
  private val expiryVerifier: Account =
    Account(codeHash = FramePoolAdmission.ExpiryVerifierCodeHash, nonce = UInt256(1))

  private def selfRelay(k: AsymmetricCipherKeyPair, nonce: BigInt = 0, before: Seq[Frame] = Nil): FrameTransaction =
    signed(k, chainId, before ++ Seq(selfVerify(), call()), nonce = nonce)

  /** TxAdmission.validateLocal, the path of eth_sendRawTransaction, at `head` over `accounts`. */
  private def local(
      tx: FrameTransaction,
      accounts: Map[Address, Account],
      head: BlockHeader = ethHead
  )(using BlockchainConfig): Either[Rejection, Address] =
    TxAdmission.validateLocal(SignedTransaction(tx), None, head, accounts.get, _ => None).map(_._1)

  // --- local admission: the type gate ---------------------------------------------------------------------------

  "type 0x06" should "be active in the pool at a Bogotá head, and nowhere on shipped Sepolia or Mordor" taggedAs UnitTest in {
    TxTypeGate.activeTypes(ForkPoint.admission(ethHead)(using bogota))(using bogota) should contain(
      FrameTransaction.Type
    )
    TxTypeGate.activeTypes(ForkPoint.admission(ethHead)(using sepolia))(using sepolia) should not contain
      FrameTransaction.Type
    TxTypeGate.activeTypes(ForkPoint.admission(mordorHead)(using mordor))(using mordor) should not contain
      FrameTransaction.Type
  }

  it should "be refused from RPC on shipped Sepolia and Mordor with the rejection they gave before" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    locally {
      given BlockchainConfig = sepolia
      local(selfRelay(k), accounts, ethHead) shouldBe Left(Rejection.TypeNotSupported(6, "Bogota"))
      local(selfRelay(k), accounts, amsterdamHead) shouldBe Left(Rejection.TypeNotSupported(6, "Bogota"))
    }
    locally {
      given BlockchainConfig = mordor
      val tx = signed(k, mordor.chainId.value, Seq(selfVerify(), call()))
      local(tx, accounts, mordorHead) shouldBe Left(Rejection.TypeNotSupported(6, "ETC Fork 2"))
    }
  }

  // --- local admission: direct evaluation ------------------------------------------------------------------------

  "local admission at a Bogotá head" should "admit a self-relay from a funded sender without code" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val k = newKey()
    local(selfRelay(k), Map(Address(k) -> funded())) shouldBe Right(Address(k))
  }

  it should "not compare the tip with max_fee per gas (TipAboveFeeCap is not a frame rule)" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val k = newKey()
    // max_fee / max_gas is about 1.2 gwei here; the tip cap is far above it, as a valid frame tx may have it
    val tx = signed(k, chainId, Seq(selfVerify(), call()), maxFee = 100_000 * Gwei, tip = 1_000 * Gwei)
    TxAdmission.feeCap(tx) should be < TxAdmission.tipCap(tx)
    local(tx, Map(Address(k) -> funded())) shouldBe Right(Address(k))
  }

  it should "take the account's nonce exactly, neither below nor above" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val k = newKey()
    val accounts = Map(Address(k) -> funded(nonce = 3))
    local(selfRelay(k, nonce = 3), accounts) shouldBe Right(Address(k))
    local(selfRelay(k, nonce = 2), accounts) shouldBe Left(Rejection.NonceTooLow(3, 2))
    local(selfRelay(k, nonce = 4), accounts) shouldBe Left(Rejection.NonceTooHigh(3, 4))
  }

  it should "need a balance of max_fee" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val k = newKey()
    val tx = selfRelay(k)
    local(tx, Map(Address(k) -> funded(balance = tx.maxFee))) shouldBe Right(Address(k))
    local(tx, Map(Address(k) -> funded(balance = tx.maxFee - 1))) shouldBe
      Left(Rejection.InsufficientFunds(tx.maxFee - 1, tx.maxFee))
  }

  it should "price gas as EIP-8141 does: no call's intrinsic gas, and each block dimension apart" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    // A proof frame and self_verify only: its derived gas is below what a call with no recipient costs (24,000 at
    // Bogotá), which the stateless filter used to demand of it (tests-hegota-devnet@v0.1.0
    // test_calldata_floor_prices_short_list_edges were refused so)
    val small = signed(k, chainId, Seq(selfVerify(exec = 100)), proofExec = 3_100)
    small.gasLimit.value should be < BigInt(24_000)
    local(small, accounts) shouldBe Right(Address(k))
    // The execution and the state reservation are each held against the gas limit, not their sum
    // (test_block_capacity_reservations[state_reservation_at_limit])
    val tight = ethHead.copy(gasLimit = GasAmount(550_000))
    val stateHeavy = signed(k, chainId, Seq(selfVerify(state = 500_000), call()))
    FrameTransaction.executionReservation(stateHeavy) should be <= BigInt(550_000)
    stateHeavy.gasLimit.value should be > BigInt(550_000)
    local(stateHeavy, accounts, tight) shouldBe Right(Address(k))
    local(stateHeavy, accounts, tight.copy(gasLimit = GasAmount(499_999))) shouldBe
      Left(Rejection.ExceedsBlockGasLimit)
  }

  it should "refuse, saying which slice takes it, what needs more than direct evaluation" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val k = newKey()
    val sender = Address(k)
    val accounts = Map(sender -> funded())
    def slice(tx: FrameTransaction, accounts: Map[Address, Account] = accounts) =
      local(tx, accounts).left.map { case Rejection.FrameNotYet(what, s) => s"$s: $what"; case other => other.message }
    // a prefix that runs code is simulated since slice P5 (FramePoolSimulationSpec); a caller without the node's
    // simulator refuses it
    slice(selfRelay(k), Map(sender -> funded(code = Some(ByteString(0x60, 0x00))))) shouldBe
      Left("P5: a validation prefix that runs code, without a prefix simulator")
    slice(signed(k, chainId, Seq(contractProof(Address(0xc0de), sender), selfVerify(), call()))) shouldBe
      Left("P5: a validation prefix that runs code, without a prefix simulator")
    // a deploy frame or a paymaster is simulated since slice P6 (FramePoolPaymasterSpec)
    slice(signed(k, chainId, Seq(deploy(), selfVerify(), call()))) shouldBe
      Left("P5: a validation prefix that runs code, without a prefix simulator")
    // the paymaster's balance is read before anything is simulated
    slice(signed(k, chainId, onlyVerifyThenPay(Address(0x9a7)) :+ call())) shouldBe
      Left(Rejection.InsufficientFunds(0, Gwei * 1_000_000).message)
    slice(
      signed(k, chainId, onlyVerifyThenPay(Address(0x9a7)) :+ call()),
      accounts + (Address(0x9a7) -> funded())
    ) shouldBe
      Left("P5: a validation prefix that runs code, without a prefix simulator")
    slice(signed(k, chainId, Seq(selfVerify(), call()), blobs = OneBlob)) shouldBe
      Left("P8: a blob-carrying frame transaction")
  }

  it should "evaluate self_verify as the frame loop runs the default code" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val (k, other) = (newKey(), newKey())
    val sender = Address(k)
    val accounts = Map(sender -> funded(), Address(other) -> funded())
    def verifyFails(tx: FrameTransaction, accounts: Map[Address, Account] = accounts) =
      local(tx, accounts).left.toOption.collect { case Rejection.FrameValidation(i, why) => (i, why) }
    // the warm access to the sender (100 gas) within its limit: 100 passes, 99 does not
    local(signed(k, chainId, Seq(selfVerify(exec = 100), call())), accounts) shouldBe Right(sender)
    verifyFails(signed(k, chainId, Seq(selfVerify(exec = 99), call()))) shouldBe
      Some((1, "self_verify's gas does not cover the access to the sender"))
    // the default code reverts on frame data
    verifyFails(signed(k, chainId, Seq(selfVerify(data = ByteString(1)), call()))) shouldBe
      Some((1, "the default code does not approve: no secp256k1 claim of the sender"))
    // a claim that holds, but by another key: the default code needs the sender's
    verifyFails(signed(other, chainId, Seq(selfVerify(), call()), sender = Some(sender))) shouldBe
      Some((1, "the default code does not approve: no secp256k1 claim of the sender"))
    // a sender at a precompile's address runs the precompile, not the default code
    verifyFails(signed(k, chainId, Seq(selfVerify(), call()), sender = Some(Address(1)))) shouldBe
      Some((1, "the sender is a precompile or a protocol verifier"))
  }

  it should "charge a sender that does not exist its creation, as APPROVE does" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val k = newKey()
    val created = FrameTransaction.NewAccountStateGas
    def tx(state: BigInt) = signed(k, chainId, Seq(selfVerify(state = state), call()), maxFee = 0, tip = 0)
    FramePoolAdmission.stateRejection(tx(created - 1), Account.empty(), ethHead, _ => None) shouldBe
      Some(Rejection.FrameValidation(1, "self_verify's state gas does not cover the sender's creation"))
    FramePoolAdmission.stateRejection(tx(created), Account.empty(), ethHead, _ => None) shouldBe None
  }

  "an expiry verifier frame" should "cost the canonical code's passing path: 51 gas at Bogotá, plus the cold access" taggedAs UnitTest in {
    val config = EvmConfig.forBlock(ethHead.number.value, ethHead.unixTimestamp, bogota)
    // PUSH1 3, CALLDATASIZE 2, EQ 3, PUSH1 3, JUMPI 10, JUMPDEST 1, PUSH0 2, CALLDATALOAD 3, PUSH1 3, SHR 3,
    // TIMESTAMP 2, GT 3, PUSH1 3, JUMPI 10, STOP 0
    FramePoolAdmission.expiryVerifierGas(config) shouldBe 51
    FramePoolAdmission.ExpiryVerifierCodeHash shouldBe
      CodeHash(ByteString(crypto.kec256(FramePoolAdmission.ExpiryVerifierCode.toArray)))
  }

  it should "be admitted with the canonical code deployed and a deadline not below the head's timestamp" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val k = newKey()
    val sender = Address(k)
    val accounts = Map(sender -> funded(), FrameTransaction.ExpiryVerifier -> expiryVerifier)
    val fees = EvmConfig.forBlock(ethHead.number.value, ethHead.unixTimestamp, bogota).feeSchedule
    fees.G_cold_account_access shouldBe 3_000 // Amsterdam's cold account access, carried into Bogotá
    val enough = fees.G_cold_account_access + 51
    local(selfRelay(k, before = Seq(expiry(headTs, exec = enough))), accounts) shouldBe Right(sender)
    local(selfRelay(k, before = Seq(expiry(headTs - 1))), accounts) shouldBe
      Left(Rejection.FrameExpired(headTs - 1, headTs))
    local(selfRelay(k, before = Seq(expiry(headTs, exec = enough - 1))), accounts) shouldBe
      Left(Rejection.FrameValidation(1, "the expiry verifier frame's gas does not cover the verifier"))
    // not deployed, or other code there: the pool cannot evaluate it without running it
    local(selfRelay(k, before = Seq(expiry(headTs))), Map(sender -> funded())) shouldBe
      Left(Rejection.FrameValidation(1, "EXPIRY_VERIFIER does not hold the canonical expiry verifier code"))
    local(
      selfRelay(k, before = Seq(expiry(headTs))),
      accounts.updated(FrameTransaction.ExpiryVerifier, funded(code = Some(ByteString(0x00))))
    ) shouldBe Left(Rejection.FrameValidation(1, "EXPIRY_VERIFIER does not hold the canonical expiry verifier code"))
  }

  // --- the pool-state rules ---------------------------------------------------------------------------------------

  private def view(senderTxs: Seq[Transaction], authority: Boolean) =
    TxAdmission.PoolView(senderTxs, authority, _ => Nil)

  private def poolRule(tx: Transaction, pooled: Seq[Transaction], authority: Boolean = false)(using BlockchainConfig) =
    TxAdmission.poolRejection(tx, alreadyKnown = false, funded(), view(pooled, authority), ethHead, 10, 100)

  "the pool-state rules" should "keep one pending frame tx per sender, replaced only with both fees raised 10%" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val k = newKey()
    val pending = signed(k, chainId, Seq(selfVerify(), call()), maxFee = 1_000 * Gwei, tip = 10 * Gwei)
    def bumped(maxFee: BigInt, tip: BigInt) = signed(k, chainId, Seq(selfVerify(), call()), maxFee = maxFee, tip = tip)
    poolRule(pending, Nil) shouldBe None
    poolRule(bumped(1_100 * Gwei, 11 * Gwei), Seq(pending)) shouldBe None
    poolRule(bumped(1_100 * Gwei - 1, 11 * Gwei), Seq(pending)) shouldBe Some(Rejection.ReplaceUnderpriced)
    poolRule(bumped(1_100 * Gwei, 11 * Gwei - 1), Seq(pending)) shouldBe Some(Rejection.ReplaceUnderpriced)
    poolRule(bumped(2_000 * Gwei, 10 * Gwei), Seq(pending)) shouldBe Some(Rejection.ReplaceUnderpriced)
    poolRule(signed(k, chainId, Seq(selfVerify(), call()), nonce = 1), Seq(pending)) shouldBe
      Some(Rejection.FrameSenderPending)
    Rejection.FrameSenderPending.message shouldBe "sender already has a pending frame transaction"
  }

  it should "hold a frame tx's sender against every other type, both ways, and against a pending authorization" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val k = newKey()
    val frame = selfRelay(k)
    val dynamic =
      TransactionWithDynamicFee(
        chainId,
        0,
        Gwei,
        2 * Gwei,
        GasAmount(21_000),
        Some(Address(0x42)),
        0,
        ByteString.empty,
        Nil
      )
    poolRule(frame, Seq(dynamic)) shouldBe Some(Rejection.AlreadyReserved)
    poolRule(dynamic, Seq(frame)) shouldBe Some(Rejection.AlreadyReserved)
    poolRule(frame, Nil, authority = true) shouldBe Some(Rejection.InflightTxLimitReached)
  }

  "a peer's frame tx" should "never stop the rest of a reply, whichever rule refuses it" taggedAs UnitTest in {
    val refusals = Seq(
      Rejection.FrameStatic("frame 1: value outside a SENDER frame"),
      Rejection.FramePrefix("no sender verification frame"),
      Rejection.FramePrefixGasLimit(100_001, 0),
      Rejection.FrameClaim(0),
      Rejection.FrameNotYet("a validation prefix that runs code, from a peer", "B-858"),
      Rejection.FramePayerExposure(Address(0x9a7), 1, 1, 1),
      Rejection.FramePaymasterCap(Address(0x9a7), 1),
      Rejection.FrameCapacityUnderpriced,
      Rejection.FrameUnpaidBuilds(3),
      Rejection.FrameNotYet("a blob-carrying frame transaction", "P8"),
      Rejection.FrameValidation(1, "the default code does not approve"),
      Rejection.FrameExpired(1, 2),
      Rejection.FrameSenderPending,
      Rejection.NonceTooHigh(0, 1),
      Rejection.NonceTooLow(1, 0),
      Rejection.InsufficientFunds(0, 1),
      Rejection.ReplaceUnderpriced,
      Rejection.TypeNotSupported(6, "Bogota")
    )
    refusals.filter(TxAdmission.dropsPeer) shouldBe empty
  }

  // --- the pool actor ---------------------------------------------------------------------------------------------

  def poolConfig: TxPoolConfig = new TxPoolConfig:
    override val txPoolSize: Int = 300
    override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout

  /** [[poolConfig]] with `txPool.local-blob-frame-transactions` on (B-901). */
  private def takingBlobFrames: TxPoolConfig = new TxPoolConfig:
    override val txPoolSize: Int = 300
    override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val localBlobFrames: Boolean = true

  /** A self-relay of `k`'s carrying one blob, and a network form of its type. The form is shape-only: admission, which
    * verifies it (FrameBlobLocalAdmissionSpec), runs before the pool is handed one.
    */
  private def blobFrame(k: AsymmetricCipherKeyPair): (FrameTransaction, ByteString) =
    val (hashes, form) = shapeOnlyV1(FrameTransaction.Type, 1)
    (signed(k, chainId, Seq(selfVerify(), call()), blobs = hashes), form)

  /** A pool for `cfg` over `state` at `head`; [[moveTo]] makes another state (and timestamp) the best block's. */
  class Pool(
      val cfg: BlockchainConfig,
      head: BlockHeader,
      state: Map[Address, Account],
      txPool: TxPoolConfig = poolConfig
  ):
    given BlockchainConfig = cfg
    private val stateStorage = StateStorage.createTestStateStorage(EphemDataSource())._1
    private def blockOver(s: Map[Address, Account], number: BigInt, ts: Timestamp): Block =
      val root = s
        .foldLeft(
          MerklePatriciaTrie[Array[Byte], Account](stateStorage.getBackingStorage(0))(using
            defaultByteArraySerializable,
            Account.accountSerializer
          )
        ) { case (trie, (address, acc)) => trie.put(crypto.kec256(address.toArray), acc) }
        .getRootHash
      Block(
        head.copy(number = BlockNumber(number), unixTimestamp = ts, stateRoot = TrieRoot(ByteString(root))),
        BlockBody.empty
      )

    @volatile private var best: Block = blockOver(state, head.number.value, head.unixTimestamp)
    private val reader: BlockchainReader = new BlockchainReader(null, null, null, stateStorage, null, null, null, null):
      override def getBestBlockHeader: Option[BlockHeader] = Some(best.header)
      override def getBestBlock: Option[Block] = Some(best)

    val network: TestProbe[NetworkPeerManagerActor.Command] = createTestProbe[NetworkPeerManagerActor.Command]()
    val peerManager: TestProbe[PeerManagerActor.Command] = createTestProbe[PeerManagerActor.Command]()
    val metrics = new TxPoolMetrics
    val ref: ActorRef[Command] = spawn(
      PendingTransactionsManager(
        txPool,
        peerManager.ref,
        network.ref,
        createTestProbe[PeerEventBusActor.Command]().ref,
        spawn(Topic[NewPendingTransaction](s"pending-${java.util.UUID.randomUUID()}")),
        blockchainReader = reader,
        stateStorage = stateStorage,
        chainConfig = cfg,
        metrics = metrics
      )
    )

    /** `capability`: the protocol version it negotiated; none is read as one before eth/72. */
    def connectPeer(id: String, capability: Option[Capability] = None): Peer =
      val peer =
        Peer(PeerId(id), new InetSocketAddress("127.0.0.1", 9000), createTestProbe[PeerActor.Command]().ref, false)
      val zero32 = ByteString(new Array[Byte](32))
      val handshake: HandshakeResult = capability match
        case Some(c) =>
          NetworkPeerManagerActor.PeerInfo(
            NetworkPeerManagerActor.RemoteStatus(c, 1L, ChainWeight.totalDifficultyOnly(0), zero32, zero32),
            forkAccepted = true
          )
        case None => new HandshakeResult {}
      ref ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer, handshake))
      peer

    def submit(tx: FrameTransaction, sender: Address, account: Account): Either[Rejection, Unit] =
      val probe = createTestProbe[Either[Rejection, Unit]]()
      ref ! SubmitLocalTransaction(SignedTransaction(tx), sender, account, best.header, None, probe.ref)
      probe.receiveMessage(5.seconds)

    def submitSigned(stx: SignedTransaction, sender: Address, account: Account): Either[Rejection, Unit] =
      val probe = createTestProbe[Either[Rejection, Unit]]()
      ref ! SubmitLocalTransaction(stx, sender, account, best.header, None, probe.ref)
      probe.receiveMessage(5.seconds)

    /** [[submit]] with the network form the transaction came in. */
    def submitWithForm(tx: FrameTransaction, account: Account, form: Option[ByteString]): Either[Rejection, Unit] =
      val probe = createTestProbe[Either[Rejection, Unit]]()
      ref ! SubmitLocalTransaction(SignedTransaction(tx), tx.sender, account, best.header, form, probe.ref)
      probe.receiveMessage(5.seconds)

    /** The sidecars the pool hands a payload build, by transaction hash. */
    def sidecars: Map[ByteString, ByteString] =
      val probe = createTestProbe[PendingTransactionsResponse]()
      ref ! GetPendingTransactionsReq(probe.ref)
      probe.receiveMessage(5.seconds).blobTxNetworkBytes

    /** The next message the pool sent, which must be an announcement: the peer told, and the hashes. */
    def nextAnnouncement(): (PeerId, Seq[ByteString]) =
      val sent = network.expectMessageType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
      sent.message.underlyingMsg match
        case ETHPackets.NewPooledTransactionHashes(_, _, hashes)      => (sent.peerId, hashes)
        case ETHPackets.NewPooledTransactionHashes72(_, _, hashes, _) => (sent.peerId, hashes)
        case other                                                    => fail(s"unexpected $other")

    /** One block on, onto `next` at `ts`; the pool is told, with `included` as that block's transactions. */
    def moveTo(next: Map[Address, Account], ts: Long, included: Seq[SignedTransaction] = Nil): Unit =
      best = blockOver(next, best.header.number.value + 1, Timestamp(ts))
      ref ! HeadReset(Seq(included), Nil)
      settled()

    def reorgBack(reinject: Seq[SignedTransaction]): Unit =
      ref ! HeadReset(Nil, reinject)
      settled()

    /** Wait until the head's frame revalidation, run off the actor since B-858 S5, has been applied. */
    def settled(): Unit =
      eventually {
        val probe = createTestProbe[FrameBookkeeping]()
        ref ! GetFrameBookkeepingReq(probe.ref)
        probe.receiveMessage(5.seconds).revalidating shouldBe false
      }

    def fromPeer(txs: SignedTransactionWithSender*): Unit =
      ref ! ProperSignedTransactions(txs.toSet, PeerId("peer"))

    /** `peer` announces `txs` (type byte, wire size and hash of each), as a NewPooledTransactionHashes. */
    def announce(peer: String, txs: Seq[(Byte, Int, ByteString)]): Unit =
      ref ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.NewPooledTransactionHashes(txs.map(_._1), txs.map(t => BigInt(t._2)), txs.map(_._3)),
          PeerId(peer)
        )
      )

    /** `peer` answers a GetPooledTransactions with `txs`. */
    def deliver(peer: String, requestId: BigInt, txs: SignedTransaction*): Unit =
      ref ! WrappedPeerEvent(PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(requestId, txs), PeerId(peer)))

    /** The next GetPooledTransactions the pool sent, its request id and hashes. */
    def nextRequest(): (BigInt, Seq[ByteString]) =
      network.expectMessageType[NetworkPeerManagerActor.SendMessageCmd](5.seconds).message.underlyingMsg match
        case ETHPackets.GetPooledTransactions(id, hashes) => (id, hashes)
        case other                                        => fail(s"unexpected $other")

    def pooled: Set[SignedTransaction] =
      val probe = createTestProbe[PendingTransactionsResponse]()
      ref ! GetPendingTransactionsReq(probe.ref)
      probe.receiveMessage(5.seconds).pendingTransactions.map(_.stx.tx).toSet

    def rejected: Map[String, Long] = metrics.snapshot.rejected

  private def wireSize(stx: SignedTransaction): Int = SignedTransaction.byteArraySerializable.toBytes(stx).length

  "the pool at a Bogotá head" should "announce a pooled frame tx by type 0x06 and its size, and serve it" taggedAs UnitTest in {
    val (k, other) = (newKey(), newKey())
    val (sender, otherSender) = (Address(k), Address(other))
    val pool = new Pool(bogota, ethHead, Map(sender -> funded(), otherSender -> funded()))
    val peer = pool.connectPeer("p1")
    val frame = SignedTransaction(selfRelay(k))
    pool.submitSigned(frame, sender, funded()) shouldBe Right(())
    pool.pooled shouldBe Set(frame)
    val announced = pool.network.expectMessageType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    announced.peerId shouldBe peer.id
    announced.message.underlyingMsg match
      case ETHPackets.NewPooledTransactionHashes(types, sizes, hashes) =>
        (types, sizes, hashes) shouldBe (
          Seq(FrameTransaction.Type),
          Seq(BigInt(wireSize(frame))),
          Seq(
            frame.payloadHash.value
          )
        )
      case other => fail(s"unexpected $other")
    // asked for it and for a hash it does not hold, it serves the frame tx in its plain payload form
    pool.ref ! ServePooledTransactions(7, Seq(frame.payloadHash.value, ByteString(Array.fill[Byte](32)(9))), peer.id)
    pool.network.expectMessageType[NetworkPeerManagerActor.SendMessageCmd](5.seconds).message.underlyingMsg match
      case ETHPackets.PooledTransactions(_, txs, _, blobForms) =>
        txs.map(_.hash) shouldBe Seq(frame.hash)
        blobForms shouldBe empty
      case other => fail(s"unexpected $other")
  }

  it should "take a blob-less frame tx from a peer through the same admission, and announce it to the others" taggedAs UnitTest in {
    val k = newKey()
    val sender = Address(k)
    val pool = new Pool(bogota, ethHead, Map(sender -> funded()))
    val (from, other) = (pool.connectPeer("from"), pool.connectPeer("other"))
    val frame = SignedTransaction(selfRelay(k))
    pool.announce("from", Seq((FrameTransaction.Type, wireSize(frame), frame.payloadHash.value)))
    val (requestId, requested) = pool.nextRequest()
    requested shouldBe Seq(frame.payloadHash.value)
    pool.deliver("from", requestId, frame)
    eventually(pool.pooled shouldBe Set(frame))
    // announced to the peer that did not send it, as type 0x06 with the wire size; not back to the sender
    val announced = pool.network.expectMessageType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    announced.peerId shouldBe other.id
    announced.message.underlyingMsg match
      case ETHPackets.NewPooledTransactionHashes(types, sizes, hashes) =>
        (types, sizes, hashes) shouldBe (
          Seq(FrameTransaction.Type),
          Seq(BigInt(wireSize(frame))),
          Seq(
            frame.payloadHash.value
          )
        )
      case other => fail(s"unexpected $other")
    pool.rejected shouldBe empty
    pool.peerManager.expectNoMessage(100.millis)
    from.id shouldBe PeerId("from")
  }

  it should "refuse a peer's frame tx with the pool's own rules, name each, and disconnect only for a provably invalid one (B-1109)" taggedAs UnitTest in {
    val keys = Vector.fill(9)(newKey())
    val accounts =
      keys.map(k => Address(k) -> funded()).toMap + (FrameTransaction.ExpiryVerifier -> expiryVerifier) +
        (Address(keys(8)) -> funded(balance = 1))
    val pool = new Pool(bogota, ethHead, accounts)
    pool.connectPeer("from")
    val good = SignedTransaction(selfRelay(keys(0)))
    val badStatic =
      SignedTransaction(signed(keys(1), chainId, Seq(selfVerify().copy(value = 1), call())))
    val deploys = SignedTransaction(signed(keys(2), chainId, Seq(deploy(), selfVerify(), call())))
    val blobs = SignedTransaction(signed(keys(3), chainId, Seq(selfVerify(), call()), blobs = OneBlob))
    val overCap = SignedTransaction(signed(keys(4), chainId, Seq(selfVerify(exec = 100_000), call())))
    val tooHigh = SignedTransaction(selfRelay(keys(5), nonce = 1))
    val expired = SignedTransaction(selfRelay(keys(6), before = Seq(expiry(headTs - 1))))
    val badClaim =
      val tx = selfRelay(keys(7))
      val proof = tx.frames(0)
      SignedTransaction(
        tx.copy(frames =
          tx.frames.updated(0, proof.copy(data = proof.data.dropRight(1) ++ ByteString(proof.data.last ^ 1)))
        )
      )
    val poor = SignedTransaction(selfRelay(keys(8)))
    pool.connectPeer("static")
    pool.connectPeer("claim")
    // policy, the head's state and what this pool does not take: none of them disconnects the peer
    pool.deliver("from", 1, good, deploys, blobs, overCap, tooHigh, expired, poor)
    eventually(pool.pooled shouldBe Set(good))
    eventually(pool.rejected.values.sum shouldBe 6L)
    pool.peerManager.expectNoMessage(200.millis)
    // a broken static constraint does, and so does a protocol proof that does not hold
    pool.deliver("static", 2, badStatic)
    pool.peerManager.expectMessageType[PeerManagerActor.DisconnectPeerFireAndForgetCmd].peerId shouldBe PeerId("static")
    pool.deliver("claim", 3, badClaim)
    pool.peerManager.expectMessageType[PeerManagerActor.DisconnectPeerFireAndForgetCmd].peerId shouldBe PeerId("claim")
    eventually(pool.rejected.values.sum shouldBe 8L)
    pool.rejected shouldBe Map(
      "FrameStatic" -> 1L,
      "FrameNotYet" -> 2L,
      "FramePrefixGasLimit" -> 1L,
      "NonceTooHigh" -> 1L,
      "FrameExpired" -> 1L,
      "FrameClaim" -> 1L,
      "InsufficientFunds" -> 1L
    )
    pool.peerManager.expectNoMessage(200.millis)
    // the one frame tx that was admitted is the only hash the others, and a new peer, are told of
    pool.connectPeer("late")
    (1 to 3).foreach(_ => pool.nextAnnouncement()._2 shouldBe Seq(good.payloadHash.value))
    pool.network.expectNoMessage(100.millis)
    pool.connectPeer("later")
    pool.network.expectMessageType[NetworkPeerManagerActor.SendMessageCmd](5.seconds).message.underlyingMsg match
      case ETHPackets.NewPooledTransactionHashes(types, _, hashes) =>
        (types, hashes) shouldBe (Seq(FrameTransaction.Type), Seq(good.payloadHash.value))
      case other => fail(s"unexpected $other")
  }

  // B-901: with `txPool.local-blob-frame-transactions` the pool holds a blob-carrying frame tx submitted to this node,
  // for the node's own payloads. It stays off the wire in every form. A type-3 blob tx beside it is the control: what
  // each answer holds is that one alone.
  it should "announce and serve no blob-carrying frame tx it holds, whole, without its blobs or as cells" taggedAs UnitTest in {
    val (k, b) = (newKey(), newKey())
    val sender = Address(k)
    val pool = new Pool(bogota, ethHead, Map(sender -> funded(), Address(b) -> funded()), takingBlobFrames)
    val early = pool.connectPeer("early")
    val (held, form) = blobFrame(k)
    pool.submitWithForm(held, funded(), Some(form)) shouldBe Right(())
    // the wire names it by payload hash, the sidecar store by transaction hash
    val heldHash = SignedTransaction(held).payloadHash.value
    val heldKey = SignedTransaction(held).hash.value
    pool.pooled shouldBe Set(SignedTransaction(held))
    pool.sidecars shouldBe Map(heldKey -> form)
    val (hashes, blobForm) = shapeOnlyV1(Transaction.Type03, 1, seed = 1)
    val blob = SignedTransaction.sign(
      BlobTransaction(
        chainId,
        nonce = 0,
        maxPriorityFeePerGas = Gwei,
        maxFeePerGas = 2 * Gwei,
        gasLimit = GasAmount(21_000),
        receivingAddress = Some(Address(0x42)),
        value = 0,
        payload = ByteString.empty,
        accessList = Nil,
        maxFeePerBlobGas = Gwei,
        blobVersionedHashes = hashes
      ),
      b,
      Some(chainId)
    )
    pool.ref ! AddOrOverrideTransaction(blob, Some(blobForm))
    // announced as they are pooled, as a named announcement, and to a peer that connects later
    pool.nextAnnouncement() shouldBe (early.id, Seq(blob.payloadHash.value))
    pool.ref ! AnnounceTransactions(Seq(SignedTransaction(held)), PeerId("other"))
    val late = pool.connectPeer("late", Some(Capability.ETH72))
    pool.nextAnnouncement() shouldBe (late.id, Seq(blob.payloadHash.value))
    // asked for by its hash, on eth/72 and before
    Seq(early.id, late.id).foreach { peer =>
      pool.ref ! ServePooledTransactions(3, Seq(heldHash, blob.payloadHash.value), peer)
      val reply = pool.network.expectMessageType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
      reply.peerId shouldBe peer
      reply.message.underlyingMsg match
        case ETHPackets.PooledTransactions(_, txs, _, forms) =>
          txs.map(_.hash) shouldBe Seq(blob.hash)
          forms.keySet shouldBe Set(blob.payloadHash.value)
        case other => fail(s"unexpected $other")
    }
    // and what answers a GetCells
    val cells = createTestProbe[BlobSidecarsResponse]()
    pool.ref ! GetBlobSidecarsReq(Seq(heldHash, blob.payloadHash.value), cells.ref)
    cells.receiveMessage(5.seconds).networkForms shouldBe Map(blob.payloadHash.value -> blobForm)
    // it is still there for the payload build
    pool.sidecars.get(heldKey) shouldBe Some(form)
  }

  it should "pool no blob-carrying frame tx without its own network form, nor any while the setting is off" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> funded())
    val (tx, form) = blobFrame(k)
    val off = new Pool(bogota, ethHead, accounts)
    off.submitWithForm(tx, funded(), Some(form)) shouldBe
      Left(Rejection.FrameNotYet("a blob-carrying frame transaction", "P8"))
    off.pooled shouldBe empty
    off.sidecars shouldBe empty
    val on = new Pool(bogota, ethHead, accounts, takingBlobFrames)
    on.submitWithForm(tx, funded(), None) shouldBe Left(Rejection.MissingSidecar)
    on.submitWithForm(tx, funded(), Some(ByteString.empty)) shouldBe Left(Rejection.MissingSidecar)
    on.submitWithForm(tx, funded(), Some(shapeOnlyV1(Transaction.Type03, 1)._2)) shouldBe Left(Rejection.MissingSidecar)
    on.pooled shouldBe empty
    on.sidecars shouldBe empty
    on.submitWithForm(tx, funded(), Some(form)) shouldBe Right(())
  }

  it should "refuse a peer's blob-carrying frame tx with its sidecar, whichever way it comes, with the setting on" taggedAs UnitTest in {
    val keys = Vector.fill(3)(newKey())
    val pool = new Pool(bogota, ethHead, keys.map(k => Address(k) -> funded()).toMap, takingBlobFrames)
    pool.connectPeer("from")
    val txs = keys.map(blobFrame(_))
    val senders = keys.map(Address(_))
    val stxs = txs.map { case (tx, _) => SignedTransaction(tx) }
    pool.ref ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.PooledTransactions(1, Seq(stxs(0)), blobTxRawBytes = Map(stxs(0).payloadHash.value -> txs(0)._2)),
        PeerId("from")
      )
    )
    eventually(pool.rejected shouldBe Map("FrameNotYet" -> 1L))
    pool.fromPeer(SignedTransactionWithSender(stxs(1), senders(1)))
    eventually(pool.rejected shouldBe Map("FrameNotYet" -> 2L))
    pool.ref ! AddTransactions(SignedTransactionWithSender(stxs(2), senders(2)))
    eventually(pool.rejected shouldBe Map("FrameNotYet" -> 3L))
    pool.pooled shouldBe empty
    pool.sidecars shouldBe empty
    pool.peerManager.expectNoMessage(200.millis)
    // the same transaction submitted to this node is taken: the refusal was for where it came from
    pool.submitWithForm(txs(0)._1, funded(), Some(txs(0)._2)) shouldBe Right(())
    pool.pooled shouldBe Set(stxs(0))
  }

  it should "not take a blob-carrying frame tx back at a reorganisation, whose block holds no sidecar" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val accounts = Map(Address(k) -> funded(), Address(c) -> funded())
    val pool = new Pool(bogota, ethHead, accounts, takingBlobFrames)
    val (tx, form) = blobFrame(k)
    val blobs = SignedTransaction(tx)
    val plain = SignedTransaction(selfRelay(c))
    pool.submitWithForm(tx, funded(), Some(form)) shouldBe Right(())
    pool.submitSigned(plain, Address(c), funded()) shouldBe Right(())
    // both mined: they leave, the sidecar with its transaction
    pool.moveTo(accounts.map { case (a, _) => a -> funded(nonce = 1) }, headTs + 12, included = Seq(blobs, plain))
    pool.pooled shouldBe empty
    pool.sidecars shouldBe empty
    // and their block taken off the chain, with the pool handed both back (TxPoolReset leaves the first out already)
    pool.moveTo(accounts, headTs + 13)
    pool.reorgBack(Seq(blobs, plain))
    eventually(pool.pooled shouldBe Set(plain))
    pool.sidecars shouldBe empty
    pool.rejected.get("FrameNotYet") shouldBe Some(1L)
  }

  it should "drop the sidecar of a blob-carrying frame tx that another replaces" taggedAs UnitTest in {
    val k = newKey()
    val pool = new Pool(bogota, ethHead, Map(Address(k) -> funded()), takingBlobFrames)
    val (tx, form) = blobFrame(k)
    pool.submitWithForm(tx, funded(), Some(form)) shouldBe Right(())
    val plain = signed(k, chainId, Seq(selfVerify(), call()), maxFee = tx.maxFee * 2, tip = tx.maxPriorityFeePerGas * 2)
    pool.submit(plain, Address(k), funded()) shouldBe Right(())
    pool.pooled shouldBe Set(SignedTransaction(plain))
    pool.sidecars shouldBe empty
  }

  it should "fetch an announced type-6 hash, and not again one it refused" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val pool = new Pool(bogota, ethHead, Map(Address(k) -> funded(), Address(c) -> funded()))
    val refused = SignedTransaction(signed(k, chainId, Seq(selfVerify().copy(value = 1), call())))
    val control = SignedTransaction(selfRelay(c))
    pool.announce("p2", Seq((FrameTransaction.Type, wireSize(refused), refused.payloadHash.value)))
    val (first, hashes) = pool.nextRequest()
    hashes shouldBe Seq(refused.payloadHash.value)
    pool.deliver("p2", first, refused)
    eventually(pool.rejected shouldBe Map("FrameStatic" -> 1L))
    // announced again, with a control: only the control is asked for
    pool.announce(
      "p2",
      Seq(
        (FrameTransaction.Type, wireSize(refused), refused.payloadHash.value),
        (FrameTransaction.Type, wireSize(control), control.payloadHash.value)
      )
    )
    pool.nextRequest()._2 shouldBe Seq(control.payloadHash.value)
    pool.peerManager.expectNoMessage(100.millis)
  }

  it should "not fetch a transaction with ELIDED_FLAG again once refused, but fetch the valid one with its hash" taggedAs UnitTest in {
    val k = newKey()
    val pool = new Pool(bogota, ethHead, Map(Address(k) -> funded()))
    val valid = SignedTransaction(selfRelay(k))
    def elided(f: Frame): Frame =
      val claim = f.data.take(FrameTransaction.claimLength(f.data).get)
      val proofLength = java.nio.ByteBuffer.allocate(4).putInt(f.data.length - claim.length).array
      f.copy(flags = f.flags | FrameTransaction.ElidedFlag.toLong, data = claim ++ ByteString(proofLength))
    // the valid one's elided form, which is hashed as it is: the same transaction hash, another payload hash
    val tx = valid.tx.asInstanceOf[FrameTransaction]
    val flagged = SignedTransaction(tx.copy(frames = tx.frames.map(f => if f.isProof then elided(f) else f)))
    flagged.hash shouldBe valid.hash
    val announced = Seq((FrameTransaction.Type, wireSize(flagged), flagged.payloadHash.value))
    pool.connectPeer("p2")
    pool.announce("p2", announced)
    val (first, _) = pool.nextRequest()
    pool.deliver("p2", first, flagged)
    eventually(pool.rejected shouldBe Map("FrameStatic" -> 1L))
    pool.announce("p2", announced :+ (FrameTransaction.Type, wireSize(valid), valid.payloadHash.value))
    pool.nextRequest()._2 shouldBe Seq(valid.payloadHash.value)
  }

  it should "not announce, serve or fetch again a frame tx that a new head evicted" taggedAs UnitTest in {
    val (k, c) = (newKey(), newKey())
    val (sender, controlSender) = (Address(k), Address(c))
    val accounts = Map(sender -> funded(), controlSender -> funded())
    val pool = new Pool(bogota, ethHead, accounts)
    val peer = pool.connectPeer("p1")
    val frame = SignedTransaction(selfRelay(k))
    pool.submitSigned(frame, sender, funded()) shouldBe Right(())
    pool.network.expectMessageType[NetworkPeerManagerActor.SendMessageCmd](5.seconds) // its announcement
    // the next head spends the sender's nonce: the frame tx leaves the pool
    pool.moveTo(accounts.updated(sender, funded(nonce = 1)), headTs + 12)
    eventually(pool.pooled shouldBe empty)
    pool.rejected shouldBe Map("NonceTooLow" -> 1L)
    // not served
    pool.ref ! ServePooledTransactions(5, Seq(frame.payloadHash.value), peer.id)
    pool.network.expectMessageType[NetworkPeerManagerActor.SendMessageCmd](5.seconds).message.underlyingMsg match
      case ETHPackets.PooledTransactions(_, txs, _, _) => txs shouldBe empty
      case other                                       => fail(s"unexpected $other")
    // not fetched when a peer announces it again; a control in the same announcement is
    val control = SignedTransaction(selfRelay(c))
    pool.announce(
      "p2",
      Seq(
        (FrameTransaction.Type, wireSize(frame), frame.payloadHash.value),
        (FrameTransaction.Type, wireSize(control), control.payloadHash.value)
      )
    )
    pool.nextRequest()._2 shouldBe Seq(control.payloadHash.value)
    // and not announced to a peer that connects now
    pool.connectPeer("p3")
    pool.network.expectNoMessage(100.millis)
  }

  it should "replace a pending frame tx at its nonce only with both fees bumped, and refuse a second nonce" taggedAs UnitTest in {
    val k = newKey()
    val sender = Address(k)
    val pool = new Pool(bogota, ethHead, Map(sender -> funded()))
    def tx(maxFee: BigInt, tip: BigInt, nonce: BigInt = 0) =
      signed(k, chainId, Seq(selfVerify(), call()), nonce = nonce, maxFee = maxFee, tip = tip)
    val first = tx(1_000 * Gwei, 10 * Gwei)
    pool.submit(first, sender, funded()) shouldBe Right(())
    pool.submit(tx(1_050 * Gwei, 20 * Gwei), sender, funded()) shouldBe Left(Rejection.ReplaceUnderpriced)
    pool.submit(tx(1_000 * Gwei, 10 * Gwei, nonce = 1), sender, funded(nonce = 0)) shouldBe
      Left(Rejection.FrameSenderPending)
    val second = tx(1_100 * Gwei, 11 * Gwei)
    pool.submit(second, sender, funded()) shouldBe Right(())
    pool.pooled shouldBe Set(SignedTransaction(second))
  }

  // B-889 (owner's decision 2026-12-12): a peer's same-nonce replacement of a pooled frame tx is taken as a local one
  // is, through the peer path's evaluation job, with the same price bump (it used to be dropped by the gate).
  it should "take a peer's replacement of a pooled frame tx with both fees bumped, and refuse an underpriced one" taggedAs UnitTest in {
    val k = newKey()
    val sender = Address(k)
    val pool = new Pool(bogota, ethHead, Map(sender -> funded()))
    def tx(maxFee: BigInt, tip: BigInt) = signed(k, chainId, Seq(selfVerify(), call()), maxFee = maxFee, tip = tip)
    val first = tx(1_000 * Gwei, 10 * Gwei)
    pool.submit(first, sender, funded()) shouldBe Right(())
    // the tip raised 10%, max_fee 5%: refused, the first stays
    pool.fromPeer(SignedTransactionWithSender(SignedTransaction(tx(1_050 * Gwei, 11 * Gwei)), sender))
    eventually(pool.rejected shouldBe Map("ReplaceUnderpriced" -> 1L))
    pool.pooled shouldBe Set(SignedTransaction(first))
    // both doubled: it takes the first's place
    val second = tx(2_000 * Gwei, 20 * Gwei)
    pool.fromPeer(SignedTransactionWithSender(SignedTransaction(second), sender))
    eventually(pool.pooled shouldBe Set(SignedTransaction(second)))
    pool.rejected shouldBe Map("ReplaceUnderpriced" -> 1L)
  }

  "the pool on shipped Sepolia and Mordor" should "refuse a peer's frame tx at the type gate, as before" taggedAs UnitTest in {
    val k = newKey()
    val sender = Address(k)
    locally {
      given BlockchainConfig = sepolia
      val pool = new Pool(sepolia, amsterdamHead, Map(sender -> funded()))
      val frame = SignedTransaction(selfRelay(k))
      TxAdmission.typeRejection(frame.tx, amsterdamHead) shouldBe Some(Rejection.TypeNotSupported(6, "Bogota"))
      pool.fromPeer(SignedTransactionWithSender(frame, sender))
      eventually(pool.rejected.get("TypeNotSupported") shouldBe Some(1L))
      pool.pooled shouldBe empty
      pool.rejected.get("FrameNotYet") shouldBe None
      // an announced type-6 hash is not fetched before Bogotá: only the type-2 hash is asked for
      val unknown = ByteString(Array.fill[Byte](32)(7))
      pool.announce(
        "p2",
        Seq((FrameTransaction.Type, 300, ByteString(Array.fill[Byte](32)(6))), (Transaction.Type02, 100, unknown))
      )
      pool.nextRequest()._2 shouldBe Seq(unknown)
    }
    locally {
      given BlockchainConfig = mordor
      val pool = new Pool(mordor, mordorHead, Map(sender -> funded()))
      val frame = SignedTransaction(signed(k, mordor.chainId.value, Seq(selfVerify(), call())))
      TxAdmission.typeRejection(frame.tx, mordorHead) shouldBe Some(Rejection.TypeNotSupported(6, "ETC Fork 2"))
      pool.fromPeer(SignedTransactionWithSender(frame, sender))
      eventually(pool.rejected.get("TypeNotSupported") shouldBe Some(1L))
      pool.pooled shouldBe empty
      val unknown = ByteString(Array.fill[Byte](32)(7))
      pool.announce(
        "p2",
        Seq((FrameTransaction.Type, 300, ByteString(Array.fill[Byte](32)(6))), (Transaction.Type02, 100, unknown))
      )
      pool.nextRequest()._2 shouldBe Seq(unknown)
    }
  }

  "a pending frame tx" should "leave the pool at a head past its deadline, at one that spends its nonce, and at one that gives its sender code" taggedAs UnitTest in {
    val (a, b, c, d) = (newKey(), newKey(), newKey(), newKey())
    val accounts =
      Seq(a, b, c, d).map(k => Address(k) -> funded()).toMap + (FrameTransaction.ExpiryVerifier -> expiryVerifier)
    val pool = new Pool(bogota, ethHead, accounts)
    val expiring = selfRelay(a, before = Seq(expiry(headTs + 12)))
    val spent = selfRelay(b)
    val coded = selfRelay(c)
    val kept = selfRelay(d, before = Seq(expiry(headTs + 24)))
    Seq(a -> expiring, b -> spent, c -> coded, d -> kept).foreach { case (k, tx) =>
      pool.submit(tx, Address(k), funded()) shouldBe Right(())
    }
    pool.pooled shouldBe Set(expiring, spent, coded, kept).map(SignedTransaction(_))
    // the next head, at the first deadline: all four stay
    pool.moveTo(accounts, headTs + 12)
    pool.pooled should have size 4
    // then one past it, where b's nonce was spent by another of its transactions and c's account gained code
    val next = accounts
      .updated(Address(b), funded(nonce = 1))
      .updated(Address(c), funded(code = Some(ByteString(0x60, 0x00))))
    pool.moveTo(next, headTs + 13)
    pool.pooled shouldBe Set(SignedTransaction(kept))
  }

  it should "come back into the pool at a reorganisation that takes its block off the chain" taggedAs UnitTest in {
    val k = newKey()
    val sender = Address(k)
    val pool = new Pool(bogota, ethHead, Map(sender -> funded()))
    val frame = SignedTransaction(selfRelay(k))
    pool.reorgBack(Seq(frame))
    eventually(pool.pooled shouldBe Set(frame))
  }
