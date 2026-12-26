package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.blockchain.data.GenesisAccount
import com.chipprbots.ethereum.blockchain.data.GenesisData
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.crypto.*
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.ChangesetStorage
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit
import com.chipprbots.ethereum.db.storage.pathstate.undoOf
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.Block.*
import com.chipprbots.ethereum.jsonrpc.TestService.*
import com.chipprbots.ethereum.ledger.BlockQueue
import com.chipprbots.ethereum.ledger.VMImpl
import com.chipprbots.ethereum.mpt.PositionTestKit.RawTrieWalk
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.testmode.SealEngineType
import com.chipprbots.ethereum.testmode.TestModeComponentsProvider
import com.chipprbots.ethereum.testmode.TestModeNode
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.ClearPendingTransactions
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.GetPendingTransactionsReq
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.PendingTransaction
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.PendingTransactionsResponse
import com.chipprbots.ethereum.utils.*

/** Spec 018 Track C, C3c (T108, T116): test mode (retesteth's `test_*` methods) on the unified state layout, in its
  * linear subset.
  *
  * Two test-mode nodes, one on the unified layout and a reference that keeps the state of every block, are given the
  * same calls. A chain is set, blocks are mined from the same transactions, and what the unified layout holds is held
  * to the reference: the same block at each height (its state root is in its hash), rows that are exactly the head's
  * state, nothing kept by its hash, and the same answers from the two methods that read a state. The blocks cross what
  * a store of rows has to get right: a contract created with storage, a slot first written by a later transaction of a
  * block, a storage trie that loses a leaf, a contract created onto an account that has storage and no code, a contract
  * destroyed and paid again in one block.
  *
  * What the unified layout cannot do before its overlay is held too, as a refusal that leaves the datadir as it was: a
  * branch that outweighs the head, and a rewind to a block between the genesis and the head. And what it does in place
  * of an overwrite: a second chain, or the first again, is set on a datadir that holds nothing of the chain before it.
  */
class TestServiceOnPositionsSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with org.scalamock.scalatest.MockFactory:

  private type Disk = (Map[ByteString, ByteString], Map[ByteString, ByteString])

  private val keyPair: AsymmetricCipherKeyPair =
    keyPairFromPrvKey(BigInt(1, Hex.decode("f3202185c84325302d43887e90a2e23e7bc058d0450bb58ef2f7585765d7d48b")))
  private val sender: Address = Address(keyPair)
  private val chain = BigInt(0x3d)

  private def signed(tx: LegacyTransaction): SignedTransaction = SignedTransaction.sign(tx, keyPair, Some(chain))
  private def transfer(nonce: Int, to: Address, value: Int): SignedTransaction =
    signed(LegacyTransaction(nonce, GasPrice(1), GasAmount(21000), to, value, ByteString.empty))
  private def call(nonce: Int, to: Address, data: ByteString): SignedTransaction =
    signed(LegacyTransaction(nonce, GasPrice(1), GasAmount(100000), to, 0, data))
  private def create(nonce: Int): SignedTransaction =
    signed(LegacyTransaction(nonce, GasPrice(1), GasAmount(300000), None, 0, init))
  private def word(value: Int): ByteString = UInt256(value).bytes

  // A contract that is created with three slots. Called with no data it clears slot 0; called with data it destroys
  // itself and pays its caller.
  //   runtime: CALLDATASIZE PUSH1 0a JUMPI | PUSH1 00 PUSH1 00 SSTORE STOP | JUMPDEST CALLER SELFDESTRUCT
  private val runtime = Hex.decode("36600a57600060005500" + "5b33ff")
  //   init: SSTORE(0, 0x11) SSTORE(1, 0x22) SSTORE(2, 0x33); CODECOPY(0, 0x1b, 0x0d); RETURN(0, 0x0d)
  private val init = ByteString(
    Hex.decode("601160005560226001556033600255" + "600d601b600039" + "600d6000f3") ++ runtime
  )
  private val contract: Address = CallErrors.createAddress(sender, 1)
  private val contractOwner: ByteString = ByteString(kec256(contract.bytes.toArray))

  // A contract of the genesis that stores the second word of its call data at the first:
  //   PUSH1 20 CALLDATALOAD PUSH1 00 CALLDATALOAD SSTORE STOP
  private val keeper: Address = Address(0xa1)
  private val keeperCode = ByteString(Hex.decode("6020356000355500"))

  // An account of the genesis with storage and no code, at the address the sender's transaction 4 creates a contract
  private val squatted: Address = CallErrors.createAddress(sender, 4)
  private val squattedOwner: ByteString = ByteString(kec256(squatted.bytes.toArray))

  private val funded = GenesisAccount(None, UInt256(BigInt(10).pow(18)), None, None, None)
  private val chainA: Map[ByteString, GenesisAccount] = Map(
    sender.bytes -> funded,
    keeper.bytes -> GenesisAccount(None, UInt256.Zero, Some(keeperCode), None, Some(Map(UInt256(1) -> UInt256(7)))),
    squatted.bytes -> GenesisAccount(None, UInt256.One, None, None, Some(Map(UInt256(5) -> UInt256(9))))
  )
  private val chainB: Map[ByteString, GenesisAccount] = Map(
    sender.bytes -> funded,
    Address(0xb2).bytes ->
      GenesisAccount(None, UInt256(3), Some(keeperCode), None, Some(Map(UInt256(2) -> UInt256(3))))
  )

  private def chainParams(accounts: Map[ByteString, GenesisAccount]): ChainParams = ChainParams(
    genesis = GenesisParams(
      author = Address(0xc0ffee).bytes,
      difficulty = "0x20000",
      extraData = ByteString.empty,
      gasLimit = 8000000,
      parentHash = ByteString(new Array[Byte](32)),
      timestamp = ByteString(0.toByte),
      nonce = ByteString(new Array[Byte](8)),
      mixHash = ByteString(new Array[Byte](32))
    ),
    blockchainParams = BlockchainParams(
      EIP150ForkBlock = Some(0),
      EIP158ForkBlock = Some(0),
      accountStartNonce = 0,
      allowFutureBlocks = true,
      blockReward = 0,
      byzantiumForkBlock = Some(0),
      homesteadForkBlock = Some(0),
      maximumExtraDataSize = 32,
      constantinopleForkBlock = Some(0),
      istanbulForkBlock = Some(0),
      berlinForkBlock = None
    ),
    sealEngine = SealEngineType.NoProof,
    accounts = accounts
  )

  /** A test-mode node in memory, on the unified layout or, without `guard`, the reference: its storages, its position
    * store when it has one, the services of test mode over them, and a pending-transactions manager that hands out what
    * a test gave it.
    */
  final private class Rig(
      guard: Boolean,
      val source: EphemDataSource = EphemDataSource(),
      inTestMode: Boolean = true,
      // how many executed blocks are kept beside the disk when no branch pins them: the configured count when none
      forwardLayers: Option[Int] = None,
      // how many bytes of executed blocks a branch may keep pinned: the configured count when none
      pinnedCap: Option[Long] = None
  ) extends EphemBlockchainTestSetup:

    // on the unified layout, or the reference, which keeps the state of every block by its root
    override protected def everyStateReadable: Boolean = !guard

    implicit override lazy val blockchainConfig: BlockchainConfig = BlockchainConfig(
      forkBlockNumbers = ForkBlockNumbers.Empty,
      chainId = ChainId(0x3d),
      networkId = 1,
      customGenesisFileOpt = None,
      customGenesisJsonOpt = None,
      // an era of two blocks: block 3 is the first of era 1
      monetaryPolicyConfig =
        MonetaryPolicyConfig(2, 0.2, 5000000000000000000L, 3000000000000000000L, 2000000000000000000L),
      maxCodeSize = None,
      accountStartNonce = UInt256.Zero,
      daoForkConfig = None,
      bootstrapNodes = Set(),
      ethCompatibleStorage = true
    )
    private trait Shared extends EphemDataSourceComponent:
      override val dataSource: EphemDataSource = source
    override lazy val storagesInstance
        : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
      new Shared with LocalPruningConfigBuilder with Storages.DefaultStorages with TestInstanceConfigProvider:
        override protected def statePathLive: Boolean = guard
        override protected def stateConfig: com.chipprbots.ethereum.db.storage.pathstate.StateConfig =
          val config =
            com.chipprbots.ethereum.db.storage.pathstate.StateConfig(com.chipprbots.ethereum.utils.Config.config)
          val layered =
            forwardLayers.fold(config)(layers => config.copy(overlay = config.overlay.copy(maxForwardLayers = layers)))
          pinnedCap.fold(layered)(bytes => layered.copy(overlay = layered.overlay.copy(pinnedMaxBytes = bytes)))
        // what a node in test mode is built with (`NodeBuilder`)
        override protected def stateMayBeDestroyed: Boolean = inTestMode

    private val initialConfig = blockchainConfig
    val node: TestModeNode = new TestModeNode:
      override val currentBlockchainConfig: AtomicReference[BlockchainConfig] = new AtomicReference(initialConfig)
      implicit override def blockchainConfig: BlockchainConfig = currentBlockchainConfig.get()
      override val currentSealEngine: AtomicReference[SealEngineType] = new AtomicReference(SealEngineType.NoReward)
      override def sealEngine: SealEngineType = currentSealEngine.get()
      override val blockQueue: BlockQueue = BlockQueue(blockchainReader, syncConfig)
      // asked for on the unified layout only: the reference's genesis is set without it
      override lazy val genesisDataLoader: GenesisDataLoader =
        GenesisDataLoader.over(blockchainReader, blockchainWriter, storagesInstance.storages)
      override def pathStateStorage: Option[PathStateStorage] = storagesInstance.storages.pathStateStorage

    /** What the next block is mined from. The manager is told to forget it after each block, by a message that may
      * arrive after a test has set the next: so the stub counts the order and keeps what it was given.
      */
    val pending = new AtomicReference[Seq[SignedTransaction]](Nil)

    /** What is done each time a block that is built asks for the pending transactions: while it is built. */
    val whenAsked = new AtomicReference[() => Unit](() => ())

    /** How long a block that is mined waits for the head to be settled: the service's own when none. */
    val settleWait = new AtomicReference[Option[FiniteDuration]](None)
    private val orders = new AtomicInteger(0)

    /** The node's one record of the head the pool was last reset to (B-498), and the resets the manager was told. */
    val txPoolHead: com.chipprbots.ethereum.transactions.TxPoolHead =
      new com.chipprbots.ethereum.transactions.TxPoolHead
    val resetsTold = new java.util.concurrent.ConcurrentLinkedQueue[PendingTransactionsManager.HeadReset]()
    private val asked = testKit.createTestProbe[PendingTransactionsResponse]()

    /** How many times the manager was told to forget its transactions. The orders are messages: one more is sent and
      * answered first, so that every order sent before this was asked has been counted.
      */
    def cleared: Int =
      manager ! GetPendingTransactionsReq(asked.ref)
      asked.receiveMessage()
      orders.get()
    private val manager: ActorRef[PendingTransactionsManager.Command] = testKit.spawn(
      Behaviors.receiveMessage[PendingTransactionsManager.Command] {
        case GetPendingTransactionsReq(replyTo) =>
          whenAsked.get()()
          replyTo ! PendingTransactionsResponse(
            pending.get().map(tx => PendingTransaction(SignedTransactionWithSender(tx, sender), 0L))
          )
          Behaviors.same
        case ClearPendingTransactions =>
          orders.incrementAndGet()
          Behaviors.same
        case reset: PendingTransactionsManager.HeadReset =>
          resetsTold.add(reset)
          Behaviors.same
        case _ => Behaviors.same
      }
    )

    private val provider = new TestModeComponentsProvider(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      IORuntime.global,
      MiningConfigs.miningConfig,
      new VMImpl,
      node
    )
    def newService(): TestService = new TestService(
      blockchain,
      blockchainReader,
      blockchainWriter,
      manager,
      MiningConfigs.miningConfig,
      provider,
      storagesInstance.storages.transactionMappingStorage,
      node,
      system.scheduler,
      txPoolHead = txPoolHead
    )(using IORuntime.global):
      override protected def headSettleWait: FiniteDuration = settleWait.get().getOrElse(super.headSettleWait)
      override protected def setGenesis(genesisData: GenesisData): Either[JsonRpcError, Unit] =
        if guard then super.setGenesis(genesisData)
        else
          loadGenesisWith(_.loadGenesisData(genesisData)(using node.blockchainConfig).get)
          Right(())
    val service: TestService = newService()

    def run[A](response: ServiceResponse[A]): Either[JsonRpcError, A] = response.unsafeRunSync()(using IORuntime.global)

    def setChain(accounts: Map[ByteString, GenesisAccount]): Either[JsonRpcError, SetChainParamsResponse] =
      val set = run(service.setChainParams(SetChainParamsRequest(chainParams(accounts))))
      run(service.modifyTimestamp(ModifyTimestampRequest(1000))) shouldBe Right(ModifyTimestampResponse())
      set
    def mine(transactions: Seq[SignedTransaction], blocks: Int = 1): Either[JsonRpcError, MineBlocksResponse] =
      pending.set(transactions)
      run(service.mineBlocks(MineBlocksRequest(blocks)))
    def importRaw(block: Block): Either[JsonRpcError, ImportRawBlockResponse] =
      run(service.importRawBlock(ImportRawBlockRequest("0x" + Hex.toHexString(block.toBytes))))
    def rewind(to: Long): Either[JsonRpcError, RewindToBlockResponse] =
      run(service.rewindToBlock(RewindToBlockRequest(to)))

    def head: Block = blockchainReader.getBestBlock.get
    def pathState: PathStateStorage = storagesInstance.storages.pathStateStorage.get
    def anchor: Option[BlockRef] = pathState.anchor
    def refOf(header: BlockHeader): BlockRef = BlockRef(header.hash.value, header.number.value, header.stateRoot.value)
    def rows: Disk = PathStateTestKit.allRows(new PathNodeStorage(source))
    def storageRowsOf(owner: ByteString): Int = rows._2.keys.count(_.startsWith(owner))
    def everything: Map[ByteString, ByteString] =
      source.storage.map((key, value) => ByteString(key.array()) -> ByteString(value))

    /** The changeset record of `block` taken away, as a datadir that lost it would be: what a move back along it is
      * refused for. What was there is returned, to be put back with [[putRecordBack]].
      */
    def loseRecordOf(block: Block): Array[Byte] =
      val key = ChangesetStorage.undoKey(block.header.number.value, block.header.hash.value)
      val kept = source.getOptimized(Namespaces.StateChangesetNamespace, key).get
      source.update(Seq(DataSourceUpdateOptimized(Namespaces.StateChangesetNamespace, Seq(key), Nil)))
      kept
    def putRecordBack(block: Block, record: Array[Byte]): Unit =
      val key = ChangesetStorage.undoKey(block.header.number.value, block.header.hash.value)
      source.update(Seq(DataSourceUpdateOptimized(Namespaces.StateChangesetNamespace, Nil, Seq(key -> record))))

    /** The datadir but for contract code, which is kept by its hash and is never taken away. */
    def allButCode: Map[ByteString, ByteString] =
      everything.filter((key, _) => key.head != Namespaces.CodeNamespace.head)

    def storageAt(address: Address, block: BigInt, maxResults: Int = 100): Either[JsonRpcError, StorageRangeResponse] =
      run(
        service.storageRangeAt(StorageRangeRequest(StorageRangeParams(Left(block), 0, address.bytes, 0, maxResults)))
      )
    def storageAt(address: Address): StorageRangeResponse = storageAt(address, head.header.number.value).toOption.get
    def accountsAt(block: BigInt, maxResults: Int = 100): Either[JsonRpcError, AccountsInRangeResponse] =
      run(
        service.getAccountsInRange(
          AccountsInRangeRequest(
            AccountsInRangeRequestParams(Left(block), 0, ByteString(new Array[Byte](32)), maxResults)
          )
        )
      )
    def accountsAtHead: AccountsInRangeResponse = accountsAt(head.header.number.value).toOption.get

  /** A datadir whose writes fail when told to: `syncedWritesBeforeFailure` more synced writes are taken, the next one
    * throws, and the count is then off (-1); and the next write that is not synced throws while `failingUnsynced`. An
    * in-memory source and not a wrapper of one: the storages ask a source whether it is the in-memory one, to know the
    * shape of its keys.
    */
  final private class Faulty extends EphemDataSource(Map.empty):
    import com.chipprbots.ethereum.db.dataSource.DataUpdate
    @volatile var syncedWritesBeforeFailure: Int = -1
    @volatile var failingUnsynced = false
    override def update(dataSourceUpdates: Seq[DataUpdate]): Unit =
      if failingUnsynced then throw new java.io.IOException("the disk is full")
      super.update(dataSourceUpdates)
    override def updateSync(dataSourceUpdates: Seq[DataUpdate]): Unit =
      val left = syncedWritesBeforeFailure
      if left >= 0 then syncedWritesBeforeFailure = left - 1
      if left == 0 then throw new java.io.IOException("the disk is full")
      super.update(dataSourceUpdates)

  /** The state of `header` as `reference` holds it, position by position. */
  private def stateOf(reference: Rig, header: BlockHeader): Disk =
    val nodes = reference.scratchNodes
    val positions = RawTrieWalk.statePositions(
      header.stateRoot.value.toArray,
      hash => nodes.get(ByteString(hash)).getOrElse(throw new IllegalStateException("the reference lacks a node"))
    )
    (
      positions.getOrElse(None, Map.empty),
      positions.collect { case (Some(owner), trie) => trie.map((hp, node) => (owner ++ hp) -> node) }.flatten.toMap
    )

  /** The two nodes, on the same chain. */
  private class Pair(accounts: Map[ByteString, GenesisAccount]):
    val onHashes = new Rig(guard = false)
    val onPositions = new Rig(guard = true)
    Seq(onHashes, onPositions).foreach(_.setChain(accounts) shouldBe Right(SetChainParamsResponse()))
    held()

    /** The unified layout holds the head the reference has, with its state as rows and no node by its hash. */
    def held(): Unit =
      val head = onPositions.head.header
      withClue(s"block ${head.number}: ") {
        head.hash shouldBe onHashes.head.header.hash
        onPositions.anchor shouldBe Some(onPositions.refOf(head))
        onPositions.rows shouldBe stateOf(onHashes, head)
        PathStateTestKit.hashStoreRows(onPositions.source) shouldBe empty
      }

    def step(transactions: Seq[SignedTransaction], blocks: Int = 1): Block =
      val from = onPositions.head.header.number.value
      Seq(onHashes, onPositions).foreach(_.mine(transactions, blocks) shouldBe Right(MineBlocksResponse()))
      onHashes.head.header.number.value shouldBe from + blocks
      onPositions.head.header.number.value shouldBe from + blocks
      onPositions.head.body.transactionList should have size (if blocks == 1 then transactions.size else 0)
      held()
      onPositions.head

    /** Both nodes give the same storage of `address` at the head; it is returned. */
    def storageAt(address: Address): StorageRangeResponse =
      val onUnified = onPositions.storageAt(address)
      onUnified shouldBe onHashes.storageAt(address)
      onUnified

  private def keysOf(storage: StorageRangeResponse): Set[String] = storage.storage.values.map(_.key).toSet
  private def slot(key: Int): String = UInt256(key).toHexString

  "Test mode on the unified layout" should "mine the chain the reference mines, and hold each head as its rows" taggedAs
    (UnitTest, ConsensusTest) in {
      val pair = new Pair(chainA)
      import pair.*
      onPositions.storageRowsOf(squattedOwner) should be > 0

      // block 1: a transfer, then the contract and a call that writes a slot the keeper never had. The last two are
      // not the first transaction of their block: what they write is known to the storage range all the same.
      step(Seq(transfer(0, Address(42), 9000), create(1), call(2, keeper, word(0xaa) ++ word(0xbb))))
      onPositions.storageRowsOf(contractOwner) should be > 0
      val threeSlots = onPositions.storageRowsOf(contractOwner)
      keysOf(storageAt(keeper)) shouldBe Set(slot(1), slot(0xaa))
      keysOf(storageAt(contract)) shouldBe Set(slot(0), slot(1), slot(2))

      // block 2: slot 0 is cleared, so the contract's storage trie loses a leaf; and a contract is created onto the
      // account that has storage and no code, which takes the storage that was there away
      step(Seq(call(3, contract, ByteString.empty), create(4)))
      onPositions.storageRowsOf(contractOwner) should ((be > 0).and(be <= threeSlots))
      keysOf(storageAt(contract)) shouldBe Set(slot(1), slot(2))
      val created = onPositions.blockchainReader.accountAt(onPositions.head.header, squatted).get
      created.codeHash.value shouldBe ByteString(kec256(runtime))
      keysOf(storageAt(squatted)) shouldBe Set(slot(0), slot(1), slot(2))

      // block 3, the first of era 1: the contract destroys itself, and its address is paid again in the same block.
      // The account is there, with no storage: none of the old trie's rows may be left under it.
      val third = step(Seq(call(5, contract, ByteString(1)), transfer(6, contract, 1)))
      third.header.number.value shouldBe 3
      onPositions.storageRowsOf(contractOwner) shouldBe 0
      onPositions.blockchainReader.accountAt(third.header, contract).map(_.balance) shouldBe Some(UInt256.One)
      storageAt(contract).storage shouldBe empty

      // two blocks in one call, with no transaction: each is the head before the next is made
      step(Nil, blocks = 2).header.number.value shouldBe 5

      val accounts = onPositions.accountsAtHead
      accounts shouldBe onHashes.accountsAtHead
      accounts.addressMap.values.toSet should contain.allOf(sender.bytes, keeper.bytes, squatted.bytes)

      // The state of a block below the head: the reference holds it, and answers; the unified layout reads it from
      // the changeset records, and answers the same (B-220), at every height
      onHashes.storageAt(contract, 2).map(keysOf) shouldBe Right(Set(slot(1), slot(2)))
      onHashes.accountsAt(2).map(_.addressMap.values.toSet.contains(contract.bytes)) shouldBe Right(false)
      (0 to 4).foreach { height =>
        withClue(s"block $height: ") {
          Seq(contract, keeper, squatted).foreach { address =>
            onPositions.storageAt(address, height) shouldBe onHashes.storageAt(address, height)
          }
          onPositions.accountsAt(height) shouldBe onHashes.accountsAt(height)
        }
      }
      // a block neither has is no error on either
      Seq(onHashes, onPositions).foreach(
        _.storageAt(contract, 99) shouldBe Right(StorageRangeResponse(false, Map.empty, None))
      )
    }

  it should "cap maxResults of debug_accountRange and debug_storageRangeAt, whatever the caller asks (B-958)" taggedAs
    UnitTest in {
      val pair = new Pair(chainA)
      import pair.*
      step(Seq(transfer(0, Address(42), 9000), create(1), call(2, keeper, word(0xaa) ++ word(0xbb))))
      Seq(onHashes, onPositions).foreach { node =>
        val number = node.head.header.number.value
        val accounts = node.accountsAt(number)
        val storage = node.storageAt(contract, number)
        keysOf(storage.toOption.get) shouldBe Set(slot(0), slot(1), slot(2))
        // Int.MaxValue + 1 once wrapped to a negative take, and the answer was empty
        node.accountsAt(number, Int.MaxValue) shouldBe accounts
        node.storageAt(contract, number, Int.MaxValue) shouldBe storage
        // as geth: 0 or less is the most one call returns for accounts, and no entry for storage
        node.accountsAt(number, 0) shouldBe accounts
        node.accountsAt(number, -1) shouldBe accounts
        val none = node.storageAt(contract, number, 0).toOption.get
        none.storage shouldBe empty
        none.nextKey should not be empty
        // a page of one has the next key
        val one = node.storageAt(contract, number, 1).toOption.get
        one.storage should have size 1
        one.nextKey should not be empty
      }
      TestService.MaxRangeResults shouldBe 256
      TestJsonMethodsImplicits.asCount(BigInt(2).pow(32) + 5) shouldBe Int.MaxValue
      TestJsonMethodsImplicits.asCount(BigInt(7)) shouldBe 7
    }

  it should "set a second chain on a datadir that holds nothing of the first" taggedAs UnitTest in {
    val pair = new Pair(chainA)
    import pair.*
    step(Seq(transfer(0, Address(42), 9000), create(1), call(2, keeper, word(0xaa) ++ word(0xbb))))
    step(Seq(call(3, contract, ByteString.empty)))
    val firstGenesis = onPositions.blockchainReader.genesisHeader.hash
    val cleared = onPositions.cleared

    Seq(onHashes, onPositions).foreach(_.setChain(chainB) shouldBe Right(SetChainParamsResponse()))
    onPositions.head.header.number.value shouldBe 0
    onPositions.head.header.hash should not be firstGenesis
    held()

    // the datadir is the one a node that was only ever given the second chain has: no row, no changeset record, no
    // block, receipt, weight or number of the first
    val fresh = new Rig(guard = true)
    fresh.setChain(chainB) shouldBe Right(SetChainParamsResponse())
    onPositions.allButCode shouldBe fresh.allButCode
    onPositions.pathState.clock.atRest should not be empty
    onPositions.cleared shouldBe cleared

    // and the chain goes on from it, as the reference does
    step(Seq(transfer(0, Address(42), 1), call(1, Address(0xb2), word(4) ++ word(5))))
    keysOf(storageAt(Address(0xb2))) shouldBe Set(slot(2), slot(4))
  }

  it should "refuse a chain whose genesis it cannot commit, with the datadir as it was" taggedAs UnitTest in {
    val rig = new Rig(guard = true)
    rig.setChain(chainA) shouldBe Right(SetChainParamsResponse())
    rig.mine(Seq(transfer(0, Address(42), 9000))) shouldBe Right(MineBlocksResponse())
    val before = rig.everything
    val head = rig.head.header.hash

    // one account, written two ways: the whole address, and the address without the zeros it begins with
    val twice = chainA + (ByteString(0xa1.toByte) -> funded)
    val refused = rig.run(rig.service.setChainParams(SetChainParamsRequest(chainParams(twice))))
    refused.left.map(_.message).left.getOrElse("") should include("more than once")
    rig.everything shouldBe before
    rig.head.header.hash shouldBe head
    rig.anchor shouldBe Some(rig.refOf(rig.head.header))

    // nothing of the service changed either: the chain goes on under the rules it was set with, and a rewind to the
    // genesis sets the chain that was set
    rig.mine(Seq(transfer(1, Address(43), 1))) shouldBe Right(MineBlocksResponse())
    rig.head.header.number.value shouldBe 2
    rig.rewind(0) shouldBe Right(RewindToBlockResponse())
    val fresh = new Rig(guard = true)
    fresh.setChain(chainA) shouldBe Right(SetChainParamsResponse())
    rig.allButCode shouldBe fresh.allButCode
  }

  it should "refuse a chain when it would not destroy the state there is, before a block is taken away" taggedAs
    UnitTest in {
      val first = new Rig(guard = true)
      first.setChain(chainA) shouldBe Right(SetChainParamsResponse())
      first.mine(Seq(transfer(0, Address(42), 9000))) shouldBe Right(MineBlocksResponse())

      // the same datadir under a store that was not built for test mode
      val rig = new Rig(guard = true, first.source, inTestMode = false)
      val before = rig.everything
      val refused = rig.run(rig.service.setChainParams(SetChainParamsRequest(chainParams(chainB))))
      refused.left.map(_.message).left.getOrElse("") should include("only in test mode")
      rig.everything shouldBe before
      rig.head.header.hash shouldBe first.head.header.hash
      rig.anchor shouldBe Some(rig.refOf(rig.head.header))
    }

  it should "answer a write that fails with an error, and take the chain when it is set again" taggedAs
    UnitTest in {
      val fresh = new Rig(guard = true)
      fresh.setChain(chainB) shouldBe Right(SetChainParamsResponse())

      // The state of the chain before is destroyed in one synced write, and the genesis is committed in the next.
      // Either may fail: the answer is an error of the method, and the chain is set by asking again.
      Seq(0, 1).foreach { syncedWrites =>
        withClue(s"the synced write after $syncedWrites: ") {
          val faulty = new Faulty
          val rig = new Rig(guard = true, faulty)
          rig.setChain(chainA) shouldBe Right(SetChainParamsResponse())
          rig.mine(Seq(transfer(0, Address(42), 9000))) shouldBe Right(MineBlocksResponse())
          val held = rig.anchor

          faulty.syncedWritesBeforeFailure = syncedWrites
          val failed = rig.run(rig.service.setChainParams(SetChainParamsRequest(chainParams(chainB))))
          failed.left.map(_.message).left.getOrElse("") should include(TestService.ChainNotSet)
          failed.left.map(_.message).left.getOrElse("") should include("the disk is full")
          faulty.syncedWritesBeforeFailure shouldBe -1
          // the blocks of the first are gone; its state is there when its destruction failed, and gone when the
          // genesis commit did; nothing of the second is there
          rig.blockchainReader.getBestBlock shouldBe None
          if syncedWrites == 0 then rig.anchor shouldBe held
          else
            rig.anchor shouldBe None
            rig.rows shouldBe (Map.empty, Map.empty)
          // no chain is set: a rewind to the genesis has none to set, and takes nothing away
          val after = rig.everything
          rig.rewind(0) shouldBe Right(RewindToBlockResponse())
          rig.everything shouldBe after

          rig.setChain(chainB) shouldBe Right(SetChainParamsResponse())
          rig.allButCode shouldBe fresh.allButCode
        }
      }

      // The first write of all, the removal of the head: the chain before is whole on disk, and it is no longer the
      // chain this service was given, whose rules it has dropped. So there is none to rewind to, and it says so.
      val faulty = new Faulty
      val rig = new Rig(guard = true, faulty)
      rig.setChain(chainA) shouldBe Right(SetChainParamsResponse())
      rig.mine(Seq(transfer(0, Address(42), 9000))) shouldBe Right(MineBlocksResponse())
      val before = rig.everything
      faulty.failingUnsynced = true
      val failed = rig.run(rig.service.setChainParams(SetChainParamsRequest(chainParams(chainB))))
      faulty.failingUnsynced = false
      failed.left.map(_.message).left.getOrElse("") should include(TestService.ChainNotSet)
      rig.everything shouldBe before
      rig.rewind(0).left.map(_.message).left.getOrElse("") should include("test_setChainParams")
      rig.everything shouldBe before
      rig.setChain(chainB) shouldBe Right(SetChainParamsResponse())
      rig.allButCode shouldBe fresh.allButCode
    }

  it should "say so when a block it mined was not made the head, or its head's state is not the one held" taggedAs
    UnitTest in {
      // the block the node is about to mine, already in its queue: import calls it a duplicate and imports nothing
      val twin = new Rig(guard = true)
      twin.setChain(chainA) shouldBe Right(SetChainParamsResponse())
      twin.mine(Seq(transfer(0, Address(42), 9000))) shouldBe Right(MineBlocksResponse())

      val queued = new Rig(guard = true)
      queued.setChain(chainA) shouldBe Right(SetChainParamsResponse())
      queued.node.blockQueue.enqueueBlock(twin.head, 0) should not be empty
      val unmined = queued.everything
      val refusal = queued.mine(Seq(transfer(0, Address(42), 9000)))
      refusal.left.map(_.message).left.getOrElse("") should include("was not imported as the head")
      queued.head.header.number.value shouldBe 0
      queued.everything shouldBe unmined

      // a head whose state is not the one the disk holds
      val rig = new Rig(guard = true)
      rig.setChain(chainA) shouldBe Right(SetChainParamsResponse())
      rig.mine(Seq(transfer(0, Address(42), 9000))) shouldBe Right(MineBlocksResponse())
      // a block can no longer be taken away on this layout: that moves the best block without the state
      an[IllegalStateException] should be thrownBy rig.blockchain.removeBlock(rig.head.header.hash)
      rig.head.header.number.value shouldBe 1
      // a writer that moves the best block alone all the same (a defect the guards of the head's writers are there to
      // stop)
      val appState = rig.storagesInstance.storages.appStateStorage
      appState
        .putBestBlockInfo(
          com.chipprbots.ethereum.domain.appstate.BlockInfo(rig.blockchainReader.genesisHeader.hash.value, 0)
        )
        .commit()
      rig.head.header.number.value shouldBe 0
      val before = rig.everything
      val mined = rig.mine(Seq(transfer(1, Address(43), 1)))
      mined.left.map(_.message).left.getOrElse("") should include(TestService.HeadStateOnly)
      rig.everything shouldBe before
    }

  // spec 018 C4e: a heavier branch is executed first, apart, and the head then moves to it with the state.
  it should "keep a side block beside the head, and reorganise to the branch that outweighs it as the reference does" taggedAs
    (UnitTest, ConsensusTest) in {
      // a branch of three blocks beside the chain, mined by a node that pays another miner
      val other = new Rig(guard = false)
      other.setChain(chainA) shouldBe Right(SetChainParamsResponse())
      other.run(other.service.setEtherbase(SetEtherbaseRequest(Address(0xdead)))) shouldBe Right(SetEtherbaseResponse())
      // A block mined in test mode carries no seal, and a block that is handed over as bytes has one: a mix hash and a
      // nonce of their lengths. Nothing in test mode checks either, and each block is built on the sealed one before.
      def sealedOn(parent: Option[Block], block: Block): Block =
        block.copy(header =
          block.header.copy(
            parentHash = parent.fold(block.header.parentHash)(_.header.hash),
            mixHash = BlockHash(ByteString(new Array[Byte](32))),
            nonce = ByteString(new Array[Byte](8))
          )
        )
      other.mine(Seq(transfer(0, Address(77), 5))) shouldBe Right(MineBlocksResponse())
      val sideOne = sealedOn(None, other.head)
      other.mine(Nil) shouldBe Right(MineBlocksResponse())
      val sideTwo = sealedOn(Some(sideOne), other.head)
      other.mine(Nil) shouldBe Right(MineBlocksResponse())
      val sideThree = sealedOn(Some(sideTwo), other.head)
      sideThree.header.number.value shouldBe 3
      def hex(block: Block): String = "0x" + ByteStringUtils.hash2string(block.header.hash.value)

      val pair = new Pair(chainA)
      import pair.*
      val own = step(Seq(transfer(0, Address(42), 9000)))
      sideOne.header.hash should not be own.header.hash
      val before = onPositions.everything

      // a block beside the head, no heavier than it: kept in the queue, on both layouts, and the head stays
      Seq(onHashes, onPositions).foreach(_.importRaw(sideOne) shouldBe Right(ImportRawBlockResponse(hex(sideOne))))
      onHashes.head.header.hash shouldBe own.header.hash
      onPositions.head.header.hash shouldBe own.header.hash
      onPositions.everything shouldBe before

      // its child makes the branch the heavier one: both reorganise to it, and the unified layout holds its state as
      // rows, with the best block and the index the branch's
      Seq(onHashes, onPositions).foreach(_.importRaw(sideTwo) shouldBe Right(ImportRawBlockResponse(hex(sideTwo))))
      held()
      onPositions.head.header.hash shouldBe sideTwo.header.hash
      onPositions.blockchainReader.getBlockHeaderByNumber(1).map(_.hash) shouldBe Some(sideOne.header.hash)
      onPositions.blockchainReader.getBlockHeaderByNumber(2).map(_.hash) shouldBe Some(sideTwo.header.hash)
      // the block it left is stored by its hash, with the record that leads back to it
      onPositions.blockchainReader.getBlockByHash(own.header.hash) shouldBe Some(own)
      new ChangesetStorage(onPositions.source).undoOf(sideTwo.header.hash.value).map(_.isRight) shouldBe Some(true)
      onPositions.pathState.clock.atRest should not be empty

      // the chain goes on from the new head, on both
      Seq(onHashes, onPositions).foreach(_.importRaw(sideThree) shouldBe Right(ImportRawBlockResponse(hex(sideThree))))
      held()
      onPositions.head.header.hash shouldBe sideThree.header.hash
      onPositions.blockchainReader.getBlockHeaderByNumber(3).map(_.hash) shouldBe Some(sideThree.header.hash)
    }

  it should "keep its head when a block of a heavier branch is invalid, with what was executed kept for the next attempt, and reorganise back" taggedAs
    (UnitTest, ConsensusTest) in {
      def sealedOn(parent: Option[Block], block: Block): Block =
        block.copy(header =
          block.header.copy(
            parentHash = parent.fold(block.header.parentHash)(_.header.hash),
            mixHash = BlockHash(ByteString(new Array[Byte](32))),
            nonce = ByteString(new Array[Byte](8))
          )
        )
      def chainOf(blocks: Int, etherbase: Int): Vector[Block] =
        val miner = new Rig(guard = false)
        miner.setChain(chainA) shouldBe Right(SetChainParamsResponse())
        miner.run(miner.service.setEtherbase(SetEtherbaseRequest(Address(etherbase)))) shouldBe
          Right(SetEtherbaseResponse())
        (1 to blocks).foldLeft(Vector.empty[Block]) { (made, _) =>
          miner.mine(Nil) shouldBe Right(MineBlocksResponse())
          made :+ sealedOn(made.lastOption, miner.head)
        }
      def hex(block: Block): String = "0x" + ByteStringUtils.hash2string(block.header.hash.value)
      val side = chainOf(2, 0xdead)
      val back = chainOf(3, 0xbeef)

      val pair = new Pair(chainA)
      import pair.*
      val own = step(Seq(transfer(0, Address(42), 9000)))
      Seq(onHashes, onPositions).foreach(_.importRaw(side(0)) shouldBe Right(ImportRawBlockResponse(hex(side(0)))))
      // the branch's second block names a state its execution does not leave: the branch is heavier by its headers, and
      // what of it executes (its first block) is not
      val bad = side(1).copy(header = side(1).header.copy(stateRoot = TrieRoot.Empty))
      val rows = onPositions.rows
      onPositions.importRaw(bad).isLeft shouldBe true
      // the head, its state, the best block and the index are as they were; the first block's state is kept beside them
      onPositions.head.header.hash shouldBe own.header.hash
      onPositions.anchor shouldBe Some(onPositions.refOf(own.header))
      onPositions.rows shouldBe rows
      onPositions.blockchainReader.getBlockHeaderByNumber(1).map(_.hash) shouldBe Some(own.header.hash)
      onPositions.pathState.holdsLayer(onPositions.refOf(side(0).header)) shouldBe true
      onPositions.pathState.holdsLayer(onPositions.refOf(bad.header)) shouldBe false
      // the branch as it is: adopted, on both; its first block waits in the queue, with its layer as it was kept
      Seq(onHashes, onPositions).foreach(_.importRaw(side(1)) shouldBe Right(ImportRawBlockResponse(hex(side(1)))))
      held()
      onPositions.head.header.hash shouldBe side(1).header.hash

      // and a third chain that outweighs it, from the genesis: across again, along the records of the two blocks left
      back.foreach(block => Seq(onHashes, onPositions).foreach(_.importRaw(block).isRight shouldBe true))
      held()
      onPositions.head.header.hash shouldBe back.last.header.hash
      (1 to 3).foreach { n =>
        onPositions.blockchainReader.getBlockHeaderByNumber(n).map(_.hash) shouldBe Some(back(n - 1).header.hash)
      }
    }

  it should "adopt a branch of more blocks than the forward layers hold unpinned: its layers are its pin's until it is settled" taggedAs
    (UnitTest, ConsensusTest) in {
      def sealedOn(parent: Option[Block], block: Block): Block =
        block.copy(header =
          block.header.copy(
            parentHash = parent.fold(block.header.parentHash)(_.header.hash),
            mixHash = BlockHash(ByteString(new Array[Byte](32))),
            nonce = ByteString(new Array[Byte](8))
          )
        )
      def chainOf(blocks: Int, etherbase: Int): Vector[Block] =
        val miner = new Rig(guard = false)
        miner.setChain(chainA) shouldBe Right(SetChainParamsResponse())
        miner.run(miner.service.setEtherbase(SetEtherbaseRequest(Address(etherbase)))) shouldBe
          Right(SetEtherbaseResponse())
        (1 to blocks).foldLeft(Vector.empty[Block]) { (made, _) =>
          miner.mine(Nil) shouldBe Right(MineBlocksResponse())
          made :+ sealedOn(made.lastOption, miner.head)
        }
      val own = chainOf(4, 0xbeef)
      val side = chainOf(5, 0xdead)
      // two layers are kept unpinned: a branch of five is held whole by its pin, or its third block finds no room
      val onHashes = new Rig(guard = false)
      val onPositions = new Rig(guard = true, forwardLayers = Some(2))
      Seq(onHashes, onPositions).foreach { rig =>
        rig.setChain(chainA) shouldBe Right(SetChainParamsResponse())
        own.foreach(block => rig.importRaw(block).isRight shouldBe true)
        rig.head.header.hash shouldBe own.last.header.hash
        // four blocks beside the head, no heavier: queued; the fifth makes the branch the heavier one
        side.foreach(block => rig.importRaw(block).isRight shouldBe true)
        rig.head.header.hash shouldBe side.last.header.hash
      }
      onPositions.anchor shouldBe Some(onPositions.refOf(side.last.header))
      onPositions.rows shouldBe stateOf(onHashes, side.last.header)
      (1 to 5).foreach { n =>
        onPositions.blockchainReader.getBlockHeaderByNumber(n).map(_.hash) shouldBe Some(side(n - 1).header.hash)
      }
    }

  // C4e part 2 (T180, T187): the blocks a branch stands on, executed before as a side branch, whose state is gone.
  it should "execute again the side blocks a heavier branch stands on when their state is not held, and adopt it" taggedAs
    (UnitTest, ConsensusTest) in {
      def sealedOn(parent: Option[Block], block: Block): Block =
        block.copy(header =
          block.header.copy(
            parentHash = parent.fold(block.header.parentHash)(_.header.hash),
            mixHash = BlockHash(ByteString(new Array[Byte](32))),
            nonce = ByteString(new Array[Byte](8))
          )
        )
      def chainOf(blocks: Int, etherbase: Int): Vector[Block] =
        val miner = new Rig(guard = false)
        miner.setChain(chainA) shouldBe Right(SetChainParamsResponse())
        miner.run(miner.service.setEtherbase(SetEtherbaseRequest(Address(etherbase)))) shouldBe
          Right(SetEtherbaseResponse())
        (1 to blocks).foldLeft(Vector.empty[Block]) { (made, _) =>
          miner.mine(Nil) shouldBe Right(MineBlocksResponse())
          made :+ sealedOn(made.lastOption, miner.head)
        }
      val side = chainOf(4, 0xdead)
      val back = chainOf(3, 0xbeef)
      val pair = new Pair(chainA)
      import pair.*
      def both(block: Block): Unit =
        Seq(onHashes, onPositions).foreach(rig =>
          withClue(s"block ${block.number}: ")(rig.importRaw(block).isRight shouldBe true)
        )
      // the head goes to the side chain's first two blocks, then away from them to a heavier chain of three
      side.take(2).foreach(both)
      held()
      back.foreach(both)
      held()
      onPositions.head.header.hash shouldBe back.last.header.hash
      // as after a restart: the queue holds none of the blocks the node left (they are stored), and what it keeps of
      // them is no state a block can be executed on
      Seq(onHashes, onPositions).foreach(_.node.blockQueue.clear())
      side.take(2).foreach(block => onPositions.blockchainWriter.dropForwardLayer(block.header.hash.value))
      onPositions.blockchainWriter.stateHeldInPlaceOf(side(1).header) shouldBe false
      // the side chain grows to four: its third block stands on the second, whose state is not held
      both(side(2))
      onPositions.head.header.hash shouldBe back.last.header.hash
      both(side(3))
      held()
      onPositions.head.header.hash shouldBe side.last.header.hash
      (1 to 4).foreach { n =>
        onPositions.blockchainReader.getBlockHeaderByNumber(n).map(_.hash) shouldBe Some(side(n - 1).header.hash)
      }
      // the blocks executed again keep the weight they had: each on its own parent's
      side.foreach { block =>
        onPositions.blockchainReader.getChainWeightByHash(block.header.hash) shouldBe
          onHashes.blockchainReader.getChainWeightByHash(block.header.hash)
      }
    }

  it should "judge nothing, and move nothing, when a side block a branch stands on is not stored whole or fails when it is executed again" taggedAs
    (UnitTest, ConsensusTest) in {
      def sealedOn(parent: Option[Block], block: Block): Block =
        block.copy(header =
          block.header.copy(
            parentHash = parent.fold(block.header.parentHash)(_.header.hash),
            mixHash = BlockHash(ByteString(new Array[Byte](32))),
            nonce = ByteString(new Array[Byte](8))
          )
        )
      def chainOf(blocks: Int, etherbase: Int): Vector[Block] =
        val miner = new Rig(guard = false)
        miner.setChain(chainA) shouldBe Right(SetChainParamsResponse())
        miner.run(miner.service.setEtherbase(SetEtherbaseRequest(Address(etherbase)))) shouldBe
          Right(SetEtherbaseResponse())
        (1 to blocks).foldLeft(Vector.empty[Block]) { (made, _) =>
          miner.mine(Nil) shouldBe Right(MineBlocksResponse())
          made :+ sealedOn(made.lastOption, miner.head)
        }
      val side = chainOf(4, 0xdead)
      val back = chainOf(3, 0xbeef)
      // the head on the side chain's first two blocks, then on a heavier chain of three; then, as after a restart, a
      // queue that holds nothing and no state of the two blocks left
      def left(): Rig =
        val rig = new Rig(guard = true)
        rig.setChain(chainA) shouldBe Right(SetChainParamsResponse())
        (side.take(2) ++ back).foreach(block => rig.importRaw(block).isRight shouldBe true)
        rig.head.header.hash shouldBe back.last.header.hash
        rig.node.blockQueue.clear()
        side.take(2).foreach(block => rig.blockchainWriter.dropForwardLayer(block.header.hash.value))
        rig
      val bodies = (rig: Rig) => rig.storagesInstance.storages.blockBodiesStorage

      // the body of the first is gone
      val unstored = left()
      bodies(unstored).remove(side(0).header.hash.value).commit()
      unstored.importRaw(side(2)).isRight shouldBe true
      val before = unstored.rows
      unstored.importRaw(side(3)).isLeft shouldBe true
      unstored.head.header.hash shouldBe back.last.header.hash
      unstored.rows shouldBe before

      // the second is stored with a body that is not its header's: it fails when it is executed again. That is this
      // node's own fault: the head stays, nothing is told invalid, and the branch is not tried again
      val diverged = left()
      bodies(diverged).put(side(1).header.hash.value, BlockBody(Nil, Seq(side(0).header))).commit()
      diverged.importRaw(side(2)).isRight shouldBe true
      val rows = diverged.rows
      diverged.importRaw(side(3)).isLeft shouldBe true
      diverged.head.header.hash shouldBe back.last.header.hash
      diverged.rows shouldBe rows
      diverged.node.blockQueue.isQueued(side(3).header.hash) shouldBe false
      // offered again, it is refused at once, with nothing executed, and is not queued either
      diverged.importRaw(side(3)).isLeft shouldBe true
      diverged.head.header.hash shouldBe back.last.header.hash
      diverged.rows shouldBe rows
      diverged.node.blockQueue.isQueued(side(3).header.hash) shouldBe false
      // where a branch whose side parent is only not stored whole waits to be tried again
      unstored.node.blockQueue.isQueued(side(3).header.hash) shouldBe true
    }

  it should "move its head back, and tell nothing invalid, when a side block a branch stands on fails as it is committed in place at the pinned cap" taggedAs
    (UnitTest, ConsensusTest) in {
      def sealedOn(parent: Option[Block], block: Block): Block =
        block.copy(header =
          block.header.copy(
            parentHash = parent.fold(block.header.parentHash)(_.header.hash),
            mixHash = BlockHash(ByteString(new Array[Byte](32))),
            nonce = ByteString(new Array[Byte](8))
          )
        )
      def chainOf(blocks: Int, etherbase: Int): Vector[Block] =
        val miner = new Rig(guard = false)
        miner.setChain(chainA) shouldBe Right(SetChainParamsResponse())
        miner.run(miner.service.setEtherbase(SetEtherbaseRequest(Address(etherbase)))) shouldBe
          Right(SetEtherbaseResponse())
        (1 to blocks).foldLeft(Vector.empty[Block]) { (made, _) =>
          miner.mine(Nil) shouldBe Right(MineBlocksResponse())
          made :+ sealedOn(made.lastOption, miner.head)
        }
      val side = chainOf(4, 0xdead)
      val back = chainOf(4, 0xbeef)
      // no executed block is kept under a pin: a branch is committed in place, from the block it leaves the chain on
      val rig = new Rig(guard = true, pinnedCap = Some(1L))
      rig.setChain(chainA) shouldBe Right(SetChainParamsResponse())
      (side.take(2) ++ back.take(3)).foreach(block => rig.importRaw(block).isRight shouldBe true)
      rig.head.header.hash shouldBe back(2).header.hash
      rig.node.blockQueue.clear()
      side.take(2).foreach(block => rig.blockchainWriter.dropForwardLayer(block.header.hash.value))
      // the second side block is stored with a body that is not its header's
      rig.storagesInstance.storages.blockBodiesStorage
        .put(side(1).header.hash.value, BlockBody(Nil, Seq(side(0).header)))
        .commit()
      rig.importRaw(side(2)).isRight shouldBe true
      // the first side block is committed as the head, the second fails: the head is back where it was, and what is
      // answered is this node's fault, not a block of the branch said to be invalid
      rig.importRaw(side(3)).left.map(_.message).left.getOrElse("imported") should include("fails now")
      rig.head.header.hash shouldBe back(2).header.hash
      (1 to 3).foreach { n =>
        rig.blockchainReader.getBlockHeaderByNumber(n).map(_.hash) shouldBe Some(back(n - 1).header.hash)
      }
      rig.blockchainReader.getBlockHeaderByNumber(4) shouldBe None
      rig.node.blockQueue.isQueued(side(3).header.hash) shouldBe false
      // and its state is the old head's: the next block of that chain is executed on it and becomes the head
      rig.importRaw(back(3)).isRight shouldBe true
      rig.head.header.hash shouldBe back(3).header.hash
    }

  it should "build a block on a settled head only: wait for an attempt on the head to end, build again one it overtook, and refuse when each build is overtaken" taggedAs
    (UnitTest, ConsensusTest) in {
      val rig = new Rig(guard = true)
      rig.setChain(chainA) shouldBe Right(SetChainParamsResponse())
      rig.mine(Nil) shouldBe Right(MineBlocksResponse())
      val first = rig.head
      // an attempt on the head, as an adoption in place is one: opened and ended while a block is built
      def attempt(): Unit = rig.pathState.withRecordsHeld(rig.refOf(first.header), rig.pathState.anchor)(())
      val builds = new AtomicInteger(0)

      // the first build is overtaken, the second is not: one block is mined, on the head, from the second build
      rig.whenAsked.set(() => if builds.incrementAndGet() == 1 then attempt())
      rig.mine(Nil) shouldBe Right(MineBlocksResponse())
      builds.get() shouldBe 2
      rig.head.header.parentHash shouldBe first.header.hash
      val second = rig.head

      // every build is overtaken: the request is refused after the builds it is allowed, and nothing is mined
      builds.set(0)
      rig.whenAsked.set { () =>
        builds.incrementAndGet()
        attempt()
      }
      val refused = rig.mine(Nil)
      refused.left.map(_.message).left.getOrElse("mined") should include("the head was moved during each of")
      builds.get() shouldBe TestService.BuildsOnAMovingHead
      rig.head.header.hash shouldBe second.header.hash

      // an attempt that is open when a block is asked for: it is not built, and the request is refused once it has
      // waited as long as it may
      builds.set(0)
      rig.whenAsked.set { () =>
        builds.incrementAndGet(); ()
      }
      rig.settleWait.set(Some(1.millis))
      rig.pathState.withRecordsHeld(rig.refOf(first.header), rig.pathState.anchor) {
        rig.mine(Nil).left.map(_.message).left.getOrElse("mined") should include("still being moved")
      }
      builds.get() shouldBe 0
      rig.head.header.hash shouldBe second.header.hash

      // and with the head settled again a block is mined on it
      rig.settleWait.set(None)
      rig.mine(Nil) shouldBe Right(MineBlocksResponse())
      rig.head.header.parentHash shouldBe second.header.hash
      builds.get() shouldBe 1
    }

  it should "leave the head and the datadir as they were when a heavier branch leaves the chain below what its records reach" taggedAs
    (UnitTest, ConsensusTest) in {
      val other = new Rig(guard = false)
      other.setChain(chainA) shouldBe Right(SetChainParamsResponse())
      other.run(other.service.setEtherbase(SetEtherbaseRequest(Address(0xdead)))) shouldBe Right(SetEtherbaseResponse())
      def sealedOn(parent: Option[Block], block: Block): Block =
        block.copy(header =
          block.header.copy(
            parentHash = parent.fold(block.header.parentHash)(_.header.hash),
            mixHash = BlockHash(ByteString(new Array[Byte](32))),
            nonce = ByteString(new Array[Byte](8))
          )
        )
      val side = (1 to 3).foldLeft(Vector.empty[Block]) { (made, _) =>
        other.mine(Nil) shouldBe Right(MineBlocksResponse())
        made :+ sealedOn(made.lastOption, other.head)
      }
      def hex(block: Block): String = "0x" + ByteStringUtils.hash2string(block.header.hash.value)

      val pair = new Pair(chainA)
      import pair.*
      val first = step(Seq(transfer(0, Address(42), 9000)))
      val second = step(Nil)
      // the record of the head's first block is lost: the head cannot be moved back below it
      onPositions.loseRecordOf(first)
      onPositions.importRaw(side(0)) shouldBe Right(ImportRawBlockResponse(hex(side(0))))
      onPositions.importRaw(side(1)) shouldBe Right(ImportRawBlockResponse(hex(side(1))))
      val before = onPositions.everything
      // the third makes the branch heavier: refused as this node's own condition, before a block of it is executed
      val refused = onPositions.importRaw(side(2))
      refused.left.map(_.message).left.getOrElse("") should include("Head move refused")
      onPositions.everything shouldBe before
      onPositions.head.header.hash shouldBe second.header.hash
      onPositions.anchor shouldBe Some(onPositions.refOf(second.header))
      side.foreach(block => onPositions.pathState.holdsLayer(onPositions.refOf(block.header)) shouldBe false)
    }

  // B-462: a rewind refused, with nothing written, while another thread's adoption holds the head is answered as a
  // state to ask for again: not as a rewind that cannot be made, and not as a limit of the layout
  it should "answer a rewind refused while another thread's adoption holds the head as busy, and rewind once it ends" taggedAs
    UnitTest in {
      val pair = new Pair(chainA)
      import pair.*
      val firstBlock = step(Seq(transfer(0, Address(42), 9000)))
      step(Seq(transfer(1, Address(43), 9000)))
      val before = onPositions.everything
      val cleared = onPositions.cleared
      val opened = new java.util.concurrent.CountDownLatch(1)
      val done = new java.util.concurrent.CountDownLatch(1)
      val holder = new Thread(
        () =>
          onPositions.pathState.withRecordsHeld(onPositions.refOf(firstBlock.header), onPositions.pathState.anchor) {
            opened.countDown()
            done.await()
          },
        "the-adoption"
      )
      holder.start()
      opened.await()
      try
        onPositions.rewind(1) shouldBe Left(JsonRpcError.HeadBusy)
        onPositions.everything shouldBe before
        onPositions.cleared shouldBe cleared
      finally
        done.countDown()
        holder.join()
      onPositions.rewind(1) shouldBe Right(RewindToBlockResponse())
      onPositions.head.header.hash shouldBe firstBlock.header.hash
    }

  it should "rewind to its head, to a block of its chain by moving its head back, and to its genesis" taggedAs
    UnitTest in {
      val pair = new Pair(chainA)
      import pair.*
      val first = Seq(transfer(0, Address(42), 9000), create(1), call(2, keeper, word(0xaa) ++ word(0xbb)))
      val firstBlock = step(first)
      val secondBlock = step(Seq(call(3, contract, ByteString.empty)))
      val before = onPositions.everything
      val cleared = onPositions.cleared

      // the head, and a block above it: no block to take away; the pending transactions go, as on the reference
      Seq(2L, 7L).foreach(to => onPositions.rewind(to) shouldBe Right(RewindToBlockResponse()))
      onPositions.everything shouldBe before
      onPositions.cleared shouldBe cleared + 2

      // a block between the genesis and the head, with the record of the block above it lost: the head cannot move back
      // along it. Refused before anything is written, and before the pending transactions are taken away.
      val record = onPositions.loseRecordOf(secondBlock)
      val damaged = onPositions.everything
      val refused = onPositions.rewind(1)
      refused.left.map(_.message).left.getOrElse("") should startWith(TestService.RewindRefused)
      onPositions.everything shouldBe damaged
      onPositions.cleared shouldBe cleared + 2
      onPositions.putRecordBack(secondBlock, record)
      onPositions.everything shouldBe before

      // with it: the head and the state move back to the block, as the reference's head does by removing the block above
      Seq(onHashes, onPositions).foreach(_.rewind(1) shouldBe Right(RewindToBlockResponse()))
      held()
      onPositions.head.header.hash shouldBe firstBlock.header.hash
      onPositions.blockchainReader.getBlockHeaderByNumber(2) shouldBe None
      onPositions.cleared shouldBe cleared + 3
      // the block it left is known by its hash still, with its record: the way back up
      onPositions.blockchainReader.getBlockByHash(secondBlock.header.hash) shouldBe Some(secondBlock)
      new ChangesetStorage(onPositions.source).undoOf(secondBlock.header.hash.value).map(_.isRight) shouldBe Some(true)

      // and mined again on it, at its time, it is executed again to the block it was, on both: on the unified layout a
      // block that is known by its hash and has a record is committed in place as any other is
      Seq(onHashes, onPositions).foreach { rig =>
        rig.run(rig.service.modifyTimestamp(ModifyTimestampRequest(secondBlock.header.unixTimestamp.toLong))) shouldBe
          Right(ModifyTimestampResponse())
      }
      step(secondBlock.body.transactionList.toSeq)
      onPositions.head.header.hash shouldBe secondBlock.header.hash
      onPositions.blockchainReader.getBlockHeaderByNumber(2).map(_.hash) shouldBe Some(secondBlock.header.hash)
      val again = onPositions.everything

      // a service that was never given the chain (the node was started again) has no genesis to set
      val restarted = onPositions.newService()
      onPositions.run(restarted.rewindToBlock(RewindToBlockRequest(0))).left.map(_.message).left.getOrElse("") should
        include("test_setChainParams")
      onPositions.everything shouldBe again
      onPositions.cleared shouldBe cleared + 4

      // the genesis: the chain's genesis is set again, on a datadir that holds nothing of the blocks above it
      onPositions.rewind(0) shouldBe Right(RewindToBlockResponse())
      onPositions.head.header.number.value shouldBe 0
      val fresh = new Rig(guard = true)
      fresh.setChain(chainA) shouldBe Right(SetChainParamsResponse())
      onPositions.head.header.hash shouldBe fresh.head.header.hash
      onPositions.allButCode shouldBe fresh.allButCode
      onPositions.anchor shouldBe Some(onPositions.refOf(onPositions.head.header))
      onPositions.cleared shouldBe cleared + 5

      // and the first block is mined again, to the block it was
      onPositions.run(onPositions.service.modifyTimestamp(ModifyTimestampRequest(1000))) shouldBe
        Right(ModifyTimestampResponse())
      onPositions.mine(first) shouldBe Right(MineBlocksResponse())
      onPositions.head.header.hash shouldBe firstBlock.header.hash
      onPositions.rows shouldBe stateOf(onHashes, firstBlock.header)

      // the reference holds the state of every block: it rewinds to any
      onHashes.rewind(1) shouldBe Right(RewindToBlockResponse())
      onHashes.head.header.hash shouldBe firstBlock.header.hash
    }

  // B-498: test mode moves the head by setting a chain, mining, importing and rewinding. Each move resets the pool from
  // the node's one record of the pool's head, as regular sync's importer and the fork choice do (B-253, B-515), so
  // that the record follows the head and their next reset starts where the pool stands. On both layouts.
  it should "keep the pool's head on its own head through a chain set, a block mined, a rewind and a block imported" taggedAs
    UnitTest in {
      val pair = new Pair(chainA)
      import pair.*
      def poolOnTheHead(what: String): Unit = Seq(onHashes, onPositions).foreach { rig =>
        withClue(s"after $what, guard=${rig.blockchainReader.holdsStateInPlace}: ") {
          rig.txPoolHead.current.map(_.hash) shouldBe Some(rig.head.header.hash)
        }
      }
      poolOnTheHead("the chain was set")
      step(Seq(transfer(0, Address(42), 9000)))
      poolOnTheHead("a block was mined")
      val secondBlock = step(Seq(transfer(1, Address(42), 9000)))
      poolOnTheHead("a second block was mined")

      Seq(onHashes, onPositions).foreach(_.rewind(1) shouldBe Right(RewindToBlockResponse()))
      poolOnTheHead("a rewind")
      onHashes.head.header.number.value shouldBe 1

      // a block imported onto the head: the second block again, sealed as a block handed over as bytes is (a mix hash and
      // a nonce of their lengths; test mode checks neither). It is the head, and the pool is told its transactions leave
      // it, as the importer tells it
      val resealed = secondBlock.copy(header =
        secondBlock.header.copy(
          mixHash = BlockHash(ByteString(new Array[Byte](32))),
          nonce = ByteString(new Array[Byte](8))
        )
      )
      Seq(onHashes, onPositions).foreach { rig =>
        // B-556: the resets of the moves above are messages, sent before those moves returned; an ask answered first
        // has every one of them counted, so none lands after the clear
        rig.cleared
        rig.resetsTold.clear()
        rig.importRaw(resealed).isRight shouldBe true
        rig.head.header.hash shouldBe resealed.header.hash
        rig.cleared // the reset was told before this is answered
        rig.resetsTold.toArray.toList shouldBe
          List(PendingTransactionsManager.HeadReset(Seq(resealed.body.transactionList), Nil))
      }
      poolOnTheHead("a block was imported")
    }

  // C4d part 0 (beacon): a state that failed closed takes no write, a new genesis included, until test mode destroys it;
  // the fault belonged to the state that is gone.
  it should "set a new genesis over a state that failed closed, and go on from it" taggedAs UnitTest in {
    val rig = new Rig(guard = true)
    rig.setChain(chainA) shouldBe Right(SetChainParamsResponse())
    rig.mine(Seq(transfer(0, Address(42), 9000))) shouldBe Right(MineBlocksResponse())
    // a finalized block named on the state that goes (C4d part 1)
    val finalized = com.chipprbots.ethereum.db.storage.pathstate.FinalizedBlock(1, rig.head.header.hash.value)
    rig.blockchainWriter.moveHeadInPlace(rig.head.header, rig.blockchainReader, finalized = Some(finalized))
    rig.pathState.finalizedBlock shouldBe Some(finalized)
    rig.pathState.failClosed("a test's corrupt record")
    rig.mine(Seq(transfer(1, Address(43), 1))).isLeft shouldBe true
    rig.setChain(chainA) shouldBe Right(SetChainParamsResponse())
    rig.pathState.hasFailedClosed shouldBe false
    rig.pathState.finalizedBlock shouldBe None
    rig.storagesInstance.storages.appStateStorage.getStateFinalized() shouldBe None
    rig.head.header.number.value shouldBe 0
    rig.mine(Seq(transfer(0, Address(42), 9000))) shouldBe Right(MineBlocksResponse())
    rig.anchor shouldBe Some(rig.refOf(rig.head.header))
  }

  // What a refusal is to the harness that drives these methods: the error of its request, through the controller that
  // every transport hands a request to. Not a fault thrown past it, and not the answer an invalid block gets.
  "The controller" should "answer what test mode refuses on the unified layout as the error of the request" taggedAs
    (UnitTest, RPCTest) in {
      import org.apache.pekko.actor.typed.scaladsl.adapter.*
      import org.json4s.JsonAST.JBool
      import org.json4s.JsonAST.JInt
      given org.apache.pekko.actor.ActorSystem = system.toClassic
      given org.scalamock.scalatest.MockFactory = this
      given org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit = testKit
      val fixture = new JsonRpcControllerFixture
      val rig = new Rig(guard = true)
      rig.setChain(chainA) shouldBe Right(SetChainParamsResponse())
      rig.mine(Seq(transfer(0, Address(42), 9000))) shouldBe Right(MineBlocksResponse())
      rig.mine(Seq(transfer(1, Address(43), 1))) shouldBe Right(MineBlocksResponse())
      val controller = fixture.jsonRpcController.copy(testServiceOpt = Some(rig.service)).forApis(Seq("test"))
      def rewind(to: Int): JsonRpcResponse =
        controller
          .handleRequest(fixture.newJsonRpcRequest("test_rewindToBlock", JInt(to) :: Nil))
          .unsafeRunSync()(using IORuntime.global)
      // a datadir that lost the record of the head: the head cannot move back along it
      rig.loseRecordOf(rig.head)
      val before = rig.everything

      val refused = rewind(1)
      refused.error.map(_.message).getOrElse("") should startWith(TestService.RewindRefused)
      refused.error.map(_.code) shouldBe Some(-32000)
      refused.result shouldBe None
      rig.everything shouldBe before

      // and what it does is answered
      val taken = rewind(2)
      taken.error shouldBe None
      taken.result shouldBe Some(JBool(true))
      rig.everything shouldBe before
    }
