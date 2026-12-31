package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.implicits.global

import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.engine.EngineCall
import com.chipprbots.ethereum.crypto.sha256
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostPrague
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.jsonrpc.FilterManager.TxLog
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ForkTimestamps
import com.chipprbots.ethereum.vm.AmsterdamGas

/** What the tools say of a proof-of-stake chain: what is settled, the fees that are burnt, withdrawals, the limits in
  * force, and the transfers of ether the protocol logs (B-1301).
  */
class McpProofOfStakeSpec extends AnyFlatSpec with Matchers:

  private val zero = ByteString(new Array[Byte](32))
  private val noRequests = ByteString(sha256(Array.emptyByteArray))
  private val someone = Address(BigInt("22" * 20, 16))
  private val other = Address(BigInt("33" * 20, 16))

  private val prague = McpTestConfigs.eth.copy(forkTimestamps =
    McpTestConfigs.eth.forkTimestamps
      .copy(shanghaiTimestamp = Some(0), cancunTimestamp = Some(0), pragueTimestamp = Some(0))
  )
  private val amsterdam =
    prague.copy(forkTimestamps = prague.forkTimestamps.copy(osakaTimestamp = Some(0), amsterdamTimestamp = Some(0)))

  private def stakeHeader(
      number: Int,
      baseFee: BigInt = 8,
      blobGas: BigInt = 0,
      requests: ByteString = noRequests
  ): BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(number),
      difficulty = Difficulty.Zero,
      gasUsed = GasAmount(1000),
      unixTimestamp = Timestamp(System.currentTimeMillis() / 1000 - 13),
      extraFields = HefPostPrague(baseFee, zero, blobGas, 0, zero, requests)
    )

  private class Node(
      block: Block,
      config: BlockchainConfig = prague,
      facts: McpNodeFacts = McpNodeFacts.Off,
      paid: Option[BigInt] = None
  ) extends EphemBlockchainTestSetup:
    blockchainWriter.storeBlock(block).commit()
    paid.foreach { gas =>
      val receipt = LegacyReceipt(SuccessOutcome, gas, BloomFilter(ByteString.empty), Nil)
      blockchainWriter.storeReceipts(block.header.hash, Seq(receipt)).commit()
    }
    storagesInstance.storages.appStateStorage
      .putBestBlockInfo(BlockInfo(block.header.hash.value, block.header.number.value))
      .commit()
    val deps: McpDependencies = McpDependencies(
      peerManager = null,
      syncController = null,
      blockchainReader = blockchainReader,
      blockchainConfig = config,
      nodeStatusHolder = new AtomicReference(null),
      transactionMappingStorage = storagesInstance.storages.transactionMappingStorage,
      scheduler = null,
      facts = facts
    )
    def block(asked: String): McpAnswer =
      GetBlockTool.execute(Some(JObject("block" -> JString(asked))), deps).unsafeRunSync()
    def refused(asked: String): McpToolError = the[McpToolError].thrownBy(block(asked))

  /** The structured half, once it is seen to have every explanation of the text: a client may show either alone. */
  private def json(a: McpAnswer): JObject =
    val half = a.structured.getOrElse(fail("no structured answer"))
    alike(a.text, half)
    half

  private def alike(text: String, half: JValue): Unit =
    val told = half.fold(List.empty[String]) {
      case (all, JString(v)) => v.toLowerCase :: all
      case (all, _)          => all
    }
    val prose = """(?<!\w)[A-Za-z][A-Za-z']*(?:,? [A-Za-z][A-Za-z']*){2,}""".r.findAllIn(text).toList
    // words for what the structure has as a field, or lacks one of and notes why
    val labels = Set("Consensus Layer Requests", "blocks behind the head, hash", "ETH in all", "base fee unknown")
    prose.filterNot(p => labels.contains(p) || told.exists(_.contains(p.toLowerCase))) shouldBe empty

  private def empty(h: BlockHeader, withdrawals: Int = 0): Block =
    val paid = (0 until withdrawals).map(n => Withdrawal(1000 + n, 70 + n, someone, 18000000))
    Block(h, BlockBody(Nil, Nil, Some(paid)))

  "get_block" should "answer for safe and finalized as the consensus client named them" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val head = empty(stakeHeader(100))
    val safe = stakeHeader(69)
    val named = McpNodeFacts(checkpoints = () => Checkpoints(Some(safe), None))
    val node = new Node(head, facts = named)
    node.block(" Safe").text should startWith("Block #69:")
    json(node.block("safe")) \ "hash" shouldBe JString(McpNodeReads.hex(safe.hash.value))
    val none = node.refused("finalized")
    none.code shouldBe McpErrorCode.NotSynced
    none.getMessage should include("the finalized block is not known")
    none.next should include("mcp_sync_status")
  }

  it should "say on proof of work that there is no such block" taggedAs (UnitTest, RPCTest) in {
    val block = Fixtures.Blocks.ValidBlock.block
    val node = new Node(block, config = McpTestConfigs.etc)
    val none = node.refused("finalized")
    none.code shouldBe McpErrorCode.InvalidInput
    none.getMessage shouldBe "there is no finalized block: the chain is proof of work, and has none"
    val out = node.block("latest")
    out.text should include(s"Difficulty: ${block.header.difficulty}\n  Total Difficulty: ")
    out.text should include("Burnt Fees: none, the block has no base fee: its miner gets the fees whole")
    (out.text should not).include("Withdrawals")
    json(out) \ "proofOfStake" shouldBe JNothing
  }

  it should "add up the burnt fees, by the gas that was paid for" taggedAs (UnitTest, RPCTest) in {
    // two blobs at the lowest price, 1 wei a gas
    val block = empty(stakeHeader(100, blobGas = 262144))
    val before = new Node(block).block("latest")
    before.text should include("Burnt Fees: 270144 wei (0.000000000000270144 ETH): base fee 8000 wei, for 1000 gas")
    before.text should include("blobs 262144 wei")
    json(before) \ "burntFees" \ "totalWei" shouldBe JString("270144")
    // from Amsterdam on the header's gas is not what was paid for: the receipts say that
    val after = new Node(block, config = amsterdam, paid = Some(1500)).block("latest")
    json(after) \ "burntFees" \ "baseFeeWei" shouldBe JString("12000")
    after.text should include("The transactions paid for 1500 gas in all. The block's gas used, 1000, is another")
    val unknown = new Node(block, config = amsterdam).block("latest")
    unknown.text should include("Burnt Fees: unknown: base fee unknown; blobs 262144 wei")
    unknown.text should include("does not hold the block's receipts")
    json(unknown) \ "burntFees" \ "totalWei" shouldBe JNothing
    json(unknown) \ "burntFees" \ "blobFeeWei" shouldBe JString("262144")
  }

  it should "say where the base fee goes on a chain that burns none" taggedAs (UnitTest, RPCTest) in {
    val header = Fixtures.Blocks.ValidBlock.header.copy(
      gasUsed = GasAmount(1000),
      extraFields = BlockHeader.HeaderExtraFields.HefPostOlympia(7)
    )
    val etc = McpTestConfigs.etc.copy(treasuryAddress = other)
    val out = new Node(Block(header, BlockBody.empty), config = etc).block("latest")
    out.text should include(s"none, this chain gives the base fee to its treasury $other (ECIP-1111): 7000 wei")
    json(out) \ "burntFees" \ "totalWei" shouldBe JString("0")
    json(out) \ "burntFees" \ "toTreasuryWei" shouldBe JString("7000")
    val free = header.copy(extraFields = BlockHeader.HeaderExtraFields.HefPostOlympia(0))
    new Node(Block(free, BlockBody.empty), config = McpTestConfigs.etc).block("latest").text should
      include("Burnt Fees: none, the base fee is held at 0, and this chain has no treasury to give one to")
  }

  it should "list the withdrawals, and say whether there were requests" taggedAs (UnitTest, RPCTest) in {
    val out = new Node(empty(stakeHeader(100), withdrawals = 16)).block("latest")
    out.text should include("Withdrawals: 16, 0.288 ETH in all\n")
    out.text should include(s"validator 85 to $someone: 0.018 ETH")
    out.text should include("Consensus Layer Requests: none")
    val listed = json(out) \ "withdrawals"
    listed \ "count" shouldBe JInt(16)
    listed \ "totalWei" shouldBe JString("288000000000000000")
    (listed \ "listed").children.size shouldBe 16
    (listed \ "listed")(0) \ "amountWei" shouldBe JString("18000000000000000")
    val many = new Node(empty(stakeHeader(100, requests = zero), withdrawals = 20)).block("latest")
    many.text should include("4 more withdrawals are not listed")
    many.text should include(s"Consensus Layer Requests: some, hash ${McpNodeReads.hex(zero)}")
    json(many) \ "consensusRequests" \ "any" shouldBe JBool(true)
    json(many) \ "consensusRequests" \ "requestsHash" shouldBe JString(McpNodeReads.hex(zero))
  }

  it should "say why a block of proof of stake has no difficulty" taggedAs (UnitTest, RPCTest) in {
    val out = new Node(empty(stakeHeader(100))).block("latest")
    out.text should include("Difficulty: none, the block is of proof of stake")
    (out.text should not).include("Difficulty: 0")
    json(out) \ "difficulty" shouldBe JString("0")
    json(out) \ "proofOfStake" shouldBe JBool(true)
  }

  "Finality" should "tell the safe and finalized blocks and the consensus client's last word" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val now = java.time.Instant.parse("2026-12-30T21:31:36Z")
    val facts = McpNodeFacts(
      checkpoints = () => Checkpoints(Some(stakeHeader(69)), Some(stakeHeader(37))),
      lastForkchoice = () => Some(EngineCall(now.toEpochMilli - 5000, "VALID"))
    )
    val deps = new Node(empty(stakeHeader(100)), facts = facts).deps
    val told = Finality(deps, HeadView(deps), now)
    told.text should include("Safe Block: 69, 31 blocks behind the head, hash 0x")
    told.text should include("Finalized Block: 37, 63 blocks behind the head, hash 0x")
    told.text should include("Consensus Client: last spoke 5 s ago (engine_forkchoiceUpdated, answered VALID)")
    told.json \ "consensusClient" \ "secondsAgo" shouldBe JInt(5)
    told.json \ "finalized" \ "blocksBehindHead" shouldBe JInt(63)
    told.json \ "consensusClient" \ "status" shouldBe JString("VALID")
    told.notes shouldBe empty
    alike(told.text, told.json)
  }

  it should "tell what is not known from what there is none of" taggedAs (UnitTest, RPCTest) in {
    val deps = new Node(empty(stakeHeader(100))).deps
    val silent = Finality(deps, HeadView(deps))
    silent.text should include("Finalized Block: not known: the consensus client has named none since the node started")
    silent.text should include("Consensus Client: has not called since the node started")
    silent.notes.head should include("has not called since the node started")
    val work = Finality(deps.copy(blockchainConfig = McpTestConfigs.etc), HeadView(deps))
    work.text should include("Finality: none, the chain is proof of work: it has no safe or finalized block")
    work.json \ "kind" shouldBe JString("none")
    alike(work.text, work.json)
    // Ethereum's rules, and no merge in the configuration
    val unmerged = McpTestConfigs.eth.copy(forkTimestamps = ForkTimestamps())
    Finality(deps.copy(blockchainConfig = unmerged), HeadView(deps)) shouldBe Finality.ProofOfWork
    Finality(deps.copy(blockchainConfig = unmerged.copy(terminalTotalDifficulty = Some(17))), HeadView(deps)) shouldBe
      a[Finality.ProofOfStake]
    alike(silent.text, JArray(silent.json :: silent.notes.map(JString(_))))
  }

  "The chain's configuration" should "be the one in force at the best block" taggedAs (UnitTest, RPCTest) in {
    val limited = amsterdam.copy(maxCodeSize = Some(24576))
    val deps = new Node(empty(stakeHeader(100)), config = limited).deps
    val out = GetChainConfigTool.execute(deps).unsafeRunSync()
    out should include("Max Code Size: 65536 bytes (a fork changed it: it was 24576 bytes)")
    out should include("Max Init Code Size: 131072 bytes")
    val before = deps.copy(blockchainConfig = prague.copy(maxCodeSize = Some(24576)))
    val old = GetChainConfigTool.execute(before).unsafeRunSync()
    old should include("Max Code Size: 24576 bytes\n  Max Init Code Size: 49152 bytes")
    val resource = NodeConfigResource.read(deps)(using org.apache.pekko.util.Timeout.zero).unsafeRunSync()
    resource \ "maxCodeSize" shouldBe JInt(65536)
    resource \ "maxInitCodeSize" shouldBe JInt(131072)
  }

  "A network of its own" should "be told by its chain id" taggedAs (UnitTest, RPCTest) in {
    val config = prague.copy(chainId = ChainId(702633016))
    val named = new Node(empty(stakeHeader(1)), config = config, facts = McpNodeFacts(network = Some("hive"))).deps
    McpNodeReads.networkLabel(named) shouldBe "hive (chain id 702633016)"
    McpNodeReads.networkLabel(named.copy(facts = McpNodeFacts.Off)) shouldBe "Chain 702633016"
    GetChainConfigTool.execute(named).unsafeRunSync() should include("Network: hive (chain id 702633016)\n")
  }

  "An ether transfer" should "not be taken for a token's" taggedAs (UnitTest, RPCTest) in {
    val log = AmsterdamGas.transferLog(someone, other, UInt256(BigInt("1500000000000000000")))
    val token = log.copy(loggerAddress = Address(77))
    val activity = TokenActivity.of(Seq(log, token), 3)
    // no contract is asked what the system address calls itself
    activity.asked shouldBe Vector(Address(77) -> true)
    val text = TokenActivity.text(activity, Map.empty)
    text should include(
      s"log 3: ether transfer of 1500000000000000000 wei (1.5 ETH), from $someone to $other"
    )
    text should include("log 4: ERC-20 transfer of")
    val event = (TokenActivity.json(activity, Map.empty) \ "events")(0)
    event \ "event" shouldBe JString("EtherTransfer")
    event \ "amountWei" shouldBe JString("1500000000000000000")
    event \ "token" shouldBe JNothing
    TokenActivity.notes(activity, Map.empty).head should include("logged by the protocol itself (EIP-7708")
    val alone = TokenActivity.notes(TokenActivity.of(Seq(log), 0), Map.empty)
    alone.size shouldBe 1
    (alone.mkString should not).include("decimals")
  }

  "get_logs" should "say of an ether transfer what it is" taggedAs (UnitTest, RPCTest) in {
    val log = AmsterdamGas.transferLog(someone, other, UInt256(5))
    val shown = GetLogsTool.shown(
      TxLog(0, 0, zero, zero, 1, log.loggerAddress, log.data, log.logTopics),
      Some(McpAbi.signature("Transfer(address indexed from, address indexed to, uint256 value)"))
    )
    shown.entry.text should include(s"an ether transfer: 5 wei (0.000000000000000005 ETH) from $someone to $other")
    shown.entry.json \ "etherTransfer" \ "amountWei" shouldBe JString("5")
    shown.entry.json \ "args" \ "value" shouldBe JString("5")
    shown.notes.mkString should include("the protocol's own (EIP-7708)")
  }
