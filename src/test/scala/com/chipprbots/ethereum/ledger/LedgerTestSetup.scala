package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString
import org.apache.pekko.util.ByteString.empty as bEmpty

import cats.data.NonEmptyList
import cats.effect.unsafe.IORuntime

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Mocks
import com.chipprbots.ethereum.ObjectGenerators
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.ConsensusAdapter
import com.chipprbots.ethereum.consensus.ConsensusImpl
import com.chipprbots.ethereum.consensus.mining.GetBlockHeaderByHash
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.validators.OmmersValidator
import com.chipprbots.ethereum.consensus.pow.validators.StdOmmersValidator
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderParentNotFoundError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValidator
import com.chipprbots.ethereum.crypto.generateKeyPair
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.StagedBlockState
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.BlockExecutionError.ValidationAfterExecError
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.Config.SyncConfig
import com.chipprbots.ethereum.utils.DaoForkConfig
import com.chipprbots.ethereum.vm.ProgramError
import com.chipprbots.ethereum.vm.ProgramResult

// scalastyle:off magic.number
trait TestSetup extends SecureRandomBuilder with EphemBlockchainTestSetup:
  // + cake overrides

  val prep: BlockPreparator = mining.blockPreparator
  // - cake overrides

  val originKeyPair: AsymmetricCipherKeyPair = generateKeyPair(secureRandom)
  val receiverKeyPair: AsymmetricCipherKeyPair = generateKeyPair(secureRandom)
  // byte 0 of encoded ECC point indicates that it is uncompressed point, it is part of bouncycastle encoding
  val originAddress: Address = Address(
    kec256(originKeyPair.getPublic.asInstanceOf[ECPublicKeyParameters].getQ.getEncoded(false).tail)
  )
  val receiverAddress: Address = Address(
    kec256(receiverKeyPair.getPublic.asInstanceOf[ECPublicKeyParameters].getQ.getEncoded(false).tail)
  )
  val minerAddress: Address = Address(666)

  val defaultBlockHeader: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
    difficulty = Difficulty(1000000),
    number = BlockNumber(blockchainConfig.forkBlockNumbers.homesteadBlockNumber + 1),
    gasLimit = GasAmount(1000000),
    gasUsed = GasAmount.Zero,
    unixTimestamp = Timestamp(1486752441)
  )

  val defaultTx: LegacyTransaction = LegacyTransaction(
    nonce = 42,
    gasPrice = GasPrice(1),
    gasLimit = GasAmount(90000),
    receivingAddress = receiverAddress,
    value = 0,
    payload = ByteString.empty
  )

  val defaultLog: TxLogEntry = TxLogEntry(
    loggerAddress = originAddress,
    logTopics = Seq(ByteString(Hex.decode("962cd36cf694aa154c5d3a551f19c98f356d906e96828eeb616e16fae6415738"))),
    data = ByteString(Hex.decode("1" * 128))
  )

  val defaultChainWeight: ChainWeight = ChainWeight.zero.increase(defaultBlockHeader)

  val initialOriginBalance: UInt256 = 100000000
  val initialMinerBalance: UInt256 = 2000000

  val initialOriginNonce: BigInt = defaultTx.nonce

  val defaultAddressesToDelete: Set[Address] =
    Set(Address(Hex.decode("01")), Address(Hex.decode("02")), Address(Hex.decode("03")))
  val defaultLogs: Seq[TxLogEntry] = Seq(defaultLog.copy(loggerAddress = defaultAddressesToDelete.head))
  val defaultGasPrice: GasPrice = GasPrice(10)
  val defaultGasLimit: UInt256 = 1000000
  val defaultValue: BigInt = 1000

  val emptyWorld: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
    storagesInstance.storages.evmCodeStorage,
    scratchState,
    (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
    UInt256.Zero,
    ByteString(MerklePatriciaTrie.EmptyRootHash),
    noEmptyAccounts = false,
    ethCompatibleStorage = true
  )

  val worldWithMinerAndOriginAccounts: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(
    emptyWorld
      .saveAccount(originAddress, Account(nonce = UInt256(initialOriginNonce), balance = initialOriginBalance))
      .saveAccount(receiverAddress, Account(nonce = UInt256(initialOriginNonce), balance = initialOriginBalance))
      .saveAccount(minerAddress, Account(balance = initialMinerBalance))
  )

  val initialWorld: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(
    defaultAddressesToDelete.foldLeft(worldWithMinerAndOriginAccounts) { (recWorld, address) =>
      recWorld.saveAccount(address, Account.empty())
    }
  )

  def createResult(
      context: PC,
      gasUsed: BigInt,
      gasLimit: BigInt,
      gasRefund: BigInt,
      error: Option[ProgramError] = None,
      returnData: ByteString = bEmpty,
      logs: Seq[TxLogEntry] = Nil,
      addressesToDelete: Set[Address] = Set.empty
  ): PR = ProgramResult(
    returnData = returnData,
    gasRemaining = gasLimit - gasUsed,
    world = context.world,
    addressesToDelete = addressesToDelete,
    logs = logs,
    internalTxs = Nil,
    gasRefund = gasRefund,
    error = error,
    Set.empty,
    Set.empty
  )

  sealed trait Changes
  case class UpdateBalance(amount: UInt256) extends Changes
  case object IncreaseNonce extends Changes
  case object DeleteAccount extends Changes

  def applyChanges(
      stateRootHash: ByteString,
      changes: Seq[(Address, Changes)]
  ): ByteString =
    val initialWorld = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      scratchState,
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      stateRootHash,
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )

    val newWorld = changes.foldLeft[InMemoryWorldStateProxy](initialWorld) { case (recWorld, (address, change)) =>
      change match
        case UpdateBalance(balanceIncrease) =>
          val accountWithBalanceIncrease =
            recWorld.getAccount(address).getOrElse(Account.empty()).increaseBalance(balanceIncrease)
          recWorld.saveAccount(address, accountWithBalanceIncrease)
        case IncreaseNonce =>
          val accountWithNonceIncrease = recWorld.getAccount(address).getOrElse(Account.empty()).increaseNonce()
          recWorld.saveAccount(address, accountWithNonceIncrease)
        case DeleteAccount =>
          recWorld.deleteAccount(address)
    }
    InMemoryWorldStateProxy.persistState(newWorld).stateRootHash

