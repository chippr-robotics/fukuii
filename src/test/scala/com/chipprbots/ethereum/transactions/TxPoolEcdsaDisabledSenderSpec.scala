package com.chipprbots.ethereum.transactions

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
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
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.TxPoolConfig

/** The pool's rules on a sender's code.
  *
  * EIP-3607 at admission, on every chain (B-859): an ECDSA-authenticated transaction whose sender has code is refused,
  * local and peer, unless the code is an EIP-7702 delegation (`0xef0100 || address`) where EIP-7702 is active at the
  * pool's point for the head. A sender whose code the store does not hold is admitted.
  *
  * EIP-7851 "Validation" (spec 033 T021, B-844; EIP-7851 @ 3e077bf4): a sender whose code is an ECDSA-disabled
  * delegation (`0xef0101 || delegate`) is refused by the same rule, and a pending transaction is evicted once a new
  * head gives its sender that code. The eviction runs only where EIP-7851 is active (ETH from `bogota-timestamp`): on
  * the shipped Sepolia (no Bogotá) and on Mordor the pool reads no state at a new head for it.
  */
class TxPoolEcdsaDisabledSenderSpec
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

  /** Sepolia with Bogotá scheduled after its Amsterdam: EIP-7851 active from `bogotaTs`. */
  private val bogota: BlockchainConfig =
    sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(bogotaTs)))

  private val Gwei = BigInt(1_000_000_000)
  private val Rich = BigInt(10).pow(24)

  private val ethHead: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
    number = BlockNumber(9_000_000),
    unixTimestamp = Timestamp(bogotaTs + 12),
    gasLimit = GasAmount(60_000_000),
    extraFields = HefPostOlympia(Gwei)
  )
  // the same head on the shipped Sepolia: Amsterdam, no Bogotá
  private val amsterdamHead: BlockHeader = ethHead.copy(unixTimestamp = Timestamp(amsterdamTs + 12))
  private val mordorHead: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(10_000_000))

  private val delegate = Address(0xde1e)
  private val disabledCode: ByteString = SetCodeTransaction.addressToEcdsaDisabledDelegation(delegate)
  private val enabledCode: ByteString = SetCodeTransaction.addressToDelegation(delegate)
  // PUSH1 0 PUSH1 0 RETURN: any code that is no delegation
  private val contractCode: ByteString = ByteString(0x60, 0x00, 0x60, 0x00, 0xf3)
  // code an account names by its hash and the store does not hold (a sync gap)
  private val missingCode: ByteString = ByteString(0x60, 0x01, 0x60, 0x00, 0xf3)
  private val codes: Map[CodeHash, ByteString] =
    Seq(disabledCode, enabledCode, contractCode).map(c => CodeHash(crypto.kec256(c)) -> c).toMap
  private def codeByHash(hash: CodeHash): Option[ByteString] = codes.get(hash)

  private def account(code: Option[ByteString] = None, nonce: BigInt = 0): Account =
    Account(
      nonce = UInt256(nonce),
      balance = UInt256(Rich),
      codeHash = code.map(c => CodeHash(crypto.kec256(c))).getOrElse(Account.EmptyCodeHash)
    )

  private def newKey(): AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)

  private def dynamic(cfg: BlockchainConfig, nonce: BigInt = 0): TransactionWithDynamicFee =
    TransactionWithDynamicFee(
      cfg.chainId.value,
      nonce,
      Gwei,
      2 * Gwei,
      GasAmount(100_000),
      Some(Address(0x42)),
      1,
      ByteString.empty,
      Nil
    )

  private def legacy(nonce: BigInt = 0): LegacyTransaction =
    LegacyTransaction(nonce, GasPrice(2 * Gwei), GasAmount(21_000), Some(Address(0x42)), 1, ByteString.empty)

  private def signed(tx: Transaction, k: AsymmetricCipherKeyPair)(using cfg: BlockchainConfig): SignedTransaction =
    SignedTransaction.sign(tx, k, Some(cfg.chainId.value))

  def poolConfig: TxPoolConfig = new TxPoolConfig:
    override val txPoolSize: Int = 300
    override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
    override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout

  /** A pool for `cfg` over `state` at `head`, with [[codes]] as its code store. [[moveTo]] makes another state the best
    * block's, as an import does before the head reset that follows it.
    */
  class Pool(val cfg: BlockchainConfig, val head: BlockHeader, state: Map[Address, Account]):
    private val stateStorage = StateStorage.createTestStateStorage(EphemDataSource())._1
    private def blockOver(s: Map[Address, Account], number: BigInt): Block =
      val root = s
        .foldLeft(
          MerklePatriciaTrie[Array[Byte], Account](stateStorage.getBackingStorage(0))(using
            defaultByteArraySerializable,
            Account.accountSerializer
          )
        ) { case (trie, (address, acc)) => trie.put(crypto.kec256(address.toArray), acc) }
        .getRootHash
      Block(head.copy(number = BlockNumber(number), stateRoot = TrieRoot(ByteString(root))), BlockBody.empty)

    @volatile private var best: Block = blockOver(state, head.number.value)
    private val reader: BlockchainReader = new BlockchainReader(null, null, null, stateStorage, null, null, null, null):
      override def getBestBlockHeader: Option[BlockHeader] = Some(best.header)
      override def getBestBlock: Option[Block] = Some(best)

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
        metrics = new TxPoolMetrics,
        codeByHash = codeByHash
      )
    )

    /** The head moves one block on, onto `next`; the pool is told, with `included` as that block's transactions. */
    def moveTo(next: Map[Address, Account], included: Seq[SignedTransaction]): Unit =
      best = blockOver(next, best.header.number.value + 1)
      ref ! HeadReset(Seq(included), Nil)

    def fromPeer(txs: SignedTransactionWithSender*): Unit =
      ref ! ProperSignedTransactions(txs.toSet, PeerId("peer"))

    def pooled: Set[SignedTransaction] =
      val probe = createTestProbe[PendingTransactionsResponse]()
      ref ! GetPendingTransactionsReq(probe.ref)
      probe.receiveMessage(5.seconds).pendingTransactions.map(_.stx.tx).toSet

  // --- the rule, local submission (TxAdmission.validateLocal, the path of eth_sendRawTransaction) ------------------

  "local admission where EIP-7851 is active" should "refuse a sender whose code is 0xef0101 || delegate" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val k = newKey()
    val sender = Address(k)
    val stx = signed(dynamic(bogota), k)
    val accounts = Map(sender -> account(Some(disabledCode)))
    TxAdmission.validateLocal(stx, None, ethHead, accounts.get, codeByHash).left.map(_.message) shouldBe
      Left(s"sender not an eoa: address $sender")
  }

  it should "admit a sender whose code is an EIP-7702 delegation (0xef0100), or none" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val (k1, k2) = (newKey(), newKey())
    val accounts = Map(Address(k1) -> account(Some(enabledCode)), Address(k2) -> account())
    TxAdmission.validateLocal(signed(dynamic(bogota), k1), None, ethHead, accounts.get, codeByHash).map(_._1) shouldBe
      Right(Address(k1))
    TxAdmission.validateLocal(signed(dynamic(bogota), k2), None, ethHead, accounts.get, codeByHash).map(_._1) shouldBe
      Right(Address(k2))
  }

  it should "report a nonce too low first, in go-ethereum's order (nonce, sender code, balance)" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val k = newKey()
    val accounts = Map(Address(k) -> account(Some(disabledCode), nonce = 5))
    TxAdmission
      .validateLocal(signed(dynamic(bogota, nonce = 1), k), None, ethHead, accounts.get, codeByHash)
      .left
      .map(_.message) shouldBe Left("nonce too low: next nonce 5, tx nonce 1")
    // and the sender's code before the balance
    val broke = Map(Address(k) -> account(Some(disabledCode), nonce = 5).copy(balance = UInt256.Zero))
    TxAdmission
      .validateLocal(signed(dynamic(bogota, nonce = 5), k), None, ethHead, broke.get, codeByHash)
      .left
      .map(_.productPrefix) shouldBe Left("SenderNotEoa")
  }

  "local admission where EIP-7851 is not active" should "refuse the same sender all the same: its code is no EIP-7702 delegation (shipped Sepolia and Mordor)" taggedAs UnitTest in {
    val k = newKey()
    val sender = Address(k)
    val accounts = Map(sender -> account(Some(disabledCode)))
    locally {
      given BlockchainConfig = sepolia
      TxAdmission
        .validateLocal(signed(dynamic(sepolia), k), None, amsterdamHead, accounts.get, codeByHash)
        .left
        .map(_.message) shouldBe Left(s"sender not an eoa: address $sender")
    }
    locally {
      given BlockchainConfig = mordor
      TxAdmission
        .validateLocal(signed(legacy(), k), None, mordorHead, accounts.get, codeByHash)
        .left
        .map(_.message) shouldBe Left(s"sender not an eoa: address $sender")
    }
  }

  // --- EIP-3607 at admission, every chain (B-859) -----------------------------------------------------------------

  /** Mordor with ETC Fork 1 (EIP-7702) at `block`, built in memory: no shipped config schedules it. */
  private def mordorWithFork1(block: BigInt): BlockchainConfig =
    mordor.copy(etcForkSchedule = mordor.etcForkSchedule.copy(fork1 = Some(ForkActivation.AtBlock(block))))

  private def local(stx: SignedTransaction, head: BlockHeader, accounts: Map[Address, Account])(using
      BlockchainConfig
  ): Either[String, Address] =
    TxAdmission.validateLocal(stx, None, head, accounts.get, codeByHash).map(_._1).left.map(_.message)

  "local admission on any chain (EIP-3607)" should "refuse a sender with contract code on Mordor" taggedAs UnitTest in {
    given BlockchainConfig = mordor
    val k = newKey()
    val sender = Address(k)
    local(signed(legacy(), k), mordorHead, Map(sender -> account(Some(contractCode)))) shouldBe
      Left(s"sender not an eoa: address $sender")
  }

  it should "refuse a sender whose code is 0xef0100 || address on Mordor without ETC Fork 1: no delegation exists there" taggedAs UnitTest in {
    given BlockchainConfig = mordor
    val k = newKey()
    val sender = Address(k)
    local(signed(legacy(), k), mordorHead, Map(sender -> account(Some(enabledCode)))) shouldBe
      Left(s"sender not an eoa: address $sender")
  }

  it should "admit a delegated sender once ETC Fork 1 is active in the pending block, and not one block earlier" taggedAs UnitTest in {
    val fork1At = mordorHead.number.value + 1
    val k = newKey()
    val sender = Address(k)
    val accounts = Map(sender -> account(Some(enabledCode)))
    locally {
      // the head is the last block before the fork: the pending block is the fork's first
      given BlockchainConfig = mordorWithFork1(fork1At)
      local(signed(legacy(), k), mordorHead, accounts) shouldBe Right(sender)
      // other code is refused after the fork as before it
      local(signed(legacy(), k), mordorHead, Map(sender -> account(Some(contractCode)))) shouldBe
        Left(s"sender not an eoa: address $sender")
    }
    locally {
      // one block earlier: the pending block is still before the fork
      given BlockchainConfig = mordorWithFork1(fork1At + 1)
      local(signed(legacy(), k), mordorHead, accounts) shouldBe Left(s"sender not an eoa: address $sender")
    }
  }

  it should "admit a delegated sender and refuse one with contract code on shipped Sepolia" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val (k1, k2) = (newKey(), newKey())
    val accounts = Map(Address(k1) -> account(Some(enabledCode)), Address(k2) -> account(Some(contractCode)))
    local(signed(dynamic(sepolia), k1), amsterdamHead, accounts) shouldBe Right(Address(k1))
    local(signed(dynamic(sepolia), k2), amsterdamHead, accounts) shouldBe
      Left(s"sender not an eoa: address ${Address(k2)}")
  }

  it should "admit a sender whose code the store does not hold, on ETC and ETH" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> account(Some(missingCode)))
    locally {
      given BlockchainConfig = mordor
      local(signed(legacy(), k), mordorHead, accounts) shouldBe Right(Address(k))
    }
    locally {
      given BlockchainConfig = sepolia
      local(signed(dynamic(sepolia), k), amsterdamHead, accounts) shouldBe Right(Address(k))
    }
  }

  it should "report a nonce too low first and the sender's code before the balance, on Mordor too" taggedAs UnitTest in {
    given BlockchainConfig = mordor
    val k = newKey()
    val sender = Address(k)
    local(signed(legacy(nonce = 1), k), mordorHead, Map(sender -> account(Some(contractCode), nonce = 5))) shouldBe
      Left("nonce too low: next nonce 5, tx nonce 1")
    val broke = Map(sender -> account(Some(contractCode), nonce = 5).copy(balance = UInt256.Zero))
    local(signed(legacy(nonce = 5), k), mordorHead, broke) shouldBe Left(s"sender not an eoa: address $sender")
  }

  it should "not read the code store for a sender without code" taggedAs UnitTest in {
    val k = newKey()
    val accounts = Map(Address(k) -> account())
    val unread: CodeHash => Option[ByteString] = _ => fail("the code store was read for a sender without code")
    locally {
      given BlockchainConfig = sepolia
      TxAdmission.validateLocal(signed(dynamic(sepolia), k), None, amsterdamHead, accounts.get, unread).isRight shouldBe
        true
    }
    locally {
      given BlockchainConfig = mordor
      TxAdmission.validateLocal(signed(legacy(), k), None, mordorHead, accounts.get, unread).isRight shouldBe true
    }
  }

  it should "not cost the peer that sent such a transaction its connection" taggedAs UnitTest in {
    TxAdmission.dropsPeer(Rejection.SenderNotEoa(Address(1))) shouldBe false
  }

  "a peer's tx on Mordor" should "be left out when its sender has contract code, and the rest of the batch pooled" taggedAs UnitTest in {
    given BlockchainConfig = mordor
    val (k, other) = (newKey(), newKey())
    val (sender, otherSender) = (Address(k), Address(other))
    val pool = new Pool(mordor, mordorHead, Map(sender -> account(Some(contractCode)), otherSender -> account()))
    val refused = signed(legacy(), k)
    val control = signed(legacy(), other)
    pool.fromPeer(SignedTransactionWithSender(refused, sender), SignedTransactionWithSender(control, otherSender))
    eventually(pool.pooled shouldBe Set(control))
  }

  // --- the pool: a peer's transaction, and eviction at a new head -------------------------------------------------

  "a peer's tx where EIP-7851 is active" should "be refused when its sender's code is 0xef0101 || delegate" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val (k, other) = (newKey(), newKey())
    val (sender, otherSender) = (Address(k), Address(other))
    val pool = new Pool(bogota, ethHead, Map(sender -> account(Some(disabledCode)), otherSender -> account()))
    val refused = signed(dynamic(bogota), k)
    val control = signed(dynamic(bogota), other) // admitted in the same batch, so the batch was decided
    pool.fromPeer(SignedTransactionWithSender(refused, sender), SignedTransactionWithSender(control, otherSender))
    eventually(pool.pooled shouldBe Set(control))
  }

  "a pending tx where EIP-7851 is active" should "be evicted when a new head makes its sender ECDSA-disabled" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val (k, other, miner) = (newKey(), newKey(), newKey())
    val (sender, otherSender) = (Address(k), Address(other))
    val before = Map(sender -> account(Some(enabledCode)), otherSender -> account(Some(enabledCode)))
    val pool = new Pool(bogota, ethHead, before)
    // one each: a delegated sender may have one in-flight transaction (go-ethereum's delegation limit)
    val pending = signed(dynamic(bogota), k)
    val kept = signed(dynamic(bogota), other)
    pool.fromPeer(SignedTransactionWithSender(pending, sender), SignedTransactionWithSender(kept, otherSender))
    eventually(pool.pooled shouldBe Set(pending, kept))
    // The block ran the sender's delegate, which executed SETSELFDELEGATE: its code is now 0xef0101 || delegate. The
    // other sender keeps its 0xef0100 delegation.
    pool.moveTo(before.updated(sender, account(Some(disabledCode))), Seq(signed(dynamic(bogota), miner)))
    pool.pooled shouldBe Set(kept)
  }

  "a pending tx where EIP-7851 is not active" should "stay in the pool on shipped Sepolia" taggedAs UnitTest in {
    given BlockchainConfig = sepolia
    val (k, miner) = (newKey(), newKey())
    val sender = Address(k)
    val pool = new Pool(sepolia, amsterdamHead, Map(sender -> account(Some(enabledCode))))
    val pending = signed(dynamic(sepolia), k)
    pool.fromPeer(SignedTransactionWithSender(pending, sender))
    eventually(pool.pooled shouldBe Set(pending))
    pool.moveTo(Map(sender -> account(Some(disabledCode))), Seq(signed(dynamic(sepolia), miner)))
    pool.pooled shouldBe Set(pending)
  }

  it should "stay in the pool on Mordor" taggedAs UnitTest in {
    given BlockchainConfig = mordor
    val (k, miner) = (newKey(), newKey())
    val sender = Address(k)
    val pool = new Pool(mordor, mordorHead, Map(sender -> account()))
    val pending = signed(legacy(), k)
    pool.fromPeer(SignedTransactionWithSender(pending, sender))
    eventually(pool.pooled shouldBe Set(pending))
    pool.moveTo(Map(sender -> account(Some(disabledCode))), Seq(signed(legacy(), miner)))
    pool.pooled shouldBe Set(pending)
  }
