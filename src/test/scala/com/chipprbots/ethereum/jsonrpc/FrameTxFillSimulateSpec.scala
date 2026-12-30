package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.generateKeyPair
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.EthInfoService.*
import com.chipprbots.ethereum.ledger.AmsterdamFixtureVectors
import com.chipprbots.ethereum.ledger.BlockResult
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.ledger.FrameTxSimulation.PrefixShape
import com.chipprbots.ethereum.ledger.FrameTxSimulation.Verdict
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.OneTxBlock
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.ForkPoint
import com.chipprbots.ethereum.transactions.FramePoolAdmission
import com.chipprbots.ethereum.transactions.FrameTestTxs
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.ProtocolVerifiers

/** Spec 039: eth_fillTransaction with `frames` (execution-apis PR-907) and eth_simulateFrameTransaction (PR-894), from
  * their JSON to a real ledger at a Bogotá block.
  *
  * What fill promises is checked by the code that decides it: the filled transaction is proven with a real key and put
  * through block execution, and again with each limit the node found lowered by one.
  */
// scalastyle:off magic.number
class FrameTxFillSimulateSpec extends AnyFlatSpec with Matchers with EitherValues with AmsterdamFixtureVectors:

  implicit val runtime: IORuntime = IORuntime.global

  private val bogota: BlockchainConfig =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(400L)))
  private val chainId: BigInt = bogota.chainId.value
  private val Tip = BigInt(3)
  private val Rich = BigInt(10).pow(24)

  private def code(hex: String): ByteString = ByteString(Hex.decode(hex))
  private def hex(b: ByteString): String = "0x" + Hex.toHexString(b.toArray)
  private def hex(a: Address): String = hex(a.bytes)
  private def push(a: Address): String = "73" + Hex.toHexString(a.toArray)
  private val ApproveBoth = "60035f5faa"
  private val ApprovePayment = "60015f5faa"

  private val Eoa = Address(0xe0a)
  private val Wallet = Address(0xa11e7)
  private val Sponsor = Address(0x5f05)
  private val FeeAwareSponsor = Address(0x5f06)
  private val PoorSponsor = Address(0x5f07)
  private val Reverter = Address(0xdead1)
  private val Store = Address(0x5707e)
  private val Forwarder = Address(0xf0f0)
  private val Clearer = Address(0xc1ea)
  private val PricedSponsor = Address(0x5f08)
  private val PriceStore = Address(0x9a5)
  private val Swallower = Address(0x5a11)
  private val TalkativeSponsor = Address(0x5f09)
  private val TrueVerifier = Address(0x7e57)

  private val contracts: Map[Address, (String, BigInt)] = Map(
    Wallet -> (ApproveBoth, Rich),
    Sponsor -> (ApprovePayment, Rich),
    PoorSponsor -> (ApprovePayment, BigInt(1)),
    // reverts unless BASEFEE is 0, as it is in the gas probes: BASEFEE ISZERO PUSH1 8 JUMPI PUSH0 PUSH0 REVERT
    FeeAwareSponsor -> ("4815600857" + "5f5ffd" + "5b" + ApprovePayment, Rich),
    // mstore(0, 0xaa..); revert(0, 4)
    Reverter -> ("63deadbeef5f526004601cfd", 0),
    // SSTORE(1, 1)
    Store -> ("6001600155", 0),
    // CALL(GAS, Store) and revert unless it succeeds: the call may only take 63/64 of what is left
    Forwarder -> (s"5f5f5f5f5f${push(Store)}5af1" + "602257" + "5f5ffd" + "5b", 0),
    // SSTORE(1, 1), SSTORE(1, 0): the slot's state gas comes back
    Clearer -> ("60016001555f600155", 0),
    // reverts when BASEFEE is 0, as only a free probe has it: BASEFEE PUSH1 7 JUMPI PUSH0 PUSH0 REVERT
    PricedSponsor -> ("48600757" + "5f5ffd" + "5b" + ApprovePayment, Rich),
    // SSTORE(1, GASPRICE)
    PriceStore -> ("3a600155", 0),
    // CALL(GAS, Store), whatever comes of it
    Swallower -> (s"5f5f5f5f5f${push(Store)}5af100", 0),
    TalkativeSponsor -> ("63deadbeef5f526004601cfd", Rich),
    // a proof frame returns the 32-byte word 1
    TrueVerifier -> ("60015f5260205ff3", 0)
  )

  private class Node(config: BlockchainConfig = bogota, time: Long = 500, gasCap: BigInt = 50_000_000)
      extends EphemBlockchainTestSetup:
    implicit override lazy val blockchainConfig: BlockchainConfig = config
    override protected def everyStateReadable: Boolean = true

    lazy val ledger = new StxLedger(
      blockchainReader,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      this
    )

    val world: InMemoryWorldStateProxy =
      val empty = InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        blockchain.getBackingMptStorage(-1),
        (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
        UInt256.Zero,
        ByteString(MerklePatriciaTrie.EmptyRootHash),
        noEmptyAccounts = true,
        ethCompatibleStorage = true
      )
      val funded = empty.saveAccount(senderAddress, Account(nonce = UInt256(5), balance = UInt256(Rich)))
      val withCode = (contracts.view.mapValues((c, b) => (code(c), b)).toMap +
        (FrameTransaction.ExpiryVerifier -> (FramePoolAdmission.ExpiryVerifierCode, BigInt(0))))
        .foldLeft(funded) { case (w, (a, (c, balance))) =>
          w.saveAccount(a, Account(nonce = UInt256(1), balance = UInt256(balance), codeHash = CodeHash(kec256(c))))
            .saveCode(a, c)
        }
      InMemoryWorldStateProxy.persistStateAndWriteCode(withCode)

    val head: BlockHeader = amsterdamHeader(50, time).copy(stateRoot = TrieRoot(world.stateRootHash))
    blockchainWriter.save(Block(head, BlockBody(Nil, Nil, Some(Nil))), Nil, ChainWeight.zero, saveAsBestBlock = true)

    val service = new EthInfoService(
      blockchain,
      blockchainReader,
      config,
      mining,
      ledger,
      null,
      null,
      Capability.ETH68,
      Timeout(5.seconds),
      null,
      gasCap = gasCap
    )

    val env: TxDefaults.Env = TxDefaults.Env(
      head,
      config,
      () => fail("a frame transaction has no gas price"),
      () => Tip,
      a => IO.pure(world.getAccount(a).fold(BigInt(0))(_.nonce.toBigInt)),
      _ => fail("a frame transaction's gas is not eth_estimateGas's")
    )

    def fillArgs(args: TxArgs): Either[JsonRpcError, FrameTransaction] =
      FrameTxFill(args, env, new EthInfoTxGasEstimator(service)).unsafeRunSync()

    def fill(json: String): Either[JsonRpcError, FrameTransaction] =
      TxArgsJson.decodeForSend(parse(json), 0).flatMap(fillArgs)

    /** A block holding only `tx`, as import runs it. */
    def runBlock(tx: FrameTransaction): Either[String, BlockResult] =
      OneTxBlock.run(mining.blockPreparator, SignedTransaction(tx), ledger.worldAt(head), head)(using config)

    def statuses(tx: FrameTransaction): Either[String, Seq[Int]] = runBlock(tx).map(
      _.receipts
        .collect { case r: FrameTxReceipt =>
          r.frames.map(_.status.toInt)
        }
        .flatten
    )

    def simulate(
        tx: FrameTransaction,
        block: BlockParam = BlockParam.Latest
    ): Either[JsonRpcError, SimulateFrameTransactionResponse] =
      service
        .simulateFrameTransaction(SimulateFrameTransactionRequest(ByteString(FrameTransaction.encode(tx)), block))
        .unsafeRunSync()

    def verdict(tx: FrameTransaction): Verdict = simulate(tx).value.verdict

  // ── Requests ───────────────────────────────────────────────────────────────────────────────────────────────────

  private val claim: ByteString = FrameTestTxs.addressClaim(senderAddress)
  private val proofFrame =
    s"""{"mode":"0x3","target":"${hex(FrameTransaction.Secp256k1Verifier)}","data":"${hex(claim)}"}"""
  private val selfVerify = """{"mode":"0x1","flags":"0x3"}"""
  private def send(to: Address, extra: String = ""): String = s"""{"mode":"0x2","target":"${hex(to)}"$extra}"""
  private def request(frames: Seq[String], extra: String = "", from: Address = senderAddress): String =
    s"""{"from":"${hex(from)}","frames":[${frames.mkString(",")}]$extra}"""

  /** `tx` with the sender's proof appended to every claim-only secp256k1 frame, over the signature hash, which is taken
    * with the proofs' lengths in place.
    */
  private def prove(tx: FrameTransaction): FrameTransaction =
    def awaiting(f: Frame) =
      f.isProof && f.target.contains(FrameTransaction.Secp256k1Verifier) && f.data.length == claim.length
    val padded = tx.copy(frames =
      tx.frames.map(f => if awaiting(f) then f.copy(data = f.data ++ ByteString(new Array[Byte](65))) else f)
    )
    val sig = ECDSASignature.sign(FrameTransaction.signatureHash(padded).toArray, senderKeyPair)
    val proof = ByteString((sig.v - 27).toByte) ++ UInt256(sig.r).bytes ++ UInt256(sig.s).bytes
    tx.copy(frames = tx.frames.map(f => if awaiting(f) then f.copy(data = f.data ++ proof) else f))

  private def lowered(tx: FrameTransaction, i: Int, state: Boolean): FrameTransaction =
    val f = tx.frames(i)
    tx.copy(frames =
      tx.frames.updated(
        i,
        if state then f.copy(stateLimit = f.stateLimit - 1) else f.copy(executionLimit = f.executionLimit - 1)
      )
    )

  /** Every frame succeeds in a block, and with any limit one lower the transaction is invalid or a frame fails. */
  private def shouldBeTight(node: Node, filled: FrameTransaction): Unit =
    node.statuses(prove(filled)) shouldBe Right(filled.frames.map(_ => 1))
    for
      i <- filled.frames.indices
      state <- Seq(false, true)
      limit = if state then filled.frames(i).stateLimit else filled.frames(i).executionLimit
      if limit > 0
    do
      withClue(s"frame $i, ${if state then "state" else "execution"} limit $limit less one: ") {
        node.statuses(prove(lowered(filled, i, state))).exists(_.forall(_ == 1)) shouldBe false
      }

  // ── eth_fillTransaction ────────────────────────────────────────────────────────────────────────────────────────

  "eth_fillTransaction" should "fill a frame transaction that needs only its proof to be valid" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    val filled = node.fill(request(Seq(proofFrame, selfVerify, send(Eoa, ""","value":"0x1"""")))).value
    filled.chainId shouldBe chainId
    filled.nonce shouldBe 5
    filled.maxPriorityFeePerGas shouldBe Tip
    filled.frames.map(f => (f.executionLimit, f.stateLimit)) shouldBe Vector(
      (BigInt(3100), BigInt(0)), // the warm access and the verifier
      (BigInt(100), BigInt(0)), // the default code: the access to the sender
      (BigInt(3000), BigInt(183600)) // a cold account, created by the value
    )
    filled.frames(0).data shouldBe claim // as it was asked
    // twice the base fee and the tip, on the gas of the transaction with its proof
    filled.maxFee shouldBe FrameTransaction.maxGas(prove(filled)) * (7 * 2 + Tip)
    shouldBeTight(node, filled)
  }

  it should "find limits that are enough and no more" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    // a nested call that must be left 63/64 of the gas; state gas given back; a slot written by two frames
    for frames <- Seq(
        Seq(send(Forwarder)),
        Seq(send(Clearer)),
        Seq(send(Store), send(Store)),
        Seq(send(Store), send(Forwarder))
      )
    do
      withClue(frames.mkString(" ")) {
        shouldBeTight(node, node.fill(request(proofFrame +: selfVerify +: frames)).value)
      }
  }

  it should "leave enough gas for a call whose failure the frame does not report" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    val filled = node.fill(request(Seq(proofFrame, selfVerify, send(Swallower)))).value
    node.runBlock(prove(filled)).value.worldState.getStorage(Store).load(UInt256(1)) shouldBe BigInt(1)
    filled.frames(2).executionLimit should be < BigInt(20_000)
  }

  it should "find the limits of as many frames as a transaction may have" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    val filled = node.fill(request(proofFrame +: selfVerify +: Seq.fill(62)(send(Forwarder)))).value
    node.statuses(prove(filled)) shouldBe Right(Seq.fill(64)(1))
  }

  it should "find the limits of a wallet's, a paymaster's and an expiry verifier's frames" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    shouldBeTight(node, node.fill(request(Seq(selfVerify, send(Store)), from = Wallet)).value)
    val pay = s"""{"mode":"0x1","flags":"0x1","target":"${hex(Sponsor)}"}"""
    shouldBeTight(node, node.fill(request(Seq(proofFrame, """{"mode":"0x1","flags":"0x2"}""", pay, send(Store)))).value)
    val expiry =
      s"""{"mode":"0x1","target":"${hex(FrameTransaction.ExpiryVerifier)}","data":"0x0000000000000258"}"""
    val filled = node.fill(request(Seq(proofFrame, expiry, selfVerify, send(Store)))).value
    filled.frames(1).stateLimit shouldBe 0
    shouldBeTight(node, filled)
  }

  it should "find the limits of an atomic batch, and refuse one that reverts" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    val batched = ""","flags":"0x4""""
    shouldBeTight(node, node.fill(request(Seq(proofFrame, selfVerify, send(Store, batched), send(Clearer)))).value)
    val error = node.fill(request(Seq(proofFrame, selfVerify, send(Store, batched), send(Reverter)))).left.value
    error.code shouldBe 3
    error.message should startWith("frame 3: execution reverted")
    error.data shouldBe Some(JString("0xdeadbeef"))
  }

  it should "keep a limit that is given, zero included" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    val given60k = send(Store, ""","executionGas":"0xea60"""")
    val filled = node.fill(request(Seq(proofFrame, selfVerify, given60k))).value
    filled.frames(2).executionLimit shouldBe 60_000
    filled.frames(2).stateLimit shouldBe 97_920
    node.fill(request(Seq(proofFrame, selfVerify, send(Store, ""","stateGas":"0x0"""")))).isLeft shouldBe true
  }

  it should "fill for a leanSPHINCS proof still to come" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    val pqClaim = FrameTransaction.encodeClaim(ByteString(Array.fill[Byte](40)(7)), ByteString(new Array[Byte](40)))
    val pq = s"""{"mode":"0x3","target":"${hex(FrameTransaction.LeanSphincsVerifier)}","data":"${hex(pqClaim)}"}"""
    val filled = node.fill(request(Seq(pq, selfVerify), from = Wallet)).value
    filled.frames(0).executionLimit shouldBe 23_600
    filled.frames(0).data shouldBe pqClaim
    val proof = ByteString(Array.fill[Byte](ProtocolVerifiers.LeanSphincsInputSize - pqClaim.length)(9))
    val proven = filled.copy(frames = filled.frames.updated(0, filled.frames(0).copy(data = pqClaim ++ proof)))
    filled.maxFee shouldBe FrameTransaction.maxGas(proven) * (7 * 2 + Tip)
    // the assumption stays in the fill: a block refuses the same transaction with a proof that does not hold
    node.statuses(proven).left.value should include("the claim does not hold")
  }

  it should "run a contract verifier that has all it needs, and ask for gas when its proof is a placeholder" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    def proof(data: ByteString, extra: String = "", to: Address = TrueVerifier) =
      s"""{"mode":"0x3","target":"${hex(to)}","data":"${hex(data)}"$extra}"""
    val zeros = claim ++ ByteString(new Array[Byte](10))
    val gas = ""","executionGas":"0x2710""""
    shouldBeTight(node, node.fill(request(Seq(proof(claim), selfVerify), from = Wallet)).value)
    node.fill(request(Seq(proof(zeros), selfVerify), from = Wallet)).left.value.message should
      include("frame 0: executionGas is required")
    node.fill(request(Seq(proof(zeros, gas), selfVerify), from = Wallet)).value.frames(0).executionLimit shouldBe 10_000
    node
      .fill(request(Seq(proof(zeros, ""","executionGas":"0x64""""), selfVerify), from = Wallet))
      .left
      .value
      .message should
      include("to call the verifier")
    // nothing at the target could ever hold the claim: no code, a precompile
    for to <- Seq(Eoa, Address(2)) do
      node.fill(request(Seq(proof(zeros, gas, to), selfVerify), from = Wallet)).left.value.message should
        include("has no code of its own")
  }

  it should "leave a signed transaction as it is, and never complete one" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    val signed = prove(node.fill(request(Seq(proofFrame, selfVerify, send(Store)))).value)
    val args = TxArgs(
      from = Some(senderAddress),
      chainId = Some(ChainId(chainId)),
      nonce = Some(signed.nonce),
      maxPriorityFeePerGas = Some(signed.maxPriorityFeePerGas),
      maxFee = Some(signed.maxFee),
      frames = Some(
        signed.frames.toList.map(f =>
          FrameRequest(f.mode, f.flags, f.target, Some(f.executionLimit), Some(f.stateLimit), f.value, f.data)
        )
      )
    )
    node.fillArgs(args).value shouldBe signed
    val frames = args.frames.get
    val incomplete = Seq(
      args.copy(chainId = None),
      args.copy(nonce = None),
      args.copy(maxPriorityFeePerGas = None),
      args.copy(maxFee = None),
      args.copy(frames = Some(frames.updated(2, frames(2).copy(executionGas = None)))),
      args.copy(frames = Some(frames.updated(1, frames(1).copy(stateGas = None))))
    )
    for a <- incomplete do
      val error = node.fillArgs(a).left.value
      error.code shouldBe -32602
      error.message should include("carries a proof must have its")
  }

  it should "report a frame that reverts with its data, at whatever gas" taggedAs (UnitTest, RPCTest) in {
    val error = new Node().fill(request(Seq(proofFrame, selfVerify, send(Reverter)))).left.value
    error.code shouldBe 3
    error.message should startWith("frame 2: execution reverted")
    error.data shouldBe Some(JString("0xdeadbeef"))
  }

  it should "check the finished transaction at the block's fees" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    def paidBy(a: Address) =
      request(
        Seq(proofFrame, """{"mode":"0x1","flags":"0x2"}""", s"""{"mode":"0x1","flags":"0x1","target":"${hex(a)}"}""")
      )
    node.fill(paidBy(Sponsor)).isRight shouldBe true
    // passes the probes, which run at no base fee
    node.fill(paidBy(FeeAwareSponsor)).isLeft shouldBe true
    node.fill(paidBy(PoorSponsor)).isLeft shouldBe true
    // approves only at a real base fee, which no free probe has
    shouldBeTight(node, node.fill(paidBy(PricedSponsor)).value)
    // says why it does not pay
    val refusal = node.fill(paidBy(TalkativeSponsor)).left.value
    (refusal.code, refusal.data) shouldBe (3, Some(JString("0xdeadbeef")))
    // writes the gas price: no state at no price, a new slot at a real one
    val priced = node.fill(request(Seq(proofFrame, selfVerify, send(PriceStore)))).value
    priced.frames(2).stateLimit shouldBe 97_920
    shouldBeTight(node, priced)
    // nobody pays; the fee given is too low
    node.fill(request(Seq(proofFrame, """{"mode":"0x1","flags":"0x2"}"""))).left.value.message should
      include("no frame approved payment")
    val low = node.fill(request(Seq(proofFrame, selfVerify), ""","maxFee":"0x1"""")).left.value
    low.code shouldBe -32602
  }

  it should "budget for blobs" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    val frames = Seq(proofFrame, selfVerify)
    val hash = "0x01" + "00" * 31
    val plain = node.fill(request(frames)).value
    val blob = node.fill(request(frames, s""","blobVersionedHashes":["$hash"]""")).value
    blob.blobVersionedHashes.map(h => hex(h.value)) shouldBe List(hash)
    blob.maxFee - plain.maxFee should be >= BigInt(2) * 131072 // twice the least blob base fee, 1 wei
  }

  it should "stay within the RPC gas cap" taggedAs (UnitTest, RPCTest) in {
    val frames = Seq(proofFrame, selfVerify, send(Store))
    val needed = FrameTransaction.maxGas(prove(new Node().fill(request(frames)).value))
    new Node(gasCap = needed).fill(request(frames)).isRight shouldBe true
    new Node(gasCap = needed - 1).fill(request(frames)).isLeft shouldBe true
  }

  it should "refuse a request that is not a frame transaction's" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    val ok = Seq(proofFrame, selfVerify)
    def proof(data: String) = s"""{"mode":"0x3","target":"${hex(FrameTransaction.Secp256k1Verifier)}","data":"$data"}"""
    val refused = Seq(
      "no frame" -> request(Nil),
      "65 frames" -> request(proofFrame +: Seq.fill(64)(selfVerify)),
      "nonceKeys" -> request(ok, ""","nonceKeys":["0x1"]"""),
      "a foreign field" -> request(ok, s""","to":"${hex(Eoa)}""""),
      "gas" -> request(ok, ""","gas":"0x5208""""),
      "maxFeePerGas" -> request(ok, ""","maxFeePerGas":"0x1""""),
      "maxFee without frames" -> s"""{"from":"${hex(Eoa)}","to":"${hex(Eoa)}","maxFee":"0x1"}""",
      "no from" -> s"""{"frames":[$selfVerify]}""",
      "no mode" -> request(Seq("""{"flags":"0x3"}""")),
      "an unknown frame key" -> request(Seq(proofFrame, """{"mode":"0x1","flags":"0x3","gasLimit":"0x1"}""")),
      "an unknown mode" -> request(Seq(proofFrame, """{"mode":"0x9"}""")),
      "a partial proof" -> request(Seq(proof(hex(claim) + "00"), selfVerify)),
      "no claim" -> request(Seq(proof("0x"), selfVerify)),
      "a 40-byte key" -> request(Seq(proof("0x2828" + "01" * 80), selfVerify))
    )
    for (what, json) <- refused do withClue(s"$what: ")(node.fill(json).left.value.code shouldBe -32602)
    node.fill(request(ok, ""","nonceKeys":[]""")).isRight shouldBe true
    // geth's error, as for every other type
    node.fill(request(ok, s""","chainId":"0x${(chainId + 1).toString(16)}"""")).left.value shouldBe
      TxArgsError.ChainIdMismatch(chainId + 1, chainId).toJsonRpcError
  }

  it should "refuse type 0x06 before Bogotá and on ETC" taggedAs (UnitTest, RPCTest) in {
    val frames = request(Seq(proofFrame, selfVerify))
    new Node(amsterdamConfig).fill(frames).left.value.message should include("Bogota")
    new Node(bogota.copy(networkType = NetworkType.ETC)).fill(frames).left.value.message should include("Stinger")
  }

  it should "answer PR-907's unsigned transaction and nothing else" taggedAs (UnitTest, RPCTest) in {
    val filled = new Node().fill(request(Seq(proofFrame, selfVerify))).value
    val json = EthJsonMethodsImplicits.eth_fillTransaction.encodeJson(
      PersonalService.FillTransactionResponse(SignTransactionResult(SignedTransaction(filled), None))
    )
    json match
      case JObject(List(("tx", JObject(fields)))) =>
        fields.map(_._1) should contain theSameElementsAs
          Seq("type", "chainId", "nonceKeys", "nonce", "from", "frames", "maxPriorityFeePerGas", "maxFee")
        fields.toMap.apply("type") shouldBe JString("0x6")
        fields.toMap.apply("from") shouldBe JString(hex(senderAddress))
        fields.toMap.apply("frames") match
          case JArray(JObject(first) :: _) =>
            first.toMap.apply("executionGas") shouldBe JString("0xc1c")
            first.toMap.apply("stateGas") shouldBe JString("0x0")
            first.toMap.apply("data") shouldBe JString(hex(claim))
          case other => fail(s"frames: $other")
      case other => fail(s"answer: $other")
  }

  "The methods that take no frame transaction" should "refuse its fields" taggedAs (UnitTest, RPCTest) in {
    val json = parse(request(Seq(proofFrame, selfVerify)))
    TxArgsJson.decodeForCall(json, 0).left.value shouldBe TxArgsError.FrameTxNotSupported.toJsonRpcError
    // an empty nonceKeys is allowed anywhere
    TxArgsJson.decodeForCall(parse(s"""{"to":"${hex(Eoa)}","nonceKeys":[]}"""), 0).isRight shouldBe true
    val args = TxArgsJson.decodeForSend(json, 0).value
    args.toTransaction(bogota.chainId).left.value shouldBe TxArgsError.FrameTxNotSupported
    val simulateV1 = JArray(List(JObject("blockStateCalls" -> JArray(List(JObject("calls" -> JArray(List(json))))))))
    EthSimulateJsonMethodsImplicits.eth_simulateV1.decodeJson(Some(simulateV1)).left.value shouldBe
      TxArgsError.FrameTxNotSupported.toJsonRpcError
  }

  // ── eth_simulateFrameTransaction ───────────────────────────────────────────────────────────────────────────────

  private def signed(frames: Seq[Frame], nonce: BigInt = 5, maxFee: BigInt = BigInt(10).pow(15)): FrameTransaction =
    FrameTestTxs.signed(senderKeyPair, chainId, frames, nonce = nonce, maxFee = maxFee, tip = 1)
  private val body = FrameTestTxs.call(Eoa)

  "eth_simulateFrameTransaction" should "judge the prefix and run the frames" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    val tx = prove(node.fill(request(Seq(proofFrame, selfVerify, send(Store)))).value)
    val answer = node.simulate(tx).value
    answer.maxCost shouldBe tx.maxFee
    answer.verdict match
      case Verdict.Passed(PrefixShape.SelfVerify, payer, Right(executed)) =>
        payer shouldBe senderAddress
        executed.succeeded shouldBe true
        val block = node.runBlock(tx).value
        executed.gasUsed shouldBe block.executionGasUsed.max(block.stateGasUsed)
        executed.frames shouldBe block.receipts.collect { case r: FrameTxReceipt => r.frames }.flatten
      case other => fail(s"$other")
    // nothing is kept: the same answer again, and the head's state as it was
    node.simulate(tx).value shouldBe answer
    node.ledger.worldAt(node.head).getAccount(senderAddress).map(_.nonce) shouldBe Some(UInt256(5))
  }

  it should "name the shape, the payer and what a paymaster's prefix does" taggedAs (UnitTest, RPCTest) in {
    new Node().verdict(signed(FrameTestTxs.onlyVerifyThenPay(Sponsor) :+ body)) match
      case Verdict.Passed(PrefixShape.OnlyVerifyPay, Sponsor, Right(e)) => e.succeeded shouldBe true
      case other                                                        => fail(s"$other")
  }

  it should "name a prefix that deploys the sender" taggedAs (UnitTest, RPCTest) in {
    def shape(frames: Seq[Frame]) =
      FramePoolAdmission.classify(signed(FrameTestTxs.deploy() +: frames)).map(PrefixShape.of).value
    shape(Seq(FrameTestTxs.selfVerify())) shouldBe PrefixShape.DeploySelfVerify
    shape(FrameTestTxs.onlyVerifyThenPay(Sponsor)) shouldBe PrefixShape.DeployOnlyVerifyPay
  }

  it should "give the pool's reason for a prefix that does not pass, with the shape once it is known" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    val self = FrameTestTxs.selfVerify()
    def violation(tx: FrameTransaction, shape: Option[PrefixShape]): String = node.verdict(tx) match
      case Verdict.Refused(why, `shape`) => why
      case other                         => fail(s"$other")
    val known = Some(PrefixShape.SelfVerify)
    violation(signed(Seq(self, body), nonce = 4), known) should startWith("nonce too low")
    violation(signed(Seq(self, body), nonce = 6), known) should startWith("nonce too high")
    violation(signed(Seq(FrameTestTxs.expiry(499), self, body)), known) should include("499")
    violation(signed(Seq(self, body)).copy(nonce = 5, maxPriorityFeePerGas = 2), known) should
      include("the claim does not hold") // the proof is another transaction's
    violation(signed(Seq(self, body), maxFee = Rich * 2), known) should startWith("insufficient funds")
    violation(signed(Seq(body)), None) should startWith("unrecognized frame validation prefix")
    violation(FrameTestTxs.signed(senderKeyPair, chainId + 1, Seq(self), nonce = 5), None) should startWith("chainId")
    // reads state the trace rules ban
    violation(signed(FrameTestTxs.onlyVerifyThenPay(FeeAwareSponsor)), Some(PrefixShape.OnlyVerifyPay)) should
      include("trace violation")
  }

  it should "agree with the pool's admission" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    given BlockchainConfig = bogota
    val self = FrameTestTxs.selfVerify()
    for tx <- Seq(
        signed(Seq(self, body)),
        signed(Seq(self, body), nonce = 6),
        signed(Seq(body)),
        signed(Seq(FrameTestTxs.selfVerify(exec = 99), body)),
        signed(FrameTestTxs.onlyVerifyThenPay(Sponsor) :+ body), // simulated from here: they run code
        signed(FrameTestTxs.onlyVerifyThenPay(FeeAwareSponsor) :+ body),
        signed(FrameTestTxs.onlyVerifyThenPay(TalkativeSponsor) :+ body),
        signed(Seq(FrameTestTxs.selfVerify(exec = 100_001), body))
      )
    do
      val pool = FramePoolAdmission
        .admission(tx, ForkPoint.admission(node.head))
        .left
        .toOption
        .orElse(
          FramePoolAdmission
            .stateRejection(tx, node.world.getAccount(senderAddress).get, node.head, node.world.getAccount(_))
        )
        .orElse(
          FramePoolAdmission
            .simulationRejection(
              tx,
              FramePoolAdmission.classify(tx).value,
              node.world.getAccount(senderAddress).get,
              node.head,
              Some(new FramePrefixSimulator(node.blockchainReader, node.storagesInstance.storages.evmCodeStorage))
            )
            .left
            .toOption
        )
        .map(_.message)
      val here = node.verdict(tx) match
        case Verdict.Refused(why, _) => Some(why)
        case _                       => None
      here shouldBe pool
  }

  it should "do what a block does for a sender that does not exist yet" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    val key = generateKeyPair(setup.secureRandom)
    val Seq(verify, pay) = FrameTestTxs.onlyVerifyThenPay(Sponsor): @unchecked
    def tx(state: BigInt) = FrameTestTxs.signed(
      key,
      chainId,
      Seq(verify, pay.copy(stateLimit = state), FrameTestTxs.call(Eoa)),
      maxFee = BigInt(10).pow(15),
      tip = 1
    )
    node.verdict(tx(200_000)) match
      case Verdict.Passed(PrefixShape.OnlyVerifyPay, Sponsor, Right(e)) =>
        val block = node.runBlock(tx(200_000)).value
        e.frames shouldBe block.receipts.collect { case r: FrameTxReceipt => r.frames }.flatten
      case other => fail(s"$other")
    node.verdict(tx(0)) shouldBe a[Verdict.Refused]
  }

  it should "report a frame after the prefix that reverts as an execution, not a violation" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    new Node().verdict(signed(Seq(FrameTestTxs.selfVerify(), FrameTestTxs.call(Reverter)))) match
      case Verdict.Passed(_, _, Right(e)) => e.frames.map(_.status.toInt) shouldBe Vector(1, 1, 0)
      case other                          => fail(s"$other")
  }

  it should "keep a valid prefix valid when a block could not run the frames" taggedAs (UnitTest, RPCTest) in {
    val self = FrameTestTxs.selfVerify()
    def executionError(node: Node, tx: FrameTransaction): String = node.verdict(tx) match
      case Verdict.Passed(_, _, Left(why)) => why
      case other                           => fail(s"$other")
    executionError(new Node(), signed(Seq(self, body), maxFee = 1000)) should include("required_max_fee")
    executionError(new Node(gasCap = 50_000), signed(Seq(self, body))) should include("exceeds the gas cap")
  }

  it should "answer an error for what it cannot judge" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    val tx = signed(Seq(FrameTestTxs.selfVerify(), body))
    val raw = ByteString(FrameTransaction.encode(tx))
    def code(envelope: ByteString, n: Node = node, block: BlockParam = BlockParam.Latest) =
      n.service
        .simulateFrameTransaction(SimulateFrameTransactionRequest(envelope, block))
        .unsafeRunSync()
        .left
        .value
        .code
    code(raw, new Node(amsterdamConfig)) shouldBe -32001
    code(raw, new Node(bogota.copy(networkType = NetworkType.ETC))) shouldBe -32001
    code(ByteString.empty) shouldBe -32602
    code(ByteString(2) ++ raw.tail) shouldBe -32602
    code(raw ++ ByteString(0)) shouldBe -32602
    code(raw.dropRight(1)) shouldBe -32602
    code(
      ByteString(FrameTransaction.encode(tx.copy(maxFee = 0, maxPriorityFeePerGas = 1, frames = Vector.empty)))
    ) shouldBe
      -32602
    node.simulate(tx, BlockParam.WithNumber(999)).isLeft shouldBe true
    // a block whose state is not held
    val pruned = node.head.copy(number = BlockNumber(51), stateRoot = TrieRoot(ByteString(kec256("gone".getBytes))))
    node.blockchainWriter
      .save(Block(pruned, BlockBody(Nil, Nil, Some(Nil))), Nil, ChainWeight.zero, saveAsBestBlock = true)
    val unheld = node.simulate(tx).left.value
    unheld.code should not be -32602
    unheld.code should not be -32001
    val fill = TxArgsJson.decodeForSend(parse(request(Seq(proofFrame, selfVerify, send(Store)))), 0).value
    FrameTxFill(fill, node.env.copy(head = pruned), new EthInfoTxGasEstimator(node.service))
      .unsafeRunSync()
      .left
      .value
      .code shouldBe unheld.code
  }

  it should "speak PR-894's JSON" taggedAs (UnitTest, RPCTest) in {
    import FrameTxJson.eth_simulateFrameTransaction as codec
    val raw = JString("0x06c0")
    codec.decodeJson(Some(JArray(List(raw)))).value shouldBe
      SimulateFrameTransactionRequest(code("06c0"), BlockParam.Latest)
    codec.decodeJson(Some(JArray(List(raw, JString("0x10"))))).value.block shouldBe BlockParam.WithNumber(16)
    for bad <- Seq(None, Some(JArray(Nil)), Some(JArray(List(JInt(1)))), Some(JArray(List(raw, raw, raw)))) do
      codec.decodeJson(bad).left.value.code shouldBe -32602

    def keys(tx: FrameTransaction): Map[String, JValue] = codec.encodeJson(new Node().simulate(tx).value) match
      case JObject(fields) => fields.toMap
      case other           => fail(s"$other")
    val passed = keys(signed(Seq(FrameTestTxs.selfVerify(), body)))
    passed.keySet shouldBe Set("valid", "prefixShape", "payer", "maxCost", "gasUsed", "executionStatus", "frames")
    passed("valid") shouldBe JBool(true)
    passed("prefixShape") shouldBe JString("SelfVerify")
    passed("executionStatus") shouldBe JString("success")
    val refused = keys(signed(Seq(FrameTestTxs.selfVerify(), body), nonce = 6))
    refused.keySet shouldBe Set("valid", "prefixShape", "maxCost", "violation")
    refused("valid") shouldBe JBool(false)
  }