trait BlockchainSetup extends TestSetup:
  val blockchainStorages = storagesInstance.storages

  val validBlockParentHeader: BlockHeader = defaultBlockHeader.copy(
    number = BlockNumber(defaultBlockHeader.number.value - 1),
    stateRoot = TrieRoot(initialWorld.stateRootHash)
  )
  val validBlockParentBlock: Block = Block(validBlockParentHeader, BlockBody.empty)
  val validBlockHeader: BlockHeader = defaultBlockHeader.copy(
    stateRoot = TrieRoot(initialWorld.stateRootHash),
    parentHash = validBlockParentHeader.hash,
    beneficiary = minerAddress.bytes,
    receiptsRoot = Account.EmptyStorageRootHash,
    logsBloom = BloomFilter.Empty,
    gasLimit = GasAmount(defaultGasLimit.toBigInt),
    gasUsed = GasAmount.Zero
  )
  val validBlockBodyWithNoTxs: BlockBody = BlockBody(Nil, Nil)

  // the best block, with its state held by the node
  holdState(validBlockParentBlock)

  /** `block`, whose header still carries its parent's state root (as [[validBlockHeader]] and a generated block do),
    * with the state root its transactions and its reward lead to, run by `preparator` on [[scratchState]]. A node
    * commits no block whose header names another state than its execution left, whatever a mocked validator says of it.
    */
  def withItsStateRoot(block: Block, preparator: BlockPreparator): Block =
    val parentWorld = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      scratchState,
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      blockchainConfig.accountStartNonce,
      block.header.stateRoot.value,
      noEmptyAccounts = false,
      ethCompatibleStorage = blockchainConfig.ethCompatibleStorage
    )
    val executed = preparator
      .executeTransactions(block.body.transactionList, parentWorld, block.header)
      .fold(error => throw new IllegalStateException(s"the block does not execute: $error"), _.worldState)
    val after = InMemoryWorldStateProxy.persistState(preparator.payBlockReward(block, executed))
    block.copy(header = block.header.copy(stateRoot = TrieRoot(after.stateRootHash)))

  val validTx: LegacyTransaction = defaultTx.copy(
    nonce = initialOriginNonce,
    gasLimit = GasAmount(defaultGasLimit.toBigInt),
    value = defaultValue
  )
  val validStxSignedByOrigin: SignedTransaction =
    SignedTransaction.sign(validTx, originKeyPair, Some(blockchainConfig.chainId.value))

