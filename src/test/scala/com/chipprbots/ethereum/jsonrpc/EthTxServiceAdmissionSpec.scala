package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.DurationInt

import com.typesafe.config.ConfigFactory
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.KzgCellProofs
import com.chipprbots.ethereum.crypto.KzgTestSetup
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.jsonrpc.EthTxService.SendRawTransactionRequest
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.ForkPoint
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.SubmitLocalTransaction
import com.chipprbots.ethereum.transactions.TxAdmission
import com.chipprbots.ethereum.transactions.TxTypeGate
import com.chipprbots.ethereum.transactions.testing.AcceptLocalSubmissions
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.Hex

/** eth_sendRawTransaction admission (#1629 S0): a locally submitted transaction meets the pool's rules for the chain
  * head, the rules go-ethereum's `txpool.ValidateTransaction` / `ValidateTransactionWithState` apply, and is refused
  * with geth's message before it reaches the pool. A refused transaction is never handed to the pool, so it is never
  * announced to peers.
  *
  * ETH runs on the shipped Sepolia and mainnet configs, with the head placed before or after each fork; ETC on the
  * shipped Mordor config, where ETC Fork 1 is unscheduled, so only types 0x0 and 0x1 are admissible.
  */
class EthTxServiceAdmissionSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with SecureRandomBuilder:

  implicit val runtime: IORuntime = IORuntime.global

  // the blob sidecar rules verify KZG proofs (#1629 S0b)
  KzgTestSetup.ensureLoaded()

  private val shipped = ConfigFactory.load()
  private def chain(name: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(shipped.getConfig(s"fukuii.blockchains.$name"))

  private val sepolia: BlockchainConfig = chain("sepolia")
  private val ethMainnet: BlockchainConfig = chain("eth")
  private val mordor: BlockchainConfig = chain("mordor")

  private def ts(cfg: BlockchainConfig, pick: com.chipprbots.ethereum.utils.ForkTimestamps => Option[Long]): Long =
    pick(cfg.forkTimestamps).getOrElse(fail("fork timestamp not configured"))

  // Sepolia heads: London and Berlin from genesis; Cancun, Prague and Osaka by timestamp.
  private val sepoliaShanghai = ts(sepolia, _.shanghaiTimestamp) + 1
  private val sepoliaCancun = ts(sepolia, _.cancunTimestamp) + 1
  private val sepoliaPrague = ts(sepolia, _.pragueTimestamp) + 1
  private val sepoliaOsaka = ts(sepolia, _.osakaTimestamp) + 1

  private val OneGwei = BigInt(1_000_000_000)
  private val Rich = BigInt(10).pow(24)
  private val To = Some(Address(0x42))

  /** EthTxService over a head and the accounts in that head's state; the pool is a probe. */
  class Fixture(
      val cfg: BlockchainConfig,
      headNumber: BigInt,
      headTimestamp: Long,
      baseFee: Option[BigInt] = Some(OneGwei),
      headGasLimit: BigInt = 30_000_000,
      noHead: Boolean = false,
      stateMissing: Boolean = false,
      stateNotHeld: Boolean = false,
      rpc: RpcTxSubmission = RpcTxSubmission.Default,
      fence: com.chipprbots.ethereum.utils.FenceState = com.chipprbots.ethereum.utils.FenceState.Never,
      localBlobFrames: Boolean = false
  ):
    val pool: TestProbe[PendingTransactionsManager.Command] = createTestProbe[PendingTransactionsManager.Command]()
    var accounts: Map[Address, Account] = Map.empty

    val head: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(headNumber),
      unixTimestamp = Timestamp(headTimestamp),
      gasLimit = GasAmount(headGasLimit),
      extraFields = baseFee.map(HefPostOlympia(_)).getOrElse(HeaderExtraFields.HefEmpty)
    )

    private val reader: BlockchainReader = new BlockchainReader(null, null, null, null, null, null, null, null):
      override def getBestBlockHeader: Option[BlockHeader] = Option.unless(noHead)(head)
      override def accountAt(
          @scala.annotation.unused header: BlockHeader,
          address: Address
      ): Option[Account] =
        if stateMissing then throw new MissingNodeException(ByteString(1, 2, 3))
        else if stateNotHeld then
          throw new com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable("the state of the head is not held")
        else accounts.get(address)

    val service: EthTxService =
      new EthTxService(
        null,
        reader,
        null,
        spawn(AcceptLocalSubmissions.forwardingTo(pool.ref)),
        5.seconds,
        null,
        system.scheduler,
        rpc,
        fence = fence,
        localBlobFrames = localBlobFrames
      )(using
        cfg
      )

    def fund(keyPair: AsymmetricCipherKeyPair, balance: BigInt = Rich, nonce: BigInt = 0): Unit =
      accounts += Address(keyPair) -> Account(nonce = UInt256(nonce), balance = UInt256(balance))

    def submit(stx: SignedTransaction): Either[JsonRpcError, ByteString] = submitRaw(stx.toBytes)

    def submitRaw(raw: Array[Byte]): Either[JsonRpcError, ByteString] =
      service.sendRawTransaction(SendRawTransactionRequest(ByteString(raw))).unsafeRunSync().map(_.transactionHash)

    /** Admitted: the hash comes back and the tx is handed to the pool. */
    def admitted(stx: SignedTransaction): Unit =
      submit(stx) shouldBe Right(stx.hash.value)
      pool.expectMessageType[SubmitLocalTransaction].signedTransaction shouldBe stx

    /** Refused with go-ethereum's -32000 `message`, and never handed to the pool (so never gossiped). */
    def refused(stx: SignedTransaction, message: String): Unit =
      refusedRaw(stx.toBytes, message)

    def refusedRaw(raw: Array[Byte], message: String): Unit =
      submitRaw(raw) shouldBe Left(JsonRpcError.LogicError(message))
      pool.expectNoMessage(100.millis)

  private def newKey(): AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)

  private def legacy(
      gasPrice: BigInt = 2 * OneGwei,
      gasLimit: BigInt = 21_000,
      nonce: BigInt = 0,
      payload: ByteString = ByteString.empty,
      to: Option[Address] = To
  ): LegacyTransaction =
    LegacyTransaction(nonce, GasPrice(gasPrice), GasAmount(gasLimit), to, BigInt(1), payload)

  private def accessListTx(chainId: BigInt, gasLimit: BigInt = 30_000): TransactionWithAccessList =
    TransactionWithAccessList(
      chainId,
      nonce = 0,
      gasPrice = GasPrice(2 * OneGwei),
      gasLimit = GasAmount(gasLimit),
      receivingAddress = To,
      value = 1,
      payload = ByteString.empty,
      accessList = List(AccessListItem(Address(0x43), List(StorageKey(BigInt(1)))))
    )

  private def dynamicFeeTx(
      chainId: BigInt,
      maxFee: BigInt = 2 * OneGwei,
      tip: BigInt = OneGwei,
      gasLimit: BigInt = 21_000,
      nonce: BigInt = 0,
      payload: ByteString = ByteString.empty,
      to: Option[Address] = To
  ): TransactionWithDynamicFee =
    TransactionWithDynamicFee(chainId, nonce, tip, maxFee, GasAmount(gasLimit), to, BigInt(1), payload, Nil)

  private def setCodeTx(chainId: BigInt, auths: Int = 1): SetCodeTransaction =
    SetCodeTransaction(
      chainId,
      nonce = 0,
      maxPriorityFeePerGas = OneGwei,
      maxFeePerGas = 2 * OneGwei,
      gasLimit = GasAmount(100_000),
      receivingAddress = To,
      value = 0,
      payload = ByteString.empty,
      accessList = Nil,
      authorizationList = List.fill(auths)(SetCodeAuthorization(chainId, Address(0x44), 0, 0, 1, 1))
    )

  private def blobTx(chainId: BigInt): BlobTransaction =
    BlobTransaction(
      chainId,
      nonce = 0,
      maxPriorityFeePerGas = OneGwei,
      maxFeePerGas = 2 * OneGwei,
      gasLimit = GasAmount(21_000),
      receivingAddress = To,
      value = 0,
      payload = ByteString.empty,
      accessList = Nil,
      maxFeePerBlobGas = OneGwei,
      blobVersionedHashes = List(BlobVersionedHash(ByteString(Array(1.toByte) ++ Array.fill[Byte](31)(0))))
    )

  private def sign(tx: Transaction, keyPair: AsymmetricCipherKeyPair, chainId: Option[BigInt]): SignedTransaction =
    SignedTransaction.sign(tx, keyPair, chainId)

  // ---------------------------------------------------------------------------------------------------------------
  // ETH: accept path, per type, at a head where each type is active
  // ---------------------------------------------------------------------------------------------------------------

  "eth_sendRawTransaction on an ETH chain" should "admit every type active at the head, as before" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val id = sepolia.chainId.value
    val (k0, k1, k2, k4) = (newKey(), newKey(), newKey(), newKey())
    Seq(k0, k1, k2, k4).foreach(f.fund(_))
    f.admitted(sign(legacy(), k0, Some(id)))
    f.admitted(sign(accessListTx(id), k1, Some(id)))
    f.admitted(sign(dynamicFeeTx(id), k2, Some(id)))
    f.admitted(sign(setCodeTx(id), k4, Some(id)))
  }

  // spec 023 S5b-4 (T066): while the ingest is fenced every local submission is refused with -32021, before it is
  // decoded or judged, and never handed to the pool; once the fence is lowered the same transaction is admitted
  "eth_sendRawTransaction on a fenced ingest" should "answer -32021 and pool nothing, then admit once unfenced" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val fence = new com.chipprbots.ethereum.utils.FenceSignal
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague, fence = fence)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    val stx = sign(legacy(), k, Some(id))
    fence.raise()
    f.submit(stx) shouldBe Left(JsonRpcError.IngestFenced)
    JsonRpcError.IngestFenced.code shouldBe -32021
    // undecodable bytes too: the refusal comes first
    f.submitRaw(Array[Byte](1, 2, 3)) shouldBe Left(JsonRpcError.IngestFenced)
    // eth_sendTransaction and personal_sendTransaction meet the same gate (PersonalService.submitLocal)
    f.service.admitLocal(stx, None) shouldBe Left(JsonRpcError.IngestFenced)
    f.pool.expectNoMessage(100.millis)
    fence.lower()
    f.admitted(stx)
  }

  // EIP-7702 / go-ethereum SetCodeAuthorization: a tuple field out of bounds makes the tx undecodable, so it is refused
  // as an invalid request before any admission rule, and never handed to the pool.
  it should "refuse a set-code tx whose authorization nonce is wider than 8 bytes as undecodable" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    val canonical = sign(setCodeTx(id), k, Some(id)).toBytes
    val body = rlp.rawDecode(canonical.tail).asInstanceOf[rlp.RLPList]
    val tuple = body.items(9).asInstanceOf[rlp.RLPList].items.head.asInstanceOf[rlp.RLPList]
    val nonce2pow64 = rlp.RLPValue(1.toByte +: Array.fill[Byte](8)(0))
    val wide = rlp.RLPList(tuple.items.updated(2, nonce2pow64)*)
    val raw = canonical.head +: rlp.encode(rlp.RLPList(body.items.updated(9, rlp.RLPList(wide))*))
    f.submitRaw(raw) shouldBe Left(JsonRpcError.InvalidRequest)
    f.pool.expectNoMessage(100.millis)
  }

  it should "admit a blob tx sent with its sidecar at a Cancun head" taggedAs (UnitTest, RPCTest) in {
    // The execution-apis send-blob-tx vector (EIP-7594 wrapper). Its chain is the rpc-compat genesis's, 0x0c72dd9d5e883e.
    val wrapper = readResource("/eip7594-blob-tx-wrapper.rlp")
    val vectorChain = sepolia.copy(chainId = ChainId(BigInt("0c72dd9d5e883e", 16)))
    val f = new Fixture(vectorChain, 9_000_000, sepoliaOsaka, headGasLimit = 60_000_000)
    val stx = wrapper.toSignedTransactionWithSidecar._1
    f.accounts += SignedTransaction.getSender(stx)(using vectorChain).get -> Account(balance = UInt256(Rich))
    f.submitRaw(wrapper).map(h => Hex.toHexString(h.toArray)) shouldBe
      Right("05d85f6a761cac82cfdf06dd168952838ac452b10641aabccdfdad46e03d2f0b")
    f.pool.expectMessageType[SubmitLocalTransaction].blobTxRawBytes.map(_.toSeq) shouldBe Some(wrapper.toSeq)

    // The same tx without its sidecar (the wrapper's first item, re-prefixed): go-ethereum's validateBlobSidecar.
    val withoutSidecar = rlp.rawDecode(wrapper.tail) match
      case w: rlp.RLPList => Array(0x03.toByte) ++ rlp.encode(w.items.head)
      case other          => fail(s"not a blob tx wrapper: $other")
    f.refusedRaw(withoutSidecar, "missing sidecar in blob transaction")
  }

  it should "admit the execution-apis eth_sendRawTransaction vectors hive rpc-compat sends" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    // tests/eth_sendRawTransaction/send-{legacy,access-list,dynamic-fee,dynamic-fee-access-list}-transaction.io:
    // raw tx -> expected hash. Signed for the rpc-compat genesis chain, 0x0c72dd9d5e883e; the legacy one is EIP-155.
    val vectors = Seq(
      "f86b8083bc78d58261a894aa000000000000000000000000000000000000000a8255448718e5bb3abd10a0a0087bf8fecb6644f97c30" +
        "1410660b7361393b196642ccc452300f109d0b597350a003c8a1e82c8070d1a6c18ab99f261b01807d78c1d8f31d52f31ac384777247" +
        "f6" ->
        "53d46b560f40eaf585f73cbe70e13442b1a37772470b1ae29cd5a8d36d55dd09",
      "01f8cb870c72dd9d5e883e0283bc7ac883015f90947dcd17433742f4c0ca53122ab541d0ba67fc27df8083010203f85bf859947dcd17" +
        "433742f4c0ca53122ab541d0ba67fc27dff842a00000000000000000000000000000000000000000000000000000000000000000a001" +
        "0000000000000000000000000000000000000000000000000000000000000080a003fd60a2e5afe6ef117fd269eb4b809b314e060e40" +
        "38484b74de0f7029713307a0340201015023da756afa83b3ecbdc1f3068b45072d76dc612760dab591b69876" ->
        "3f3211fc89376be2c9f9a520e47344966b673307db0cafcd8e56e18cad132980",
      "02f891870c72dd9d5e883e018201f483bc7ac882ea60802ab73d602d80600a3d3981f3363d3d373d3d3d363d734d11c446473105a02b" +
        "5c1ab9ebe9b03f33902a295af43d82803e903d91602b57fd5bf3c080a07e04c33a4d6ab36db614d796ae19f446fcb10b132f1faacfc9" +
        "520a85dff36803a070c682a0b34c1daed8cfdd3252855c05e2ba9a6c0b335bfef65339947c458b5a" ->
        "059ebfaca990412c79920dd88df9960281567857d93e7e4147209c23f8cf97ba",
      "02f8cf870c72dd9d5e883e038201f483bc7ac883013880947dcd17433742f4c0ca53122ab541d0ba67fc27df808401020304f85bf859" +
        "947dcd17433742f4c0ca53122ab541d0ba67fc27dff842a0000000000000000000000000000000000000000000000000000000000000" +
        "0000a0010000000000000000000000000000000000000000000000000000000000000001a0ff922d11e0e5b698424eba59b0d8affd0b" +
        "32f0f035953cef16d588385694f1dba04cba0c5d811a1f14b8a38dc351b42ba980ad9b914dbec720813f6d44ef357131" ->
        "d8777dfdb7a721bf86aa42870164fa01b1a7c9cfb02feb3421b9d688f52d8b28"
    )
    val vectorChain = sepolia.copy(chainId = ChainId(BigInt("0c72dd9d5e883e", 16)))
    val f = new Fixture(vectorChain, 9_000_000, sepoliaPrague)
    vectors.foreach { case (rawHex, expectedHash) =>
      val raw = Hex.decode(rawHex)
      val stx = raw.toSignedTransaction
      val sender = SignedTransaction.getSender(stx)(using vectorChain).getOrElse(fail(s"no sender for $expectedHash"))
      f.accounts += sender -> Account(nonce = UInt256(stx.tx.nonce), balance = UInt256(Rich))
      f.submitRaw(raw).map(h => Hex.toHexString(h.toArray)) shouldBe Right(expectedHash)
      f.pool.expectMessageType[SubmitLocalTransaction].signedTransaction shouldBe stx
    }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // ETH: type activation at the head (timestamp forks on Sepolia, block forks on mainnet)
  // ---------------------------------------------------------------------------------------------------------------

  it should "refuse a type not yet active at the head: 0x3 before Cancun, 0x4 before Prague" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val id = sepolia.chainId.value
    val beforeCancun = new Fixture(sepolia, 9_000_000, sepoliaShanghai)
    val k = newKey()
    beforeCancun.fund(k)
    beforeCancun.refused(
      sign(blobTx(id), k, Some(id)),
      "transaction type not supported: type 3 rejected, pool not yet in Cancun"
    )
    beforeCancun.refused(
      sign(setCodeTx(id), k, Some(id)),
      "transaction type not supported: type 4 rejected, pool not yet in Prague"
    )

    val beforePrague = new Fixture(sepolia, 9_000_000, sepoliaCancun)
    beforePrague.fund(k)
    beforePrague.refused(
      sign(setCodeTx(id), k, Some(id)),
      "transaction type not supported: type 4 rejected, pool not yet in Prague"
    )
  }

  it should "refuse 0x2 before London and 0x1 before Berlin (mainnet block forks)" taggedAs (UnitTest, RPCTest) in {
    val id = ethMainnet.chainId.value
    val berlin = ethMainnet.forkBlockNumbers.berlinBlockNumber
    val london = ethMainnet.forkBlockNumbers.londonBlockNumber
    val k = newKey()

    val beforeLondon = new Fixture(ethMainnet, london - 1, 1_620_000_000L, baseFee = None)
    beforeLondon.fund(k)
    beforeLondon.refused(
      sign(dynamicFeeTx(id), k, Some(id)),
      "transaction type not supported: type 2 rejected, pool not yet in London"
    )
    beforeLondon.admitted(sign(accessListTx(id), k, Some(id)))

    val beforeBerlin = new Fixture(ethMainnet, berlin - 1, 1_610_000_000L, baseFee = None)
    beforeBerlin.fund(k)
    beforeBerlin.refused(
      sign(accessListTx(id), k, Some(id)),
      "transaction type not supported: type 1 rejected, pool not yet in Berlin"
    )
    beforeBerlin.admitted(sign(legacy(), k, Some(id)))
  }

  // ---------------------------------------------------------------------------------------------------------------
  // ETH: chain ID and signature
  // ---------------------------------------------------------------------------------------------------------------

  it should "refuse a typed tx signed for another chain, and not hand it to the pool" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val k = newKey()
    f.fund(k)
    f.refused(
      sign(dynamicFeeTx(chainId = 1), k, Some(1)),
      s"invalid sender: invalid chain id for signer: have 1 want ${sepolia.chainId.value}"
    )
    f.refused(
      sign(accessListTx(chainId = 1), k, Some(1)),
      s"invalid sender: invalid chain id for signer: have 1 want ${sepolia.chainId.value}"
    )
  }

  it should "refuse an EIP-155 legacy tx signed for another chain with the same error" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val k = newKey()
    f.fund(k)
    f.refused(
      sign(legacy(), k, Some(1)),
      s"invalid sender: invalid chain id for signer: have 1 want ${sepolia.chainId.value}"
    )
  }

  it should "refuse a tx whose signature recovers no sender" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val unrecoverable = SignedTransaction(legacy(), ECDSASignature(r = BigInt(1), s = BigInt(1), v = BigInt(30)))
    f.refused(unrecoverable, "invalid sender: invalid transaction v, r, s values")
  }

  // ---------------------------------------------------------------------------------------------------------------
  // ETH: gas, fees, initcode
  // ---------------------------------------------------------------------------------------------------------------

  it should "refuse a tx below its intrinsic gas" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    f.refused(
      sign(dynamicFeeTx(id, gasLimit = 20_000), k, Some(id)),
      "intrinsic gas too low: gas 20000, minimum needed 21000"
    )
  }

  it should "refuse a tx below the EIP-7623 calldata floor from Prague, and admit it before" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val id = sepolia.chainId.value
    // 100 non-zero bytes: intrinsic 21,000 + 16 * 100 = 22,600; floor 21,000 + 10 * 4 * 100 = 25,000.
    val payload = ByteString(Array.fill[Byte](100)(1))
    val k = newKey()
    val atPrague = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    atPrague.fund(k)
    atPrague.refused(
      sign(dynamicFeeTx(id, gasLimit = 23_000, payload = payload), k, Some(id)),
      "insufficient gas for floor data gas cost: gas 23000, minimum needed 25000"
    )
    val atCancun = new Fixture(sepolia, 9_000_000, sepoliaCancun)
    atCancun.fund(k)
    atCancun.admitted(sign(dynamicFeeTx(id, gasLimit = 23_000, payload = payload), k, Some(id)))
  }

  it should "refuse a tip above the fee cap" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    f.refused(
      sign(dynamicFeeTx(id, maxFee = OneGwei, tip = 2 * OneGwei), k, Some(id)),
      "max priority fee per gas higher than max fee per gas"
    )
  }

  it should "refuse a tip below the pool's minimum" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    f.refused(
      sign(dynamicFeeTx(id, tip = sepolia.minTip - 1), k, Some(id)),
      s"transaction gas price below minimum: gas tip cap ${sepolia.minTip - 1}, minimum needed ${sepolia.minTip}"
    )
  }

  it should "refuse a gas limit above EIP-7825's cap from Osaka, and above the head's gas limit" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val id = sepolia.chainId.value
    val k = newKey()
    val atOsaka = new Fixture(sepolia, 9_000_000, sepoliaOsaka, headGasLimit = 60_000_000)
    atOsaka.fund(k)
    atOsaka.refused(
      sign(dynamicFeeTx(id, gasLimit = 16_777_217), k, Some(id)),
      "transaction gas limit too high (cap: 16777216, tx: 16777217)"
    )
    val atPrague = new Fixture(sepolia, 9_000_000, sepoliaPrague, headGasLimit = 30_000_000)
    atPrague.fund(k)
    atPrague.refused(sign(dynamicFeeTx(id, gasLimit = 30_000_001), k, Some(id)), "exceeds block gas limit")
  }

  it should "keep -32602 INITCODE_SIZE_EXCEEDED for initcode over EIP-3860's limit" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    val tooLarge = sign(
      dynamicFeeTx(id, gasLimit = 10_000_000, payload = ByteString(Array.fill[Byte](49_153)(0)), to = None),
      k,
      Some(id)
    )
    f.submit(tooLarge) shouldBe Left(
      JsonRpcError.InvalidParams("INITCODE_SIZE_EXCEEDED: initcode size 49153 exceeds max 49152")
    )
    f.pool.expectNoMessage(100.millis)
  }

  // ---------------------------------------------------------------------------------------------------------------
  // ETH: the sender's account at the head
  // ---------------------------------------------------------------------------------------------------------------

  it should "refuse a nonce below the account's, and admit one at or above it" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k, nonce = 5)
    f.refused(sign(dynamicFeeTx(id, nonce = 3), k, Some(id)), "nonce too low: next nonce 5, tx nonce 3")
    f.admitted(sign(dynamicFeeTx(id, nonce = 5), k, Some(id)))
    f.admitted(sign(dynamicFeeTx(id, nonce = 7), k, Some(id)))
  }

  it should "refuse a tx the sender cannot pay for, counting gas * fee cap + value" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val id = sepolia.chainId.value
    val k = newKey()
    val cost = BigInt(21_000) * 2 * OneGwei + 1
    f.fund(k, balance = cost - 1)
    f.refused(
      sign(dynamicFeeTx(id), k, Some(id)),
      s"insufficient funds for gas * price + value: balance ${cost - 1}, tx cost $cost, overshot 1"
    )
    // An account the head's state does not hold has nothing.
    val stranger = newKey()
    f.refused(
      sign(dynamicFeeTx(id), stranger, Some(id)),
      s"insufficient funds for gas * price + value: balance 0, tx cost $cost, overshot $cost"
    )
  }

  it should "report, not admit, when there is no head or the head's state is missing" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val id = sepolia.chainId.value
    val k = newKey()
    val noHead = new Fixture(sepolia, 0, 0, noHead = true)
    noHead.refused(sign(dynamicFeeTx(id), k, Some(id)), "cannot validate transaction: no chain head")

    val missing = new Fixture(sepolia, 9_000_000, sepoliaPrague, stateMissing = true)
    val res = missing.submit(sign(dynamicFeeTx(id), k, Some(id)))
    res.left.map(_.code) shouldBe Left(-32000)
    res.left.map(_.message.startsWith("cannot validate transaction: state at head 9000000 is not available")) shouldBe
      Left(true)
    missing.pool.expectNoMessage(100.millis)

    // On the unified layout a state can also be not held (spec 018 Track C): the same answer, and nothing admitted.
    val notHeld = new Fixture(sepolia, 9_000_000, sepoliaPrague, stateNotHeld = true)
    val refused = notHeld.submit(sign(dynamicFeeTx(id), k, Some(id)))
    refused.left.map(_.code) shouldBe Left(-32000)
    refused.left.map(
      _.message.startsWith("cannot validate transaction: state at head 9000000 is not available")
    ) shouldBe Left(true)
    notHeld.pool.expectNoMessage(100.millis)
  }

  // ---------------------------------------------------------------------------------------------------------------
  // ETC (Mordor): block-number forks, ETC Fork 1 unscheduled
  // ---------------------------------------------------------------------------------------------------------------

  private val mordorHead: BigInt = 10_000_000 // post-Spiral, before ETC Fork 1 (unscheduled)

  "eth_sendRawTransaction on Mordor" should "admit 0x0 and 0x1 and refuse 0x2, 0x3 and 0x4 before ETC Fork 1" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val f = new Fixture(mordor, mordorHead, 1_700_000_000L, baseFee = None)
    val id = mordor.chainId.value
    val k0, k1, k = newKey()
    Seq(k0, k1, k).foreach(f.fund(_))
    f.admitted(sign(legacy(), k0, Some(id)))
    f.admitted(sign(accessListTx(id), k1, Some(id)))
    f.refused(
      sign(dynamicFeeTx(id), k, Some(id)),
      "transaction type not supported: type 2 rejected, pool not yet in ETC Fork 1"
    )
    f.refused(sign(blobTx(id), k, Some(id)), "transaction type not supported: type 3 rejected, pool not yet in Cancun")
    f.refused(
      sign(setCodeTx(id), k, Some(id)),
      "transaction type not supported: type 4 rejected, pool not yet in ETC Fork 1"
    )
  }

  it should "refuse 0x1 before Magneto" taggedAs (UnitTest, RPCTest) in {
    val magneto = mordor.forkBlockNumbers.magnetoBlockNumber
    // The ETC pool reads the pending block (head.number + 1, spec 032 D6): with the head two blocks before Magneto the
    // next block is still before it. One block before, the next block is Magneto's and type 1 is admitted.
    val f = new Fixture(mordor, magneto - 2, 1_600_000_000L, baseFee = None)
    val id = mordor.chainId.value
    val k = newKey()
    f.fund(k)
    f.refused(
      sign(accessListTx(id), k, Some(id)),
      "transaction type not supported: type 1 rejected, pool not yet in Magneto"
    )
  }

  it should "refuse a legacy tx signed for ETC mainnet" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(mordor, mordorHead, 1_700_000_000L, baseFee = None)
    val k = newKey()
    f.fund(k)
    f.refused(sign(legacy(), k, Some(61)), "invalid sender: invalid chain id for signer: have 61 want 63")
  }

  it should "admit a legacy tx priced at 1 gwei before ETC Fork 1, and refuse a zero price (1 wei pricelimit)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    // Mordor's base-fee-floor is 1 gwei, but before ETC Fork 1 there is no base fee: the tip is the whole gas price, and
    // the floor is core-geth's 1 wei pricelimit (ECIP-1122). Charging the floor as a base fee refused this tx.
    val f = new Fixture(mordor, mordorHead, 1_700_000_000L, baseFee = None)
    val id = mordor.chainId.value
    val k = newKey()
    f.fund(k)
    f.admitted(sign(legacy(gasPrice = OneGwei), k, Some(id)))
    f.refused(
      sign(legacy(gasPrice = 0, nonce = 1), k, Some(id)),
      "transaction gas price below minimum: gas tip cap 0, minimum needed 1"
    )
  }

  // ---------------------------------------------------------------------------------------------------------------
  // The shared rules, as the peer path uses them
  // ---------------------------------------------------------------------------------------------------------------

  "TxTypeGate" should "name the types active at the head per chain family" taggedAs (UnitTest) in {
    def header(n: BigInt, t: Long) =
      Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(n), unixTimestamp = Timestamp(t))
    TxTypeGate.activeTypes(ForkPoint.of(header(mordorHead, 0)))(using mordor) shouldBe Set[Byte](0, 1)
    TxTypeGate.activeTypes(ForkPoint.of(header(9_000_000, sepoliaShanghai)))(using sepolia) shouldBe Set[Byte](0, 1, 2)
    TxTypeGate.activeTypes(ForkPoint.of(header(9_000_000, sepoliaCancun)))(using sepolia) shouldBe Set[Byte](0, 1, 2, 3)
    TxTypeGate.activeTypes(ForkPoint.of(header(9_000_000, sepoliaPrague)))(using sepolia) shouldBe Set[Byte](0, 1, 2, 3,
      4)
  }

  // ECIP-1122's minimum tip is not in force on ETC (spec 032 T060): its 1 gwei floor belonged to the retired Olympia,
  // and ETC Fork 1 pins the base fee at 0. The ETC pool keeps core-geth's 1 wei pricelimit, before ETC Fork 1 and
  // under it, and does not read `min-tip` until a fee-policy fork schedules it.
  "TxAdmission.tipRejection" should "hold ETC to the 1 wei floor before ETC Fork 1 and under it, whatever min-tip says" taggedAs (
    UnitTest
  ) in {
    val preZero = Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(mordorHead))
    TxAdmission.tipRejection(legacy(gasPrice = OneGwei), Some(preZero))(using mordor) shouldBe None
    TxAdmission.tipRejection(legacy(gasPrice = 0), Some(preZero))(using mordor) shouldBe
      Some(TxAdmission.Rejection.TipBelowMinimum(0, 1))

    // ETC Fork 1 at the head, and a 1 gwei min-tip that ETC does not read.
    val zero = mordor.copy(
      etcForkSchedule = EtcForkSchedule(fork1 = Some(ForkActivation.AtBlock(mordorHead))),
      minTip = OneGwei
    )
    val underZero = preZero.copy(extraFields = HefPostOlympia(BigInt(0)))
    TxAdmission.tipRejection(legacy(gasPrice = 1), Some(underZero))(using zero) shouldBe None
    TxAdmission.tipRejection(legacy(gasPrice = 0), Some(underZero))(using zero) shouldBe
      Some(TxAdmission.Rejection.TipBelowMinimum(0, 1))
  }

  it should "count the blob fee in the upfront cost" taggedAs (UnitTest) in {
    val tx = blobTx(sepolia.chainId.value)
    TxAdmission.upfrontCost(tx) shouldBe BigInt(21_000) * 2 * OneGwei + BigInt(131_072) * OneGwei
  }

  // ---------------------------------------------------------------------------------------------------------------
  // #1629 S0b: the RPC layer (go-ethereum SubmitTransaction / checkTxFee), per chain
  // ---------------------------------------------------------------------------------------------------------------

  private val Unprotected = "only replay-protected (EIP-155) transactions allowed over RPC"

  "eth_sendRawTransaction (S0b)" should "refuse an unprotected legacy tx by default, on ETH and on Mordor" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    for (cfg, head, ts, baseFee) <- Seq(
        (sepolia, BigInt(9_000_000), sepoliaPrague, Some(OneGwei)),
        (mordor, mordorHead, 1_700_000_000L, None)
      )
    do
      val f = new Fixture(cfg, head, ts, baseFee = baseFee)
      val k = newKey()
      f.fund(k)
      f.refused(sign(legacy(), k, None), Unprotected)
      f.admitted(sign(legacy(), k, Some(cfg.chainId.value)))
  }

  it should "admit an unprotected legacy tx when allow-unprotected-txs is set, on ETH and on Mordor" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val allow = RpcTxSubmission(allowUnprotectedTxs = true, txFeeCap = 1.0)
    for (cfg, head, ts, baseFee) <- Seq(
        (sepolia, BigInt(9_000_000), sepoliaPrague, Some(OneGwei)),
        (mordor, mordorHead, 1_700_000_000L, None)
      )
    do
      val f = new Fixture(cfg, head, ts, baseFee = baseFee, rpc = allow)
      val k = newKey()
      f.fund(k)
      f.admitted(sign(legacy(), k, None))
  }

  it should "refuse a fee above the 1 ether cap before any other check, on ETH and on Mordor" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    // 21000 gas at 100 000 gwei is 2.1 ether. Signed for the wrong chain and unfunded: the fee cap is checked first.
    val price = BigInt(10).pow(14)
    for (cfg, head, ts, baseFee) <- Seq(
        (sepolia, BigInt(9_000_000), sepoliaPrague, Some(OneGwei)),
        (mordor, mordorHead, 1_700_000_000L, None)
      )
    do
      val f = new Fixture(cfg, head, ts, baseFee = baseFee)
      val k = newKey()
      f.refused(
        sign(legacy(gasPrice = price), k, Some(12345)),
        "tx fee (2.10 ether) exceeds the configured cap (1.00 ether)"
      )
      // with no cap, the same tx meets the pool's rules (here: signed for another chain)
      val uncapped = new Fixture(cfg, head, ts, baseFee = baseFee, rpc = RpcTxSubmission.Default.copy(txFeeCap = 0))
      uncapped.fund(k)
      uncapped.admitted(sign(legacy(gasPrice = price), k, Some(cfg.chainId.value)))
  }

  it should "price a 0x2 tx at its fee cap against the cap" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    f.refused(
      sign(dynamicFeeTx(id, maxFee = BigInt(10).pow(14), tip = OneGwei), k, Some(id)),
      "tx fee (2.10 ether) exceeds the configured cap (1.00 ether)"
    )
    f.admitted(sign(dynamicFeeTx(id, maxFee = BigInt(10).pow(13), tip = OneGwei), k, Some(id)))
  }

  // ---------------------------------------------------------------------------------------------------------------
  // #1629 S0b: blob sidecars (go-ethereum txpool validateBlobSidecar / ValidateCells; v1.16 validateBlobTx)
  // ---------------------------------------------------------------------------------------------------------------

  private val BlobSize = 131_072
  private lazy val blobA: ByteString = ByteString(new Array[Byte](BlobSize))
  // a non-constant polynomial: a constant one (blobA is 0) has the same, trivial, opening proofs as blobA
  private lazy val blobB: ByteString = ByteString(Array.tabulate[Byte](BlobSize)(i => if i == 31 then 1 else 0))
  private def commitment(blob: ByteString): ByteString =
    ByteString(ethereum.ckzg4844.CKZG4844JNI.blobToKzgCommitment(blob.toArray))
  private lazy val commitmentA = commitment(blobA)
  private lazy val commitmentB = commitment(blobB)
  private lazy val blobProofA =
    ByteString(ethereum.ckzg4844.CKZG4844JNI.computeBlobKzgProof(blobA.toArray, commitmentA.toArray))
  private lazy val cellProofsA: List[ByteString] =
    KzgCellProofs.computeCellsAndKzgProofs(blobA.toArray)._2.toList.map(ByteString(_))
  private lazy val cellProofsB: List[ByteString] =
    KzgCellProofs.computeCellsAndKzgProofs(blobB.toArray)._2.toList.map(ByteString(_))
  private def vhash(c: ByteString): BlobVersionedHash = BlobTxSidecar.versionedHash(c)

  private def blobTxHashes(chainId: BigInt, hashes: List[BlobVersionedHash]): BlobTransaction =
    blobTx(chainId).copy(blobVersionedHashes = hashes)

  /** `tx` signed and wrapped with `sidecar`, in network form. */
  private def wrapped(tx: BlobTransaction, k: AsymmetricCipherKeyPair, sidecar: BlobTxSidecar): Array[Byte] =
    sidecar.networkEncoding(sign(tx, k, Some(tx.chainId))).toArray

  private def v1(blobs: List[ByteString], commitments: List[ByteString], proofs: List[ByteString]) =
    BlobTxSidecar(BlobTxSidecar.Version1, blobs, commitments, proofs)
  private def v0(blobs: List[ByteString], commitments: List[ByteString], proofs: List[ByteString]) =
    BlobTxSidecar(BlobTxSidecar.Version0, blobs, commitments, proofs)

  "a blob tx at an Osaka head (S0b)" should "be admitted with a valid version-1 sidecar" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaOsaka, headGasLimit = 60_000_000)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    val raw = wrapped(blobTxHashes(id, List(vhash(commitmentA))), k, v1(List(blobA), List(commitmentA), cellProofsA))
    f.submitRaw(raw) shouldBe a[Right[?, ?]]
    f.pool.expectMessageType[SubmitLocalTransaction].blobTxRawBytes.map(_.toSeq) shouldBe Some(raw.toSeq)
  }

  it should "convert a version-0 sidecar to version 1, as go-ethereum's eth_sendRawTransaction does" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaOsaka, headGasLimit = 60_000_000)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    val stx = sign(blobTxHashes(id, List(vhash(commitmentA))), k, Some(id))
    val v0Form = v0(List(blobA), List(commitmentA), List(blobProofA)).networkEncoding(stx).toArray
    f.submitRaw(v0Form) shouldBe Right(stx.hash.value)
    // the pool gets (and peers are served) the version-1 form, with the cell proofs computed from the blobs
    f.pool.expectMessageType[SubmitLocalTransaction].blobTxRawBytes shouldBe
      Some(v1(List(blobA), List(commitmentA), cellProofsA).networkEncoding(stx))
  }

  it should "still refuse a converted sidecar whose commitments do not verify" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaOsaka, headGasLimit = 60_000_000)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    // blobA with blobB's commitment (and matching versioned hash): the computed cell proofs do not open it
    f.refusedRaw(
      wrapped(blobTxHashes(id, List(vhash(commitmentB))), k, v0(List(blobA), List(commitmentB), List(blobProofA))),
      "KZG verification error: invalid proof"
    )
  }

  "a blob-carrying frame tx (type 6) in its EIP-7594 network form (B-741)" should "decode, and be refused by the pool's type gate" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaOsaka, headGasLimit = 60_000_000)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    val stx = SignedTransaction(
      FrameTransaction(
        chainId = id,
        nonceKeys = Vector.empty,
        nonce = 0,
        sender = Address(k),
        frames = Vector(Frame(Frame.ModeSender, 0, To, 50_000, 0, 0, ByteString.empty)),
        maxFee = BigInt(10).pow(17),
        maxPriorityFeePerGas = OneGwei,
        blobVersionedHashes = List(vhash(commitmentA))
      )
    )
    val raw = v1(List(blobA), List(commitmentA), cellProofsA).networkEncoding(stx).toArray
    raw.head shouldBe FrameTransaction.Type
    // decoded from its wrapper (a decode failure answers -32600, not this); shipped Sepolia has no Bogotá
    f.refusedRaw(raw, "transaction type not supported: type 6 rejected, pool not yet in Bogota")
  }

  // Spec 033 T007 P3: from Bogotá the pool takes a frame tx it can evaluate directly, and the RPC answers its hash.
  "a frame tx (type 6) at a Bogotá head" should "be admitted, the transaction hash returned, and handed to the pool" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val bogotaTs = ts(sepolia, _.amsterdamTimestamp) + 1_000
    val bogota = sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(bogotaTs)))
    val f = new Fixture(bogota, 9_000_000, bogotaTs + 12, headGasLimit = 60_000_000)
    val k = newKey()
    f.fund(k)
    import com.chipprbots.ethereum.transactions.FrameTestTxs
    val stx = SignedTransaction(
      FrameTestTxs.signed(k, bogota.chainId.value, Seq(FrameTestTxs.selfVerify(), FrameTestTxs.call()))
    )
    f.admitted(stx)
    // a blob-carrying one is refused, saying what the pool does not take yet
    val blobs = SignedTransaction(
      FrameTestTxs.signed(
        k,
        bogota.chainId.value,
        Seq(FrameTestTxs.selfVerify(), FrameTestTxs.call()),
        blobs = List(vhash(commitmentA))
      )
    )
    f.refusedRaw(
      v1(List(blobA), List(commitmentA), cellProofsA).networkEncoding(blobs).toArray,
      "frame transaction not supported by this pool yet: a blob-carrying frame transaction"
    )
  }

  // B-901: with txPool.local-blob-frame-transactions, one sent in its EIP-7594 network form is taken once its sidecar
  // is verified. Without it, refused as above.
  it should "be admitted with blobs and a sidecar that verifies where the node takes them, and refused without" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    import com.chipprbots.ethereum.transactions.FrameTestTxs
    val bogotaTs = ts(sepolia, _.amsterdamTimestamp) + 1_000
    val bogota = sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(bogotaTs)))
    val f = new Fixture(bogota, 9_000_000, bogotaTs + 12, headGasLimit = 60_000_000, localBlobFrames = true)
    val k = newKey()
    f.fund(k)
    val stx = SignedTransaction(
      FrameTestTxs.signed(
        k,
        bogota.chainId.value,
        Seq(FrameTestTxs.selfVerify(), FrameTestTxs.call()),
        blobs = List(vhash(commitmentA))
      )
    )
    f.refused(stx, "missing sidecar in blob transaction")
    f.refusedRaw(
      v1(List(blobA), List(commitmentA), cellProofsB).networkEncoding(stx).toArray,
      "KZG verification error: invalid proof"
    )
    // the EIP-4844 form, which is no network form of type 6: undecodable, and not converted as type 3's is
    f.submitRaw(v0(List(blobA), List(commitmentA), List(blobProofA)).networkEncoding(stx).toArray) shouldBe
      Left(JsonRpcError.InvalidRequest)
    f.pool.expectNoMessage(100.millis)
    val raw = v1(List(blobA), List(commitmentA), cellProofsA).networkEncoding(stx)
    f.submitRaw(raw.toArray) shouldBe Right(stx.hash.value)
    val submitted = f.pool.expectMessageType[SubmitLocalTransaction]
    submitted.signedTransaction shouldBe stx
    submitted.blobTxRawBytes shouldBe Some(raw)
  }

  it should "refuse versioned hashes that do not match the commitments" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaOsaka, headGasLimit = 60_000_000)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    val sc = v1(List(blobA), List(commitmentA), cellProofsA)
    def hex(h: BlobVersionedHash) = "0x" + Hex.toHexString(h.value.toArray)
    f.refusedRaw(
      wrapped(blobTxHashes(id, List(vhash(commitmentB))), k, sc),
      s"blob 0: computed hash ${hex(vhash(commitmentA))} mismatches transaction one ${hex(vhash(commitmentB))}"
    )
    f.refusedRaw(
      wrapped(blobTxHashes(id, List(vhash(commitmentA), vhash(commitmentB))), k, sc),
      "invalid number of 1 blob commitments compared to 2 blob hashes"
    )
  }

  it should "refuse more than 6 blobs" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaOsaka, headGasLimit = 60_000_000)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    val seven = List.fill(7)(commitmentA)
    f.refusedRaw(
      wrapped(blobTxHashes(id, seven.map(vhash)), k, v1(List.fill(7)(blobA), seven, Nil)),
      "transaction blob limit exceeded: blob count 7, limit 6"
    )
  }

  it should "refuse a blob tx with no blobs, and a wrong cell-proof count" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaOsaka, headGasLimit = 60_000_000)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    f.refusedRaw(wrapped(blobTxHashes(id, Nil), k, v1(Nil, Nil, Nil)), "blobless blob transaction")
    f.refusedRaw(
      wrapped(blobTxHashes(id, List(vhash(commitmentA))), k, v1(List(blobA), List(commitmentA), List(blobProofA))),
      "Wrong sidecar format: invalid number of 1 blob proofs expected 128"
    )
  }

  it should "refuse cell proofs that do not verify" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaOsaka, headGasLimit = 60_000_000)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    f.refusedRaw(
      wrapped(blobTxHashes(id, List(vhash(commitmentA))), k, v1(List(blobA), List(commitmentA), cellProofsB)),
      "KZG verification error: invalid proof"
    )
  }

  "a blob tx before Osaka (S0b)" should "be admitted with a valid version-0 sidecar" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    val raw =
      wrapped(blobTxHashes(id, List(vhash(commitmentA))), k, v0(List(blobA), List(commitmentA), List(blobProofA)))
    f.submitRaw(raw) shouldBe a[Right[?, ?]]
    f.pool.expectMessageType[SubmitLocalTransaction]
  }

  it should "refuse a version-1 (cell proof) sidecar, as go-ethereum v1.16 does" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    f.refusedRaw(
      wrapped(blobTxHashes(id, List(vhash(commitmentA))), k, v1(List(blobA), List(commitmentA), cellProofsA)),
      "cell proof is not supported yet"
    )
  }

  it should "refuse no blobs, more than 6, and a blob proof that does not verify" taggedAs (UnitTest, RPCTest) in {
    val f = new Fixture(sepolia, 9_000_000, sepoliaPrague)
    val id = sepolia.chainId.value
    val k = newKey()
    f.fund(k)
    f.refusedRaw(wrapped(blobTxHashes(id, Nil), k, v0(Nil, Nil, Nil)), "blobless blob transaction")
    val seven = List.fill(7)(commitmentA)
    f.refusedRaw(
      wrapped(blobTxHashes(id, seven.map(vhash)), k, v0(List.fill(7)(blobA), seven, Nil)),
      "too many blobs in transaction: have 7, permitted 6"
    )
    val wrongProof = ByteString(ethereum.ckzg4844.CKZG4844JNI.computeBlobKzgProof(blobB.toArray, commitmentB.toArray))
    f.refusedRaw(
      wrapped(blobTxHashes(id, List(vhash(commitmentA))), k, v0(List(blobA), List(commitmentA), List(wrongProof))),
      "invalid blob 0: invalid proof"
    )
  }

  "a blob tx on Mordor (S0b)" should "meet the type gate before its sidecar is looked at" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val f = new Fixture(mordor, mordorHead, 1_700_000_000L, baseFee = None)
    val id = mordor.chainId.value
    val k = newKey()
    f.fund(k)
    f.refusedRaw(
      wrapped(blobTxHashes(id, List(vhash(commitmentA))), k, v0(List(blobA), List(commitmentA), List(blobProofA))),
      "transaction type not supported: type 3 rejected, pool not yet in Cancun"
    )
  }

  private def readResource(path: String): Array[Byte] =
    val is = getClass.getResourceAsStream(path)
    try is.readAllBytes()
    finally is.close()
