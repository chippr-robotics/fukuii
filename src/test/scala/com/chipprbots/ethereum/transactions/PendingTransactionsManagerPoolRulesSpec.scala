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
import com.chipprbots.ethereum.crypto.ECDSASignature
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
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.PrefixedRLPEncodable
import com.chipprbots.ethereum.rlp.RLPImplicitConversions.toEncodeable
import com.chipprbots.ethereum.rlp.RLPImplicits.given
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.TxPoolConfig

/** The pool's rules against what it already holds (#1629 S0b; go-ethereum legacypool `add` / `validateTx` /
  * `validateAuth`, blobpool `validateTx`), for local submissions ([[SubmitLocalTransaction]]) and for peers'
  * transactions, on ETH (the shipped Sepolia config); on ETC (Mordor) only the replacement price bump (B-875, B-880).
  */
class PendingTransactionsManagerPoolRulesSpec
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

  private val Gwei = BigInt(1_000_000_000)
  private val Rich = BigInt(10).pow(24)

  private def ts(pick: com.chipprbots.ethereum.utils.ForkTimestamps => Option[Long]): Long =
    pick(sepolia.forkTimestamps).getOrElse(fail("fork timestamp not configured")) + 1
  private val pragueHead: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
    number = BlockNumber(9_000_000),
    unixTimestamp = Timestamp(ts(_.pragueTimestamp)),
    gasLimit = GasAmount(60_000_000),
    extraFields = HefPostOlympia(Gwei)
  )
  private val cancunHead: BlockHeader = pragueHead.copy(unixTimestamp = Timestamp(ts(_.cancunTimestamp)))
  private val mordorHead: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(10_000_000))

  def poolConfigWith(
      bump: Int,
      size: Int = 300,
      timeout: FiniteDuration = Timeouts.veryLongTimeout
  ): TxPoolConfig = new TxPoolConfig:
    override val txPoolSize: Int = size
    override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val transactionTimeout: FiniteDuration = timeout
    override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val priceBump: Int = bump

  /** A pool for `cfg`; with `state`, its best block is `head` over that state (the peer path reads it). */
  class Pool(
      val cfg: BlockchainConfig,
      val head: BlockHeader,
      bump: Int = TxPoolConfig.DefaultPriceBump,
      state: Map[Address, Account] = Map.empty,
      capacity: Int = 300,
      timeout: FiniteDuration = Timeouts.veryLongTimeout,
      clock: () => Long = () => System.currentTimeMillis()
  ):
    given BlockchainConfig = cfg

    private val states = new StatesByHash
    private def headOver(accounts: Map[Address, Account]): Block =
      val stateRoot = accounts
        .foldLeft(
          MerklePatriciaTrie[Array[Byte], Account](states.storage)(using
            defaultByteArraySerializable,
            Account.accountSerializer
          )
        ) { case (trie, (address, account)) => trie.put(crypto.kec256(address.toArray), account) }
        .getRootHash
      Block(head.copy(stateRoot = TrieRoot(ByteString(stateRoot))), BlockBody.empty)
    @volatile private var best = headOver(state)

    /** The head moves onto a block that holds `block` and leaves `accounts`. */
    def moveOnto(accounts: Map[Address, Account], block: SignedTransaction*): Unit =
      best = headOver(accounts)
      ref ! HeadReset(Seq(block), Nil)

    /** The head moves off the block that held `block`, and leaves `accounts`. */
    def moveOff(accounts: Map[Address, Account], block: SignedTransaction*): Unit =
      best = headOver(accounts)
      ref ! HeadReset(Nil, block)

    /** The head moves to a block whose state is not held. */
    def moveOntoUnread(): Unit =
      best = Block(head.copy(stateRoot = TrieRoot(ByteString(new Array[Byte](31)) ++ ByteString(7))), BlockBody.empty)
      ref ! HeadReset(Seq(Nil), Nil)
    // The reader holds the state: the pool reads the best block's accounts through it (`stateAt`).
    private val reader: BlockchainReader = new ReaderOfStates(states):
      override def getBestBlockHeader: Option[BlockHeader] = Some(best.header)
      override def getBestBlock: Option[Block] = Some(best)

    /** This pool's own counters (spec 029 FR-034): no other suite's pool moves them. */
    val metrics = new TxPoolMetrics

    /** What the pool sends peers: its announcements. */
    val network: TestProbe[NetworkPeerManagerActor.Command] = createTestProbe[NetworkPeerManagerActor.Command]()

    val ref: ActorRef[Command] = spawn(
      PendingTransactionsManager(
        poolConfigWith(bump, capacity, timeout),
        createTestProbe[PeerManagerActor.Command]().ref,
        network.ref,
        createTestProbe[PeerEventBusActor.Command]().ref,
        spawn(Topic[NewPendingTransaction](s"pending-${java.util.UUID.randomUUID()}")),
        blockchainReader = reader,
        readsState = state.nonEmpty,
        chainConfig = cfg,
        metrics = metrics,
        clock = clock
      )
    )

    def size: PoolSize =
      val probe = createTestProbe[PoolSize]()
      ref ! GetPoolSizeReq(probe.ref)
      probe.receiveMessage(5.seconds)

    def submit(stx: SignedTransaction, account: Account): Either[Rejection, Unit] =
      val probe = createTestProbe[Either[Rejection, Unit]]()
      // a blob tx is submitted with its sidecar, which admission has checked: any bytes do here
      val form = Option.when(stx.tx.isInstanceOf[com.chipprbots.ethereum.domain.BlobTransaction])(ByteString(3))
      ref ! SubmitLocalTransaction(stx, SignedTransaction.getSender(stx).get, account, head, form, probe.ref)
      probe.receiveMessage(5.seconds)

    def pooled: Seq[SignedTransaction] =
      val probe = createTestProbe[PendingTransactionsResponse]()
      ref ! GetPendingTransactionsReq(probe.ref)
      probe.receiveMessage(5.seconds).pendingTransactions.map(_.stx.tx)

    /** `stxs` in one Transactions message from `peer` (their senders recovered, as SignedTransactionsFilterActor does).
      */
    def fromPeer(peer: String, stxs: SignedTransaction*): Unit =
      ref ! ProperSignedTransactions(
        stxs.map(stx => SignedTransactionWithSender(stx, SignedTransaction.getSender(stx).get)).toSet,
        PeerId(peer)
      )

    /** `stxs` in one PooledTransactions reply from `peer`, unannounced (so no announcement is checked). */
    def deliveredBy(peer: String, stxs: SignedTransaction*): Unit =
      ref ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(BigInt(1), stxs, stxs.map(_ => 0)), PeerId(peer))
      )

    def connectPeer(id: String): Peer =
      val peer =
        Peer(PeerId(id), new InetSocketAddress("127.0.0.1", 9000), createTestProbe[PeerActor.Command]().ref, false)
      ref ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer, new HandshakeResult {}))
      peer

    /** The next `n` announcements the pool sends, by peer. */
    def announced(n: Int): Set[(PeerId, Seq[ByteString])] =
      network
        .receiveMessages(n, 5.seconds)
        .map {
          case NetworkPeerManagerActor.SendMessageCmd(enc, peerId) =>
            enc.underlyingMsg match
              case ETHPackets.NewPooledTransactionHashes(_, _, hashes) => peerId -> hashes
              case other                                               => fail(s"Expected an announcement, got $other")
          case other => fail(s"Expected an announcement, got $other")
        }
        .toSet

    def rejected: Map[String, Long] = metrics.snapshot.rejected
    def replaced: Long = metrics.snapshot.replaced

  private def newKey(): AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
  private def funded(balance: BigInt = Rich, nonce: BigInt = 0, code: Boolean = false): Account =
    Account(
      nonce = UInt256(nonce),
      balance = UInt256(balance),
      codeHash = if code then CodeHash(ByteString(crypto.kec256(Array[Byte](1)))) else Account.EmptyCodeHash
    )

  private def dynamic(
      cfg: BlockchainConfig,
      nonce: BigInt = 0,
      maxFee: BigInt = 2 * Gwei,
      tip: BigInt = Gwei,
      value: BigInt = 1
  ): TransactionWithDynamicFee =
    TransactionWithDynamicFee(
      cfg.chainId.value,
      nonce,
      tip,
      maxFee,
      GasAmount(21_000),
      Some(Address(0x42)),
      value,
      ByteString.empty,
      Nil
    )

  private def legacy(nonce: BigInt = 0, price: BigInt = 2 * Gwei, value: BigInt = 1): LegacyTransaction =
    LegacyTransaction(nonce, GasPrice(price), GasAmount(21_000), Some(Address(0x42)), value, ByteString.empty)

  private def signed(tx: Transaction, k: AsymmetricCipherKeyPair)(using cfg: BlockchainConfig): SignedTransaction =
    SignedTransaction.sign(tx, k, Some(cfg.chainId.value))

  // ---------------------------------------------------------------------------------------------------------------

  // Spec 029 FR-034, FR-037: the pool counts what it refuses and replaces, and answers its size without a copy.
  // Counting changes no result: each case below is one the tests after it already pin.
  "the pool's counters" should "move by one for a refusal and a replacement, and change no answer" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val k = newKey()
    val stx = signed(dynamic(sepolia), k)
    pool.metrics.snapshot shouldBe TxPoolMetrics.Snapshot(Map.empty, 0, 0, 0, 0, 0, 0)
    pool.submit(stx, funded()) shouldBe Right(())
    pool.metrics.snapshot.rejected shouldBe empty
    pool.submit(stx, funded()).left.map(_.message) shouldBe Left("already known")
    pool.metrics.snapshot.rejected shouldBe Map("AlreadyKnown" -> 1L)
    // The same nonce with both caps raised by the bump takes its place: one replacement.
    val better = signed(dynamic(sepolia, maxFee = 4 * Gwei, tip = 2 * Gwei), k)
    pool.submit(better, funded()) shouldBe Right(())
    pool.metrics.snapshot.replaced shouldBe 1L
    pool.metrics.snapshot.rejected shouldBe Map("AlreadyKnown" -> 1L)
    pool.pooled shouldBe Seq(better)
  }

  "the pool's size" should "be answered without its transactions: the count, the blob count and the capacity" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    pool.size shouldBe PoolSize(0, 0, pool.size.capacity)
    pool.size.capacity should be > 0
    pool.submit(signed(dynamic(sepolia), newKey()), funded()) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia), newKey()), funded()) shouldBe Right(())
    val size = pool.size
    (size.size, size.blobs) shouldBe (2, 0)
    size.size shouldBe pool.pooled.size
  }

  "a local submission on ETH" should "be refused as already known when the same tx is pooled" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val k = newKey()
    val stx = signed(dynamic(sepolia), k)
    pool.submit(stx, funded()) shouldBe Right(())
    pool.submit(stx, funded()).left.map(_.message) shouldBe Left("already known")
    pool.pooled shouldBe Seq(stx)
  }

  it should "replace a pooled tx of the same nonce only with both caps raised by the price bump" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val k = newKey()
    val first = signed(dynamic(sepolia, maxFee = 20 * Gwei, tip = 10 * Gwei), k)
    pool.submit(first, funded()) shouldBe Right(())
    // +5% on both caps; the fee cap at +10% but the tip unchanged
    pool
      .submit(signed(dynamic(sepolia, maxFee = 21 * Gwei, tip = 10_500_000_000L), k), funded())
      .left
      .map(_.message) shouldBe
      Left("replacement transaction underpriced")
    pool.submit(signed(dynamic(sepolia, maxFee = 22 * Gwei, tip = 10 * Gwei), k), funded()).left.map(_.message) shouldBe
      Left("replacement transaction underpriced")
    // exactly +10% on both: replaces
    val replacement = signed(dynamic(sepolia, maxFee = 22 * Gwei, tip = 11 * Gwei), k)
    pool.submit(replacement, funded()) shouldBe Right(())
    pool.pooled shouldBe Seq(replacement)
  }

  it should "apply the configured price bump" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead, bump = 20)
    import pool.given
    val k = newKey()
    pool.submit(signed(dynamic(sepolia, maxFee = 20 * Gwei, tip = 10 * Gwei), k), funded()) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, maxFee = 22 * Gwei, tip = 11 * Gwei), k), funded()).left.map(_.message) shouldBe
      Left("replacement transaction underpriced")
    pool.submit(signed(dynamic(sepolia, maxFee = 24 * Gwei, tip = 12 * Gwei), k), funded()) shouldBe Right(())
  }

  it should "refuse a tx the balance cannot cover on top of the sender's pending txs" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val k = newKey()
    val cost = TxAdmission.upfrontCost(dynamic(sepolia))
    val account = funded(balance = cost * 3 / 2)
    pool.submit(signed(dynamic(sepolia, nonce = 0), k), account) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, nonce = 1), k), account).left.map(_.message) shouldBe Left(
      s"insufficient funds for gas * price + value: balance ${cost * 3 / 2}, queued cost $cost, tx cost $cost, " +
        s"overshot ${cost * 2 - cost * 3 / 2}"
    )
  }

  it should "count only the executable run toward the overdraft, not a gapped tx" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val k = newKey()
    val cost = TxAdmission.upfrontCost(dynamic(sepolia))
    val account = funded(balance = cost)
    pool.submit(signed(dynamic(sepolia, nonce = 5), k), account) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, nonce = 0), k), account) shouldBe Right(())
  }

  it should "refuse a replacement whose extra cost overdraws the pending txs" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val k = newKey()
    val cost = TxAdmission.upfrontCost(dynamic(sepolia))
    val bumped = dynamic(sepolia, maxFee = 4 * Gwei, tip = 2 * Gwei)
    val bump = TxAdmission.upfrontCost(bumped) - cost
    val account = funded(balance = 2 * cost + bump - 1)
    pool.submit(signed(dynamic(sepolia, nonce = 0), k), account) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, nonce = 1), k), account) shouldBe Right(())
    pool.submit(signed(bumped, k), account).left.map(_.message) shouldBe Left(
      s"insufficient funds for gas * price + value: balance ${2 * cost + bump - 1}, queued cost ${2 * cost}, " +
        s"tx bumped $bump, overshot 1"
    )
  }

  it should "hold a delegated sender to one in-flight tx, from Prague" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val k = newKey()
    val delegated = funded(code = true)
    pool.submit(signed(dynamic(sepolia, nonce = 1), k), delegated).left.map(_.message) shouldBe
      Left("gapped-nonce tx from delegated accounts")
    pool.submit(signed(dynamic(sepolia, nonce = 0), k), delegated) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, nonce = 1), k), delegated).left.map(_.message) shouldBe
      Left("in-flight transaction limit reached for delegated accounts")
    // replacing the one in flight is allowed
    pool.submit(signed(dynamic(sepolia, nonce = 0, maxFee = 4 * Gwei, tip = 2 * Gwei), k), delegated) shouldBe Right(())
  }

  it should "not apply the delegation limit before set-code transactions exist (Cancun head)" taggedAs UnitTest in {
    val pool = new Pool(sepolia, cancunHead)
    import pool.given
    val k = newKey()
    pool.submit(signed(dynamic(sepolia, nonce = 0), k), funded(code = true)) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, nonce = 1), k), funded(code = true)) shouldBe Right(())
  }

  /** An EIP-7702 authorization of `delegate` signed by `authority`. */
  private def authorization(authority: AsymmetricCipherKeyPair)(using cfg: BlockchainConfig): SetCodeAuthorization =
    val chainId = cfg.chainId.value
    val delegate = Address(0x77)
    val hash = crypto.kec256(
      rlp.encode(
        PrefixedRLPEncodable(
          0x05,
          RLPList(toEncodeable(chainId), toEncodeable(delegate.toArray), toEncodeable(BigInt(0)))
        )
      )
    )
    val sig = ECDSASignature.sign(hash, authority)
    SetCodeAuthorization(chainId, delegate, 0, sig.v - 27, sig.r, sig.s)

  private def setCode(nonce: BigInt, auths: List[SetCodeAuthorization])(using cfg: BlockchainConfig) =
    SetCodeTransaction(
      cfg.chainId.value,
      nonce,
      Gwei,
      2 * Gwei,
      GasAmount(100_000),
      Some(Address(0x42)),
      0,
      ByteString.empty,
      Nil,
      auths
    )

  it should "recover an authorization's authority as go-ethereum does" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val authority = newKey()
    TxAdmission.setCodeAuthorities(setCode(0, List(authorization(authority), authorization(authority)))) shouldBe
      Seq(Address(authority))
  }

  it should "hold a sender a pooled set-code tx authorizes to one in-flight tx" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val (sender, authority) = (newKey(), newKey())
    pool.submit(signed(setCode(0, List(authorization(authority))), sender), funded()) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, nonce = 0), authority), funded()) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, nonce = 1), authority), funded()).left.map(_.message) shouldBe
      Left("in-flight transaction limit reached for delegated accounts")
  }

  it should "refuse a set-code tx whose authority has more than one pooled tx" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val (sender, authority) = (newKey(), newKey())
    pool.submit(signed(dynamic(sepolia, nonce = 0), authority), funded()) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, nonce = 1), authority), funded()) shouldBe Right(())
    pool.submit(signed(setCode(0, List(authorization(authority))), sender), funded()).left.map(_.message) shouldBe
      Left("authority already reserved")
  }

  it should "report blobpool's replacement detail for a blob tx, at blobpool's 100% bump" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val k = newKey()
    def blob(maxFee: BigInt, tip: BigInt, blobFee: BigInt) = BlobTransaction(
      sepolia.chainId.value,
      0,
      tip,
      maxFee,
      GasAmount(21_000),
      Some(Address(0x42)),
      0,
      ByteString.empty,
      Nil,
      blobFee,
      List(BlobVersionedHash(ByteString(Array.fill[Byte](32)(1))))
    )
    pool.submit(signed(blob(20 * Gwei, 10 * Gwei, 10 * Gwei), k), funded()) shouldBe Right(())
    def refusal(tx: BlobTransaction) = pool.submit(signed(tx, k), funded()).left.map(_.message)
    refusal(blob(20 * Gwei, 11 * Gwei, 11 * Gwei)) shouldBe
      Left(s"replacement transaction underpriced: new tx gas fee cap ${20 * Gwei} <= ${20 * Gwei} queued")
    refusal(blob(22 * Gwei, 11 * Gwei, 10 * Gwei)) shouldBe
      Left(s"replacement transaction underpriced: new tx blob gas fee cap ${10 * Gwei} <= ${10 * Gwei} queued")
    // +10% is enough in the legacy pool, not here
    refusal(blob(22 * Gwei, 11 * Gwei, 11 * Gwei)) shouldBe Left(
      s"replacement transaction underpriced: new tx gas fee cap ${22 * Gwei} < ${20 * Gwei} queued + 100% replacement penalty"
    )
    refusal(blob(40 * Gwei, 19 * Gwei, 20 * Gwei)) shouldBe Left(
      s"replacement transaction underpriced: new tx gas tip cap ${19 * Gwei} < ${10 * Gwei} queued + 100% replacement penalty"
    )
    pool.submit(signed(blob(40 * Gwei, 20 * Gwei, 20 * Gwei), k), funded()) shouldBe Right(())
  }

  private def blobTx(nonce: BigInt = 0, maxFee: BigInt = 20 * Gwei, tip: BigInt = 10 * Gwei)(using
      cfg: BlockchainConfig
  ): BlobTransaction =
    BlobTransaction(
      cfg.chainId.value,
      nonce,
      tip,
      maxFee,
      GasAmount(21_000),
      Some(Address(0x42)),
      0,
      ByteString.empty,
      Nil,
      10 * Gwei,
      List(BlobVersionedHash(ByteString(Array.fill[Byte](32)(1))))
    )

  // go-ethereum's subpool reservation (core/txpool/reserver.go, txpool.ErrAlreadyReserved): a sender's txs live in the
  // blob subpool or the legacy one (every other type), never both.
  it should "refuse a blob tx from a sender with a pooled non-blob tx: address already reserved" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val k = newKey()
    val first = signed(dynamic(sepolia, nonce = 0), k)
    pool.submit(first, funded()) shouldBe Right(())
    pool.submit(signed(blobTx(nonce = 1), k), funded()).left.map(_.message) shouldBe Left("address already reserved")
    // a queued (gapped) legacy-pool tx holds the sender too (legacypool reserves on pending or queued)
    val k2 = newKey()
    pool.submit(signed(dynamic(sepolia, nonce = 4), k2), funded()) shouldBe Right(())
    pool.submit(signed(blobTx(nonce = 0), k2), funded()).left.map(_.message) shouldBe Left("address already reserved")
    pool.pooled.toSet shouldBe Set(first, signed(dynamic(sepolia, nonce = 4), k2))
  }

  it should "refuse a non-blob tx from a sender with a pooled blob tx, a same-nonce one included" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val k = newKey()
    val blob = signed(blobTx(nonce = 0), k)
    pool.submit(blob, funded()) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, nonce = 1), k), funded()).left.map(_.message) shouldBe
      Left("address already reserved")
    // not a replacement across subpools, whatever its price
    pool
      .submit(signed(dynamic(sepolia, nonce = 0, maxFee = 100 * Gwei, tip = 50 * Gwei), k), funded())
      .left
      .map(_.message) shouldBe Left("address already reserved")
    pool.submit(signed(legacy(nonce = 1), k), funded()).left.map(_.message) shouldBe Left("address already reserved")
    pool.pooled shouldBe Seq(blob)
  }

  it should "still replace within the sender's subpool under the price-bump rules" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val (legacyKey, blobKey) = (newKey(), newKey())
    pool.submit(signed(dynamic(sepolia, maxFee = 20 * Gwei, tip = 10 * Gwei), legacyKey), funded()) shouldBe Right(())
    pool.submit(signed(legacy(price = 30 * Gwei), legacyKey), funded()) shouldBe Right(())
    pool.submit(signed(blobTx(maxFee = 20 * Gwei, tip = 10 * Gwei), blobKey), funded()) shouldBe Right(())
    pool.submit(signed(blobTx(maxFee = 20 * Gwei, tip = 10 * Gwei, nonce = 1), blobKey), funded()) shouldBe Right(())
    pool.submit(signed(blobTx(maxFee = 30 * Gwei, tip = 15 * Gwei), blobKey), funded()).left.map(_.message) shouldBe
      Left(
        s"replacement transaction underpriced: new tx blob gas fee cap ${10 * Gwei} <= ${10 * Gwei} queued"
      )
  }

  it should "release the reservation once the sender's txs leave the pool" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val k = newKey()
    val blob = signed(blobTx(nonce = 0), k)
    pool.submit(blob, funded()) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, nonce = 0), k), funded()).left.map(_.message) shouldBe
      Left("address already reserved")
    pool.ref ! RemoveTransactions(Seq(blob))
    eventually(pool.pooled shouldBe empty)
    val next = signed(dynamic(sepolia, nonce = 0), k)
    pool.submit(next, funded()) shouldBe Right(())
    pool.pooled shouldBe Seq(next)
  }

  it should "not reserve the sender for a nonce-gapped blob tx (blobpool's gapped buffer holds no reservation)" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val k = newKey()
    pool.submit(signed(blobTx(nonce = 2), k), funded()) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, nonce = 0), k), funded()) shouldBe Right(())
  }

  // go-ethereum admits the legacy tx into legacypool while the gapped blob tx waits, unreserved, in blobpool's gapped
  // buffer (dropped later when its Hold fails). fukuii's one pool keeps one tx per (sender, nonce): the local legacy tx
  // takes the gapped blob tx's place (addOrOverride), with no price bump across subpools.
  it should "let a non-blob tx take the place of a gapped blob tx of the same nonce" taggedAs UnitTest in {
    val pool = new Pool(sepolia, pragueHead)
    import pool.given
    val k = newKey()
    pool.submit(signed(blobTx(nonce = 2, maxFee = 40 * Gwei, tip = 20 * Gwei), k), funded()) shouldBe Right(())
    val cheaper = signed(dynamic(sepolia, nonce = 2), k)
    pool.submit(cheaper, funded()) shouldBe Right(())
    pool.pooled shouldBe Seq(cheaper)
  }

  // B-880 (owner's decision, 2026-12-12): of the pool-state rules, ETC applies the replacement price bump alone, as
  // core-geth's legacypool `list.Add` does to a local tx. Before, a cheaper tx of the same nonce replaced the pooled one.
  "a local submission on Mordor" should "meet the replacement price bump and no other pool-state rule" taggedAs UnitTest in {
    val pool = new Pool(mordor, mordorHead)
    import pool.given
    val k = newKey()
    val stx = signed(legacy(price = 20 * Gwei), k)
    pool.submit(stx, funded()) shouldBe Right(())
    // the same tx sent again is not a replacement, and not refused as already known on ETC
    pool.submit(stx, funded()) shouldBe Right(())
    // a cheaper tx of the same nonce no longer replaces it
    pool.submit(signed(legacy(price = 10 * Gwei), k), funded()).left.map(_.message) shouldBe
      Left("replacement transaction underpriced")
    // nor one a wei short of the 10% bump
    pool.submit(signed(legacy(price = 22 * Gwei - 1), k), funded()).left.map(_.message) shouldBe
      Left("replacement transaction underpriced")
    pool.pooled shouldBe Seq(stx)
    pool.rejected shouldBe Map("ReplaceUnderpriced" -> 2L)
    // exactly 10% more replaces it
    val bumped = signed(legacy(price = 22 * Gwei), k)
    pool.submit(bumped, funded()) shouldBe Right(())
    pool.pooled shouldBe Seq(bumped)
    pool.replaced shouldBe 1L
    // and no overdraft across pending txs
    val cost = TxAdmission.upfrontCost(legacy())
    pool.submit(signed(legacy(nonce = 1), k), funded(balance = cost)) shouldBe Right(())
  }

  it should "not apply the subpool reservation on Mordor" taggedAs UnitTest in {
    val pool = new Pool(mordor, mordorHead)
    import pool.given
    val k = newKey()
    pool.submit(signed(legacy(nonce = 0), k), funded()) shouldBe Right(())
    TxAdmission.poolStateRulesApply shouldBe false
    pool.submit(signed(blobTx(nonce = 1), k), funded()) shouldBe Right(())
  }

  // ---------------------------------------------------------------------------------------------------------------

  "a peer's txs on ETH" should "meet the overdraft rule against the sender's pooled txs" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val sender = Address(k)
    val cost = TxAdmission.upfrontCost(dynamic(sepolia))
    val pool = new Pool(sepolia, pragueHead, state = Map(sender -> funded(balance = cost * 3 / 2)))
    val txs = (0 to 1).map(n => SignedTransactionWithSender(signed(dynamic(sepolia, nonce = n), k), sender))
    pool.ref ! ProperSignedTransactions(txs.toSet, PeerId("peer"))
    eventually(pool.pooled shouldBe Seq(txs.head.tx))
  }

  it should "meet the subpool reservation: a non-blob tx from a sender with a pooled blob tx is dropped" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val (k, other) = (newKey(), newKey())
    val (sender, otherSender) = (Address(k), Address(other))
    val pool = new Pool(sepolia, pragueHead, state = Map(sender -> funded(), otherSender -> funded()))
    val blob = signed(blobTx(nonce = 0), k)
    pool.submit(blob, funded()) shouldBe Right(())
    val reserved = signed(dynamic(sepolia, nonce = 1), k)
    val control = signed(dynamic(sepolia, nonce = 0), other) // admitted in the same batch, so the batch was decided
    pool.ref ! ProperSignedTransactions(
      Set(SignedTransactionWithSender(reserved, sender), SignedTransactionWithSender(control, otherSender)),
      PeerId("peer")
    )
    eventually(pool.pooled.toSet shouldBe Set(blob, control))
  }

  "a peer's txs on Mordor" should "not meet it: the pool keeps its behaviour from before" taggedAs UnitTest in {
    given BlockchainConfig = mordor
    val k = newKey()
    val sender = Address(k)
    val cost = TxAdmission.upfrontCost(legacy())
    val pool = new Pool(mordor, mordorHead, state = Map(sender -> funded(balance = cost * 3 / 2)))
    val txs = (0 to 1).map(n => SignedTransactionWithSender(signed(legacy(nonce = n), k), sender))
    pool.ref ! ProperSignedTransactions(txs.toSet, PeerId("peer"))
    eventually(pool.pooled.toSet shouldBe txs.map(_.tx).toSet)
  }

  // ---- B-875: a peer's tx at the nonce of a pooled one ------------------------------------------------------------
  //
  // go-ethereum's and core-geth's legacypool `list.Add` take a remote replacement as a local one: both the fee cap and
  // the tip cap raised by the price bump (10%; blobpool's 100% on all three fees). The pending-nonce gate, added for
  // hive's devp2p InvalidTxs, used to drop every one; it still drops a used nonce with no pooled tx at it.

  "a peer's tx at the nonce of a pooled one" should "replace it on ETH with both caps raised 10%, not a wei less" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded()))
    val original = signed(dynamic(sepolia, maxFee = 20 * Gwei, tip = 10 * Gwei), k)
    pool.fromPeer("a", original)
    pool.pooled shouldBe Seq(original)
    pool.fromPeer(
      "b",
      signed(dynamic(sepolia, maxFee = 22 * Gwei - 1, tip = 11 * Gwei), k),
      signed(dynamic(sepolia, maxFee = 22 * Gwei, tip = 11 * Gwei - 1), k)
    )
    pool.pooled shouldBe Seq(original)
    pool.rejected shouldBe Map("ReplaceUnderpriced" -> 2L)
    val replacement = signed(dynamic(sepolia, maxFee = 22 * Gwei, tip = 11 * Gwei), k)
    pool.fromPeer("b", replacement)
    pool.pooled shouldBe Seq(replacement)
    pool.replaced shouldBe 1L
  }

  it should "replace a legacy tx on ETH at 10% more gas price, not a wei less" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded()))
    val original = signed(legacy(price = 20 * Gwei), k)
    pool.fromPeer("a", original)
    pool.fromPeer("b", signed(legacy(price = 22 * Gwei - 1), k))
    pool.pooled shouldBe Seq(original)
    val replacement = signed(legacy(price = 22 * Gwei), k)
    pool.fromPeer("b", replacement)
    pool.pooled shouldBe Seq(replacement)
    pool.rejected shouldBe Map("ReplaceUnderpriced" -> 1L)
  }

  it should "replace a blob tx only with all three fees doubled (blobpool's 100%)" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded()))
    def blob(maxFee: BigInt, tip: BigInt, blobFee: BigInt) =
      signed(blobTx(maxFee = maxFee, tip = tip).copy(maxFeePerBlobGas = blobFee), k)
    val original = blob(20 * Gwei, 10 * Gwei, 10 * Gwei)
    pool.submit(original, funded()) shouldBe Right(())
    pool.fromPeer("b", blob(40 * Gwei - 1, 20 * Gwei, 20 * Gwei))
    pool.fromPeer("b", blob(40 * Gwei, 20 * Gwei - 1, 20 * Gwei))
    pool.fromPeer("b", blob(40 * Gwei, 20 * Gwei, 20 * Gwei - 1))
    pool.pooled shouldBe Seq(original)
    pool.rejected shouldBe Map("ReplaceUnderpricedDetail" -> 3L)
    val replacement = blob(40 * Gwei, 20 * Gwei, 20 * Gwei)
    pool.fromPeer("b", replacement)
    pool.pooled shouldBe Seq(replacement)
  }

  it should "replace it on Mordor under core-geth's rule, both caps raised 10%, a wei-level price too" taggedAs UnitTest in {
    given BlockchainConfig = mordor
    val (k, w) = (newKey(), newKey())
    val pool = new Pool(mordor, mordorHead, state = Map(Address(k) -> funded(), Address(w) -> funded()))
    val original = signed(legacy(price = 20 * Gwei), k)
    pool.fromPeer("a", original)
    pool.fromPeer("b", signed(legacy(price = 22 * Gwei - 1), k))
    pool.pooled shouldBe Seq(original)
    pool.rejected shouldBe Map("ReplaceUnderpriced" -> 1L)
    val replacement = signed(legacy(price = 22 * Gwei), k)
    pool.fromPeer("b", replacement)
    pool.pooled shouldBe Seq(replacement)
    // at 1 wei the 10% threshold rounds down to 1: the price must still rise
    val oneWei = signed(legacy(price = 1), w)
    pool.fromPeer("a", oneWei)
    pool.fromPeer("b", signed(legacy(price = 1, value = 2), w))
    pool.pooled.toSet shouldBe Set(replacement, oneWei)
    val twoWei = signed(legacy(price = 2), w)
    pool.fromPeer("b", twoWei)
    pool.pooled.toSet shouldBe Set(replacement, twoWei)
    pool.rejected shouldBe Map("ReplaceUnderpriced" -> 2L)
    pool.replaced shouldBe 2L
  }

  it should "be announced to the peers that do not have it, and the replaced tx not again" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded()))
    val (a, b) = (pool.connectPeer("a"), pool.connectPeer("b"))
    val original = signed(dynamic(sepolia, maxFee = 20 * Gwei, tip = 10 * Gwei), k)
    pool.fromPeer("a", original)
    pool.announced(1) shouldBe Set(b.id -> Seq(original.hash.value))
    val replacement = signed(dynamic(sepolia, maxFee = 22 * Gwei, tip = 11 * Gwei), k)
    pool.fromPeer("b", replacement)
    pool.announced(1) shouldBe Set(a.id -> Seq(replacement.hash.value))
    pool.pooled shouldBe Seq(replacement)
    // a peer that connects now is announced the replacement alone
    val c = pool.connectPeer("c")
    pool.announced(1) shouldBe Set(c.id -> Seq(replacement.hash.value))
    pool.network.expectNoMessage(100.millis)
  }

  it should "keep the sender's later txs, and the pending-nonce gate where it was" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded()))
    val txs = (0 to 2).map(n => signed(dynamic(sepolia, nonce = n, maxFee = 20 * Gwei, tip = 10 * Gwei), k))
    pool.fromPeer("a", txs*)
    pool.pooled.toSet shouldBe txs.toSet
    val replacement = signed(dynamic(sepolia, nonce = 1, maxFee = 22 * Gwei, tip = 11 * Gwei), k)
    pool.fromPeer("b", replacement)
    pool.pooled.toSet shouldBe Set(txs(0), replacement, txs(2))
    // judged against the replacement now: its own 10% is needed
    pool.fromPeer("b", signed(dynamic(sepolia, nonce = 1, maxFee = 24 * Gwei, tip = 12 * Gwei), k))
    pool.pooled.toSet shouldBe Set(txs(0), replacement, txs(2))
    pool.rejected shouldBe Map("ReplaceUnderpriced" -> 1L)
    // the next nonce is still taken
    val next = signed(dynamic(sepolia, nonce = 3), k)
    pool.fromPeer("a", next)
    pool.pooled.toSet shouldBe Set(txs(0), replacement, txs(2), next)
  }

  // B-879 is the batch case at large; this pins that two replacements of one pooled tx in a batch leave one tx there:
  // the second is judged against the first, pooled by then, whichever of them comes first.
  it should "judge a second replacement in the same message against the first" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded()))
    val original = signed(dynamic(sepolia, maxFee = 100 * Gwei, tip = 100 * Gwei), k)
    pool.fromPeer("a", original)
    val plus10 = signed(dynamic(sepolia, maxFee = 110 * Gwei, tip = 110 * Gwei), k)
    val plus21 = signed(dynamic(sepolia, maxFee = 121 * Gwei, tip = 121 * Gwei), k)
    pool.fromPeer("b", plus10, plus21)
    // plus21 is 10% over plus10: it ends pooled alone in either order
    pool.pooled shouldBe Seq(plus21)
  }

  // B-895: below the gate at a nonce the pool holds no tx at, the account's nonce at the head decides, as in go-ethereum
  // and core-geth, which have no such gate. Before, the tx was dropped until a block spent the nonce.
  for (cfg, head, name) <- Seq((sepolia, pragueHead, "ETH"), (mordor, mordorHead, "ETC")) do
    it should s"be taken at a nonce the pool holds no tx at, where the account's nonce allows it ($name)" taggedAs UnitTest in {
      given BlockchainConfig = cfg
      val k = newKey()
      val pool = new Pool(cfg, head, state = Map(Address(k) -> funded()))
      val txs = (0 to 1).map(n => signed(legacy(nonce = n), k))
      pool.fromPeer("a", txs*)
      pool.ref ! RemoveTransactions(Seq(txs(0)))
      // the sender's later tx is still pooled, so its gate stands above nonce 0; the account's nonce is 0
      val again = signed(legacy(nonce = 0, value = 2), k)
      pool.fromPeer("b", again)
      pool.pooled.toSet shouldBe Set(txs(1), again)
      pool.rejected shouldBe Map.empty
    }

  for (cfg, head, name) <- Seq((sepolia, pragueHead, "ETH"), (mordor, mordorHead, "ETC")) do
    it should s"be refused by the account's nonce at a nonce the chain used, below the gate ($name)" taggedAs UnitTest in {
      given BlockchainConfig = cfg
      val k = newKey()
      val pool = new Pool(cfg, head, state = Map(Address(k) -> funded(nonce = 1)))
      val txs = (1 to 2).map(n => signed(legacy(nonce = n), k))
      pool.fromPeer("a", txs*)
      pool.fromPeer("b", signed(legacy(nonce = 0), k))
      pool.pooled.toSet shouldBe txs.toSet
      pool.rejected shouldBe Map("NonceTooLow" -> 1L)
    }

    // forge's review: two txs at one nonce below the gate, in one message, are judged against each other
    it should s"leave one of two txs delivered together at a nonce the pool holds no tx at ($name)" taggedAs UnitTest in {
      given BlockchainConfig = cfg
      val k = newKey()
      val pool = new Pool(cfg, head, state = Map(Address(k) -> funded()))
      val txs = (0 to 1).map(n => signed(legacy(nonce = n), k))
      pool.fromPeer("a", txs*)
      pool.ref ! RemoveTransactions(Seq(txs(0)))
      val low = signed(legacy(nonce = 0, price = 20 * Gwei), k)
      val high = signed(legacy(nonce = 0, price = 22 * Gwei), k)
      pool.fromPeer("b", low, high)
      // 10% over the other: it ends pooled alone at its nonce, whichever of them is judged first
      pool.pooled.toSet shouldBe Set(txs(1), high)
    }

  it should "not be taken at a nonce the pool holds no tx at while the head's state cannot be read, uncounted" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead) // no state: the pool reads none
    pool.connectPeer("b")
    val txs = (0 to 1).map(n => signed(dynamic(sepolia, nonce = n), k))
    pool.fromPeer("a", txs*)
    pool.ref ! RemoveTransactions(Seq(txs(0)))
    // the gate is set again from what is left of the sender, nonce 1: it stands, so nonce 0 may be one the chain used
    pool.fromPeer("b", signed(dynamic(sepolia, nonce = 0, value = 2), k))
    pool.pooled shouldBe Seq(txs(1))
    pool.rejected shouldBe Map("NonceBelowPending" -> 1L)
    // and a tx at the pooled nonce is still a replacement, which is not judged without state either
    pool.fromPeer("b", signed(dynamic(sepolia, nonce = 1, maxFee = 40 * Gwei, tip = 20 * Gwei), k))
    pool.pooled shouldBe Seq(txs(1))
    pool.rejected shouldBe Map("NonceBelowPending" -> 1L, "ReplacementWithoutState" -> 1L)
    pool.metrics.snapshot.floodCounted shouldBe 0L
  }

  // B-895: the gate is set again from what the pool holds of a sender whose tx left unmined. Each of these pools reads
  // no state, where a tx below a gate left standing is not taken: taken again, the gate is gone.
  "a sender's pending-nonce gate" should "go with its last tx when that ages out" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val now = new java.util.concurrent.atomic.AtomicLong(1_000_000L)
    val pool = new Pool(sepolia, pragueHead, timeout = 1.minute, clock = () => now.get())
    val tx = signed(dynamic(sepolia, nonce = 5), k)
    pool.fromPeer("a", tx)
    pool.pooled shouldBe Seq(tx)
    now.addAndGet(1.minute.toMillis)
    pool.fromPeer("b", tx)
    pool.pooled shouldBe Seq(tx)
    pool.rejected shouldBe Map.empty
    pool.metrics.snapshot.expired shouldBe 1L
  }

  it should "go with its last tx when the pool's size pushes that out" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val pool = new Pool(sepolia, pragueHead, capacity = 2)
    val first = signed(dynamic(sepolia, nonce = 5), newKey())
    val others = (1 to 2).map(_ => signed(dynamic(sepolia, maxFee = 20 * Gwei, tip = 10 * Gwei), newKey()))
    pool.fromPeer("a", first)
    others.foreach(pool.fromPeer("a", _))
    pool.pooled.toSet shouldBe others.toSet
    pool.metrics.snapshot.evicted shouldBe 1L
    pool.ref ! RemoveTransactions(Seq(others(0)))
    pool.fromPeer("b", first)
    pool.pooled.toSet shouldBe Set(others(1), first)
    pool.rejected shouldBe Map.empty
  }

  it should "go with its last tx when that is removed" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead)
    val tx = signed(dynamic(sepolia, nonce = 5), k)
    pool.fromPeer("a", tx)
    pool.ref ! RemoveTransactions(Seq(tx))
    pool.fromPeer("b", tx)
    pool.pooled shouldBe Seq(tx)
    pool.rejected shouldBe Map.empty
  }

  "a peer's tx at the nonce of a pooled one" should "be refused at a nonce below the account's, the stale pooled tx kept for the head to remove" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded(nonce = 1)))
    val stale = signed(dynamic(sepolia, maxFee = 20 * Gwei, tip = 10 * Gwei), k)
    pool.submit(stale, funded()) shouldBe Right(())
    pool.fromPeer("b", signed(dynamic(sepolia, maxFee = 22 * Gwei, tip = 11 * Gwei), k))
    pool.pooled shouldBe Seq(stale)
    pool.rejected shouldBe Map("NonceTooLow" -> 1L)
  }

  private def announceTo(pool: Pool, peer: String, tx: SignedTransaction): Unit =
    pool.ref ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.NewPooledTransactionHashes(Seq(2.toByte), Seq(BigInt(150)), Seq(tx.hash.value)),
        PeerId(peer)
      )
    )

  /** The hashes of the next GetPooledTransactions the pool sends within a second, if one. */
  private def requested(pool: Pool): Option[Seq[ByteString]] =
    @scala.annotation.tailrec
    def next(): Option[Seq[ByteString]] =
      scala.util.Try(pool.network.receiveMessage(1.second)).toOption match
        case None => None
        case Some(NetworkPeerManagerActor.SendMessageCmd(enc, _)) =>
          enc.underlyingMsg match
            case ETHPackets.GetPooledTransactions(_, hashes) => Some(hashes)
            case _                                           => next()
        case Some(_) => next()
    next()

  it should "not fetch again a hash it refused for a reason that stays true, whoever announces it (B-884)" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded(nonce = 1)))
    pool.connectPeer("a")
    pool.connectPeer("b")
    pool.connectPeer("c")
    val stale = signed(dynamic(sepolia, nonce = 0), k)
    pool.fromPeer("a", stale)
    eventually(pool.rejected shouldBe Map("NonceTooLow" -> 1L))
    // b announces something unknown: asked for; then the refused one: not
    val other = signed(dynamic(sepolia, nonce = 1), newKey())
    announceTo(pool, "b", other)
    requested(pool) shouldBe Some(Seq(other.hash.value))
    // another peer (b has the request for `other` in flight): the refused hash is not asked for
    announceTo(pool, "c", stale)
    pool.network.expectNoMessage(300.millis)
  }

  it should "fetch again a hash it refused for want of state, which is the node's own reason" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val pool = new Pool(sepolia, pragueHead) // no state: a replacement of a pooled tx cannot be checked
    pool.connectPeer("a")
    pool.connectPeer("b")
    val k = newKey()
    val first = signed(dynamic(sepolia, nonce = 0, maxFee = 2 * Gwei, tip = Gwei), k)
    val replacement = signed(dynamic(sepolia, nonce = 0, maxFee = 40 * Gwei, tip = 20 * Gwei), k)
    pool.fromPeer("a", first)
    pool.pooled shouldBe Seq(first)
    pool.fromPeer("a", replacement)
    eventually(pool.rejected shouldBe Map("ReplacementWithoutState" -> 1L))
    announceTo(pool, "b", replacement)
    requested(pool) shouldBe Some(Seq(replacement.hash.value))
  }

  it should "be refused while the head's state cannot be read" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead) // no state: the pool reads none
    val original = signed(dynamic(sepolia, maxFee = 20 * Gwei, tip = 10 * Gwei), k)
    pool.submit(original, funded()) shouldBe Right(())
    pool.fromPeer("b", signed(dynamic(sepolia, maxFee = 40 * Gwei, tip = 20 * Gwei), k))
    pool.pooled shouldBe Seq(original)
    pool.rejected shouldBe Map("ReplacementWithoutState" -> 1L)
  }

  it should "count nothing against the peer for a replacement it cannot judge without state (B-873)" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead) // no state: the pool reads none
    pool.connectPeer("b")
    val original = signed(dynamic(sepolia, maxFee = 20 * Gwei, tip = 10 * Gwei), k)
    pool.submit(original, funded()) shouldBe Right(())
    pool.fromPeer("b", signed(dynamic(sepolia, maxFee = 40 * Gwei, tip = 20 * Gwei), k))
    pool.pooled shouldBe Seq(original) // judged: the pool answered
    pool.rejected shouldBe Map("ReplacementWithoutState" -> 1L)
    pool.metrics.snapshot.floodCounted shouldBe 0L
  }

  it should "meet the overdraft rule on ETH: the bump's extra cost on top of the pending txs" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val old = dynamic(sepolia, nonce = 1, maxFee = 20 * Gwei, tip = 10 * Gwei)
    val bump = dynamic(sepolia, nonce = 1, maxFee = 22 * Gwei, tip = 11 * Gwei)
    val (c0, c1) = (TxAdmission.upfrontCost(old), TxAdmission.upfrontCost(bump))
    // covers both pending txs and the replacement alone, not the pending txs with the bump
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded(balance = c0 + c1 - 1)))
    val txs = Seq(signed(old.copy(nonce = 0), k), signed(old, k))
    pool.fromPeer("a", txs*)
    pool.pooled.toSet shouldBe txs.toSet
    pool.fromPeer("b", signed(bump, k))
    pool.pooled.toSet shouldBe txs.toSet
    pool.rejected shouldBe Map("InsufficientFundsBumped" -> 1L)
  }

  it should "replace it when delivered in a PooledTransactions reply too" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded()))
    val original = signed(dynamic(sepolia, maxFee = 20 * Gwei, tip = 10 * Gwei), k)
    pool.deliveredBy("a", original)
    pool.pooled shouldBe Seq(original)
    pool.deliveredBy("b", signed(dynamic(sepolia, maxFee = 21 * Gwei, tip = 11 * Gwei), k))
    pool.pooled shouldBe Seq(original)
    val replacement = signed(dynamic(sepolia, maxFee = 22 * Gwei, tip = 11 * Gwei), k)
    pool.deliveredBy("b", replacement)
    pool.pooled shouldBe Seq(replacement)
    pool.rejected shouldBe Map("ReplaceUnderpriced" -> 1L)
  }

  // ---- B-875 review: the order a replacement takes, and the rules it meets ------------------------------------------

  // W1: the tx it replaces leaves before it goes in, so a full pool pushes nobody else out.
  "a replacement in a full pool" should "leave every other tx pooled and the pool's size unchanged" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded()))
    val capacity = poolConfigWith(TxPoolConfig.DefaultPriceBump).txPoolSize
    val bystanders = (1 until capacity).map(_ => signed(dynamic(sepolia), newKey()))
    bystanders.foreach(stx => pool.submit(stx, funded()) shouldBe Right(()))
    val original = signed(dynamic(sepolia, maxFee = 20 * Gwei, tip = 10 * Gwei), k)
    pool.fromPeer("a", original)
    pool.size.size shouldBe capacity
    val replacement = signed(dynamic(sepolia, maxFee = 22 * Gwei, tip = 11 * Gwei), k)
    pool.fromPeer("b", replacement)
    pool.size.size shouldBe capacity
    pool.pooled.toSet shouldBe bystanders.toSet + replacement
    pool.replaced shouldBe 1L
    pool.metrics.snapshot.evicted shouldBe 0L
  }

  // ---- B-1344: a full pool keeps the transactions that pay most ----------------------------------------------------

  /** A small pool, and a funded key per sender. */
  private class Full(cfg: BlockchainConfig, head: BlockHeader, val keys: Seq[AsymmetricCipherKeyPair], capacity: Int)
      extends Pool(cfg, head, state = keys.map(k => Address(k) -> funded()).toMap, capacity = capacity):
    def tx(from: Int, price: BigInt, nonce: BigInt = 0): SignedTransaction =
      signed(legacy(nonce, price * Gwei), keys(from))(using cfg)
    def evicted: Long = metrics.snapshot.evicted
    def sender(stx: SignedTransaction): Address = SignedTransaction.getSender(stx)(using cfg).get

  for (cfg, head, name) <- Seq((sepolia, pragueHead, "ETH"), (mordor, mordorHead, "ETC")) do
    def full(senders: Int, capacity: Int): Full = new Full(cfg, head, Seq.fill(senders)(newKey()), capacity)

    "a full pool" should s"make room for a transaction by the one that pays least ($name)" taggedAs UnitTest in {
      val pool = full(senders = 5, capacity = 3)
      import pool.tx
      val (a, b, c) = (tx(0, 3), tx(1, 2), tx(2, 4))
      pool.fromPeer("a", a, b)
      pool.submit(c, funded()) shouldBe Right(())
      pool.evicted shouldBe 0L
      val d = tx(3, 5)
      pool.fromPeer("a", d)
      pool.pooled.toSet shouldBe Set(a, c, d)
      val e = tx(4, 6)
      pool.submit(e, funded()) shouldBe Right(())
      pool.pooled.toSet shouldBe Set(c, d, e)
      pool.evicted shouldBe 2L
    }

    it should s"refuse one that pays no more than the least, and change nothing ($name)" taggedAs UnitTest in {
      val pool = full(senders = 4, capacity = 2)
      import pool.tx
      val held = Seq(tx(0, 3), tx(1, 3))
      pool.fromPeer("a", held*)
      pool.fromPeer("a", tx(2, 2))
      pool.fromPeer("a", tx(2, 3))
      pool.pooled.toSet shouldBe held.toSet
      pool.rejected shouldBe Map("PoolFull" -> 2L)
      pool.evicted shouldBe 0L
    }

    it should s"count a large transaction by its size, and push out all it takes the place of or none ($name)" taggedAs UnitTest in {
      val pool = full(senders = 6, capacity = 4)
      import pool.tx
      def large(from: Int, price: BigInt): SignedTransaction =
        signed(withGas(0, 4_000_000, data = 70 * 1024).copy(gasPrice = GasPrice(price * Gwei)), pool.keys(from))(using
          cfg
        )
      val held = (0 until 4).map(n => tx(n, n + 2))
      pool.fromPeer("a", held*)
      pool.pooled should have size 4
      // it ranks above two, and needs the room of three
      pool.fromPeer("a", large(4, 4))
      pool.pooled.toSet shouldBe held.toSet
      pool.evicted shouldBe 0L
      val better = large(4, 9)
      pool.fromPeer("a", better)
      pool.pooled.toSet shouldBe Set(held(3), better)
      pool.evicted shouldBe 3L
    }

    it should s"take a replacement, which needs no room ($name)" taggedAs UnitTest in {
      val pool = full(senders = 2, capacity = 2)
      import pool.tx
      val high = tx(0, 9)
      pool.fromPeer("a", high, tx(1, 2))
      val better = tx(1, 3)
      pool.fromPeer("a", better)
      pool.pooled.toSet shouldBe Set(high, better)
      pool.evicted shouldBe 0L
    }

    it should s"evict a sender's last nonce, never one that others wait for ($name)" taggedAs UnitTest in {
      val pool = full(senders = 2, capacity = 3)
      import pool.tx
      val own = Seq(tx(0, 2, 0), tx(0, 9, 1), tx(0, 9, 2))
      pool.fromPeer("a", own*)
      val other = tx(1, 3)
      pool.fromPeer("a", other)
      pool.pooled.toSet shouldBe own.take(2).toSet + other
      // the nonce it left is free again, for one that pays more than the last now there
      pool.fromPeer("b", tx(0, 9, 0))
      pool.fromPeer("b", tx(0, 8, 2))
      pool.pooled.toSet shouldBe Set(tx(0, 9, 0), own(1), tx(0, 8, 2))
    }

    it should s"rank a sender's transactions past the first ${PoolRanking.SenderSlots} below everyone's ($name)" taggedAs UnitTest in {
      val capacity = PoolRanking.SenderSlots + 2
      val pool = full(senders = 4, capacity = capacity)
      import pool.tx
      val own = (0 until capacity).map(n => tx(0, 50, n))
      pool.fromPeer("a", own*)
      pool.pooled should have size capacity.toLong
      val others = Seq(tx(1, 2), tx(2, 2))
      pool.fromPeer("a", others*)
      pool.pooled.toSet shouldBe (own.take(PoolRanking.SenderSlots) ++ others).toSet
      pool.fromPeer("a", tx(3, 2))
      pool.pooled.toSet shouldBe (own.take(PoolRanking.SenderSlots) ++ others).toSet
    }

    it should s"evict one that waits for an earlier nonce, or that its sender can no longer pay, first ($name)" taggedAs UnitTest in {
      val pool = full(senders = 5, capacity = 3)
      import pool.tx
      val (poor, plain) = (tx(0, 30), tx(1, 3))
      pool.fromPeer("a", tx(2, 50, nonce = 4), poor, plain)
      pool.pooled should have size 3
      val one = tx(3, 2)
      pool.fromPeer("a", one)
      pool.pooled.toSet shouldBe Set(poor, plain, one)
      // a block takes the sender's balance
      val accounts = pool.keys.map(k => Address(k) -> funded()).toMap
      pool.moveOnto(accounts.updated(Address(pool.keys.head), funded(balance = 1)))
      val two = tx(4, 2)
      pool.fromPeer("a", two)
      pool.pooled.toSet shouldBe Set(plain, one, two)
    }

    it should s"not fetch again what it evicted or refused ($name)" taggedAs UnitTest in {
      val pool = full(senders = 3, capacity = 1)
      import pool.tx
      val (low, high, lower) = (tx(0, 3), tx(1, 4), tx(2, 2))
      pool.fromPeer("a", low)
      pool.fromPeer("a", high)
      pool.fromPeer("a", lower)
      pool.pooled shouldBe Seq(high)
      val fresh = tx(2, 9)
      val _ = pool.connectPeer("b")
      Seq(low, lower, fresh).foreach(announceTo(pool, "b", _))
      requested(pool) shouldBe Some(Seq(fresh.hash.value))
    }

    it should s"keep the transactions submitted here, up to half of it, whatever they pay (B-736, $name)" taggedAs UnitTest in {
      val pool = full(senders = 8, capacity = 4)
      import pool.tx
      val mine = Seq(tx(0, 2), tx(1, 2))
      pool.fromPeer("a", (2 to 5).map(tx(_, 9))*)
      mine.foreach(pool.submit(_, funded()) shouldBe Right(()))
      pool.pooled should contain allElementsOf mine
      pool.size.size shouldBe 4
      // past the half, as anyone's
      pool.submit(tx(6, 2), funded()) shouldBe Left(Rejection.PoolFull)
      val better = tx(6, 20)
      pool.submit(better, funded()) shouldBe Right(())
      pool.fromPeer("a", tx(7, 30))
      pool.pooled.toSet shouldBe mine.toSet ++ Set(better, tx(7, 30))
      // one that leaves gives its place up
      pool.ref ! RemoveTransactions(mine.take(1))
      pool.fromPeer("a", tx(2, 40))
      pool.submit(tx(5, 2), funded()) shouldBe Right(())
      pool.pooled.toSet shouldBe Set(mine(1), tx(7, 30), tx(2, 40), tx(5, 2))
    }

    it should s"not keep one submitted here that the chain cannot include ($name)" taggedAs UnitTest in {
      val pool = full(senders = 4, capacity = 2)
      import pool.tx
      val gapped = tx(0, 50, nonce = 3)
      pool.submit(gapped, funded()) shouldBe Right(())
      val others = Seq(tx(1, 2), tx(2, 2))
      others.foreach(pool.fromPeer("a", _))
      pool.pooled.toSet shouldBe others.toSet
    }

    it should s"take one submitted here back when its block leaves the chain ($name)" taggedAs UnitTest in {
      val pool = full(senders = 4, capacity = 2)
      import pool.tx
      val accounts = pool.keys.map(k => Address(k) -> funded()).toMap
      val mine = tx(0, 3)
      pool.submit(mine, funded()) shouldBe Right(())
      pool.moveOnto(accounts.updated(Address(pool.keys.head), funded(nonce = 1)), mine)
      pool.fromPeer("a", tx(1, 3), tx(2, 3))
      pool.pooled should have size 2
      pool.moveOff(accounts, mine)
      pool.pooled should (contain(mine).and(have) size 2)
    }

    it should s"rank what is pooled behind a block's transactions once all of those are back ($name)" taggedAs UnitTest in {
      val pool = full(senders = 4, capacity = 4)
      import pool.tx
      val accounts = pool.keys.map(k => Address(k) -> funded()).toMap
      // two senders, each with a transaction pooled behind the one in the block
      val (back, behind) = (Seq(tx(0, 9), tx(1, 9)), Seq(tx(0, 9, 1), tx(1, 9, 1)))
      pool.moveOnto(accounts.map { case (a, _) =>
        a -> funded(nonce = if back.exists(pool.sender(_) == a) then 1 else 0)
      })
      pool.fromPeer("a", behind ++ Seq(tx(2, 2), tx(3, 2))*)
      pool.pooled should have size 4
      pool.moveOff(accounts, back*)
      pool.pooled.toSet shouldBe (back ++ behind).toSet
    }

    it should s"rank one submitted here by its account when its sender's other leaves for it ($name)" taggedAs UnitTest in {
      val pool = full(senders = 4, capacity = 3)
      import pool.tx
      // the half is taken
      pool.submit(tx(1, 9), funded()) shouldBe Right(())
      pool.fromPeer("a", tx(0, 9, nonce = 5), tx(2, 2))
      pool.pooled should have size 3
      val mine = tx(0, 9)
      pool.submit(mine, funded()) shouldBe Right(())
      pool.fromPeer("a", tx(3, 5))
      pool.pooled.toSet shouldBe Set(tx(1, 9), mine, tx(3, 5))
    }

    "a sender" should s"have at most ${PoolRanking.GappedSlots} transactions wait for an earlier nonce ($name)" taggedAs UnitTest in {
      val pool = full(senders = 1, capacity = 300)
      import pool.tx
      val gapped = (1 to PoolRanking.GappedSlots).map(n => tx(0, 2, n))
      pool.fromPeer("a", gapped*)
      pool.fromPeer("a", tx(0, 2, PoolRanking.GappedSlots + 1))
      pool.pooled.toSet shouldBe gapped.toSet
      pool.rejected shouldBe Map("GappedLimit" -> 1L)
      val first = tx(0, 2)
      pool.fromPeer("a", first, tx(0, 2, PoolRanking.GappedSlots + 1))
      pool.pooled should have size (PoolRanking.GappedSlots + 2).toLong
    }

  it should "rank by what it pays the proposer at the next base fee, not by the tip it names (ETH)" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val keys = Seq.fill(3)(newKey())
    val pool = new Pool(sepolia, pragueHead, state = keys.map(k => Address(k) -> funded()).toMap, capacity = 2)
    val base = com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator.calcBaseFee(pragueHead, sepolia)
    val capped = signed(dynamic(sepolia, maxFee = base + Gwei, tip = base + Gwei), keys(0))
    val plain = signed(dynamic(sepolia, maxFee = base + 9 * Gwei, tip = 3 * Gwei), keys(1))
    val one = signed(dynamic(sepolia, maxFee = base + 9 * Gwei, tip = 2 * Gwei), keys(2))
    pool.fromPeer("a", capped, plain)
    pool.fromPeer("a", one)
    pool.pooled.toSet shouldBe Set(plain, one)
  }

  // ---- B-1344: every transaction meets the head's gas rules and the size limit, whoever sent it --------------------

  private val osakaHead: BlockHeader = pragueHead.copy(unixTimestamp = Timestamp(ts(_.osakaTimestamp)))

  private def withGas(nonce: BigInt, gas: BigInt, data: Int = 0, creates: Boolean = false): LegacyTransaction =
    LegacyTransaction(
      nonce,
      GasPrice(2 * Gwei),
      GasAmount(gas),
      Option.unless(creates)(Address(0x42)),
      1,
      ByteString(new Array[Byte](data))
    )

  for (cfg, head, name) <- Seq((sepolia, pragueHead, "ETH"), (mordor, mordorHead, "ETC")) do
    "a peer's transaction" should s"be refused above the head's gas limit, and taken at it ($name)" taggedAs UnitTest in {
      given BlockchainConfig = cfg
      val (over, at) = (newKey(), newKey())
      val pool = new Pool(cfg, head, state = Map(Address(over) -> funded(), Address(at) -> funded()))
      val limit = head.gasLimit.value
      val fits = signed(withGas(0, limit), at)
      pool.fromPeer("a", signed(withGas(0, limit + 1), over), fits)
      pool.pooled shouldBe Seq(fits)
      pool.rejected shouldBe Map("ExceedsBlockGasLimit" -> 1L)
    }

    it should s"be refused above the size limit, from a peer and submitted here ($name)" taggedAs UnitTest in {
      given BlockchainConfig = cfg
      val roomy = head.copy(gasLimit = GasAmount(60_000_000))
      val (over, under) = (newKey(), newKey())
      val pool = new Pool(cfg, roomy, state = Map(Address(over) -> funded(), Address(under) -> funded()))
      val limit = TxAdmission.MaxTxSize.toInt
      val large = signed(withGas(0, 10_000_000, data = limit), over)
      val fits = signed(withGas(0, 10_000_000, data = limit - 200), under)
      pool.fromPeer("a", large, fits)
      pool.pooled shouldBe Seq(fits)
      pool.rejected shouldBe Map("OversizedData" -> 1L)
      def local(stx: SignedTransaction) =
        TxAdmission.validateLocal(stx, None, roomy, _ => Some(funded()), _ => None).left.map(_.productPrefix)
      local(large) shouldBe Left("OversizedData")
      local(fits).isRight shouldBe true
    }

    it should s"not return to the pool when the new head's gas limit is below its own ($name)" taggedAs UnitTest in {
      given BlockchainConfig = cfg
      val k = newKey()
      val pool = new Pool(cfg, head, state = Map(Address(k) -> funded()))
      pool.ref ! HeadReset(Nil, Seq(signed(withGas(0, head.gasLimit.value + 1), k)))
      pool.pooled shouldBe empty
    }

  "a peer's transaction" should "be refused above EIP-7825's gas cap from Osaka on, and taken at it" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val (over, at) = (newKey(), newKey())
    val pool = new Pool(sepolia, osakaHead, state = Map(Address(over) -> funded(), Address(at) -> funded()))
    val cap = com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator.TxGasLimitCap
    val fits = signed(withGas(0, cap), at)
    pool.fromPeer("a", signed(withGas(0, cap + 1), over), fits)
    pool.pooled shouldBe Seq(fits)
    pool.rejected shouldBe Map("GasLimitTooHigh" -> 1L)
  }

  "a transaction back from a reorganised block" should "return past the size limit and the gas cap, which a block took" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val (large, gas) = (newKey(), newKey())
    val pool = new Pool(sepolia, osakaHead, state = Map(Address(large) -> funded(), Address(gas) -> funded()))
    val cap = com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator.TxGasLimitCap
    val txs = Seq(
      signed(withGas(0, 10_000_000, data = TxAdmission.MaxTxSize.toInt), large),
      signed(withGas(0, cap + 1), gas)
    )
    pool.ref ! HeadReset(Nil, txs)
    pool.pooled.toSet shouldBe txs.toSet
  }

  "the size limit of a blob transaction" should "count its blobs, and not its sidecar's proofs" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    def blobTx(blobs: Int, data: Int) = signed(
      BlobTransaction(
        sepolia.chainId.value,
        0,
        Gwei,
        2 * Gwei,
        GasAmount(16_000_000),
        Some(Address(0x42)),
        0,
        ByteString(new Array[Byte](data)),
        Nil,
        Gwei,
        List.fill(blobs)(BlobVersionedHash(ByteString(1.toByte +: new Array[Byte](31))))
      ),
      k
    )
    def refused(blobs: Int, data: Int) =
      TxAdmission.headRejection(blobTx(blobs, data), osakaHead).map(_.productPrefix)
    refused(1, 800_000) shouldBe None
    refused(1, 920_000) shouldBe Some("OversizedData")
    refused(6, 250_000) shouldBe None
    refused(6, 263_000) shouldBe Some("OversizedData")
  }

  "a peer's transaction" should "be refused with init code past EIP-3860's limit" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded()))
    pool.fromPeer("a", signed(withGas(0, 10_000_000, data = 49_153, creates = true), k))
    pool.pooled shouldBe empty
    pool.rejected shouldBe Map("InitCodeTooLarge" -> 1L)
  }

  // ---- B-1344: at each head, the transactions whose nonce the chain has used leave ----------------------------------

  for (cfg, head, name) <- Seq((sepolia, pragueHead, "ETH"), (mordor, mordorHead, "ETC")) do
    "a new head" should s"drop the transactions whose nonce another one used, from a peer and submitted here ($name)" taggedAs UnitTest in {
      given BlockchainConfig = cfg
      val (k, l) = (newKey(), newKey())
      val at = Map(Address(k) -> funded(), Address(l) -> funded())
      val pool = new Pool(cfg, head, state = at)
      val (spent, next) = (signed(legacy(nonce = 0), k), signed(legacy(nonce = 1), k))
      pool.fromPeer("a", spent, next)
      val mine = signed(legacy(nonce = 0), l)
      pool.submit(mine, funded()) shouldBe Right(())
      pool.pooled.toSet shouldBe Set(spent, next, mine)
      def other(k: AsymmetricCipherKeyPair) = signed(legacy(nonce = 0, value = 2), k)
      pool.moveOnto(at.transform((_, _) => funded(nonce = 1)), other(k), other(l))
      pool.pooled shouldBe Seq(next)
      // its nonce is free again, and not held by a mark of what left
      pool.fromPeer("b", signed(legacy(nonce = 1), l))
      pool.pooled should have size 2
    }

    it should s"read the senders of its block at once, and the others over the next heads ($name)" taggedAs UnitTest in {
      given BlockchainConfig = cfg
      val keys = Seq.fill(PendingTransactionsManager.AccountsPerHead + 20)(newKey())
      val before = keys.map(k => Address(k) -> funded()).toMap
      val after = before.transform((_, _) => funded(nonce = 1))
      val pool = new Pool(cfg, head, state = before, capacity = 1000)
      pool.fromPeer("a", keys.map(k => signed(legacy(), k))*)
      pool.pooled should have size keys.size.toLong
      val last = pool.pooled.last
      val sender = SignedTransaction.getSender(last).get
      val key = keys.find(Address(_) == sender).get
      pool.moveOnto(after, signed(legacy(value = 2), key))
      pool.pooled should not contain last
      pool.pooled should have size 19
      pool.moveOnto(after)
      pool.pooled shouldBe empty
    }

  it should "change nothing where its state cannot be read" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded()))
    val tx = signed(legacy(), k)
    pool.fromPeer("a", tx)
    pool.pooled shouldBe Seq(tx)
    pool.moveOntoUnread()
    pool.pooled shouldBe Seq(tx)
  }

  // W2: a reinjected tx that would replace a pooled one, refused at the new head, leaves the pooled one where it was.
  for (cfg, name) <- Seq((sepolia, "ETH"), (mordor, "ETC")) do
    "a reset's reinjected replacement the new head refuses" should s"leave the pooled tx in place ($name)" taggedAs UnitTest in {
      given BlockchainConfig = cfg
      val k = newKey()
      def tx(price: BigInt): SignedTransaction =
        if cfg == sepolia then signed(dynamic(cfg, maxFee = price, tip = price / 2), k)
        else signed(legacy(price = price), k)
      val original = tx(20 * Gwei)
      // the account pays for the pooled tx, not for its bumped version
      val pool = new Pool(
        cfg,
        if cfg == sepolia then pragueHead else mordorHead,
        state = Map(Address(k) -> funded(balance = TxAdmission.upfrontCost(original.tx)))
      )
      pool.fromPeer("a", original)
      pool.pooled shouldBe Seq(original)
      pool.ref ! HeadReset(Nil, Seq(tx(22 * Gwei)))
      pool.pooled shouldBe Seq(original)
      pool.replaced shouldBe 0L
      pool.rejected shouldBe Map("InsufficientFunds" -> 1L)
    }

  // W3: on ETC a replacement must also leave the sender's later pending txs affordable (core-geth's `validateTx`).
  "a replacement on Mordor" should "be refused when the bump overdraws the sender's pending txs, from a peer" taggedAs UnitTest in {
    given BlockchainConfig = mordor
    val k = newKey()
    val (c0, c1) =
      (TxAdmission.upfrontCost(legacy(price = 20 * Gwei)), TxAdmission.upfrontCost(legacy(price = 22 * Gwei)))
    val pool = new Pool(mordor, mordorHead, state = Map(Address(k) -> funded(balance = c0 + c1 - 1)))
    val txs = (0 to 1).map(n => signed(legacy(nonce = n, price = 20 * Gwei), k))
    pool.fromPeer("a", txs*)
    pool.pooled.toSet shouldBe txs.toSet
    pool.fromPeer("b", signed(legacy(nonce = 0, price = 22 * Gwei), k))
    pool.pooled.toSet shouldBe txs.toSet
    pool.rejected shouldBe Map("InsufficientFundsBumped" -> 1L)
  }

  it should "be refused when the bump overdraws the sender's pending txs, submitted locally" taggedAs UnitTest in {
    given BlockchainConfig = mordor
    val pool = new Pool(mordor, mordorHead)
    val k = newKey()
    val (c0, c1) =
      (TxAdmission.upfrontCost(legacy(price = 20 * Gwei)), TxAdmission.upfrontCost(legacy(price = 22 * Gwei)))
    val account = funded(balance = c0 + c1 - 1)
    val txs = (0 to 1).map(n => signed(legacy(nonce = n, price = 20 * Gwei), k))
    txs.foreach(stx => pool.submit(stx, account) shouldBe Right(()))
    pool.submit(signed(legacy(nonce = 0, price = 22 * Gwei), k), account).left.map(_.productPrefix) shouldBe
      Left("InsufficientFundsBumped")
    pool.pooled.toSet shouldBe txs.toSet
    // with a wei more it is affordable, and replaces
    val bumped = signed(legacy(nonce = 0, price = 22 * Gwei), k)
    pool.submit(bumped, funded(balance = c0 + c1)) shouldBe Right(())
    pool.pooled.toSet shouldBe Set(bumped, txs(1))
  }

  // W4 (B-879): two txs at one sender and nonce are judged against each other, in whichever order they come, in two
  // messages or in one (one message is admitted in (sender, nonce, hash) order: the pair is chosen to come either way).
  for (cfg, name) <- Seq((sepolia, "ETH"), (mordor, "ETC")) do
    "two txs at one sender and nonce" should s"leave the one 10% above the other, in either order ($name)" taggedAs UnitTest in {
      given BlockchainConfig = cfg
      val k = newKey()
      def tx(price: BigInt, value: BigInt = 1): SignedTransaction =
        if cfg == sepolia then signed(dynamic(cfg, maxFee = price, tip = price, value = value), k)
        else signed(legacy(price = price, value = value), k)
      def newPool() =
        new Pool(cfg, if cfg == sepolia then pragueHead else mordorHead, state = Map(Address(k) -> funded()))
      val higher = tx(110 * Gwei)
      // in two messages, each order
      locally {
        val pool = newPool()
        val lower = tx(100 * Gwei)
        pool.fromPeer("a", lower)
        pool.fromPeer("b", higher)
        pool.pooled shouldBe Seq(higher)
      }
      locally {
        val pool = newPool()
        pool.fromPeer("a", higher)
        pool.fromPeer("b", tx(100 * Gwei))
        pool.pooled shouldBe Seq(higher)
      }
      // in one message: a lower tx whose hash sorts before the higher one's, and one whose hash sorts after it
      def lowerSorting(before: Boolean): SignedTransaction =
        Iterator
          .from(1)
          .map(v => tx(100 * Gwei, value = v))
          .find(l => (l.hash.toHex < higher.hash.toHex) == before)
          .get
      for before <- Seq(true, false) do
        val pool = newPool()
        pool.fromPeer("a", lowerSorting(before), higher)
        pool.pooled shouldBe Seq(higher)
    }

  // N6a: the threshold is rounded down, as `list.Add`'s integer division does: 15 * 110 / 100 = 16.
  "the replacement threshold" should "round down: 15 wei is replaced at 16, not at 15" taggedAs UnitTest in {
    given BlockchainConfig = mordor
    val k = newKey()
    val pool = new Pool(mordor, mordorHead, state = Map(Address(k) -> funded()))
    val original = signed(legacy(price = 15), k)
    pool.fromPeer("a", original)
    pool.fromPeer("b", signed(legacy(price = 15, value = 2), k))
    pool.pooled shouldBe Seq(original)
    val replacement = signed(legacy(price = 16), k)
    pool.fromPeer("b", replacement)
    pool.pooled shouldBe Seq(replacement)
  }

  // N6d: the subpool reservation decides across blob and non-blob txs at one nonce, before the price bump.
  "a peer's replacement across subpools on ETH" should "be refused over an executable blob tx, and a blob tx over a non-blob one" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val (k, l) = (newKey(), newKey())
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded(), Address(l) -> funded()))
    val blob = signed(blobTx(nonce = 0), k)
    pool.submit(blob, funded()) shouldBe Right(())
    pool.fromPeer("b", signed(dynamic(sepolia, maxFee = 100 * Gwei, tip = 50 * Gwei), k))
    val plain = signed(dynamic(sepolia, nonce = 0), l)
    pool.submit(plain, funded()) shouldBe Right(())
    pool.fromPeer("b", signed(blobTx(nonce = 0, maxFee = 100 * Gwei, tip = 50 * Gwei), l))
    pool.pooled.toSet shouldBe Set(blob, plain)
    pool.rejected shouldBe Map("AlreadyReserved" -> 2L)
  }

  // N1, pinned as it is: a gapped blob tx holds no reservation (blobpool's gapped buffer), so a non-blob tx at its nonce
  // takes its place without the price bump (the bump compares within a subpool); go-ethereum keeps both for a while.
  it should "let a non-blob tx take a gapped blob tx's place, no bump needed (N1, as today)" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded()))
    pool.submit(signed(blobTx(nonce = 2, maxFee = 40 * Gwei, tip = 20 * Gwei), k), funded()) shouldBe Right(())
    val cheaper = signed(dynamic(sepolia, nonce = 2), k)
    pool.fromPeer("b", cheaper)
    pool.pooled shouldBe Seq(cheaper)
  }

  // N6e: EIP-7702's delegation limit for a peer's replacement, and the authorities of a replaced set-code tx.
  "a peer's tx from a delegated sender" should "replace its pending tx, and be refused at another nonce" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val delegated = funded(code = true)
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> delegated))
    pool.submit(signed(dynamic(sepolia, maxFee = 20 * Gwei, tip = 10 * Gwei), k), delegated) shouldBe Right(())
    val replacement = signed(dynamic(sepolia, maxFee = 22 * Gwei, tip = 11 * Gwei), k)
    pool.fromPeer("b", replacement)
    pool.pooled shouldBe Seq(replacement)
    pool.fromPeer("b", signed(dynamic(sepolia, nonce = 1), k))
    pool.pooled shouldBe Seq(replacement)
    pool.rejected shouldBe Map("InflightTxLimitReached" -> 1L)
  }

  "a peer's replacement of a set-code tx" should "release the authorities it named" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val (sender, authority) = (newKey(), newKey())
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(sender) -> funded()))
    pool.submit(signed(setCode(0, List(authorization(authority))), sender), funded()) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, nonce = 0), authority), funded()) shouldBe Right(())
    pool.submit(signed(dynamic(sepolia, nonce = 1), authority), funded()).left.map(_.message) shouldBe
      Left("in-flight transaction limit reached for delegated accounts")
    // setCode's caps are 2 and 1 Gwei: a plain tx at twice both replaces it
    val replacement = signed(dynamic(sepolia, maxFee = 4 * Gwei, tip = 2 * Gwei), sender)
    pool.fromPeer("b", replacement)
    pool.pooled.toSet should contain(replacement)
    pool.submit(signed(dynamic(sepolia, nonce = 1), authority), funded()) shouldBe Right(())
  }

  // N6h: the Mordor paths the first tests did not take.
  "a peer's replacement on Mordor" should "be taken from a PooledTransactions reply too" taggedAs UnitTest in {
    given BlockchainConfig = mordor
    val k = newKey()
    val pool = new Pool(mordor, mordorHead, state = Map(Address(k) -> funded()))
    val original = signed(legacy(price = 20 * Gwei), k)
    pool.deliveredBy("a", original)
    pool.deliveredBy("b", signed(legacy(price = 22 * Gwei - 1), k))
    pool.pooled shouldBe Seq(original)
    val replacement = signed(legacy(price = 22 * Gwei), k)
    pool.deliveredBy("b", replacement)
    pool.pooled shouldBe Seq(replacement)
  }

  it should "be refused while the head's state cannot be read" taggedAs UnitTest in {
    given BlockchainConfig = mordor
    val k = newKey()
    val pool = new Pool(mordor, mordorHead)
    val original = signed(legacy(price = 20 * Gwei), k)
    pool.submit(original, funded()) shouldBe Right(())
    pool.fromPeer("b", signed(legacy(price = 40 * Gwei), k))
    pool.pooled shouldBe Seq(original)
    pool.rejected shouldBe Map("ReplacementWithoutState" -> 1L)
  }

  // hive's devp2p InvalidTxs (go-ethereum cmd/devp2p/internal/ethtest/suite.go TestInvalidTxs): after a valid tx with
  // tip 1 wei and the fee cap at the base fee, txs at its nonce with the same fees and another gas limit or value must
  // be neither pooled nor announced. The pending-nonce gate used to drop them; the price bump refuses them now.
  "hive's InvalidTxs shape" should "refuse a same-fee tx at a pooled nonce as underpriced, and announce nothing" taggedAs UnitTest in {
    val cfg = sepolia.copy(minTip = BigInt(1))
    given BlockchainConfig = cfg
    val k = newKey()
    val pool = new Pool(cfg, pragueHead, state = Map(Address(k) -> funded()))
    val b = pool.connectPeer("b")
    def tx(gas: Int, value: BigInt): SignedTransaction =
      signed(dynamic(cfg, maxFee = Gwei, tip = 1, value = value).copy(gasLimit = GasAmount(gas)), k)
    val valid = tx(30_000, 0)
    pool.fromPeer("a", valid)
    pool.announced(1) shouldBe Set(b.id -> Seq(valid.hash.value))
    pool.fromPeer("a", tx(100_000, 0), tx(30_000, 1), tx(5_000_000, 0))
    pool.pooled shouldBe Seq(valid)
    pool.rejected shouldBe Map("ReplaceUnderpriced" -> 3L)
    pool.network.expectNoMessage(100.millis)
  }

  "txPool.price-bump and blob-price-bump" should "default to go-ethereum's 10 and 100, below 1 read as default" taggedAs UnitTest in {
    TxPoolConfig(shipped.getConfig("fukuii")).priceBump shouldBe 10
    TxPoolConfig(
      ConfigFactory.parseString("txPool.price-bump = 25").withFallback(shipped.getConfig("fukuii"))
    ).priceBump shouldBe 25
    TxPoolConfig(
      ConfigFactory.parseString("txPool.price-bump = 0").withFallback(shipped.getConfig("fukuii"))
    ).priceBump shouldBe 10
    TxPoolConfig(shipped.getConfig("fukuii")).blobPriceBump shouldBe 100
    TxPoolConfig(
      ConfigFactory.parseString("txPool.blob-price-bump = 0").withFallback(shipped.getConfig("fukuii"))
    ).blobPriceBump shouldBe 100
  }

  "txPool.blob-full-fetch-percent" should "be 100 unless set, and 15 to 100 whatever it is set to" taggedAs UnitTest in {
    val fukuii = shipped.getConfig("fukuii")
    TxPoolConfig(fukuii).blobFullFetchPercent shouldBe 100
    TxPoolConfig(fukuii.withoutPath("txPool.blob-full-fetch-percent")).blobFullFetchPercent shouldBe 100
    for (set, read) <- Seq(100 -> 100, 40 -> 40, 15 -> 15, 14 -> 15, 0 -> 15, -3 -> 15, 101 -> 100) do
      TxPoolConfig(
        ConfigFactory.parseString(s"txPool.blob-full-fetch-percent = $set").withFallback(fukuii)
      ).blobFullFetchPercent shouldBe read
  }

  // B-907: without the head's state, the rules that read only the pool still apply; the subpool reservation first.
  "a peer's tx while the head's state cannot be read" should "be refused AlreadyReserved when its sender holds a blob tx and it is not one (B-907)" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead) // no state: the pool reads none
    pool.connectPeer("b")
    val blob = signed(blobTx(nonce = 0), k)
    pool.submit(blob, funded()) shouldBe Right(())
    pool.fromPeer("b", signed(dynamic(sepolia, nonce = 1), k))
    pool.pooled shouldBe Seq(blob) // judged: the pool answered, and reported the delivery to flood control
    pool.rejected shouldBe Map("AlreadyReserved" -> 1L)
    // not counted against the peer (B-907 review N1): with the state, a gapped blob would not have held it, so the
    // refusal is the node's conservative choice for its unreadable state (the counted case is the next test's)
    pool.metrics.snapshot.floodCounted shouldBe 0L
  }

  it should "be refused AlreadyReserved when it is a blob tx and its sender holds another type, and taken behind one of its own subpool (B-907)" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val (k, l) = (newKey(), newKey())
    val pool = new Pool(sepolia, pragueHead) // no state: the pool reads none
    pool.connectPeer("b")
    val plain = signed(dynamic(sepolia, nonce = 0), k)
    pool.submit(plain, funded()) shouldBe Right(())
    pool.fromPeer("b", signed(blobTx(nonce = 1), k))
    pool.pooled shouldBe Seq(plain)
    pool.rejected shouldBe Map("AlreadyReserved" -> 1L)
    // counted: a non-blob tx holds a blob one with the state too, so this one the state would not have decided
    pool.metrics.snapshot.floodCounted shouldBe 1L
    // not narrowed beyond the reservation: a non-blob tx behind a non-blob one is taken without state, as before
    val own = signed(legacy(nonce = 0), l)
    pool.submit(own, funded()) shouldBe Right(())
    val next = signed(legacy(nonce = 1), l)
    pool.fromPeer("b", next)
    pool.pooled.toSet shouldBe Set(plain, own, next)
  }