// SCALA 3 MIGRATION: Cannot use self-type constraint with anonymous instantiation in Scala 3.
// The implementing class must extend MockFactory and provide mock implementations.
trait DaoForkTestSetup extends TestSetup:

  // Abstract members - to be provided by implementing class that has MockFactory context
  def testBlockchainReader: BlockchainReader
  def testBlockchain: BlockchainImpl
  def worldState: InMemoryWorldStateProxy

  val proDaoBlock: Block = Fixtures.Blocks.ProDaoForkBlock.block

  // Helper to create stub world state - to be called from implementing class
  protected def createStubWorldStateProxy(
      stubEvmCodeStorage: EvmCodeStorage,
      stubMptStorage: MptStorage
  ): InMemoryWorldStateProxy =
    InMemoryWorldStateProxy(
      stubEvmCodeStorage,
      stubMptStorage,
      _ => None,
      UInt256.Zero,
      ByteString.empty,
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )

  val supportDaoForkConfig: DaoForkConfig = new DaoForkConfig:
    override val blockExtraData: Option[ByteString] = Some(ByteString("refund extra data"))
    override val range: Int = 10
    override val drainList: Seq[Address] = Seq(Address(1), Address(2), Address(3))
    override val forkBlockHash: ByteString = proDaoBlock.header.hash.value
    override val forkBlockNumber: BigInt = proDaoBlock.header.number.value
    override val refundContract: Option[Address] = Some(Address(4))
    override val includeOnForkIdList: Boolean = false

  val proDaoBlockchainConfig: BlockchainConfig = blockchainConfig
    .withUpdatedForkBlocks(
      _.copy(
        eip106BlockNumber = Long.MaxValue,
        atlantisBlockNumber = Long.MaxValue,
        aghartaBlockNumber = Long.MaxValue,
        phoenixBlockNumber = Long.MaxValue,
        petersburgBlockNumber = Long.MaxValue
      )
    )
    .copy(
      chainId = ChainId(0x01),
      networkId = 1,
      daoForkConfig = Some(supportDaoForkConfig),
      customGenesisFileOpt = None,
      maxCodeSize = None,
      bootstrapNodes = Set(),
      ethCompatibleStorage = true
    )

  val parentBlockHeader = Fixtures.Blocks.DaoParentBlock.header

  // Abstract method for setting up expectations - to be implemented by class with MockFactory context
  def setupDaoForkExpectations(): Unit

trait BinarySimulationChopSetup:
  sealed trait TxError
  case object TxError extends TxError

  val minimalGas: BigInt = 20000
  val maximalGas: BigInt = 100000
  val stepGas: BigInt = 625

  val testGasValues: List[BigInt] = minimalGas.to(maximalGas, stepGas).toList

  val mockTransaction: BigInt => BigInt => Option[TxError] =
    minimalWorkingGas => gasLimit => if gasLimit >= minimalWorkingGas then None else Some(TxError)

