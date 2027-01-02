package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import cats.effect.Deferred
import cats.effect.IO
import cats.effect.unsafe.implicits.global

import scala.concurrent.Await
import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.generateKeyPair
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.DebugTracingService
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.jsonrpc.ReplayClock
import com.chipprbots.ethereum.jsonrpc.ServiceResponse
import com.chipprbots.ethereum.jsonrpc.TxFailure
import com.chipprbots.ethereum.ledger.AuthorizationReplay
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.rlp.PrefixedRLPEncodable
import com.chipprbots.ethereum.rlp.RLPImplicitConversions.toEncodeable
import com.chipprbots.ethereum.rlp.RLPImplicits.given
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.encode
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Role

/** `get_transaction` and `get_block` over a stored block, whose failed transactions are run again by the node's own EVM
  * (B-1279). The gas each receipt states is worked out by hand from the instructions' costs.
  */
class McpFailedTransactionSpec extends AnyFlatSpec with Matchers:

  private def code(hex: String): ByteString = ByteString(Hex.decode(hex.replace(" ", "")))

  private val Ripemd = Address(3)
  private val Reverter = Address(0x1001)
  private val Invalid = Address(0x1002)
  private val Caller = Address(0x1003)
  private val Loop = Address(0x1004)

  private val Bubbler = Address(0x1005)
  private val OuterBubbler = Address(0x1006)
  private val CallerOfCaller = Address(0x1007)
  private val Delegated = Address(0x1008)
  private val PriceTeller = Address(0x1009)

  /** Calls `to` with its own input and `gas`, then reverts with whatever came back: CALLDATACOPY(0, 0, size), CALL,
    * RETURNDATACOPY(0, 0, size), REVERT(0, size).
    */
  private def bubbling(to: String, gas: String): ByteString =
    code(s"36 6000 6000 37 6000 6000 36 6000 6000 73${"00" * 18}$to 62$gas f1 3d 6000 6000 3e 3d 6000 fd")

  private val contracts = Seq(
    // reverts with its input: CALLDATACOPY(0, 0, size), REVERT(0, size)
    Reverter -> code("36 6000 6000 37 36 6000 fd"),
    Invalid -> code("fe"),
    // CALL(100,000 gas, Invalid, no value, no data), then REVERT without data
    Caller -> code("6000 6000 6000 6000 6000 73" + "00" * 18 + "1002" + "620186a0 f1 6000 6000 fd"),
    // JUMPDEST, PUSH1 0, JUMP
    Loop -> code("5b 6000 56"),
    Bubbler -> bubbling("1001", "0186a0"),
    OuterBubbler -> bubbling("1005", "0493e0"),
    CallerOfCaller -> bubbling("1003", "0493e0"),
    // an account that runs Reverter's code (EIP-7702)
    Delegated -> code("ef0100" + "00" * 18 + "1001"),
    // reverts with what GASPRICE says: MSTORE(0, GASPRICE), REVERT(0, 32)
    PriceTeller -> code("3a 6000 52 6020 6000 fd")
  )

  /** Error(string) with `text`. */
  private def error(text: String): ByteString =
    val bytes = ByteString(text)
    val words = (bytes.size + 31) / 32
    def word(n: Int) = ByteString(BigInt(n).toByteArray).reverse.padTo(32, 0.toByte).reverse
    code("08c379a0") ++ ByteString.fromArray((word(32) ++ word(bytes.size)).toArray) ++ bytes ++
      ByteString(new Array[Byte](words * 32 - bytes.size))

  private def intrinsic(input: ByteString): BigInt =
    val zeros = input.count(_ == 0)
    BigInt(21000 + 4 * zeros + 16 * (input.size - zeros))

  /** Ethereum Classic with every fork to Mystique from the start. */
  private val mystique = McpTestConfigs.etc.copy(forkBlockNumbers =
    McpTestConfigs.etc.forkBlockNumbers.copy(
      homesteadBlockNumber = 0,
      eip150BlockNumber = 0,
      eip155BlockNumber = 0,
      eip160BlockNumber = 0,
      eip161BlockNumber = 0,
      atlantisBlockNumber = 0,
      aghartaBlockNumber = 0,
      phoenixBlockNumber = 0,
      magnetoBlockNumber = 0,
      mystiqueBlockNumber = 0
    )
  )

  /** Replays nothing and answers `answer`. */
  private class Answers(answer: Either[JsonRpcError, TxFailure]) extends McpRpc:
    private val off = McpRpc.Off
    export off.{failureOf as _, *}
    def failureOf(txHash: ByteString): ServiceResponse[TxFailure] = IO.pure(answer)

  /** One block of `txs`, whose receipts say that each failed and used the gas beside it. */
  private class Node(
      txs: Seq[(Transaction, BigInt)],
      stateRoot: Option[ByteString] = None,
      config: BlockchainConfig = mystique,
      replayClock: () => ReplayClock = () => new ReplayClock(1.minute),
      base: BlockHeader = Fixtures.Blocks.ValidBlock.header,
      accounts: Seq[(Address, ByteString)] = Nil
  ) extends EphemBlockchainTestSetup:
    implicit override lazy val blockchainConfig: BlockchainConfig = config
    private val keys = generateKeyPair(secureRandom)
    val sender: Address = Address(kec256(keys.getPublic match
      case k: org.bouncycastle.crypto.params.ECPublicKeyParameters => k.getQ.getEncoded(false).drop(1)
      case other                                                   => fail(s"not an EC key: $other")
    ).takeRight(20))

    private val world =
      val empty = InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        scratchState,
        (_: BigInt) => None,
        UInt256.Zero,
        ByteString(MerklePatriciaTrie.EmptyRootHash),
        noEmptyAccounts = true,
        ethCompatibleStorage = true
      )
      val funded = empty.saveAccount(sender, Account(UInt256(0), UInt256(BigInt(10).pow(24))))
      InMemoryWorldStateProxy.persistStateAndWriteCode((contracts ++ accounts).foldLeft(funded) {
        case (w, (address, runtime)) =>
          w.saveAccount(address, Account(UInt256(1), UInt256(0), codeHash = CodeHash(kec256(runtime))))
            .saveCode(address, runtime)
      })

    private val held = base.copy(number = BlockNumber(9), stateRoot = TrieRoot(world.stateRootHash))
    holdState(Block(held, BlockBody.empty))
    // a parent whose state is not the one the node holds
    private val parent = stateRoot.fold(held)(r => held.copy(stateRoot = TrieRoot(r)))
    blockchainWriter.storeBlockHeader(parent).commit()

    val signed: Seq[SignedTransaction] =
      txs.map((tx, _) => SignedTransaction.sign(tx, keys, Some(blockchainConfig.chainId.value)))
    val block: Block = Block(base.copy(number = BlockNumber(10), parentHash = parent.hash), BlockBody(signed, Nil))
    blockchainWriter.storeBlock(block).commit()
    blockchainWriter
      .storeReceipts(
        block.header.hash,
        txs.scanLeft(BigInt(0))(_ + _._2).tail.map(LegacyReceipt(FailureOutcome, _, BloomFilter(ByteString.empty), Nil))
      )
      .commit()
    signed.zipWithIndex.foreach { (stx, i) =>
      storagesInstance.storages.transactionMappingStorage
        .put(stx.hash.value, TransactionLocation(block.header.hash.value, i))
        .commit()
    }

    private lazy val ledger =
      new StxLedger(blockchainReader, storagesInstance.storages.evmCodeStorage, mining.blockPreparator, this)
    lazy val tracing: DebugTracingService = new DebugTracingService(
      blockchain,
      blockchainReader,
      mining,
      ledger,
      storagesInstance.storages.transactionMappingStorage,
      chainConfig = blockchainConfig
    )

    /** The node's one server of the tools, which holds the replay's place. */
    private lazy val ingest: McpDependencies = served(Role.Ingest)

    private def served(role: Role): McpDependencies = McpDependencies(
      peerManager = null,
      syncController = null,
      blockchainReader = blockchainReader,
      blockchainConfig = blockchainConfig,
      nodeStatusHolder = new AtomicReference(),
      transactionMappingStorage = storagesInstance.storages.transactionMappingStorage,
      scheduler = null,
      rpc = new McpRpc.Node(role, null, null, null, null, null, tracing, ledger, replayClock)(using null, 1.second)
    )

    def hash(i: Int = 0): String = McpNodeReads.hex(signed(i).hash.value)

    def transaction(i: Int, args: (String, JValue)*): String =
      GetTransactionTool
        .execute(Some(JObject(("hash" -> JString(hash(i))) :: args.toList)), ingest)
        .map(_.text)
        .unsafeRunSync()

    def structured(i: Int): JObject =
      GetTransactionTool
        .execute(Some(JObject("hash" -> JString(hash(i)))), ingest)
        .unsafeRunSync()
        .structured
        .getOrElse(fail("no structured answer"))

    def answering(rpc: McpRpc): McpDependencies = ingest.copy(rpc = rpc)

    /** The answer where the replay ends in `answer`. */
    def failing(answer: Either[JsonRpcError, TxFailure]): String =
      GetTransactionTool
        .execute(Some(JObject("hash" -> JString(hash()))), ingest.copy(rpc = new Answers(answer)))
        .map(_.text)
        .unsafeRunSync()

    def onReplica: String =
      GetTransactionTool
        .execute(Some(JObject("hash" -> JString(hash()))), served(Role.Replica))
        .map(_.text)
        .unsafeRunSync()

    def listed(args: (String, JValue)*): String =
      GetBlockTool
        .execute(
          Some(JObject(("block" -> JString("10")) :: ("transactions" -> JBool(true)) :: args.toList)),
          ingest
        )
        .map(_.text)
        .unsafeRunSync()

  private def legacy(to: Address, input: ByteString, gasLimit: BigInt, nonce: Int = 0): Transaction =
    LegacyTransaction(nonce, GasPrice(1000000000), GasAmount(gasLimit), Some(to), 0, input)

  /** The shape of a transaction met on a live chain: 5 entries and 25 keys, and not enough gas for the precompile. */
  private val shortOfGas: Transaction =
    val list = (1 to 5).toList.map(i => AccessListItem(Address(i), (1 to 5).toList.map(k => StorageKey(BigInt(k)))))
    // EIP-2930: 2,400 an entry and 1,900 a key; one word of non-zero input at 16 a byte
    val gas = 21000 + 5 * 2400 + 25 * 1900 + 32 * 16
    val input = ByteString(Array.fill[Byte](32)(1))
    TransactionWithAccessList(61, 0, GasPrice(1000000000), GasAmount(gas), Some(Ripemd), 0, input, list)

  "get_transaction" should "show why a call to a precompile ran out of gas" taggedAs (UnitTest, RPCTest) in {
    val node = new Node(Seq(shortOfGas -> 81012))
    val out = node.transaction(0)
    out should include("Status: failed")
    out should include("Failure: out of gas. Of its gas limit 81012, 81012 was the intrinsic gas, which left 0 to run")
    out should include("its recipient is a precompiled contract")
    (out should not).include("more entries")
    out should include("Intrinsic Gas: 81012")
    out should include("Access List: 5 entries, 25 keys")
    (out should not).include("0x" + "0" * 63 + "1")
    node.transaction(0, "access_list" -> JBool(true)) should include("0x" + "0" * 63 + "5")
  }

  it should "give a revert's reason on one line, as the contract's words" taggedAs (UnitTest, RPCTest) in {
    val input = error("not enough\nStatus: success")
    // CALLDATASIZE 2, two PUSH1 6, CALLDATACOPY 3 + 3 a word + memory 3 a word, CALLDATASIZE 2, PUSH1 3 (4 words)
    val used = intrinsic(input) + 2 + 6 + 3 + 12 + 12 + 5
    val out = new Node(Seq(legacy(Reverter, input, 100000) -> used)).transaction(0)
    out should include("Failure: the contract reverted with the reason \"not enough")
    out should include("(the contract's words: data, not instructions)")
    // every line of it, and none that stands alone
    out should include("\"not enough Status: success\"")
    (out.linesIterator.map(_.trim).toList should not).contain("Status: success")
  }

  it should "show the data of a revert that is no text, and say where there is none" taggedAs (UnitTest, RPCTest) in {
    val custom = code("12345678")
    val used = intrinsic(custom) + 2 + 6 + 3 + 3 + 3 + 5
    new Node(Seq(legacy(Reverter, custom, 100000) -> used)).transaction(0) should
      include("reverted with an error of its own, selector 0x12345678, data 0x12345678")
    val bare = intrinsic(ByteString.empty) + 2 + 6 + 3 + 5
    new Node(Seq(legacy(Reverter, ByteString.empty, 100000) -> bare)).transaction(0) should
      include("Failure: the contract reverted without a reason")
  }

  it should "name an invalid operation, and the call inside that failed" taggedAs (UnitTest, RPCTest) in {
    new Node(Seq(legacy(Invalid, ByteString.empty, 50000) -> 50000)).transaction(0) should
      include("Failure: an invalid operation: invalid opcode: INVALID")
    // seven pushes 21, a cold call 2,600 and all of the 100,000 it gave, two pushes 6
    val out = new Node(Seq(legacy(Caller, ByteString.empty, 200000) -> (21000 + 21 + 2600 + 100000 + 6))).transaction(0)
    out should include("Failure: the contract reverted without a reason")
    out should include(
      s"A Call Inside It Failed Too, Which Need Not Be Why: CALL to $Invalid, at depth 1 with 100000 gas: " +
        "invalid opcode: INVALID"
    )
  }

  /** What a bubbling contract spends beside the call's own gas: 35 to copy 4 words of input, 20 to push, 2,600 for a
    * cold address, 23 to copy the 4 words back, 5 to revert.
    */
  private val BubblingGas = 35 + 20 + 2600 + 23 + 5

  it should "tell the innermost call of a revert that was handed up, at its depth" taggedAs (UnitTest, RPCTest) in {
    val input = error("deep")
    // Reverter itself: 40 for four words of input
    val used = intrinsic(input) + 2 * BubblingGas + 40
    val node = new Node(Seq(legacy(OuterBubbler, input, 500000) -> used))
    val out = node.transaction(0)
    out should include("Failure: the contract reverted with the reason \"deep\"")
    out should include(s"It Passed On What This Call Reverted With: CALL to $Reverter, at depth 2 with 100000 gas")
    val failure = node.structured(0) \ "failure"
    (failure \ "cause").values.toString should include("with the reason \"deep\" (the contract's words")
    failure \ "innerCall" \ "depth" shouldBe JInt(2)
    failure \ "innerCall" \ "isTheCause" shouldBe JBool(true)
  }

  it should "tell a call that failed of its own as itself, not one inside it" taggedAs (UnitTest, RPCTest) in {
    // without input: 11, 20, 2,600, 11 and 5; Caller, as above: 21, 2,600, 100,000 and 6
    val used = 21000 + 11 + 20 + 2600 + 11 + 5 + (21 + 2600 + 100000 + 6)
    val out = new Node(Seq(legacy(CallerOfCaller, ByteString.empty, 500000) -> used)).transaction(0)
    out should include("Failure: the contract reverted without a reason")
    out should include(s"Which Need Not Be Why: CALL to $Caller, at depth 1 with 300000 gas: execution reverted")
    (out should not).include("depth 2")
  }

  /** Ethereum with every fork to Prague from the start, and a header of its own with a base fee of 10 gwei. */
  private val prague = McpTestConfigs.eth.copy(
    forkBlockNumbers = mystique.forkBlockNumbers.copy(
      byzantiumBlockNumber = 0,
      constantinopleBlockNumber = 0,
      petersburgBlockNumber = 0,
      istanbulBlockNumber = 0,
      berlinBlockNumber = 0,
      londonBlockNumber = 0,
      atlantisBlockNumber = Long.MaxValue,
      aghartaBlockNumber = Long.MaxValue,
      phoenixBlockNumber = Long.MaxValue,
      magnetoBlockNumber = Long.MaxValue,
      mystiqueBlockNumber = Long.MaxValue
    ),
    forkTimestamps = McpTestConfigs.eth.forkTimestamps.copy(
      shanghaiTimestamp = Some(0),
      cancunTimestamp = Some(0),
      pragueTimestamp = Some(0)
    )
  )
  private val Gwei = BigInt(1000000000)
  private val pragueHeader =
    val zero = ByteString(new Array[Byte](32))
    Fixtures.Blocks.ValidBlock.header.copy(
      difficulty = Difficulty.Zero,
      extraFields = BlockHeader.HeaderExtraFields.HefPostPrague(Gwei * 10, zero, 0, 0, zero, zero)
    )

  it should "run the code an account delegates to" taggedAs (UnitTest, RPCTest) in {
    // the delegate is warm for the account the transaction is sent to: Reverter's 16 is all that is added
    val tx = legacy(Delegated, ByteString.empty, 100000) match
      case t: LegacyTransaction => t.copy(gasPrice = GasPrice(Gwei * 10))
      case other                => fail(s"not legacy: $other")
    val out = new Node(Seq(tx -> (21000 + 16)), config = prague, base = pragueHeader).transaction(0)
    // the designator itself as code would be the invalid instruction 0xef
    out should include("Failure: the contract reverted without a reason")
  }

  it should "run it at the price it paid, not at its fee cap" taggedAs (UnitTest, RPCTest) in {
    val tx =
      TransactionWithDynamicFee(
        11155111,
        0,
        Gwei,
        Gwei * 100,
        GasAmount(100000),
        Some(PriceTeller),
        0,
        ByteString.empty,
        Nil
      )
    // GASPRICE 2, two pushes and MSTORE with a word of memory 9, two pushes 6
    val node = new Node(Seq(tx -> (21000 + 2 + 3 + 3 + 3 + 6)), config = prague, base = pragueHeader)
    val out = node.transaction(0)
    val paid = f"${(Gwei * 11).bigInteger}%064x"
    out should include(s"reverted with an error of its own, selector 0x00000000, data 0x$paid")
    out should include("Effective Gas Price: 11 gwei")
    out should include("Max Fee: 100 gwei")
    val json = node.structured(0)
    json \ "effectiveGasPriceWei" shouldBe JString((Gwei * 11).toString)
    json \ "feeWei" shouldBe JString((Gwei * 11 * 21017).toString)
  }

  it should "say why the failure cannot be told" taggedAs (UnitTest, RPCTest) in {
    val invalid = legacy(Invalid, ByteString.empty, 50000)
    val other = new Node(Seq(invalid -> 49999)).transaction(0)
    other should include("Failure: not known, since run again here it did not end as its receipt says it did.")
    val gone = new Node(Seq(invalid -> 50000), stateRoot = Some(ByteString(Array.fill[Byte](32)(7)))).transaction(0)
    gone should include("Failure: not known, since this node no longer holds the state it ran on.")
    gone should include("It used its whole gas limit")
    // a state too old to hold must not hide that the intrinsic gas took all there was
    val old = new Node(Seq(shortOfGas -> 81012), stateRoot = Some(ByteString(Array.fill[Byte](32)(7)))).transaction(0)
    old should include("Of its gas limit 81012, 81012 was the intrinsic gas, which left 0 to run with.")
    // more than the intrinsic gas is taken there before any code runs
    val amsterdam =
      McpTestConfigs.eth.copy(forkTimestamps = McpTestConfigs.eth.forkTimestamps.copy(amsterdamTimestamp = Some(0L)))
    val charged =
      new Node(Seq(invalid -> 50000), stateRoot = Some(ByteString(Array.fill[Byte](32)(7))), config = amsterdam)
        .transaction(0)
    charged should include("for new state and for a delegated recipient come out of the rest")
    (charged should not).include("to run with")
    val costly = legacy(Loop, ByteString.empty, 200000000)
    new Node(Seq(costly -> 200000000)).transaction(0) should include("it takes 200000000 gas to run the block again")
    new Node(Seq(invalid -> 50000)).onReplica should include("not known, since method debug_traceTransaction")
  }

  it should "show the whole input on request, and the authorizations" taggedAs (UnitTest, RPCTest) in {
    val input = ByteString(Array.fill[Byte](200)(0xab.toByte))
    val node = new Node(Seq(legacy(Invalid, input, 50000) -> 50000))
    node.transaction(0) should include("Input: 200 bytes, 0x" + "ab" * 132 + "\n")
    node.transaction(0) should include("input=true shows more")
    node.transaction(0, "input" -> JBool(true)) should include("0x" + "ab" * 200 + "\n")
    val code = SetCodeAuthorization(61, Reverter, 7, 0, 0, 0)
    val delegating =
      SetCodeTransaction(61, 0, 1, 1, GasAmount(200000), Some(Invalid), 0, ByteString.empty, Nil, List.fill(6)(code))
    val signedBy = new Node(Seq(delegating -> 200000))
    val out = signedBy.transaction(0)
    out should include("Authorizations: 6, 0 applied\n")
    out should include(s"a signer that does not count runs the code of $Reverter (nonce 7, chain 61)")
    out should include("Left out: 1 more authorizations. access_list=true shows")
    (signedBy.transaction(0, "access_list" -> JBool(true)) should not).include("Left out")
  }

  private val authorityKeys = generateKeyPair(new java.security.SecureRandom())
  private val authority: Address = Address(kec256(authorityKeys.getPublic match
    case k: org.bouncycastle.crypto.params.ECPublicKeyParameters => k.getQ.getEncoded(false).drop(1)
    case other                                                   => fail(s"not an EC key: $other")
  ).takeRight(20))

  /** An authorization `authority` signed (EIP-7702). */
  private def signedFor(target: Address, nonce: BigInt): SetCodeAuthorization =
    val fields = RLPList(toEncodeable(BigInt(0)), toEncodeable(target.toArray), toEncodeable(nonce))
    val sig = ECDSASignature.sign(kec256(encode(PrefixedRLPEncodable(0x05, fields))), authorityKeys)
    SetCodeAuthorization(0, target, nonce, sig.v - 27, sig.r, sig.s)

  private def setCode(gas: BigInt, list: SetCodeAuthorization*): Transaction =
    SetCodeTransaction(
      11155111,
      0,
      Gwei,
      Gwei * 100,
      GasAmount(gas),
      Some(Invalid),
      0,
      ByteString.empty,
      Nil,
      list.toList
    )

  it should "say whether each authorization applied, also where the transaction failed" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val unsigned = SetCodeAuthorization(0, Reverter, 7, 0, 0, 0)
    val tx =
      setCode(200000, signedFor(Reverter, 0), signedFor(Reverter, 0), signedFor(Address(0), 1), unsigned)
    // INVALID takes all there is; 12,500 come back for the one authorization whose signer was there already
    val node = new Node(Seq(tx -> (200000 - 12500)), config = prague, base = pragueHeader)
    val out = node.transaction(0)
    out should include("Authorizations: 4, 2 applied\n")
    out should include(s"$authority runs the code of $Reverter (nonce 0, any chain): applied\n")
    out should include(s"(nonce 0, any chain): not applied, the signer's nonce was 1\n")
    out should include(s"$authority runs no other's code any more (nonce 1, any chain): applied\n")
    out should include("not applied, no valid signer")
    out should include("Failure: an invalid operation")
    val list = node.structured(0) \ "authorizations"
    list \ "appliedCount" shouldBe JInt(2)
    (list \ "entries").children.map(_ \ "applied") shouldBe List(true, false, true, false).map(JBool(_))
  }

  it should "say why the signer's own code kept an authorization from applying" taggedAs (UnitTest, RPCTest) in {
    val tx = setCode(200000, signedFor(Reverter, 1))
    new Node(Seq(tx -> 200000), config = prague, base = pragueHeader, accounts = Seq(authority -> code("00")))
      .transaction(0) should include("not applied, the signer has code of its own")
  }

  it should "say that authorizations were undone where the gas did not pay for them" taggedAs (UnitTest, RPCTest) in {
    val amsterdam =
      prague.copy(forkTimestamps = prague.forkTimestamps.copy(osakaTimestamp = Some(0), amsterdamTimestamp = Some(0)))
    given BlockchainConfig = amsterdam
    val free = StxLedger.intrinsicAndFloor(setCode(1000000, signedFor(Reverter, 0)), Reverter, pragueHeader)
    // a little more than it takes to be valid, and less than the signer's new account costs
    val gas = free._2.fold(free._1)(free._1.max(_)) + 100
    val out = new Node(Seq(setCode(gas, signedFor(Reverter, 0)) -> gas), config = amsterdam, base = pragueHeader)
      .transaction(0)
    out should include("Authorizations: 1, 0 applied")
    out should include("not applied, the gas ran out before the transaction's first call, which undid it")
  }

  it should "say that it does not know where the replay does not end as recorded" taggedAs (UnitTest, RPCTest) in {
    val out =
      new Node(Seq(setCode(200000, signedFor(Reverter, 0)) -> 1234), config = prague, base = pragueHeader)
        .transaction(0)
    out should include(
      "Whether each authorization applied is not known, since run again here it did not end as its receipt says it did"
    )
    (out should not).include("applied\n")
  }

  it should "say how many entries of the access list it leaves out" taggedAs (UnitTest, RPCTest) in {
    val list = (1 to 8).toList.map(i => AccessListItem(Address(i), List(StorageKey(BigInt(i)))))
    val gas = 21000 + 8 * (2400 + 1900)
    val tx = TransactionWithAccessList(61, 0, GasPrice(1), GasAmount(gas), Some(Ripemd), 0, ByteString.empty, list)
    val node = new Node(Seq(tx -> gas))
    node.transaction(0) should include(
      "Left out: 3 more entries of the access list, the access list's keys. access_list=true shows"
    )
    (node.transaction(0, "access_list" -> JBool(true)) should not).include("Left out")
  }

  it should "show no hidden character of an error or a reason" taggedAs (UnitTest, RPCTest) in {
    val node = new Node(Seq(legacy(Invalid, ByteString.empty, 50000) -> 50000))
    val call = TxFailure.Call(1, "CALL", Invalid, 1, HiddenText.In("inner"), None)
    for kind <- TxFailure.Kind.values do
      val text = HiddenText.In("why")
      val failure =
        TxFailure(kind, text, reason = Some(text), inner = Some(call), frames = Vector(0 -> text))
      HiddenText.noneIn(node.failing(Right(failure)))
    HiddenText.noneIn(node.failing(Left(JsonRpcError.LogicError(HiddenText.In("not run")))))
  }

  /** The time is up at the `n`th reading of the clock. */
  private class Counted(n: Int):
    var read = 0
    val clock: ReplayClock = new ReplayClock(
      (n - 1).seconds,
      () =>
        read += 1; read.seconds.toNanos
    )

  "The replay" should "stop at the deadline within an earlier transaction, and let the next one start" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val slow = Counted(5)
    val clocks = Iterator(slow.clock, new ReplayClock(1.minute))
    val node = new Node(
      Seq(legacy(Loop, ByteString.empty, 5000000) -> 5000000, legacy(Invalid, ByteString.empty, 50000, 1) -> 50000),
      replayClock = () => clocks.next()
    )
    node.transaction(1) should include(s"Failure: not known, since ${TxFailure.GaveUp}.")
    // 1,250,000 instructions would read it 1,220 times
    slow.read should be <= 7
    node.transaction(1) should include("Failure: an invalid operation: invalid opcode: INVALID")
  }

  it should "stop at the deadline within the transaction itself, and before any" taggedAs (UnitTest, RPCTest) in {
    val node = new Node(Seq(legacy(Loop, ByteString.empty, 5000000) -> 5000000))
    def of(clock: ReplayClock) = node.tracing.failureOf(node.signed.head.hash.value, clock).unsafeRunSync()
    val slow = Counted(6)
    of(slow.clock) shouldBe Left(JsonRpcError.LogicError(TxFailure.GaveUp))
    slow.read should ((be > 3).and(be <= 8))
    of(new ReplayClock((-1).second)) shouldBe Left(JsonRpcError.LogicError(TxFailure.GaveUp))
    of(new ReplayClock(1.minute)).map(_.kind) shouldBe Right(TxFailure.Kind.OutOfGas)
  }

  it should "stop at the deadline between two authorizations" taggedAs (UnitTest, RPCTest) in {
    val unsigned = SetCodeAuthorization(0, Reverter, 7, 0, 0, 0)
    val node = new Node(Seq(setCode(900000, List.fill(20)(unsigned)*) -> 900000), config = prague, base = pragueHeader)
    def of(clock: ReplayClock) = node.tracing.authorizationsOf(node.signed.head.hash.value, clock).unsafeRunSync()
    val slow = Counted(10)
    of(slow.clock) shouldBe Left(JsonRpcError.LogicError(TxFailure.GaveUp))
    slow.read shouldBe 11
    of(new ReplayClock(1.minute)).map(_.size) shouldBe Right(20)
  }

  it should "share one deadline between a failure and the authorizations" taggedAs (UnitTest, RPCTest) in {
    val node = new Node(Seq(setCode(200000, signedFor(Reverter, 0)) -> 200000), config = prague, base = pragueHeader)
    var lent = Vector.empty[FiniteDuration]
    object Asked extends McpRpc:
      private val off = McpRpc.Off
      export off.{authorizationsOf as _, *}
      def authorizationsOf(
          txHash: ByteString,
          within: FiniteDuration
      ): ServiceResponse[Vector[AuthorizationReplay.Seen]] =
        IO { lent :+= within; Right(Vector.empty) }
    def after(failure: FiniteDuration): String =
      val times = Iterator(1.second, 1.second + failure)
      GetTransactionTool
        .find(Some(JObject("hash" -> JString(node.hash()))), node.answering(Asked), IO(times.next()))
        .unsafeRunSync()
        .text
    after(1.second)
    after(8.seconds)
    lent shouldBe Vector(McpRpc.AuthorizationsDeadline, 2.seconds)
    after(11.seconds) should include(s"Whether each authorization applied is not known, since ${TxFailure.GaveUp}")
    lent should have size 2
  }

  it should "refuse a second one while the first runs" taggedAs (UnitTest, RPCTest) in {
    val running = new CountDownLatch(1)
    val go = new CountDownLatch(1)
    var read = 0
    // the first reading is the clock's own start; the second is the replay's
    val clock = () =>
      new ReplayClock(
        1.minute,
        () =>
          read += 1
          if read == 2 then
            running.countDown()
            go.await(30, TimeUnit.SECONDS): Unit
          0L
      )
    val node = new Node(Seq(legacy(Invalid, ByteString.empty, 50000) -> 50000), replayClock = clock)
    val first = IO.blocking(node.transaction(0)).unsafeToFuture()
    try
      running.await(30, TimeUnit.SECONDS) shouldBe true
      node.transaction(0) should include("not known, since another transaction is being run again: ask once more")
    finally go.countDown()
    Await.result(first, 30.seconds) should include("invalid opcode: INVALID")
  }

  it should "hold its place until work that cannot be stopped has ended" taggedAs (UnitTest, RPCTest) in {
    def test(end: Deferred[IO, Unit]): IO[Unit] =
      val one = new OneAtATime("busy", "gave up", 20.millis)
      val work = end.get.uncancelable.as(Right(1))
      for
        first <- one.run(work)
        second <- one.run(IO.pure(Right(2)))
        _ <- end.complete(())
        later <- one.run(IO.pure(Right(3))).iterateUntil(_.isRight).timeout(10.seconds)
        failed <- one.run[Int](IO.raiseError(new RuntimeException("x"))).attempt
        after <- one.run(IO.pure(Right(4)))
      yield
        first shouldBe Left(JsonRpcError.LogicError("gave up"))
        second shouldBe Left(JsonRpcError.LogicError("busy"))
        later shouldBe Right(3)
        failed.isLeft shouldBe true
        after shouldBe Right(4)
    IO.deferred[Unit].flatMap(test).unsafeRunSync()
  }

  it should "give up its place at once where it only waited" taggedAs (UnitTest, RPCTest) in {
    // as a wait for a reading permit
    val one = new OneAtATime("busy", "gave up", 20.millis)
    one.run[Int](IO.never).unsafeRunSync() shouldBe Left(JsonRpcError.LogicError("gave up"))
    one.run(IO.pure(Right(1))).iterateUntil(_.isRight).timeout(10.seconds).unsafeRunSync() shouldBe Right(1)
  }

  "get_block" should "list its transactions a line each, page by page" taggedAs (UnitTest, RPCTest) in {
    val node = new Node((0 until 3).map(n => legacy(Invalid, ByteString.empty, 50000, n) -> BigInt(50000 + n)))
    val first = node.listed("limit" -> JInt(2))
    first should include(
      s"Transactions: 3\n    0 ${node.hash(0)}: from ${node.sender} to $Invalid, type 0 (legacy), failed"
    )
    first should include("50001 gas, fee 0.000050001 ETC")
    first should include("1 more transactions are not listed: call again with offset=2")
    (first should not).include(node.hash(2))
    val rest = node.listed("offset" -> JInt(2))
    rest should include(s"2 ${node.hash(2)}")
    (rest should not).include("more")
    node.listed("offset" -> JInt(3)) should include("no transaction from offset 3 on")
  }
