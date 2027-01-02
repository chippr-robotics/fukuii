package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.parse
import org.scalatest.EitherValues
import org.scalatest.OptionValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.generateKeyPair
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.crypto.sha256
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.jsonrpc.CallTxBuilder.CallMessage
import com.chipprbots.ethereum.jsonrpc.EthInfoService.*
import com.chipprbots.ethereum.jsonrpc.EthSimulateService.BlockOverrides
import com.chipprbots.ethereum.jsonrpc.EthSimulateService.StateOverride
import com.chipprbots.ethereum.ledger.AmsterdamFixtureVectors
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxyStorage
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.ledger.StxLedger.CallEstimateFailure
import com.chipprbots.ethereum.ledger.TxResult
import com.chipprbots.ethereum.ledger.VMImpl
import com.chipprbots.ethereum.ledger.rootOnceSaved
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.PrefixedRLPEncodable
import com.chipprbots.ethereum.rlp.RLPImplicitConversions.toEncodeable
import com.chipprbots.ethereum.rlp.RLPImplicits.given
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ForkTimestamps
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.CallTracer
import com.chipprbots.ethereum.vm.EvmThreads
import com.chipprbots.ethereum.vm.OutOfGas
import com.chipprbots.ethereum.vm.ProgramContext
import com.chipprbots.ethereum.vm.ProgramResult
import com.chipprbots.ethereum.vm.RefusedThreads

/** #1629 S3: every message-call endpoint runs [[TxArgs]] through [[CallTxBuilder]] and `StxLedger.simulateCall` /
  * `estimateCallGas`, so each transaction type is honoured as go-ethereum's call path honours it (internal/ethapi
  * `ToMessage` / `doCall`, core `ApplyMessage`). Executed against a real ledger on an Osaka (pre-Amsterdam) ETH block
  * with base fee 7, and on ETC before Olympia Zero for the per-chain gating.
  */
