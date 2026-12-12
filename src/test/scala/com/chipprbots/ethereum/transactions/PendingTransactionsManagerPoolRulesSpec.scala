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

  def poolConfigWith(bump: Int): TxPoolConfig = new TxPoolConfig:
    override val txPoolSize: Int = 300
    override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val priceBump: Int = bump

  /** A pool for `cfg`; with `state`, its best block is `head` over that state (the peer path reads it). */
  class Pool(
      val cfg: BlockchainConfig,
      val head: BlockHeader,
      bump: Int = TxPoolConfig.DefaultPriceBump,
      state: Map[Address, Account] = Map.empty
  ):
    given BlockchainConfig = cfg

    private val stateStorage = StateStorage.createTestStateStorage(EphemDataSource())._1
    private val stateRoot: Array[Byte] =
      state
        .foldLeft(
          MerklePatriciaTrie[Array[Byte], Account](stateStorage.getBackingStorage(0))(using
            defaultByteArraySerializable,
            Account.accountSerializer
          )
        ) { case (trie, (address, account)) => trie.put(crypto.kec256(address.toArray), account) }
        .getRootHash
    private val best = Block(head.copy(stateRoot = TrieRoot(ByteString(stateRoot))), BlockBody.empty)
    // The reader holds the state: the pool reads the best block's accounts through it (`stateAt`).
    private val reader: BlockchainReader = new BlockchainReader(null, null, null, stateStorage, null, null, null, null):
      override def getBestBlockHeader: Option[BlockHeader] = Some(best.header)
      override def getBestBlock: Option[Block] = Some(best)

    /** This pool's own counters (spec 029 FR-034): no other suite's pool moves them. */
    val metrics = new TxPoolMetrics

    /** What the pool sends peers: its announcements. */
    val network: TestProbe[NetworkPeerManagerActor.Command] = createTestProbe[NetworkPeerManagerActor.Command]()

    val ref: ActorRef[Command] = spawn(
      PendingTransactionsManager(
        poolConfigWith(bump),
        createTestProbe[PeerManagerActor.Command]().ref,
        network.ref,
        createTestProbe[PeerEventBusActor.Command]().ref,
        spawn(Topic[NewPendingTransaction](s"pending-${java.util.UUID.randomUUID()}")),
        blockchainReader = reader,
        stateStorage = if state.isEmpty then null else stateStorage,
        chainConfig = cfg,
        metrics = metrics
      )
    )

    def size: PoolSize =
      val probe = createTestProbe[PoolSize]()
      ref ! GetPoolSizeReq(probe.ref)
      probe.receiveMessage(5.seconds)

    def submit(stx: SignedTransaction, account: Account): Either[Rejection, Unit] =
      val probe = createTestProbe[Either[Rejection, Unit]]()
      ref ! SubmitLocalTransaction(stx, SignedTransaction.getSender(stx).get, account, head, None, probe.ref)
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

  it should "still be dropped at a used nonce the pool holds no tx at" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded()))
    val txs = (0 to 1).map(n => signed(dynamic(sepolia, nonce = n, maxFee = 20 * Gwei, tip = 10 * Gwei), k))
    pool.fromPeer("a", txs*)
    pool.ref ! RemoveTransactions(Seq(txs(0)))
    // the account's nonce is still 0, so only the gate stands in its way
    pool.fromPeer("b", signed(dynamic(sepolia, nonce = 0, maxFee = 40 * Gwei, tip = 20 * Gwei), k))
    pool.pooled shouldBe Seq(txs(1))
    pool.rejected shouldBe Map("NonceBelowPending" -> 1L)
  }

  it should "be refused at a nonce below the account's, the stale pooled tx kept for the head to remove" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val k = newKey()
    val pool = new Pool(sepolia, pragueHead, state = Map(Address(k) -> funded(nonce = 1)))
    val stale = signed(dynamic(sepolia, maxFee = 20 * Gwei, tip = 10 * Gwei), k)
    pool.submit(stale, funded()) shouldBe Right(())
    pool.fromPeer("b", signed(dynamic(sepolia, maxFee = 22 * Gwei, tip = 11 * Gwei), k))
    pool.pooled shouldBe Seq(stale)
    pool.rejected shouldBe Map("NonceTooLow" -> 1L)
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