trait TestSetupWithVmAndValidators extends EphemBlockchainTestSetup:
  // + cake overrides
  override lazy val vm: VMImpl = new VMImpl

  // Make type more specific
  override lazy val mining: TestMining = buildTestMining()
  // - cake overrides

  lazy val blockQueue: BlockQueue

  implicit override lazy val ioRuntime: IORuntime = IORuntime.global

  override lazy val consensusAdapter: ConsensusAdapter = mkConsensus()

  def randomHash(): ByteString =
    ObjectGenerators.byteStringOfLengthNGen(32).sample.get

  val defaultHeader: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
    difficulty = Difficulty(100),
    number = BlockNumber(1),
    gasLimit = GasAmount(1000000),
    gasUsed = GasAmount.Zero,
    unixTimestamp = Timestamp(0)
  )

  val genesisHeader: BlockHeader = defaultHeader.copy(number = BlockNumber(0), extraData = ByteString("genesis"))

  def getBlock(
      number: BigInt = 1,
      difficulty: BigInt = 100,
      parent: ByteString = randomHash(),
      salt: ByteString = randomHash(),
      ommers: Seq[BlockHeader] = Nil
  ): Block =
    Block(
      defaultHeader
        .copy(
          parentHash = BlockHash(parent),
          difficulty = Difficulty(difficulty),
          number = BlockNumber(number),
          extraData = salt
        ),
      BlockBody(Nil, ommers)
    )

  def getChain(from: BigInt, to: BigInt, parent: ByteString = randomHash(), difficulty: BigInt = 100): List[Block] =
    if from > to then Nil
    else
      val block = getBlock(number = from, difficulty = difficulty, parent = parent)
      block :: getChain(from + 1, to, block.header.hash.value, difficulty)

  def getChainNel(
      from: BigInt,
      to: BigInt,
      parent: ByteString = randomHash(),
      difficulty: BigInt = 100
  ): NonEmptyList[Block] =
    NonEmptyList.fromListUnsafe(getChain(from, to, parent, difficulty))

  def getChainHeaders(from: BigInt, to: BigInt, parent: ByteString = randomHash()): List[BlockHeader] =
    getChain(from, to, parent).map(_.header)

  def getChainHeadersNel(from: BigInt, to: BigInt, parent: ByteString = randomHash()): NonEmptyList[BlockHeader] =
    NonEmptyList.fromListUnsafe(getChainHeaders(from, to, parent))

  val receipts: Seq[Receipt] = Seq(LegacyReceipt.withHashOutcome(randomHash(), 50000, BloomFilter(randomHash()), Nil))

  val currentWeight: ChainWeight = ChainWeight.totalDifficultyOnly(99999)

  val bestNum: BigInt = BigInt(5)

  val bestBlock: Block = getBlock(bestNum, currentWeight.totalDifficulty.value / 2)

  val execError: ValidationAfterExecError = ValidationAfterExecError("error")

  object FailHeaderValidation extends Mocks.MockValidatorsAlwaysSucceed:
    override val blockHeaderValidator: BlockHeaderValidator = new BlockHeaderValidator:
      override def validate(
          blockHeader: BlockHeader,
          getBlockHeaderByHash: GetBlockHeaderByHash
      )(implicit blockchainConfig: BlockchainConfig): Either[BlockHeaderError, BlockHeaderValid] = Left(
        HeaderParentNotFoundError
      )

      override def validateHeaderOnly(blockHeader: BlockHeader)(implicit
          blockchainConfig: BlockchainConfig
      ): Either[BlockHeaderError, BlockHeaderValid] =
        Left(HeaderParentNotFoundError)

  object NotFailAfterExecValidation extends Mocks.MockValidatorsAlwaysSucceed:
    override def validateBlockAfterExecution(
        block: Block,
        stateRootHash: ByteString,
        receipts: Seq[Receipt],
        gasUsed: BigInt
    )(implicit blockchainConfig: BlockchainConfig): Either[BlockExecutionError, BlockExecutionSuccess] = Right(
      BlockExecutionSuccess
    )

  lazy val failConsensus: ConsensusAdapter = mkConsensus(validators = FailHeaderValidation)

  lazy val blockImportNotFailingAfterExecValidation: ConsensusAdapter =
    val testMining = mining.withValidators(NotFailAfterExecValidation).withVM(new Mocks.MockVM())
    val blockValidation = new BlockValidation(testMining, blockchainReader, blockQueue)
    val consensus = new ConsensusImpl(
      blockchainReader,
      blockchainWriter,
      new BlockExecution(
        blockchain,
        blockchainReader,
        blockchainWriter,
        storagesInstance.storages.evmCodeStorage,
        testMining.blockPreparator,
        blockValidation
      ):
        // Stubs the staged variant: executeAndValidateBlocks calls it directly (it commits the staged state together
        // with the block), executeAndValidateBlockFull delegates to it, and executeAndValidateBlock to that, so every
        // entry point skips execution here. WI-10 needs the block access list it returns.
        override protected[ledger] def executeAndValidateStaged(
            block: Block,
            alreadyValidated: Boolean,
            staged: StagedBlockState
        )(implicit
            blockchainConfig: BlockchainConfig
        ): Either[BlockExecutionError, (Seq[Receipt], Seq[ByteString], Option[BlockAccessList])] =
          val emptyWorld = InMemoryWorldStateProxy(
            storagesInstance.storages.evmCodeStorage,
            scratchState,
            (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
            blockchainConfig.accountStartNonce,
            ByteString(MerklePatriciaTrie.EmptyRootHash),
            noEmptyAccounts = false,
            ethCompatibleStorage = true
          )
          Right((BlockResult(emptyWorld).receipts, Nil, None))
    )
    new ConsensusAdapter(
      consensus,
      blockchainReader,
      blockQueue,
      blockValidation,
      // Using the global IORuntime is appropriate here because, in test scenarios,
      // validation operations do not require a custom runtime with specific threading characteristics.
      // Tests are typically run in isolation, so contention and performance concerns are minimal.
      ioRuntime
    )

// SCALA 3 MIGRATION: Cannot use self-type constraint with anonymous instantiation in Scala 3.
// The implementing class must extend MockFactory and create mocks as lazy vals.
trait MockBlockchain:
  self: TestSetupWithVmAndValidators =>

  // These will be implemented by mixing in concrete implementations from test class
  // The test class (which extends MockFactory) will provide these
  def mockBlockchainReader: BlockchainReader
  def mockBlockchainWriter: BlockchainWriter
  def mockBlockchain: BlockchainImpl
  def mockBlockQueue: BlockQueue

  // + cake overrides
  final override lazy val blockchainReader: BlockchainReader = mockBlockchainReader
  final override lazy val blockchainWriter: BlockchainWriter = mockBlockchainWriter
  final override lazy val blockchain: BlockchainImpl = mockBlockchain
  final override lazy val blockQueue: BlockQueue = mockBlockQueue
  // - cake overrides

  // Helper methods - must be implemented in subclass that has MockFactory context
  def setBlockExists(block: Block, inChain: Boolean, inQueue: Boolean): Any
  def setBestBlock(block: Block): Any
  def setBestBlockNumber(num: BigInt): Any
  def setChainWeightForBlock(block: Block, weight: ChainWeight): Any
  def setChainWeightByHash(hash: ByteString, weight: ChainWeight): Any
  def expectBlockSaved(block: Block, receipts: Seq[Receipt], weight: ChainWeight, saveAsBestBlock: Boolean): Any
  def setHeaderInChain(hash: ByteString, result: Boolean = true): Any
  def setBlockByNumber(number: BigInt, block: Option[Block]): Any
  def setGenesisHeader(header: BlockHeader): Unit

trait EphemBlockchain extends TestSetupWithVmAndValidators:
  override lazy val blockQueue: BlockQueue = BlockQueue(blockchainReader, SyncConfig(Config.config))

  /** Its state is the empty one, so that a node can hold it: the execution of these blocks is a mock. */
  override def getBlock(
      number: BigInt,
      difficulty: BigInt,
      parent: ByteString,
      salt: ByteString,
      ommers: Seq[BlockHeader]
  ): Block =
    val block = super.getBlock(number, difficulty, parent, salt, ommers)
    block.copy(header = block.header.copy(stateRoot = TrieRoot(BlockHeader.EmptyMpt)))

  def blockImportWithMockedBlockExecution(blockExecutionMock: BlockExecution): ConsensusAdapter =
    mkConsensus(blockExecutionOpt = Some(blockExecutionMock))

trait OmmersTestSetup extends EphemBlockchain:
  object OmmerValidation extends Mocks.MockValidatorsAlwaysSucceed:
    override val ommersValidator: OmmersValidator =
      new StdOmmersValidator(blockHeaderValidator)

  override def blockImportWithMockedBlockExecution(blockExecutionMock: BlockExecution): ConsensusAdapter =
    mkConsensus(validators = OmmerValidation, blockExecutionOpt = Some(blockExecutionMock))
