package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.annotation.unused
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import com.typesafe.config.ConfigFactory
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.crypto.keyPairFromPrvKey
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.MptStorageDecorator
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.StaleStateViewException
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.jsonrpc.EthInfoService.*
import com.chipprbots.ethereum.jsonrpc.EthSimulateService.*
import com.chipprbots.ethereum.jsonrpc.EthUserService.*
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** B-230: a build writes no contract code, so a contract the pending block deploys is in the pending block's world and
  * nowhere else until the block is imported. The methods that run on "pending" run on that world (`ResolvedHeader`'s
  * `pendingState`): eth_getCode, eth_call and eth_estimateGas here; eth_createAccessList, debug_traceCall and
  * trace_call take the same world.
  *
  * The pending block is the real proof-of-work block generator's, on the shipped Mordor config. Its trie nodes are in
  * the build's own buffer, not the store, so a method that reads "pending" through the stores by the pending header
  * finds neither its state nor its code. eth_simulateV1 did ("State node doesn't exist"); it now reads the pending
  * world through an overlay of its own (B-458).
  */
// scalastyle:off magic.number
class PendingBlockCodeSpec extends AnyFlatSpec with Matchers:

  implicit val runtime: IORuntime = IORuntime.global

  private val mordor: BlockchainConfig =
    BlockchainConfig.fromRawConfig(ConfigFactory.load().getConfig("fukuii.blockchains.mordor"))

  // hive's well-known funded key, 0xa94f5374fce5edbc8e2a8697c15331677e6ebf0b
  private val senderKeyPair: AsymmetricCipherKeyPair =
    keyPairFromPrvKey(Hex.decode("45a915e4d060149eb4365960e6a7a45f334393093061116b197e3240065ff2d8"))
  private val Sender: Address = Address(senderKeyPair)

  // runtime: return the word 42; the init code returns those 10 bytes
  private val Runtime: ByteString = ByteString(Hex.decode("602a60005260206000f3"))
  private val InitCode: ByteString = ByteString(Hex.decode("69" + "602a60005260206000f3" + "600052600a6016f3"))
  private val Contract: Address = CallErrors.createAddress(Sender, mordor.accountStartNonce.toBigInt)
  private val FortyTwo: ByteString = ByteString(Hex.decode("00" * 31 + "2a"))

  private class Node extends EphemBlockchainTestSetup:
    implicit override lazy val blockchainConfig: BlockchainConfig = mordor
    override lazy val validators: ValidatorsExecutor = ValidatorsExecutor(Protocol.MockedPow)
    override lazy val mining: TestMining = buildTestMining().withValidators(validators).withVM(vm)

    private val parentState: ByteString = InMemoryWorldStateProxy
      .persistState(
        InMemoryWorldStateProxy(
          storagesInstance.storages.evmCodeStorage,
          blockchain.getBackingMptStorage(-1),
          (n: BigInt) => blockchainReader.getBlockHeaderByNumber(n).map(_.hash.value),
          mordor.accountStartNonce,
          ByteString(MerklePatriciaTrie.EmptyRootHash),
          noEmptyAccounts = false,
          ethCompatibleStorage = mordor.ethCompatibleStorage
        ).saveAccount(Sender, Account(nonce = mordor.accountStartNonce, balance = UInt256(BigInt(10).pow(19))))
      )
      .stateRootHash

    val parent: Block = Block(
      Fixtures.Blocks.ValidBlock.header.copy(
        number = BlockNumber(14_999_998),
        stateRoot = TrieRoot(parentState),
        difficulty = Difficulty(1_000_000),
        gasLimit = GasAmount(8_000_000),
        gasUsed = GasAmount.Zero,
        extraFields = HefEmpty
      ),
      BlockBody.empty
    )
    blockchainWriter.save(parent, Nil, ChainWeight.totalDifficultyOnly(1_000_000), saveAsBestBlock = true)

    /** The generator builds the pending block, which deploys [[Contract]]; nothing is imported. */
    val deploy: SignedTransaction = SignedTransaction.sign(
      LegacyTransaction(0, GasPrice(2_000_000_000L), GasAmount(100_000), None, 0, InitCode),
      senderKeyPair,
      Some(mordor.chainId.value)
    )
    private val generator = mining.blockGenerator
    val built: PendingBlockAndState =
      generator.generateBlock(parent, Seq(deploy), Address(0xa11ce), generator.emptyX, None)

    /** The node's pending block is the one built (B-624): the readers take it from the source, not the generator. */
    val pendingSource: PendingSource = FixedPendingSource(built)

    def userServiceOver(source: PendingSource): EthUserService =
      new EthUserService(
        blockchain,
        blockchainReader,
        mining,
        storagesInstance.storages.evmCodeStorage,
        this,
        pendingSource = source
      )
    // keyStore, sync controller and scheduler are never reached: every request names `from`
    def infoServiceOver(source: PendingSource): EthInfoService = new EthInfoService(
      blockchain,
      blockchainReader,
      mordor,
      mining,
      stxLedger,
      null,
      null,
      Capability.ETH68,
      Timeout(5.seconds),
      null,
      pendingSource = source
    )
    lazy val ethUserService: EthUserService = userServiceOver(pendingSource)
    lazy val ethInfoService: EthInfoService = infoServiceOver(pendingSource)

    def debugServiceOver(source: PendingSource): DebugTracingService =
      new DebugTracingService(
        blockchain,
        blockchainReader,
        mining,
        stxLedger,
        storagesInstance.storages.transactionMappingStorage,
        chainConfig = mordor,
        pendingSource = source
      )
    def traceServiceOver(source: PendingSource): TraceService =
      new TraceService(
        blockchain,
        blockchainReader,
        mining,
        stxLedger,
        storagesInstance.storages.transactionMappingStorage,
        chainConfig = mordor,
        pendingSource = source
      )
    def simulateServiceOver(source: PendingSource): EthSimulateService =
      new EthSimulateService(
        blockchain,
        blockchainReader,
        storagesInstance.storages.evmCodeStorage,
        mining.blockPreparator,
        mining,
        mordor,
        pendingSource = source
      )

    /** The pending world with `storage` for its state: the same root, rules and code, over another store. */
    def worldOver(storage: MptStorage): InMemoryWorldStateProxy =
      val pending = built.worldState
      InMemoryWorldStateProxy(
        pending.evmCodeStorage,
        storage,
        pending.getBlockByNumber,
        pending.accountStartNonce,
        pending.stateRootHash,
        pending.noEmptyAccountsCond,
        pending.ethCompatibleStorage
      ).withDeployedCode(pending.deployedCode)

  private val callArgs: TxArgs = TxArgs(from = Some(Sender), to = Some(Contract))

  /** A pending source that serves one block and records the worlds it is told to let go (B-659). */
  final private class RecordingSource(served: PendingBlockAndState) extends PendingSource:
    val discarded = new ConcurrentLinkedQueue[InMemoryWorldStateProxy]()
    def peek(): Option[PendingBlock] = Some(served.pendingBlock)
    def pending(): Option[PendingBlockAndState] = Some(served)
    def template: IO[Either[String, PendingBlockAndState]] = IO.pure(Right(served))
    override def discard(world: InMemoryWorldStateProxy): Unit =
      discarded.add(world)
      ()

  /** A state storage whose view has gone stale: every read says so, as a view the disk has moved away from does
    * (B-659).
    */
  final private class StaleStorage extends MptStorage:
    private def stale: StaleStateViewException =
      new StaleStateViewException(
        BlockRef(ByteString(new Array[Byte](32)), BigInt(1), ByteString(new Array[Byte](32))),
        1L,
        9L,
        "a view of the test"
      )
    override def get(@unused nodeId: Array[Byte]): MptNode = throw stale
    override def updateNodesInStorage(
        @unused newRoot: Option[MptNode],
        @unused toRemove: Seq[MptNode]
    ): Option[MptNode] = throw stale
    override def persist(): Unit = ()

  /** A storage that counts the tries written into it, and passes everything on (B-662). */
  final private class CountingStorage(protected val underlying: MptStorage, val updates: AtomicInteger)
      extends MptStorageDecorator:
    override protected def decorate(scoped: MptStorage): MptStorage = new CountingStorage(scoped, updates)
    override protected def update(
        newRoot: Option[MptNode],
        removals: MptStorageDecorator.Removals
    ): Option[MptNode] =
      updates.incrementAndGet()
      super.update(newRoot, removals)

  "A contract the pending block deploys" should "be in the pending block's world only: the code store does not have it" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    val pending = node.built
    pending.pendingBlock.block.body.transactionList shouldBe Seq(node.deploy)
    pending.worldState.deployedCode.get(kec256(Runtime)) shouldBe Some(Runtime)
    node.storagesInstance.storages.evmCodeStorage.get(kec256(Runtime)) shouldBe None
    node.ethUserService.getCode(GetCodeRequest(Contract, BlockParam.Pending)).unsafeRunSync() shouldBe
      Right(GetCodeResponse(Runtime))
  }

  it should "answer eth_call and eth_estimateGas on pending, and not on latest" taggedAs (UnitTest, RPCTest) in {
    val node = new Node
    node.ethInfoService.call(CallRequest(callArgs, BlockParam.Pending)).unsafeRunSync() shouldBe
      Right(CallResponse(FortyTwo))
    node.ethInfoService.estimateGas(CallRequest(callArgs, BlockParam.Pending)).unsafeRunSync() match
      case Right(EstimateGasResponse(gas)) => gas should be > BigInt(21_000)
      case other                           => fail(s"eth_estimateGas on pending: $other")
    // at the head the contract does not exist: a call to it returns nothing
    node.ethInfoService.call(CallRequest(callArgs, BlockParam.Latest)).unsafeRunSync() shouldBe
      Right(CallResponse(ByteString.empty))
  }
  // B-210: the account readers read "pending" over the stores by the pending header, where the build's nodes are not, and
  // answered the pending block, which is above the best block, with no account: a zero nonce and balance for every
  // address. geth answers from the pending state.
  "The pending block's accounts" should "be read from its world: the sender's nonce and balance after the deploy" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    def nonce(at: BlockParam) =
      node.ethUserService.getTransactionCount(GetTransactionCountRequest(Sender, at)).unsafeRunSync()
    def balance(address: Address, at: BlockParam) =
      node.ethUserService.getBalance(GetBalanceRequest(address, at)).unsafeRunSync().map(_.value)
    val start = mordor.accountStartNonce.toBigInt
    nonce(BlockParam.Latest) shouldBe Right(GetTransactionCountResponse(start))
    nonce(BlockParam.Pending) shouldBe Right(GetTransactionCountResponse(start + 1))
    balance(Sender, BlockParam.Latest) shouldBe Right(BigInt(10).pow(19))
    balance(Sender, BlockParam.Pending) match
      case Right(paid) => paid should ((be > BigInt(0)).and(be < BigInt(10).pow(19)))
      case other       => fail(s"eth_getBalance on pending: $other")
    // the contract the pending block deploys is an account there, with its code's hash
    val pendingWorld = node.built.worldState
    node.ethUserService
      .getStorageRoot(GetStorageRootRequest(Contract, BlockParam.Pending))
      .unsafeRunSync()
      .map(_.storageRoot) shouldBe Right(pendingWorld.getAccount(Contract).get.storageRoot.value)

    val proofs = new EthProofService(
      node.blockchain,
      node.blockchainReader,
      node.pendingSource,
      mordor.ethCompatibleStorage
    )
    val proved = proofs
      .getProof(ProofService.GetProofRequest(Sender, Nil, BlockParam.Pending))
      .unsafeRunSync()
      .map(_.proofAccount)
    proved.map(_.nonce.toBigInt) shouldBe Right(start + 1)
    proved.map(_.balance) shouldBe balance(Sender, BlockParam.Pending)
  }

  // B-458: eth_simulateV1 opened a scratch state by the pending header, where the build left no node, and answered
  // "State node doesn't exist" (-32000 NodeNotFound). It now starts from the pending world, as eth_call does.
  "eth_simulateV1 on pending" should "run on the pending block's state and code, and write nothing into its buffer" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    val service = new EthSimulateService(
      node.blockchain,
      node.blockchainReader,
      node.storagesInstance.storages.evmCodeStorage,
      node.mining.blockPreparator,
      node.mining,
      mordor,
      pendingSource = node.pendingSource
    )
    def simulate(at: BlockParam) =
      service
        .ethSimulate(EthSimulateRequest(Seq(BlockStateCall(calls = Some(Seq(callArgs)))), blockTag = at))
        .unsafeRunSync()
    val pending = node.built

    val onPending = simulate(BlockParam.Pending).fold(err => fail(s"eth_simulateV1 on pending: $err"), identity)
    val block = onPending.blocks.head
    block.header.number shouldBe pending.pendingBlock.block.header.number + 1
    block.header.parentHash shouldBe pending.pendingBlock.block.header.hash
    block.calls.map(c => (c.status, c.returnData)) shouldBe Seq((BigInt(1), FortyTwo))

    // the simulated block's state is the simulation's own: none of its nodes reached the build's shared buffer, which
    // still answers for the pending block
    a[MissingNodeException] should be thrownBy pending.worldState.stateStorage.get(block.header.stateRoot.value.toArray)
    node.ethInfoService.call(CallRequest(callArgs, BlockParam.Pending)).unsafeRunSync() shouldBe
      Right(CallResponse(FortyTwo))
    // a second simulation on pending answers the same
    simulate(BlockParam.Pending).map(_.blocks.head.header.stateRoot) shouldBe Right(block.header.stateRoot)

    // at the head the contract does not exist
    simulate(BlockParam.Latest).map(_.blocks.head.calls.map(_.returnData)) shouldBe Right(Seq(ByteString.empty))
  }

  // B-659: the pending block's world reads through the view its build was made on, which the disk moves away from. A
  // reader that finds it stale is answered as geth answers a node with no pending state, where it was answered "state
  // moved, ask again" after three tries on the same stale world, and the source is told to let the block go.
  "A pending block whose state went stale" should "be answered as pending state not available by every method that executes on it, and be let go" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    val stale = node.worldOver(new StaleStorage)
    val source = new RecordingSource(PendingBlockAndState(node.built.pendingBlock, stale))
    val info = node.infoServiceOver(source)
    val notAvailable = Left(ResolveBlock.PendingNotAvailable)

    info.call(CallRequest(callArgs, BlockParam.Pending)).unsafeRunSync() shouldBe notAvailable
    info.estimateGas(CallRequest(callArgs, BlockParam.Pending)).unsafeRunSync() shouldBe notAvailable
    info.createAccessList(CreateAccessListRequest(callArgs, BlockParam.Pending)).unsafeRunSync() shouldBe notAvailable
    // each told the source which world it found stale
    source.discarded.size shouldBe 3
    source.discarded.asScala.forall(_ eq stale) shouldBe true
  }

  it should "be answered so by the traces and the simulation that run on it, and be let go" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    val stale = node.worldOver(new StaleStorage)
    val source = new RecordingSource(PendingBlockAndState(node.built.pendingBlock, stale))
    val notAvailable = Left(ResolveBlock.PendingNotAvailable)
    val debug = node.debugServiceOver(source)
    val trace = node.traceServiceOver(source)

    debug
      .traceCall(DebugTracingService.TraceCallRequest(callArgs, BlockParam.Pending))
      .unsafeRunSync() shouldBe notAvailable
    debug
      .traceCallMany(
        DebugTracingService.TraceCallManyRequest(Seq((callArgs, DebugTracingService.TraceConfig())), BlockParam.Pending)
      )
      .unsafeRunSync() shouldBe notAvailable
    trace
      .traceCall(TraceService.TraceCallRequest(callArgs, TraceService.TraceOptions(), BlockParam.Pending))
      .unsafeRunSync() shouldBe notAvailable
    trace
      .traceCallMany(
        TraceService.TraceCallManyRequest(Seq((callArgs, TraceService.TraceOptions())), BlockParam.Pending)
      )
      .unsafeRunSync() shouldBe notAvailable
    node
      .simulateServiceOver(source)
      .ethSimulate(EthSimulateRequest(Seq(BlockStateCall(calls = Some(Seq(callArgs)))), blockTag = BlockParam.Pending))
      .unsafeRunSync() shouldBe notAvailable
    source.discarded.size shouldBe 5
    source.discarded.asScala.forall(_ eq stale) shouldBe true
  }

  it should "be answered so by the readers of its accounts, storage and code, and be let go" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    val stale = node.worldOver(new StaleStorage)
    val source = new RecordingSource(PendingBlockAndState(node.built.pendingBlock, stale))
    val user = node.userServiceOver(source)
    val notAvailable = Left(ResolveBlock.PendingNotAvailable)

    user.getBalance(GetBalanceRequest(Sender, BlockParam.Pending)).unsafeRunSync() shouldBe notAvailable
    user.getTransactionCount(GetTransactionCountRequest(Sender, BlockParam.Pending)).unsafeRunSync() shouldBe
      notAvailable
    user
      .getStorageAt(GetStorageAtRequest(Contract, BigInt(0), BlockParam.Pending))
      .unsafeRunSync() shouldBe notAvailable
    user.getCode(GetCodeRequest(Contract, BlockParam.Pending)).unsafeRunSync() shouldBe notAvailable
    source.discarded.size shouldBe 4
    source.discarded.asScala.forall(_ eq stale) shouldBe true
  }

  it should "leave a stale view of any other block to whoever retries it, and tell no one" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    val stale = node.worldOver(new StaleStorage)
    val source = new RecordingSource(PendingBlockAndState(node.built.pendingBlock, stale))
    // the head's state is read through the stores, and no stale pending world is asked: it answers, and tells no one
    node.userServiceOver(source).getBalance(GetBalanceRequest(Sender, BlockParam.Latest)).unsafeRunSync() shouldBe
      Right(GetBalanceResponse(BigInt(10).pow(19)))
    source.discarded.size shouldBe 0

    // a stale view met while reading a block that is not the pending one is thrown, for the retry of `StateRead`
    val stored = ResolvedHeader(node.built.pendingBlock.block.header, pendingState = None)
    a[StaleStateViewException] should be thrownBy
      StateRead.guardingPending[Unit](source, stored) {
        new StaleStorage().get(Array.emptyByteArray)
        Right(())
      }
    source.discarded.size shouldBe 0
  }

  // B-662: a call persists the worlds it makes into the storage of the world it runs on, and the pending block's world is
  // the node's, read by everyone: each call ran on that one world, and wrote into its storage (on the hash layout the
  // build's buffer, which is shared and not thread-safe)
  "A call on the pending block" should "write nothing into the pending world's storage, and answer as before" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val node = new Node
    val updates = new AtomicInteger(0)
    val counted = node.worldOver(new CountingStorage(node.built.worldState.stateStorage, updates))
    val source = new RecordingSource(PendingBlockAndState(node.built.pendingBlock, counted))
    val info = node.infoServiceOver(source)

    info.call(CallRequest(callArgs, BlockParam.Pending)).unsafeRunSync() shouldBe Right(CallResponse(FortyTwo))
    info.estimateGas(CallRequest(callArgs, BlockParam.Pending)).unsafeRunSync() match
      case Right(EstimateGasResponse(gas)) => gas should be > BigInt(21_000)
      case other                           => fail(s"eth_estimateGas on pending: $other")
    info.createAccessList(CreateAccessListRequest(callArgs, BlockParam.Pending)).unsafeRunSync().isRight shouldBe true
    // a transfer too: it changes accounts, and the call persists them
    val transfer = TxArgs(from = Some(Sender), to = Some(Address(0xbeef)), value = Some(BigInt(1)))
    info.call(CallRequest(transfer, BlockParam.Pending)).unsafeRunSync() shouldBe Right(CallResponse(ByteString.empty))
    updates.get shouldBe 0

    // the counter sees a write: what a call did before, persisting into the world it ran on
    InMemoryWorldStateProxy.persistState(
      counted.saveAccount(Address(0xbeef), Account(nonce = mordor.accountStartNonce, balance = UInt256(1)))
    )
    updates.get should be > 0
  }
// scalastyle:on magic.number
