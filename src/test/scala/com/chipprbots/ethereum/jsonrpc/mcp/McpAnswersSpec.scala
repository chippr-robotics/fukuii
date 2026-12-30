package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.compact
import org.json4s.native.JsonMethods.parse
import org.json4s.native.JsonMethods.render
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.crypto.generateKeyPair
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation
import com.chipprbots.ethereum.db.storage.pathstate.StateBusy
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ephemery.ManualClock
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.*
import com.chipprbots.ethereum.jsonrpc.EthFilterService.Filter
import com.chipprbots.ethereum.jsonrpc.EthInfoService.CallRequest
import com.chipprbots.ethereum.jsonrpc.FilterManager.TxLog
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.McpJsonMethodsImplicits
import com.chipprbots.ethereum.jsonrpc.McpService
import com.chipprbots.ethereum.jsonrpc.McpService.McpResourcesReadRequest
import com.chipprbots.ethereum.jsonrpc.McpService.McpToolsCallRequest
import com.chipprbots.ethereum.jsonrpc.McpService.McpToolsListRequest
import com.chipprbots.ethereum.jsonrpc.ServiceResponse
import com.chipprbots.ethereum.jsonrpc.TxFailure
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.PendingTransaction
import com.chipprbots.ethereum.utils.BlockchainConfig

