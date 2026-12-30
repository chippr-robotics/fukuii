package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.scalatest.Assertion
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Mocks.MockValidatorsAlwaysSucceed
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.generateKeyPair
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostCancun
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.jsonrpc.BlockParam
import com.chipprbots.ethereum.jsonrpc.CallErrors
import com.chipprbots.ethereum.jsonrpc.DebugTracingService
import com.chipprbots.ethereum.jsonrpc.DebugTracingService.*
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.ServiceResponse
import com.chipprbots.ethereum.jsonrpc.TraceService
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.rlp.PrefixedRLPEncodable
import com.chipprbots.ethereum.rlp.RLPImplicitConversions.toEncodeable
import com.chipprbots.ethereum.rlp.RLPImplicits.given
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.encode
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.Config.SyncConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.ForkTimestamps
import com.chipprbots.ethereum.vm.CallTracer
import com.chipprbots.ethereum.vm.ImportProfile
import com.chipprbots.ethereum.vm.StructLogTracer

/** Every trace of a mined transaction runs on the state the chain ran it on, and ends as its receipt says (B-1271).
  *
  * Each block here is executed by the node's own block execution on one fork of ETC or ETH, and traced through the
  * services the JSON-RPC methods call. What a trace must show is read from that execution: its receipts, its state, and
  * what the block's contracts wrote down of the balances they saw. Before B-1271 a block before Amsterdam, and every
  * ETC block, was replayed on the bare VM: the sender got no unused gas back, the miner was not paid, a self-destructed
  * account stayed, an EIP-7702 list did nothing and the calldata floor was not charged.
  */
class MinedTraceReplaySpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private def code(hex: String): ByteString = ByteString(Hex.decode(hex.replace(" ", "")))

  private val Gwei = BigInt(1_000_000_000)
  private val Ether = Gwei * Gwei
  private val Price = Gwei * 100
  private val Payee = Address(0x9001)
  private val Loop = Address(0x9002)
  private val Witness = Address(0x9003)
  private val WitnessOfBlob = Address(0x9004)
  private val Dies = Address(0x9005)
  private val Clears = Address(0x9006)
  private val Ommer = Address(0x9007)
  private val Coinbase = Address(0xcafe)

  /** Writes down and returns BALANCE(CALLER), BALANCE(COINBASE) and EXTCODESIZE(Dies). */
  private val witness = code(
    "33 31 80 6000 52 6000 55" + "41 31 80 6020 52 6001 55" + "61 9005 3b 80 6040 52 6002 55" + "6060 6000 f3"
  )

  private val contracts = Seq(
    Loop -> code("5b 6000 56"),
    Witness -> witness,
    WitnessOfBlob -> witness,
    Dies -> code("61 9001 ff"), // SELFDESTRUCT(Payee)
    Clears -> code("6000 6000 55") // slot 0 from 1 to 0, which is refunded
  )

  private val far = BigInt(Long.MaxValue)

  /** ETC with every fork from the start up to Mystique, or, with `early`, on Frontier's rules for ever. */
  private def etcConfig(early: Boolean): BlockchainConfig =
    val later = if early then far else BigInt(0)
    Config.blockchains.blockchainConfig.withUpdatedForkBlocks(
      _.copy(
        frontierBlockNumber = 0,
        homesteadBlockNumber = later,
        eip106BlockNumber = later,
        eip150BlockNumber = later,
        eip155BlockNumber = later,
        eip160BlockNumber = later,
        eip161BlockNumber = later,
        byzantiumBlockNumber = far,
        atlantisBlockNumber = later,
        aghartaBlockNumber = later,
        phoenixBlockNumber = later,
        magnetoBlockNumber = later,
        mystiqueBlockNumber = later,
        spiralBlockNumber = far
      )
    )

  private case class Fork(
      name: String,
      config: BlockchainConfig,
      header: BlockHeader,
      typed: Boolean = true,
      replayProtected: Boolean = true
  ):
    def tip: BigInt = Price - header.baseFee.getOrElse(BigInt(0))
    private def at = (header.number.value, header.unixTimestamp)
    def cancun: Boolean = config.isCancunTimestamp(header.unixTimestamp)
    def prague: Boolean = config.isPragueTimestamp(header.unixTimestamp)
    def wasp: Boolean = config.etcForkSchedule.isWaspActive.tupled(at)

    /** EIP-6780: only a contract of the same transaction is destroyed. */
    def keepsContracts: Boolean = cancun || wasp

    /** EIP-7702. */
    def delegates: Boolean = config.isEip7702Active.tupled(at)

    /** EIP-7623. */
    def floors: Boolean = config.isEip7623Active.tupled(at)

  private val powHeader = Fixtures.Blocks.ValidBlock.header.copy(
    number = BlockNumber(46),
    gasLimit = GasAmount(30_000_000),
    beneficiary = Coinbase.bytes,
    extraFields = HefEmpty
  )

  private val frontier =
    Fork("ETC Frontier", etcConfig(early = true), powHeader, typed = false, replayProtected = false)
  private val mystique = Fork("ETC Mystique", etcConfig(early = false), powHeader, typed = false)
  // ETC's rules after Spiral, on in this configuration alone: no chain schedules them. Stinger is what fukuii has of it,
  // EIP-7623 and EIP-7825, which no conf can schedule either.
  private def afterSpiral(name: String, stinger: Option[ForkActivation]): Fork = Fork(
    name,
    etcConfig(early = false)
      .withUpdatedForkBlocks(_.copy(spiralBlockNumber = 0))
      .copy(etcForkSchedule = EtcForkSchedule(wasp = Some(ForkActivation.AtBlock(0)), stinger = stinger)),
    powHeader.copy(extraFields = HefPostOlympia(baseFee = 0))
  )
  private val wasp = afterSpiral("ETC Wasp", stinger = None)
  private val stinger = afterSpiral("ETC Stinger", stinger = Some(ForkActivation.AtBlock(0)))
  private val london = Fork(
    "ETH London",
    amsterdamConfig.copy(forkTimestamps = ForkTimestamps()),
    powHeader.copy(extraFields = HefPostOlympia(baseFee = 7))
  )
  private val cancun = Fork(
    "ETH Cancun",
    amsterdamConfig,
    preAmsterdamHeader(46, 70).copy(extraFields =
      HefPostCancun(
        baseFee = 7,
        withdrawalsRoot = ByteString(MerklePatriciaTrie.EmptyRootHash),
        blobGasUsed = 131072,
        excessBlobGas = 0,
        parentBeaconBlockRoot = ByteString(new Array[Byte](32))
      )
    )
  )
  private val prague = Fork("ETH Prague", amsterdamConfig, preAmsterdamHeader(46, 130))
  private val amsterdam = Fork("ETH Amsterdam", amsterdamConfig, amsterdamHeader(46, 460))
  private val forks = Seq(frontier, mystique, wasp, stinger, london, cancun, prague, amsterdam)

  private case class Tx(
      to: Option[Address],
      gasLimit: BigInt,
      value: BigInt = 0,
      input: ByteString = ByteString.empty,
      authorizes: Seq[AsymmetricCipherKeyPair] = Nil,
      blob: Boolean = false
  )

  private val authority: AsymmetricCipherKeyPair = generateKeyPair(setup.secureRandom)

  /** Signs an authorization and holds 7 wei; nothing else in a block has to do with it. */
  private val quiet: AsymmetricCipherKeyPair = generateKeyPair(setup.secureRandom)

  private def authorization(keys: AsymmetricCipherKeyPair, target: Address, chainId: BigInt): SetCodeAuthorization =
    val sigHash = kec256(
      encode(
        PrefixedRLPEncodable(
          0x05,
          RLPList(toEncodeable(chainId), toEncodeable(target.toArray), toEncodeable(BigInt(0)))
        )
      )
    )
    val sig = ECDSASignature.sign(sigHash, keys)
    val yParity = if sig.v == ECDSASignature.negativePointSign then BigInt(0) else BigInt(1)
    SetCodeAuthorization(chainId, target, 0, yParity, sig.r, sig.s)

  private def signed(fork: Fork, tx: Tx, nonce: Int): SignedTransaction =
    val chainId = fork.config.chainId.value
    val gas = GasAmount(tx.gasLimit)
    val unsigned =
      if tx.authorizes.nonEmpty then
        val auths = tx.authorizes.toList.map(authorization(_, Witness, chainId))
        SetCodeTransaction(chainId, nonce, Price, Price, gas, tx.to, tx.value, tx.input, Nil, auths)
      else if tx.blob then
        val hash = BlobVersionedHash(ByteString(1.toByte +: new Array[Byte](31)))
        BlobTransaction(chainId, nonce, Price, Price, gas, tx.to, tx.value, tx.input, Nil, Price, List(hash))
      else if fork.typed then
        TransactionWithDynamicFee(chainId, nonce, Price, Price, gas, tx.to, tx.value, tx.input, Nil)
      else LegacyTransaction(nonce, GasPrice(Price), gas, tx.to, tx.value, tx.input)
    SignedTransaction.sign(unsigned, senderKeyPair, Option.when(fork.replayProtected)(chainId))

  /** What every fork's block holds: gas unspent, then a transfer that needs it back, a self-destruct, a look at the
    * balances and at what is left of the destroyed account, a storage refund, a failure and a creation; from Cancun a
    * blob transaction, and from Prague and Wasp a delegation, a call of it and a transaction of much calldata.
    */
  private def busy(fork: Fork): Seq[Tx] =
    Seq(
      Tx(Some(Payee), 5_000_000),
      Tx(Some(Payee), 21_000 * 9, value = Ether * 6 / 10),
      Tx(Some(Dies), 200_000),
      Tx(Some(Witness), 400_000),
      Tx(Some(Clears), 200_000),
      Tx(Some(Loop), 100_000),
      Tx(None, 400_000, input = code("6001 6000 53 6001 6000 f3"))
    ) ++
      Option.when(fork.cancun || fork.delegates)(Tx(Some(WitnessOfBlob), 400_000, blob = fork.cancun)) ++
      (if fork.delegates then
         Seq(
           Tx(Some(Payee), 400_000, authorizes = Seq(authority, quiet)),
           Tx(Some(Address(authority)), 400_000),
           Tx(Some(Payee), 200_000, input = ByteString(Array.fill[Byte](1000)(1)))
         )
       else Nil)

  private val WitnessTx = 3
  private val FailedTx = 5
  private val CreationTx = 6
  private val BlobTx = 7
  private val DelegationTx = 8
  private val CallOfAuthorityTx = 9
  private val FloorTx = 10

  /** What the creation makes: an address that already held 5 wei. */
  private val Created = CallErrors.createAddress(senderAddress, CreationTx)

  /** A block of `txs`, all of one sender that holds one ether, executed, given its state root, and stored. */
  private class Node(val fork: Fork)(txs: Seq[Tx]) extends EphemBlockchainTestSetup:
    implicit override lazy val blockchainConfig: BlockchainConfig = fork.config
    override lazy val blockQueue: BlockQueue = BlockQueue(blockchainReader, SyncConfig(Config.config))
    override lazy val blockValidation: BlockValidation =
      new BlockValidation(mining.withValidators(MockValidatorsAlwaysSucceed), blockchainReader, blockQueue)

    val parent: InMemoryWorldStateProxy =
      val empty = InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        scratchState,
        (_: BigInt) => None,
        UInt256.Zero,
        ByteString(MerklePatriciaTrie.EmptyRootHash),
        noEmptyAccounts = fork != frontier,
        ethCompatibleStorage = true
      )
      val funded = empty
        .saveAccount(senderAddress, Account(UInt256(0), UInt256(Ether)))
        .saveAccount(Payee, Account(UInt256(0), UInt256(1)))
        .saveAccount(Address(quiet), Account(UInt256(0), UInt256(7)))
        .saveAccount(Created, Account(UInt256(0), UInt256(5)))
      val deployed = contracts.foldLeft(funded) { case (w, (address, runtime)) =>
        w.saveAccount(address, Account(UInt256(1), UInt256(3), codeHash = CodeHash(kec256(runtime))))
          .saveCode(address, runtime)
      }
      InMemoryWorldStateProxy.persistStateAndWriteCode(
        deployed.saveStorage(Clears, deployed.getStorage(Clears).store(UInt256(0), UInt256(1)))
      )

    val parentHeader: BlockHeader =
      fork.header.copy(number = BlockNumber(45), stateRoot = TrieRoot(parent.stateRootHash))
    holdState(Block(parentHeader, BlockBody.empty))
    blockchainWriter.storeBlockHeader(parentHeader).commit()

    val transactions: Seq[SignedTransaction] = txs.zipWithIndex.map((tx, nonce) => signed(fork, tx, nonce))
    private val ommers =
      if fork.header.isPoS then Nil else Seq(parentHeader.copy(beneficiary = Ommer.bytes, extraData = ByteString("o")))
    private val execution = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      blockValidation
    )

    /** Block execution of the block's first `n` transactions. */
    def executed(n: Int): BlockResult =
      val header = fork.header.copy(parentHash = parentHeader.hash)
      execution
        .executeBlockTransactions(Block(header, BlockBody(transactions.take(n), ommers)), parent)
        .fold(e => fail(s"${fork.name}: $e"), identity)

    def root(world: InMemoryWorldStateProxy): ByteString = InMemoryWorldStateProxy.persistState(world).stateRootHash

    val result: BlockResult = executed(transactions.size)

    /** What the block does after its transactions: the reward of its miner and of its ommers' on proof of work. */
    def rewarded(world: InMemoryWorldStateProxy): InMemoryWorldStateProxy =
      mining.blockPreparator.payBlockReward(block, world)

    lazy val block: Block =
      val unsealed = Block(fork.header.copy(parentHash = parentHeader.hash), BlockBody(transactions, ommers))
      val root = InMemoryWorldStateProxy
        .persistState(mining.blockPreparator.payBlockReward(unsealed, result.worldState))
        .stateRootHash
      unsealed.copy(header = unsealed.header.copy(stateRoot = TrieRoot(root)))

    blockchainWriter
      .storeBlock(block)
      .and(blockchainWriter.storeReceipts(block.header.hash, result.receipts))
      .commit()
    transactions.zipWithIndex.foreach { (stx, i) =>
      storagesInstance.storages.transactionMappingStorage
        .put(stx.hash.value, TransactionLocation(block.header.hash.value, i))
        .commit()
    }
    storagesInstance.storages.appStateStorage
      .putBestBlockInfo(com.chipprbots.ethereum.domain.appstate.BlockInfo(block.header.hash.value, 46))
      .commit()

    /** The gas of each transaction, by the receipts. */
    val gas: Seq[BigInt] =
      val total = result.receipts.map(_.cumulativeGasUsed)
      total.zip(BigInt(0) +: total).map(_ - _)

    val ledger: StxLedger =
      new StxLedger(blockchainReader, storagesInstance.storages.evmCodeStorage, mining.blockPreparator, this)
    private val mapping = storagesInstance.storages.transactionMappingStorage
    private val debug =
      new DebugTracingService(blockchain, blockchainReader, mining, ledger, mapping, chainConfig = blockchainConfig)
    private val flat =
      new TraceService(blockchain, blockchainReader, mining, ledger, mapping, chainConfig = blockchainConfig)

    private def answer[A](response: ServiceResponse[A]): A =
      response.unsafeRunSync().fold((e: JsonRpcError) => fail(s"${fork.name}: ${e.message}"), identity)

    private val at = BlockParam.WithNumber(46)
    private val options = TraceService.TraceOptions(trace = true, vmTrace = true)
    def ofBlock(tracer: String): Seq[JValue] =
      answer(
        debug.traceBlockByHash(TraceBlockByHashRequest(block.header.hash.value, TraceConfig(Some(tracer))))
      ).results
        .map(_.result)
    def ofBlockByNumber(tracer: String): Seq[JValue] =
      answer(debug.traceBlockByNumber(TraceBlockByNumberRequest(at, TraceConfig(Some(tracer))))).results.map(_.result)
    def ofChain(tracer: String): Seq[JValue] =
      debug
        .traceChainBlockRange(BlockParam.WithNumber(45), at, TraceConfig(Some(tracer)))
        .unsafeRunSync()
        .fold(e => fail(e.message), _.flatMap(_.traces.map(_.result)))
    def ofTransaction(i: Int, tracer: String): JValue =
      answer(
        debug.traceTransaction(TraceTransactionRequest(transactions(i).hash.value, TraceConfig(Some(tracer))))
      ).result
    def intermediateRoots: Seq[ByteString] =
      answer(debug.intermediateRoots(IntermediateRootsRequest(block.header.hash.value))).roots
    def flatOfBlock: Seq[JValue] = answer(flat.traceBlock(TraceService.TraceBlockRequest(at))).traces
    def flatOfTransaction(i: Int): Seq[JValue] =
      answer(flat.traceTransaction(TraceService.TraceTransactionRequest(transactions(i).hash.value))).traces
    def replayOfBlock: Seq[JValue] =
      answer(flat.replayBlockTransactions(TraceService.TraceReplayBlockTransactionsRequest(at, options))).results
    def replayOfTransaction(i: Int): JValue =
      answer(
        flat.replayTransaction(TraceService.TraceReplayTransactionRequest(transactions(i).hash.value, options))
      ).result

    /** What the chain's own run of a witness contract wrote down. */
    def witnessed(contract: Address): Seq[BigInt] =
      (0 to 2).map(slot => result.worldState.getStorage(contract).load(BigInt(slot)))

  private def onEach(some: Seq[Fork] = forks)(check: Node => Any): Unit =
    some.foreach(fork => withClue(s"${fork.name}: ")(check(new Node(fork)(busy(fork)))))

  private def hex(n: BigInt): JString = JString("0x" + n.toString(16))
  private def key(address: Address): String = "0x" + Hex.toHexString(address.bytes.toArray)
  private def number(v: JValue): BigInt = v match
    case JString(s) => BigInt(s.stripPrefix("0x"), 16)
    case other      => fail(s"not a quantity: $other")
  private def words(v: JValue): Seq[BigInt] = v match
    case JString(s) => s.stripPrefix("0x").grouped(64).map(BigInt(_, 16)).toSeq
    case other      => fail(s"not data: $other")

  "The block these traces are of" should "do on each fork what makes a bare replay of it wrong" taggedAs (
    UnitTest,
    StateTest
  ) in onEach() { node =>
    val fork = node.fork
    // on chain the big transfer went through, the endless loop did not, and the creation made its contract
    node.result.worldState.getBalance(Payee).toBigInt should be > Ether * 6 / 10
    node.gas(FailedTx) shouldBe BigInt(100_000)
    node.result.worldState.getCode(Created) shouldBe code("01")
    val Seq(sender, coinbase, sizeOfDead) = node.witnessed(Witness)
    coinbase shouldBe node.gas.take(WitnessTx).sum * fork.tip
    sender shouldBe Ether - Ether * 6 / 10 - (node.gas.take(WitnessTx).sum + 400_000) * Price
    sizeOfDead shouldBe (if fork.keepsContracts then BigInt(4) else BigInt(0))
    if fork == wasp then node.gas(FloorTx) shouldBe BigInt(37_000)
    if fork == stinger || fork == prague then node.gas(FloorTx) shouldBe BigInt(61_000)
    if fork.cancun then
      // one blob at the least blob fee, 1 wei a gas, is held back before the code runs
      node.witnessed(WitnessOfBlob).head shouldBe
        Ether - Ether * 6 / 10 - (node.gas.take(BlobTx).sum + 400_000) * Price - 131_072
    if fork.delegates then
      val delegation = code("ef0100") ++ Witness.bytes
      Seq(authority, quiet).foreach(k => node.result.worldState.getCode(Address(k)) shouldBe delegation)
  }

  "Every trace of a mined transaction" should "end with the gas and the status of its receipt" taggedAs (
    UnitTest,
    StateTest
  ) in onEach() { node =>
    val calls = node.ofBlock("callTracer")
    calls.map(t => number(t \ "gasUsed")) shouldBe node.gas
    calls.map(t => number(t \ "gas")) shouldBe node.transactions.map(_.tx.gasLimit.value)
    calls.map(t => (t \ "error") != JNothing) shouldBe calls.indices.map(_ == FailedTx)
    val steps = node.ofBlock("structLogger")
    steps.map(_ \ "gas") shouldBe node.gas.map(JInt(_))
    steps.map(_ \ "failed") shouldBe steps.indices.map(i => JBool(i == FailedTx))
    val roots = node.flatOfBlock.filter(t => (t \ "traceAddress") == JArray(Nil))
    roots.map(_ \ "result").zipWithIndex.collect { case (r, i) if i != FailedTx => number(r \ "gasUsed") } shouldBe
      node.gas.patch(FailedTx, Nil, 1)
    if node.fork != frontier then
      node.result.receipts.map(_.postTransactionStateHash) shouldBe
        calls.indices.map(i => if i == FailedTx then FailureOutcome else SuccessOutcome)
  }

  it should "show a contract the balances and the accounts the chain showed it" taggedAs (UnitTest, StateTest) in
    onEach() { node =>
      words(node.ofTransaction(WitnessTx, "callTracer") \ "output") shouldBe node.witnessed(Witness)
      words(node.ofBlock("callTracer")(WitnessTx) \ "output") shouldBe node.witnessed(Witness)
      words(node.ofBlock("structLogger")(WitnessTx) \ "returnValue") shouldBe node.witnessed(Witness)
      words(node.flatOfTransaction(WitnessTx).head \ "result" \ "output") shouldBe node.witnessed(Witness)
      if node.fork.cancun then
        words(node.ofTransaction(BlobTx, "callTracer") \ "output") shouldBe node.witnessed(WitnessOfBlob)
    }

  it should "run a delegated account's code, and charge an authorization, from Prague and Wasp" taggedAs (
    UnitTest,
    StateTest
  ) in onEach(forks.filter(_.delegates)) { node =>
    // the authority's code is the witness's: it returns three words, where the bare replay found no code
    words(node.ofTransaction(CallOfAuthorityTx, "callTracer") \ "output") should have size 3
    number(node.ofTransaction(DelegationTx, "callTracer") \ "gasUsed") shouldBe node.gas(DelegationTx)
    number(node.ofTransaction(FloorTx, "callTracer") \ "gasUsed") shouldBe node.gas(FloorTx)
  }

  it should "be the same asked for alone, with its block and with a range" taggedAs (UnitTest, StateTest) in
    onEach() { node =>
      Seq("callTracer", "structLogger", "prestateTracer").foreach { tracer =>
        withClue(s"$tracer: ") {
          val block = node.ofBlock(tracer)
          block shouldBe node.transactions.indices.map(node.ofTransaction(_, tracer))
          block shouldBe node.ofBlockByNumber(tracer)
          block shouldBe node.ofChain(tracer)
        }
      }
      node.flatOfBlock shouldBe node.transactions.indices.flatMap(node.flatOfTransaction)
      val replayed = node.replayOfBlock
      replayed shouldBe node.transactions.indices.map(node.replayOfTransaction)
      replayed.flatMap(r => (r \ "trace").children) shouldBe node.flatOfBlock
      replayed.map(_ \ "vmTrace" \ "ops").map(_.children.size) shouldBe
        node.ofBlock("structLogger").map(t => (t \ "structLogs").children.size.max(1))
    }

  "debug_intermediateRoots" should "give the root execution left after each transaction, and nothing after the last" taggedAs (
    UnitTest,
    StateTest
  ) in onEach() { node =>
    val roots = node.intermediateRoots
    roots shouldBe (1 to node.transactions.size).map(n => node.root(node.executed(n).worldState))
    if node.fork == frontier then
      roots shouldBe node.result.receipts.map(_.postTransactionStateHash).collect { case HashOutcome(root) => root }
    // This header's root is this test's own: the last root with the rewards, which go-ethereum and core-geth leave out
    // here too. DebugTraceConformanceSpec holds the roots to the headers of a chain go-ethereum made.
    val stxs = node.transactions.map(SignedTransactionWithSender(_, senderAddress))
    val after = node.ledger.advanceWorldToTx(node.block.header, stxs, stxs.size, node.parentHeader)
    node.root(after) shouldBe roots.last
    node.root(node.rewarded(after)) shouldBe node.block.header.stateRoot.value
    (roots.last == node.block.header.stateRoot.value) shouldBe node.fork.header.isPoS
  }

  "The prestateTracer" should "show each account as it was before the transaction, its gas not yet bought" taggedAs (
    UnitTest,
    StateTest
  ) in onEach() { node =>
    node.transactions.indices.foreach { i =>
      withClue(s"transaction $i: ") {
        val before = node.executed(i).worldState
        val traced = node.ofTransaction(i, "prestateTracer")
        (traced \ key(senderAddress) \ "balance") shouldBe hex(before.getBalance(senderAddress).toBigInt)
        (traced \ key(senderAddress) \ "nonce") shouldBe JInt(i)
        traced.children.size should be > 0
      }
    }
  }

  it should "name the miner, a created address, the authorities and a delegation's target" taggedAs (
    UnitTest,
    StateTest
  ) in onEach() { node =>
    def balanceOf(i: Int, address: Address): JValue =
      node.ofTransaction(i, "prestateTracer") \ key(address) \ "balance"
    // go-ethereum leaves out an account that did not exist, which the miner did not before it was paid
    balanceOf(0, Coinbase) shouldBe JNothing
    balanceOf(1, Coinbase) shouldBe hex(node.gas.head * node.fork.tip)
    balanceOf(CreationTx, Created) shouldBe hex(5)
    if node.fork.delegates then
      balanceOf(DelegationTx, Address(quiet)) shouldBe hex(7) // named by its authorization alone
      // the authority had no account before its list was applied, and has the delegation after
      balanceOf(DelegationTx, Address(authority)) shouldBe JNothing
      (node.ofTransaction(CallOfAuthorityTx, "prestateTracer") \ key(Address(authority)) \ "nonce") shouldBe JInt(1)
      balanceOf(CallOfAuthorityTx, Witness) shouldBe hex(3)
  }

  "A replay" should "leave the figures of a block being imported alone" taggedAs (UnitTest, StateTest) in {
    val node = new Node(frontier)(busy(frontier))
    def timed(body: => Any): ImportProfile.Snapshot =
      ImportProfile.begin() shouldBe true
      try body
      finally ()
      ImportProfile.end()
    // block execution on the thread that began the block is counted, its persist after each transaction too
    val imported = timed(node.executed(node.transactions.size))
    imported.frames should be > 0L
    imported.txPersistNanos should be > 0L
    // a trace asked for meanwhile runs on another thread, as every request does, and is not
    val traced = timed {
      val rpc = new Thread(() =>
        node.ofBlock("callTracer")
        node.intermediateRoots
        ()
      )
      rpc.start()
      rpc.join()
    }
    traced.copy(totalNanos = 0) shouldBe timed(()).copy(totalNanos = 0)
  }

  "The first transaction of a block" should "trace as it always did where nothing after it is asked" taggedAs (
    UnitTest,
    StateTest
  ) in onEach(Seq(frontier, mystique, london, cancun)) { node =>
    // no state of an earlier transaction is missing here, and before Prague nothing of the transaction's own is
    def same(tx: Tx): Assertion =
      val stx = SignedTransactionWithSender(signed(node.fork, tx, 0), senderAddress)
      def world = node.ledger.advanceWorldToTx(node.block.header, Seq(stx), 0, node.parentHeader)
      Seq(
        () => new CallTracer(withLog = true),
        () => new StructLogTracer(enableMemory = true, enableStorage = true)
      ).map { tracer =>
        val (bare, mined) = (tracer(), tracer())
        node.ledger.simulateTransactionWithTracer(stx, node.block.header, world, bare)
        node.ledger.replayTransaction(stx, node.block.header, world, Some(mined))
        mined.getResult shouldBe bare.getResult
      }.last
    busy(node.fork).filterNot(_.blob).filter(_.value == 0).foreach(same)
    // a creation that cannot pay for its code: on Frontier a success with no code, which a tracer is told failed
    val shortOfItsCode = Tx(None, 60_000, input = code("6103e8 6000 f3"))
    same(shortOfItsCode)
    val alone = new Node(node.fork)(Seq(shortOfItsCode))
    alone.result.receipts.head.cumulativeGasUsed < 60_000 shouldBe (node.fork == frontier)
    (alone.ofTransaction(0, "callTracer") \ "error") shouldBe JString("contract creation code storage out of gas")
  }
