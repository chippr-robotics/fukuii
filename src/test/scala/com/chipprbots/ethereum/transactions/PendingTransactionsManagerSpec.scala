package com.chipprbots.ethereum.transactions

import java.net.InetSocketAddress

import org.apache.pekko.actor.testkit.typed.scaladsl.BehaviorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestInbox
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import ch.qos.logback.classic.Logger
import com.typesafe.config.ConfigFactory
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalatest.concurrent.Eventually
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Timeouts
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlobTransaction
import com.chipprbots.ethereum.domain.BlobVersionedHash
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.GasPrice
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.ReaderOfStates
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.domain.TransactionWithAccessList
import com.chipprbots.ethereum.domain.TransactionWithDynamicFee
import com.chipprbots.ethereum.domain.TxHash
import com.chipprbots.ethereum.jsonrpc.NewPendingTransaction
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.SendMessageCmd
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.network.handshaker.Handshaker.HandshakeResult
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.Cells
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetCells
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.NewPooledTransactionHashes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.NewPooledTransactionHashes72
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.PooledTransactions
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Disconnect
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.NoRandomAccessSeq
import com.chipprbots.ethereum.testing.Tags.OlympiaTest
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.TxPoolConfig

/** Test suite for PendingTransactionsManager actor.
  *
  * This test suite demonstrates proper actor testing patterns as specified in ADR-017, avoiding timing-dependent
  * Thread.sleep calls in favor of akka-testkit patterns.
  *
  * ==Actor Testing Best Practices==
  *
  * '''1. Actor Lifecycle Management'''
  *
  * All actor systems must be properly tracked and shut down to prevent hanging tests:
  * {{{
  * class MyActorSpec extends AnyFlatSpec with BeforeAndAfterEach {
  *   private var actorSystems: List[ActorSystem] = List.empty
  *
  *   override def afterEach(): Unit = {
  *     actorSystems.foreach { as =>
  *       try {
  *         TestKit.shutdownActorSystem(as, verifySystemShutdown = false)
  *       } catch {
  *         case _: Exception => // Ignore errors during cleanup
  *       }
  *     }
  *     actorSystems = List.empty
  *   }
  *
  *   trait TestSetup {
  *     implicit val system: ActorSystem = {
  *       val as = ActorSystem("MyActorSpec_System")
  *       actorSystems = as :: actorSystems
  *       as
  *     }
  *   }
  * }
  * }}}
  *
  * '''2. Message Waiting with TestProbe'''
  *
  * Use TestProbe's expectMsg/expectNoMessage instead of Thread.sleep:
  * {{{
  * // ❌ BAD: Using Thread.sleep
  * actor ! SomeMessage
  * Thread.sleep(1000)
  * val result = (actor ? GetState).futureValue
  *
  * // ✅ GOOD: Using TestProbe
  * val probe = TestProbe()
  * actor.tell(SomeMessage, probe.ref)
  * probe.expectMsg(Timeouts.normalTimeout, ExpectedResponse)
  * }}}
  *
  * '''3. State Verification with Eventually'''
  *
  * Use ScalaTest's `eventually` for non-deterministic state checks:
  * {{{
  * // ❌ BAD: Using Thread.sleep
  * actor ! UpdateState(newValue)
  * Thread.sleep(500)
  * val state = (actor ? GetState).futureValue
  * state shouldBe expectedState
  *
  * // ✅ GOOD: Using eventually
  * actor ! UpdateState(newValue)
  * eventually {
  *   val state = (actor ? GetState).futureValue
  *   state shouldBe expectedState
  * }
  * }}}
  *
  * The `eventually` block will retry the assertion until it succeeds or times out (default from NormalPatience).
  *
  * '''4. Testing Transaction Timeout Behavior'''
  *
  * For timeout-based behavior, use `eventually` with appropriate configuration:
  * {{{
  * // Configuration with short timeout
  * val txPoolConfig = new TxPoolConfig {
  *   override val transactionTimeout: FiniteDuration = 500.millis
  *   // ... other config
  * }
  *
  * // Verify timeout behavior
  * actor ! AddTransaction(tx)
  * eventually { /* verify tx is present */ }
  *
  * // Wait for timeout naturally
  * eventually { /* verify tx is removed */ }
  * }}}
  *
  * '''5. Avoid expectNoMessage Without Timeout'''
  *
  * Always specify a reasonable timeout for expectNoMessage:
  * {{{
  * // ❌ BAD: No timeout specified
  * probe.expectNoMessage()
  *
  * // ✅ GOOD: With explicit timeout
  * probe.expectNoMessage(Timeouts.shortTimeout)
  * }}}
  *
  * @see
  *   ADR-017 for comprehensive test suite strategy
  * @see
  *   [[com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcherSpec]] for actor cleanup pattern
  */