/** What `tools/call` answers, text and structure, over one stored block of 25 token transfers (B-1288). */
class McpAnswersSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers:

  private val token = Address(BigInt("aa" * 20, 16))
  private val Head = 21000000
  private val Transfers = 25

  private def word(n: BigInt): ByteString = McpAbi.word(n)
  private val transfer = McpAbi.signature("Transfer(address,address,uint256)").hash
  private def moved(n: Int): TxLogEntry =
    TxLogEntry(token, Seq(transfer, word(BigInt("11" * 20, 16)), word(BigInt("22" * 20, 16) + n)), word(1500000 + n))

  private object Store extends EphemBlockchainTestSetup:
    private val keys = generateKeyPair(secureRandom)
    val holder: Address = Address(BigInt("33" * 20, 16))
    private val world = InMemoryWorldStateProxy.persistState(
      InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        scratchState,
        (_: BigInt) => None,
        UInt256.Zero,
        ByteString(MerklePatriciaTrie.EmptyRootHash),
        noEmptyAccounts = true,
        ethCompatibleStorage = true
      ).saveAccount(holder, Account(UInt256(7), UInt256(BigInt("1234567890123456789012"))))
    )
    val signed: Seq[SignedTransaction] = (0 until Transfers).map { n =>
      val call = ByteString(Hex.decode("a9059cbb")) ++ word(BigInt("22" * 20, 16) + n) ++ word(1500000 + n)
      val tx = LegacyTransaction(n, GasPrice(1000000000), GasAmount(65000), Some(token), 0, call)
      SignedTransaction.sign(tx, keys, Some(BigInt(61)))
    }
    val block: Block = Block(
      Fixtures.Blocks.ValidBlock.header
        .copy(number = BlockNumber(Head), stateRoot = TrieRoot(world.stateRootHash)),
      BlockBody(signed, Nil)
    )
    private val receipts = signed.indices.map { n =>
      LegacyReceipt(SuccessOutcome, BigInt(51000) * (n + 1), BloomFilter(ByteString.empty), Seq(moved(n)))
    }
    holdState(block, receipts = receipts)
    signed.zipWithIndex.foreach { (stx, i) =>
      storagesInstance.storages.transactionMappingStorage
        .put(stx.hash.value, TransactionLocation(block.header.hash.value, i))
        .commit()
    }

  private object Rpc extends McpRpc:
    private def ok[A](a: A): ServiceResponse[A] = IO.pure(Right(a))
    def refusal(method: String): Option[JsonRpcError] = None
    def pool: IO[Seq[PendingTransaction]] = IO.pure(Nil)
    def gasPrice: ServiceResponse[BigInt] = ok(BigInt(2500000000L))
    def priorityFee: ServiceResponse[BigInt] = ok(BigInt(1500000000L))
    def nextBaseFee: ServiceResponse[BigInt] = ok(BigInt(0))
    def blobBaseFee: ServiceResponse[BigInt] = ok(BigInt(7))
    def feeHistory(request: FeeHistoryRequest): ServiceResponse[FeeHistoryResponse] =
      ok(FeeHistoryResponse(0, Nil, Seq(0.25, 0.75), None, Nil, Nil))
    def logs(filter: Filter): ServiceResponse[Seq[TxLog]] = ok(Store.signed.indices.map { n =>
      val l = moved(n)
      TxLog(n, n, Store.signed(n).hash.value, Store.block.header.hash.value, Head, token, l.data, l.logTopics)
    })
    def call(request: CallRequest): IO[Either[CallFailure, ByteString]] = IO.pure(Right(word(6)))
    def estimateGas(request: CallRequest): IO[Either[CallFailure, BigInt]] = IO.pure(Right(BigInt(50000)))
    def failureOf(txHash: ByteString): ServiceResponse[TxFailure] =
      IO.pure(Left(JsonRpcError.LogicError("not asked here")))
    def tokenFacts(tokens: Vector[(Address, Boolean)], block: ByteString): IO[Map[Address, TokenFacts]] =
      IO.pure(Map.empty)
    def authority(authorization: SetCodeAuthorization): Option[Address] = None

  private def reporting(status: SyncProtocol.Status): Behavior[SyncController.Command] = Behaviors.receiveMessage {
    case SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo)) =>
      replyTo ! status
      Behaviors.same
    case _ => Behaviors.same
  }
  private val noPeers: Behavior[PeerManagerActor.Command] = Behaviors.receiveMessage {
    case PeerManagerActor.GetPeersCmd(replyTo) =>
      replyTo ! PeerManagerActor.Peers(Map.empty)
      Behaviors.same
    case _ => Behaviors.same
  }

  private val notMining = MiningFacts(
    enabled = true,
    builtIn = true,
    builtInRunning = false,
    coinbase = Some(token),
    externalAt = None,
    activeFor = 5.seconds,
    hashRates = Nil,
    blocksFound = 0,
    lastFoundAt = None,
    staleSolutions = 0,
    dag = None
  )

  private def node(
      status: SyncProtocol.Status = SyncProtocol.Status.SyncDone,
      config: BlockchainConfig = McpTestConfigs.etc,
      reader: BlockchainReader = Store.blockchainReader,
      activity: Option[ChainActivity] = None
  ): McpService = new McpService(
    testKit.spawn(noPeers),
    testKit.spawn(reporting(status)),
    reader,
    config,
    new AtomicReference(),
    Store.storagesInstance.storages.transactionMappingStorage,
    rpc = Rpc,
    facts = McpNodeFacts(mining = () => Some(notMining), activity = activity)
  )(using system.scheduler)
  private lazy val service = node()

  private def call(tool: String, args: (String, JValue)*): JValue = callOn(service)(tool, args*)

  private def callOn(node: McpService)(tool: String, args: (String, JValue)*): JValue =
    node
      .toolsCall(McpToolsCallRequest(tool, Some(JObject(args.toList))))
      // as a client reads it: a member that is not there is not written
      .map(_.map(a => parse(compact(render(McpJsonMethodsImplicits.mcpToolsCallCodec.encodeJson(a))))))
      .unsafeRunSync()
      .toOption
      .get

  private def size(json: JValue): Int = compact(render(json)).length

  private def account: JValue = call("get_account", "address" -> JString(Store.holder.toString))
  private def oneTransfer: JValue =
    call("get_transaction", "hash" -> JString(McpNodeReads.hex(Store.signed(3).hash.value)))
  private def listedBlock: JValue = call("get_block", "transactions" -> JBool(true))
  private def transfers: JValue = call(
    "get_logs",
    "event" -> JString("Transfer(address indexed from, address indexed to, uint256 value)"),
    "from_block" -> JInt(Head)
  )
  private def contractCall: JValue =
    call("call_contract", "to" -> JString(token.toString), "function" -> JString("decimals()(uint8)"))

  /** One answer of each tool that has a structured form, by name. */
  private lazy val structured: Map[String, JValue] = Map(
    "mcp_node_status" -> call("mcp_node_status"),
    "mcp_sync_status" -> call("mcp_sync_status"),
    "mcp_mining_status" -> call("mcp_mining_status"),
    "get_account" -> account,
    "get_transaction" -> oneTransfer,
    "get_block" -> listedBlock,
    "get_gas_price" -> call("get_gas_price"),
    "get_logs" -> transfers,
    "call_contract" -> contractCall
  )

  private def listed: Map[String, JValue] =
    val answer = McpJsonMethodsImplicits.mcpToolsListCodec.encodeJson(
      service.toolsList(McpToolsListRequest()).unsafeRunSync().toOption.get
    )
    (answer \ "tools").children.map(t => (t \ "name").values.toString -> t).toMap

  /** What of `value` the schema does not allow: the keywords our own schemas use, and any other is a fault of the test.
    */
  private def faults(schema: JValue, value: JValue, at: String = "$"): List[String] =
    val JObject(keywords) = schema: @unchecked
    keywords.flatMap {
      case ("description", _) => Nil
      case ("type", types) =>
        val allowed = types match
          case JArray(ts) => ts.map(_.values.toString)
          case t          => List(t.values.toString)
        val is = value match
          case _: JObject => "object"
          case _: JArray  => "array"
          case _: JString => "string"
          case _: JInt    => "integer"
          case _: JBool   => "boolean"
          case other      => other.getClass.getSimpleName
        if allowed.contains(is) then Nil else List(s"$at is $is, not ${allowed.mkString("/")}")
      case ("properties", JObject(ps)) =>
        // stricter than JSON schema: what is not declared is a fault too
        val declared = ps.toMap
        value match
          case JObject(fields) =>
            fields.flatMap((k, v) => declared.get(k).fold(List(s"$at.$k is not declared"))(faults(_, v, s"$at.$k")))
          case _ => Nil
      case ("required", JArray(names)) =>
        names.map(_.values.toString).filter(n => value \ n == JNothing).map(n => s"$at lacks $n")
      case ("items", of) => value.children.zipWithIndex.flatMap((v, i) => faults(of, v, s"$at[$i]"))
      case ("anyOf", JArray(options)) =>
        if options.exists(o => faults(o, value, at).isEmpty) then Nil else List(s"$at is none of anyOf")
      case (other, _) => List(s"the test does not know $other")
    }

  /** Every value of `json`, itself included. */
  private def all(json: JValue): List[JValue] = json :: json.children.flatMap(all)

  private val MaxExact = (BigInt(1) << 53) - 1

  "A structured answer" should {
    "be an object with exact values, and say the block it was read at" taggedAs (UnitTest, RPCTest) in {
      structured.foreach { (tool, answer) =>
        withClue(s"$tool: ${compact(render(answer))}\n") {
          answer \ "isError" shouldBe JNothing
          val json = answer \ "structuredContent"
          json shouldBe a[JObject]
          all(json).foreach {
            case _: JDouble | _: JDecimal => fail("a number that a reader may round")
            case JInt(n)                  => n.abs should be <= MaxExact
            case JString(s)               => HiddenText.noneIn(s)
            case _                        => ()
          }
          val at = if tool == "get_block" then json else json \ "at"
          at \ "number" shouldBe JInt(Head)
          at \ "hash" shouldBe JString(McpNodeReads.hex(Store.block.header.hash.value))
        }
      }
    }

    "match the tool's schema, an error too" taggedAs (UnitTest, RPCTest) in {
      val schemas = listed.collect { case (name, t) if t \ "outputSchema" != JNothing => name -> t \ "outputSchema" }
      schemas.keySet shouldBe Set("get_account", "get_gas_price", "mcp_sync_status", "call_contract")
      val refused = Seq(
        "get_account" -> call("get_account", "address" -> JString("0x12")),
        "get_gas_price" -> call("get_gas_price", "x" -> JInt(1)),
        "mcp_sync_status" -> call("mcp_sync_status", "x" -> JInt(1)),
        "call_contract" -> call("call_contract", "to" -> JString("0x12"))
      )
      refused.foreach((_, e) => e \ "isError" shouldBe JBool(true))
      schemas.foreach { (tool, schema) =>
        schema \ "type" shouldBe JString("object")
        for answer <- structured(tool) +: refused.collect { case (`tool`, e) => e } do
          withClue(s"$tool: ")(faults(schema, answer \ "structuredContent") shouldBe empty)
        // the checker finds faults
        faults(schema, JObject("x" -> JInt(1))) should not be empty
      }
    }

    "match the schema in every state of the node" taggedAs (UnitTest, RPCTest) in {
      import SyncProtocol.Status.*
      val clock = new ManualClock(java.time.Instant.parse("2026-12-29T00:00:00Z"))
      val activity = new ChainActivity(clock)
      activity.sampled(100)
      (1 to 12).foreach { n =>
        clock.advance(java.time.Duration.ofSeconds(60))
        activity.sampled(100 + n * 50)
      }
      val snap = Syncing(1, Progress(100, 25000000), Some(Progress(5, 787000000)))
      val answers = Seq(
        "mcp_sync_status" -> callOn(node(snap, activity = Some(activity)))("mcp_sync_status"),
        "mcp_sync_status" -> callOn(node(Stopped(HiddenText.In("no peers"))))("mcp_sync_status"),
        "mcp_sync_status" -> callOn(node(NotSyncing))("mcp_sync_status"),
        "get_gas_price" -> callOn(node(config = McpTestConfigs.eth))("get_gas_price"),
        "get_account" -> call("get_account", "address" -> JString("0x" + "44" * 20)),
        "call_contract" -> call("call_contract", "to" -> JString(token.toString)),
        "call_contract" -> call(
          "call_contract",
          "to" -> JString(token.toString),
          "function" -> JString("f()(uint256,uint256)"),
          "block" -> JInt(Head)
        )
      )
      answers.foreach { (tool, answer) =>
        withClue(s"$tool: ${compact(render(answer))}\n") {
          answer \ "isError" shouldBe JNothing
          faults(listed(tool) \ "outputSchema", answer \ "structuredContent") shouldBe empty
        }
      }
      val syncing = answers.head._2 \ "structuredContent"
      syncing \ "speed" \ "blocksPerMinute" shouldBe JString("50.0")
      syncing \ "stateNodes" \ "target" shouldBe JInt(787000000)
      HiddenText.noneIn((answers(1)._2 \ "structuredContent" \ "reason").values.toString)
      answers(3)._2 \ "structuredContent" \ "blobBaseFeeWei" shouldBe JString("7")
      answers(4)._2 \ "structuredContent" \ "exists" shouldBe JBool(false)
      (answers(6)._2 \ "structuredContent" \ "undecoded").values.toString should include("ends too early")
    }

    "say what the text says" taggedAs (UnitTest, RPCTest) in {
      def text(a: JValue): String = ((a \ "content").children.head \ "text").values.toString
      account \ "structuredContent" \ "balanceWei" shouldBe JString("1234567890123456789012")
      text(account) should include("1234.567890123456789012")
      text(account) should include("Block Hash: " + McpNodeReads.hex(Store.block.header.hash.value))
      val tx = oneTransfer \ "structuredContent"
      val event = (tx \ "tokenActivity" \ "events").children.head
      event \ "amount" shouldBe JString("1500003")
      // its number in the block: three transactions before it made a log each
      event \ "logIndex" shouldBe JInt(3)
      text(oneTransfer) should include("log 3: ERC-20 transfer of 1500003")
      val logs = transfers \ "structuredContent"
      (logs \ "logs").children.size shouldBe Transfers
      logs \ "complete" shouldBe JBool(true)
      (logs \ "logs").children.head \ "args" \ "value" shouldBe JString("1500024")
      (listedBlock \ "structuredContent" \ "transactions").children.size shouldBe Transfers
    }

    "say that there is no such block, or transaction, without an error" taggedAs (UnitTest, RPCTest) in {
      for answer <- Seq(
          call("get_block", "block" -> JString("5")),
          call("get_transaction", "hash" -> JString("0x" + "00" * 32))
        )
      do
        answer \ "isError" shouldBe JNothing
        answer \ "structuredContent" \ "found" shouldBe JBool(false)
    }

    "not say more than it needs to" taggedAs (UnitTest, RPCTest) in {
      val sizes = Seq(
        "mcp_node_status" -> structured("mcp_node_status") -> 2500,
        "get_account" -> account -> 1500,
        "get_transaction" -> oneTransfer -> 3000,
        "get_block, 25 transactions" -> listedBlock -> 15000,
        "get_logs, 25 transfers" -> transfers -> 17000,
        "tools/list" -> JArray(listed.values.toList) -> 26000
      )
      sizes.foreach { case ((what, json), most) =>
        info(s"$what: ${size(json)} characters")
        withClue(what)(size(json) should be < most)
      }
    }
  }

  /** The store with a state that another thread is moving. */
  private object Moving
      extends BlockchainReader(
        Store.storagesInstance.storages.blockHeadersStorage,
        Store.storagesInstance.storages.blockBodiesStorage,
        Store.storagesInstance.storages.blockNumberMappingStorage,
        Store.storagesInstance.storages.receiptStorage,
        Store.storagesInstance.storages.appStateStorage,
        Store.storagesInstance.storages.chainWeightStorage,
        Store.storagesInstance.storages.blockAccessListStorage
      ):
    override def accountAt(header: BlockHeader, address: Address): Option[Account] =
      throw new StateBusy("import", "the head moves")

  "A state that cannot be read now" should {
    "be BUSY of the tool, and keep its JSON-RPC code of the resource" taggedAs (UnitTest, RPCTest) in {
      val busy = node(reader = Moving)
      val holder = Store.holder.toString
      callOn(busy)("get_account", "address" -> JString(holder)) \ "structuredContent" \ "code" shouldBe JString("BUSY")
      // it goes through to the controller, which answers it as StateRead.unavailable says: not as an internal error
      a[StateBusy] should be thrownBy
        busy.resourcesRead(McpResourcesReadRequest(s"fukuii://account/$holder")).unsafeRunSync()
    }
  }

  "A failed call" should {
    "carry its code in text and structure, and no exception's message" taggedAs (UnitTest, RPCTest) in {
      val bad = call("get_account", "address" -> JString("0x12"))
      bad \ "structuredContent" \ "code" shouldBe JString("INVALID_INPUT")
      ((bad \ "content").children.head \ "text").values.toString should startWith(
        "Error INVALID_INPUT: not an address: 0x12"
      )
      // no block of that number: the call has nothing to run on
      call(
        "call_contract",
        "to" -> JString(token.toString),
        "block" -> JString("5")
      ) \ "structuredContent" \ "code" shouldBe
        JString("NOT_FOUND")
    }
  }