// scalastyle:off magic.number
class TypedCallPathSpec
    extends AnyFlatSpec
    with Matchers
    with EitherValues
    with OptionValues
    with AmsterdamFixtureVectors:

  implicit val runtime: IORuntime = IORuntime.global

  private def code(hex: String): ByteString = ByteString(Hex.decode(hex))

  // GASPRICE, BASEFEE -> 64 bytes
  private val FeeEcho = Address(0xfee1)
  private val FeeEchoCode = code("3a6000524860205260406000f3")
  // NUMBER -> 32 bytes
  private val NumberEcho = Address(0xfee2)
  private val NumberEchoCode = code("4360005260206000f3")
  // BLOBHASH(0) -> 32 bytes
  private val BlobReader = Address(0xfee3)
  private val BlobReaderCode = code("60004960005260206000f3")
  // SLOAD(1), stop
  private val SlotReader = Address(0xfee4)
  private val SlotReaderCode = code("6001545000")
  // ADDRESS -> 32 bytes (the delegation target)
  private val AddressEcho = Address(0xfee5)
  private val AddressEchoCode = code("3060005260206000f3")
  // GAS -> 32 bytes
  private val GasEchoCode = code("5a60005260206000f3")
  private val GasEcho = Address(0xfee9)
  // SLOAD(0), SLOAD(5), BALANCE(Probe), CALL(identity precompile 0x04), stop
  private val Probe = Address(0xbbbb)
  private val Collector = Address(0xfee6)
  private val CollectorCode = code(
    "600054506005545073" + "000000000000000000000000000000000000bbbb" + "3150" +
      "60006000600060006000600461fffff150" + "00"
  )

  private val baseFee = BigInt(7)
  private val osakaHeader: BlockHeader = preAmsterdamHeader(46, 300)

  private val authorityKey: AsymmetricCipherKeyPair = generateKeyPair(setup.secureRandom)
  private val authority: Address = Address(authorityKey)
  private val unfunded: Address = Address(0xdead)

  private val etcConfig: BlockchainConfig =
    preAmsterdamConfig
      .copy(networkType = NetworkType.ETC, forkTimestamps = ForkTimestamps())
  private val etcHeader: BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(100), extraFields = HefEmpty)

  private class Node(
      config: BlockchainConfig = preAmsterdamConfig,
      header: BlockHeader = osakaHeader,
      // more accounts in the block's state, not as overrides: what a plain eth_call runs against
      extraState: InMemoryWorldStateProxy => InMemoryWorldStateProxy = identity
  ) extends EphemBlockchainTestSetup:
    implicit override lazy val blockchainConfig: BlockchainConfig = config

    lazy val ledger: StxLedger =
      new StxLedger(
        blockchainReader,
        storagesInstance.storages.evmCodeStorage,
        mining.blockPreparator,
        this
      )

    private def withContract(
        w: InMemoryWorldStateProxy,
        address: Address,
        c: ByteString,
        slots: Map[Int, Int] = Map()
    ): InMemoryWorldStateProxy =
      val w1 = w.saveAccount(address, Account(codeHash = CodeHash(kec256(c)))).saveCode(address, c)
      w1.saveStorage(address, slots.foldLeft(w1.getStorage(address)) { case (s, (k, v)) => s.store(k, v) })

    val world: InMemoryWorldStateProxy =
      val empty = InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        scratchState,
        (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
        UInt256.Zero,
        ByteString(MerklePatriciaTrie.EmptyRootHash),
        noEmptyAccounts = true,
        ethCompatibleStorage = true
      )
      val funded = empty
        .saveAccount(senderAddress, Account(balance = UInt256(BigInt(10).pow(24))))
        .saveAccount(Probe, Account(balance = UInt256(1)))
      val contracts = List(
        (FeeEcho, FeeEchoCode),
        (NumberEcho, NumberEchoCode),
        (BlobReader, BlobReaderCode),
        (AddressEcho, AddressEchoCode),
        (Collector, CollectorCode)
      ).foldLeft(funded) { case (w, (a, c)) => withContract(w, a, c) }
      InMemoryWorldStateProxy.persistStateAndWriteCode(
        extraState(withContract(contracts, SlotReader, SlotReaderCode, Map(1 -> 42)))
      )

    val head: BlockHeader = header.copy(stateRoot = TrieRoot(world.stateRootHash))
    holdState(Block(head, BlockBody(Nil, Nil, Some(Nil))))

    def message(
        args: TxArgs,
        overrides: Option[BlockOverrides] = None,
        skipExecutionGasCap: Boolean = true
    ): CallTxBuilder.CallMessage =
      CallTxBuilder
        .build(
          args.validateForCall.value,
          head,
          overrides,
          Address(0),
          args.gas.fold(BigInt(1_000_000))(_.value),
          Map(),
          skipExecutionGasCap
        )
        .value

    def call(args: TxArgs, overrides: Option[BlockOverrides] = None): Either[String, TxResult] =
      val m = message(args, overrides)
      ledger
        .simulateCall(m.stx, m.header, ledger.callWorld(head, m.header), m.options, None)
        .left
        .map(_.message)
        .map(_.txResult)

    def output(args: TxArgs, overrides: Option[BlockOverrides] = None): ByteString =
      call(args, overrides).value.vmReturnData

    def estimate(args: TxArgs, gas: BigInt = 1_000_000): Either[StxLedger.CallEstimateFailure, BigInt] =
      val m = message(args.copy(gas = Some(GasAmount(gas))), skipExecutionGasCap = false)
      ledger.estimateCallGas(m.stx, m.header, ledger.callWorld(head, m.header), m.options)

    // syncController / scheduler / keyStore are never reached by the call methods (every request names `from`)
    lazy val service = new EthInfoService(
      blockchain,
      blockchainReader,
      config,
      mining,
      ledger,
      null,
      null,
      Capability.ETH68,
      Timeout(5.seconds),
      null
    )

    /** [[service]] with the RPC gas cap disabled (`gas-cap = 0`). */
    lazy val uncappedService = new EthInfoService(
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
      gasCap = BigInt(0)
    )

  private def word(v: BigInt): ByteString = ByteString(Hex.decode(f"$v%064x"))
  private def args(to: Address, extra: TxArgs => TxArgs = identity): TxArgs =
    extra(TxArgs(from = Some(senderAddress), to = Some(to)))

  // ── Legacy: byte-identical to the path it replaces ─────────────────────────────────────────────────────────────

  "simulateCall" should "return exactly what simulateTransaction returns for a legacy call" taggedAs (
    UnitTest,
    RPCTest
  ) in
    (new Node:
      for gp <- List(BigInt(0), BigInt(9)) do
        val m = message(args(SlotReader, _.copy(gasPrice = Some(GasPrice(gp)))))
        m.stx.tx.tx shouldBe a[LegacyTransaction]
        val outcome = ledger.simulateCall(m.stx, m.header, ledger.callWorld(head, m.header), m.options, None).value
        outcome.codeDepositShortfall shouldBe false
        val viaCall = outcome.txResult
        val viaTx = ledger.simulateTransaction(m.stx, m.header, ledger.callWorld(head, m.header))
        (viaCall.gasUsed, viaCall.vmReturnData, viaCall.vmError, viaCall.logs) shouldBe
          (viaTx.gasUsed, viaTx.vmReturnData, viaTx.vmError, viaTx.logs)
        viaCall.worldState.rootOnceSaved shouldBe viaTx.worldState.rootOnceSaved

        val t1 = new CallTracer()
        val t2 = new CallTracer()
        ledger.simulateCall(m.stx, m.header, ledger.callWorld(head, m.header), m.options, Some(t1))
        ledger.simulateTransactionWithTracer(m.stx, m.header, ledger.callWorld(head, m.header), t2)
        t1.getResult shouldBe t2.getResult
    )

  "estimateCallGas" should "answer what binarySearchGasEstimation answers for a legacy call" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    val m: CallMessage = message(args(SlotReader, _.copy(gas = Some(GasAmount(1_000_000)))))
    ledger.estimateCallGas(m.stx, m.header, ledger.callWorld(head, m.header), m.options).value shouldBe
      ledger.binarySearchGasEstimation(m.stx, m.header, ledger.callWorld(head, m.header))

  // ── Fees (geth ToMessage) ──────────────────────────────────────────────────────────────────────────────────────

  "eth_call fees" should "price a 1559 message at min(maxFee, baseFee + tip) and keep BASEFEE" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    val withFees: TxArgs = args(FeeEcho, _.copy(maxFeePerGas = Some(100), maxPriorityFeePerGas = Some(3)))
    message(withFees).stx.tx.tx shouldBe a[TransactionWithDynamicFee]
    output(withFees) shouldBe word(baseFee + 3) ++ word(baseFee)
    // capped by maxFeePerGas (execution-apis call-callenv-options-eip1559 shape: echoed GASPRICE = maxFee - 1 there)
    output(args(FeeEcho, _.copy(maxFeePerGas = Some(8), maxPriorityFeePerGas = Some(3)))) shouldBe word(8) ++ word(7)
    // maxFeePerGas alone: tip 0, price = baseFee
    output(args(FeeEcho, _.copy(maxFeePerGas = Some(100)))) shouldBe word(7) ++ word(7)

  it should "use a legacy gasPrice as is" taggedAs (UnitTest, RPCTest) in new Node:
    output(args(FeeEcho, _.copy(gasPrice = Some(GasPrice(9))))) shouldBe word(9) ++ word(7)

  it should "lower the base fee to 0 when the message's price is 0 (no fee fields, or zero ones)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    output(args(FeeEcho)) shouldBe word(0) ++ word(0)
    output(args(FeeEcho, _.copy(gasPrice = Some(GasPrice(0))))) shouldBe word(0) ++ word(0)
    output(args(FeeEcho, _.copy(maxFeePerGas = Some(0)))) shouldBe word(0) ++ word(0)

  it should "refuse fee caps the block cannot accept, with go-ethereum's messages" taggedAs (UnitTest, RPCTest) in
    (new Node:
      call(args(FeeEcho, _.copy(maxFeePerGas = Some(5), maxPriorityFeePerGas = Some(1)))).left.value should startWith(
        "max fee per gas less than block base fee: address "
      )
      call(args(FeeEcho, _.copy(maxFeePerGas = Some(10), maxPriorityFeePerGas = Some(11)))).left.value should include(
        "max priority fee per gas higher than max fee per gas"
      )
      call(args(FeeEcho, _.copy(gasPrice = Some(GasPrice(6))))).left.value should include(
        "maxFeePerGas: 6, baseFee: 7"
      )
    )

  it should "require funds only when the message pays for gas or value" taggedAs (UnitTest, RPCTest) in new Node:
    // execution-apis call-unfunded-sender: no fee fields, zero value -> runs
    call(TxArgs(from = Some(unfunded), to = Some(Probe))).isRight shouldBe true
    call(TxArgs(from = Some(unfunded), to = Some(Probe), gasPrice = Some(GasPrice(9)))).left.value shouldBe
      s"insufficient funds for gas * price + value: address 0x000000000000000000000000000000000000dEaD have 0 want ${BigInt(1_000_000) * 9}"
    call(TxArgs(from = Some(unfunded), to = Some(Probe), value = Some(1))).left.value should include("want 1")

  it should "refuse a gas limit below the intrinsic cost" taggedAs (UnitTest, RPCTest) in new Node:
    call(args(Probe, _.copy(gas = Some(GasAmount(20000))))).left.value shouldBe
      "intrinsic gas too low: have 20000, want 21000"

  // ── Access list (EIP-2929 pre-warming) ─────────────────────────────────────────────────────────────────────────

  "eth_call accessList" should "warm the listed slot and charge for the list, as a type-1 transaction does" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    val plain: BigInt = call(args(SlotReader)).value.gasUsed
    val listed: BigInt = call(
      args(SlotReader, _.copy(accessList = Some(List(AccessListItem(SlotReader, List(StorageKey(1)))))))
    ).value.gasUsed
    // + 2,400 (address) + 1,900 (slot) intrinsic, - (2,100 cold - 100 warm) SLOAD
    listed - plain shouldBe BigInt(2300)
    message(args(SlotReader, _.copy(accessList = Some(Nil)))).stx.tx.tx shouldBe a[TransactionWithAccessList]

  // ── Blobs ──────────────────────────────────────────────────────────────────────────────────────────────────────

  "eth_call blobVersionedHashes" should "be visible to BLOBHASH" taggedAs (UnitTest, RPCTest) in new Node:
    val hash: ByteString = ByteString(Hex.decode("01" + "ab" * 31))
    val blobArgs: TxArgs = args(BlobReader, _.copy(blobVersionedHashes = Some(List(BlobVersionedHash(hash)))))
    message(blobArgs).stx.tx.tx shouldBe a[BlobTransaction]
    output(blobArgs) shouldBe hash

  it should "be refused with a bad version or none at all" taggedAs (UnitTest, RPCTest) in new Node:
    val bad: ByteString = ByteString(Hex.decode("02" + "ab" * 31))
    call(args(BlobReader, _.copy(blobVersionedHashes = Some(List(BlobVersionedHash(bad)))))).left.value shouldBe
      "blob 0 has invalid hash version"
    call(args(BlobReader, _.copy(blobVersionedHashes = Some(Nil)))).left.value shouldBe
      "blob transaction missing blob hashes"

  // ── EIP-7702 ───────────────────────────────────────────────────────────────────────────────────────────────────

  private def authorization(target: Address, nonce: BigInt = 0, chainId: BigInt = 0): SetCodeAuthorization =
    val hash = kec256(
      rlp.encode(
        PrefixedRLPEncodable(0x05, RLPList(toEncodeable(chainId), toEncodeable(target.toArray), toEncodeable(nonce)))
      )
    )
    val sig = ECDSASignature.sign(hash, authorityKey)
    SetCodeAuthorization(chainId, target, nonce, sig.v - 27, sig.r, sig.s)

  "eth_call authorizationList" should "apply the delegation before the call and run the delegated code" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    // without the list the authority is an empty account: no code, no output
    output(args(authority)) shouldBe ByteString.empty
    val delegated: TxArgs = args(authority, _.copy(authorizationList = Some(List(authorization(AddressEcho)))))
    message(delegated).stx.tx.tx shouldBe a[SetCodeTransaction]
    // the delegated code runs in the authority's context, so ADDRESS is the authority
    output(delegated) shouldBe word(BigInt(1, authority.toArray))

  // B-1057: each gas limit the search tries used to change threads
  it should "change threads once for an eth_estimateGas, whatever its number of runs" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    lazy val askedOn = new java.util.concurrent.ConcurrentLinkedQueue[Thread]()
    override lazy val vm: VMImpl = new VMImpl:
      override def run(
          context: ProgramContext[InMemoryWorldStateProxy, InMemoryWorldStateProxyStorage]
      ): ProgramResult[InMemoryWorldStateProxy, InMemoryWorldStateProxyStorage] =
        askedOn.add(Thread.currentThread())
        super.run(context)

    val request: CallRequest = CallRequest(args(SlotReader).copy(gas = None), BlockParam.Latest)
    val answer: BigInt = service.estimateGas(request).unsafeRunSync().value.gas
    // all its runs were asked for on one EVM thread, where VM.run stays
    val threads: Seq[Thread] = askedOn.asScala.toSeq
    threads.size should be > 1
    threads.distinct should have size 1
    threads.head shouldBe a[EvmThreads.EvmThread]
    // the ledger itself, from a thread that is not an EVM thread: each run changes threads, and the answer is the same
    askedOn.clear()
    val direct: BigInt = estimate(args(SlotReader)).value
    askedOn.asScala.toSet shouldBe Set(Thread.currentThread())
    answer shouldBe direct

  // W1: it failed fatally, or never ended; its permit must come back too
  "eth_call" should "fail when the system gives no thread, keep no permit, and answer when asked again" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    val permits: Long = StateRead.readingPermitsCount.unsafeRunSync()
    val asked: cats.effect.IO[Either[Throwable, Either[JsonRpcError, CallResponse]]] =
      service.call(CallRequest(args(FeeEcho), BlockParam.Latest)).attempt.timeoutAndForget(30.seconds)
    RefusedThreads.during(asked.unsafeRunSync()).left.value shouldBe an[EvmThreads.EvmThreadRefused]
    StateRead.readingPermitsCount.unsafeRunSync() shouldBe permits
    asked.unsafeRunSync().value.isRight shouldBe true

  "estimateCallGas" should "raise eth_estimateGas by the authorization's cost" taggedAs (UnitTest, RPCTest) in new Node:
    val without: BigInt = estimate(args(authority)).value
    val withAuth: BigInt =
      estimate(args(authority, _.copy(authorizationList = Some(List(authorization(AddressEcho)))))).value
    withAuth should be > without

  it should "refuse an empty list as go-ethereum does" taggedAs (UnitTest, RPCTest) in new Node:
    call(args(authority, _.copy(authorizationList = Some(Nil)))).left.value should startWith(
      "EIP-7702 transaction with empty auth list (sender "
    )

  // ── Overrides ──────────────────────────────────────────────────────────────────────────────────────────────────

  "block overrides" should "replace the base fee and number the call sees" taggedAs (UnitTest, RPCTest) in new Node:
    val ov: Some[BlockOverrides] = Some(BlockOverrides(baseFeePerGas = Some(20), number = Some(12345)))
    output(args(FeeEcho, _.copy(maxFeePerGas = Some(100), maxPriorityFeePerGas = Some(3))), ov) shouldBe
      word(23) ++ word(20)
    output(args(NumberEcho), ov) shouldBe word(12345)

  "eth_call with state overrides" should "run against the overridden balance and code" taggedAs (UnitTest, RPCTest) in
    (new Node:
      val funds: (Address, StateOverride) = unfunded -> StateOverride(balance = Some(BigInt(10).pow(18)))
      val req: CallRequest = CallRequest(
        TxArgs(from = Some(unfunded), to = Some(Probe), gasPrice = Some(GasPrice(9)), gas = Some(GasAmount(100000))),
        BlockParam.Latest,
        stateOverrides = Some(Map(funds, Probe -> StateOverride(code = Some(NumberEchoCode))))
      )
      // without the balance override the sender cannot pay 100,000 * 9 (wrapped as go-ethereum's eth_call wraps it)
      service.call(req.copy(stateOverrides = None)).unsafeRunSync().left.value.message shouldBe
        "err: insufficient funds for gas * price + value: address 0x000000000000000000000000000000000000dEaD " +
        "have 0 want 900000 (supplied gas 100000)"
      service.call(req).unsafeRunSync().value shouldBe CallResponse(word(46))
      // and with a block override on top
      service
        .call(req.copy(blockOverrides = Some(BlockOverrides(number = Some(99)))))
        .unsafeRunSync()
        .value shouldBe CallResponse(word(99))
    )

  // ── eth_createAccessList ───────────────────────────────────────────────────────────────────────────────────────

  "eth_createAccessList" should "collect the touched slots and addresses until the list is stable" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    val r: CreateAccessListResponse = service
      .createAccessList(
        CreateAccessListRequest(args(Collector, _.copy(gas = Some(GasAmount(200000)))), BlockParam.Latest)
      )
      .unsafeRunSync()
      .value
    // Collector itself (the recipient) appears because it read its own storage; the identity precompile and the
    // sender are excluded; Probe is listed with no slots. Ordered by address.
    r.accessList shouldBe List(
      AccessListItem(Probe, Nil),
      AccessListItem(Collector, List(StorageKey(0), StorageKey(5)))
    )
    r.error shouldBe None
    // the reported gas is the gas of a call carrying exactly that list
    r.gasUsed shouldBe call(
      args(Collector, _.copy(gas = Some(GasAmount(200000)), accessList = Some(r.accessList)))
    ).value.gasUsed

  // 29,700 gas: the first run (no list) succeeds and collects the list; with the list's 8,600 intrinsic gas the second
  // run runs out of gas after the first SLOAD and collects the same list, so the answer carries the failure.
  it should "report the access list of a failing call with geth's error string" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    val r: CreateAccessListResponse = service
      .createAccessList(
        CreateAccessListRequest(args(Collector, _.copy(gas = Some(GasAmount(29700)))), BlockParam.Latest)
      )
      .unsafeRunSync()
      .value
    r.error shouldBe Some("out of gas")
    r.accessList.map(_.address) should contain(Collector)

  it should "return an empty list for a plain transfer (execution-apis create-al-value-transfer shape)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    val r: CreateAccessListResponse = service
      .createAccessList(CreateAccessListRequest(TxArgs(from = Some(unfunded), to = Some(Probe)), BlockParam.Latest))
      .unsafeRunSync()
      .value
    r shouldBe CreateAccessListResponse(Nil, BigInt(21000), None)

  it should "apply state overrides and leave the call's authorities out" taggedAs (UnitTest, RPCTest) in new Node:
    // Probe's overridden code reads slot 7 and the balance of Collector
    val probeCode: ByteString = code("6007545073" + "000000000000000000000000000000000000fee6" + "315000")
    val r: CreateAccessListResponse = service
      .createAccessList(
        CreateAccessListRequest(
          args(
            Probe,
            _.copy(gas = Some(GasAmount(200000)), authorizationList = Some(List(authorization(AddressEcho))))
          ),
          BlockParam.Latest,
          stateOverrides = Some(Map(Probe -> StateOverride(code = Some(probeCode))))
        )
      )
      .unsafeRunSync()
      .value
    r.accessList shouldBe List(AccessListItem(Probe, List(StorageKey(7))), AccessListItem(Collector, Nil))
    r.accessList.map(_.address) should not contain authority

  // ── Review fixes (#1636) ───────────────────────────────────────────────────────────────────────────────────────

  "eth_estimateGas" should "clamp its ceiling to EIP-7825's cap from Osaka until Amsterdam (gasestimator.go:67-69)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    given BlockchainConfig = amsterdamConfig
    val noGas = TxArgs(to = Some(Probe))
    CallTxBuilder.estimateGasCeiling(noGas, preAmsterdamHeader(46, 300), 50_000_000) shouldBe BigInt(1 << 24)
    CallTxBuilder.estimateGasCeiling(noGas, preAmsterdamHeader(46, 150), 50_000_000) shouldBe BigInt(30_000_000)
    CallTxBuilder.estimateGasCeiling(noGas, amsterdamHeader(46, 460), 50_000_000) shouldBe BigInt(30_000_000)
    CallTxBuilder.estimateGasCeiling(noGas, amsterdamHeader(46, 460), 20_000_000) shouldBe BigInt(20_000_000)
  }

  it should "return a non-gas VM failure at the ceiling, and 'gas required exceeds allowance' for out of gas" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    val invalid: Address = Address(0xfee7)
    val spin: Address = Address(0xfee8)
    val over: StateOverride = StateOverride(code = Some(code("fe")))
    val overridden: InMemoryWorldStateProxy = EthSimulateService
      .applyStateOverrides(
        ledger.worldAt(head),
        Map(invalid -> over, spin -> StateOverride(code = Some(code("5b600056")))),
        Set.empty,
        UInt256.Zero
      )
      .value
      ._1
    def est(to: Address): Either[CallEstimateFailure, BigInt] =
      val m = message(args(to, _.copy(gas = Some(GasAmount(100000)))), skipExecutionGasCap = false)
      ledger.estimateCallGas(m.stx, m.header, overridden, m.options)
    est(invalid).left.value shouldBe StxLedger.CallEstimateFailure.Failed(
      com.chipprbots.ethereum.vm.InvalidOpCode(0xfe.toByte)
    )
    // geth `OpCode.String()`: 0xFE is named INVALID (geth v1.17.9 on Ephemery answers "invalid opcode: INVALID")
    CallErrors.vmErrorMessage(com.chipprbots.ethereum.vm.InvalidOpCode(0xfe.toByte)) shouldBe "invalid opcode: INVALID"
    est(spin).left.value shouldBe StxLedger.CallEstimateFailure.PreCheck("gas required exceeds allowance (100000)")

  it should "wrap the floor-data-gas refusal as go-ethereum's run does, and map only intrinsic gas to the allowance message" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    // Osaka, 1,000 non-zero bytes: intrinsic 37,000, EIP-7623 floor 61,000
    val heavy: TxArgs = args(Probe, _.copy(data = Some(ByteString(Array.fill[Byte](1000)(1)))))
    // go-ethereum v1.17.9 eth/gasestimator `run`: fmt.Errorf("failed with %d gas: %w", call.GasLimit, err); `execute`
    // special-cases ErrIntrinsicGas and ErrGasLimitTooHigh only.
    estimate(heavy, gas = 50000).left.value shouldBe
      StxLedger.CallEstimateFailure.PreCheck(
        "failed with 50000 gas: insufficient gas for floor data gas cost: have 50000, want 61000"
      )
    estimate(heavy, gas = 30000).left.value shouldBe
      StxLedger.CallEstimateFailure.PreCheck("gas required exceeds allowance (30000)")

  it should "estimate a plain transfer carrying an unused access list at its intrinsic cost, list included" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    val listed: TxArgs = args(Probe, _.copy(accessList = Some(List(AccessListItem(Collector, List(StorageKey(1)))))))
    // 21,000 + 2,400 (address) + 1,900 (slot): what geth answers after its 21,000 short-circuit run fails
    estimate(listed).value shouldBe BigInt(25300)
    estimate(args(Probe)).value shouldBe BigInt(21000)

  "CallTxBuilder" should "refuse an authorizationList together with blob fields" taggedAs (UnitTest, RPCTest) in {
    given BlockchainConfig = preAmsterdamConfig
    val hash = BlobVersionedHash(ByteString(Hex.decode("01" + "ab" * 31)))
    val a = args(Probe, _.copy(authorizationList = Some(Nil), blobVersionedHashes = Some(List(hash))))
    CallTxBuilder.build(a, osakaHeader, None, Address(0), 100000, Map(), true).left.value.code shouldBe -32602
    // a blob fee cap with no hashes is geth's CallDefaults error, which comes first
    val b = args(Probe, _.copy(authorizationList = Some(Nil), maxFeePerBlobGas = Some(1)))
    CallTxBuilder.build(b, osakaHeader, None, Address(0), 100000, Map(), true).left.value shouldBe
      JsonRpcError(-32000, "maxFeePerBlobGas specified without blobVersionedHashes", None)
  }

  "callPreCheck" should "refuse more than six blobs from Osaka and oversized initcode (EIP-3860)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    val hashes: List[BlobVersionedHash] = List.fill(7)(BlobVersionedHash(ByteString(Hex.decode("01" + "ab" * 31))))
    call(args(BlobReader, _.copy(blobVersionedHashes = Some(hashes)))).left.value shouldBe
      "blob transaction has too many blobs"
    val initcode: ByteString = ByteString(Array.fill[Byte](49153)(0))
    call(
      TxArgs(from = Some(senderAddress), data = Some(initcode), gas = Some(GasAmount(10_000_000)))
    ).left.value shouldBe
      "max initcode size exceeded: code size 49153, limit 49152"

  "eth_createAccessList gasUsed" should "never be below the calldata floor, as geth's res.UsedGas" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    val data: ByteString = ByteString(Array.fill[Byte](100)(1))
    val r: CreateAccessListResponse = service
      .createAccessList(
        CreateAccessListRequest(
          args(Probe, _.copy(data = Some(data), gas = Some(GasAmount(100000)))),
          BlockParam.Latest
        )
      )
      .unsafeRunSync()
      .value
    // execution 21,000 + 1,600; EIP-7623 floor 21,000 + 10 * 400
    call(args(Probe, _.copy(data = Some(data), gas = Some(GasAmount(100000))))).value.gasUsed shouldBe BigInt(22600)
    r.gasUsed shouldBe BigInt(25000)

  "eth_call at Amsterdam" should "skip the execution gas cap, as geth's eth_call and debug_traceCall do" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node(amsterdamConfig, amsterdamHeader(46, 460)):
    val gasEcho: Address = Address(0xfee9)
    // GAS -> 32 bytes; a loop that burns gas until fewer than 1,000,000 remain
    val burner: Address = Address(0xfeea)
    val overridden: InMemoryWorldStateProxy = EthSimulateService
      .applyStateOverrides(
        ledger.worldAt(head),
        Map(
          gasEcho -> StateOverride(code = Some(code("5a60005260206000f3"))),
          burner -> StateOverride(code = Some(code("5b5a620f4240106000570" + "0")))
        ),
        Set.empty,
        UInt256.Zero
      )
      .value
      ._1
    val txMax: BigInt = BigInt(1 << 24)
    def gasSeen(skip: Boolean): BigInt =
      val m = message(args(gasEcho, _.copy(gas = Some(GasAmount(20_000_000)))), skipExecutionGasCap = skip)
      BigInt(
        1,
        ledger.simulateCall(m.stx, m.header, overridden, m.options, None).value.txResult.vmReturnData.toArray
      )
    gasSeen(skip = true) should be > txMax
    gasSeen(skip = false) should be < txMax
    // a call that burns more than TX_MAX_GAS_LIMIT of execution gas succeeds
    val m: CallMessage = message(args(burner, _.copy(gas = Some(GasAmount(20_000_000)))), skipExecutionGasCap = true)
    val burnt: TxResult = ledger.simulateCall(m.stx, m.header, overridden, m.options, None).value.txResult
    burnt.vmError shouldBe None
    burnt.gasUsed should be > txMax

  // ── eth_call: a failed frame is an error (go-ethereum `Call` returns `result.Return(), result.Err`) ─────────────────

  "eth_call" should "return go-ethereum's error for a frame that fails, never an empty result" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    val spin: Address = Address(0xfeeb)
    val invalid: Address = Address(0xfeec)
    val reverter: Address = Address(0xfeed)
    val undefined: Address = Address(0xfeee)
    val overrides: Option[Map[Address, StateOverride]] = Some(
      Map(
        spin -> StateOverride(code = Some(code("5b600056"))), // JUMPDEST PUSH1 0 JUMP: only ever runs out of gas
        invalid -> StateOverride(code = Some(code("fe"))),
        reverter -> StateOverride(code = Some(code("60006000fd"))),
        undefined -> StateOverride(code = Some(code("0c"))) // a byte geth names nothing
      )
    )
    def rpc(to: Address): Either[JsonRpcError, CallResponse] =
      service
        .call(CallRequest(args(to, _.copy(gas = Some(GasAmount(100_000)))), BlockParam.Latest, overrides))
        .unsafeRunSync()
    // geth v1.17.9 on Ephemery answers the `spin` call with {"code":-32000,"message":"out of gas"}; fukuii answered "0x"
    rpc(spin) shouldBe Left(JsonRpcError(-32000, "out of gas", None))
    // geth's OpCode.String(): the name where geth has one, else "opcode 0x.. not defined". Both as geth v1.17.9 on
    // Ephemery answers these two calls
    rpc(invalid) shouldBe Left(JsonRpcError(-32000, "invalid opcode: INVALID", None))
    rpc(undefined) shouldBe Left(JsonRpcError(-32000, "invalid opcode: opcode 0xc not defined", None))
    rpc(reverter).left.value.code shouldBe 3

  // B-176: a precompile that rejects its input is a VM error like any other, worded as go-ethereum's `Run` returns it
  // (PrecompiledContract.failureReason): eth_call and eth_estimateGas answer -32000 with it, eth_createAccessList puts it
  // in `error`. BN254 ADD (0x06) on the point (1, 1), which is not on the curve.
  "A failing precompile" should "be go-ethereum's reason on eth_call, eth_estimateGas and eth_createAccessList" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node:
    val notOnCurve: TxArgs =
      args(Address(0x06), _.copy(gas = Some(GasAmount(100_000)), data = Some(word(1) ++ word(1) ++ word(0) ++ word(0))))
    val before: Double = com.chipprbots.ethereum.vm.PrecompileDivergence.UnexplainedCounter.count()
    service.call(CallRequest(notOnCurve, BlockParam.Latest)).unsafeRunSync() shouldBe
      Left(JsonRpcError(-32000, "point is not on curve", None))
    service.estimateGas(CallRequest(notOnCurve.copy(gas = None), BlockParam.Latest)).unsafeRunSync() shouldBe
      Left(JsonRpcError(-32000, "point is not on curve", None))
    val listed: CreateAccessListResponse =
      service.createAccessList(CreateAccessListRequest(notOnCurve, BlockParam.Latest)).unsafeRunSync().value
    listed.error shouldBe Some("point is not on curve")
    // a reason go-ethereum gives is no divergence
    com.chipprbots.ethereum.vm.PrecompileDivergence.UnexplainedCounter.count() shouldBe before

  "CallErrors.opCodeName" should "name an opcode as go-ethereum's OpCode.String() does, enabled by the fork or not" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    def name(op: Int): String = CallErrors.opCodeName(op.toByte)
    // geth's names, not fukuii's (SHA3)
    name(0x20) shouldBe "KECCAK256"
    name(0x44) shouldBe "DIFFICULTY"
    // PUSH0 before Shanghai, CLZ before Osaka, BASEFEE on ETC before Olympia Zero: named all the same
    name(0x5f) shouldBe "PUSH0"
    name(0x1e) shouldBe "CLZ"
    name(0x48) shouldBe "BASEFEE"
    name(0x60) shouldBe "PUSH1"
    name(0x7f) shouldBe "PUSH32"
    name(0x8f) shouldBe "DUP16"
    name(0x9f) shouldBe "SWAP16"
    name(0xa4) shouldBe "LOG4"
    name(0xe6) shouldBe "DUPN"
    name(0xfe) shouldBe "INVALID"
    name(0xff) shouldBe "SELFDESTRUCT"
    // unnamed bytes
    name(0x0c) shouldBe "opcode 0xc not defined"
    name(0x21) shouldBe "opcode 0x21 not defined"
    name(0xa5) shouldBe "opcode 0xa5 not defined"
    name(0xef) shouldBe "opcode 0xef not defined"
    // 170 named, as geth's opCodeToString
    (0 to 255).count(op => !name(op).endsWith("not defined")) shouldBe 170
  }

  /** The beacon deposit contract as the Amsterdam fixture's pre-state deploys it: its code and the 31 zero-hash slots
    * its constructor writes, with no deposit made yet.
    */
  private val DepositContract: Address = Address(Hex.decode("00000000219ab540356cbb839cbe05303d7705fa"))
  private lazy val withDepositContract: InMemoryWorldStateProxy => InMemoryWorldStateProxy =
    val source = scala.io.Source.fromResource("eest-regression/amsterdam-genesis.json")
    val json =
      try parse(source.mkString)
      finally source.close()
    val JObject(tests) = json: @unchecked
    val account = tests.iterator
      .map(_._2 \ "pre" \ "0x00000000219ab540356cbb839cbe05303d7705fa")
      .collectFirst { case a @ JObject(_) if (a \ "code").values.toString.length > 1000 => a }
      .get
    val JString(codeHex) = account \ "code": @unchecked
    val JObject(slots) = account \ "storage": @unchecked
    val depositCode = code(codeHex.drop(2))
    require(slots.size == 31, s"deposit contract pre-state: ${slots.size} slots")
    w =>
      val w1 = w
        .saveAccount(DepositContract, Account(codeHash = CodeHash(kec256(depositCode))))
        .saveCode(DepositContract, depositCode)
      val storage = slots.foldLeft(w1.getStorage(DepositContract)) { case (s, (k, v)) =>
        s.store(BigInt(k.drop(2), 16), BigInt(v.values.toString.drop(2), 16))
      }
      w1.saveStorage(DepositContract, storage)

  /** `deposit(bytes,bytes,bytes,bytes32)` calldata for a deposit of `amount` wei, with a deposit_data_root the contract
    * accepts (it recomputes the SSZ root and compares; it does not verify the BLS signature): 420 bytes, as the live
    * call's.
    */
  private def depositCall(amount: BigInt): ByteString =
    def zeros(n: Int): ByteString = ByteString(Array.fill[Byte](n)(0))
    def sha(parts: ByteString*): ByteString = sha256(parts.reduce(_ ++ _))
    val pubkey = ByteString(Array.fill[Byte](48)(0x11))
    val credentials = ByteString(Hex.decode("02" + "00" * 11 + "ab" * 20))
    val signature = ByteString(Array.fill[Byte](96)(0x22))
    val gweiLittleEndian = ByteString((amount / BigInt(10).pow(9)).toByteArray.reverse.padTo(8, 0.toByte).take(8))
    val signatureRoot = sha(sha(signature.take(64)), sha(signature.drop(64), zeros(32)))
    val root = sha(sha(sha(pubkey, zeros(16)), credentials), sha(gweiLittleEndian, zeros(24), signatureRoot))
    ByteString(kec256("deposit(bytes,bytes,bytes,bytes32)".getBytes("US-ASCII")).take(4)) ++
      word(0x80) ++ word(0xe0) ++ word(0x120) ++ root ++
      word(48) ++ pubkey ++ zeros(16) ++ word(32) ++ credentials ++ word(96) ++ signature

  "eth_call at Amsterdam" should "fail a beacon deposit short of its state gas, as eth_estimateGas and block import do" taggedAs (
    UnitTest,
    RPCTest
  ) in new Node(amsterdamConfig, amsterdamHeader(46, 460), withDepositContract):
    val value: BigInt = BigInt(335) * BigInt(10).pow(18)
    val data: ByteString = depositCall(value)
    data.size shouldBe 420
    def deposit(gas: BigInt): TxArgs =
      args(DepositContract, _.copy(value = Some(value), data = Some(data), gas = Some(GasAmount(gas))))
    def rpc(gas: BigInt): Either[JsonRpcError, CallResponse] =
      service.call(CallRequest(deposit(gas), BlockParam.Latest)).unsafeRunSync()
    // block import: BlockPreparator.executeTransaction, the path every Amsterdam block's transactions take
    def imported(gas: BigInt): TxResult =
      execute(
        dynamicFeeTx(Some(DepositContract), value, gas, data, config = amsterdamConfig),
        head,
        world,
        amsterdamConfig
      )

    // 260,666 here; geth v1.17.9 measured 260,654 for the live 335 ETH first deposit on Ephemery 165
    val needed: BigInt = estimate(deposit(1_000_000)).value
    // The first deposit writes two fresh slots (deposit_count and branch[0]): 2 * GAS_STORAGE_SET (97,920) of
    // EIP-8037 state gas on top of the execution gas
    needed should be > BigInt(2 * 97_920)
    needed should be > BigInt(250_000)
    // 47,880 is the EIP-7976 calldata floor, 21,000 + 420 bytes * 64, refused before the frame runs. It is where the
    // live eth_call "started succeeding": every limit at or above it ran out of gas and was reported as "0x".
    // (wrapped as go-ethereum's applyMessageWithEVM wraps every error ApplyMessage returns)
    rpc(47_879).left.value.message shouldBe
      "err: insufficient gas for floor data gas cost: have 47879, want 47880 (supplied gas 47879)"
    for gas <- List(BigInt(47_880), BigInt(60_000), BigInt(100_000), BigInt(250_000), needed - 1) do
      withClue(s"gas $gas: ") {
        rpc(gas) shouldBe Left(JsonRpcError(-32000, "out of gas", None))
        imported(gas).vmError shouldBe Some(OutOfGas)
      }
    rpc(needed) shouldBe Right(CallResponse(ByteString.empty))
    imported(needed).vmError shouldBe None

  // ── ETC: per-chain gating ──────────────────────────────────────────────────────────────────────────────────────

  "CallTxBuilder on ETC before Olympia Zero" should "refuse an explicit type 0x2 and leave blob hashes and authorizations to preCheck" taggedAs (
    UnitTest,
    RPCTest
  ) in (new Node(etcConfig, etcHeader):
    given BlockchainConfig = etcConfig
    def build(a: TxArgs): Either[JsonRpcError, CallMessage] =
      CallTxBuilder.build(a, etcHeader, None, Address(0), 100000, Map(), false)
    val hash: BlobVersionedHash = BlobVersionedHash(ByteString(Hex.decode("01" + "ab" * 31)))
    build(args(Probe, _.copy(txType = Some(2)))).left.value.message should include("type 2 not active")
    // geth's ApplyMessage refuses these: ErrTxTypeNotSupported, as it does on an ETH block before the fork
    val from: String = EthSimulateService.checksumAddress(senderAddress)
    call(args(Probe, _.copy(blobVersionedHashes = Some(List(hash))))).left.value shouldBe
      s"transaction type not supported: blob tx (sender $from)"
    call(args(Probe, _.copy(authorizationList = Some(Nil)))).left.value shouldBe
      s"transaction type not supported: setcode tx (sender $from)"
  )

  it should "refuse maxFeePerGas / maxPriorityFeePerGas with go-ethereum's pre-London CallDefaults error" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    given BlockchainConfig = etcConfig
    for fees <- List[TxArgs => TxArgs](
        _.copy(maxFeePerGas = Some(50)),
        _.copy(maxPriorityFeePerGas = Some(2)),
        _.copy(txType = Some(2), maxFeePerGas = Some(1))
      )
    do
      val err = CallTxBuilder.build(args(Probe, fees), etcHeader, None, Address(0), 100000, Map(), false).left.value
      (err.code, err.message) shouldBe (
        -32000,
        "maxFeePerGas and maxPriorityFeePerGas are not valid before London is active"
      )
    // a legacy price runs as before, header untouched
    val m = CallTxBuilder.build(args(Probe), etcHeader, None, Address(0), 100000, Map(), false).value
    m.stx.tx.tx shouldBe LegacyTransaction(0, GasPrice(0), GasAmount(100000), Some(Probe), 0, ByteString.empty)
    m.header shouldBe etcHeader
  }

  it should "build an access-list message (type 0x1 is active on ETC)" taggedAs (UnitTest, RPCTest) in {
    given BlockchainConfig = etcConfig
    CallTxBuilder
      .build(
        args(Probe, _.copy(accessList = Some(Nil), gasPrice = Some(GasPrice(3)), txType = Some(1))),
        etcHeader,
        None,
        Address(0),
        100000,
        Map(),
        false
      )
      .value
      .stx
      .tx
      .tx shouldBe a[TransactionWithAccessList]
  }

  // ── Fork boundaries: execution-apis fixtures (geth-generated) ───────────────────────────────────────────────────────

  // the fixtures' sender and recipient (tests/eth_call/call-fork-inactive-*, create-al-fork-inactive)
  private val FixtureFrom = Address(ByteString(Hex.decode("0c2c51a0990aee1d73c1228de158688341557508")))
  private val FixtureTo = Address(ByteString(Hex.decode("0100000000000000000000000000000000000000")))
  private val FixtureFromChecksummed = "0x0c2c51a0990AeE1d73C1228de158688341557508"
  private def fixtureCall(extra: TxArgs => TxArgs = identity): TxArgs =
    extra(TxArgs(from = Some(FixtureFrom), to = Some(FixtureTo)))

  // Berlin at 100: block 46 is before it. Cancun at 60 and Prague at 120: timestamp 30 is before Cancun, 100 before Prague
  private val preBerlinConfig: BlockchainConfig =
    preAmsterdamConfig.withUpdatedForkBlocks(_.copy(berlinBlockNumber = BigInt(100)))
  private val preCancunHeader: BlockHeader = preAmsterdamHeader(46, 30)
  private val prePragueHeader: BlockHeader = preAmsterdamHeader(46, 100)
  private val gasCapped = BigInt(50000000)

  private def callError(node: Node, a: TxArgs): JsonRpcError =
    node.service.call(CallRequest(a, BlockParam.Latest)).unsafeRunSync().left.value
  private def estimateError(node: Node, a: TxArgs): JsonRpcError =
    node.service.estimateGas(CallRequest(a, BlockParam.Latest)).unsafeRunSync().left.value
  private def accessListError(node: Node, a: TxArgs): JsonRpcError =
    node.service.createAccessList(CreateAccessListRequest(a, BlockParam.Latest)).unsafeRunSync().left.value

  "a message with maxFeePerBlobGas and no blobVersionedHashes" should "be -32000 on every block and endpoint (call-blob-fee-without-hashes)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val expected = JsonRpcError(-32000, "maxFeePerBlobGas specified without blobVersionedHashes", None)
    // after Cancun (latest) and before it (call-blob-fee-without-hashes-before-cancun)
    for header <- List(osakaHeader, preCancunHeader) do
      val node = new Node(header = header)
      val a = fixtureCall(_.copy(maxFeePerBlobGas = Some(1)))
      callError(node, a) shouldBe expected
      estimateError(node, a) shouldBe expected
      accessListError(node, a) shouldBe expected
  }

  "eth_call with an access list before Berlin" should "be geth's ErrTxTypeNotSupported wrapped as eth_call wraps it (call-fork-inactive-access-list)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new Node(preBerlinConfig):
    callError(this, fixtureCall(_.copy(accessList = Some(Nil)))) shouldBe JsonRpcError(
      -32000,
      s"err: transaction type not supported: access list tx (sender $FixtureFromChecksummed) (supplied gas $gasCapped)",
      None
    )
    // the same list on a block after Berlin runs
    new Node().service
      .call(CallRequest(fixtureCall(_.copy(accessList = Some(Nil))), BlockParam.Latest))
      .unsafeRunSync()
      .isRight shouldBe true
  )

  "eth_call with an authorization list before Prague" should "be ErrTxTypeNotSupported: setcode tx (call-fork-inactive-authorization-list)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new Node(header = prePragueHeader):
    val auth: SetCodeAuthorization =
      SetCodeAuthorization(BigInt(0), FixtureTo, BigInt(0), BigInt(0), BigInt(0), BigInt(0))
    callError(this, fixtureCall(_.copy(authorizationList = Some(List(auth))))) shouldBe JsonRpcError(
      -32000,
      s"err: transaction type not supported: setcode tx (sender $FixtureFromChecksummed) (supplied gas $gasCapped)",
      None
    )
  )

  "eth_call with blob hashes before Cancun" should "be ErrTxTypeNotSupported: blob tx (call-fork-inactive-blob-hashes)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new Node(header = preCancunHeader):
    val hash: BlobVersionedHash = BlobVersionedHash(ByteString(Hex.decode("01" + "00" * 31)))
    callError(this, fixtureCall(_.copy(blobVersionedHashes = Some(List(hash))))) shouldBe JsonRpcError(
      -32000,
      s"err: transaction type not supported: blob tx (sender $FixtureFromChecksummed) (supplied gas $gasCapped)",
      None
    )
  )

  "eth_estimateGas with an access list before Berlin" should "be wrapped as failed with <gas> gas (estimate-fork-inactive-access-list)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new Node(preBerlinConfig):
    // the ceiling is the requested gas (the fixture asks for none: the block's 100,000,000 capped to 50,000,000)
    estimateError(
      this,
      fixtureCall(_.copy(accessList = Some(Nil), gas = Some(GasAmount(1_000_000))))
    ) shouldBe JsonRpcError(
      -32000,
      s"failed with 1000000 gas: transaction type not supported: access list tx (sender $FixtureFromChecksummed)",
      None
    )
  )

  "eth_createAccessList before Berlin" should "name the legacy hash of the refused transaction (create-al-fork-inactive)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new Node(preBerlinConfig):
    // 0x93eac2a3...: keccak256 of the unsigned legacy transaction [nonce 0, price 0, gas 50,000,000, to, 0, "", 0, 0, 0],
    // the hash in the fixture; computed outside fukuii
    accessListError(this, fixtureCall()) shouldBe JsonRpcError(
      -32000,
      "failed to apply transaction: 0x93eac2a3162cccff521f874514811d908ea25414cbf11b0fd9bfe4f17f908381 " +
        s"err: transaction type not supported: access list tx (sender $FixtureFromChecksummed)",
      None
    )
  )

  // ── Message gas above 2^63 - 1 (spec 039 FR-012) ──────────────────────────────────────────────────────────────

  private val maxGas: BigInt = BigInt(2).pow(63) - 1
  private val overMaxGas: List[BigInt] = List(BigInt(2).pow(63), BigInt(2).pow(64) - 1)

  private def gasArgs(gas: Option[BigInt]): TxArgs = args(GasEcho, _.copy(gas = gas.map(GasAmount(_))))

  "callGas" should "never give a message more than 2^63 - 1, with the cap disabled or not" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    CallTxBuilder.callGas(gasArgs(None), 0) shouldBe maxGas
    CallTxBuilder.callGas(gasArgs(Some(maxGas)), 0) shouldBe maxGas
    for gas <- overMaxGas do CallTxBuilder.callGas(gasArgs(Some(gas)), 0) shouldBe maxGas
    CallTxBuilder.callGas(gasArgs(Some(100_000)), 0) shouldBe BigInt(100_000)
    CallTxBuilder.callGas(gasArgs(None), 50_000_000) shouldBe BigInt(50_000_000)
    CallTxBuilder.callGas(gasArgs(Some(overMaxGas.last)), 50_000_000) shouldBe BigInt(50_000_000)
    CallTxBuilder.callGas(gasArgs(Some(100_000)), 50_000_000) shouldBe BigInt(100_000)
    // a cap the config cannot hold (it is read as a long), passed to the service directly
    CallTxBuilder.callGas(gasArgs(None), overMaxGas.last) shouldBe maxGas
  }

  "estimateGasCeiling" should "never exceed 2^63 - 1, from the requested gas or the block's gas limit" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    // ETC: no EIP-7825 cap on tx.gas, so only this bound and the RPC's apply
    given BlockchainConfig = etcConfig
    val huge = etcHeader.copy(gasLimit = GasAmount(overMaxGas.last))
    CallTxBuilder.estimateGasCeiling(gasArgs(None), huge, 0) shouldBe maxGas
    CallTxBuilder.estimateGasCeiling(gasArgs(None), huge, 50_000_000) shouldBe BigInt(50_000_000)
    CallTxBuilder.estimateGasCeiling(gasArgs(Some(maxGas)), etcHeader, 0) shouldBe maxGas
    for gas <- overMaxGas do
      CallTxBuilder.estimateGasCeiling(gasArgs(Some(gas)), etcHeader, 0) shouldBe maxGas
      CallTxBuilder.estimateGasCeiling(gasArgs(Some(gas)), etcHeader, 50_000_000) shouldBe BigInt(50_000_000)
    CallTxBuilder.estimateGasCeiling(gasArgs(Some(100_000)), etcHeader, 50_000_000) shouldBe BigInt(100_000)
  }

  private def gasRequest(gas: Option[BigInt], overrides: Option[BlockOverrides] = None): CallRequest =
    CallRequest(
      gasArgs(gas),
      BlockParam.Latest,
      stateOverrides = Some(Map(GasEcho -> StateOverride(code = Some(GasEchoCode)))),
      blockOverrides = overrides
    )

  "eth_call with gas-cap 0" should "run a gas above 2^63 - 1 as 2^63 - 1" taggedAs (UnitTest, RPCTest) in
    (new Node:
      // GAS reads what is left after the 21,000 intrinsic cost and its own 2
      val expected: CallResponse = CallResponse(word(maxGas - 21000 - 2))
      uncappedService.call(gasRequest(Some(maxGas))).unsafeRunSync().value shouldBe expected
      for gas <- overMaxGas do uncappedService.call(gasRequest(Some(gas))).unsafeRunSync().value shouldBe expected
      uncappedService.call(gasRequest(None)).unsafeRunSync().value shouldBe expected
    )

  it should "report the same gas used for a gas above 2^63 - 1 as for 2^63 - 1" taggedAs (UnitTest, RPCTest) in
    (new Node:
      def used(gas: BigInt): BigInt =
        uncappedService.callOutcome(gasRequest(Some(gas))).unsafeRunSync().value.txResult.gasUsed
      val atMax: BigInt = used(maxGas)
      atMax should be < BigInt(30000)
      for gas <- overMaxGas do used(gas) shouldBe atMax
    )

  private def estimated(node: Node, gas: Option[BigInt], overrides: Option[BlockOverrides] = None): BigInt =
    node.uncappedService.estimateGas(gasRequest(gas, overrides)).unsafeRunSync().value.gas

  // ETC: the estimator's ceiling is not already bounded by EIP-7825
  "eth_estimateGas with gas-cap 0" should "answer for a gas above 2^63 - 1 as for 2^63 - 1" taggedAs (
    UnitTest,
    RPCTest
  ) in (new Node(etcConfig, etcHeader):
    val atMax: BigInt = estimated(this, Some(maxGas))
    atMax should be < BigInt(30000)
    for gas <- overMaxGas do estimated(this, Some(gas)) shouldBe atMax
  )

  it should "answer when a block override sets a gas limit above 2^63 - 1" taggedAs (UnitTest, RPCTest) in
    (new Node(etcConfig, etcHeader):
      // no gas requested: the ceiling is the block's gas limit
      estimated(this, None, Some(BlockOverrides(gasLimit = Some(overMaxGas.last)))) shouldBe
        estimated(this, Some(maxGas))
    )

  // ── JSON: params and overrides ─────────────────────────────────────────────────────────────────────────────────

  "eth_call params" should "accept the call alone, a block, state overrides and block overrides" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    import EthJsonMethodsImplicits.eth_call
    val call = parse("""{"to":"0x000000000000000000000000000000000000bbbb","maxFeePerGas":"0x10","accessList":[]}""")
    val st = parse(
      """{"0x000000000000000000000000000000000000bbbb":{"balance":"0x1","stateDiff":{"0x0000000000000000000000000000000000000000000000000000000000000001":"0x000000000000000000000000000000000000000000000000000000000000002a"}}}"""
    )
    val bo = parse("""{"baseFeePerGas":"0x3","number":"0x10"}""")
    val one = eth_call.decodeJson(Some(JArray(List(call)))).value
    one.block shouldBe BlockParam.Latest
    one.tx.accessList shouldBe Some(Nil)
    val four = eth_call.decodeJson(Some(JArray(List(call, JString("latest"), st, bo)))).value
    four.stateOverrides.value(Probe) shouldBe StateOverride(
      balance = Some(1),
      stateDiff = Some(Map(BigInt(1) -> BigInt(42)))
    )
    four.blockOverrides.value shouldBe BlockOverrides(number = Some(16), baseFeePerGas = Some(3))
    eth_call.decodeJson(Some(JArray(List(call, JString("latest"), JNull, bo)))).value.stateOverrides shouldBe None
  }

  it should "reject malformed overrides" taggedAs (UnitTest, RPCTest) in {
    import EthJsonMethodsImplicits.eth_call
    val call = parse("""{"to":"0x000000000000000000000000000000000000bbbb"}""")
    def json(s: String): JValue = if s == "null" then JNull else parse(s)
    def err(st: String, bo: String = "null") =
      eth_call.decodeJson(Some(JArray(List(call, JString("latest"), json(st), json(bo))))).left.value
    err("""{"0x00bb":{}}""").code shouldBe -32602
    err("""{"0x000000000000000000000000000000000000bbbb":{"balance":"12"}}""").code shouldBe -32602
    err("""{"0x000000000000000000000000000000000000bbbb":{"bogus":"0x1"}}""").code shouldBe -32602
    err("""{"0x000000000000000000000000000000000000bbbb":{"state":{},"stateDiff":{}}}""").message should include(
      "has both 'state' and 'stateDiff'"
    )
    err(
      "null",
      """{"beaconRoot":"0x0000000000000000000000000000000000000000000000000000000000000000"}"""
    ).message shouldBe
      "block override \"beaconRoot\" is not supported for this RPC method"
    eth_call
      .decodeJson(Some(JArray(List(call, JString("latest"), JNull, JNull, JNull))))
      .left
      .value
      .code shouldBe -32602
  }

  "eth_createAccessList params" should "take the call, a block and state overrides" taggedAs (UnitTest, RPCTest) in {
    import EthJsonMethodsImplicits.eth_createAccessList
    val call = parse("""{"to":"0x000000000000000000000000000000000000bbbb"}""")
    eth_createAccessList.decodeJson(Some(JArray(List(call)))).value.block shouldBe BlockParam.Latest
    eth_createAccessList
      .decodeJson(Some(JArray(List(call, JString("latest"), JObject()))))
      .value
      .stateOverrides shouldBe
      Some(Map.empty)
    eth_createAccessList.decodeJson(Some(JArray(List(call, JString("latest"), JNull, JNull)))).isLeft shouldBe true
    eth_createAccessList.encodeJson(
      CreateAccessListResponse(List(AccessListItem(Probe, List(StorageKey(1)))), 0x5b85, Some("execution reverted"))
    ) shouldBe parse(
      """{"accessList":[{"address":"0x000000000000000000000000000000000000bbbb","storageKeys":["0x0000000000000000000000000000000000000000000000000000000000000001"]}],"gasUsed":"0x5b85","error":"execution reverted"}"""
    )
  }
