package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.OverflowStrategy
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.stream.scaladsl.SourceQueueWithComplete
import org.apache.pekko.util.ByteString

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration.*

import org.json4s.*
import org.json4s.native.JsonMethods.*
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.NormalPatience
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.domain.HashOutcome
import com.chipprbots.ethereum.domain.LegacyReceipt
import com.chipprbots.ethereum.domain.TxLogEntry
import com.chipprbots.ethereum.jsonrpc.SubscriptionManager.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ByteStringUtils.toHex
import com.chipprbots.ethereum.utils.Config

/** Unit tests for SubscriptionManager actor.
  *
  * Besu reference: ethereum/api/.../websocket/subscription/SubscriptionManager.java
  * ethereum/api/.../websocket/subscription/blockheaders/NewBlockHeadersSubscriptionService.java
  * ethereum/api/.../websocket/subscription/pending/PendingTransactionSubscriptionService.java
  * ethereum/api/.../websocket/subscription/logs/LogsSubscriptionService.java
  *
  * Tests cover: connection lifecycle, subscribe/unsubscribe, push notification dispatch.
  */
class SubscriptionManagerSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with ScalaFutures
    with NormalPatience:

  implicit val mat: Materializer = Materializer(testKit.system.classicSystem)
  implicit val formats: org.json4s.Formats = org.json4s.DefaultFormats

  val fixtureBlock: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)

  // ── helpers ────────────────────────────────────────────────────────────────

  // Each test gets topics of its own name. Topics of one name find each other through the receptionist, and a topic
  // that knows of other instances publishes only to those it knows: a new topic that has the earlier tests' instances
  // in its listing but not yet itself sends the block to them alone, and this test's manager never sees it (CI, main
  // 6ea4ffd). A name no other topic has leaves the topic publishing to its own subscribers.
  private def uniqueName(topic: String): String = s"$topic-${java.util.UUID.randomUUID()}"

  def makePendingTxTopic(): ActorRef[org.apache.pekko.actor.typed.pubsub.Topic.Command[NewPendingTransaction]] =
    testKit.spawn(org.apache.pekko.actor.typed.pubsub.Topic[NewPendingTransaction](uniqueName("pending-tx-topic")))

  def makeBlockTopic(): ActorRef[org.apache.pekko.actor.typed.pubsub.Topic.Command[NewBlockImported]] =
    testKit.spawn(org.apache.pekko.actor.typed.pubsub.Topic[NewBlockImported](uniqueName("block-imported-topic")))

  def makeManager(): ActorRef[SubscriptionManager.Command] =
    testKit.spawn(
      SubscriptionManager(new EphemBlockchainTestSetup {}.blockchainReader, makePendingTxTopic(), makeBlockTopic())
    )

  /** Returns a manager wired to a fresh block topic the caller can publish to. */
  def makeManagerWithBlockTopic(): (
      ActorRef[SubscriptionManager.Command],
      ActorRef[org.apache.pekko.actor.typed.pubsub.Topic.Command[
        NewBlockImported
      ]]
  ) =
    val blockTopic = makeBlockTopic()
    val mgr = testKit.spawn(
      SubscriptionManager(new EphemBlockchainTestSetup {}.blockchainReader, makePendingTxTopic(), blockTopic)
    )
    (mgr, blockTopic)

  /** Returns a preMaterialized queue + source pair. */
  def makeQueue(): (SourceQueueWithComplete[String], Source[String, NotUsed]) = Source
    .queue[String](64, OverflowStrategy.dropHead)
    .preMaterialize()(using mat)

  /** Collects N messages from the queue source into a Future[Seq[String]]. */
  def collectN(source: org.apache.pekko.stream.scaladsl.Source[String, Any], n: Int): Future[Seq[String]] =
    source.take(n).runWith(Sink.seq)(using mat)

  // ── helpers for typed ask ──────────────────────────────────────────────────

  def subscribe(
      mgr: ActorRef[SubscriptionManager.Command],
      connId: String,
      subType: String,
      params: Option[JValue] = None
  ): SubscribeResponse =
    val probe = testKit.createTestProbe[SubscribeResponse]()
    mgr ! Subscribe(connId, subType, params, probe.ref)
    probe.receiveMessage(5.seconds)

  def unsubscribe(mgr: ActorRef[SubscriptionManager.Command], connId: String, subId: Long): UnsubscribeResponse =
    val probe = testKit.createTestProbe[UnsubscribeResponse]()
    mgr ! Unsubscribe(connId, subId, probe.ref)
    probe.receiveMessage(5.seconds)

  // ── connection lifecycle ───────────────────────────────────────────────────

  "SubscriptionManager" should "accept RegisterConnection without error" taggedAs UnitTest in {
    val mgr = makeManager()
    val (queue, _) = makeQueue()
    mgr ! RegisterConnection("conn-1", queue)
    succeed
  }

  it should "clean up subscriptions when ConnectionClosed is received" taggedAs UnitTest in {
    val mgr = makeManager()
    val (queue, _) = makeQueue()
    val connId = "conn-cleanup"

    mgr ! RegisterConnection(connId, queue)
    val subResp = subscribe(mgr, connId, "newHeads")
    subResp.result.isRight shouldBe true

    mgr ! ConnectionClosed(connId)

    // Unsubscribe after close returns false (not found)
    val subId = subResp.result.toOption.get
    val unsubResp = unsubscribe(mgr, connId, subId)
    unsubResp.found shouldBe false
  }

  // ── subscribe / unsubscribe ────────────────────────────────────────────────

  it should "return a numeric subscription id for newHeads subscription" taggedAs UnitTest in {
    val mgr = makeManager()
    val (queue, _) = makeQueue()
    val connId = "conn-newheads"

    mgr ! RegisterConnection(connId, queue)
    val resp = subscribe(mgr, connId, "newHeads")

    resp.result.isRight shouldBe true
    resp.result.toOption.get should be > 0L
  }

  it should "return a subscription id for logs subscription" taggedAs UnitTest in {
    val mgr = makeManager()
    val (queue, _) = makeQueue()
    val connId = "conn-logs"

    mgr ! RegisterConnection(connId, queue)
    val resp = subscribe(mgr, connId, "logs")

    resp.result.isRight shouldBe true
  }

  it should "return a subscription id for newPendingTransactions" taggedAs UnitTest in {
    val mgr = makeManager()
    val (queue, _) = makeQueue()
    val connId = "conn-pending"

    mgr ! RegisterConnection(connId, queue)
    val resp = subscribe(mgr, connId, "newPendingTransactions")

    resp.result.isRight shouldBe true
  }

  it should "return an error for unknown subscription type" taggedAs UnitTest in {
    val mgr = makeManager()
    val (queue, _) = makeQueue()
    val connId = "conn-unknown"

    mgr ! RegisterConnection(connId, queue)
    val resp = subscribe(mgr, connId, "bogusType")

    resp.result.isLeft shouldBe true
    resp.result.swap.toOption.get should include("Unknown subscription type")
  }

  it should "return true when unsubscribing a valid subscription" taggedAs UnitTest in {
    val mgr = makeManager()
    val (queue, _) = makeQueue()
    val connId = "conn-unsub"

    mgr ! RegisterConnection(connId, queue)
    val subId = subscribe(mgr, connId, "newHeads").result.toOption.get

    val resp = unsubscribe(mgr, connId, subId)
    resp.found shouldBe true
  }

  it should "return false when unsubscribing with wrong connection id" taggedAs UnitTest in {
    val mgr = makeManager()
    val (queue1, _) = makeQueue()
    val (queue2, _) = makeQueue()

    mgr ! RegisterConnection("conn-a", queue1)
    mgr ! RegisterConnection("conn-b", queue2)
    val subId = subscribe(mgr, "conn-a", "newHeads").result.toOption.get

    // conn-b trying to unsubscribe conn-a's subscription
    val resp = unsubscribe(mgr, "conn-b", subId)
    resp.found shouldBe false
  }

  // ── push notifications ─────────────────────────────────────────────────────

  it should "push newHeads notification to subscribed connection on NewBlockImported" taggedAs UnitTest in {
    val (mgr, blockTopic) = makeManagerWithBlockTopic()
    val (queue, source) = makeQueue()
    val connId = "conn-push-newheads"
    val messages = collectN(source, 1)

    mgr ! RegisterConnection(connId, queue)
    subscribe(mgr, connId, "newHeads")

    // Publish via the dedicated block Topic[T]; reaches the Typed messageAdapter
    blockTopic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(NewBlockImported(fixtureBlock))

    val received = Await.result(messages, 5.seconds)
    received should have size 1

    val json = parse(received.head)
    val method = (json \ "method").values.toString
    method shouldBe "eth_subscription"
    val params = json \ "params"
    val number = (params \ "result" \ "number").values.toString
    val hash = (params \ "result" \ "hash").values.toString
    number should startWith("0x")
    hash should startWith("0x")
  }

  // B-245: a fork choice that adopts several blocks publishes each (their logs are delivered), but newHeads announces
  // the head only, as go-ethereum's SetCanonical sends one ChainEvent, for the head
  it should "not push newHeads for a block published as adopted below the head" taggedAs UnitTest in {
    val (mgr, blockTopic) = makeManagerWithBlockTopic()
    val (queue, source) = makeQueue()
    val connId = "conn-push-head-only"
    val messages = collectN(source, 1)

    mgr ! RegisterConnection(connId, queue)
    subscribe(mgr, connId, "newHeads")

    val below = fixtureBlock
    val head = fixtureBlock.copy(header = fixtureBlock.header.copy(number = fixtureBlock.header.number + 1))
    // one publisher: the topic keeps the order, so the first message pushed is the head's or the test fails
    blockTopic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(NewBlockImported(below, head = false))
    blockTopic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(NewBlockImported(head))

    val received = Await.result(messages, 5.seconds)
    val number = (parse(received.head) \ "params" \ "result" \ "number").values.toString
    BigInt(number.drop(2), 16) shouldBe head.header.number.value
  }

  // B-1060: go-ethereum's reorg sends the logs of the blocks it drops with removed=true (oldest block first) before the
  // logs of the chain it adopts; a block that extends the chain tells no removed log
  private def logsReorgSetup(): (
      ActorRef[SubscriptionManager.Command],
      ActorRef[org.apache.pekko.actor.typed.pubsub.Topic.Command[NewBlockImported]],
      Seq[Block],
      Block
  ) =
    val setup = new EphemBlockchainTestSetup {}
    val topic = makeBlockTopic()
    val mgr = testKit.spawn(SubscriptionManager(setup.blockchainReader, makePendingTxTopic(), topic))
    def withLog(block: Block, tag: Int): Block =
      val receipt = LegacyReceipt(
        HashOutcome(ByteString("r")),
        42,
        BloomFilter(ByteString.empty),
        Seq(TxLogEntry(Address(1), Seq(ByteString(1)), ByteString(tag)))
      )
      setup.blockchainWriter.storeReceipts(block.header.hash, Seq(receipt)).commit()
      block
    def sibling(number: Int, salt: Int): Block =
      val b = fixtureBlock.copy(header =
        fixtureBlock.header.copy(
          number = fixtureBlock.header.number + number,
          extraData = ByteString(salt.toByte)
        )
      )
      withLog(b, salt)
    val dropped = Seq(sibling(0, 2), sibling(1, 1)) // oldest first
    val adopted = sibling(2, 3)
    (mgr, topic, dropped, adopted)

  it should "send the logs of the blocks a reorg drops as removed, oldest first, before the new blocks' logs (B-1060)" taggedAs UnitTest in {
    val (mgr, topic, dropped, adopted) = logsReorgSetup()
    val (queue, source) = makeQueue()
    val messages = collectN(source, 3)
    mgr ! RegisterConnection("conn-logs-reorg", queue)
    subscribe(mgr, "conn-logs-reorg", "logs")

    topic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(NewBlockImported(adopted, removed = dropped))

    val results = Await.result(messages, 5.seconds).map(m => parse(m) \ "params" \ "result")
    results.map(r => (r \ "removed").values) shouldBe Seq(true, true, false)
    results.map(r => (r \ "blockHash").values.toString) shouldBe
      (dropped :+ adopted).map(b => "0x" + b.header.hash.value.toHex)
  }

  // B-1068: a head moved back to an ancestor: the dropped blocks' logs as removed, and not the head's again (it was
  // canonical already); newHeads announces the head, as go-ethereum's SetCanonical sends a ChainEvent for it
  it should "send only the removed logs for a head moved back to an ancestor, and announce the head (B-1068)" taggedAs UnitTest in {
    val (mgr, topic, dropped, adopted) = logsReorgSetup()
    val (logsQueue, logsSource) = makeQueue()
    val logMessages = collectN(logsSource, 3)
    mgr ! RegisterConnection("conn-logs-rewind", logsQueue)
    subscribe(mgr, "conn-logs-rewind", "logs")
    val (headsQueue, headsSource) = makeQueue()
    val headMessages = collectN(headsSource, 2)
    mgr ! RegisterConnection("conn-heads-rewind", headsQueue)
    subscribe(mgr, "conn-heads-rewind", "newHeads")

    // the head left on: `adopted`, canonical already, with logs of its own that must not be sent again
    topic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(
      NewBlockImported(adopted, removed = dropped, madeCanonical = false)
    )
    // then a block that extends the chain: its log comes next, so nothing came between
    topic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(NewBlockImported(dropped.last))

    val logs = Await.result(logMessages, 5.seconds).map(m => parse(m) \ "params" \ "result")
    logs.map(r => (r \ "removed").values) shouldBe Seq(true, true, false)
    logs.map(r => (r \ "blockHash").values.toString) shouldBe
      (dropped :+ dropped.last).map(b => "0x" + b.header.hash.value.toHex)
    val heads = Await.result(headMessages, 5.seconds).map(m => parse(m) \ "params" \ "result")
    heads.map(r => (r \ "hash").values.toString) shouldBe
      Seq(adopted, dropped.last).map(b => "0x" + b.header.hash.value.toHex)
  }

  // B-1071: a reorganisation onto stored side blocks, as core-geth's reorg tells it: the removed logs of the old branch,
  // then the side block's logs (rebirth logs, no chain event: no newHeads), then the executed head's logs and newHeads
  it should "send a side block's logs and no newHeads for it, between the removed logs and the head's (B-1071)" taggedAs UnitTest in {
    val (mgr, topic, blocks, side) = logsReorgSetup()
    val (dropped, head) = (blocks.head, blocks.last)
    val (logsQueue, logsSource) = makeQueue()
    val logMessages = collectN(logsSource, 3)
    mgr ! RegisterConnection("conn-logs-side", logsQueue)
    subscribe(mgr, "conn-logs-side", "logs")
    val (headsQueue, headsSource) = makeQueue()
    val headMessages = collectN(headsSource, 1)
    mgr ! RegisterConnection("conn-heads-side", headsQueue)
    subscribe(mgr, "conn-heads-side", "newHeads")

    topic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(
      NewBlockImported(side, head = false, removed = Seq(dropped))
    )
    topic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(NewBlockImported(head))

    val logs = Await.result(logMessages, 5.seconds).map(m => parse(m) \ "params" \ "result")
    logs.map(r => (r \ "removed").values) shouldBe Seq(true, false, false)
    logs.map(r => (r \ "blockHash").values.toString) shouldBe
      Seq(dropped, side, head).map(b => "0x" + b.header.hash.value.toHex)
    // the head only: the first newHeads message is the head's, so none came for the side block
    val heads = Await.result(headMessages, 5.seconds).map(m => parse(m) \ "params" \ "result")
    heads.map(r => (r \ "hash").values.toString) shouldBe Seq("0x" + head.header.hash.value.toHex)
  }

  it should "send no removed logs for a block that extends the chain (B-1060)" taggedAs UnitTest in {
    val (mgr, topic, _, adopted) = logsReorgSetup()
    val (queue, source) = makeQueue()
    val messages = collectN(source, 1)
    mgr ! RegisterConnection("conn-logs-plain", queue)
    subscribe(mgr, "conn-logs-plain", "logs")

    topic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(NewBlockImported(adopted))

    val results = Await.result(messages, 5.seconds).map(m => parse(m) \ "params" \ "result")
    results.map(r => (r \ "removed").values) shouldBe Seq(false)
    // the members of an eth_getLogs entry, blockTimestamp among them (B-1339)
    results.map(r => (r \ "blockTimestamp").values) shouldBe
      Seq("0x" + adopted.header.unixTimestamp.toUnsignedBigInt.toString(16))
  }

  it should "not push newHeads to other connections" taggedAs UnitTest in {
    val (mgr, blockTopic) = makeManagerWithBlockTopic()
    val (queue1, _) = makeQueue()
    val (queue2, source2) = makeQueue()
    val connId1 = "conn-iso-1"
    val connId2 = "conn-iso-2"

    mgr ! RegisterConnection(connId1, queue1)
    mgr ! RegisterConnection(connId2, queue2)

    // Only conn1 subscribes
    subscribe(mgr, connId1, "newHeads")

    blockTopic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(NewBlockImported(fixtureBlock))

    // deliberate: this is a negative isolation test, not a message-arrival wait.
    // We need to give the actor system time to process the Topic.Publish and
    // potentially (incorrectly) route to conn2 before asserting it did not.
    // A probe.expectNoMessage(200.millis) would be equivalent but requires an
    // unused probe allocation.  The stream-based assertion that follows uses a
    // 50ms completionTimeout — the 200ms here ensures that window has expired by
    // the time we build the stream, so any erroneous routing has already happened.
    // FUTURE: replace once SubscriptionManager delivery through preMaterialized
    // queues is made synchronization-point-observable (tracked in CHASE-QUEUE).
    Thread.sleep(200)
    val messages2 = source2.take(1).completionTimeout(50.millis).runWith(Sink.seq)(using mat)
    intercept[Exception](Await.result(messages2, 200.millis))
  }

  // B-1339: newHeads is the header eth_getHeaderByNumber answers, for every fork of both chain families
  private val fork: ByteString = ByteString(Array.fill[Byte](32)(7))
  private val baseKeys = Set(
    "number",
    "hash",
    "parentHash",
    "nonce",
    "mixHash",
    "sha3Uncles",
    "logsBloom",
    "transactionsRoot",
    "stateRoot",
    "receiptsRoot",
    "miner",
    "difficulty",
    "extraData",
    "gasLimit",
    "gasUsed",
    "timestamp"
  )
  private val london = baseKeys + "baseFeePerGas"
  private val shanghai = london + "withdrawalsRoot"
  private val cancun = shanghai ++ Set("blobGasUsed", "excessBlobGas", "parentBeaconBlockRoot")
  private val prague = cancun + "requestsHash"

  private val headerForks: Seq[(String, HeaderExtraFields, Set[String])] = Seq(
    ("a header without a base fee (ETC, and ETH before London)", HeaderExtraFields.HefEmpty, baseKeys),
    ("a header with a base fee alone (London, ETC Olympia)", HeaderExtraFields.HefPostOlympia(7), london),
    ("a Shanghai header", HeaderExtraFields.HefPostShanghai(7, fork), shanghai),
    ("a Cancun header", HeaderExtraFields.HefPostCancun(7, fork, 1, 2, fork), cancun),
    ("a Prague header", HeaderExtraFields.HefPostPrague(7, fork, 1, 2, fork, fork), prague),
    (
      "an Amsterdam header",
      HeaderExtraFields.HefPostAmsterdam(7, fork, 1, 2, fork, fork, fork, 9),
      prague ++ Set("blockAccessListHash", "slotNumber")
    )
  )

  private def newHead(block: Block, params: Option[JValue]): JValue =
    val (mgr, blockTopic) = makeManagerWithBlockTopic()
    val (queue, source) = makeQueue()
    val messages = collectN(source, 1)
    mgr ! RegisterConnection("conn-header", queue)
    subscribe(mgr, "conn-header", "newHeads", params)
    blockTopic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(NewBlockImported(block))
    parse(Await.result(messages, 5.seconds).head) \ "params" \ "result"

  private def keys(value: JValue): Set[String] = value match
    case JObject(fields) => fields.map(_._1).toSet
    case other           => fail(s"not an object: $other")

  headerForks.foreach { case (name, extraFields, expected) =>
    it should s"push newHeads as eth_getHeaderByNumber answers $name (B-1339)" taggedAs UnitTest in {
      given BlockchainConfig = Config.blockchains.blockchainConfig
      val block = fixtureBlock.copy(header = fixtureBlock.header.copy(extraFields = extraFields))
      val byNumber = EthBlocksJsonMethodsImplicits.eth_getHeaderByNumber.encodeJson(
        EthBlocksService.HeaderByNumberResponse(Some(BlockResponse(block.header, None, pendingBlock = false)))
      )

      val pushed = newHead(block, None)

      keys(pushed) shouldBe expected
      // compared as it goes on the wire, which is what a client reads
      pushed shouldBe parse(compact(render(byNumber)))
      (pushed \ "miner").values shouldBe "0x" + block.header.beneficiary.toHex
    }
  }

  it should "add the transaction hashes to newHeads only where includeTransactions asks for them" taggedAs UnitTest in {
    val pushed = newHead(fixtureBlock, Some(JObject("includeTransactions" -> JBool(true))))

    keys(pushed) shouldBe baseKeys + "transactions"
    (pushed \ "transactions").children.map(_.values) shouldBe
      fixtureBlock.body.transactionList.map(tx => "0x" + tx.hash.toHex)
  }