class PendingTransactionsManagerSpec
    extends ScalaTestWithActorTestKit(ConfigFactory.load())
    with AnyFlatSpecLike
    with Matchers
    with ScalaFutures
    with Eventually:

  "PendingTransactionsManager" should "store pending transactions received from peers" taggedAs (UnitTest) in new TestSetup:
    val msg: Set[SignedTransactionWithSender] = (1 to 10).map(e => newStx(e)).toSet
    pendingTransactionsManager ! ProperSignedTransactions(msg, PeerId("1"))

    eventually {
      val pendingTxs: PendingTransactionsResponse =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      pendingTxs.pendingTransactions.map(_.stx).toSet shouldBe msg
    }

  it should "ignore known transaction" taggedAs (UnitTest) in new TestSetup:
    val msg: Set[SignedTransactionWithSender] = Seq(newStx(1)).toSet
    pendingTransactionsManager ! ProperSignedTransactions(msg, PeerId("1"))
    pendingTransactionsManager ! ProperSignedTransactions(msg, PeerId("2"))

    eventually {
      val pendingTxs: PendingTransactionsResponse =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      pendingTxs.pendingTransactions.map(_.stx).length shouldBe 1
      pendingTxs.pendingTransactions.map(_.stx).toSet shouldBe msg
    }

  it should "broadcast received pending transactions to other peers" taggedAs (UnitTest) in new TestSetup:
    // PendingTransactionsManager now tracks peers via PeerHandshakeSuccessful
    // events. When a tx lands it announces the hashes (ETH/67
    // NewPooledTransactionHashes) to every connected peer rather than
    // pushing the full tx body — peers pull the body via GetPooledTransactions.
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer1, new HandshakeResult {}))
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer2, new HandshakeResult {}))
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer3, new HandshakeResult {}))

    val stx: SignedTransactionWithSender = newStx()
    pendingTransactionsManager ! AddTransactions(stx)

    val announcements: Seq[SendMessageCmd] =
      etcPeerManager.receiveWhile(Timeouts.normalTimeout, messages = 3) {
        case m @ NetworkPeerManagerActor.SendMessageCmd(enc, _)
            if enc.underlyingMsg.isInstanceOf[ETHPackets.NewPooledTransactionHashes] =>
          m
      }
    announcements.map(_.peerId).toSet shouldBe Set(peer1.id, peer2.id, peer3.id)
    announcements.foreach { a =>
      a.message.underlyingMsg.asInstanceOf[ETHPackets.NewPooledTransactionHashes].hashes shouldBe Seq(stx.tx.hash)
    }

    val pendingTxs: PendingTransactionsResponse =
      pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
    pendingTxs.pendingTransactions.map(_.stx) shouldBe Seq(stx)

  it should "notify other peers about received transactions and handle removal" taggedAs (UnitTest) in new TestSetup:
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer1, new HandshakeResult {}))
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer2, new HandshakeResult {}))
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer3, new HandshakeResult {}))

    val tx1: Seq[SignedTransactionWithSender] = Seq.fill(10)(newStx())
    val msg1 = tx1.toSet
    pendingTransactionsManager ! ProperSignedTransactions(msg1, peer1.id)

    // AddTransactions queues a NotifyPeers broadcast, filtered per peer through
    // isTxKnown, so received txs are announced only to peers that don't already
    // know them.
    // Drain until no more messages arrive within shortTimeout.
    val resps1: Seq[SendMessageCmd] = etcPeerManager.receiveWhile(Timeouts.normalTimeout) {
      case m: NetworkPeerManagerActor.SendMessageCmd => m
    }
    (resps1.map(_.peerId).toSet should contain).allOf(peer2.id, peer3.id)
    resps1.map(_.message.underlyingMsg).foreach {
      case ETHPackets.NewPooledTransactionHashes(_, _, hashes) => hashes.toSet shouldEqual msg1.map(_.tx.hash)
      case SignedTransactions(txs)                             => txs.toSet shouldEqual msg1.map(_.tx)
      case other                                               => fail(s"Unexpected message: $other")
    }

    val tx2: Seq[SignedTransactionWithSender] = Seq.fill(5)(newStx())
    val msg2 = tx2.toSet
    pendingTransactionsManager ! ProperSignedTransactions(msg2, peer2.id)

    val resps2: Seq[SendMessageCmd] = etcPeerManager.receiveWhile(Timeouts.normalTimeout) {
      case m: NetworkPeerManagerActor.SendMessageCmd => m
    }
    (resps2.map(_.peerId).toSet should contain).allOf(peer1.id, peer3.id)
    resps2.map(_.message.underlyingMsg).foreach {
      case ETHPackets.NewPooledTransactionHashes(_, _, hashes) => hashes.toSet shouldEqual msg2.map(_.tx.hash)
      case SignedTransactions(txs)                             => txs.toSet shouldEqual msg2.map(_.tx)
      case other                                               => fail(s"Unexpected message: $other")
    }

    pendingTransactionsManager ! RemoveTransactions(tx1.dropRight(4).map(_.tx))
    pendingTransactionsManager ! RemoveTransactions(tx2.drop(2).map(_.tx))

    val pendingTxs: PendingTransactionsResponse =
      pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
    pendingTxs.pendingTransactions.size shouldBe 6
    pendingTxs.pendingTransactions.map(_.stx).toSet shouldBe (tx2.take(2) ++ tx1.takeRight(4)).toSet

  it should "not add pending transaction again when it was removed while waiting for peers" taggedAs (UnitTest) in new TestSetup:
    // Previously the broadcast path was deferred until the peer manager replied
    // to GetPeers; the test removed the tx before the reply arrived and verified
    // nothing was sent. With the event-driven peer tracking, we reproduce the
    // same invariant by removing the tx before any peer handshake is observed.
    val msg1: Set[SignedTransactionWithSender] = Set(newStx(1))
    pendingTransactionsManager ! ProperSignedTransactions(msg1, peer1.id)

    eventually {
      val pendingTxs: PendingTransactionsResponse =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      pendingTxs.pendingTransactions.map(_.stx).toSet shouldBe msg1
    }

    pendingTransactionsManager ! RemoveTransactions(msg1.map(_.tx).toSeq)

    // No broadcast should follow since the tx is gone by the time peers show up.
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer1, new HandshakeResult {}))
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer2, new HandshakeResult {}))
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer3, new HandshakeResult {}))

    etcPeerManager.expectNoMessage()

    eventually {
      val pendingTxs: PendingTransactionsResponse =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      pendingTxs.pendingTransactions.size shouldBe 0
    }

  it should "override transactions with the same sender and nonce" taggedAs (UnitTest) in new TestSetup:
    val firstTx: SignedTransactionWithSender = newStx(1, tx, keyPair1)
    val otherTx: SignedTransactionWithSender = newStx(1, tx, keyPair2)
    val overrideTx: SignedTransactionWithSender = newStx(1, tx.copy(value = 2 * tx.value), keyPair1)

    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer1, new HandshakeResult {}))
    pendingTransactionsManager ! AddOrOverrideTransaction(firstTx.tx)
    pendingTransactionsManager ! AddOrOverrideTransaction(otherTx.tx)

    // Each add announces its tx through a NotifyPeers the actor sends itself, which announces only what is still pooled
    // when it is processed. Nothing takes either tx out before the override, and the override is sent only once both
    // announcements are out: both reach peer1 (B-497: this test used to send the override straight after, and assert
    // that firstTx was never announced, which held only if the override reached the mailbox before firstTx's NotifyPeers
    // did, a matter of thread scheduling; the next test pins that case with the order set by hand).
    announcedTo(this, peer1, count = 2) shouldBe Set(firstTx, otherTx).map(_.tx.hash.value)

    pendingTransactionsManager ! AddOrOverrideTransaction(overrideTx.tx)
    pool(this, pendingTransactionsManager).pendingTransactions.map(_.stx).toSet shouldEqual Set(overrideTx, otherTx)
    announcedTo(this, peer1, count = 1) shouldBe Set(overrideTx.tx.hash.value)

  // The order the test above cannot arrange from outside the actor: a replacement processed before the NotifyPeers of
  // the tx it replaces. Run synchronously, the actor's messages to itself held in its self inbox until the test runs
  // them, so the order is the one written here, whatever the threads do.
  it should "not announce a transaction replaced before its announcement went out" taggedAs (UnitTest) in new TestSetup:
    val networkPeers: TestInbox[NetworkPeerManagerActor.Command] = TestInbox()
    val kit: BehaviorTestKit[Command] = BehaviorTestKit(
      PendingTransactionsManager(
        txPoolConfig,
        TestInbox[PeerManagerActor.Command]().ref,
        networkPeers.ref,
        TestInbox[PeerEventBusActor.Command]().ref,
        TestInbox[Topic.Command[NewPendingTransaction]]().ref
      )
    )
    val firstTx: SignedTransactionWithSender = newStx(1, tx, keyPair1)
    val overrideTx: SignedTransactionWithSender = newStx(1, tx.copy(value = 2 * tx.value), keyPair1)

    kit.run(WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer1, new HandshakeResult {})))
    kit.run(AddOrOverrideTransaction(firstTx.tx))
    kit.run(AddOrOverrideTransaction(overrideTx.tx))
    networkPeers.hasMessages shouldBe false // every announcement is still a NotifyPeers in the self inbox
    kit.selfInbox().receiveAll().foreach(kit.run)

    val announced: Seq[(PeerId, Seq[ByteString])] = networkPeers.receiveAll().map {
      case NetworkPeerManagerActor.SendMessageCmd(enc, peerId) =>
        enc.underlyingMsg match
          case ETHPackets.NewPooledTransactionHashes(_, _, hashes) => (peerId, hashes)
          case other                                               => fail(s"Unexpected: $other")
      case other => fail(s"Unexpected: $other")
    }
    announced shouldBe Seq((peer1.id, Seq(overrideTx.tx.hash.value)))

  it should "broadcast pending transactions to newly connected peers" taggedAs (UnitTest) in new TestSetup:
    // When a peer handshakes after the pool already holds transactions, the
    // manager should immediately replay them to that peer — the original intent
    // of this test. With the event-driven tracking the flow is: add tx (no
    // peers → no broadcast), then a handshake arrives → replay.
    val stx: SignedTransactionWithSender = newStx()
    pendingTransactionsManager ! AddTransactions(stx)

    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer1, new HandshakeResult {}))

    // On handshake the pool replays its current contents to the new peer as a
    // NewPooledTransactionHashes announce; the peer pulls bodies on demand.
    val replayed: SendMessageCmd = etcPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd]
    replayed.peerId shouldBe peer1.id
    replayed.message.underlyingMsg match
      case ETHPackets.NewPooledTransactionHashes(_, _, hashes) => hashes shouldBe Seq(stx.tx.hash)
      case SignedTransactions(txs)                             => txs shouldBe Seq(stx.tx)
      case other                                               => fail(s"Unexpected: $other")

  it should "tell a new peer of no more than it tracks, each sender's earliest nonces first" taggedAs (UnitTest) in new TestSetup:
    val senders: Int = PendingTransactionsManager.MaxTxAnnounces / 2 + 10
    val large: ActorRef[Command] = spawnPtm(config = poolConfig(size = 3 * senders))
    val keys: Seq[AsymmetricCipherKeyPair] = Seq.fill(senders)(crypto.generateKeyPair(secureRandom))
    def at(nonce: Int): Seq[SignedTransactionWithSender] =
      keys.map(newStx(nonce, tx.copy(nonce = nonce), _))
    val (first, second, third) = (at(0), at(1), at(2))
    large ! AddTransactions((third ++ second ++ first).toSet)
    large ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer1, new HandshakeResult {}))
    val told: Seq[ByteString] =
      etcPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](30.seconds).message.underlyingMsg match
        case ETHPackets.NewPooledTransactionHashes(_, _, hashes) => hashes
        case other                                               => fail(s"Unexpected: $other")
    told should have size PendingTransactionsManager.MaxTxAnnounces.toLong
    first.map(_.tx.hash.value).toSet.diff(told.toSet) shouldBe empty
    third.map(_.tx.hash.value).toSet.intersect(told.toSet) shouldBe empty

  it should "announce a blob tx at the length of the network form it serves" taggedAs (UnitTest) in new TestSetup:
    // A peer checks the PooledTransactions reply against the announced size, and a blob tx is
    // served in its network form (tx, blobs, commitments, proofs). 131,330 bytes is one blob's
    // network form in hive's "Request Blob Pooled Transactions" test, which was announced at 146,
    // the bare tx.
    val blobTx: BlobTransaction = BlobTransaction(
      chainId = 0x3d,
      nonce = 0,
      maxPriorityFeePerGas = 1,
      maxFeePerGas = 1,
      gasLimit = GasAmount(21000),
      receivingAddress = Some(Address(42)),
      value = 0,
      payload = ByteString.empty,
      accessList = Nil,
      maxFeePerBlobGas = 1,
      blobVersionedHashes = List(BlobVersionedHash(ByteString(Array.fill[Byte](32)(1))))
    )
    val signed: SignedTransaction = SignedTransaction.sign(blobTx, keyPair1, Some(0x3d))
    val networkForm: ByteString = ByteString(Array.fill[Byte](131330)(0))

    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer1, new HandshakeResult {}))
    pendingTransactionsManager ! AddOrOverrideTransaction(signed, Some(networkForm))

    val announced: SendMessageCmd = etcPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd]
    announced.peerId shouldBe peer1.id
    announced.message.underlyingMsg match
      case ETHPackets.NewPooledTransactionHashes(types, sizes, hashes) =>
        hashes shouldBe Seq(signed.hash)
        types shouldBe Seq(Transaction.Type03)
        sizes shouldBe Seq(BigInt(networkForm.length))
      case other => fail(s"Unexpected: $other")

  // ---- inbound NewPooledTransactionHashes / NewPooledTransactionHashes72 -> GetPooledTransactions -------------
  //
  // Regression coverage for hive's TestNewPooledTxs / TestBlobViolations: NewPooledTransactionHashes72 (ETH72's
  // 4-field announcement, EIP-8070) is a distinct case class from the 3-field NewPooledTransactionHashes, not a
  // subtype, so the inbound handler needed its OWN pattern-match case. Without one, an ETH72 peer's announcement
  // matched no case in the actor's Behaviors.receiveMessage at all and was silently dropped: fukuii never issued
  // GetPooledTransactions, which is what hive observed as a read timeout waiting for that request ("reading
  // pooled tx request failed: i/o timeout") rather than a decode failure — ETH72MessageDecoder already decoded
  // the message correctly; nothing downstream ever acted on it.

  it should "request unknown hashes via GetPooledTransactions when an ETH72 peer announces NewPooledTransactionHashes72 (4-field)" taggedAs (
    UnitTest
  ) in new TestSetup:
    val unknownHash: ByteString = ByteString(Array.fill[Byte](32)(7))
    val announcement: NewPooledTransactionHashes72 = ETHPackets.NewPooledTransactionHashes72(
      types = Seq(Transaction.Type02),
      sizes = Seq(BigInt(123)),
      hashes = Seq(unknownHash),
      mask = ETHPackets.NewPooledTransactionHashes72.NoCustody
    )

    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.MessageFromPeer(announcement, peer1.id))

    val requested: SendMessageCmd = etcPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd]
    requested.peerId shouldBe peer1.id
    requested.message.underlyingMsg match
      case ETHPackets.GetPooledTransactions(_, requestedHashes) => requestedHashes shouldBe Seq(unknownHash)
      case other                                                => fail(s"Unexpected: $other")

  it should "request unknown hashes via GetPooledTransactions when a pre-ETH72 peer announces NewPooledTransactionHashes (3-field)" taggedAs (
    UnitTest
  ) in new TestSetup:
    val unknownHash: ByteString = ByteString(Array.fill[Byte](32)(9))
    val announcement: NewPooledTransactionHashes = ETHPackets.NewPooledTransactionHashes(
      types = Seq(Transaction.Type02),
      sizes = Seq(BigInt(456)),
      hashes = Seq(unknownHash)
    )

    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.MessageFromPeer(announcement, peer1.id))

    val requested: SendMessageCmd = etcPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd]
    requested.peerId shouldBe peer1.id
    requested.message.underlyingMsg match
      case ETHPackets.GetPooledTransactions(_, requestedHashes) => requestedHashes shouldBe Seq(unknownHash)
      case other                                                => fail(s"Unexpected: $other")

  it should "not request an already-pending hash announced via NewPooledTransactionHashes72" taggedAs (
    UnitTest
  ) in new TestSetup:
    val stx: SignedTransactionWithSender = newStx()
    pendingTransactionsManager ! AddTransactions(Set(stx))
    etcPeerManager.expectNoMessage(100.millis) // no connected peers yet — nothing to announce to

    val announcement: NewPooledTransactionHashes72 = ETHPackets.NewPooledTransactionHashes72(
      types = Seq(0.toByte),
      sizes = Seq(BigInt(1)),
      hashes = Seq(stx.tx.hash.value),
      mask = ETHPackets.NewPooledTransactionHashes72.NoCustody
    )
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.MessageFromPeer(announcement, peer1.id))

    etcPeerManager.expectNoMessage(200.millis)

  // ---- a move of the head (B-253) ---------------------------------------------------------------------------
  //
  // These pools have no blockchain reader and no state storage: the state check (nonce and balance at the head) is not
  // exercised, only the pool's own nonce gate and its pool-state rules.

  /** A pool on ETC's rules, or on ETH's (the pool-state rules, the replacement price bump among them, apply). */
  class TestSetupOn(eth: Boolean) extends TestSetup:
    val chainConfig: BlockchainConfig =
      if eth then
        com.chipprbots.ethereum.utils.Config.blockchains.blockchainConfig
          .copy(networkType = com.chipprbots.ethereum.utils.NetworkType.ETH, minTip = BigInt(1))
      else com.chipprbots.ethereum.utils.Config.blockchains.blockchainConfig
    override val pendingTransactionsManager: org.apache.pekko.actor.typed.ActorRef[Command] = testKit.spawn(
      PendingTransactionsManager(
        txPoolConfig,
        peerManager.ref,
        etcPeerManager.ref,
        peerMessageBus.ref,
        pendingTxTopic,
        chainConfig = chainConfig
      ),
      s"ptm-test-on-${if eth then "eth" else "etc"}-${java.util.UUID.randomUUID()}"
    )
    def at(nonce: BigInt, gasPrice: BigInt, value: BigInt): SignedTransactionWithSender =
      SignedTransactionWithSender(
        SignedTransaction.sign(
          tx.copy(nonce = nonce, gasPrice = GasPrice(gasPrice), value = value, gasLimit = GasAmount(21000)),
          keyPair1,
          Some(0x3d)
        ),
        Address(keyPair1)
      )
    def pooled(): Set[SignedTransactionWithSender] =
      pendingTransactionsManager
        .ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref))
        .futureValue
        .pendingTransactions
        .map(_.stx)
        .toSet

  // go-ethereum's and core-geth's list.Add: a reinjected tx at a pooled tx's sender and nonce replaces it only past the
  // price bump, on both chains (B-875; ETC used to keep the pooled one). Exactly one tx at that nonce either way.
  for (eth, bumped, kept) <- Seq(
      (true, true, "reinjected"),
      (true, false, "pooled"),
      (false, true, "reinjected"),
      (false, false, "pooled")
    )
  do
    it should s"keep one tx at a nonce it holds when a reset takes back another there: the $kept one (${
        if eth then "ETH" else "ETC"
      }, ${if bumped then "" else "no "}price bump)" taggedAs (UnitTest) in new TestSetupOn(eth):
      val held: SignedTransactionWithSender = at(1, gasPrice = 10, value = 10)
      val back: SignedTransactionWithSender = at(1, gasPrice = if bumped then 20 else 10, value = 11)
      pendingTransactionsManager ! AddTransactions(held)
      pooled() shouldBe Set(held)
      pendingTransactionsManager ! HeadReset(Nil, Seq(back.tx))
      pooled() shouldBe Set(if kept == "reinjected" then back else held)

  it should "take back a tx it held once a reorganisation moves its block off the chain, behind a later nonce it holds" taggedAs (UnitTest) in new TestSetup:
    // an intrinsic gas the stateless admission takes: a reinjected tx is admitted as an unchecked add is
    val transfer: LegacyTransaction = tx.copy(gasLimit = GasAmount(21000))
    def signed(nonce: BigInt): SignedTransactionWithSender =
      SignedTransactionWithSender(
        SignedTransaction.sign(transfer.copy(nonce = nonce), keyPair1, Some(0x3d)),
        Address(keyPair1)
      )
    def pooled(): Set[SignedTransactionWithSender] =
      pendingTransactionsManager
        .ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref))
        .futureValue
        .pendingTransactions
        .map(_.stx)
        .toSet
    val (first, second) = (signed(1), signed(2))
    pendingTransactionsManager ! AddTransactions(first, second)
    pooled() shouldBe Set(first, second)
    // a block with the first becomes the head: the pool drops it, and asked next, says so
    pendingTransactionsManager ! HeadReset(Seq(Seq(first.tx)), Nil)
    pooled() shouldBe Set(second)
    // a reorganisation moves that block off: the first is taken back, below the nonce the pool took last, and a
    // build that asks right after the reset sees it
    pendingTransactionsManager ! HeadReset(Nil, Seq(first.tx))
    pooled() shouldBe Set(first, second)
    // the gate is the next nonce after the highest held again: a peer's tx below it is still refused
    pendingTransactionsManager ! HeadReset(Seq(Seq(first.tx)), Nil)
    pooled() shouldBe Set(second)
    val replay: SignedTransactionWithSender =
      SignedTransactionWithSender(
        SignedTransaction.sign(transfer.copy(nonce = 1, value = 11), keyPair1, Some(0x3d)),
        Address(keyPair1)
      )
    pendingTransactionsManager ! ProperSignedTransactions(Set(replay), PeerId("1"))
    pooled() shouldBe Set(second)

  it should "take back a tx it held once a reorganisation moves its block off the chain, the sender holding nothing else" taggedAs (UnitTest) in new TestSetup:
    val only: SignedTransactionWithSender =
      SignedTransactionWithSender(
        SignedTransaction.sign(tx.copy(gasLimit = GasAmount(21000)), keyPair2, Some(0x3d)),
        Address(keyPair2)
      )
    def pooled(): Set[SignedTransactionWithSender] =
      pendingTransactionsManager
        .ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref))
        .futureValue
        .pendingTransactions
        .map(_.stx)
        .toSet
    pendingTransactionsManager ! AddTransactions(only)
    pooled() shouldBe Set(only)
    pendingTransactionsManager ! HeadReset(Seq(Seq(only.tx)), Nil)
    pooled() shouldBe empty
    pendingTransactionsManager ! HeadReset(Nil, Seq(only.tx))
    pooled() shouldBe Set(only)

  it should "rebuild the nonce gate of the senders whose txs a reset removes from what it still holds of them" taggedAs (UnitTest) in new TestSetup:
    def signed(nonce: BigInt, value: BigInt = 10): SignedTransactionWithSender =
      SignedTransactionWithSender(
        SignedTransaction
          .sign(tx.copy(nonce = nonce, value = value, gasLimit = GasAmount(21000)), keyPair2, Some(0x3d)),
        Address(keyPair2)
      )
    def pooled(): Set[SignedTransactionWithSender] =
      pendingTransactionsManager
        .ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref))
        .futureValue
        .pendingTransactions
        .map(_.stx)
        .toSet
    val (first, second) = (signed(1), signed(2))
    pendingTransactionsManager ! AddTransactions(first, second)
    // the gate is 3: another tx at nonce 2 is refused (as a replacement of the pooled one: this pool reads no state)
    pendingTransactionsManager ! ProperSignedTransactions(Set(signed(2, value = 11)), PeerId("1"))
    pooled() shouldBe Set(first, second)
    // the second leaves on a reset: the gate is the next nonce after the first, the highest held, as go-ethereum's
    // noncer is rebuilt on a reset; another tx at nonce 2 is taken
    pendingTransactionsManager ! HeadReset(Seq(Seq(second.tx)), Nil)
    val other: SignedTransactionWithSender = signed(2, value = 12)
    pendingTransactionsManager ! ProperSignedTransactions(Set(other), PeerId("1"))
    pooled() shouldBe Set(first, other)

  // ---- delivered PooledTransactions vs. the announcement --------------------------------------------------
  //
  // go-ethereum drops a peer over an announced/delivered size gap only above 8 bytes, and the size it announces can
  // be a byte short of the wire length (a blob tx sent without blobs). hive's BlobTxAvailabilityFailure delivers eight
  // such txs and expects no disconnect; BlobViolations overstates a size by 10 bytes and expects one.

  private def announceThenDeliver(setup: TestSetup, announcedSize: Int, deliveredSize: Int): Unit =
    import setup.*
    val stx: SignedTransaction = newStx().tx
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.NewPooledTransactionHashes(Seq(0.toByte), Seq(BigInt(announcedSize)), Seq(stx.hash.value)),
        peer1.id
      )
    )
    etcPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd] // the GetPooledTransactions
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(BigInt(1), Seq(stx), Seq(deliveredSize)), peer1.id)
    )

  it should "keep a peer whose delivered tx is within 8 bytes of the size it announced" taggedAs (
    UnitTest
  ) in new TestSetup:
    announceThenDeliver(this, announcedSize = 109, deliveredSize = 110)
    peerManager.expectNoMessage(300.millis)

  it should "disconnect a peer whose delivered tx is more than 8 bytes off the size it announced" taggedAs (
    UnitTest
  ) in new TestSetup:
    announceThenDeliver(this, announcedSize = 120, deliveredSize = 110)
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))

  // #1675: `originalSizes` is a decoded RLP list. Looking it up by index per delivered tx was O(i) per lookup on the
  // Queue the decoder built, so one PooledTransactions reply of N txs (N peer-controlled) cost O(N²) on the pool actor.
  it should "check delivered sizes against the announcement without random access into the reply" taggedAs (
    UnitTest
  ) in new TestSetup:
    val stxs: Seq[SignedTransaction] = (1 to 3).map(_ => newStx().tx)
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets
          .NewPooledTransactionHashes(stxs.map(_ => 0.toByte), stxs.map(_ => BigInt(110)), stxs.map(_.hash.value)),
        peer1.id
      )
    )
    etcPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd] // the GetPooledTransactions
    // Only the last tx is off its announcement (by 20 bytes): it must be found, at its own index.
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.PooledTransactions(BigInt(1), stxs, NoRandomAccessSeq(110, 110, 130)),
        peer1.id
      )
    )
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))

  // go-ethereum eth/fetcher/tx_fetcher.go (c6e3a0d7, 2026-09-23): `maxTxRetrievals = 256`, the most transactions it
  // asks for in one request, "a failsafe against malicious announces which might cause us to request more data than
  // we'd expect". Every hash tracked from an announcement (up to maxTxAnnounces, below) is still requested.
  it should "request at most 256 announced hashes per GetPooledTransactions, and every hash once" taggedAs (
    UnitTest
  ) in new TestSetup:
    val hashes: Seq[ByteString] =
      (1 to 600).map(i => ByteString(java.nio.ByteBuffer.allocate(32).putInt(28, i).array()))
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets
          .NewPooledTransactionHashes(hashes.map(_ => Transaction.Type02), hashes.map(_ => BigInt(100)), hashes),
        peer1.id
      )
    )
    // One request in flight per peer (B-028): the next goes out once the peer answers. These hashes name no real tx,
    // so each answer is empty, and gives up what it was asked for.
    val requests: Seq[(PeerId, Seq[ByteString])] = Seq.fill(3) {
      val request = requestedFrom(this)
      etcPeerManager.expectNoMessage(100.millis) // nothing more until it answers
      answerEmpty(pendingTransactionsManager, peer1)
      request
    }
    requests.map(_._1).distinct shouldBe Seq(peer1.id)
    requests.map(_._2.size) shouldBe Seq(256, 256, 88)
    requests.flatMap(_._2) shouldBe hashes
    etcPeerManager.expectNoMessage(200.millis)

  // B-028: go-ethereum's maxTxRetrievalSize, 128 KiB of announced txs per request.
  it should "ask for at most 128 KiB of announced txs per GetPooledTransactions" taggedAs (
    UnitTest
  ) in new TestSetup:
    val hashes: Seq[ByteString] =
      (1 to 10).map(i => ByteString(java.nio.ByteBuffer.allocate(32).putInt(28, i).array()))
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets
          .NewPooledTransactionHashes(hashes.map(_ => Transaction.Type02), hashes.map(_ => BigInt(40000)), hashes),
        peer1.id
      )
    )
    requestedFrom(this) shouldBe ((peer1.id, hashes.take(4))) // 160,000 bytes once the fourth is in
    etcPeerManager.expectNoMessage(200.millis)
    answerEmpty(pendingTransactionsManager, peer1)
    requestedFrom(this) shouldBe ((peer1.id, hashes.slice(4, 8)))

  // Copilot, #2086: a tx admitted by another path (here AddTransactions) while its announcement is still tracked used to
  // be fetched again: its announcer's empty answer gave it up to the next announcer, which was then asked for it.
  it should "not fetch again a tx the pool took from elsewhere while it was being fetched" taggedAs (
    UnitTest
  ) in new TestSetup:
    val stx: SignedTransactionWithSender = newStx()
    val hash: ByteString = stx.tx.hash.value
    def announce(peer: Peer): Unit =
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.NewPooledTransactionHashes(Seq(0.toByte), Seq(BigInt(100)), Seq(hash)),
          peer.id
        )
      )
    announce(peer1)
    requestedFrom(this) shouldBe ((peer1.id, Seq(hash)))
    announce(peer2) // an alternate
    pendingTransactionsManager ! AddTransactions(Set(stx))
    answerEmpty(pendingTransactionsManager, peer1)
    etcPeerManager.receiveWhile(500.millis) { case cmd: NetworkPeerManagerActor.SendMessageCmd => cmd }.collect {
      case cmd if cmd.message.underlyingMsg.isInstanceOf[ETHPackets.GetPooledTransactions] => cmd
    } shouldBe empty

  // Copilot, #2086: a reply that names another request id (a duplicate, or a reply to nothing asked) does not end the
  // request in flight, so it neither gives up its hashes nor lets a second request out.
  it should "take only the reply to its request in flight as the end of that request" taggedAs (
    UnitTest
  ) in new TestSetup:
    val hashes: Seq[ByteString] =
      (1 to 300).map(i => ByteString(java.nio.ByteBuffer.allocate(32).putInt(28, i).array()))
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets
          .NewPooledTransactionHashes(hashes.map(_ => Transaction.Type02), hashes.map(_ => BigInt(100)), hashes),
        peer1.id
      )
    )
    requestedFrom(this) shouldBe ((peer1.id, hashes.take(256)))
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(lastRequestId + 1000, Seq.empty), peer1.id)
    )
    etcPeerManager.expectNoMessage(200.millis) // still one request in flight
    answerEmpty(pendingTransactionsManager, peer1)
    requestedFrom(this) shouldBe ((peer1.id, hashes.drop(256)))

  // go-ethereum eth/fetcher/tx_fetcher.go (c6e3a0d7): `maxTxAnnounces = 4096`, the most hashes tracked for one peer at
  // once; the excess of an announcement is dropped. Without it an announcement is bounded only by the 16 MiB message
  // size (MessageCodec.MaxDecompressedLength), and every hash it carries was requested.
  it should "track at most 4096 announced hashes per peer, and drop an announcement at the cap" taggedAs (
    UnitTest
  ) in new TestSetup:
    // No request times out (and frees its slot) while the test runs.
    val noFetchTimeout: TxPoolConfig = new TxPoolConfig:
      override val txPoolSize: Int = 300
      override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val announcementFetchTimeout: FiniteDuration = Timeouts.veryLongTimeout
    val ptm: ActorRef[Command] = spawnPtm(config = noFetchTimeout)
    def hashesFrom(first: Int, count: Int): Seq[ByteString] =
      (first until first + count).map(i => ByteString(java.nio.ByteBuffer.allocate(32).putInt(28, i).array()))
    def announce(peer: Peer, hashes: Seq[ByteString]): Unit =
      ptm ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets
            .NewPooledTransactionHashes(hashes.map(_ => Transaction.Type02), hashes.map(_ => BigInt(100)), hashes),
          peer.id
        )
      )

    val hashes: Seq[ByteString] = hashesFrom(1, 5000)
    announce(peer1, hashes)
    // peer1 is at the cap: its next announcement is dropped whole.
    val more: Seq[ByteString] = hashesFrom(10001, 10)
    announce(peer1, more)
    // One request in flight per peer (B-028): each answer (empty: these hashes name no real tx) lets the next go out.
    val requests: Seq[(PeerId, Seq[ByteString])] = Seq.fill(16) {
      val request = requestedFrom(this)
      answerEmpty(ptm, peer1)
      request
    }
    requests.map(_._1).distinct shouldBe Seq(peer1.id)
    requests.map(_._2.size) shouldBe Seq.fill(16)(256)
    requests.flatMap(_._2) shouldBe hashes.take(4096) // the first 4096, in announcement order
    etcPeerManager.expectNoMessage(200.millis) // the other 904, and `more`, were dropped, not requested

    // The cap is per peer: another peer announcing the same hashes is asked for them.
    announce(peer2, more)
    requestedFrom(this) shouldBe ((peer2.id, more))

  // ---- one requester per announced hash, re-requested from another announcer on failure ---------------------
  //
  // hive devp2p TestBlobTxWithoutSidecar / TestBlobTxWithMismatchedSidecar (go-ethereum #35869): three peers announce
  // one blob tx, the first one asked serves a bad copy and is dropped, and the test then waits 12 s for one of the
  // other two to be asked. The pool used to ask all three at once (the test's reader swallowed the two duplicate
  // requests while waiting for the first) and, after the drop, nobody: the dropped peer's PeerDisconnected only
  // arrives after the 15 s disconnect-poison-pill-timeout. go-ethereum's tx fetcher asks one announcer at a time and
  // moves on after txFetchTimeout.

  /** The hashes in the next `count` announcements the pool sends, each of which must go to `peer`. */
  private def announcedTo(setup: TestSetup, peer: Peer, count: Int): Set[ByteString] =
    setup.etcPeerManager
      .receiveN(count, Timeouts.normalTimeout)
      .flatMap {
        case NetworkPeerManagerActor.SendMessageCmd(enc, peerId) if peerId == peer.id =>
          enc.underlyingMsg match
            case ETHPackets.NewPooledTransactionHashes(_, _, hashes) => hashes
            case other                                               => fail(s"Expected an announcement, got $other")
        case other => fail(s"Expected an announcement to ${peer.id}, got $other")
      }
      .toSet

  private def requestedFrom(setup: TestSetup): (PeerId, Seq[ByteString]) =
    val cmd = setup.etcPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd]
    cmd.message.underlyingMsg match
      case ETHPackets.GetPooledTransactions(id, hashes) =>
        lastRequestId = id
        (cmd.peerId, hashes)
      case other => fail(s"Expected GetPooledTransactions, got $other")

  /** The request id of the last GetPooledTransactions [[requestedFrom]] read. */
  private var lastRequestId: BigInt = BigInt(-1)

  /** `peer` answers its last request with no txs: it has none of them. */
  private def answerEmpty(ptm: org.apache.pekko.actor.typed.ActorRef[Command], peer: Peer): Unit =
    ptm ! WrappedPeerEvent(PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(lastRequestId, Seq.empty), peer.id))

  private def announceFrom(
      ptm: org.apache.pekko.actor.typed.ActorRef[Command],
      peer: Peer,
      hash: ByteString,
      size: Int = 100,
      txType: Byte = Transaction.Type03
  ): Unit =
    ptm ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.NewPooledTransactionHashes72(
          Seq(txType),
          Seq(BigInt(size)),
          Seq(hash),
          // a provider: the announcer of a blob tx holds every cell, as hive's devp2p suite announces them
          BlobCells.AllMask
        ),
        peer.id
      )
    )

  it should "request an announced hash from one announcer only, and from the next once that request times out" taggedAs (
    UnitTest
  ) in new TestSetup:
    // The tracker's clock moves only when the test moves it: a request times out once the test says so, never while
    // the test is still checking that nobody else was asked. It used to run on the wall clock with a 500 ms timeout,
    // and a test thread that read the first request more than 300 ms late saw peer2's inside its 200 ms window (B-497).
    val fetchTimeout: FiniteDuration = 500.millis
    val now: java.util.concurrent.atomic.AtomicLong = new java.util.concurrent.atomic.AtomicLong(0L)
    def timeOut(): Unit = now.addAndGet(fetchTimeout.toMillis + 1)
    val shortFetchTimeout: TxPoolConfig = new TxPoolConfig:
      override val txPoolSize: Int = 300
      override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val announcementTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val announcementFetchTimeout: FiniteDuration = fetchTimeout
    val ptm: ActorRef[Command] = spawnPtm(config = shortFetchTimeout, clock = () => now.get())
    val hash: ByteString = ByteString(Array.fill[Byte](32)(7))
    Seq(peer1, peer2, peer3).foreach(announceFrom(ptm, _, hash))

    requestedFrom(this) shouldBe ((peer1.id, Seq(hash)))
    // Not also from peer2 and peer3: every announcement is processed once the pool answers, and the timeout ticks that
    // run meanwhile find nothing timed out, the clock not having moved.
    pool(this, ptm)
    etcPeerManager.expectNoMessage(200.millis)
    timeOut()
    requestedFrom(this) shouldBe ((peer2.id, Seq(hash))) // peer1 never answered
    timeOut()
    requestedFrom(this) shouldBe ((peer3.id, Seq(hash))) // nor did peer2
    timeOut()
    etcPeerManager.expectNoMessage(1.second) // nobody left to ask

  it should "request a hash from the next announcer as soon as its requester disconnects" taggedAs (
    UnitTest
  ) in new TestSetup:
    val hash: ByteString = ByteString(Array.fill[Byte](32)(8))
    announceFrom(pendingTransactionsManager, peer1, hash)
    announceFrom(pendingTransactionsManager, peer2, hash)
    requestedFrom(this) shouldBe ((peer1.id, Seq(hash)))
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerDisconnected(peer1.id))
    // Well inside the 5 s default fetch timeout: the disconnect, not the timer, moved the request.
    requestedFrom(this) shouldBe ((peer2.id, Seq(hash)))

  it should "request a hash from the next announcer as soon as its requester is dropped for a bad delivery" taggedAs (
    UnitTest
  ) in new TestSetup:
    val stx: SignedTransaction = newStx().tx
    val hash = stx.hash.value
    announceFrom(pendingTransactionsManager, peer1, hash, size = 120, txType = 0.toByte)
    announceFrom(pendingTransactionsManager, peer2, hash, size = 110, txType = 0.toByte)
    requestedFrom(this) shouldBe ((peer1.id, Seq(hash)))
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(BigInt(1), Seq(stx), Seq(110)), peer1.id)
    )
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    // Asked at once, not after peer1's PeerDisconnected or the 5 s fetch timeout. Its reply will be checked against its
    // own announcement (110 bytes), not peer1's.
    requestedFrom(this) shouldBe ((peer2.id, Seq(hash)))

  // ---- the pool's counters (spec 029 FR-034): each event moves its own counter, and no request changes ------------

  it should "count the hashes peers announce that it does not hold, and each request it sends for one" taggedAs (
    UnitTest
  ) in new TestSetup:
    val counters = new TxPoolMetrics
    val ptm: ActorRef[Command] = spawnPtm(metrics = counters)
    val held: SignedTransactionWithSender = newStx()
    ptm ! AddTransactions(Set(held))
    val unknown: Seq[ByteString] = Seq(7, 8).map(b => ByteString(Array.fill[Byte](32)(b.toByte)))
    val hashes: Seq[ByteString] = held.tx.hash.value +: unknown
    ptm ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.NewPooledTransactionHashes(hashes.map(_ => 0.toByte), hashes.map(_ => BigInt(100)), hashes),
        peer1.id
      )
    )
    // The request is what it was before the counters: the two hashes the pool does not hold, from the announcer.
    requestedFrom(this) shouldBe ((peer1.id, unknown))
    eventually {
      val counted = counters.snapshot
      (counted.announced, counted.fetchRequested, counted.fetchTimedOut) shouldBe (2L, 2L, 0L)
    }

  it should "count a request nobody answered once for each peer asked, the last one too" taggedAs (
    UnitTest
  ) in new TestSetup:
    val counters = new TxPoolMetrics
    val shortFetchTimeout: TxPoolConfig = new TxPoolConfig:
      override val txPoolSize: Int = 300
      override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val announcementFetchTimeout: FiniteDuration = 300.millis
    val ptm: ActorRef[Command] = spawnPtm(config = shortFetchTimeout, metrics = counters)
    val hash: ByteString = ByteString(Array.fill[Byte](32)(6))
    Seq(peer1, peer2).foreach(announceFrom(ptm, _, hash))
    requestedFrom(this) shouldBe ((peer1.id, Seq(hash)))
    requestedFrom(this) shouldBe ((peer2.id, Seq(hash))) // peer1 never answered
    // peer2 does not answer either, and there is nobody left to ask: that request timed out as well.
    eventually {
      val counted = counters.snapshot
      (counted.announced, counted.fetchRequested, counted.fetchTimedOut) shouldBe (2L, 2L, 2L)
    }

  it should "count a transaction pushed out for room as evicted, and one that aged out as expired" taggedAs (
    UnitTest
  ) in new TestSetup:
    val full = new TxPoolMetrics
    val small: ActorRef[Command] = spawnPtm(config = poolConfig(size = 4), metrics = full)
    // each pays more than the last, so that it is taken
    val sent: Seq[SignedTransactionWithSender] =
      (1 to 12).map(n => newStx(n, tx.copy(gasPrice = GasPrice(n * 1000)), crypto.generateKeyPair(secureRandom)))
    sent.foreach(stx => small ! AddTransactions(Set(stx)))
    // Every transaction sent is in the pool or was pushed out of it: none is counted twice, and none goes missing.
    eventually {
      val pooled = small.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      pooled.pendingTransactions.size should be <= 4
      full.snapshot.evicted shouldBe (sent.size - pooled.pendingTransactions.size).toLong
    }
    full.snapshot.expired shouldBe 0L

    val aged = new TxPoolMetrics
    val brief: ActorRef[Command] = spawnPtm(config = poolConfig(timeout = 300.millis), metrics = aged)
    brief ! AddTransactions(newStx(99))
    eventually {
      brief
        .ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref))
        .futureValue
        .pendingTransactions shouldBe empty
      aged.snapshot.expired shouldBe 1L
    }
    aged.snapshot.evicted shouldBe 0L

  it should "remove transaction on timeout" taggedAs (UnitTest) in new TestSetup:
    override val txPoolConfig: TxPoolConfig = new TxPoolConfig:
      override val txPoolSize: Int = 300
      override val transactionTimeout: FiniteDuration = 500.millis
      override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.normalTimeout

      // unused
      override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout

    override val pendingTransactionsManager: org.apache.pekko.actor.typed.ActorRef[Command] = testKit.spawn(
      PendingTransactionsManager(txPoolConfig, peerManager.ref, etcPeerManager.ref, peerMessageBus.ref, pendingTxTopic),
      s"ptm-test-timeout-${java.util.UUID.randomUUID()}"
    )

    val stx: SignedTransactionWithSender = newStx()
    pendingTransactionsManager ! AddTransactions(stx)

    eventually {
      val pendingTxs: PendingTransactionsResponse =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      pendingTxs.pendingTransactions.map(_.stx).toSet shouldBe Set(stx)
    }

    // Wait for transaction to timeout (500ms + some buffer for actor processing)
    eventually {
      val pendingTxsAfter: PendingTransactionsResponse =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      pendingTxsAfter.pendingTransactions.map(_.stx).toSet shouldBe Set.empty
    }

  // B-712: a tx submitted over RPC got its hash, then left the pool unmined `transaction-timeout` after it was taken,
  // at debug level. On a PoW devnet the first Ethash DAG took longer than that, so the tx was gone before the first
  // block. Here the timeout is far shorter than any wait for the reply: before the fix the local tx was always gone.
  it should "keep a locally submitted tx past transaction-timeout (B-712)" taggedAs (UnitTest) in new TestSetup:
    val frozen: Long = 1_000_000L
    val ptm: ActorRef[Command] = spawnPtm(config = poolConfig(timeout = 1.nanosecond), clock = () => frozen)
    val local: SignedTransactionWithSender = newStx()
    ptm ! AddOrOverrideTransaction(local.tx)
    ptm
      .ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref))
      .futureValue
      .pendingTransactions
      .map(_.stx) shouldBe Seq(local)

  it should "age out a peer's tx after transaction-timeout on its own clock, never a local one (B-712)" taggedAs (
    UnitTest
  ) in new TestSetup:
    val now = new java.util.concurrent.atomic.AtomicLong(1_000_000L)
    val aged = new TxPoolMetrics
    val ptm: ActorRef[Command] =
      spawnPtm(config = poolConfig(timeout = 2.minutes), metrics = aged, clock = () => now.get())
    val local: SignedTransactionWithSender = newStx()
    val remote: SignedTransactionWithSender = newStx()
    ptm ! AddOrOverrideTransaction(local.tx)
    ptm ! AddTransactions(remote)
    def pooled: Set[SignedTransactionWithSender] =
      ptm
        .ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref))
        .futureValue
        .pendingTransactions
        .map(_.stx)
        .toSet
    pooled shouldBe Set(local, remote)
    // Just short of the timeout: both stay.
    now.addAndGet(2.minutes.toMillis - 1)
    pooled shouldBe Set(local, remote)
    aged.snapshot.expired shouldBe 0L
    // At it: the peer's tx ages out and is counted; the local one stays, however long the first block takes.
    now.addAndGet(1)
    pooled shouldBe Set(local)
    aged.snapshot.expired shouldBe 1L
    now.addAndGet(3.hours.toMillis)
    pooled shouldBe Set(local)

  // B-712 review: a local tx mined, then moved off the chain by a reorganisation, comes back through the peers' path. It
  // used to come back as a peer's tx, and so aged out unmined after the timeout: the original bug, one reorg later.
  it should "take a mined local tx back as local when a reorganisation moves its block off the chain (B-712)" taggedAs (
    UnitTest
  ) in new TestSetup:
    val now = new java.util.concurrent.atomic.AtomicLong(1_000_000L)
    val ptm: ActorRef[Command] = spawnPtm(config = poolConfig(timeout = 2.minutes), clock = () => now.get())
    val local: SignedTransaction = SignedTransaction.sign(tx.copy(gasLimit = GasAmount(21000)), keyPair2, Some(0x3d))
    def pooled: Seq[PendingTransaction] =
      ptm.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue.pendingTransactions
    ptm ! AddOrOverrideTransaction(local)
    ptm ! HeadReset(Seq(Seq(local)), Nil)
    pooled shouldBe empty
    ptm ! HeadReset(Nil, Seq(local))
    pooled.map(p => (p.stx.tx, p.receivedFromLocalSource)) shouldBe Seq((local, true))
    now.addAndGet(3.minutes.toMillis)
    pooled.map(_.stx.tx) shouldBe Seq(local)

  it should "warn when the blob sidecar budget pushes a local blob tx out of the pool (B-712)" taggedAs (UnitTest) in new TestSetup:
    // logback-test.xml keeps the root at ERROR: admit WARN for the pool's loggers for this test only.
    val poolLogger: Logger = org.slf4j.LoggerFactory
      .getLogger("com.chipprbots.ethereum.transactions")
      .asInstanceOf[ch.qos.logback.classic.Logger]
    val previousLevel = poolLogger.getLevel
    poolLogger.setLevel(ch.qos.logback.classic.Level.WARN)
    try
      val ptm: ActorRef[Command] = spawnPtm(config = poolConfig(sidecarBudget = 200000L))
      val first: SignedTransaction = blobStx(keyPair1)
      ptm ! AddOrOverrideTransaction(first, Some(networkForm(131330)))
      pool(this, ptm).pendingTransactions.map(_.stx.tx) shouldBe Seq(first)
      org.apache.pekko.actor.testkit.typed.scaladsl.LoggingTestKit
        .warn(s"Dropping local transaction ${first.hash.toHex} from the pool unmined: blob sidecar budget")
        .expect {
          ptm ! AddOrOverrideTransaction(blobStx(keyPair2, tip = 11), Some(networkForm(131330)))
        }
      pool(this, ptm).pendingTransactions.map(_.stx.tx) should not contain first
    finally poolLogger.setLevel(previousLevel)

  it should "not scan the pool for aged peer txs before the earliest can be due (B-712)" taggedAs (UnitTest) in new TestSetup:
    val now = new java.util.concurrent.atomic.AtomicLong(1_000_000L)
    val aged = new TxPoolMetrics
    val ptm: ActorRef[Command] =
      spawnPtm(config = poolConfig(timeout = 2.minutes), metrics = aged, clock = () => now.get())
    val early: SignedTransactionWithSender = newStx()
    val late: SignedTransactionWithSender = newStx()
    def pooled: Set[SignedTransactionWithSender] =
      ptm
        .ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref))
        .futureValue
        .pendingTransactions
        .map(_.stx)
        .toSet
    ptm ! AddTransactions(early)
    pooled shouldBe Set(early)
    now.addAndGet(1.minute.toMillis)
    ptm ! AddTransactions(late)
    pooled shouldBe Set(early, late)
    // Each ages out at its own time: the scan after the first expiry waits for the second one's.
    now.addAndGet(1.minute.toMillis)
    pooled shouldBe Set(late)
    now.addAndGet(1.minute.toMillis - 1)
    pooled shouldBe Set(late)
    now.addAndGet(1)
    pooled shouldBe empty
    aged.snapshot.expired shouldBe 2L
    // The size, read every second by the TUI, scans nothing: it reports what the cache holds.
    ptm.ask[PoolSize](ref => GetPoolSizeReq(ref)).futureValue.size shouldBe 0

  // ── ECIP-1122 pool admission integration tests ──────────────────────────────
  //
  // These tests exercise the validateAgainstState rejection path for zero/low
  // effective tip — the integration coverage missing from OlympiaFeeMarketSpec
  // (which only tests the effectiveTip math, not the actual admission gate).
  //
  // Pattern matches core-geth TestMinGasPriceEnforced, Besu
  // shouldRejectNoPriorityTxsWhenMaxFeePerGasBelowMinGasPrice, and Nethermind
  // TxPoolTests.should_handle_zero_MaxFeePerGas_1559_tx.

  // TestSetup with null blockchainReader: baseFee falls back to baseFeeFloor=0.
  // minTip defaults to BigInt(1) (1 wei). Tests basic rejection of zero-tip txs.
  it should "reject zero-tip legacy tx at pool admission (ECIP-1122, null reader)" taggedAs (
    UnitTest,
    OlympiaTest
  ) in new TestSetup:
    val zeroTipLegacy: LegacyTransaction = LegacyTransaction(
      nonce = BigInt(0),
      gasPrice = GasPrice.Zero, // tip = gasPrice - baseFee = 0 - 0 = 0 < minTip(1)
      gasLimit = GasAmount(21_000),
      receivingAddress = Some(Address(42)),
      value = BigInt(0),
      payload = ByteString.empty
    )
    val stx: SignedTransactionWithSender = newStx(0, zeroTipLegacy)
    pendingTransactionsManager ! AddTransactions(stx)
    eventually {
      val resp =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      resp.pendingTransactions shouldBe empty
    }

  it should "accept 1-wei-tip legacy tx at pool admission (ECIP-1122, null reader)" taggedAs (
    UnitTest,
    OlympiaTest
  ) in new TestSetup:
    val validLegacy: LegacyTransaction = LegacyTransaction(
      nonce = BigInt(0),
      gasPrice = GasPrice(1), // tip = 1 - 0 = 1 >= minTip(1)
      gasLimit = GasAmount(21_000),
      receivingAddress = Some(Address(42)),
      value = BigInt(0),
      payload = ByteString.empty
    )
    val stx: SignedTransactionWithSender = newStx(0, validLegacy)
    pendingTransactionsManager ! AddTransactions(stx)
    eventually {
      val resp =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      resp.pendingTransactions.map(_.stx).toSet shouldBe Set(stx)
    }

  // TestSetup with a fake BlockchainReader whose head is an Olympia Zero block (base fee pinned at 0). The ETC floor is
  // core-geth's 1 wei pricelimit (spec 032 T060: ECIP-1122's min-tip is not in force on ETC). Tests rejection of
  // zero-effectiveTip EIP-1559 txs under Olympia Zero.
  it should "reject Type-2 tx with zero effectiveTip at pool admission (Olympia Zero, 1 wei floor)" taggedAs (
    UnitTest,
    OlympiaTest
  ) in new TestSetupWithBaseFee:
    val zeroTipType2: TransactionWithDynamicFee = TransactionWithDynamicFee(
      chainId = BigInt(61),
      nonce = BigInt(0),
      maxPriorityFeePerGas = BigInt(0), // tip = 0 < 1 wei
      maxFeePerGas = BaseFeeCalculator.InitialBaseFee,
      gasLimit = GasAmount(21_000),
      receivingAddress = Some(Address(42)),
      value = BigInt(0),
      payload = ByteString.empty,
      accessList = Nil
    )
    val stx: SignedTransactionWithSender = newDynamicStx(BigInt(0), zeroTipType2)
    pendingTransactionsManager ! AddTransactions(stx)
    eventually {
      val resp =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      resp.pendingTransactions shouldBe empty
    }

  it should "accept Type-2 tx with 1-wei effectiveTip at pool admission (Olympia Zero, 1 wei floor)" taggedAs (
    UnitTest,
    OlympiaTest
  ) in new TestSetupWithBaseFee:
    val validType2: TransactionWithDynamicFee = TransactionWithDynamicFee(
      chainId = BigInt(61),
      nonce = BigInt(0),
      maxPriorityFeePerGas = BigInt(1), // effectiveTip = min(1, 1 - 0) = 1 >= 1 wei
      maxFeePerGas = headBaseFee + 1, // baseFee + 1 wei
      gasLimit = GasAmount(21_000),
      receivingAddress = Some(Address(42)),
      value = BigInt(0),
      payload = ByteString.empty,
      accessList = Nil
    )
    val stx: SignedTransactionWithSender = newDynamicStx(BigInt(0), validType2)
    pendingTransactionsManager ! AddTransactions(stx)
    eventually {
      val resp =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      resp.pendingTransactions.map(_.stx).toSet shouldBe Set(stx)
    }

  // hive's devp2p Transaction, InvalidTxs and LargeTxRequest all send this shape: tip cap 1 wei, fee cap exactly the
  // head's base fee. At that base fee it pays no tip, but it is includable once the base fee holds or falls, and
  // go-ethereum's pool admits and announces it (it checks the tip CAP against txpool.pricelimit).
  private def feeCapAtBaseFee(chainId: BigInt, tipCap: BigInt, baseFee: BigInt): TransactionWithDynamicFee =
    TransactionWithDynamicFee(
      chainId = chainId,
      nonce = BigInt(0),
      maxPriorityFeePerGas = tipCap,
      maxFeePerGas = baseFee, // = the head's base fee in TestSetupWithBaseFee
      gasLimit = GasAmount(21_000),
      receivingAddress = Some(Address(42)),
      value = BigInt(0),
      payload = ByteString.empty,
      accessList = Nil
    )

  it should "admit a tx whose fee cap sits at the base fee on an ETH-family network, as go-ethereum does" taggedAs (
    UnitTest
  ) in new TestSetupWithBaseFee:
    override def chainConfig: BlockchainConfig =
      // eth, sepolia and hive set no min-tip, so they load go-ethereum's 1 wei default.
      // London where the ETC base config has Olympia Zero: from genesis (spec 032 FR-008).
      super.chainConfig
        .copy(networkType = com.chipprbots.ethereum.utils.NetworkType.ETH, minTip = BigInt(1))
        .withUpdatedForkBlocks(_.copy(londonBlockNumber = 0))
    override def headBaseFee: BigInt = BaseFeeCalculator.InitialBaseFee
    val stx: SignedTransactionWithSender =
      newDynamicStx(BigInt(0), feeCapAtBaseFee(BigInt(61), tipCap = 1, headBaseFee))
    pendingTransactionsManager ! AddTransactions(stx)
    eventually {
      val resp =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      resp.pendingTransactions.map(_.stx).toSet shouldBe Set(stx)
    }

  it should "still reject a tip cap below minTip on an ETH-family network" taggedAs (UnitTest) in new TestSetupWithBaseFee:
    override def chainConfig: BlockchainConfig =
      // eth, sepolia and hive set no min-tip, so they load go-ethereum's 1 wei default.
      // London where the ETC base config has Olympia Zero: from genesis (spec 032 FR-008).
      super.chainConfig
        .copy(networkType = com.chipprbots.ethereum.utils.NetworkType.ETH, minTip = BigInt(1))
        .withUpdatedForkBlocks(_.copy(londonBlockNumber = 0))
    override def headBaseFee: BigInt = BaseFeeCalculator.InitialBaseFee
    val stx: SignedTransactionWithSender =
      newDynamicStx(BigInt(0), feeCapAtBaseFee(BigInt(61), tipCap = 0, headBaseFee))
    pendingTransactionsManager ! AddTransactions(stx)
    eventually {
      val resp =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      resp.pendingTransactions shouldBe empty
    }

  it should "keep the effective-tip rule on ETC: a fee cap at the base fee pays no tip and is rejected" taggedAs (
    UnitTest,
    OlympiaTest
  ) in new TestSetupWithBaseFee:
    val stx: SignedTransactionWithSender =
      newDynamicStx(BigInt(0), feeCapAtBaseFee(BigInt(61), tipCap = 1, headBaseFee))
    pendingTransactionsManager ! AddTransactions(stx)
    eventually {
      val resp =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      resp.pendingTransactions shouldBe empty
    }

  it should "protect nonce queue: rejected zero-tip tx does not block same-nonce valid tx" taggedAs (
    UnitTest,
    OlympiaTest
  ) in new TestSetupWithBaseFee:
    val baseFee = headBaseFee
    val zeroTip: TransactionWithDynamicFee = TransactionWithDynamicFee(
      chainId = BigInt(61),
      nonce = BigInt(0),
      maxPriorityFeePerGas = BigInt(0),
      maxFeePerGas = baseFee,
      gasLimit = GasAmount(21_000),
      receivingAddress = Some(Address(42)),
      value = BigInt(0),
      payload = ByteString.empty,
      accessList = Nil
    )
    val validTip: TransactionWithDynamicFee = TransactionWithDynamicFee(
      chainId = BigInt(61),
      nonce = BigInt(0),
      maxPriorityFeePerGas = BigInt(1),
      maxFeePerGas = baseFee + 1,
      gasLimit = GasAmount(21_000),
      receivingAddress = Some(Address(42)),
      value = BigInt(0),
      payload = ByteString.empty,
      accessList = Nil
    )
    val keyPair: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
    val rejectedStx: SignedTransactionWithSender =
      SignedTransactionWithSender(SignedTransaction.sign(zeroTip, keyPair, Some(0x3d)), Address(keyPair))
    val acceptedStx: SignedTransactionWithSender =
      SignedTransactionWithSender(SignedTransaction.sign(validTip, keyPair, Some(0x3d)), Address(keyPair))

    pendingTransactionsManager ! AddTransactions(rejectedStx)
    eventually {
      val resp =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      resp.pendingTransactions shouldBe empty // zero-tip tx rejected, nonce NOT held
    }

    pendingTransactionsManager ! AddTransactions(acceptedStx)
    eventually {
      val resp =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      resp.pendingTransactions.map(_.stx.tx.hash) shouldBe Seq(acceptedStx.tx.hash) // same nonce accepted
    }

  // WI-14 (#1430): the stateless filter admits under the fork active at the chain head, read from the best block header.
  // A 12,000-gas self-transfer is valid from Amsterdam (EIP-2780) and invalid before it (21,000). Driven through a
  // head reset's reinjection, which recovers senders and filters as a peer's transactions are (B-512: the unchecked add
  // these cases used had no sender left in the node, and was deleted).

  it should "filter the transactions it takes back under the fork active at the head: Osaka's rules before Amsterdam" taggedAs (
    UnitTest
  ) in new TestSetupWithHead(headTimestamp = 300L):
    val amsterdamOnly: SignedTransaction = selfTransfer(12000)
    val valid: SignedTransaction = selfTransfer(21000)
    // One message, one filter pass: once `valid` is pooled, `amsterdamOnly` has been judged too.
    pendingTransactionsManager ! HeadReset(Nil, Seq(amsterdamOnly, valid))
    eventually {
      val resp =
        pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
      resp.pendingTransactions.map(_.stx.tx) shouldBe Seq(valid)
    }

  it should "admit a transaction valid only from Amsterdam once the head is at Amsterdam" taggedAs (UnitTest) in
    new TestSetupWithHead(headTimestamp = 460L):
      val amsterdamOnly: SignedTransaction = selfTransfer(12000)
      pendingTransactionsManager ! HeadReset(Nil, Seq(amsterdamOnly))
      eventually {
        val resp =
          pendingTransactionsManager.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue
        resp.pendingTransactions.map(_.stx.tx) shouldBe Seq(amsterdamOnly)
      }

  // ---- tx gossip gate and blob sidecar lifecycle --------------------------------------------------------------------
  //
  // A Sepolia node in SNAP sync OOM-killed itself every ~10 h: 2.6 GB of EIP-4844 network-form sidecars for blob txs
  // that peers delivered and the pool rejected (no state to validate them against). The sidecars were stored before
  // admission and removed only by the cache's eviction listener, which never fires for a tx that never entered the
  // cache. Now an unsynced node ignores tx gossip altogether (go-ethereum's AcceptTxs), and a sidecar lives exactly as
  // long as its tx is pooled, within a byte budget.

  private def pool(setup: TestSetup, ptm: org.apache.pekko.actor.typed.ActorRef[Command]): PendingTransactionsResponse =
    import setup.*
    ptm.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref)).futureValue

  it should "ignore tx announcements and pooled tx responses from peers while the node is not synced" taggedAs (
    UnitTest
  ) in new TestSetup:
    val gate = new TxGossipGate()
    val ptm: ActorRef[Command] = spawnPtm(gate = gate)
    val blob: SignedTransaction = blobStx(keyPair1)
    val sidecar: ByteString = networkForm(131330)

    ptm ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets
          .NewPooledTransactionHashes(Seq(Transaction.Type03), Seq(BigInt(sidecar.length)), Seq(blob.hash.value)),
        peer1.id
      )
    )
    ptm ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.NewPooledTransactionHashes72(
          Seq(Transaction.Type03),
          Seq(BigInt(sidecar.length)),
          Seq(blob.hash.value),
          BlobCells.AllMask
        ),
        peer1.id
      )
    )
    ptm ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.PooledTransactions(BigInt(1), Seq(blob), blobTxRawBytes = Map(blob.hash.value -> sidecar)),
        peer1.id
      )
    )

    val response: PendingTransactionsResponse = pool(this, ptm)
    response.pendingTransactions shouldBe empty
    response.blobTxNetworkBytes shouldBe empty
    etcPeerManager.expectNoMessage(300.millis) // no GetPooledTransactions
    peerManager.expectNoMessage(100.millis)

  it should "take tx gossip from peers once the node is synced, and stop again while state sync runs" taggedAs (
    UnitTest
  ) in new TestSetup:
    val gate = new TxGossipGate()
    val ptm: ActorRef[Command] = spawnPtm(gate = gate)
    def announce(hash: ByteString): Unit =
      ptm ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.NewPooledTransactionHashes(Seq(Transaction.Type02), Seq(BigInt(100)), Seq(hash)),
          peer1.id
        )
      )

    gate.markSynced("test")
    val first: ByteString = ByteString(Array.fill[Byte](32)(3))
    announce(first)
    etcPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd].message.underlyingMsg match
      case ETHPackets.GetPooledTransactions(_, requested) => requested shouldBe Seq(first)
      case other                                          => fail(s"Unexpected: $other")

    gate.stateSyncStarted()
    announce(ByteString(Array.fill[Byte](32)(4)))
    etcPeerManager.expectNoMessage(300.millis)

  it should "keep a delivered blob tx's sidecar only if the pool admits the tx" taggedAs (UnitTest) in new TestSetup:
    // Sender 1 already has nonce 5 pending, so its blob tx at nonce 0 is rejected; sender 2's is admitted.
    pendingTransactionsManager ! AddTransactions(newStx(5, tx.copy(nonce = 5), keyPair1))
    val rejected: SignedTransaction = blobStx(keyPair1, nonce = 0)
    val admitted: SignedTransaction = blobStx(keyPair2, nonce = 0)
    val rejectedSidecar: ByteString = networkForm(131330)
    val admittedSidecar: ByteString = networkForm(131331)

    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.PooledTransactions(
          BigInt(1),
          Seq(rejected, admitted),
          blobTxRawBytes = Map(rejected.hash.value -> rejectedSidecar, admitted.hash.value -> admittedSidecar)
        ),
        peer1.id
      )
    )

    val response: PendingTransactionsResponse = pool(this, pendingTransactionsManager)
    response.pendingTransactions.map(_.stx.tx.hash) should contain(admitted.hash)
    response.pendingTransactions.map(_.stx.tx.hash) shouldNot contain(rejected.hash)
    response.blobTxNetworkBytes shouldBe Map(admitted.hash.value -> admittedSidecar)

  it should "drop a blob tx's sidecar when the tx is removed" taggedAs (UnitTest) in new TestSetup:
    val blob: SignedTransaction = blobStx(keyPair1)
    pendingTransactionsManager ! AddOrOverrideTransaction(blob, Some(networkForm(131330)))
    pool(this, pendingTransactionsManager).blobTxNetworkBytes.keySet shouldBe Set(blob.hash.value)

    pendingTransactionsManager ! RemoveTransactions(Seq(blob))
    pool(this, pendingTransactionsManager).blobTxNetworkBytes shouldBe empty

  it should "drop every sidecar when the pool is cleared" taggedAs (UnitTest) in new TestSetup:
    pendingTransactionsManager ! AddOrOverrideTransaction(blobStx(keyPair1), Some(networkForm(131330)))
    pendingTransactionsManager ! AddOrOverrideTransaction(blobStx(keyPair2), Some(networkForm(131330)))
    pool(this, pendingTransactionsManager).blobTxNetworkBytes should have size 2

    pendingTransactionsManager ! ClearPendingTransactions
    val response: PendingTransactionsResponse = pool(this, pendingTransactionsManager)
    response.pendingTransactions shouldBe empty
    response.blobTxNetworkBytes shouldBe empty

  it should "drop a blob tx's sidecar when a tx with the same sender and nonce replaces it" taggedAs (
    UnitTest
  ) in new TestSetup:
    val blob: SignedTransaction = blobStx(keyPair1, nonce = 0)
    pendingTransactionsManager ! AddOrOverrideTransaction(blob, Some(networkForm(131330)))
    val replacement: SignedTransaction = newStx(0, tx.copy(nonce = 0), keyPair1).tx
    pendingTransactionsManager ! AddOrOverrideTransaction(replacement)

    val response: PendingTransactionsResponse = pool(this, pendingTransactionsManager)
    response.pendingTransactions.map(_.stx.tx.hash) shouldBe Seq(replacement.hash)
    response.blobTxNetworkBytes shouldBe empty

  it should "keep a blob tx's sidecar when the same tx is submitted again" taggedAs (UnitTest) in new TestSetup:
    val blob: SignedTransaction = blobStx(keyPair1)
    val sidecar: ByteString = networkForm(131330)
    pendingTransactionsManager ! AddOrOverrideTransaction(blob, Some(sidecar))
    pendingTransactionsManager ! AddOrOverrideTransaction(blob)

    val response: PendingTransactionsResponse = pool(this, pendingTransactionsManager)
    response.pendingTransactions.map(_.stx.tx.hash) shouldBe Seq(blob.hash)
    response.blobTxNetworkBytes shouldBe Map(blob.hash.value -> sidecar)

  // B-1281: the blobs are bounded by their bytes, the other types by `tx-pool-size`
  it should "evict no blob tx for a full pool of other types, nor one of those for a blob tx" taggedAs (UnitTest) in new TestSetup:
    val ptm: ActorRef[Command] = spawnPtm(config = poolConfig(size = 2))
    def key(): AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
    val blobs: Seq[SignedTransaction] = Seq.fill(3)(blobStx(key()))
    val others: Seq[SignedTransaction] =
      (1 to 3).map(n => newStx(0, tx.copy(gasPrice = GasPrice(n * 1000)), key()).tx)
    others.take(2).foreach(ptm ! AddOrOverrideTransaction(_))
    blobs.foreach(ptm ! AddOrOverrideTransaction(_, Some(networkForm(131330))))
    pool(this, ptm).pendingTransactions.map(_.stx.tx.hash).toSet shouldBe (blobs ++ others.take(2)).map(_.hash).toSet
    ptm ! AddOrOverrideTransaction(others(2))
    val response: PendingTransactionsResponse = pool(this, ptm)
    response.pendingTransactions.map(_.stx.tx.hash).toSet shouldBe
      (blobs ++ Seq(others(0), others(2))).map(_.hash).toSet // the first has the local share
    response.blobTxNetworkBytes.keySet shouldBe blobs.map(_.hash.value).toSet

  // A peer's blob tx: since B-712 a locally submitted tx does not age out.
  it should "drop a blob tx's sidecar when the tx times out" taggedAs (UnitTest) in new TestSetup:
    val now = new java.util.concurrent.atomic.AtomicLong(1_000_000L)
    val ptm: ActorRef[Command] = spawnPtm(config = poolConfig(timeout = 1.second), clock = () => now.get())
    val blob: SignedTransaction = blobStx(keyPair1)
    ptm ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets
          .PooledTransactions(BigInt(0), Seq(blob), blobTxRawBytes = Map(blob.hash.value -> networkForm(131330))),
        peer1.id
      )
    )
    pool(this, ptm).blobTxNetworkBytes should have size 1

    now.addAndGet(1.second.toMillis)
    val response: PendingTransactionsResponse = pool(this, ptm)
    response.pendingTransactions shouldBe empty
    response.blobTxNetworkBytes shouldBe empty

  it should "evict the blob txs that pay least, sidecar and tx together, past the sidecar byte budget" taggedAs (
    UnitTest
  ) in new TestSetup:
    val ptm: ActorRef[Command] = spawnPtm(config = poolConfig(sidecarBudget = 300000L))
    val keyPair3: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
    val blobs: Seq[SignedTransaction] =
      Seq(keyPair1, keyPair2, keyPair3).zipWithIndex.map((key, i) => blobStx(key, tip = 10 + i))
    blobs.foreach(blob => ptm ! AddOrOverrideTransaction(blob, Some(networkForm(131330))))

    val response: PendingTransactionsResponse = pool(this, ptm)
    response.blobTxNetworkBytes.keySet shouldBe blobs.drop(1).map(_.hash.value).toSet
    response.blobTxNetworkBytes.values.map(_.length.toLong).sum should be <= 300000L
    response.pendingTransactions.map(_.stx.tx.hash).toSet shouldBe blobs.drop(1).map(_.hash).toSet

  // B-1281: the Engine API reads the pooled blobs from the index, which follows the pool's every change.
  it should "index the blobs of the txs it holds, and of no other" taggedAs (UnitTest) in new TestSetup:
    val index = new BlobIndex
    val ptm: ActorRef[Command] = spawnPtm(config = poolConfig(sidecarBudget = 300000L), blobIndex = index)
    val keyPair3: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
    val Seq(first, second, third) = Seq(keyPair1, keyPair2, keyPair3).zipWithIndex.map { case (keyPair, i) =>
      val stx = blobStx(keyPair, tip = 10 + i)
      val hash = BlobVersionedHash(BlobIndexFixtures.hash(i))
      SignedTransaction.sign(
        stx.tx.asInstanceOf[BlobTransaction].copy(blobVersionedHashes = List(hash)),
        keyPair,
        Some(0x3d)
      )
    }: @unchecked
    def add(stx: SignedTransaction): Unit = ptm ! AddOrOverrideTransaction(stx, Some(networkForm(131330)))
    def indexed: Set[ByteString] =
      pool(this, ptm)
      index.hashes
    def hashes(is: Int*): Set[ByteString] = is.map(BlobIndexFixtures.hash).toSet

    add(first)
    add(second)
    indexed shouldBe hashes(0, 1)
    // the byte budget pushes out the one that pays least
    add(third)
    indexed shouldBe hashes(1, 2)
    ptm ! RemoveTransactions(Seq(second))
    indexed shouldBe hashes(2)
    ptm ! ClearPendingTransactions
    indexed shouldBe empty

  it should "enforce the sidecar byte budget on blob txs delivered by peers" taggedAs (UnitTest) in new TestSetup:
    val ptm: ActorRef[Command] = spawnPtm(config = poolConfig(sidecarBudget = 300000L))
    val keyPair3: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
    val blobs: Seq[SignedTransaction] =
      Seq(keyPair1, keyPair2, keyPair3).zipWithIndex.map((key, i) => blobStx(key, tip = 10 + i))
    blobs.zipWithIndex.foreach { case (blob, i) =>
      ptm ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets
            .PooledTransactions(BigInt(i), Seq(blob), blobTxRawBytes = Map(blob.hash.value -> networkForm(131330))),
          peer1.id
        )
      )
    }

    val response: PendingTransactionsResponse = pool(this, ptm)
    response.blobTxNetworkBytes.keySet shouldBe blobs.drop(1).map(_.hash.value).toSet
    response.pendingTransactions.map(_.stx.tx.hash).toSet shouldBe blobs.drop(1).map(_.hash).toSet

  it should "not pool a blob tx whose sidecar alone exceeds the sidecar byte budget" taggedAs (UnitTest) in new TestSetup:
    val ptm: ActorRef[Command] = spawnPtm(config = poolConfig(sidecarBudget = 100000L))
    ptm ! AddOrOverrideTransaction(blobStx(keyPair1), Some(networkForm(131330)))

    val response: PendingTransactionsResponse = pool(this, ptm)
    response.pendingTransactions shouldBe empty
    response.blobTxNetworkBytes shouldBe empty

  // B-898: the sidecar budget removes a blob tx explicitly, which the cache's removal listener does not queue for its
  // sender's pending-nonce gate (B-895). The gate stayed raised with nothing pooled under it, and this pool reads no
  // state, so the sender's next tx at the nonce the blob tx left was refused as below the gate (NonceBelowPending).
  it should "set again the pending-nonce gate of a sender whose blob tx the sidecar budget pushed out (B-898)" taggedAs (
    UnitTest
  ) in new TestSetup:
    val metrics = new TxPoolMetrics
    val ptm: ActorRef[Command] = spawnPtm(config = poolConfig(sidecarBudget = 300000L), metrics = metrics)
    val keyPair3: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
    val blobs: Seq[SignedTransaction] =
      Seq(keyPair1, keyPair2, keyPair3).zipWithIndex.map((key, i) => blobStx(key, tip = 10 + i))
    blobs.foreach(blob => ptm ! AddOrOverrideTransaction(blob, Some(networkForm(131330))))
    pool(this, ptm).pendingTransactions.map(_.stx.tx.hash).toSet shouldBe blobs.drop(1).map(_.hash).toSet
    // keyPair1 has nothing pooled: its tx at nonce 0 is taken
    val next: SignedTransactionWithSender = newStx(0, tx.copy(nonce = 0), keyPair1)
    ptm ! AddTransactions(Set(next))
    pool(this, ptm).pendingTransactions.map(_.stx.tx.hash) should contain(next.tx.hash)
    metrics.snapshot.rejected shouldBe empty

  it should "set again the pending-nonce gate of a sender whose blob tx alone exceeds the sidecar budget (B-898)" taggedAs (
    UnitTest
  ) in new TestSetup:
    val metrics = new TxPoolMetrics
    val ptm: ActorRef[Command] = spawnPtm(config = poolConfig(sidecarBudget = 100000L), metrics = metrics)
    ptm ! AddOrOverrideTransaction(blobStx(keyPair1), Some(networkForm(131330)))
    pool(this, ptm).pendingTransactions shouldBe empty
    val next: SignedTransactionWithSender = newStx(0, tx.copy(nonce = 0), keyPair1)
    ptm ! AddTransactions(Set(next))
    pool(this, ptm).pendingTransactions.map(_.stx.tx.hash) shouldBe Seq(next.tx.hash)
    metrics.snapshot.rejected shouldBe Map("SidecarOverBudget" -> 1L)

  // ---- PooledTransactions: blob sidecar checks before admission ------------------------------------------------------
  //
  // go-ethereum adds a reply's txs through the pool's full validation, the sidecar's KZG proofs included, and drops the
  // peer whose tx fails with a KZG or sidecar-format error (eth/fetcher/tx_fetcher.go Enqueue). The rows use real
  // sidecars: one zero blob, its commitment and proofs, against a head at Cancun (version-0 sidecar, blob proof) or at
  // Osaka (version-1 sidecar, cell proofs).

  /** The sender of the blob replacement test: its account is in the pool's state, so it is fixed before the pool. */
  private object BlobReorg:
    val keyPairs: Seq[AsymmetricCipherKeyPair] = Seq.fill(3)(crypto.generateKeyPair(new java.security.SecureRandom))
    def accounts(nonce: Int): Map[Address, com.chipprbots.ethereum.domain.Account] =
      keyPairs.map { keyPair =>
        Address(keyPair) -> com.chipprbots.ethereum.domain.Account(
          nonce = com.chipprbots.ethereum.domain.UInt256(nonce),
          balance = com.chipprbots.ethereum.domain.UInt256(BigInt(10).pow(24))
        )
      }.toMap

  private object BlobReplacement:
    val keyPair: AsymmetricCipherKeyPair = crypto.generateKeyPair(new java.security.SecureRandom())

  private object RealSidecar:
    import ethereum.ckzg4844.CKZG4844JNI
    com.chipprbots.ethereum.crypto.KzgTestSetup.ensureLoaded()

    val blob: Array[Byte] = new Array[Byte](CKZG4844JNI.BYTES_PER_BLOB)

    /** A second blob (first field element 1): its proofs do not verify against `blob`. */
    val otherBlob: Array[Byte] =
      val b = blob.clone()
      b(31) = 1
      b
    val commitment: Array[Byte] = CKZG4844JNI.blobToKzgCommitment(blob)
    val versionedHash: ByteString = ByteString(0x01.toByte) ++ ByteString(crypto.sha256(commitment).drop(1))

    /** A blob whose every cell differs (each field element has a zero first byte, below the BLS modulus), so a cell
      * taken from the wrong place, or a wrong slice of the blob, shows.
      */
    val patterned: Array[Byte] =
      Array.tabulate[Byte](CKZG4844JNI.BYTES_PER_BLOB)(i => if i % 32 == 0 then 0 else ((i * 31 + i / 7) & 0xff).toByte)
    val patternedCommitment: Array[Byte] = CKZG4844JNI.blobToKzgCommitment(patterned)
    val patternedHash: ByteString = ByteString(0x01.toByte) ++ ByteString(crypto.sha256(patternedCommitment).drop(1))
    def blobProof(of: Array[Byte]): Array[Byte] =
      CKZG4844JNI.computeBlobKzgProof(of, CKZG4844JNI.blobToKzgCommitment(of))
    def cellProofs(of: Array[Byte]): Seq[Array[Byte]] =
      com.chipprbots.ethereum.crypto.KzgCellProofs.computeCellsAndKzgProofs(of)._2.toSeq

    import com.chipprbots.ethereum.rlp
    private def values(items: Seq[Array[Byte]]) = rlp.RLPList(items.map(rlp.RLPValue(_))*)
    private def body(stx: SignedTransaction): rlp.RLPEncodeable =
      import ETHPackets.SignedTransactions.SignedTransactionEnc
      SignedTransactionEnc(stx).toRLPEncodable match
        case p: rlp.PrefixedRLPEncodable => p.prefixedRLPEncodeable
        case other                       => other

    /** EIP-4844 network form: 0x03 || rlp([tx, blobs, commitments, proofs]). */
    def version0(
        stx: SignedTransaction,
        blobs: Seq[Array[Byte]],
        proofs: Seq[Array[Byte]],
        commitment: Array[Byte] = commitment
    ): ByteString =
      ByteString(
        0x03.toByte +: rlp.encode(rlp.RLPList(body(stx), values(blobs), values(Seq(commitment)), values(proofs)))
      )

    /** EIP-7594 network form: 0x03 || rlp([tx, 1, blobs, commitments, cell_proofs]). */
    def version1(
        stx: SignedTransaction,
        blobs: Seq[Array[Byte]],
        proofs: Seq[Array[Byte]],
        commitment: Array[Byte] = commitment
    ): ByteString =
      ByteString(
        0x03.toByte +: rlp.encode(
          rlp.RLPList(body(stx), rlp.RLPValue(Array(1.toByte)), values(blobs), values(Seq(commitment)), values(proofs))
        )
      )

  class BlobDeliverySetup(
      headTimestamp: Long,
      state: Map[Address, com.chipprbots.ethereum.domain.Account] = Map.empty,
      poolTimeout: Option[FiniteDuration] = None,
      clock: () => Long = () => System.currentTimeMillis(),
      sidecarExecutor: Option[scala.concurrent.ExecutionContext] = None
  ) extends TestSetupWithHead(headTimestamp, state, poolTimeout, clock, sidecarExecutor):
    def realBlobTx(
        versionedHash: ByteString = RealSidecar.versionedHash,
        keyPair: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom),
        value: BigInt = 0,
        // times the least fees the pool takes
        fees: Int = 1,
        nonce: Int = 0
    ): SignedTransaction =
      SignedTransaction.sign(
        BlobTransaction(
          chainId = chainConfig.chainId.value,
          nonce = nonce,
          maxPriorityFeePerGas = BigInt(fees),
          maxFeePerGas = BaseFeeCalculator.InitialBaseFee * 2 * fees,
          gasLimit = GasAmount(21000),
          receivingAddress = Some(Address(42)),
          value = value,
          payload = ByteString.empty,
          accessList = Nil,
          maxFeePerBlobGas = BigInt(10).pow(9) * fees,
          blobVersionedHashes = List(BlobVersionedHash(versionedHash))
        ),
        keyPair,
        Some(chainConfig.chainId.value)
      )

    /** peer1's handshake, negotiating `capability`: the reply's blob count rule reads it. */
    def connect(capability: com.chipprbots.ethereum.network.p2p.messages.Capability, peer: Peer = peer1): Unit =
      import com.chipprbots.ethereum.network.NetworkPeerManagerActor.{PeerInfo, RemoteStatus}
      val status = RemoteStatus(
        capability,
        1L,
        com.chipprbots.ethereum.domain.ChainWeight.totalDifficultyOnly(0),
        ByteString(new Array[Byte](32)),
        ByteString(new Array[Byte](32))
      )
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.PeerHandshakeSuccessful(peer, PeerInfo(status, forkAccepted = true))
      )

    def deliver(txs: Seq[SignedTransaction], forms: Map[ByteString, ByteString]): Unit =
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(BigInt(1), txs, blobTxRawBytes = forms), peer1.id)
      )

    def pooled: Seq[ByteString] =
      pendingTransactionsManager
        .ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref))
        .futureValue
        .pendingTransactions
        .map(_.stx.tx.hash.value)

  // ---- eth/72 sparse blobpool (EIP-8070): a blob tx delivered without its blobs, and its cells --------------------------

  class CellSetup(
      headTimestamp: Long,
      state: Map[Address, com.chipprbots.ethereum.domain.Account] = Map.empty,
      clock: () => Long = () => System.currentTimeMillis(),
      sidecarExecutor: Option[scala.concurrent.ExecutionContext] = None
  ) extends BlobDeliverySetup(headTimestamp, state, clock = clock, sidecarExecutor = sidecarExecutor):
    /** The GetCells the pool sent peer1 next. */
    def expectGetCells(): ETHPackets.GetCells =
      val sent = etcPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd]
      sent.peerId shouldBe peer1.id
      sent.message.underlyingMsg match
        case request: ETHPackets.GetCells => request
        case other                        => fail(s"expected GetCells, got $other")

    /** peer1's answer to `request`: the cells `mask` selects of `blob`, for `hash`. */
    def answerCells(request: ETHPackets.GetCells, hash: ByteString, blob: Array[Byte], mask: ByteString): Unit =
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.Cells(
            request.requestId,
            Seq(hash),
            Seq(BlobCells.cellsOf(Seq(ByteString(blob)), mask)),
            mask
          ),
          peer1.id
        )
      )

    def sidecars: Map[ByteString, ByteString] =
      pendingTransactionsManager
        .ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref))
        .futureValue
        .blobTxNetworkBytes

    /** `peer`'s handshake, negotiating `capability`, to the pool `ptm`. */
    def handshake(
        ptm: ActorRef[Command],
        peer: Peer,
        capability: com.chipprbots.ethereum.network.p2p.messages.Capability
    ): Unit =
      import com.chipprbots.ethereum.network.NetworkPeerManagerActor.{PeerInfo, RemoteStatus}
      val status = RemoteStatus(
        capability,
        1L,
        com.chipprbots.ethereum.domain.ChainWeight.totalDifficultyOnly(0),
        ByteString(new Array[Byte](32)),
        ByteString(new Array[Byte](32))
      )
      ptm ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer, PeerInfo(status, forkAccepted = true)))

    /** A blob tx and its whole version-1 network form, the sidecar of the zero blob. */
    def pooledBlobTx(): (SignedTransaction, ByteString) =
      val blob = realBlobTx()
      (blob, RealSidecar.version1(blob, Seq(RealSidecar.blob), RealSidecar.cellProofs(RealSidecar.blob)))

  it should "fetch the cells of a blob tx an ETH72 peer delivered without its blobs, then admit it whole (version 1)" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val blob: SignedTransaction = realBlobTx()
    val proofs: Seq[Array[Byte]] = RealSidecar.cellProofs(RealSidecar.blob)
    deliver(Seq(blob), Map(blob.hash.value -> RealSidecar.version1(blob, Nil, proofs)))

    val request: ETHPackets.GetCells = expectGetCells()
    request.hashes shouldBe Seq(blob.hash.value)
    request.mask shouldBe BlobCells.DataMask
    pooled shouldBe empty

    answerCells(request, blob.hash.value, RealSidecar.blob, request.mask)
    eventually(pooled shouldBe Seq(blob.hash.value))
    // what is pooled, and so served to the engine and to older peers, is the whole sidecar
    sidecars shouldBe Map(blob.hash.value -> RealSidecar.version1(blob, Seq(RealSidecar.blob), proofs))
    peerManager.expectNoMessage(200.millis)

  it should "fetch the cells of a blob tx an ETH72 peer delivered without its blobs, then admit it whole (version 0)" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 100L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val blob: SignedTransaction = realBlobTx()
    val proofs: Seq[Array[Byte]] = Seq(RealSidecar.blobProof(RealSidecar.blob))
    deliver(Seq(blob), Map(blob.hash.value -> RealSidecar.version0(blob, Nil, proofs)))

    val request: ETHPackets.GetCells = expectGetCells()
    answerCells(request, blob.hash.value, RealSidecar.blob, request.mask)
    eventually(pooled shouldBe Seq(blob.hash.value))
    sidecars shouldBe Map(blob.hash.value -> RealSidecar.version0(blob, Seq(RealSidecar.blob), proofs))
    peerManager.expectNoMessage(200.millis)

  it should "not admit a blob tx whose delivered cells do not prove against its commitment, and drop the peer (version 1)" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val blob: SignedTransaction = realBlobTx()
    deliver(
      Seq(blob),
      Map(blob.hash.value -> RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob)))
    )
    val request: ETHPackets.GetCells = expectGetCells()
    answerCells(request, blob.hash.value, RealSidecar.otherBlob, request.mask)
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    pooled shouldBe empty
    sidecars shouldBe empty

  it should "not admit a blob tx whose delivered cells rebuild a blob its blob proof refuses, and drop the peer (version 0)" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 100L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val blob: SignedTransaction = realBlobTx()
    deliver(
      Seq(blob),
      Map(blob.hash.value -> RealSidecar.version0(blob, Nil, Seq(RealSidecar.blobProof(RealSidecar.blob))))
    )
    val request: ETHPackets.GetCells = expectGetCells()
    answerCells(request, blob.hash.value, RealSidecar.otherBlob, request.mask)
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    pooled shouldBe empty

  it should "drop the peer that answers a GetCells with a cell count other than the one asked for" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val blob: SignedTransaction = realBlobTx()
    deliver(
      Seq(blob),
      Map(blob.hash.value -> RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob)))
    )
    val request: ETHPackets.GetCells = expectGetCells()
    val cells: Seq[ByteString] = BlobCells.cellsOf(Seq(ByteString(RealSidecar.blob)), request.mask).drop(1)
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.Cells(request.requestId, Seq(blob.hash.value), Seq(cells), request.mask),
        peer1.id
      )
    )
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    pooled shouldBe empty

  // devp2p `Cells`: a responder clears the bits of the cells it does not have; it never adds one.

  private def withBit(mask: ByteString, cell: Int, set: Boolean): ByteString =
    val bit = 1 << (cell % 8)
    val byte = mask(cell / 8)
    ByteString(mask.toArray.updated(cell / 8, (if set then byte | bit else byte & ~bit).toByte))

  it should "keep the peer that answers a GetCells with fewer cells and says so in its mask, and not admit the tx" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val (blob, _) = pooledBlobTx()
    deliver(
      Seq(blob),
      Map(blob.hash.value -> RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob)))
    )
    val request: ETHPackets.GetCells = expectGetCells()
    answerCells(request, blob.hash.value, RealSidecar.blob, withBit(request.mask, cell = 63, set = false))
    peerManager.expectNoMessage(300.millis)
    etcPeerManager.expectNoMessage(100.millis)
    pooled shouldBe empty

  it should "drop the peer that answers a GetCells with a cell it was not asked for" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val (blob, _) = pooledBlobTx()
    deliver(
      Seq(blob),
      Map(blob.hash.value -> RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob)))
    )
    val request: ETHPackets.GetCells = expectGetCells()
    answerCells(request, blob.hash.value, RealSidecar.blob, withBit(request.mask, cell = 64, set = true))
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    pooled shouldBe empty

  // the wire decoder takes a mask of any length: nothing may be counted from it before its width is checked
  for width <- Seq(0, 15, 17, 16 * 1024 * 1024) do
    it should s"drop the peer that answers a GetCells with a mask of $width bytes, without reading it" taggedAs (
      UnitTest
    ) in new CellSetup(headTimestamp = 200L):
      connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
      val (blob, _) = pooledBlobTx()
      deliver(
        Seq(blob),
        Map(blob.hash.value -> RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob)))
      )
      val request: ETHPackets.GetCells = expectGetCells()
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.Cells(request.requestId, Seq(blob.hash.value), Seq(Nil), ByteString(new Array[Byte](width))),
          peer1.id
        )
      )
      peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
      pooled shouldBe empty

  it should "ask the same peer for the txs a reply with fewer cells left out" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val blobs: Seq[SignedTransaction] = Seq(realBlobTx(), realBlobTx())
    deliver(
      blobs,
      blobs.map(b => b.hash.value -> RealSidecar.version1(b, Nil, RealSidecar.cellProofs(RealSidecar.blob))).toMap
    )
    val request: ETHPackets.GetCells = expectGetCells()
    answerCells(request, request.hashes.head, RealSidecar.blob, withBit(request.mask, cell = 63, set = false))
    val again: ETHPackets.GetCells = expectGetCells()
    again.hashes shouldBe request.hashes.tail
    answerCells(again, again.hashes.head, RealSidecar.blob, again.mask)
    eventually(pooled shouldBe again.hashes)
    peerManager.expectNoMessage(200.millis)

  it should "drop the peer whose cells do not match in number the smaller mask it answers with" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val (blob, _) = pooledBlobTx()
    deliver(
      Seq(blob),
      Map(blob.hash.value -> RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob)))
    )
    val request: ETHPackets.GetCells = expectGetCells()
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.Cells(
          request.requestId,
          Seq(blob.hash.value),
          Seq(BlobCells.cellsOf(Seq(ByteString(RealSidecar.blob)), request.mask)),
          withBit(request.mask, cell = 63, set = false)
        ),
        peer1.id
      )
    )
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    pooled shouldBe empty

  // hive's BlobTxWithInvalidCells sends its tx from the sender and nonce GetCells pooled one from, at the same fees, and
  // waits for the request: the price bump is a rule of admission, not of the fetch.
  it should "fetch the cells of a blob tx whose sender and nonce a pooled one has, at the same fees" taggedAs (
    UnitTest
  ) in {
    val sender = crypto.generateKeyPair(new java.security.SecureRandom)
    // a transaction at a pooled one's nonce is taken only once the head's state is read
    val funded =
      com.chipprbots.ethereum.domain.Account(balance = com.chipprbots.ethereum.domain.UInt256(BigInt(10).pow(20)))
    new CellSetup(headTimestamp = 200L, state = Map(Address(sender) -> funded)):
      connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
      val proofs: Seq[Array[Byte]] = RealSidecar.cellProofs(RealSidecar.blob)
      val first: SignedTransaction = realBlobTx(keyPair = sender)
      val second: SignedTransaction = realBlobTx(keyPair = sender, value = 1)
      deliver(Seq(first), Map(first.hash.value -> RealSidecar.version1(first, Nil, proofs)))
      val request: ETHPackets.GetCells = expectGetCells()
      answerCells(request, first.hash.value, RealSidecar.blob, request.mask)
      eventually(pooled shouldBe Seq(first.hash.value))

      deliver(Seq(second), Map(second.hash.value -> RealSidecar.version1(second, Nil, proofs)))
      expectGetCells().hashes shouldBe Seq(second.hash.value)
  }

  it should "drop the peer that answers a GetCells with cells of a tx it was not asked about" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val blob: SignedTransaction = realBlobTx()
    deliver(
      Seq(blob),
      Map(blob.hash.value -> RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob)))
    )
    val request: ETHPackets.GetCells = expectGetCells()
    answerCells(request, ByteString(Array.fill[Byte](32)(5)), RealSidecar.blob, request.mask)
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    pooled shouldBe empty

  it should "keep the peer that answers a GetCells with no cells, and not admit the tx" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val blob: SignedTransaction = realBlobTx()
    deliver(
      Seq(blob),
      Map(blob.hash.value -> RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob)))
    )
    val request: ETHPackets.GetCells = expectGetCells()
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(ETHPackets.Cells(request.requestId, Nil, Nil, request.mask), peer1.id)
    )
    peerManager.expectNoMessage(300.millis)
    etcPeerManager.expectNoMessage(100.millis)
    pooled shouldBe empty

  it should "ignore a Cells reply that answers no request of its own" taggedAs (UnitTest) in new CellSetup(
    headTimestamp = 200L
  ):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val blob: SignedTransaction = realBlobTx()
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.Cells(
          BigInt(999),
          Seq(blob.hash.value),
          Seq(BlobCells.cellsOf(Seq(ByteString(RealSidecar.blob)), BlobCells.DataMask)),
          BlobCells.DataMask
        ),
        peer1.id
      )
    )
    peerManager.expectNoMessage(300.millis)
    pooled shouldBe empty

  it should "drop the peer of a blob-less blob tx whose sidecar has the wrong number of proofs, before asking for cells" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val blob: SignedTransaction = realBlobTx()
    deliver(
      Seq(blob),
      Map(blob.hash.value -> RealSidecar.version1(blob, Nil, Seq(RealSidecar.blobProof(RealSidecar.blob))))
    )
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    etcPeerManager.expectNoMessage(100.millis)
    pooled shouldBe empty

  // ---- eth/72 serving: a blob tx without its blobs, to an eth/72 peer only ------------------------------------------

  it should "announce a blob tx to an ETH72 peer at its blob-less length with an all-ones cell mask, and to an ETH69 peer at its full length" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    val (blob, full) = pooledBlobTx()
    handshake(pendingTransactionsManager, peer1, com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    handshake(pendingTransactionsManager, peer2, com.chipprbots.ethereum.network.p2p.messages.Capability.ETH69)
    pendingTransactionsManager ! AddOrOverrideTransaction(blob, Some(full))

    val announced: Map[PeerId, Any] = etcPeerManager
      .receiveN(2)
      .map { case SendMessageCmd(message, peerId) => peerId -> message.underlyingMsg }
      .toMap
    announced(peer1.id) match
      case NewPooledTransactionHashes72(types, sizes, hashes, mask) =>
        types shouldBe Seq(Transaction.Type03)
        hashes shouldBe Seq(blob.hash.value)
        mask shouldBe BlobCells.AllMask
        sizes shouldBe Seq(BigInt(BlobCells.stripBlobs(full).toOption.get.length))
      case other => fail(s"Unexpected: $other")
    announced(peer2.id) match
      case NewPooledTransactionHashes(_, sizes, _) => sizes shouldBe Seq(BigInt(full.length))
      case other                                   => fail(s"Unexpected: $other")

  it should "serve a blob tx without its blobs on ETH72, as the RLP empty list, and with them on ETH69" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    import ETHPackets.PooledTransactions.*
    val (blob, full) = pooledBlobTx()
    pendingTransactionsManager ! AddOrOverrideTransaction(blob, Some(full))
    handshake(pendingTransactionsManager, peer1, com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    handshake(pendingTransactionsManager, peer2, com.chipprbots.ethereum.network.p2p.messages.Capability.ETH69)
    etcPeerManager.receiveN(2) // the announcements
    def served(peer: Peer): ETHPackets.PooledTransactions =
      pendingTransactionsManager ! ServePooledTransactions(BigInt(7), Seq(blob.hash.value), peer.id)
      val sent = etcPeerManager.expectMsgType[SendMessageCmd]
      sent.peerId shouldBe peer.id
      sent.message.toBytes.toPooledTransactions // through the wire codec, as the peer reads it

    val eth72: PooledTransactions = served(peer1)
    eth72.requestId shouldBe BigInt(7)
    eth72.txs.map(_.hash) shouldBe Seq(blob.hash)
    val stripped: ByteString = eth72.blobTxRawBytes(blob.hash.value)
    stripped shouldBe BlobCells.stripBlobs(full).toOption.get
    // the blobs field is item 2 of [tx, 1, blobs, commitments, cell_proofs]: the empty list 0xc0, not the empty string 0x80
    com.chipprbots.ethereum.rlp.rawDecodeExact(stripped.drop(1).toArray) match
      case l: com.chipprbots.ethereum.rlp.RLPList =>
        l.items.size shouldBe 5
        l.items(2) shouldBe com.chipprbots.ethereum.rlp.RLPList()
      case other => fail(s"Unexpected: $other")
    BlobSidecar.fromNetworkForm(stripped.toArray).toOption.get.commitments should have size 1

    val eth69: PooledTransactions = served(peer2)
    eth69.blobTxRawBytes(blob.hash.value) shouldBe full
    BlobSidecar.fromNetworkForm(full.toArray).toOption.get.blobs should have size 1

  it should "serve only the txs it holds, in request order, on ETH72" taggedAs (UnitTest) in new CellSetup(
    headTimestamp = 200L
  ):
    import ETHPackets.PooledTransactions.*
    val (blob, full) = pooledBlobTx()
    pendingTransactionsManager ! AddOrOverrideTransaction(blob, Some(full))
    handshake(pendingTransactionsManager, peer1, com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    etcPeerManager.expectMsgType[SendMessageCmd] // the announcement
    pendingTransactionsManager ! ServePooledTransactions(
      BigInt(1),
      Seq(ByteString(Array.fill[Byte](32)(1)), blob.hash.value),
      peer1.id
    )
    etcPeerManager.expectMsgType[SendMessageCmd].message.toBytes.toPooledTransactions.txs.map(_.hash) shouldBe Seq(
      blob.hash
    )

  it should "admit on one node what another serves on ETH72, after a cell fetch, and drop nobody" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    import ETHPackets.PooledTransactions.*
    import ETHPackets.GetCells.*
    import ETHPackets.Cells.*
    val eth72 = com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72
    // node B holds the blob tx whole
    val bEtc: TestProbe = TestProbe()
    val nodeB: ActorRef[Command] = testKit.spawn(
      PendingTransactionsManager(txPoolConfig, TestProbe().ref, bEtc.ref, TestProbe().ref, pendingTxTopic),
      s"ptm-b-${java.util.UUID.randomUUID()}"
    )
    val blob: SignedTransaction = realBlobTx(RealSidecar.patternedHash)
    val full: ByteString = RealSidecar.version1(
      blob,
      Seq(RealSidecar.patterned),
      RealSidecar.cellProofs(RealSidecar.patterned),
      RealSidecar.patternedCommitment
    )
    handshake(nodeB, peer1, eth72) // peer1 stands for node A on B's side
    nodeB ! AddOrOverrideTransaction(blob, Some(full))
    val announcement: NewPooledTransactionHashes72 = bEtc.expectMsgType[SendMessageCmd].message.underlyingMsg match
      case a: NewPooledTransactionHashes72 => a
      case other                           => fail(s"Unexpected: $other")
    announcement.mask shouldBe BlobCells.AllMask

    // B serves its tx; its length is the announced one
    nodeB ! ServePooledTransactions(BigInt(1), announcement.hashes, peer1.id)
    val served: PooledTransactions = bEtc.expectMsgType[SendMessageCmd].message.toBytes.toPooledTransactions
    served.originalSizes shouldBe Seq(announcement.sizes.head.toInt)

    // A (this setup's pool) takes it from B, and asks B for the cells
    connect(eth72)
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.MessageFromPeer(served, peer1.id))
    val request: GetCells = expectGetCells().toBytes.toGetCells
    pooled shouldBe empty

    // B answers from its sidecar, as BlockchainHostActor does
    val forms: Map[ByteString, ByteString] = nodeB
      .ask[BlobSidecarsResponse](ref => GetBlobSidecarsReq(request.hashes, ref))
      .futureValue
      .networkForms
    val answered: Vector[(ByteString, Seq[ByteString])] =
      BlobCells.answer(request.hashes, forms, request.mask, maxCells = 1024)
    // and what B announced is what it can serve, to a peer that asks for all of it
    BlobCells.answer(announcement.hashes, forms, announcement.mask, maxCells = 1024) shouldBe
      Vector(blob.hash.value -> BlobCells.cellsOf(Seq(ByteString(RealSidecar.patterned)), announcement.mask))
    val cells: Cells = ETHPackets.Cells(request.requestId, answered.map(_._1), answered.map(_._2), request.mask)
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.MessageFromPeer(cells.toBytes.toCells, peer1.id))

    eventually(pooled shouldBe Seq(blob.hash.value))
    sidecars shouldBe Map(blob.hash.value -> full)
    peerManager.expectNoMessage(200.millis)

  it should "ask the same peer for the cells a reply left out, once the rest is admitted" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val first: SignedTransaction = realBlobTx()
    val second: SignedTransaction = realBlobTx()
    val form: ByteString = RealSidecar.version1(first, Nil, RealSidecar.cellProofs(RealSidecar.blob))
    deliver(
      Seq(first, second),
      Map(
        first.hash.value -> form,
        second.hash.value -> RealSidecar.version1(second, Nil, RealSidecar.cellProofs(RealSidecar.blob))
      )
    )
    val request: ETHPackets.GetCells = expectGetCells()
    request.hashes.toSet shouldBe Set(first.hash.value, second.hash.value)
    val answeredHash: ByteString = request.hashes.head
    val leftOut: ByteString = request.hashes.last
    answerCells(request, answeredHash, RealSidecar.blob, request.mask)

    val again: ETHPackets.GetCells = expectGetCells()
    again.hashes shouldBe Seq(leftOut)
    eventually(pooled shouldBe Seq(answeredHash))
    answerCells(again, leftOut, RealSidecar.blob, again.mask)
    eventually(pooled.toSet shouldBe Set(first.hash.value, second.hash.value))
    peerManager.expectNoMessage(200.millis)

  /** The time of [[TwoProviders]], in milliseconds: it passes only when the test says so. */
  private class CellClock extends java.util.concurrent.atomic.AtomicLong(1_000_000L)

  /** peer1 and peer2 both announced two blob txs; peer1 delivered them without their blobs, one after the other. */
  private class TwoProviders(val now: CellClock = new CellClock)
      extends CellSetup(headTimestamp = 200L, clock = () => now.get()):
    private val eth72 = com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72
    connect(eth72)
    handshake(pendingTransactionsManager, peer2, eth72)

    /** The GetCells for a new blob tx, sent to peer1. */
    def fetchFromPeer1(): (ByteString, ETHPackets.GetCells) =
      val blob = realBlobTx()
      val hash = blob.hash.value
      val form = RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob))
      announceFrom(pendingTransactionsManager, peer1, hash, form.length)
      announceFrom(pendingTransactionsManager, peer2, hash, form.length)
      val sent = etcPeerManager.expectMsgType[SendMessageCmd]
      sent.peerId shouldBe peer1.id
      val id = sent.message.underlyingMsg match
        case ETHPackets.GetPooledTransactions(id, Seq(`hash`)) => id
        case other                                             => fail(s"expected GetPooledTransactions, got $other")
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.PooledTransactions(id, Seq(blob), blobTxRawBytes = Map(hash -> form)),
          peer1.id
        )
      )
      val request = expectGetCells()
      request.hashes shouldBe Seq(hash)
      hash -> request

    /** A blob tx that peer1 announces, and nobody else, with its form without blobs. */
    def onlyPeer1Has(): (SignedTransaction, ByteString) =
      val blob = realBlobTx()
      val form = RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob))
      announceFrom(pendingTransactionsManager, peer1, blob.hash.value, form.length)
      (blob, form)

    /** The id of the GetPooledTransactions for `hash` that `peer` is sent next. */
    def pooledRequest(peer: Peer, hash: ByteString): BigInt =
      val sent = etcPeerManager.expectMsgType[SendMessageCmd]
      sent.peerId shouldBe peer.id
      sent.message.underlyingMsg match
        case ETHPackets.GetPooledTransactions(id, Seq(`hash`)) => id
        case other                                             => fail(s"expected GetPooledTransactions, got $other")

    /** `peer`'s answer to request `id`: `blob`, without its blobs. */
    def serve(peer: Peer, id: BigInt, blob: SignedTransaction, form: ByteString): Unit =
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.PooledTransactions(id, Seq(blob), blobTxRawBytes = Map(blob.hash.value -> form)),
          peer.id
        )
      )

    /** What peer2 is asked for next, whole. */
    def askedOfPeer2(): Seq[ByteString] =
      val sent = etcPeerManager.expectMsgType[SendMessageCmd]
      sent.peerId shouldBe peer2.id
      sent.message.underlyingMsg match
        case ETHPackets.GetPooledTransactions(_, hashes) => hashes
        case other                                       => fail(s"expected GetPooledTransactions, got $other")

  it should "ask another provider for all a peer still owed cells of, once it is dropped over some" taggedAs UnitTest in
    (new TwoProviders:
      val (first, request) = fetchFromPeer1()
      val (second, _) = fetchFromPeer1()
      // no cells for a mask that says there are
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(ETHPackets.Cells(request.requestId, Seq(first), Seq(Nil), request.mask), peer1.id)
      )
      peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
      // before it has left, and before any timeout
      askedOfPeer2().toSet shouldBe Set(first, second)
    )

  it should "not ask a peer that is behind with cells for the same tx again and again" taggedAs UnitTest in
    (new TwoProviders:
      (1 to 4).foreach(_ => fetchFromPeer1())
      now.addAndGet(1000)
      val (blob, form) = onlyPeer1Has()
      val id: BigInt = etcPeerManager.expectMsgType[SendMessageCmd].message.underlyingMsg match
        case ETHPackets.GetPooledTransactions(id, Seq(hash)) if hash == blob.hash.value => id
        case other => fail(s"expected GetPooledTransactions, got $other")
      // the four are late, and go to peer2, which does not answer; the fifth's body comes in time
      now.addAndGet(4000)
      askedOfPeer2() should not be empty
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.PooledTransactions(id, Seq(blob), blobTxRawBytes = Map(blob.hash.value -> form)),
          peer1.id
        )
      )
      pooled shouldBe empty
      etcPeerManager.expectNoMessage(300.millis)
    )

  it should "ask a peer that is behind with cells for its next blob tx once it has caught up" taggedAs UnitTest in
    (new TwoProviders:
      val (hash, request) = fetchFromPeer1()
      (1 to 3).foreach(_ => fetchFromPeer1())
      now.addAndGet(5000)
      askedOfPeer2() should not be empty
      val (blob, _) = onlyPeer1Has()
      pooled shouldBe empty
      etcPeerManager.expectNoMessage(300.millis)
      answerCells(request, hash, RealSidecar.blob, request.mask)
      val sent: SendMessageCmd = etcPeerManager.expectMsgType[SendMessageCmd]
      sent.peerId shouldBe peer1.id
      sent.message.underlyingMsg match
        case ETHPackets.GetPooledTransactions(_, hashes) => hashes shouldBe Seq(blob.hash.value)
        case other                                       => fail(s"expected GetPooledTransactions, got $other")
    )

  it should "ask a provider that was behind, once it has caught up, for what another did not send" taggedAs UnitTest in
    (new TwoProviders:
      private def request72(to: Peer): ETHPackets.GetCells =
        val sent = etcPeerManager.expectMsgType[SendMessageCmd]
        sent.peerId shouldBe to.id
        sent.message.underlyingMsg match
          case r: ETHPackets.GetCells => r
          case other                  => fail(s"expected GetCells, got $other")
      // four that only peer1 has, whose cells it owes
      private val owed = (1 to 4).map { _ =>
        val (blob, form) = onlyPeer1Has()
        val id = pooledRequest(peer1, blob.hash.value)
        serve(peer1, id, blob, form)
        request72(peer1)
      }
      // and one that peer2 delivers, and then has no cells of
      val (blob, form) = onlyPeer1Has()
      val fromPeer1: BigInt = pooledRequest(peer1, blob.hash.value)
      announceFrom(pendingTransactionsManager, peer2, blob.hash.value, form.length)
      serve(peer1, fromPeer1, blob, form)
      now.addAndGet(5000)
      val fromPeer2: BigInt = pooledRequest(peer2, blob.hash.value)
      announceFrom(pendingTransactionsManager, peer1, blob.hash.value, form.length)
      serve(peer2, fromPeer2, blob, form)
      val noCells: GetCells = request72(peer2)
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(ETHPackets.Cells(noCells.requestId, Nil, Nil, noCells.mask), peer2.id)
      )
      pooled shouldBe empty
      etcPeerManager.expectNoMessage(300.millis)
      answerCells(owed.head, owed.head.hashes.head, RealSidecar.blob, owed.head.mask)
      pooledRequest(peer1, blob.hash.value)
    )

  it should "ask another provider for the cells a peer did not send in time, and take a late reply for nothing" taggedAs UnitTest in
    (new TwoProviders:
      val (hash, request) = fetchFromPeer1()
      now.addAndGet(5000)
      askedOfPeer2() shouldBe Seq(hash)
      answerCells(request, hash, RealSidecar.blob, request.mask)
      pooled shouldBe empty
      peerManager.expectNoMessage(200.millis)
    )

  // ---- cells from several peers (EIP-8070), none of which has them all ---------------------------------------------------

  private def cellMask(cells: Range): ByteString = BlobCells.maskOf(cells)

  /** Three eth/72 peers, and a blob tx whose every cell differs. */
  private class PartHolders(
      val now: CellClock = new CellClock,
      sidecarExecutor: Option[scala.concurrent.ExecutionContext] = None
  ) extends CellSetup(headTimestamp = 200L, clock = () => now.get(), sidecarExecutor = sidecarExecutor):
    private val eth72 = com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72
    private val peers = Seq(peer1, peer2, peer3)
    peers.foreach(handshake(pendingTransactionsManager, _, eth72))

    lazy val proofs: Seq[Array[Byte]] = RealSidecar.cellProofs(RealSidecar.patterned)
    lazy val blob: SignedTransaction = realBlobTx(RealSidecar.patternedHash)
    lazy val hash: ByteString = blob.hash.value
    lazy val whole: ByteString =
      RealSidecar.version1(blob, Seq(RealSidecar.patterned), proofs, RealSidecar.patternedCommitment)
    def body(proofs: Seq[Array[Byte]] = proofs): ByteString =
      RealSidecar.version1(blob, Nil, proofs, RealSidecar.patternedCommitment)

    def announces(peer: Peer, cells: Range, of: ByteString = hash, size: Int = body().length): Unit =
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets
            .NewPooledTransactionHashes72(
              Seq(Transaction.Type03),
              Seq(BigInt(size)),
              Seq(of),
              cellMask(cells)
            ),
          peer.id
        )
      )

    private def sent(): (Peer, Any) =
      val next = etcPeerManager.expectMsgType[SendMessageCmd]
      (peers.find(_.id == next.peerId).get, next.message.underlyingMsg)

    var lastBodyRequest: Map[Peer, BigInt] = Map.empty

    /** Who is asked for the body next, and the request's id. */
    def bodyRequest(): (Peer, BigInt) = sent() match
      case (peer, ETHPackets.GetPooledTransactions(id, Seq(`hash`))) =>
        lastBodyRequest += peer -> id
        (peer, id)
      case other => fail(s"expected GetPooledTransactions, got $other")

    def cellRequest(): (Peer, ETHPackets.GetCells) = sent() match
      case (peer, request: ETHPackets.GetCells) =>
        request.hashes shouldBe Seq(hash)
        (peer, request)
      case other => fail(s"expected GetCells, got $other")

    def serves(peer: Peer, id: BigInt, form: ByteString): Unit =
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.PooledTransactions(id, Seq(blob), blobTxRawBytes = Map(hash -> form)),
          peer.id
        )
      )

    def gives(peer: Peer, request: ETHPackets.GetCells, of: Array[Byte] = RealSidecar.patterned): Unit =
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.Cells(
            request.requestId,
            Seq(hash),
            Seq(BlobCells.cellsOf(Seq(ByteString(of)), request.mask)),
            request.mask
          ),
          peer.id
        )
      )

    /** After the pool has read what it was sent. */
    def later(): Unit =
      pooled shouldBe empty
      now.addAndGet(2000)

    /** Everyone asked gives what it is asked for, `wrong` cells of another blob. */
    def fetchCellsFrom(requests: Int, wrong: Peer*): Map[PeerId, Seq[Int]] =
      (1 to requests).map { _ =>
        val (peer, request) = cellRequest()
        gives(peer, request, if wrong.contains(peer) then RealSidecar.blob else RealSidecar.patterned)
        peer.id -> BlobCells.indices(request.mask)
      }.toMap

    def dropped(peer: Peer): Unit =
      peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer.id))
    def nobodyDropped(): Unit = peerManager.expectNoMessage(200.millis)

  it should "put a blob tx together from two peers with half of its data cells each" taggedAs UnitTest in
    (new PartHolders:
      announces(peer1, 0 until 32)
      later()
      etcPeerManager.expectNoMessage(1500.millis) // not enough yet
      announces(peer2, 32 until 64)
      val (source, id) = bodyRequest()
      serves(source, id, body())
      fetchCellsFrom(2) shouldBe Map(peer1.id -> (0 until 32), peer2.id -> (32 until 64))
      eventually(sidecars shouldBe Map(hash -> whole))
      nobodyDropped()
    )

  it should "recover a blob tx from any 64 of its cells" taggedAs UnitTest in
    (new PartHolders:
      announces(peer1, 10 until 40)
      announces(peer2, 80 until 128)
      later()
      val (source, id) = bodyRequest()
      serves(source, id, body())
      fetchCellsFrom(2) shouldBe Map(peer1.id -> (10 until 40), peer2.id -> (80 until 114))
      eventually(sidecars shouldBe Map(hash -> whole))
      nobodyDropped()
    )

  it should "leave a blob tx to a peer that has all its cells for a while, and not ask the others then" taggedAs UnitTest in
    (new PartHolders:
      announces(peer1, 0 until 40)
      announces(peer2, 30 until 64)
      etcPeerManager.expectNoMessage(1500.millis) // the clock stands still
      announces(peer3, 0 until 128)
      val (source, id) = bodyRequest()
      source shouldBe peer3
      later()
      serves(source, id, body())
      fetchCellsFrom(1) shouldBe Map(peer3.id -> (0 until 64))
      eventually(sidecars shouldBe Map(hash -> whole))
    )

  /** peer1's body, with cells of peer1 and peer2, where `wrong` lies; the wrong cells do not fit peer1's proofs. */
  private class Disputed(form: PartHolders => ByteString, wrong: PartHolders => Seq[Peer]) extends PartHolders:
    announces(peer1, 0 until 32)
    pooled shouldBe empty // read before the others' announcements
    announces(peer2, 32 until 64)
    now.addAndGet(2000)
    private val (first, firstId) = bodyRequest()
    // whichever is asked first: the other's turn comes with no answer from it
    if first == peer1 then serves(peer1, firstId, form(this))
    else
      serves(peer2, firstId, body(RealSidecar.cellProofs(RealSidecar.blob)))
      fail("peer1 announced first and is to be asked first")
    fetchCellsFrom(2, wrong(this)*)

  it should "drop nobody when one peer's cells do not fit another's proofs, but hold it to its own" taggedAs UnitTest in
    (new Disputed(_.body(), s => Seq(s.peer2)):
      nobodyDropped()
      // its own body is asked for, and its cells
      val (second, id) = bodyRequest()
      second shouldBe peer2
      serves(peer2, id, body())
      fetchCellsFrom(2, wrong = peer2)
      dropped(peer2)
      nobodyDropped()
      pooled shouldBe empty
    )

  it should "drop the peer whose cells were wrong once the blob tx is here from another" taggedAs UnitTest in
    (new Disputed(_.body(), s => Seq(s.peer2)):
      val (second, _) = bodyRequest() // left unanswered
      second shouldBe peer2
      announces(peer3, 0 until 128)
      now.addAndGet(6000)
      val (third, id) = bodyRequest()
      third shouldBe peer3
      serves(peer3, id, body())
      fetchCellsFrom(1).keySet shouldBe Set(peer3.id)
      eventually(sidecars shouldBe Map(hash -> whole))
      dropped(peer2)
      nobodyDropped()
    )

  // peer1 cannot have checked the proofs of cells it does not have
  it should "drop nobody when proofs are wrong for cells their sender does not have, and use another's body" taggedAs UnitTest in
    (new Disputed(
      s => s.body(s.proofs.patch(32, RealSidecar.cellProofs(RealSidecar.otherBlob).slice(32, 64), 32)),
      _ => Nil
    ):
      nobodyDropped()
      val (second, id) = bodyRequest()
      second shouldBe peer2
      serves(peer2, id, body())
      fetchCellsFrom(2)
      eventually(sidecars shouldBe Map(hash -> whole))
      nobodyDropped()
    )

  it should "drop the peer whose own cells do not fit its own proofs, though others gave cells too" taggedAs UnitTest in
    (new Disputed(_.body(), s => Seq(s.peer1)):
      dropped(peer1)
      nobodyDropped()
      pooled shouldBe empty
    )

  /** peer1 announces first; peer2 and peer3 have the data cells between them. */
  private class OneInTheWay(cells: Range, size: PartHolders => Int = _.body().length) extends PartHolders:
    announces(peer1, cells, size = size(this))
    announces(peer2, 0 until 32)
    announces(peer3, 32 until 64)

    /** The next body asked for is one of the two's, and the tx is put together from their cells. */
    def restPutsItTogether(cellRequests: Int = 2): Unit =
      val (source, id) = bodyRequest()
      Set(peer2, peer3) should contain(source)
      serves(source, id, body())
      fetchCellsFrom(cellRequests)
      eventually(sidecars shouldBe Map(hash -> whole))
      nobodyDropped()

  it should "put a blob tx together though a peer with all its data cells sent a bad proof" taggedAs UnitTest in
    (new OneInTheWay(0 until 127):
        val (first, id) = bodyRequest()
        first shouldBe peer1
        serves(peer1, id, body(proofs.updated(127, proofs.head)))
        fetchCellsFrom(1) shouldBe Map(peer1.id -> (0 until 64))
        restPutsItTogether(1) // its cells were right
    )

  it should "put a blob tx together though a peer that announced all of it does not answer" taggedAs UnitTest in
    (new OneInTheWay(0 until 128):
      bodyRequest()._1 shouldBe peer1
      pooled shouldBe empty
      now.addAndGet(6000)
      restPutsItTogether()
    )

  it should "put a blob tx together though a peer that announced all of it says it does not have it" taggedAs UnitTest in
    (new OneInTheWay(0 until 128):
      val (first, id) = bodyRequest()
      first shouldBe peer1
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(id, Nil), peer1.id)
      )
      restPutsItTogether()
    )

  it should "put a blob tx together though the peer asked for its body leaves" taggedAs UnitTest in
    (new OneInTheWay(0 until 128):
      bodyRequest()._1 shouldBe peer1
      pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerDisconnected(peer1.id))
      restPutsItTogether()
    )

  it should "ask peers for a blob tx again a while after they did not answer" taggedAs UnitTest in
    (new PartHolders:
      announces(peer2, 0 until 32)
      announces(peer3, 32 until 64)
      later()
      // neither answers
      Set(bodyRequest(), { pooled shouldBe empty; now.addAndGet(6000); bodyRequest() })
        .map(_._1) shouldBe Set(peer2, peer3)
      pooled shouldBe empty
      now.addAndGet(6000)
      etcPeerManager.expectNoMessage(1500.millis)
      now.addAndGet(60000)
      // they may be asked for something again once they are heard
      Seq(peer2, peer3).foreach { peer =>
        pendingTransactionsManager ! WrappedPeerEvent(
          PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(lastBodyRequest(peer), Nil), peer.id)
        )
      }
      val (source, id) = bodyRequest()
      serves(source, id, body())
      fetchCellsFrom(2)
      eventually(sidecars shouldBe Map(hash -> whole))
      nobodyDropped()
    )

  it should "put a blob tx together though one with a part of its cells sent no cell proofs" taggedAs UnitTest in
    (new OneInTheWay(0 until 1, s => withoutCellProofs(s.blob).length):
      later()
      val (first, id) = bodyRequest()
      first shouldBe peer1
      serves(peer1, id, withoutCellProofs(blob))
      restPutsItTogether()
    )

  private def withoutCellProofs(blob: SignedTransaction): ByteString =
    val proof = RealSidecar.blobProof(RealSidecar.patterned)
    RealSidecar.version0(blob, Nil, Seq(proof), RealSidecar.patternedCommitment)

  // verified on the pool's own thread, so that the verdicts are in when it answers
  it should "ask others for a blob tx when too many of its sender's bodies were of no use" taggedAs UnitTest in
    (new PartHolders(sidecarExecutor = Some(scala.concurrent.ExecutionContext.parasitic)):
      /** peer1 sends the body of `tx` with a proof that is wrong, of a cell it does not have. */
      private def misled(tx: SignedTransaction): ETHPackets.GetCells =
        val form = RealSidecar.version1(tx, Nil, proofs.updated(127, proofs.head), RealSidecar.patternedCommitment)
        announces(peer1, 0 until 127, tx.hash.value, form.length)
        etcPeerManager.expectMsgType[SendMessageCmd].message.underlyingMsg match
          case ETHPackets.GetPooledTransactions(id, _) =>
            pendingTransactionsManager ! WrappedPeerEvent(
              PeerEvent.MessageFromPeer(
                ETHPackets.PooledTransactions(id, Seq(tx), blobTxRawBytes = Map(tx.hash.value -> form)),
                peer1.id
              )
            )
          case other => fail(s"expected GetPooledTransactions, got $other")
        etcPeerManager.expectMsgType[SendMessageCmd].message.underlyingMsg match
          case request: ETHPackets.GetCells => request
          case other                        => fail(s"expected GetCells, got $other")

      private def settle(request: ETHPackets.GetCells): Unit =
        val gave = BlobCells.cellsOf(Seq(ByteString(RealSidecar.patterned)), request.mask)
        pendingTransactionsManager ! WrappedPeerEvent(
          PeerEvent.MessageFromPeer(
            ETHPackets.Cells(request.requestId, request.hashes, Seq(gave), request.mask),
            peer1.id
          )
        )
        // the cells, and then the verdict on them
        (pooled ++ pooled) shouldBe empty
        now.addAndGet(100) // a peer is asked for cells only so often in a second

      // begun before the others are judged, and judged after them
      private val last = misled(blob)
      (1 to CellDisputes.MaxPerSource).foreach(_ => settle(misled(realBlobTx(RealSidecar.patternedHash))))
      announces(peer2, 0 until 128)
      settle(last)
      private val (source, id) = bodyRequest()
      source shouldBe peer2
      // nor is peer1 asked for another
      private val another = realBlobTx(RealSidecar.patternedHash)
      announces(peer1, 0 until 127, another.hash.value)
      serves(peer2, id, body())
      private val (_, cells) = cellRequest()
      gives(peer2, cells)
      eventually(sidecars shouldBe Map(hash -> whole))
      nobodyDropped()
    )

  // ---- blob txs held in part (EIP-8070, the sampler role) --------------------------------------------------------------

  /** `blob` is pooled with cells 3 and 70 only, of which peers are told of 3. */
  private class HeldInPart extends PartHolders:
    val held: BlobHolding.Sampled =
      val cells = Seq(3, 70)
      BlobHolding.Sampled(
        body(),
        1,
        BlobCells.byIndex(BlobCells.cellsOf(Seq(ByteString(RealSidecar.patterned)), BlobCells.maskOf(cells)), cells, 1),
        scala.collection.immutable.BitSet(3)
      )
    val sender: Address = SignedTransaction.getSender(blob)(using chainConfig).get

    def poolIt(): Unit =
      pendingTransactionsManager ! AddSampledTransaction(SignedTransactionWithSender(blob, sender), held)
      pooled shouldBe Seq(hash)

    def response: PendingTransactionsResponse = pool(this, pendingTransactionsManager)

    /** The announcements sent, by peer. */
    def announcements(count: Int): Set[(PeerId, Any)] =
      (1 to count).map { _ =>
        val sent = etcPeerManager.expectMsgType[SendMessageCmd]
        (sent.peerId, sent.message.underlyingMsg)
      }.toSet

    def told(tx: SignedTransaction, size: Int, mask: ByteString): ETHPackets.NewPooledTransactionHashes72 =
      ETHPackets.NewPooledTransactionHashes72(Seq(Transaction.Type03), Seq(BigInt(size)), Seq(tx.hash.value), mask)

  it should "hold a blob tx in part, apart from those it holds whole" taggedAs UnitTest in
    (new HeldInPart:
      poolIt()
      response.blobTxNetworkBytes shouldBe empty
      response.sampled shouldBe Set(hash)
      private val cells =
        pendingTransactionsManager.ask[BlobSidecarsResponse](ref => GetBlobSidecarsReq(Seq(hash), ref)).futureValue
      cells shouldBe BlobSidecarsResponse(Map.empty, Map(hash -> held))
      pendingTransactionsManager ! RemoveTransactions(Seq(blob))
      response shouldBe PendingTransactionsResponse(Nil)
    )

  it should "announce one held in part to eth/72 peers only, with the cells it keeps" taggedAs UnitTest in
    (new HeldInPart:
      handshake(pendingTransactionsManager, peer3, com.chipprbots.ethereum.network.p2p.messages.Capability.ETH71)
      poolIt()
      announcements(2) shouldBe Set(peer1.id, peer2.id).map(_ -> told(blob, body().length, cellMask(3 to 3)))
      etcPeerManager.expectNoMessage(200.millis)
      // held whole, it is news to the other
      pendingTransactionsManager ! AddOrOverrideTransaction(blob, Some(whole))
      sidecars shouldBe Map(hash -> whole)
      response.sampled shouldBe empty
    )

  it should "announce those held whole and in part in messages of their own" taggedAs UnitTest in
    (new HeldInPart:
      poolIt()
      announcements(3)
      private val other = realBlobTx(RealSidecar.patternedHash)
      private val form =
        RealSidecar.version1(other, Seq(RealSidecar.patterned), proofs, RealSidecar.patternedCommitment)
      pendingTransactionsManager ! AddOrOverrideTransaction(other, Some(form))
      announcements(3)
      private val late = Peer(PeerId("late"), peer1.remoteAddress, peer1.ref, incomingConnection = false)
      handshake(pendingTransactionsManager, late, com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
      announcements(2) shouldBe Set(
        late.id -> told(blob, body().length, cellMask(3 to 3)),
        late.id -> told(other, BlobCells.stripBlobs(form).toOption.get.length, BlobCells.AllMask)
      )
    )

  it should "serve the body of one held in part to eth/72 peers, and leave it out for others" taggedAs UnitTest in
    (new HeldInPart:
      handshake(pendingTransactionsManager, peer3, com.chipprbots.ethereum.network.p2p.messages.Capability.ETH71)
      poolIt()
      announcements(2)
      pendingTransactionsManager ! ServePooledTransactions(7, Seq(hash), peer1.id)
      pendingTransactionsManager ! ServePooledTransactions(8, Seq(hash), peer3.id)
      announcements(2) shouldBe Set(
        peer1.id -> ETHPackets.PooledTransactions(7, Seq(blob), blobTxRawBytes = Map(hash -> body())),
        peer3.id -> ETHPackets.PooledTransactions(8, Nil)
      )
    )

  // ---- some cells only, where others have the rest (EIP-8070, the sampler role) -------------------------------------

  /** A consensus client that keeps cells 3, 70 and 90, and a pool that takes no more where that is enough. */
  private class SampleHolders extends PartHolders:
    override def blobFullFetchPercent: Int = 0
    val kept: Seq[Int] = Seq(3, 70, 90)
    pendingTransactionsManager ! BlobCustody(BlobCells.maskOf(kept))

    /** `count` peers with every cell, the first of which gives the body when asked. */
    def startWith(count: Int, proofs: Seq[Array[Byte]] = proofs): Peer =
      Seq(peer1, peer2, peer3).take(count).foreach(announces(_, 0 until 128))
      val (source, id) = bodyRequest()
      serves(source, id, body(proofs))
      source

    /** Who is asked for a sample next, which is held to be one. */
    def sampleRequest(): (Peer, ETHPackets.GetCells) =
      val (peer, request) = cellRequest()
      val asked = BlobCells.indices(request.mask)
      asked should have size 4
      asked should contain allElementsOf kept
      (peer, request)
    def inPart: Set[ByteString] = pool(this, pendingTransactionsManager).sampled

  it should "take the cells its consensus client keeps, and one more, of a peer that has them all" taggedAs UnitTest in
    (new SampleHolders:
      startWith(2)
      val (peer, request) = sampleRequest()
      gives(peer, request)
      eventually(inPart shouldBe Set(hash))
      sidecars shouldBe empty
      // told without the cell more
      etcPeerManager.expectMsgType[SendMessageCmd].message.underlyingMsg shouldBe
        ETHPackets.NewPooledTransactionHashes72(
          Seq(Transaction.Type03),
          Seq(BigInt(body().length)),
          Seq(hash),
          BlobCells.maskOf(kept)
        )
      nobodyDropped()
    )

  it should "take a blob tx whole that only one peer has every cell of, after a while" taggedAs UnitTest in
    (new SampleHolders:
      val source: Peer = startWith(1)
      etcPeerManager.expectNoMessage(1500.millis)
      later()
      val (peer, request) = cellRequest()
      peer shouldBe source
      request.mask shouldBe BlobCells.DataMask
      gives(peer, request)
      eventually(sidecars shouldBe Map(hash -> whole))
      inPart shouldBe empty
    )

  it should "ask for a sample as soon as a second peer has every cell" taggedAs UnitTest in
    (new SampleHolders:
      startWith(1)
      etcPeerManager.expectNoMessage(200.millis)
      announces(peer2, 0 until 128)
      sampleRequest()
    )

  it should "ask another peer for a sample where one does not give all of it" taggedAs UnitTest in
    (new SampleHolders:
      startWith(3)
      val (peer, request) = sampleRequest()
      gives(peer, request.copy(mask = BlobCells.maskOf(BlobCells.indices(request.mask).tail)))
      val (next, again) = sampleRequest()
      next should not be peer
      gives(next, again)
      eventually(inPart shouldBe Set(hash))
      nobodyDropped()
    )

  it should "take a sample given late, once the peer asked after it does not answer either" taggedAs UnitTest in
    (new SampleHolders:
      startWith(3)
      val (peer, request) = sampleRequest()
      now.addAndGet(txPoolConfig.announcementFetchTimeout.toMillis)
      sampleRequest()
      gives(peer, request)
      pooled shouldBe empty
      now.addAndGet(txPoolConfig.announcementFetchTimeout.toMillis)
      eventually(inPart shouldBe Set(hash))
    )

  /** One that holds `blob` in part, with every peer told of it but the one that gave the body. */
  private class HoldsSample extends SampleHolders:
    private val source: Peer = startWith(2)
    locally {
      val (peer, request) = sampleRequest()
      gives(peer, request)
    }
    told(kept) shouldBe allBut(source)
    def allBut(peer: Peer): Set[PeerId] = Set(peer1.id, peer2.id, peer3.id) - peer.id

    /** Who is told of the tx next, as one whose `cells` are here. */
    def told(cells: Seq[Int]): Set[PeerId] =
      (1 to 2).map { _ =>
        val sent = etcPeerManager.expectMsgType[SendMessageCmd]
        sent.message.underlyingMsg shouldBe ETHPackets.NewPooledTransactionHashes72(
          Seq(Transaction.Type03),
          Seq(BigInt(body().length)),
          Seq(hash),
          BlobCells.maskOf(cells)
        )
        sent.peerId
      }.toSet
    def nothingAsked(): Unit = etcPeerManager.expectNoMessage(1500.millis)

  it should "make a blob tx held in part whole once this node builds blocks, and tell its peers" taggedAs UnitTest in
    (new HoldsSample:
      pendingTransactionsManager ! BuildsBlocks
      val (source, id) = bodyRequest()
      serves(source, id, body())
      val (peer, request) = cellRequest()
      request.mask shouldBe BlobCells.DataMask
      gives(peer, request)
      eventually(sidecars shouldBe Map(hash -> whole))
      inPart shouldBe empty
      told(0 until 128) shouldBe allBut(source)
      nothingAsked()
    )

  it should "fetch the cells its consensus client has come to keep, and tell its peers" taggedAs UnitTest in
    (new HoldsSample:
      val more: Seq[Int] = Seq(3, 5, 70, 90)
      pendingTransactionsManager ! BlobCustody(BlobCells.maskOf(more))
      val (source, id) = bodyRequest()
      serves(source, id, body())
      val (peer, request) = cellRequest()
      BlobCells.indices(request.mask) should ((contain allElementsOf more).and(have) size 5)
      gives(peer, request)
      told(more) shouldBe allBut(source)
      inPart shouldBe Set(hash)
      nothingAsked()
    )

  it should "ask for no more of a blob tx where its consensus client keeps fewer cells" taggedAs UnitTest in
    (new HoldsSample:
      Seq(BlobCells.maskOf(Seq(3)), BlobCells.NoMask).foreach(pendingTransactionsManager ! BlobCustody(_))
      nothingAsked()
      inPart shouldBe Set(hash)
    )

  it should "ask again for the rest of a blob tx held in part that nobody gave" taggedAs UnitTest in
    (new HoldsSample:
      pendingTransactionsManager ! BuildsBlocks
      for _ <- 1 to 2 do
        val (peer, id) = bodyRequest()
        pendingTransactionsManager ! WrappedPeerEvent(
          PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(id, Nil), peer.id)
        )
      nothingAsked()
      now.addAndGet(60000)
      bodyRequest()
      inPart shouldBe Set(hash)
    )

  it should "ask any peer for the rest of a blob tx whose holders are gone" taggedAs UnitTest in
    (new HoldsSample:
      Seq(peer1, peer2).foreach(p => pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerDisconnected(p.id)))
      pendingTransactionsManager ! BuildsBlocks
      val (peer, id) = bodyRequest()
      peer shouldBe peer3
      serves(peer, id, body())
      val (_, request) = cellRequest()
      gives(peer, request)
      eventually(sidecars shouldBe Map(hash -> whole))
      nobodyDropped()
    )

  it should "ask first for more of those it was longest not asked of" taggedAs UnitTest in {
    val wanted = (1 to 20).map(i => ByteString(i))
    def due(asked: Map[ByteString, Long], now: Long) = PendingTransactionsManager.moreDue(wanted.iterator, asked, now)
    due(Map.empty, 0) shouldBe wanted.take(8)
    due(wanted.take(8).map(_ -> 0L).toMap, 60000) shouldBe wanted.slice(8, 16)
    due(wanted.map(w => w -> (100L - w.head)).toMap, 60095) shouldBe wanted.drop(4).reverse.take(8)
    due(wanted.map(_ -> 1L).toMap, 60000) shouldBe empty
  }

  it should "fetch every blob tx whole once this node builds blocks" taggedAs UnitTest in
    (new SampleHolders:
      pendingTransactionsManager ! BuildsBlocks
      startWith(2)
      cellRequest()._2.mask shouldBe BlobCells.DataMask
    )

  it should "take a blob tx whole where a sample does not fit the proofs, and drop only who gave both" taggedAs UnitTest in
    (new SampleHolders:
      val source: Peer = startWith(2)
      val (peer, request) = sampleRequest()
      gives(peer, request, RealSidecar.blob)
      if peer == source then dropped(peer)
      val (next, id) = bodyRequest()
      serves(next, id, body())
      // whole now, or as a sample no more
      if peer != source then
        val (_, whole) = cellRequest()
        whole.mask shouldBe BlobCells.DataMask
        nobodyDropped()
      else later()
    )

  it should "fetch blob txs whole where the consensus client keeps no cells, or half of them" taggedAs UnitTest in {
    Seq(BlobCells.NoMask, BlobCells.DataMask, BlobCells.AllMask).foreach { custody =>
      new SampleHolders:
        pendingTransactionsManager ! BlobCustody(custody)
        startWith(2)
        withClue(BlobCells.indices(custody).size)(cellRequest()._2.mask shouldBe BlobCells.DataMask)
    }
  }

  it should "fetch every blob tx whole unless told otherwise" taggedAs UnitTest in
    (new SampleHolders:
      override def blobFullFetchPercent: Int = 100
      startWith(2)
      cellRequest()._2.mask shouldBe BlobCells.DataMask
    )

  // ---- what is counted of blobs (B-1319) ------------------------------------------------------------------------------

  it should "count what peers sent of a blob tx held in part, and of the rest of it" taggedAs UnitTest in
    (new HoldsSample:
      import BlobMetrics.*
      private val taken = blobMetrics.snapshot
      taken.received(Form.Sample) shouldBe 4L * BlobCells.CellSize
      taken.received(Form.Cells) shouldBe 0
      taken.taken shouldBe Map(Holding.Full -> 0L, Holding.Sampled -> 1L)
      taken.completed shouldBe 0
      taken.transactions(Held.Pooled) shouldBe 1

      pendingTransactionsManager ! BuildsBlocks
      private val (source, id) = bodyRequest()
      serves(source, id, body())
      private val (peer, request) = cellRequest()
      gives(peer, request)
      eventually(sidecars shouldBe Map(hash -> whole))
      // the same tx: completed, not taken again
      private val made = blobMetrics.snapshot
      made.received(Form.Sample) shouldBe 4L * BlobCells.CellSize
      made.received(Form.Cells) shouldBe 64L * BlobCells.CellSize
      made.taken shouldBe taken.taken
      made.completed shouldBe 1
      made.transactions(Held.Pooled) shouldBe 1
      made.bytes(Held.Pooled) shouldBe whole.length
      pendingTransactionsManager ! RemoveTransactions(Seq(blob))
      pooled shouldBe empty
      blobMetrics.snapshot.bytes(Held.Pooled) shouldBe 0
      blobMetrics.snapshot.transactions(Held.Pooled) shouldBe 0
    )

  it should "count a blob tx's bytes each time a peer sends them, and the tx once" taggedAs UnitTest in
    (new BlobDeliverySetup(headTimestamp = 100L):
      import BlobMetrics.*
      val blob: SignedTransaction = realBlobTx()
      val form: ByteString =
        RealSidecar.version0(blob, Seq(RealSidecar.blob), Seq(RealSidecar.blobProof(RealSidecar.blob)))
      val other: SignedTransaction = newStx().tx
      def send(peer: Peer): Unit =
        pendingTransactionsManager ! WrappedPeerEvent(
          PeerEvent.MessageFromPeer(
            ETHPackets.PooledTransactions(
              BigInt(1),
              Seq(other, blob),
              blobTxRawBytes = Map(blob.hash.value -> form),
              originalSizes = Seq(100, form.length)
            ),
            peer.id
          )
        )
      connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH69)
      send(peer1)
      eventually(pooled should contain(blob.hash.value))
      send(peer1)
      eventually(blobMetrics.snapshot.received(Form.Whole) shouldBe 2L * form.length)
      blobMetrics.snapshot.received(Form.Body) shouldBe 0
      blobMetrics.snapshot.taken shouldBe Map(Holding.Full -> 1L, Holding.Sampled -> 0L)
      // the same message of an eth/72 peer brings no blobs
      connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72, peer2)
      send(peer2)
      eventually(blobMetrics.snapshot.received(Form.Body) shouldBe form.length)
      blobMetrics.snapshot.received(Form.Whole) shouldBe 2L * form.length
    )

  it should "count a peer disconnected over cells once, by its client, and cells nobody asked for" taggedAs UnitTest in
    (new CellSetup(headTimestamp = 200L):
      import com.chipprbots.ethereum.network.NetworkPeerManagerActor.{PeerInfo, RemoteStatus}
      val status: RemoteStatus = RemoteStatus(
        com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72,
        1L,
        com.chipprbots.ethereum.domain.ChainWeight.totalDifficultyOnly(0),
        ByteString(new Array[Byte](32)),
        ByteString(new Array[Byte](32))
      ).copy(remoteClientId = "Nethermind/v2.0.0/linux-x64")
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.PeerHandshakeSuccessful(peer1, PeerInfo(status, forkAccepted = true))
      )
      val badMask: WrappedPeerEvent = WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.NewPooledTransactionHashes72(Nil, Nil, Nil, ByteString(1, 2)),
          peer1.id
        )
      )
      pendingTransactionsManager ! badMask
      pendingTransactionsManager ! badMask
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets
            .Cells(9, Seq(ByteString("none")), Seq(Seq(ByteString(new Array[Byte](2048)))), BlobCells.DataMask),
          peer1.id
        )
      )
      pooled shouldBe empty
      blobMetrics.snapshot.dropped shouldBe Map((BlobMetrics.Over.Cells, "nethermind") -> 1L)
      blobMetrics.snapshot.received(BlobMetrics.Form.Cells) shouldBe 2048
    )

  it should "count the blob txs pushed out for room, and not those submitted here as taken" taggedAs UnitTest in new TestSetup:
    val ptm: ActorRef[Command] = spawnPtm(config = poolConfig(sidecarBudget = 300000L))
    val keyPair3: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
    Seq(keyPair1, keyPair2, keyPair3).zipWithIndex.foreach { (key, i) =>
      ptm ! AddOrOverrideTransaction(blobStx(key, tip = 10 + i), Some(networkForm(131330)))
    }
    pool(this, ptm).pendingTransactions should have size 2
    private val counted = blobMetrics.snapshot
    counted.evicted shouldBe 1
    counted.evictedBytes shouldBe 131330
    counted.transactions(BlobMetrics.Held.Pooled) shouldBe 2
    counted.bytes(BlobMetrics.Held.Pooled) shouldBe 2L * 131330
    counted.taken.values.sum shouldBe 0
    ptm ! ClearPendingTransactions
    pool(this, ptm).pendingTransactions shouldBe empty
    blobMetrics.snapshot.bytes(BlobMetrics.Held.Pooled) shouldBe 0
    blobMetrics.snapshot.transactions(BlobMetrics.Held.Pooled) shouldBe 0

  it should "count the blobs kept of an included tx apart from those pooled" taggedAs UnitTest in new ReorgSetup:
    import BlobMetrics.Held
    val all: Long = forms.values.map(_.length.toLong).sum
    val first: Long = forms(txs.head.hash.value).length.toLong
    blobMetrics.snapshot.bytes shouldBe Map(Held.Pooled -> all, Held.Included -> 0L)
    reset(Seq(txs.take(1)))
    blobMetrics.snapshot.bytes shouldBe Map(Held.Pooled -> (all - first), Held.Included -> first)
    blobMetrics.snapshot.transactions shouldBe Map(Held.Pooled -> (txs.size - 1L), Held.Included -> 1L)
    val before: Map[BlobMetrics.Holding, Long] = blobMetrics.snapshot.taken
    reset(Nil, back = txs.take(1))
    blobMetrics.snapshot.bytes shouldBe Map(Held.Pooled -> all, Held.Included -> 0L)
    // it came back off the chain, not from a peer
    blobMetrics.snapshot.taken shouldBe before

  it should "drop the peer that answers a GetCells with a hash twice" taggedAs (UnitTest) in new CellSetup(
    headTimestamp = 200L
  ):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val blob: SignedTransaction = realBlobTx()
    deliver(
      Seq(blob),
      Map(blob.hash.value -> RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob)))
    )
    val request: ETHPackets.GetCells = expectGetCells()
    val cells: Seq[ByteString] = BlobCells.cellsOf(Seq(ByteString(RealSidecar.blob)), request.mask)
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.Cells(request.requestId, Seq(blob.hash.value, blob.hash.value), Seq(cells, cells), request.mask),
        peer1.id
      )
    )
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    pooled shouldBe empty

  for (flooded, partial) <- Seq((false, false), (true, false), (false, true)) do
    it should s"fetch a blob tx from another provider when the one asked for its cells has ${
        if partial then "only some" else "none"
      }${if flooded then ", though a third peer announced thousands of hashes it does not hold" else ""}" taggedAs (
      UnitTest
    ) in new CellSetup(headTimestamp = 200L):
      val eth72 = com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72
      connect(eth72)
      handshake(pendingTransactionsManager, peer2, eth72)
      val blob: SignedTransaction = realBlobTx()
      val form: ByteString = RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob))
      announceFrom(pendingTransactionsManager, peer1, blob.hash.value, form.length)
      announceFrom(pendingTransactionsManager, peer2, blob.hash.value, form.length)
      if flooded then
        // announcements that do not stay: each of peer3's hashes is a provider entry of its own, and must not push peer1's
        // and peer2's out
        handshake(pendingTransactionsManager, peer3, eth72)
        pendingTransactionsManager ! WrappedPeerEvent(
          PeerEvent.MessageFromPeer(
            ETHPackets.NewPooledTransactionHashes72(
              Seq.fill(5000)(Transaction.Type03),
              Seq.fill(5000)(BigInt(100)),
              (0 until 5000).map(i => ByteString(java.nio.ByteBuffer.allocate(32).putInt(i).array())),
              BlobCells.AllMask
            ),
            peer3.id
          )
        )
      // peer3's own requests are not what this test reads
      def nextSent(): SendMessageCmd =
        Iterator.continually(etcPeerManager.expectMsgType[SendMessageCmd]).dropWhile(_.peerId == peer3.id).next()

      def expectPooledRequest(peer: Peer): BigInt =
        val sent = nextSent()
        sent.peerId shouldBe peer.id
        sent.message.underlyingMsg match
          case ETHPackets.GetPooledTransactions(id, hashes) =>
            hashes shouldBe Seq(blob.hash.value)
            id
          case other => fail(s"expected GetPooledTransactions, got $other")
      def deliverFrom(peer: Peer, id: BigInt): Unit =
        pendingTransactionsManager ! WrappedPeerEvent(
          PeerEvent.MessageFromPeer(
            ETHPackets.PooledTransactions(id, Seq(blob), blobTxRawBytes = Map(blob.hash.value -> form)),
            peer.id
          )
        )

      // peer1 is asked for the tx, serves it, and has no cells
      deliverFrom(peer1, expectPooledRequest(peer1))
      val request: ETHPackets.GetCells = nextSent().message.underlyingMsg match
        case r: ETHPackets.GetCells => r
        case other                  => fail(s"expected GetCells, got $other")
      if partial then
        answerCells(request, blob.hash.value, RealSidecar.blob, withBit(request.mask, cell = 0, set = false))
      else
        pendingTransactionsManager ! WrappedPeerEvent(
          PeerEvent.MessageFromPeer(ETHPackets.Cells(request.requestId, Nil, Nil, request.mask), peer1.id)
        )
      // so peer2, which announced it too, is asked for it afresh, and for its cells
      deliverFrom(peer2, expectPooledRequest(peer2))
      val second: SendMessageCmd = etcPeerManager.expectMsgType[SendMessageCmd]
      second.peerId shouldBe peer2.id
      val secondRequest: ETHPackets.GetCells = second.message.underlyingMsg match
        case r: ETHPackets.GetCells => r
        case other                  => fail(s"expected GetCells, got $other")
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.Cells(
            secondRequest.requestId,
            Seq(blob.hash.value),
            Seq(BlobCells.cellsOf(Seq(ByteString(RealSidecar.blob)), secondRequest.mask)),
            secondRequest.mask
          ),
          peer2.id
        )
      )
      eventually(pooled shouldBe Seq(blob.hash.value))
      peerManager.expectNoMessage(200.millis)

  // ---- blob proofs, verified beside the pool (B-1281) --------------------------------------------------------------

  /** A pool whose verifier does nothing until the spec says so. */
  class HeldVerifierSetup(
      headTimestamp: Long = 200L,
      state: Map[Address, com.chipprbots.ethereum.domain.Account] = Map.empty,
      val worker: HeldWorker = new HeldWorker
  ) extends BlobDeliverySetup(headTimestamp, state, sidecarExecutor = Some(worker)):
    lazy val goodProofs: Seq[Array[Byte]] = RealSidecar.cellProofs(RealSidecar.blob)
    lazy val badProofs: Seq[Array[Byte]] = RealSidecar.cellProofs(RealSidecar.otherBlob)

    def good(blob: SignedTransaction): Map[ByteString, ByteString] =
      Map(blob.hash.value -> RealSidecar.version1(blob, Seq(RealSidecar.blob), goodProofs))

    def bad(blob: SignedTransaction): Map[ByteString, ByteString] =
      Map(blob.hash.value -> RealSidecar.version1(blob, Seq(RealSidecar.blob), badProofs))

    /** `peer`'s answer to the last GetPooledTransactions [[expectFetch]] saw. */
    def answerFetch(peer: Peer, txs: Seq[SignedTransaction], forms: Map[ByteString, ByteString]): Unit =
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(lastFetch.get, txs, blobTxRawBytes = forms), peer.id)
      )

    private val lastFetch = new java.util.concurrent.atomic.AtomicReference[BigInt](BigInt(1))

    def connected(peer: Peer): Unit =
      import com.chipprbots.ethereum.network.NetworkPeerManagerActor.{PeerInfo, RemoteStatus}
      val status = RemoteStatus(
        com.chipprbots.ethereum.network.p2p.messages.Capability.ETH69,
        1L,
        com.chipprbots.ethereum.domain.ChainWeight.totalDifficultyOnly(0),
        ByteString(new Array[Byte](32)),
        ByteString(new Array[Byte](32))
      )
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.PeerHandshakeSuccessful(peer, PeerInfo(status, forkAccepted = true))
      )

    def announce(peer: Peer, forms: Map[ByteString, ByteString]): Unit =
      val (hashes, bytes) = forms.toSeq.unzip
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          NewPooledTransactionHashes(hashes.map(_ => Transaction.Type03), bytes.map(b => BigInt(b.length)), hashes),
          peer.id
        )
      )

    /** The next GetPooledTransactions sent, to whom and for what. */
    def expectFetch(): (PeerId, Seq[ByteString]) =
      etcPeerManager.fishForSpecificMessage() {
        case SendMessageCmd(message, peerId) if message.underlyingMsg.isInstanceOf[ETHPackets.GetPooledTransactions] =>
          val request = message.underlyingMsg.asInstanceOf[ETHPackets.GetPooledTransactions]
          lastFetch.set(request.requestId)
          (peerId, request.txHashes)
      }

  it should "answer requests and admit other txs while a blob tx's proofs are being verified" taggedAs UnitTest in
    (new HeldVerifierSetup():
      val blob: SignedTransaction = realBlobTx()
      val transfer: SignedTransaction = selfTransfer(21000)
      deliver(Seq(blob), good(blob))
      eventually(worker.waiting shouldBe 1)
      deliver(Seq(transfer), Map.empty)
      pooled shouldBe Seq(transfer.hash.value)

      worker.run()
      eventually(pooled should contain theSameElementsAs Seq(transfer.hash.value, blob.hash.value))
      peerManager.expectNoMessage(200.millis)
    )

  it should "verify no proofs of a blob tx its sender cannot pay for, or whose nonce is used" taggedAs UnitTest in {
    val poor = crypto.generateKeyPair(new java.security.SecureRandom)
    val past = crypto.generateKeyPair(new java.security.SecureRandom)
    val able = crypto.generateKeyPair(new java.security.SecureRandom)
    def account(nonce: Int, balance: BigInt) =
      com.chipprbots.ethereum.domain.Account(
        nonce = com.chipprbots.ethereum.domain.UInt256(nonce),
        balance = com.chipprbots.ethereum.domain.UInt256(balance)
      )
    val rich = BigInt(10).pow(24)
    val _ = new HeldVerifierSetup(state =
      Map(
        Address(poor) -> account(0, BigInt(1)),
        Address(past) -> account(1, rich),
        Address(able) -> account(0, rich)
      )
    ):
      val txs: Seq[SignedTransaction] = Seq(poor, past, able).map(k => realBlobTx(keyPair = k))
      deliver(txs, txs.map(good).reduce(_ ++ _))
      // the one of the able sender, and only it
      eventually(worker.waiting shouldBe 1)
      worker.run()
      eventually(pooled shouldBe Seq(txs(2).hash.value))
      worker.waiting shouldBe 0
      sidecarChecks.get shouldBe 1
      peerManager.expectNoMessage(200.millis)
  }

  it should "judge a verified blob tx by the head of the moment it is admitted" taggedAs UnitTest in
    (new HeldVerifierSetup(headTimestamp = 150L):
      val blob: SignedTransaction = realBlobTx()
      deliver(
        Seq(blob),
        Map(
          blob.hash.value -> RealSidecar
            .version0(blob, Seq(RealSidecar.blob), Seq(RealSidecar.blobProof(RealSidecar.blob)))
        )
      )
      eventually(worker.waiting shouldBe 1)
      // Osaka, which takes version-1 sidecars only
      headNow.set(200L)
      worker.run()
      eventually(sidecarChecks.get shouldBe 1)
      peerManager.expectNoMessage(300.millis)
      pooled shouldBe empty
    )

  it should "hold a verified blob tx to the price bump over one pooled at its nonce meanwhile" taggedAs UnitTest in {
    val sender = crypto.generateKeyPair(new java.security.SecureRandom)
    val funded = com.chipprbots.ethereum.domain.Account(
      nonce = com.chipprbots.ethereum.domain.UInt256.Zero,
      balance = com.chipprbots.ethereum.domain.UInt256(BigInt(10).pow(24))
    )
    val _ = new HeldVerifierSetup(state = Map(Address(sender) -> funded)):
      val cheap: SignedTransaction = realBlobTx(keyPair = sender)
      val dear: SignedTransaction = realBlobTx(keyPair = sender, fees = 4)
      deliver(Seq(cheap), good(cheap))
      eventually(worker.waiting shouldBe 1)
      pendingTransactionsManager ! AddOrOverrideTransaction(dear)
      worker.run()
      eventually(sidecarChecks.get shouldBe 1)
      peerManager.expectNoMessage(300.millis)
      pooled shouldBe Seq(dear.hash.value)
  }

  it should "admit a verified blob tx whose peer has left" taggedAs UnitTest in
    (new HeldVerifierSetup():
      val blob: SignedTransaction = realBlobTx()
      connected(peer1)
      deliver(Seq(blob), good(blob))
      eventually(worker.waiting shouldBe 1)
      pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerDisconnected(peer1.id))
      worker.run()
      eventually(pooled shouldBe Seq(blob.hash.value))
    )

  it should "admit nothing, and keep the peer, when the node cannot verify the proofs" taggedAs UnitTest in
    (new HeldVerifierSetup():
      override def sidecarVerdict(
          tx: Transaction,
          sidecar: Option[BlobSidecar],
          at: com.chipprbots.ethereum.domain.Timestamp
      ): Option[TxAdmission.Rejection] =
        if sidecarChecks.get == 1 then Some(TxAdmission.Rejection.KzgUnavailable("no library"))
        else throw new IllegalStateException("broken")
      val blobs: Seq[SignedTransaction] = Seq(realBlobTx(), realBlobTx())
      deliver(blobs, blobs.map(good).reduce(_ ++ _))
      eventually(worker.waiting shouldBe 2)
      worker.run()
      worker.run()
      peerManager.expectNoMessage(300.millis)
      sidecarChecks.get shouldBe 2
      pooled shouldBe empty
    )

  it should "ask another announcer for a blob tx whose copy had bad proofs, and not before" taggedAs UnitTest in
    (new HeldVerifierSetup():
      val blob: SignedTransaction = realBlobTx()
      Seq(peer1, peer2).foreach(connected)
      announce(peer1, good(blob))
      expectFetch() shouldBe ((peer1.id, Seq(blob.hash.value)))
      answerFetch(peer1, Seq(blob), bad(blob))
      eventually(worker.waiting shouldBe 1)
      // announced while its proofs are being verified: not fetched twice
      announce(peer2, good(blob))
      etcPeerManager.expectNoMessage(300.millis)

      worker.run()
      peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
      expectFetch() shouldBe ((peer2.id, Seq(blob.hash.value)))
      answerFetch(peer2, Seq(blob), good(blob))
      eventually(worker.waiting shouldBe 1)
      worker.run()
      eventually(pooled shouldBe Seq(blob.hash.value))
      peerManager.expectNoMessage(200.millis)
    )

  /** A verifier that is held, and passes everything: for the specs of the queue. */
  class HeldQueueSetup extends HeldVerifierSetup():
    override def sidecarVerdict(
        tx: Transaction,
        sidecar: Option[BlobSidecar],
        at: com.chipprbots.ethereum.domain.Timestamp
    ): Option[TxAdmission.Rejection] = None

    /** Run whatever is started until `done`. */
    def runUntil(done: => Boolean): Unit = eventually {
      while worker.waiting > 0 do worker.run()
      done shouldBe true
    }

  it should "ask a peer for no more blob txs than there is room to verify, and for the rest once there is" taggedAs UnitTest in
    (new HeldQueueSetup():
      val blobs: Seq[SignedTransaction] = Seq.fill(SidecarVerifier.MaxBlobsPerPeer + 6)(realBlobTx())
      val form: Map[ByteString, Map[ByteString, ByteString]] = blobs.map(b => b.hash.value -> good(b)).toMap
      val byHash: Map[ByteString, SignedTransaction] = blobs.map(b => b.hash.value -> b).toMap
      connected(peer1)
      announce(peer1, form.values.reduce(_ ++ _))
      var fetched: Seq[ByteString] = Nil
      def answerNext(): Unit =
        val (_, hashes) = expectFetch()
        fetched ++= hashes
        answerFetch(peer1, hashes.map(byHash), hashes.map(form).reduce(_ ++ _))
      // a blob tx is larger than the bytes one request asks for: one at a time
      (1 to SidecarVerifier.MaxBlobsPerPeer).foreach(_ => answerNext())
      eventually(worker.waiting shouldBe txPoolConfig.blobVerifyThreads)
      etcPeerManager.expectNoMessage(300.millis)
      // the pool is not held up by it
      pooled shouldBe empty

      worker.run()
      while fetched.size < blobs.size do
        answerNext()
        while worker.waiting > 0 do worker.run()
      runUntil(pooled.size == blobs.size)
      // each fetched once
      fetched.distinct.size shouldBe fetched.size
      peerManager.expectNoMessage(200.millis)
    )

  it should "ask a peer for its blob tx whatever others were asked for and do not deliver" taggedAs UnitTest in
    (new HeldQueueSetup():
      Seq(peer1, peer2, peer3).foreach(connected)
      Seq(peer1, peer2).foreach { peer =>
        val hashes =
          Seq.fill(SidecarVerifier.MaxBlobs)(ByteString(crypto.kec256(java.util.UUID.randomUUID.toString.getBytes)))
        pendingTransactionsManager ! WrappedPeerEvent(
          PeerEvent.MessageFromPeer(
            ETHPackets.NewPooledTransactionHashes(
              hashes.map(_ => Transaction.Type03),
              hashes.map(_ => BigInt(1)),
              hashes
            ),
            peer.id
          )
        )
        val (asked, _) = expectFetch()
        asked shouldBe peer.id
      }
      val blob: SignedTransaction = realBlobTx()
      announce(peer3, good(blob))
      expectFetch() shouldBe ((peer3.id, Seq(blob.hash.value)))
      answerFetch(peer3, Seq(blob), good(blob))
      runUntil(pooled == Seq(blob.hash.value))
    )

  it should "give each peer with blob txs waiting for room its turn" taggedAs UnitTest in
    (new HeldQueueSetup():
      val peers: Seq[Peer] = Seq(peer1, peer2, peer3)
      peers.foreach(connected)
      val blobs: Map[PeerId, Seq[SignedTransaction]] =
        peers.map(p => p.id -> Seq.fill(SidecarVerifier.MaxBlobsPerPeer + 2)(realBlobTx())).toMap
      val txs: Map[ByteString, SignedTransaction] = blobs.values.flatten.map(b => b.hash.value -> b).toMap
      val forms: Map[PeerId, Map[ByteString, ByteString]] = blobs.view.mapValues(_.map(good).reduce(_ ++ _)).toMap
      var servedTo: Map[PeerId, Int] = Map.empty.withDefaultValue(0)

      /** Answer what is asked for until nothing more is. */
      def serve(quiet: FiniteDuration): Unit =
        Iterator
          .continually(etcPeerManager.receiveOne(quiet))
          .takeWhile(_ != null)
          .foreach {
            case SendMessageCmd(message, to) =>
              message.underlyingMsg match
                case ETHPackets.GetPooledTransactions(id, hashes) =>
                  servedTo = servedTo.updated(to, servedTo(to) + hashes.size)
                  pendingTransactionsManager ! WrappedPeerEvent(
                    PeerEvent.MessageFromPeer(
                      ETHPackets.PooledTransactions(
                        id,
                        hashes.map(txs),
                        blobTxRawBytes = hashes.map(h => h -> forms(to)(h)).toMap
                      ),
                      to
                    )
                  )
                case _ => ()
            case _ => ()
          }

      peers.take(2).foreach { peer =>
        announce(peer, forms(peer.id))
        serve(300.millis)
      }
      servedTo.values.sum shouldBe SidecarVerifier.MaxBlobs
      announce(peer3, forms(peer3.id))
      serve(300.millis)
      servedTo(peer3.id) shouldBe 0
      // the first two still wait for more themselves
      (1 to 6).foreach { _ =>
        eventually(worker.waiting should be > 0)
        worker.run()
        serve(300.millis)
      }
      servedTo(peer3.id) should be >= 2
      peerManager.expectNoMessage(100.millis)
    )

  it should "ask again for a blob tx delivered when there was no room for it, and keep its peer" taggedAs UnitTest in
    (new HeldQueueSetup():
      val blobs: Seq[SignedTransaction] = Seq.fill(SidecarVerifier.MaxBlobsPerPeer + 1)(realBlobTx())
      val forms: Map[ByteString, ByteString] = blobs.map(good).reduce(_ ++ _)
      connected(peer1)
      // never asked for
      deliver(blobs, forms)
      eventually(worker.waiting shouldBe txPoolConfig.blobVerifyThreads)
      etcPeerManager.expectNoMessage(300.millis)
      worker.run()
      val (_, asked) = expectFetch()
      asked.size shouldBe 1
      answerFetch(peer1, blobs.filter(b => asked.contains(b.hash.value)), forms.filter((h, _) => asked.contains(h)))
      runUntil(pooled.size == blobs.size)
      peerManager.expectNoMessage(200.millis)
    )

  it should "ask an ETH72 peer for the cells of no more blobs than there is room to verify" taggedAs UnitTest in
    (new HeldQueueSetup():
      import com.chipprbots.ethereum.network.p2p.messages.Capability
      val blobs: Seq[SignedTransaction] = Seq.fill(SidecarVerifier.MaxBlobsPerPeer + 6)(realBlobTx())
      val proofs: Seq[Array[Byte]] = RealSidecar.cellProofs(RealSidecar.blob)
      val forms: Map[ByteString, ByteString] =
        blobs.map(b => b.hash.value -> RealSidecar.version1(b, Nil, proofs)).toMap
      connect(Capability.ETH72)
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          NewPooledTransactionHashes72(
            blobs.map(_ => Transaction.Type03),
            blobs.map(b => BigInt(forms(b.hash.value).length)),
            blobs.map(_.hash.value),
            BlobCells.AllMask
          ),
          peer1.id
        )
      )
      var cellsAsked: Seq[ByteString] = Nil
      var cellRequests: Vector[ETHPackets.GetCells] = Vector.empty

      /** Answer every GetPooledTransactions, and keep the GetCells, until nothing more is sent for `quiet`. */
      def serve(quiet: FiniteDuration): Unit =
        Iterator
          .continually(etcPeerManager.receiveOne(quiet))
          .takeWhile(_ != null)
          .foreach {
            case SendMessageCmd(message, _) =>
              message.underlyingMsg match
                case ETHPackets.GetPooledTransactions(id, hashes) =>
                  pendingTransactionsManager ! WrappedPeerEvent(
                    PeerEvent.MessageFromPeer(
                      ETHPackets.PooledTransactions(
                        id,
                        blobs.filter(b => hashes.contains(b.hash.value)),
                        blobTxRawBytes = forms.filter((h, _) => hashes.contains(h))
                      ),
                      peer1.id
                    )
                  )
                case r: ETHPackets.GetCells =>
                  cellsAsked ++= r.hashes
                  cellRequests :+= r
                case _ => ()
            case _ => ()
          }
      serve(500.millis)
      cellsAsked.size should be <= SidecarVerifier.MaxBlobsPerPeer
      cellsAsked.size should be > SidecarVerifier.MaxBlobsPerPeer / 2
      peerManager.expectNoMessage(100.millis)
      val cells: Seq[ByteString] = BlobCells.cellsOf(Seq(ByteString(RealSidecar.blob)), BlobCells.DataMask)
      def answerAll(): Unit =
        val now = cellRequests
        cellRequests = Vector.empty
        now.foreach { r =>
          pendingTransactionsManager ! WrappedPeerEvent(
            PeerEvent
              .MessageFromPeer(ETHPackets.Cells(r.requestId, r.hashes, r.hashes.map(_ => cells), r.mask), peer1.id)
          )
        }
      answerAll()
      // the queue is served, and the rest is asked for as it empties, no cells twice
      eventually(timeout(30.seconds), interval(1.milli)) {
        while worker.waiting > 0 do worker.run()
        serve(1.milli)
        answerAll()
        pooled.size shouldBe blobs.size
      }
      cellsAsked.distinct.size shouldBe cellsAsked.size
      peerManager.expectNoMessage(200.millis)
    )

  it should "have the cells of a limited number of blobs on the way from all its ETH72 peers together" taggedAs UnitTest in
    (new HeldQueueSetup():
      import com.chipprbots.ethereum.network.p2p.messages.Capability
      val peers: Seq[Peer] = Seq.tabulate(5)(i => peer1.copy(id = PeerId(s"eth72-$i")))
      val proofs: Seq[Array[Byte]] = RealSidecar.cellProofs(RealSidecar.blob)
      val blobs: Map[ByteString, SignedTransaction] =
        Seq.fill(peers.size * SidecarVerifier.MaxBlobsPerPeer)(realBlobTx()).map(b => b.hash.value -> b).toMap
      val forms: Map[ByteString, ByteString] = blobs.view.mapValues(RealSidecar.version1(_, Nil, proofs)).toMap
      peers.zip(blobs.keys.toSeq.grouped(SidecarVerifier.MaxBlobsPerPeer)).foreach { case (peer, hashes) =>
        connect(Capability.ETH72, peer)
        pendingTransactionsManager ! WrappedPeerEvent(
          PeerEvent.MessageFromPeer(
            NewPooledTransactionHashes72(
              hashes.map(_ => Transaction.Type03),
              hashes.map(h => BigInt(forms(h).length)),
              hashes,
              BlobCells.AllMask
            ),
            peer.id
          )
        )
      }
      var cellsAsked: Map[PeerId, Int] = Map.empty.withDefaultValue(0)
      Iterator
        .continually(etcPeerManager.receiveOne(500.millis))
        .takeWhile(_ != null)
        .foreach {
          case SendMessageCmd(message, to) =>
            message.underlyingMsg match
              case ETHPackets.GetPooledTransactions(id, hashes) =>
                val answer =
                  ETHPackets.PooledTransactions(
                    id,
                    hashes.map(blobs),
                    blobTxRawBytes = hashes.map(h => h -> forms(h)).toMap
                  )
                pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.MessageFromPeer(answer, to))
              case r: ETHPackets.GetCells => cellsAsked = cellsAsked.updated(to, cellsAsked(to) + r.hashes.size)
              case _                      => ()
          case _ => ()
        }
      cellsAsked.values.sum should be <= SidecarVerifier.MaxCellBlobsOnTheWay
      cellsAsked.values.sum should be > SidecarVerifier.MaxBlobs
      peerManager.expectNoMessage(100.millis)
    )

  it should "drop the peer of a sidecar whose cell proofs are not each of their size, verifying none" taggedAs UnitTest in
    (new HeldVerifierSetup():
      val blob: SignedTransaction = realBlobTx()
      val proofs: Seq[Array[Byte]] = RealSidecar.cellProofs(RealSidecar.blob)
      // the same bytes, the first proof's last one given to the second
      val moved: Seq[Array[Byte]] = proofs(0).init +: (proofs(0).last +: proofs(1)) +: proofs.drop(2)
      deliver(Seq(blob), Map(blob.hash.value -> RealSidecar.version1(blob, Seq(RealSidecar.blob), moved)))
      peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
      pooled shouldBe empty
      worker.waiting shouldBe 0
    )

  it should "ask nothing more of a peer it drops, nor verify what that peer still delivers" taggedAs UnitTest in
    (new HeldVerifierSetup():
      val blob: SignedTransaction = realBlobTx()
      val next: SignedTransaction = realBlobTx()
      Seq(peer1, peer2).foreach(connected)
      deliver(Seq(blob), bad(blob))
      eventually(worker.waiting shouldBe 1)
      worker.run()
      peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
      deliver(Seq(next), good(next))
      announce(peer1, good(next))
      pooled shouldBe empty
      worker.waiting shouldBe 0
      etcPeerManager.expectNoMessage(300.millis)
      // from another peer it is as good as any
      announce(peer2, good(next))
      expectFetch() shouldBe ((peer2.id, Seq(next.hash.value)))
    )

  it should "ignore the verdict on a blob tx when the pool was cleared meanwhile" taggedAs UnitTest in
    (new HeldVerifierSetup():
      val blob: SignedTransaction = realBlobTx()
      deliver(Seq(blob), good(blob))
      eventually(worker.waiting shouldBe 1)
      pendingTransactionsManager ! ClearPendingTransactions
      pooled shouldBe empty
      worker.run()
      eventually(sidecarChecks.get shouldBe 1)
      peerManager.expectNoMessage(200.millis)
      pooled shouldBe empty
      // and it may come again
      deliver(Seq(blob), good(blob))
      eventually(worker.waiting shouldBe 1)
      worker.run()
      eventually(pooled shouldBe Seq(blob.hash.value))
    )

  Seq("etc", "mordor").foreach { chain =>
    it should s"refuse a peer's blob tx on $chain without a verifier" taggedAs UnitTest in {
      val config = com.chipprbots.ethereum.utils.Config.blockchains.blockchains(chain)
      val best = config.forkBlockNumbers.spiralBlockNumber + 1
      val _ = new TestSetupAtHead(config, best, baseFee = None):
        val worker = new HeldWorker
        val checks = new java.util.concurrent.atomic.AtomicInteger(0)
        val ptm: ActorRef[Command] = spawnWith(worker, checks)
        val sender: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
        val blob: SignedTransaction = SignedTransaction.sign(
          BlobTransaction(
            chainId = config.chainId.value,
            nonce = 0,
            maxPriorityFeePerGas = BigInt(10).pow(10),
            maxFeePerGas = BigInt(10).pow(12),
            gasLimit = GasAmount(21000),
            receivingAddress = Some(Address(42)),
            value = 0,
            payload = ByteString.empty,
            accessList = Nil,
            maxFeePerBlobGas = BigInt(10).pow(9),
            blobVersionedHashes = List(BlobVersionedHash(RealSidecar.versionedHash))
          ),
          sender,
          Some(config.chainId.value)
        )
        val form: ByteString = RealSidecar.version1(blob, Seq(RealSidecar.blob), Nil)
        ptm ! WrappedPeerEvent(
          PeerEvent.MessageFromPeer(
            ETHPackets.PooledTransactions(BigInt(1), Seq(blob), blobTxRawBytes = Map(blob.hash.value -> form)),
            peer1.id
          )
        )
        pool(this, ptm).pendingTransactions shouldBe empty
        worker.waiting shouldBe 0
        checks.get shouldBe 0
    }
  }

  // ---- eth/72 announcements -------------------------------------------------------------------------------------

  private def blobAnnouncement(
      hash: ByteString,
      mask: ByteString,
      txType: Byte = Transaction.Type03
  ): NewPooledTransactionHashes72 =
    ETHPackets.NewPooledTransactionHashes72(Seq(txType), Seq(BigInt(500)), Seq(hash), mask)

  it should "request a blob tx announced by an ETH72 provider (all-ones cell mask)" taggedAs (UnitTest) in new TestSetup:
    val hash: ByteString = ByteString(Array.fill[Byte](32)(3))
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(blobAnnouncement(hash, BlobCells.AllMask), peer1.id)
    )
    etcPeerManager.expectMsgType[SendMessageCmd].message.underlyingMsg match
      case ETHPackets.GetPooledTransactions(_, hashes) => hashes shouldBe Seq(hash)
      case other                                       => fail(s"Unexpected: $other")

  it should "not request a blob tx announced by an ETH72 sampler (partial cell mask): it cannot serve the whole blobs" taggedAs (
    UnitTest
  ) in new TestSetup:
    val hash: ByteString = ByteString(Array.fill[Byte](32)(4))
    val custody: ByteString = ByteString(Array.tabulate[Byte](16)(i => if i == 0 then 0xff.toByte else 0))
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.MessageFromPeer(blobAnnouncement(hash, custody), peer1.id))
    etcPeerManager.expectNoMessage(300.millis)

  it should "request the other txs of an announcement by an ETH72 sampler" taggedAs (UnitTest) in new TestSetup:
    val blobHash: ByteString = ByteString(Array.fill[Byte](32)(5))
    val plainHash: ByteString = ByteString(Array.fill[Byte](32)(6))
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        ETHPackets.NewPooledTransactionHashes72(
          Seq(Transaction.Type03, Transaction.Type02),
          Seq(BigInt(500), BigInt(120)),
          Seq(blobHash, plainHash),
          BlobCells.NoMask
        ),
        peer1.id
      )
    )
    etcPeerManager.expectMsgType[SendMessageCmd].message.underlyingMsg match
      case ETHPackets.GetPooledTransactions(_, hashes) => hashes shouldBe Seq(plainHash)
      case other                                       => fail(s"Unexpected: $other")

  it should "disconnect an ETH72 peer whose announcement's cell mask is not 16 bytes" taggedAs (UnitTest) in new TestSetup:
    pendingTransactionsManager ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(
        blobAnnouncement(ByteString(Array.fill[Byte](32)(8)), ByteString(Array.fill[Byte](15)(0xff.toByte))),
        peer1.id
      )
    )
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    etcPeerManager.expectNoMessage(100.millis)

  it should "admit a peer's blob tx whose version-0 sidecar verifies, at a Cancun head" taggedAs (
    UnitTest
  ) in new BlobDeliverySetup(headTimestamp = 100L):
    val blob: SignedTransaction = realBlobTx()
    deliver(
      Seq(blob),
      Map(
        blob.hash.value -> RealSidecar.version0(
          blob,
          Seq(RealSidecar.blob),
          Seq(RealSidecar.blobProof(RealSidecar.blob))
        )
      )
    )
    eventually(pooled shouldBe Seq(blob.hash.value))
    peerManager.expectNoMessage(200.millis)

  // ---- a blob tx whose block a reorganisation moves off the chain (B-1281) -----------------------------------------

  /** Pools blob txs of three accounts, each with its own blobs' sidecar, at a head in `state`. */
  class ReorgSetup(headTimestamp: Long = 100L, version: Int = BlobSidecar.Version0)
      extends BlobDeliverySetup(headTimestamp, state = BlobReorg.accounts(nonce = 0)):
    def form(stx: SignedTransaction): ByteString =
      if version == BlobSidecar.Version0 then
        RealSidecar.version0(stx, Seq(RealSidecar.blob), Seq(RealSidecar.blobProof(RealSidecar.blob)))
      else RealSidecar.version1(stx, Seq(RealSidecar.blob), RealSidecar.cellProofs(RealSidecar.blob))
    val txs: Seq[SignedTransaction] = BlobReorg.keyPairs.map(keyPair => realBlobTx(keyPair = keyPair))
    val forms: Map[ByteString, ByteString] = txs.map(stx => stx.hash.value -> form(stx)).toMap
    deliver(txs, forms)
    eventually(pooled.toSet shouldBe txs.map(_.hash.value).toSet)
    val checksToPool: Int = sidecarChecks.get()

    def sidecars: Map[ByteString, ByteString] = pool(this, pendingTransactionsManager).blobTxNetworkBytes
    def found: Boolean = blobIndex.lookup(Seq(RealSidecar.versionedHash), BlobSidecar.Version0).head.isDefined
    def reset(included: Seq[Seq[SignedTransaction]], back: Seq[SignedTransaction] = Nil): Unit =
      pendingTransactionsManager ! HeadReset(included, back)
      pool(this, pendingTransactionsManager): Unit

  it should "take back a blob tx with its sidecar, verified no second time" taggedAs UnitTest in new ReorgSetup:
    reset(Seq(txs.take(1)))
    sidecars shouldBe forms - txs.head.hash.value
    reset(Nil, back = txs.take(1))
    pooled.toSet shouldBe txs.map(_.hash.value).toSet
    sidecars shouldBe forms
    sidecarChecks.get() shouldBe checksToPool

  it should "take back the blob txs of several blocks, those only the old chain holds" taggedAs UnitTest in new ReorgSetup:
    reset(txs.map(Seq(_)))
    sidecars shouldBe empty
    // the new chain holds the last one too: the reset does not tell it back
    reset(Seq(txs.takeRight(1)), back = txs.dropRight(1))
    sidecars shouldBe forms - txs.last.hash.value
    // and back to the old chain: the one both hold is still kept, whichever block it was in last
    reset(Seq(txs.dropRight(1)), back = txs.takeRight(1))
    sidecars shouldBe forms.view.filterKeys(_ == txs.last.hash.value).toMap

  it should "not take back a blob tx it holds no sidecar of" taggedAs UnitTest in new ReorgSetup:
    pendingTransactionsManager ! RemoveTransactions(txs)
    reset(Nil, back = txs)
    pooled shouldBe empty

  it should "take back a blob tx in the reset that finalizes the height its block was at" taggedAs UnitTest in new ReorgSetup:
    reset(Seq(txs))
    finalizedNumber.set(Some(BigInt(100)))
    reset(Nil, back = txs)
    sidecars shouldBe forms

  it should "take back a blob tx in the reset whose own blobs fill the byte limit" taggedAs UnitTest in new ReorgSetup:
    override def headPoolConfig: TxPoolConfig = poolConfig(includedBudget = 200000L) // one sidecar
    val Seq(old, other, third) = txs: @unchecked
    reset(Seq(Seq(old)))
    reset(Seq(Seq(other)), back = Seq(old))
    sidecars shouldBe forms - other.hash.value
    // two in one block: the later one is kept
    reset(Seq(Seq(old, third)))
    reset(Nil, back = Seq(old, other, third))
    sidecars shouldBe forms.view.filterKeys(_ == third.hash.value).toMap

  it should "keep the pooled tx at the nonce of a returning blob tx that does not outbid it" taggedAs UnitTest in new ReorgSetup:
    reset(Seq(txs))
    val pooledNow: SignedTransaction = realBlobTx(keyPair = BlobReorg.keyPairs.head, value = 1)
    deliver(Seq(pooledNow), Map(pooledNow.hash.value -> form(pooledNow)))
    eventually(pooled shouldBe Seq(pooledNow.hash.value))
    reset(Nil, back = txs.take(1))
    sidecars shouldBe Map(pooledNow.hash.value -> form(pooledNow))

  it should "take back a local blob tx as local" taggedAs UnitTest in new ReorgSetup:
    pendingTransactionsManager ! RemoveTransactions(txs)
    pendingTransactionsManager ! AddOrOverrideTransaction(txs.head, forms.get(txs.head.hash.value))
    reset(Seq(txs.take(1)))
    pooled shouldBe empty
    reset(Nil, back = txs.take(1))
    val back: Seq[PendingTransaction] = pool(this, pendingTransactionsManager).pendingTransactions
    back.map(p => p.stx.tx.hash -> p.receivedFromLocalSource) shouldBe Seq(txs.head.hash -> true)

  it should "not take back a blob tx whose nonce the new chain used" taggedAs UnitTest in new ReorgSetup:
    reset(Seq(txs))
    setHeadState(BlobReorg.accounts(nonce = 1))
    reset(Nil, back = txs)
    pooled shouldBe empty
    sidecars shouldBe empty

  it should "not take back a blob tx whose sidecar is of a version the new head does not take" taggedAs UnitTest in new ReorgSetup:
    reset(Seq(txs))
    headNow.set(200L) // Osaka
    reset(Nil, back = txs)
    pooled shouldBe empty

  it should "not take back a blob tx with cell proofs at a head before Osaka" taggedAs UnitTest in
    (new ReorgSetup(headTimestamp = 200L, version = BlobSidecar.Version1):
      reset(Seq(txs))
      headNow.set(100L) // Cancun
      reset(Nil, back = txs)
      pooled shouldBe empty
      // still kept: back at a head that takes it, it returns
      headNow.set(200L)
      reset(Nil, back = txs)
      sidecars shouldBe forms
    )

  it should "answer for the blobs of an included tx until its block is final" taggedAs UnitTest in new ReorgSetup:
    reset(Seq(txs))
    sidecars shouldBe empty
    found shouldBe true
    finalizedNumber.set(Some(BigInt(99)))
    reset(Seq(Nil))
    found shouldBe true
    finalizedNumber.set(Some(BigInt(100)))
    reset(Seq(Nil))
    found shouldBe false
    reset(Nil, back = txs)
    pooled shouldBe empty

  it should "forget the blobs of included txs when it is cleared" taggedAs UnitTest in new ReorgSetup:
    reset(Seq(txs))
    pendingTransactionsManager ! ClearPendingTransactions
    pool(this, pendingTransactionsManager).pendingTransactions shouldBe empty
    found shouldBe false
    reset(Nil, back = txs)
    pooled shouldBe empty

  // ---- room for blobs (B-1281) --------------------------------------------------------------------------------------

  /** A pool with room for two one-blob sidecars, over the accounts of [[BlobReorg]]. */
  class RoomSetup(clock: () => Long = () => System.currentTimeMillis())
      extends BlobDeliverySetup(headTimestamp = 100L, state = BlobReorg.accounts(nonce = 0), clock = clock):
    override def headPoolConfig: TxPoolConfig = poolConfig(sidecarBudget = 300000L)
    val Seq(first, second, third) = BlobReorg.keyPairs: @unchecked
    def blobTx(from: AsymmetricCipherKeyPair, fees: Int = 1, nonce: Int = 0): SignedTransaction =
      realBlobTx(keyPair = from, fees = fees, nonce = nonce)

    def form(stx: SignedTransaction): ByteString =
      RealSidecar.version0(stx, Seq(RealSidecar.blob), Seq(RealSidecar.blobProof(RealSidecar.blob)))

    /** From a peer: pooled once its proofs are verified, unless refused before. */
    def offer(stx: SignedTransaction): Unit = deliver(Seq(stx), Map(stx.hash.value -> form(stx)))
    def submit(stx: SignedTransaction, bytes: Option[Int] = Some(131330)): Either[TxAdmission.Rejection, Unit] =
      submitAs(stx, bytes.map(networkForm))
    def submitAs(stx: SignedTransaction, sidecar: Option[ByteString]): Either[TxAdmission.Rejection, Unit] =
      val sender = SignedTransaction.getSender(stx)(using chainConfig).get
      pendingTransactionsManager
        .ask[Either[TxAdmission.Rejection, Unit]](ref =>
          SubmitLocalTransaction(stx, sender, BlobReorg.accounts(nonce = 0)(sender), headBlock, sidecar, ref)
        )
        .futureValue
    def shouldHold(txs: SignedTransaction*): Unit =
      eventually(pooled.toSet shouldBe txs.map(_.hash.value).toSet): Unit
    def ask(stx: SignedTransaction): Unit =
      pendingTransactionsManager ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.NewPooledTransactionHashes(Seq(Transaction.Type03), Seq(BigInt(131400)), Seq(stx.hash.value)),
          peer1.id
        )
      )

  it should "make room for a blob tx that pays more than the least pooled, and for no other" taggedAs UnitTest in new RoomSetup:
    val (low, high) = (blobTx(first, fees = 2), blobTx(second, fees = 3))
    offer(low)
    offer(high)
    shouldHold(low, high)
    // no more than the least: refused, its proofs not verified
    submit(blobTx(third, fees = 2)) shouldBe Left(TxAdmission.Rejection.BlobPoolFull)
    offer(blobTx(third, fees = 1))
    shouldHold(low, high)
    val better: SignedTransaction = blobTx(third, fees = 4)
    offer(better)
    shouldHold(high, better)
    sidecarChecks.get() shouldBe 3

  it should "make room for a blob tx the chain can include by one that waits for an earlier nonce" taggedAs UnitTest in new RoomSetup:
    val (gapped, plain) = (blobTx(first, fees = 100, nonce = 5), blobTx(second))
    offer(plain)
    shouldHold(plain)
    offer(gapped)
    shouldHold(gapped, plain)
    val next: SignedTransaction = blobTx(third)
    offer(next)
    shouldHold(plain, next)

  it should "keep the pooled blob txs, the one to replace among them, when the replacement finds no room" taggedAs UnitTest in new RoomSetup:
    val (old, high) = (blobTx(first), blobTx(second, fees = 9))
    submit(old) shouldBe Right(())
    submit(high) shouldBe Right(())
    val bigger: SignedTransaction = blobTx(first, fees = 2)
    submit(bigger, Some(262500)) shouldBe Left(TxAdmission.Rejection.BlobPoolFull)
    shouldHold(old, high)
    submit(bigger, Some(300001)) shouldBe Left(TxAdmission.Rejection.SidecarOverBudget)
    shouldHold(old, high)
    submit(bigger) shouldBe Right(())
    shouldHold(bigger, high)

  /** A [[RoomSetup]] that takes blob txs in part too, each charged as if it were whole. */
  class PartRoomSetup extends RoomSetup:
    def addPart(stx: SignedTransaction): Unit =
      pendingTransactionsManager ! AddSampledTransaction(
        SignedTransactionWithSender(stx, SignedTransaction.getSender(stx)(using chainConfig).get),
        BlobHolding.Sampled(
          ByteString(new Array[Byte](258)),
          1,
          Map(3 -> Seq(ByteString(3))),
          scala.collection.immutable.BitSet(3)
        )
      )
    def inPart: Set[ByteString] = pool(this, pendingTransactionsManager).sampled

  it should "rank a blob tx held in part by its fees like one held whole" taggedAs UnitTest in new PartRoomSetup:
    val (low, high) = (blobTx(first, fees = 2), blobTx(second, fees = 3))
    addPart(low)
    addPart(high)
    shouldHold(low, high)
    addPart(blobTx(third, fees = 1))
    shouldHold(low, high)
    val better: SignedTransaction = blobTx(third, fees = 4)
    addPart(better)
    shouldHold(high, better)
    inPart shouldBe Set(high.hash.value, better.hash.value)

  it should "not give a place held whole or by a tx submitted here to one held in part" taggedAs UnitTest in new PartRoomSetup:
    val mine: SignedTransaction = blobTx(first)
    submit(mine) shouldBe Right(())
    addPart(blobTx(first, fees = 4))
    val part: SignedTransaction = blobTx(second)
    addPart(part)
    shouldHold(mine, part)
    // another in part takes the place of one in part
    val better: SignedTransaction = blobTx(second, fees = 4)
    addPart(better)
    shouldHold(mine, better)

  it should "hold a blob tx whole once it is submitted here with its blobs, and tell of it once" taggedAs UnitTest in new PartRoomSetup:
    val told: org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[NewPendingTransaction] =
      testKit.createTestProbe[NewPendingTransaction]()
    pendingTxTopic ! Topic.Subscribe(told.ref)
    val mine: SignedTransaction = blobTx(first)
    addPart(mine)
    inPart shouldBe Set(mine.hash.value)
    submit(mine) shouldBe Right(())
    shouldHold(mine)
    inPart shouldBe empty
    pool(this, pendingTransactionsManager).blobTxNetworkBytes.keySet shouldBe Set(mine.hash.value)
    submit(mine) shouldBe Left(TxAdmission.Rejection.AlreadyKnown)
    val other: SignedTransaction = blobTx(second)
    submit(other) shouldBe Right(())
    Seq.fill(2)(told.receiveMessage().stx.tx.hash) shouldBe Seq(mine.hash, other.hash)

  it should "drop a blob tx held in part whose nonce the chain has used, at the new head" taggedAs UnitTest in new PartRoomSetup:
    val (spent, next) = (blobTx(first), blobTx(first, nonce = 1))
    addPart(spent)
    addPart(next)
    shouldHold(spent, next)
    setHeadState(BlobReorg.accounts(nonce = 1))
    pendingTransactionsManager ! HeadReset(Seq(Nil), Nil)
    shouldHold(next)
    inPart shouldBe Set(next.hash.value)

  it should "refuse a local blob tx without its sidecar" taggedAs UnitTest in new RoomSetup:
    submit(blobTx(first), None) shouldBe Left(TxAdmission.Rejection.MissingSidecar)
    shouldHold()

  it should "hold no more blob txs of one sender than its limit, a replacement aside" taggedAs UnitTest in
    (new RoomSetup:
      override def headPoolConfig: TxPoolConfig = poolConfig(blobsPerSender = 2)
      val (one, two) = (blobTx(first), blobTx(first, nonce = 1))
      submit(one) shouldBe Right(())
      submit(two) shouldBe Right(())
      submit(blobTx(first, nonce = 2)) shouldBe Left(TxAdmission.Rejection.BlobSenderLimit(2))
      val replacement: SignedTransaction = blobTx(first, fees = 2, nonce = 1)
      submit(replacement) shouldBe Right(())
      val other: SignedTransaction = blobTx(second)
      submit(other) shouldBe Right(())
      shouldHold(one, replacement, other)
    )

  it should "drop the blob txs whose nonce the chain has used, at the new head" taggedAs UnitTest in new RoomSetup:
    val (spent, next) = (blobTx(first), blobTx(first, nonce = 1))
    offer(spent)
    offer(next)
    shouldHold(spent, next)
    // a block with another tx at its nonce
    setHeadState(BlobReorg.accounts(nonce = 1))
    pendingTransactionsManager ! HeadReset(Seq(Nil), Nil)
    shouldHold(next)

  it should "drop a sender's blob txs from the first its balance no longer covers, at the new head" taggedAs UnitTest in new RoomSetup:
    val own: Seq[SignedTransaction] = Seq(blobTx(first), blobTx(first, nonce = 1), blobTx(first, nonce = 2))
    own.foreach(submit(_, Some(1000)) shouldBe Right(()))
    val other: SignedTransaction = blobTx(second)
    submit(other, Some(1000)) shouldBe Right(())
    val two: BigInt = own.take(2).map(stx => TxAdmission.upfrontCost(stx.tx)).sum
    val sender: Address = Address(first)
    val accounts: Map[Address, Account] = BlobReorg.accounts(nonce = 0)
    def withBalance(balance: BigInt): Unit =
      setHeadState(
        accounts.updated(sender, accounts(sender).copy(balance = com.chipprbots.ethereum.domain.UInt256(balance)))
      )
      pendingTransactionsManager ! HeadReset(Seq(Nil), Nil)
    withBalance(two)
    shouldHold(own(0), own(1), other)
    withBalance(two - 1)
    shouldHold(own(0), other)

  it should "take back a blob tx whose block came before the reset that tells of it" taggedAs UnitTest in new RoomSetup:
    val mine: SignedTransaction = blobTx(first)
    submitAs(mine, Some(form(mine))) shouldBe Right(())
    // the head is already past the block that holds it, while an earlier block's reset is handled
    setHeadState(BlobReorg.accounts(nonce = 1))
    pendingTransactionsManager ! HeadReset(Seq(Nil), Nil)
    pendingTransactionsManager ! HeadReset(Seq(Seq(mine)), Nil)
    shouldHold()
    setHeadState(BlobReorg.accounts(nonce = 0))
    pendingTransactionsManager ! HeadReset(Nil, Seq(mine))
    shouldHold(mine)
    pool(this, pendingTransactionsManager).pendingTransactions.map(_.receivedFromLocalSource) shouldBe Seq(true)

  it should "change nothing at a head whose state cannot be read" taggedAs UnitTest in new RoomSetup:
    val mine: SignedTransaction = blobTx(first)
    submit(mine) shouldBe Right(())
    loseHeadState()
    pendingTransactionsManager ! HeadReset(Seq(Nil), Nil)
    shouldHold(mine)

  it should "take back a sender's blob tx though later ones have taken its places" taggedAs UnitTest in
    (new RoomSetup:
      override def headPoolConfig: TxPoolConfig = poolConfig(blobsPerSender = 1)
      val (mined, later) = (blobTx(first), blobTx(first, nonce = 1))
      submitAs(mined, Some(form(mined))) shouldBe Right(())
      setHeadState(BlobReorg.accounts(nonce = 1))
      pendingTransactionsManager ! HeadReset(Seq(Seq(mined)), Nil)
      submit(later) shouldBe Right(())
      setHeadState(BlobReorg.accounts(nonce = 0))
      pendingTransactionsManager ! HeadReset(Nil, Seq(mined))
      shouldHold(mined, later)
    )

  it should "not fetch a blob tx it had no room for again for 2 minutes" taggedAs UnitTest in
    (new RoomSetup(clock = () => BlobRoom.now.get()):
      val low: SignedTransaction = blobTx(first, fees = 2)
      val (high, highest) = (blobTx(second, fees = 3), blobTx(third, fees = 4))
      offer(low)
      offer(high)
      shouldHold(low, high)
      offer(highest)
      shouldHold(high, highest)
      val refused: SignedTransaction = blobTx(first)
      offer(refused)
      shouldHold(high, highest)
      etcPeerManager.receiveWhile(200.millis) { case m => m }
      Seq(low, refused).foreach(ask)
      etcPeerManager.expectNoMessage(200.millis)
      BlobRoom.now.addAndGet(2.minutes.toMillis + 1)
      ask(low)
      requestedFrom(this) shouldBe ((peer1.id, Seq(low.hash.value)))
    )

  it should "keep a peer's blob tx for blob-transaction-timeout, and its other txs for transaction-timeout" taggedAs UnitTest in
    (new RoomSetup(clock = () => BlobLifetime.now.get()):
      override def headPoolConfig: TxPoolConfig = poolConfig(timeout = 2.minutes, blobTimeout = Some(3.hours))
      val blob: SignedTransaction = blobTx(first)
      offer(blob)
      val plain: SignedTransaction = selfTransfer(21000, second)
      pendingTransactionsManager ! AddTransactions(SignedTransactionWithSender(plain, Address(second)))
      shouldHold(blob, plain)
      BlobLifetime.now.addAndGet(2.minutes.toMillis)
      shouldHold(blob)
      BlobLifetime.now.addAndGet(3.hours.toMillis - 2.minutes.toMillis - 1)
      shouldHold(blob)
      BlobLifetime.now.addAndGet(1)
      shouldHold()
    )

  // ---- the pooled blob txs across a restart (B-1281) ----------------------------------------------------------------

  /** A run of the pool over the store at `dir`. */
  class StoredSetup(
      dir: java.nio.file.Path,
      clock: () => Long = () => 1_000_000L,
      open: Boolean = true,
      room: Long = 1_000_000L,
      loadedBefore: Boolean = false,
      perSender: Int = TxPoolConfig.DefaultMaxBlobTxsPerSender
  ) extends RoomSetup(clock):
    lazy val store: BlobPoolStore =
      val opened = new BlobPoolStore(dir, usableSpace = _ => Long.MaxValue)
      if loadedBefore then opened.startLoad() // by the pool before this one
      opened
    override lazy val gossipGate: TxGossipGate = new TxGossipGate(initiallySynced = open)
    override def blobStore: Option[BlobPoolStore] = Some(store)
    override def headPoolConfig: TxPoolConfig =
      poolConfig(
        sidecarBudget = room,
        blobTimeout = Some(3.hours),
        blobsPerSender = perSender,
        fetchTimeout = 250.millis // a tick each 50 ms
      )
    def held: Map[ByteString, (Boolean, Long)] =
      pool(this, pendingTransactionsManager).pendingTransactions
        .map(p => p.stx.tx.hash.value -> (p.receivedFromLocalSource, p.addTimestamp))
        .toMap
    def onDisk: Set[ByteString] = store.stored().futureValue.map(_.hash).toSet
    def stop(): Unit =
      testKit.stop(pendingTransactionsManager)
      store.close(10.seconds) shouldBe true

  private def withStore(test: java.nio.file.Path => Any): Unit =
    import java.nio.file.Files
    import scala.jdk.CollectionConverters.*
    val parent = Files.createTempDirectory("ptm-blob-store")
    try test(parent.resolve("blobpool"))
    finally Files.walk(parent).iterator.asScala.toVector.reverse.foreach(Files.delete)

  /** A first run that pools a local blob tx and a peer's, and stops. */
  private def firstRun(
      dir: java.nio.file.Path,
      peerFees: Int = 1
  ): (SignedTransaction, SignedTransaction, Map[ByteString, ByteString]) =
    val run = new StoredSetup(dir)
    import run.*
    val (own, peers) = (blobTx(first), blobTx(second, fees = peerFees))
    submitAs(own, Some(form(own))) shouldBe Right(())
    offer(peers)
    shouldHold(own, peers)
    stop()
    (own, peers, Seq(own, peers).map(stx => stx.hash.value -> form(stx)).toMap)

  it should "pool its blob txs again after a restart, with their sidecars, origin and age" taggedAs UnitTest in withStore {
    dir =>
      val (own, peers, forms) = firstRun(dir)
      val run = new StoredSetup(dir, clock = () => 2_000_000L)
      import run.*
      shouldHold(own, peers)
      held shouldBe Map(own.hash.value -> (true, 1_000_000L), peers.hash.value -> (false, 1_000_000L))
      pool(run, pendingTransactionsManager).blobTxNetworkBytes shouldBe forms
      blobIndex.lookup(Seq(RealSidecar.versionedHash), BlobSidecar.Version0).head.isDefined shouldBe true
      // held, and not from a peer again
      blobMetrics.snapshot.transactions(BlobMetrics.Held.Pooled) shouldBe 2
      blobMetrics.snapshot.taken.values.sum shouldBe 0
      sidecarChecks.get() shouldBe 0
      onDisk shouldBe forms.keySet
      stop()
  }

  it should "judge the blob txs of the last run at the head, and forget those it refuses" taggedAs UnitTest in withStore {
    dir =>
      firstRun(dir)
      val run = new StoredSetup(dir, open = false)
      import run.*
      val spent = Address(first)
      setHeadState(BlobReorg.accounts(nonce = 0).updated(spent, BlobReorg.accounts(nonce = 1)(spent)))
      gossipGate.markSynced("spec")
      eventually(onDisk.size shouldBe 1)
      eventually(held.keySet shouldBe onDisk)
      stop()
  }

  it should "forget a peer's blob tx past its lifetime, and keep a local one" taggedAs UnitTest in withStore { dir =>
    val (own, _, _) = firstRun(dir)
    val run = new StoredSetup(dir, clock = () => 1_000_000L + 3.hours.toMillis)
    import run.*
    eventually(onDisk shouldBe Set(own.hash.value))
    shouldHold(own)
    stop()
  }

  it should "wait with the blob txs of the last run until it follows the chain and holds the head's state" taggedAs UnitTest in withStore {
    dir =>
      val (own, peers, forms) = firstRun(dir)
      val run = new StoredSetup(dir, open = false)
      import run.*
      loseHeadState()
      val ticks = 300.millis
      etcPeerManager.expectNoMessage(ticks)
      held shouldBe empty
      gossipGate.markSynced("spec")
      etcPeerManager.expectNoMessage(ticks)
      held shouldBe empty
      onDisk shouldBe forms.keySet
      setHeadState(BlobReorg.accounts(nonce = 0))
      shouldHold(own, peers)
      stop()
  }

  it should "give a blob tx that came again before it was read back the origin and age it had" taggedAs UnitTest in withStore {
    dir =>
      val (own, peers, _) = firstRun(dir)
      val run = new StoredSetup(dir, clock = () => 2_000_000L, open = false)
      import run.*
      submitAs(peers, Some(form(peers))) shouldBe Right(()) // now its user's
      gossipGate.markSynced("spec")
      offer(own) // from a peer, unless it is read back first
      eventually(
        held shouldBe Map(own.hash.value -> (true, 1_000_000L), peers.hash.value -> (true, 1_000_000L))
      )
      stop()
      // and so it is written
      val next = new StoredSetup(dir, clock = () => 1_000_000L + 3.hours.toMillis)
      next.shouldHold(own, peers)
      next.stop()
  }

  it should "bring back a sender's blob txs past the limit it now has" taggedAs UnitTest in withStore { dir =>
    val run = new StoredSetup(dir)
    val txs = (0 to 2).map(n => run.blobTx(run.first, nonce = n))
    txs.foreach(stx => run.submitAs(stx, Some(run.form(stx))) shouldBe Right(()))
    run.stop()
    val next = new StoredSetup(dir, perSender = 1)
    next.shouldHold(txs*)
    next.stop()
  }

  it should "leave on disk the blob txs whose senders it cannot read, and try them a limited number of times" taggedAs UnitTest in withStore {
    dir =>
      val (own, _, forms) = firstRun(dir)
      val run = new StoredSetup(dir, open = false)
      import run.*
      loseHeadState()
      probeReads.set(true)
      gossipGate.markSynced("spec")
      // six times the batch, the head probed before and after each reading
      eventually(probes.get() shouldBe 12)
      etcPeerManager.expectNoMessage(300.millis)
      probes.get() shouldBe 12
      held shouldBe empty
      onDisk shouldBe forms.keySet
      // one that comes from a peer now is still its user's
      setHeadState(BlobReorg.accounts(nonce = 0))
      offer(own)
      eventually(held.get(own.hash.value) shouldBe Some((true, 1_000_000L)))
      stop()
  }

  it should "forget no blob tx of the last run while the head's body is missing" taggedAs UnitTest in withStore { dir =>
    val (own, peers, forms) = firstRun(dir)
    val run = new StoredSetup(dir, open = false)
    import run.*
    bodyHeld.set(false)
    gossipGate.markSynced("spec")
    etcPeerManager.expectNoMessage(300.millis)
    held shouldBe empty
    onDisk shouldBe forms.keySet
    bodyHeld.set(true)
    shouldHold(own, peers)
    stop()
  }

  it should "keep the best of the last run's blob txs when its budget has shrunk" taggedAs UnitTest in withStore {
    dir =>
      val (_, peers, _) = firstRun(dir, peerFees = 3)
      val run = new StoredSetup(dir, room = 150000L)
      import run.*
      eventually(onDisk shouldBe Set(peers.hash.value))
      held.keySet shouldBe onDisk
      stop()
  }

  it should "forget the blob txs of the last run when it is cleared before it has them back" taggedAs UnitTest in withStore {
    dir =>
      firstRun(dir)
      val run = new StoredSetup(dir, open = false)
      import run.*
      pendingTransactionsManager ! ClearPendingTransactions
      held shouldBe empty
      onDisk shouldBe empty
      stop()
  }

  it should "keep on disk what it holds, and nothing that has left it" taggedAs UnitTest in withStore { dir =>
    val run = new StoredSetup(dir)
    import run.*
    val (mined, replaced, other) = (blobTx(first), blobTx(second), blobTx(third))
    Seq(mined, replaced, other).foreach(submit(_) shouldBe Right(()))
    val replacement = blobTx(second, fees = 2)
    submit(replacement) shouldBe Right(())
    pendingTransactionsManager ! HeadReset(Seq(Seq(mined)), Nil)
    shouldHold(replacement, other)
    onDisk shouldBe Set(replacement, other).map(_.hash.value)
    stop()
  }

  it should "not load the last run's blob txs a second time when it is started again in one process" taggedAs UnitTest in withStore {
    dir =>
      firstRun(dir)
      val run = new StoredSetup(dir, loadedBefore = true)
      run.held shouldBe empty
      run.onDisk shouldBe empty
      run.stop()
  }

  // B-875 review N6c: a peer's blob replacement, delivered with its sidecar, takes the old tx's place and sidecar: the
  // old one is not served again, the new one is, with its own.
  it should "replace a pooled blob tx with a peer's delivered one at blobpool's 100% bump, sidecar and all" taggedAs (
    UnitTest
  ) in new BlobDeliverySetup(
    headTimestamp = 100L,
    state = Map(
      Address(BlobReplacement.keyPair) -> com.chipprbots.ethereum.domain
        .Account(balance = com.chipprbots.ethereum.domain.UInt256(BigInt(10).pow(24)))
    )
  ):
    def blobTx(tip: BigInt, maxFee: BigInt, blobFee: BigInt): SignedTransaction =
      SignedTransaction.sign(
        BlobTransaction(
          chainId = chainConfig.chainId.value,
          nonce = 0,
          maxPriorityFeePerGas = tip,
          maxFeePerGas = maxFee,
          gasLimit = GasAmount(21000),
          receivingAddress = Some(Address(42)),
          value = 0,
          payload = ByteString.empty,
          accessList = Nil,
          maxFeePerBlobGas = blobFee,
          blobVersionedHashes = List(BlobVersionedHash(RealSidecar.versionedHash))
        ),
        BlobReplacement.keyPair,
        Some(chainConfig.chainId.value)
      )
    def form(stx: SignedTransaction): ByteString =
      RealSidecar.version0(stx, Seq(RealSidecar.blob), Seq(RealSidecar.blobProof(RealSidecar.blob)))
    val base = BaseFeeCalculator.InitialBaseFee
    val original: SignedTransaction = blobTx(1, base * 2, BigInt(10).pow(9))
    deliver(Seq(original), Map(original.hash.value -> form(original)))
    eventually(pooled shouldBe Seq(original.hash.value))
    // one wei short of doubling the blob fee cap: refused, the original kept
    val short: SignedTransaction = blobTx(2, base * 4, BigInt(10).pow(9) * 2 - 1)
    deliver(Seq(short), Map(short.hash.value -> form(short)))
    pooled shouldBe Seq(original.hash.value)
    val replacement: SignedTransaction = blobTx(2, base * 4, BigInt(10).pow(9) * 2)
    deliver(Seq(replacement), Map(replacement.hash.value -> form(replacement)))
    eventually(pooled shouldBe Seq(replacement.hash.value))
    def served(hash: ByteString): ETHPackets.PooledTransactions =
      pendingTransactionsManager ! ServePooledTransactions(BigInt(7), Seq(hash), peer1.id)
      etcPeerManager.expectMsgType[SendMessageCmd].message.underlyingMsg match
        case reply: ETHPackets.PooledTransactions => reply
        case other                                => fail(s"Unexpected: $other")
    val forOld: PooledTransactions = served(original.hash.value)
    forOld.txs shouldBe empty
    forOld.blobTxRawBytes shouldBe empty
    val forNew: PooledTransactions = served(replacement.hash.value)
    forNew.txs.map(_.hash) shouldBe Seq(replacement.hash)
    forNew.blobTxRawBytes.get(replacement.hash.value) shouldBe Some(form(replacement))

  it should "not admit a peer's blob tx whose blob proof does not verify, and drop the peer, at a Cancun head" taggedAs (
    UnitTest
  ) in new BlobDeliverySetup(headTimestamp = 100L):
    val blob: SignedTransaction = realBlobTx()
    val transfer: SignedTransaction = selfTransfer(21000)
    deliver(
      Seq(transfer, blob),
      Map(
        blob.hash.value -> RealSidecar.version0(
          blob,
          Seq(RealSidecar.blob),
          Seq(RealSidecar.blobProof(RealSidecar.otherBlob))
        )
      )
    )
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    // the tx before it in the reply is still taken
    eventually(pooled shouldBe Seq(transfer.hash.value))

  it should "admit a peer's blob tx whose version-1 sidecar verifies, at an Osaka head" taggedAs (
    UnitTest
  ) in new BlobDeliverySetup(headTimestamp = 200L):
    val blob: SignedTransaction = realBlobTx()
    deliver(
      Seq(blob),
      Map(
        blob.hash.value -> RealSidecar.version1(blob, Seq(RealSidecar.blob), RealSidecar.cellProofs(RealSidecar.blob))
      )
    )
    eventually(pooled shouldBe Seq(blob.hash.value))
    peerManager.expectNoMessage(200.millis)

  it should "not admit a peer's blob tx whose cell proofs do not verify, and drop the peer, at an Osaka head" taggedAs (
    UnitTest
  ) in new BlobDeliverySetup(headTimestamp = 200L):
    val blob: SignedTransaction = realBlobTx()
    deliver(
      Seq(blob),
      Map(
        blob.hash.value -> RealSidecar.version1(
          blob,
          Seq(RealSidecar.blob),
          RealSidecar.cellProofs(RealSidecar.otherBlob)
        )
      )
    )
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    pooled shouldBe empty

  // B-910: the payload build serves a version-1 sidecar's cell proofs as the pool holds them, so every sidecar the pool
  // stores must have been verified. A peer's re-delivery of a pooled tx skipped the check; admission then aged the tx
  // out first and took it again, as new, with the re-delivered sidecar, unverified.
  it should "verify the sidecar of a pooled tx a peer delivers again past its lifetime, and refuse a bad one" taggedAs (
    UnitTest
  ) in new BlobDeliverySetup(
    headTimestamp = 200L,
    poolTimeout = Some(2.minutes),
    clock = () => BlobRedelivery.now.get()
  ):
    val blob: SignedTransaction = realBlobTx()
    val good: ByteString = RealSidecar.version1(blob, Seq(RealSidecar.blob), RealSidecar.cellProofs(RealSidecar.blob))
    deliver(Seq(blob), Map(blob.hash.value -> good))
    eventually(pooled shouldBe Seq(blob.hash.value))

    // past its lifetime, and nothing has aged it out yet: the same tx, its cell proofs another blob's
    BlobRedelivery.now.addAndGet(3.minutes.toMillis)
    deliver(
      Seq(blob),
      Map(
        blob.hash.value -> RealSidecar.version1(
          blob,
          Seq(RealSidecar.blob),
          RealSidecar.cellProofs(RealSidecar.otherBlob)
        )
      )
    )
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    pooled shouldBe empty

  it should "take the same bytes again without verifying them twice, past the tx's lifetime" taggedAs UnitTest in
    (new BlobDeliverySetup(headTimestamp = 200L, poolTimeout = Some(2.minutes), clock = () => BlobRedelivery.now.get()):
      val blob: SignedTransaction = realBlobTx()
      val good: ByteString = RealSidecar.version1(blob, Seq(RealSidecar.blob), RealSidecar.cellProofs(RealSidecar.blob))
      deliver(Seq(blob), Map(blob.hash.value -> good))
      eventually(pooled shouldBe Seq(blob.hash.value))
      sidecarChecks.get shouldBe 1
      BlobRedelivery.now.addAndGet(3.minutes.toMillis)
      deliver(Seq(blob), Map(blob.hash.value -> good))
      eventually(pooled shouldBe Seq(blob.hash.value))
      peerManager.expectNoMessage(200.millis)
      // the bytes it stores: verified once, on their way in
      sidecarChecks.get shouldBe 1
    )

  // The pool has it, verified: another copy is of no use to it, whatever is in it.
  it should "keep the stored bytes of a pooled tx a peer delivers again with other bytes, and not verify those" taggedAs UnitTest in
    (new BlobDeliverySetup(headTimestamp = 150L):
      val blob: SignedTransaction = realBlobTx()
      // at a Prague head, the EIP-4844 form
      val legacy: ByteString =
        RealSidecar.version0(blob, Seq(RealSidecar.blob), Seq(RealSidecar.blobProof(RealSidecar.blob)))
      deliver(Seq(blob), Map(blob.hash.value -> legacy))
      eventually(pooled shouldBe Seq(blob.hash.value))
      sidecarChecks.get shouldBe 1

      // at an Osaka head, the same tx again in the EIP-7594 form: other bytes, valid
      headNow.set(200L)
      deliver(
        Seq(blob),
        Map(
          blob.hash.value -> RealSidecar.version1(blob, Seq(RealSidecar.blob), RealSidecar.cellProofs(RealSidecar.blob))
        )
      )
      peerManager.expectNoMessage(200.millis)
      pooled shouldBe Seq(blob.hash.value)
      sidecarChecks.get shouldBe 1
      pendingTransactionsManager
        .ask[BlobSidecarsResponse](ref => GetBlobSidecarsReq(Seq(blob.hash.value), ref))
        .futureValue
        .networkForms shouldBe Map(blob.hash.value -> legacy)
    )

  it should "ask for the cells of, and keep the peer of, a blob tx delivered without its blobs (ETH72 form), at an Osaka head" taggedAs (
    UnitTest
  ) in new CellSetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val blob: SignedTransaction = realBlobTx()
    deliver(
      Seq(blob),
      Map(blob.hash.value -> RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob)))
    )
    // not pooled yet (it is not whole), not refused either: go-ethereum fetches its cells
    expectGetCells().hashes shouldBe Seq(blob.hash.value)
    peerManager.expectNoMessage(300.millis)
    pooled shouldBe empty

  // go-ethereum's handler (eth/handler_eth.go handleTransactions) drops the peer for a fetched blob tx without a sidecar,
  // with commitments that do not match its versioned hashes, or with the wrong blob count for the peer's version.

  it should "drop the peer of a blob tx delivered without blobs by a pre-ETH72 peer" taggedAs (
    UnitTest
  ) in new BlobDeliverySetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH69)
    val blob: SignedTransaction = realBlobTx()
    deliver(
      Seq(blob),
      Map(blob.hash.value -> RealSidecar.version1(blob, Nil, RealSidecar.cellProofs(RealSidecar.blob)))
    )
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    pooled shouldBe empty

  it should "drop the peer of a blob tx delivered with its blobs by an ETH72 peer" taggedAs (
    UnitTest
  ) in new BlobDeliverySetup(headTimestamp = 200L):
    connect(com.chipprbots.ethereum.network.p2p.messages.Capability.ETH72)
    val blob: SignedTransaction = realBlobTx()
    deliver(
      Seq(blob),
      Map(
        blob.hash.value -> RealSidecar.version1(blob, Seq(RealSidecar.blob), RealSidecar.cellProofs(RealSidecar.blob))
      )
    )
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    pooled shouldBe empty

  it should "drop the peer of a blob tx delivered without a sidecar" taggedAs (
    UnitTest
  ) in new BlobDeliverySetup(headTimestamp = 100L):
    val blob: SignedTransaction = realBlobTx()
    deliver(Seq(blob), Map.empty)
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    pooled shouldBe empty

  it should "drop the peer of a blob tx whose commitment does not match its versioned hash" taggedAs (
    UnitTest
  ) in new BlobDeliverySetup(headTimestamp = 100L):
    val blob: SignedTransaction = realBlobTx()
    val otherCommitment: Array[Byte] = ethereum.ckzg4844.CKZG4844JNI.blobToKzgCommitment(RealSidecar.otherBlob)
    val form: Array[Byte] = com.chipprbots.ethereum.rlp.encode(
      com.chipprbots.ethereum.rlp.RLPList(
        com.chipprbots.ethereum.rlp.RLPList(),
        com.chipprbots.ethereum.rlp.RLPList(com.chipprbots.ethereum.rlp.RLPValue(RealSidecar.otherBlob)),
        com.chipprbots.ethereum.rlp.RLPList(com.chipprbots.ethereum.rlp.RLPValue(otherCommitment)),
        com.chipprbots.ethereum.rlp
          .RLPList(com.chipprbots.ethereum.rlp.RLPValue(RealSidecar.blobProof(RealSidecar.otherBlob)))
      )
    )
    deliver(Seq(blob), Map(blob.hash.value -> ByteString(0x03.toByte +: form)))
    peerManager.expectMsg(PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id))
    pooled shouldBe empty

  // #1629 S0: the pool admits a peer's tx only if its type is active at the head (TxAdmission.typeRejection, the gate
  // eth_sendRawTransaction applies; go-ethereum / core-geth txpool.ValidateTransaction). A refused tx is not pooled and
  // so never announced.

  private lazy val shippedChains = ConfigFactory.load()
  private def shippedChain(name: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(shippedChains.getConfig(s"fukuii.blockchains.$name"))

  it should "refuse a peer's 0x2 and 0x4 txs on Mordor before their forks: not pooled, not announced" taggedAs (
    UnitTest,
    OlympiaTest
  ) in new TestSetupAtHead(shippedChain("mordor"), headNumber = 10_000_000, baseFee = None):
    val id: BigInt = chainConfig.chainId.value
    val keyPair: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
    val legacyStx: SignedTransactionWithSender = SignedTransactionWithSender(
      SignedTransaction.sign(
        LegacyTransaction(
          0,
          GasPrice(BigInt(1_000_000_000)),
          GasAmount(21_000),
          Some(Address(42)),
          1,
          ByteString.empty
        ),
        keyPair,
        Some(id)
      ),
      Address(keyPair)
    )
    val type2: SignedTransactionWithSender = signedBy(dynamicFee(id), crypto.generateKeyPair(secureRandom))
    val type4: SignedTransactionWithSender = signedBy(
      com.chipprbots.ethereum.domain.SetCodeTransaction(
        id,
        0,
        1,
        2,
        GasAmount(100_000),
        Some(Address(42)),
        0,
        ByteString.empty,
        Nil,
        List(com.chipprbots.ethereum.domain.SetCodeAuthorization(id, Address(44), 0, 0, 1, 1))
      ),
      crypto.generateKeyPair(secureRandom)
    )
    pendingTransactionsManager ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer1, new HandshakeResult {}))
    pendingTransactionsManager ! ProperSignedTransactions(Set(legacyStx, type2, type4), peer2.id)

    val announced: Seq[ByteString] = etcPeerManager
      .receiveWhile(Timeouts.normalTimeout) { case NetworkPeerManagerActor.SendMessageCmd(enc, _) =>
        enc.underlyingMsg match
          case ETHPackets.NewPooledTransactionHashes(_, _, hashes) => hashes
          case SignedTransactions(txs)                             => txs.map(_.hash.value)
          case _                                                   => Nil
      }
      .flatten
    announced shouldBe Seq(legacyStx.tx.hash.value)
    pool(this, pendingTransactionsManager).pendingTransactions.map(_.stx) shouldBe Seq(legacyStx)

  it should "admit a peer's 0x2 tx on ETH mainnet from London" taggedAs (UnitTest) in new TestSetupAtHead(
    shippedChain("eth"),
    headNumber = shippedChain("eth").forkBlockNumbers.londonBlockNumber,
    baseFee = Some(BaseFeeCalculator.InitialBaseFee)
  ):
    val stx: SignedTransactionWithSender =
      signedBy(dynamicFee(chainConfig.chainId.value), crypto.generateKeyPair(secureRandom))
    pendingTransactionsManager ! AddTransactions(stx)
    eventually {
      pool(this, pendingTransactionsManager).pendingTransactions.map(_.stx) shouldBe Seq(stx)
    }

  it should "refuse a peer's 0x1 tx on ETH mainnet before Berlin" taggedAs (UnitTest) in new TestSetupAtHead(
    shippedChain("eth"),
    headNumber = shippedChain("eth").forkBlockNumbers.berlinBlockNumber - 1,
    baseFee = None
  ):
    val id: BigInt = chainConfig.chainId.value
    val accessList: TransactionWithAccessList = com.chipprbots.ethereum.domain.TransactionWithAccessList(
      id,
      0,
      GasPrice(BigInt(2_000_000_000)),
      GasAmount(30_000),
      Some(Address(42)),
      1,
      ByteString.empty,
      Nil
    )
    val refused: SignedTransactionWithSender = signedBy(accessList, crypto.generateKeyPair(secureRandom))
    val admitted: SignedTransactionWithSender = signedBy(
      LegacyTransaction(0, GasPrice(BigInt(2_000_000_000)), GasAmount(21_000), Some(Address(42)), 1, ByteString.empty),
      crypto.generateKeyPair(secureRandom)
    )
    // One message, one admission pass: once `admitted` is pooled, `refused` has been judged too.
    pendingTransactionsManager ! ProperSignedTransactions(Set(refused, admitted), peer2.id)
    eventually {
      pool(this, pendingTransactionsManager).pendingTransactions.map(_.stx) shouldBe Seq(admitted)
    }

  /** A pool whose best block is `headNumber` (with `baseFee`, if any) on `chainConfig`. No state storage, so admission
    * ends at the tip and type checks.
    */
  class TestSetupAtHead(val chainConfig: BlockchainConfig, headNumber: BigInt, baseFee: Option[BigInt])
      extends TestSetup:
    private val head: Block = Block(
      header = com.chipprbots.ethereum.Fixtures.Blocks.ValidBlock.header.copy(
        number = com.chipprbots.ethereum.domain.BlockNumber(headNumber),
        extraFields = baseFee
          .map(HefPostOlympia(_))
          .getOrElse(com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty)
      ),
      body = BlockBody(transactionList = Nil, uncleNodesList = Nil)
    )

    private val readerAtHead: BlockchainReader =
      new BlockchainReader(null, null, null, null, null, null, null):
        override def getBestBlockHeader: Option[com.chipprbots.ethereum.domain.BlockHeader] = Some(head.header)
        override def getBestBlock: Option[Block] = Some(head)

    override val pendingTransactionsManager: org.apache.pekko.actor.typed.ActorRef[Command] = testKit.spawn(
      PendingTransactionsManager(
        txPoolConfig,
        peerManager.ref,
        etcPeerManager.ref,
        peerMessageBus.ref,
        pendingTxTopic,
        blockchainReader = readerAtHead,
        chainConfig = chainConfig
      ),
      s"ptm-test-at-head-${java.util.UUID.randomUUID()}"
    )

    /** The same pool, its blob proofs to be verified on `worker` and counted in `checks`. */
    def spawnWith(
        worker: scala.concurrent.ExecutionContext,
        checks: java.util.concurrent.atomic.AtomicInteger
    ): ActorRef[Command] = testKit.spawn(
      PendingTransactionsManager(
        txPoolConfig,
        peerManager.ref,
        etcPeerManager.ref,
        peerMessageBus.ref,
        pendingTxTopic,
        blockchainReader = readerAtHead,
        chainConfig = chainConfig,
        peerSidecarCheck = Some { (_, _, _) =>
          checks.incrementAndGet()
          None
        },
        sidecarExecutor = Some(worker)
      ),
      s"ptm-test-held-${java.util.UUID.randomUUID()}"
    )

    def dynamicFee(chainId: BigInt): TransactionWithDynamicFee =
      TransactionWithDynamicFee(
        chainId = chainId,
        nonce = BigInt(0),
        maxPriorityFeePerGas = BigInt(1_000_000_000),
        maxFeePerGas = BigInt(3_000_000_000L),
        gasLimit = GasAmount(21_000),
        receivingAddress = Some(Address(42)),
        value = BigInt(1),
        payload = ByteString.empty,
        accessList = Nil
      )

    def signedBy(tx: Transaction, keyPair: AsymmetricCipherKeyPair): SignedTransactionWithSender =
      SignedTransactionWithSender(
        SignedTransaction.sign(tx, keyPair, Some(chainConfig.chainId.value)),
        Address(keyPair)
      )

  /** A pool on an ETH chain with the Amsterdam fixture schedule (Prague 120, Osaka 180, Amsterdam 360), whose best
    * block header sits at `headTimestamp`. No state storage, so admission ends at the tip check.
    */
  /** A pool at a head at `headTimestamp`; with `state`, the head's state holds it and the pool reads it (the peer
    * path's state check, and a replacement's rules, B-875).
    */
  class TestSetupWithHead(
      headTimestamp: Long,
      state: Map[Address, com.chipprbots.ethereum.domain.Account] = Map.empty,
      // a peer tx's lifetime, and the pool's clock (B-910)
      poolTimeout: Option[FiniteDuration] = None,
      clock: () => Long = () => System.currentTimeMillis(),
      // where blob proofs are verified, if not on the pool's own threads (B-1281)
      sidecarExecutor: Option[scala.concurrent.ExecutionContext] = None
  ) extends TestSetup:
    val chainConfig: BlockchainConfig = com.chipprbots.ethereum.utils.Config.blockchains.blockchainConfig
      .copy(
        networkType = com.chipprbots.ethereum.utils.NetworkType.ETH,
        minTip = BigInt(1),
        forkTimestamps = com.chipprbots.ethereum.utils.ForkTimestamps(
          shanghaiTimestamp = Some(0L),
          cancunTimestamp = Some(60L),
          pragueTimestamp = Some(120L),
          osakaTimestamp = Some(180L),
          amsterdamTimestamp = Some(360L)
        )
      )
      .withUpdatedForkBlocks(
        _.copy(
          homesteadBlockNumber = 0,
          eip150BlockNumber = 0,
          eip155BlockNumber = 0,
          eip160BlockNumber = 0,
          eip161BlockNumber = 0,
          byzantiumBlockNumber = 0,
          constantinopleBlockNumber = 0,
          petersburgBlockNumber = 0,
          istanbulBlockNumber = 0,
          berlinBlockNumber = 0,
          londonBlockNumber = 0
        )
      )

    private val states = new com.chipprbots.ethereum.domain.StatesByHash
    private def rootOf(accounts: Map[Address, com.chipprbots.ethereum.domain.Account]): Array[Byte] =
      import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
      import MerklePatriciaTrie.defaultByteArraySerializable
      accounts
        .foldLeft(
          MerklePatriciaTrie[Array[Byte], com.chipprbots.ethereum.domain.Account](states.storage)(using
            defaultByteArraySerializable,
            com.chipprbots.ethereum.domain.Account.accountSerializer
          )
        ) { case (trie, (address, account)) => trie.put(crypto.kec256(address.toArray), account) }
        .getRootHash

    /** The head's timestamp, which a spec may move (B-910: a sidecar delivered at one fork, again at the next). */
    val headNow: java.util.concurrent.atomic.AtomicLong = new java.util.concurrent.atomic.AtomicLong(headTimestamp)

    /** Read as this is constructed: an override reads nothing of its own instance. */
    def headPoolConfig: TxPoolConfig = poolTimeout.fold(txPoolConfig)(t => poolConfig(timeout = t))

    /** The head's state, which a spec may change; its number; and the last final block's number (B-1281). */
    private val stateRoot: java.util.concurrent.atomic.AtomicReference[Array[Byte]] =
      new java.util.concurrent.atomic.AtomicReference(rootOf(state))
    def setHeadState(accounts: Map[Address, com.chipprbots.ethereum.domain.Account]): Unit =
      stateRoot.set(rootOf(accounts))

    /** The best block's state is one the node does not hold. */
    def loseHeadState(): Unit = stateRoot.set(Array.fill[Byte](32)(7))
    val headNumber: java.util.concurrent.atomic.AtomicLong = new java.util.concurrent.atomic.AtomicLong(100)
    val finalizedNumber: java.util.concurrent.atomic.AtomicReference[Option[BigInt]] =
      new java.util.concurrent.atomic.AtomicReference(None)
    val blobIndex: BlobIndex = new BlobIndex
    def blobStore: Option[BlobPoolStore] = None

    /** Whether address zero reads as absent at the head, whatever its state. */
    val probeReads: java.util.concurrent.atomic.AtomicBoolean = new java.util.concurrent.atomic.AtomicBoolean(false)
    val probes: java.util.concurrent.atomic.AtomicInteger = new java.util.concurrent.atomic.AtomicInteger(0)

    /** Whether the best block's body is held beside its header. */
    val bodyHeld: java.util.concurrent.atomic.AtomicBoolean = new java.util.concurrent.atomic.AtomicBoolean(true)
    def gossipGate: TxGossipGate = TxGossipGate.alwaysOpen

    /** Of a hundred blob txs, how many are fetched whole. */
    def blobFullFetchPercent: Int = 100

    /** The check itself: the real one, unless a spec stands in for the KZG library. */
    def sidecarVerdict(
        tx: Transaction,
        sidecar: Option[BlobSidecar],
        at: com.chipprbots.ethereum.domain.Timestamp
    ): Option[TxAdmission.Rejection] = TxAdmission.peerSidecarRejection(tx, sidecar, at)(using chainConfig)

    /** How many times the pool has verified a peer's blob sidecar (the full check, KZG proofs included). */
    val sidecarChecks: java.util.concurrent.atomic.AtomicInteger = new java.util.concurrent.atomic.AtomicInteger(0)

    private def head: Block = Block(
      header = locally {
        val header = com.chipprbots.ethereum.Fixtures.Blocks.ValidBlock.header.copy(
          number = com.chipprbots.ethereum.domain.BlockNumber(headNumber.get()),
          unixTimestamp = com.chipprbots.ethereum.domain.Timestamp(headNow.get()),
          extraFields = HefPostOlympia(BaseFeeCalculator.InitialBaseFee)
        )
        if state.isEmpty then header
        else header.copy(stateRoot = com.chipprbots.ethereum.domain.TrieRoot(ByteString(stateRoot.get())))
      },
      body = BlockBody(transactionList = Nil, uncleNodesList = Nil)
    )

    private val readerAtHead: BlockchainReader =
      new ReaderOfStates(states):
        override def getBestBlockHeader: Option[com.chipprbots.ethereum.domain.BlockHeader] = Some(head.header)
        override def getBestBlock: Option[Block] = Option.when(bodyHeld.get())(head)
        override def accountIn(
            state: com.chipprbots.ethereum.db.storage.MptStorage,
            header: com.chipprbots.ethereum.domain.BlockHeader,
            address: Address
        ): Option[com.chipprbots.ethereum.domain.Account] =
          if address == Address(0) && probeReads.get() then
            probes.incrementAndGet()
            None
          else super.accountIn(state, header, address)

    override val pendingTransactionsManager: org.apache.pekko.actor.typed.ActorRef[Command] = testKit.spawn(
      PendingTransactionsManager(
        headPoolConfig,
        peerManager.ref,
        etcPeerManager.ref,
        peerMessageBus.ref,
        pendingTxTopic,
        blockchainReader = readerAtHead,
        readsState = state.nonEmpty,
        chainConfig = chainConfig,
        clock = clock,
        peerSidecarCheck = Some { (tx, sidecar, at) =>
          sidecarChecks.incrementAndGet()
          sidecarVerdict(tx, sidecar, at)
        },
        sidecarExecutor = sidecarExecutor,
        blobIndex = blobIndex,
        finalizedNumber = () => finalizedNumber.get(),
        blobMetrics = blobMetrics,
        blobStore = blobStore,
        txGossipGate = gossipGate,
        blobFullFetchPercent = blobFullFetchPercent
      ),
      s"ptm-test-head-${java.util.UUID.randomUUID()}"
    )

    def headBlock: com.chipprbots.ethereum.domain.BlockHeader = head.header

    /** A value-bearing self-transfer, tip 1 wei. */
    def selfTransfer(
        gasLimit: BigInt,
        keyPair: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
    ): SignedTransaction =
      SignedTransaction.sign(
        TransactionWithDynamicFee(
          chainId = chainConfig.chainId.value,
          nonce = BigInt(0),
          maxPriorityFeePerGas = BigInt(1),
          maxFeePerGas = BaseFeeCalculator.InitialBaseFee * 2,
          gasLimit = GasAmount(gasLimit),
          receivingAddress = Some(Address(keyPair)),
          value = BigInt(1),
          payload = ByteString.empty,
          accessList = Nil
        ),
        keyPair,
        Some(chainConfig.chainId.value)
      )

  /** TestSetup variant with a fake BlockchainReader whose head carries a base fee (`headBaseFee`). */
  trait TestSetupWithBaseFee extends TestSetup:
    /** The chain the pool admits for. The default is the loaded config, which is ETC, with Olympia Zero active from
      * genesis (a synthetic schedule: Olympia Zero is not scheduled on any ETC chain): the head below carries a base
      * fee, so it is a fee-market header, and 0x2 txs are only admissible from Olympia Zero (TxTypeGate, #1629 S0).
      */
    def chainConfig: BlockchainConfig = com.chipprbots.ethereum.utils.Config.blockchains.blockchainConfig
      .copy(etcForkSchedule =
        com.chipprbots.ethereum.utils
          .EtcForkSchedule(wasp = Some(com.chipprbots.ethereum.utils.ForkActivation.AtBlock(0)))
      )

    /** The head's base fee: Olympia Zero's pinned 0 on the default ETC chain; an ETH-family case overrides it. */
    def headBaseFee: BigInt = BaseFeeCalculator.PinnedZeroBaseFee

    private lazy val blockWithBaseFee: Block = Block(
      header = com.chipprbots.ethereum.Fixtures.Blocks.ValidBlock.header.copy(
        extraFields = HefPostOlympia(headBaseFee)
      ),
      body = BlockBody(transactionList = Nil, uncleNodesList = Nil)
    )

    private lazy val fakeBlockchainReader: BlockchainReader =
      new BlockchainReader(null, null, null, null, null, null, null):
        override def getBestBlock: Option[Block] = Some(blockWithBaseFee)

    override val pendingTransactionsManager: org.apache.pekko.actor.typed.ActorRef[Command] = testKit.spawn(
      PendingTransactionsManager(
        txPoolConfig,
        peerManager.ref,
        etcPeerManager.ref,
        peerMessageBus.ref,
        pendingTxTopic,
        blockchainReader = fakeBlockchainReader,
        chainConfig = chainConfig
      ),
      s"ptm-test-basefee-${java.util.UUID.randomUUID()}"
    )

    def newDynamicStx(
        @scala.annotation.unused nonce: BigInt,
        tx: TransactionWithDynamicFee,
        keyPair: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
    ): SignedTransactionWithSender =
      SignedTransactionWithSender(SignedTransaction.sign(tx, keyPair, Some(0x3d)), Address(keyPair))

  // ---- B-873: flood control on the manager's judged deliveries -------------------------------------------------

  /** A pool whose flood window is 1 s and whose thresholds are 1 and 2 refusals a second: two refusals throttle a peer,
    * a third disconnects it. The clock is moved by hand and the keep draw always drops.
    */
  trait FloodSetup extends TestSetup:
    val floodNow = new java.util.concurrent.atomic.AtomicLong(1_000L)
    val floodMetrics = new TxPoolMetrics
    def floodPoolSize: Int = 300
    def floodConfig: TxFloodConfig =
      TxFloodConfig.Default.copy(
        window = 1.second,
        throttlePerSecond = 1,
        disconnectPerSecond = 2,
        throttleKeepPercent = 0
      )
    def floodBus: org.apache.pekko.actor.typed.ActorRef[PeerEventBusActor.Command] = peerMessageBus.ref
    lazy val floodPtm: org.apache.pekko.actor.typed.ActorRef[Command] = testKit.spawn(
      PendingTransactionsManager(
        new TxPoolConfig:
          override val txPoolSize: Int = floodPoolSize
          override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
          override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
          override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout
          override val floodControl: TxFloodConfig = floodConfig
        ,
        peerManager.ref,
        etcPeerManager.ref,
        floodBus,
        pendingTxTopic,
        txGossipGate = TxGossipGate.alwaysOpen,
        metrics = floodMetrics,
        clock = () => floodNow.get,
        floodRandom = _ => 0
      ),
      s"ptm-flood-${java.util.UUID.randomUUID()}"
    )
    def handshake(peer: Peer): Unit =
      floodPtm ! WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer, new HandshakeResult {}))
    def announce(peer: Peer, stx: SignedTransactionWithSender): Unit =
      floodPtm ! WrappedPeerEvent(
        PeerEvent.MessageFromPeer(
          ETHPackets.NewPooledTransactionHashes(Seq(0.toByte), Seq(BigInt(100)), Seq(stx.tx.hash.value)),
          peer.id
        )
      )
    def pooledHashes: Set[TxHash] =
      floodPtm
        .ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref))
        .futureValue
        .pendingTransactions
        .map(_.stx.tx.hash)
        .toSet

    /** `peer` re-delivers `stx`, already pooled: a refusal that counts. */
    def refuse(peer: Peer, stx: SignedTransactionWithSender): Unit =
      floodPtm ! ProperSignedTransactions(Set(stx), peer.id)
    def requestsTo(peer: Peer, within: FiniteDuration = Timeouts.shortTimeout): Boolean =
      etcPeerManager
        .receiveWhile(within) { case m => m }
        .exists {
          case NetworkPeerManagerActor.SendMessageCmd(enc, id) =>
            id == peer.id && enc.underlyingMsg.isInstanceOf[ETHPackets.GetPooledTransactions]
          case _ => false
        }
    def disconnectCmds(
        within: FiniteDuration = Timeouts.shortTimeout
    ): Seq[PeerManagerActor.DisconnectPeerFireAndForgetCmd] =
      peerManager.receiveWhile(within) { case c: PeerManagerActor.DisconnectPeerFireAndForgetCmd => c }

  "PendingTransactionsManager flood control" should "count a refused delivery, and disconnect the peer once past the rate" taggedAs (
    UnitTest
  ) in (new FloodSetup:
    handshake(peer1)
    val known: SignedTransactionWithSender = newStx()
    floodPtm ! AddTransactions(known)
    eventually(pooledHashes should contain(known.tx.hash))
    refuse(peer1, known)
    refuse(peer1, known)
    disconnectCmds() shouldBe empty
    refuse(peer1, known)
    eventually(floodMetrics.snapshot.floodCounted shouldBe 3L)
    disconnectCmds() shouldBe Seq(
      PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer1.id, Disconnect.Reasons.UselessPeer)
    )
    floodMetrics.snapshot.floodDisconnected shouldBe Map("flood" -> 1L)
  )

  it should "not request what a throttled peer announces, and request it from another peer" taggedAs (UnitTest) in (new FloodSetup:
    handshake(peer1)
    handshake(peer2)
    val known: SignedTransactionWithSender = newStx()
    floodPtm ! AddTransactions(known)
    eventually(pooledHashes should contain(known.tx.hash))
    refuse(peer1, known)
    refuse(peer1, known) // 2 in a 1 s window: above 1 a second
    val wanted: SignedTransactionWithSender = newStx()
    announce(peer1, wanted)
    eventually(floodMetrics.snapshot.floodThrottled shouldBe Map("announcements" -> 1L))
    requestsTo(peer1) shouldBe false
    announce(peer2, wanted)
    requestsTo(peer2) shouldBe true
  )

  it should "still process a PooledTransactions reply from a throttled peer" taggedAs (UnitTest) in (new FloodSetup:
    handshake(peer1)
    val known: SignedTransactionWithSender = newStx()
    floodPtm ! AddTransactions(known)
    eventually(pooledHashes should contain(known.tx.hash))
    val wanted: SignedTransactionWithSender = newStx(tx = tx.copy(gasLimit = GasAmount(21000)))
    announce(peer1, wanted) // asked for while the peer is in good standing
    val requestId: BigInt = etcPeerManager
      .receiveWhile(Timeouts.shortTimeout) { case m => m }
      .collectFirst {
        case NetworkPeerManagerActor.SendMessageCmd(enc, id)
            if id == peer1.id && enc.underlyingMsg.isInstanceOf[ETHPackets.GetPooledTransactions] =>
          enc.underlyingMsg.asInstanceOf[ETHPackets.GetPooledTransactions].requestId
      }
      .get
    refuse(peer1, known)
    refuse(peer1, known)
    floodPtm ! WrappedPeerEvent(
      PeerEvent.MessageFromPeer(ETHPackets.PooledTransactions(requestId, Seq(wanted.tx), Seq(100)), peer1.id)
    )
    eventually(pooledHashes should contain(wanted.tx.hash))
  )

  it should "leave a trusted peer alone" taggedAs (UnitTest) in (new FloodSetup:
    val nodeId: ByteString = ByteString(Array.fill[Byte](64)(7))
    val trusted: Peer = peer1.copy(nodeId = Some(nodeId))
    floodPtm ! WrappedPeerEvent(
      PeerEvent.TrustedPeersChanged(Set(com.chipprbots.ethereum.utils.ByteStringUtils.toHex(nodeId)))
    )
    handshake(trusted)
    val known: SignedTransactionWithSender = newStx()
    floodPtm ! AddTransactions(known)
    eventually(pooledHashes should contain(known.tx.hash))
    (1 to 5).foreach(_ => refuse(trusted, known))
    disconnectCmds() shouldBe empty
    floodMetrics.snapshot.floodDisconnected shouldBe empty
  )

  it should "act on nothing in observe-only mode, and still count" taggedAs (UnitTest) in (new FloodSetup:
    override def floodConfig: TxFloodConfig = super.floodConfig.copy(observeOnly = true)
    handshake(peer1)
    val known: SignedTransactionWithSender = newStx()
    floodPtm ! AddTransactions(known)
    eventually(pooledHashes should contain(known.tx.hash))
    (1 to 3).foreach(_ => refuse(peer1, known))
    eventually(floodMetrics.snapshot.floodDisconnected shouldBe Map("flood" -> 1L))
    disconnectCmds() shouldBe empty
    announce(peer1, newStx())
    requestsTo(peer1) shouldBe true
  )

  it should "forget a peer when it disconnects" taggedAs (UnitTest) in (new FloodSetup:
    handshake(peer1)
    val known: SignedTransactionWithSender = newStx()
    floodPtm ! AddTransactions(known)
    eventually(pooledHashes should contain(known.tx.hash))
    refuse(peer1, known)
    refuse(peer1, known)
    announce(peer1, newStx())
    eventually(floodMetrics.snapshot.floodThrottled shouldBe Map("announcements" -> 1L))
    floodPtm ! WrappedPeerEvent(PeerEvent.PeerDisconnected(peer1.id))
    handshake(peer1)
    announce(peer1, newStx())
    requestsTo(peer1) shouldBe true
  )

  it should "exempt a peer named by a set published before the pool was spawned (B-873)" taggedAs (UnitTest) in (new FloodSetup:
    val nodeId: ByteString = ByteString(Array.fill[Byte](64)(9))
    val bus: ActorRef[com.chipprbots.ethereum.network.PeerEventBusActor.Command] =
      testKit.spawn(PeerEventBusActor.behavior(), s"flood-bus-${java.util.UUID.randomUUID()}")
    override def floodBus = bus
    // the static nodes of a node's start, published while nothing was listening
    bus ! PeerEventBusActor.PublishCmd(
      PeerEvent.MaintainedPeersChanged(Set(com.chipprbots.ethereum.utils.ByteStringUtils.toHex(nodeId)))
    )
    val maintained: Peer = peer1.copy(nodeId = Some(nodeId))
    handshake(maintained)
    val known: SignedTransactionWithSender = newStx()
    floodPtm ! AddTransactions(known)
    eventually(pooledHashes should contain(known.tx.hash))
    // B-912: the set reaches the pool from the bus, as the replay of the pool's own subscription, not from this
    // thread; nothing above orders it before the refusals below, and under load the bus ran after them. The pool has
    // answered, so its setup ran and its subscription is on the bus; a subscription made now is answered after it, so
    // once this one's replay is back the pool's is in the pool's mailbox, ahead of anything sent from here on. That
    // relies on floodPtm's default FIFO mailbox: a priority or other custom mailbox would break the ordering
    val replayed: org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[PeerEvent] =
      testKit.createTestProbe[PeerEvent]()
    bus ! PeerEventBusActor.SubscribeCmd(
      PeerEventBusActor.SubscriptionClassifier.MaintainedPeersClassifier,
      replayed.ref
    )
    replayed.expectMessageType[PeerEvent.MaintainedPeersChanged]
    (1 to 5).foreach(_ => refuse(maintained, known))
    // the pool has handled the refusals once it answers this, so a disconnect would already be on its way
    pooledHashes should contain(known.tx.hash)
    disconnectCmds() shouldBe empty
    floodMetrics.snapshot.floodDisconnected shouldBe empty
  )

  it should "count nothing for a replacement it cannot judge without state" taggedAs (UnitTest) in (new FloodSetup:
    handshake(peer1)
    val key: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
    def replacement(value: Int): SignedTransactionWithSender = newStx(tx = tx.copy(value = value), keyPair = key)
    floodPtm ! ProperSignedTransactions(Set(replacement(1)), peer2.id)
    (2 to 8).foreach(v => floodPtm ! ProperSignedTransactions(Set(replacement(v)), peer1.id))
    eventually(pooledHashes should have size 1)
    disconnectCmds() shouldBe empty
    floodMetrics.snapshot.floodCounted shouldBe 0L
    floodMetrics.snapshot.floodDisconnected shouldBe empty
  )

  it should "do nothing at all when flood control is off" taggedAs (UnitTest) in (new FloodSetup:
    override def floodConfig: TxFloodConfig = super.floodConfig.copy(enabled = false)
    handshake(peer1)
    val known: SignedTransactionWithSender = newStx()
    floodPtm ! AddTransactions(known)
    eventually(pooledHashes should contain(known.tx.hash))
    (1 to 6).foreach(_ => refuse(peer1, known))
    // the pool has answered every refusal by now: a query queued behind them
    pooledHashes should contain(known.tx.hash)
    disconnectCmds() shouldBe empty
    floodMetrics.snapshot.floodCounted shouldBe 0L
    floodMetrics.snapshot.floodDisconnected shouldBe empty
    announce(peer1, newStx())
    requestsTo(peer1) shouldBe true
  )

  it should "count a tx the pool has no room for toward the throttle" taggedAs (
    UnitTest
  ) in (new FloodSetup:
    override def floodPoolSize: Int = 0
    handshake(peer1)
    val stx: SignedTransactionWithSender = newStx(tx = tx.copy(gasLimit = GasAmount(21000)))
    floodPtm ! ProperSignedTransactions(Set(stx), peer1.id)
    pooledHashes shouldBe empty // answered behind the delivery
    floodMetrics.snapshot.floodDeferred shouldBe 1L
    floodMetrics.snapshot.floodCounted shouldBe 0L
    disconnectCmds() shouldBe empty
  )

  it should "not count a tx that a better one of the same delivery pushed out like a refused one" taggedAs (
    UnitTest
  ) in (new FloodSetup:
    override def floodPoolSize: Int = 1
    handshake(peer1)
    val both: Seq[SignedTransactionWithSender] = Seq
      .fill(2)(crypto.generateKeyPair(secureRandom))
      .sortBy(k => Address(k).toUnprefixedString)
      .zip(Seq(1000, 2000))
      .map((k, price) => newStx(0, tx.copy(gasLimit = GasAmount(21000), gasPrice = GasPrice(price)), k))
    floodPtm ! ProperSignedTransactions(both.toSet, peer1.id)
    pooledHashes shouldBe Set(both(1).tx.hash)
    floodMetrics.snapshot.floodDeferred shouldBe 1L
    floodMetrics.snapshot.floodCounted shouldBe 0L
  )

  it should "count a tx pooled before, pushed out by another of its delivery" taggedAs (
    UnitTest
  ) in (new FloodSetup:
    override def floodPoolSize: Int = 1
    handshake(peer1)
    val Seq(known, better) = Seq(1000, 2000).map(price =>
      newStx(0, tx.copy(gasLimit = GasAmount(21000), gasPrice = GasPrice(price)), crypto.generateKeyPair(secureRandom))
    ): @unchecked
    floodPtm ! AddTransactions(known)
    eventually(pooledHashes should contain(known.tx.hash))
    floodPtm ! ProperSignedTransactions(Set(known, better), peer1.id)
    pooledHashes shouldBe Set(better.tx.hash)
    floodMetrics.snapshot.floodCounted shouldBe 1L
  )

  it should "count a tx the stateless filter dropped once, and not again with the rest of its message" taggedAs (
    UnitTest
  ) in (new FloodSetup:
    handshake(peer1)
    val known: SignedTransactionWithSender = newStx(tx = tx.copy(gasLimit = GasAmount(21000)))
    floodPtm ! AddTransactions(known)
    eventually(pooledHashes should contain(known.tx.hash))
    // one tx the filter refuses for its gas, one the pool then refuses as already pooled: two refusals, not three
    val cheap: SignedTransaction = newStx(tx = tx.copy(gasLimit = GasAmount(1))).tx
    val toPool: org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[Command] =
      testKit.createTestProbe[PendingTransactionsManager.Command]()
    val bus: org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[PeerEventBusActor.Command] =
      testKit.createTestProbe[PeerEventBusActor.Command]()
    val filterFlood = new TxFloodEnforcer(
      new TxFloodControl(floodConfig, () => floodNow.get, _ => 0),
      floodMetrics,
      (_, _) => ()
    )
    val filter: ActorRef[com.chipprbots.ethereum.transactions.SignedTransactionsFilterActor.Command] = testKit.spawn(
      SignedTransactionsFilterActor(
        toPool.ref,
        bus.ref,
        () => com.chipprbots.ethereum.domain.Timestamp.Zero,
        _ => (),
        () => true,
        flood = filterFlood
      )
    )
    filter ! SignedTransactionsFilterActor.PeerSignedTransactions(
      ETHPackets.SignedTransactions(Seq(cheap, known.tx)),
      peer1.id
    )
    val forwarded: ProperSignedTransactions = toPool.expectMessageType[ProperSignedTransactions](Timeouts.normalTimeout)
    forwarded.signedTransactions.map(_.tx) shouldBe Set(known.tx)
    floodPtm ! forwarded
    pooledHashes should contain(known.tx.hash) // the pool has judged the delivery
    floodMetrics.snapshot.floodCounted shouldBe 2L
  )

  trait TestSetup extends SecureRandomBuilder:
    implicit val classicSystem: org.apache.pekko.actor.ActorSystem = testKit.system.classicSystem

    val keyPair1: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
    val keyPair2: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)

    val tx: LegacyTransaction = LegacyTransaction(1, GasPrice(1), GasAmount(1), Some(Address(42)), 10, ByteString(""))

    def newStx(
        @scala.annotation.unused nonce: BigInt = 0,
        tx: LegacyTransaction = tx,
        keyPair: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
    ): SignedTransactionWithSender =
      SignedTransactionWithSender(SignedTransaction.sign(tx, keyPair, Some(0x3d)), Address(keyPair))

    val peer1TestProbe: TestProbe = TestProbe()
    val peer1: Peer = Peer(PeerId("peer1"), new InetSocketAddress("127.0.0.1", 9000), peer1TestProbe.ref, false)
    val peer2TestProbe: TestProbe = TestProbe()
    val peer2: Peer = Peer(PeerId("peer2"), new InetSocketAddress("127.0.0.2", 9000), peer2TestProbe.ref, false)
    val peer3TestProbe: TestProbe = TestProbe()
    val peer3: Peer = Peer(PeerId("peer3"), new InetSocketAddress("127.0.0.3", 9000), peer3TestProbe.ref, false)

    val txPoolConfig: TxPoolConfig = new TxPoolConfig:
      override val txPoolSize: Int = 300

      // unused
      override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val transactionTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout

    implicit lazy val typedScheduler: org.apache.pekko.actor.typed.Scheduler = testKit.system.scheduler
    implicit val askTimeout: org.apache.pekko.util.Timeout = org.apache.pekko.util.Timeout(Timeouts.veryLongTimeout)

    val peerManager: TestProbe = TestProbe()
    val etcPeerManager: TestProbe = TestProbe()
    val peerMessageBus: TestProbe = TestProbe()
    val pendingTxTopic: org.apache.pekko.actor.typed.ActorRef[
      org.apache.pekko.actor.typed.pubsub.Topic.Command[com.chipprbots.ethereum.jsonrpc.NewPendingTransaction]
    ] = testKit.spawn(
      org.apache.pekko.actor.typed.pubsub.Topic[com.chipprbots.ethereum.jsonrpc.NewPendingTransaction](
        "pending-tx-topic"
      ),
      s"pending-tx-topic-${java.util.UUID.randomUUID()}"
    )
    val blobMetrics: BlobMetrics = new BlobMetrics
    val pendingTransactionsManager: org.apache.pekko.actor.typed.ActorRef[Command] = testKit.spawn(
      PendingTransactionsManager(
        txPoolConfig,
        peerManager.ref,
        etcPeerManager.ref,
        peerMessageBus.ref,
        pendingTxTopic,
        blobMetrics = blobMetrics
      ),
      s"ptm-test-${java.util.UUID.randomUUID()}"
    )

    /** A pool on this setup's probes with its own config and gossip gate. */
    def spawnPtm(
        config: TxPoolConfig = txPoolConfig,
        gate: TxGossipGate = TxGossipGate.alwaysOpen,
        metrics: TxPoolMetrics = new TxPoolMetrics,
        clock: () => Long = () => System.currentTimeMillis(),
        blobIndex: BlobIndex = new BlobIndex
    ): org.apache.pekko.actor.typed.ActorRef[Command] = testKit.spawn(
      PendingTransactionsManager(
        config,
        peerManager.ref,
        etcPeerManager.ref,
        peerMessageBus.ref,
        pendingTxTopic,
        txGossipGate = gate,
        metrics = metrics,
        blobMetrics = blobMetrics,
        clock = clock,
        blobIndex = blobIndex
      ),
      s"ptm-test-custom-${java.util.UUID.randomUUID()}"
    )

    def poolConfig(
        size: Int = 300,
        timeout: FiniteDuration = Timeouts.veryLongTimeout,
        sidecarBudget: Long = TxPoolConfig.DefaultBlobSidecarBudgetBytes,
        includedBudget: Long = TxPoolConfig.DefaultIncludedBlobsBudgetBytes,
        blobTimeout: Option[FiniteDuration] = None, // as `timeout`, unless given
        blobsPerSender: Int = TxPoolConfig.DefaultMaxBlobTxsPerSender,
        fetchTimeout: FiniteDuration = TxPoolConfig.DefaultAnnouncementFetchTimeout
    ): TxPoolConfig = new TxPoolConfig:
      override val announcementFetchTimeout: FiniteDuration = fetchTimeout
      override val txPoolSize: Int = size
      override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val transactionTimeout: FiniteDuration = timeout
      override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.veryLongTimeout
      override val blobSidecarBudgetBytes: Long = sidecarBudget
      override val includedBlobsBudgetBytes: Long = includedBudget
      override val blobTransactionTimeout: FiniteDuration = blobTimeout.getOrElse(timeout)
      override val maxBlobTxsPerSender: Int = blobsPerSender

    /** A one-blob EIP-4844 tx on the test chain (id 0x3d), with a tip well above any floor. */
    def blobStx(keyPair: AsymmetricCipherKeyPair, nonce: BigInt = 0, tip: Int = 10): SignedTransaction =
      SignedTransaction.sign(
        BlobTransaction(
          chainId = 0x3d,
          nonce = nonce,
          maxPriorityFeePerGas = BigInt(10).pow(9) * tip,
          maxFeePerGas = BigInt(10).pow(12),
          gasLimit = GasAmount(21000),
          receivingAddress = Some(Address(42)),
          value = 0,
          payload = ByteString.empty,
          accessList = Nil,
          maxFeePerBlobGas = 1,
          blobVersionedHashes = List(BlobVersionedHash(ByteString(Array.fill[Byte](32)(1))))
        ),
        keyPair,
        Some(0x3d)
      )

    /** Stand-in for a blob tx's network form: only its length matters to the pool. */
    def networkForm(length: Int): ByteString = ByteString(Array.fill[Byte](length)(0))

/** The pool clocks of the blob room tests (B-1281), as [[BlobRedelivery]]'s. */
private object BlobRoom:
  val now = new java.util.concurrent.atomic.AtomicLong(1_000_000L)
private object BlobLifetime:
  val now = new java.util.concurrent.atomic.AtomicLong(1_000_000L)

/** The pool clock of the re-delivery tests (B-910), moved by hand. Top level: a member of the spec, read in a setup's
  * constructor argument, made the JVM refuse the class (VerifyError, the outer instance read before it is set).
  */
private object BlobRedelivery:
  val now = new java.util.concurrent.atomic.AtomicLong(1_000_000L)

/** An execution context that keeps its tasks until the spec runs them, on the spec's thread. */
final private class HeldWorker extends scala.concurrent.ExecutionContext:
  private val tasks = new java.util.concurrent.ConcurrentLinkedDeque[Runnable]
  def execute(task: Runnable): Unit = tasks.addLast(task)
  def reportFailure(cause: Throwable): Unit = ()
  def waiting: Int = tasks.size

  /** Run the oldest task. */
  def run(): Unit = tasks.pollFirst().run()
