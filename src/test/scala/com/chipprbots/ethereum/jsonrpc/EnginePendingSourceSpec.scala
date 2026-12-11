package com.chipprbots.ethereum.jsonrpc

import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.engine.EngineApiService
import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.ledger.*
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException
import com.chipprbots.ethereum.testing.EngineTestChain
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.NetworkType

/** B-624: the pending block of an Engine-API node ([[EnginePendingSource]]), go-ethereum >= 1.14's `Miner.getPending`
  * (miner/miner.go) and `pendingTTL` (miner/pending.go): built on the head by the Engine API's proposer path with the
  * pending parameters `getPending` gives `generateWork` (timestamp max(now, parent + 1), the pending fee recipient,
  * zero randao, empty withdrawals from Shanghai, no beacon root, the parent's slot + 1 from Amsterdam), the pool's
  * transactions applied, its state the one the `pending` tag's state readers read, kept for 2 s or until the head
  * moves.
  */
// scalastyle:off magic.number
class EnginePendingSourceSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private val ShanghaiTs: Long = 9999999994L // test application.conf
  private val CancunTs: Long = 9999999995L // test application.conf: Cancun, not Prague
  private val AmsterdamTs: Long = 10000000003L // declared on a copy below
  private val zero32 = ByteString(new Array[Byte](32))

  private val testConfig: BlockchainConfig = EngineTestChain.config
  private val amsterdamConfig: BlockchainConfig =
    testConfig.copy(forkTimestamps = testConfig.forkTimestamps.copy(amsterdamTimestamp = Some(AmsterdamTs)))

  private val feeRecipient: Address = Address(ByteString(Array.fill(20)(0x77.toByte)))

  /** A chain of one block (`genesisTimestamp`, `genesisExtraFields`), a pool the test fills, an Engine API service over
    * the real block execution, and the source over it with a clock and a ttl clock the test sets.
    */
  abstract private class Setup(
      genesisTimestamp: Long,
      genesisExtraFields: HeaderExtraFields,
      genesisDifficulty: Difficulty = Difficulty.Zero,
      terminalTotalDifficulty: Option[BigInt] = None,
      // an ETH chain (no ECIP-1111 treasury to pay): the proof-of-work block reward is paid only on these
      eth: Boolean = false
  ) extends EphemBlockchainTestSetup:

    implicit override def blockchainConfig: BlockchainConfig =
      val config = EngineTestChain
        .withEthForks(initBlockchainConfig)
        .copy(networkType = com.chipprbots.ethereum.utils.NetworkType.ETH)
        .withUpdatedForkBlocks(
          _.copy(
            londonBlockNumber = BigInt(1),
            olympiaGasLimitElasticity = Some(BaseFeeCalculator.ElasticityMultiplier)
          )
        )
        .copy(terminalTotalDifficulty = terminalTotalDifficulty)
      // On ETH the fee market is London's (spec 032 FR-008), at the block Olympia takes on ETC.
      if eth then
        config.copy(networkType = NetworkType.ETH).withUpdatedForkBlocks(_.copy(londonBlockNumber = BigInt(1)))
      else config

    override lazy val vm: VMImpl = new VMImpl
    override lazy val validators: com.chipprbots.ethereum.consensus.validators.Validators = powValidators
    override lazy val blockQueue: BlockQueue = BlockQueue(blockchainReader, syncConfig)
    override lazy val blockValidation = new BlockValidation(mining, blockchainReader, blockQueue)

    lazy val blockExec = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      blockValidation
    )

    val poolContents: AtomicReference[Seq[(SignedTransaction, Long)]] = new AtomicReference(Nil)

    lazy val pendingTxManager: org.apache.pekko.actor.typed.ActorRef[PendingTransactionsManager.Command] =
      classicSystem.spawn(
        Behaviors.receiveMessage[PendingTransactionsManager.Command] {
          case PendingTransactionsManager.GetPendingTransactionsReq(replyTo) =>
            val entries = poolContents.get().flatMap { case (stx, arrival) =>
              SignedTransactionWithSender.getSignedTransactions(Seq(stx), Timestamp.Zero).map { withSender =>
                PendingTransactionsManager.PendingTransaction(withSender, arrival)
              }
            }
            replyTo ! PendingTransactionsManager.PendingTransactionsResponse(entries, Map.empty)
            Behaviors.same
          case _ => Behaviors.same
        },
        s"ptm-engine-pending-${java.util.UUID.randomUUID()}"
      )

    implicit lazy val typedScheduler: org.apache.pekko.actor.typed.Scheduler = classicSystem.toTyped.scheduler

    lazy val engineApi = new EngineApiService(
      blockchainReader,
      blockchainWriter,
      blockExec,
      new ForkChoiceManager(blockchainReader, blockchainWriter),
      Some(pendingTxManager)
    )(using blockchainConfig, typedScheduler)

    /** The clock's second the pending timestamp is read from, and the clock of the ttl. */
    @volatile var epoch: Long = genesisTimestamp + 1
    @volatile var nanos: Long = 0L

    lazy val source: EnginePendingSource = new EnginePendingSource(
      blockchainReader,
      engineApi,
      () => feeRecipient,
      blockchainConfig,
      IORuntime.global,
      nanoTime = () => nanos,
      epochSecond = () => epoch
    )

    private val random = new SecureRandom()
    val to: Address = Address(ByteString(Array.fill(20)(0x16.toByte)))
    val bob: AsymmetricCipherKeyPair = crypto.generateKeyPair(random)
    val bobAddress: Address = Address(crypto.kec256(crypto.pubKeyFromKeyPair(bob)))

    // Unprotected (pre-EIP-155) signature: the test config activates EIP-155 far above block 1.
    def transfer(nonce: BigInt): SignedTransaction =
      SignedTransaction.sign(
        LegacyTransaction(nonce, GasPrice(BigInt("30000000000")), GasAmount(21000), Some(to), 1, ByteString.empty),
        bob,
        None
      )

    private val genesisStateRoot: ByteString =
      val world = InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        blockchain.getBackingMptStorage(0),
        (n: BigInt) => blockchainReader.getBlockHeaderByNumber(n).map(_.hash.value),
        UInt256.Zero,
        ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash),
        noEmptyAccounts = false,
        ethCompatibleStorage = true
      )
      InMemoryWorldStateProxy
        .persistStateAndWriteCode(
          world.saveAccount(bobAddress, Account(balance = UInt256(BigInt("1000000000000000000"))))
        )
        .stateRootHash

    val genesisHeader: BlockHeader = BlockHeader(
      parentHash = BlockHash(zero32),
      ommersHash = BlockHash(BlockHeader.EmptyOmmers),
      beneficiary = ByteString(new Array[Byte](20)),
      stateRoot = TrieRoot(genesisStateRoot),
      transactionsRoot = TrieRoot(BlockHeader.EmptyMpt),
      receiptsRoot = TrieRoot(BlockHeader.EmptyMpt),
      logsBloom = BloomFilter.Empty,
      difficulty = genesisDifficulty,
      number = BlockNumber(0),
      gasLimit = GasAmount(30_000_000),
      gasUsed = GasAmount(0),
      unixTimestamp = Timestamp(genesisTimestamp),
      extraData = ByteString.empty,
      mixHash = BlockHash(zero32),
      nonce = ByteString(new Array[Byte](8)),
      extraFields = genesisExtraFields
    )

    blockchainWriter.storeBlock(Block(genesisHeader, BlockBody(Nil, Nil))).commit()
    blockchainWriter.storeReceipts(genesisHeader.hash, Nil).commit()
    blockchainWriter.storeChainWeight(genesisHeader.hash, ChainWeight.zero).commit()
    // the best block by hash as well as number: the source builds on `getBestBlock`, which reads the hash
    // (an engine payload build names its parent by hash and needs neither)
    storagesInstance.storages.appStateStorage
      .putBestBlockInfo(com.chipprbots.ethereum.domain.appstate.BlockInfo(genesisHeader.hash.value, 0))
      .commit()

    /** The head moves to an empty child of the genesis on the genesis' state. */
    def moveHead(): BlockHeader =
      val child = genesisHeader.copy(
        parentHash = genesisHeader.hash,
        number = BlockNumber(1),
        unixTimestamp = Timestamp(genesisTimestamp + 1)
      )
      blockchainWriter.save(Block(child, BlockBody(Nil, Nil)), Nil, ChainWeight.zero, true)
      child

    /** The pending block now ([[PendingSource.pending]], which keeps the source's caching); with none, the build is
      * made again through `template` so the failure names why (a `Left`) or what it raised.
      */
    def pendingNow(): PendingBlockAndState =
      source.pending().getOrElse {
        source.template.attempt.unsafeRunSync()(using IORuntime.global) match
          case Right(Right(block)) => fail(s"pending() answered none, and a build then gave block $block")
          case Right(Left(why))    => fail(s"no pending block: $why")
          case Left(raised)        => fail(s"no pending block: the build raised $raised", raised)
      }

  /** Cancun genesis: the pending block is a Cancun block (Prague is three seconds later). */
  private class CancunSetup
      extends Setup(
        CancunTs,
        HefPostCancun(
          baseFee = BaseFeeCalculator.InitialBaseFee,
          withdrawalsRoot = BlockHeader.EmptyMpt,
          blobGasUsed = BigInt(0),
          excessBlobGas = BigInt(0),
          parentBeaconBlockRoot = zero32
        )
      )

  /** A chain before the merge: a genesis with a difficulty, before London and Shanghai, on the test chain, which
    * declares no terminal total difficulty (or `ttd`) and no merge netsplit block.
    */
  private val PreMergeTs: Long = 1000L
  private class PreMergeSetup(ttd: Option[BigInt] = None)
      extends Setup(PreMergeTs, HefEmpty, Difficulty(BigInt(131072)), ttd, eth = true)

  "The Engine-API pending block source" should {

    "build the block above the head, with go-ethereum's pending header fields" taggedAs (
      UnitTest,
      RPCTest
    ) in new CancunSetup:
      val block: Block = pendingNow().pendingBlock.block
      block.header.number shouldBe BlockNumber(1)
      block.header.parentHash shouldBe genesisHeader.hash
      block.header.unixTimestamp shouldBe Timestamp(CancunTs + 1)
      // PendingFeeRecipient, zero randao, no PoW difficulty
      Address(block.header.beneficiary) shouldBe feeRecipient
      block.header.mixHash.value shouldBe zero32
      block.header.difficulty shouldBe Difficulty.Zero
      // Shanghai on: an empty withdrawal list, and its root
      block.body.withdrawals shouldBe Some(Nil)
      block.header.withdrawalsRoot shouldBe Some(BlockHeader.EmptyMpt)
      // Cancun: go-ethereum passes no beacon root; this node's Cancun header carries the zero hash in its place
      block.header.parentBeaconBlockRoot.map(_.value) shouldBe Some(zero32)
      block.header.baseFee shouldBe Some(BaseFeeCalculator.calcBaseFee(genesisHeader, blockchainConfig))
      // miner.ExtraData: the source's default is what mining.conf ships
      block.header.extraData shouldBe ByteString("fukuii".getBytes)

    "carry the node's mining.header-extra-data, go-ethereum's miner.ExtraData (B-631)" taggedAs (
      UnitTest,
      RPCTest
    ) in new CancunSetup:
      val configured: EnginePendingSource = new EnginePendingSource(
        blockchainReader,
        engineApi,
        () => feeRecipient,
        blockchainConfig,
        IORuntime.global,
        extraData = ByteString("my-pool".getBytes),
        epochSecond = () => epoch
      )
      configured.pending().map(_.pendingBlock.block.header.extraData) shouldBe Some(ByteString("my-pool".getBytes))

    "be no block when not even the empty block can be executed (go-ethereum's getPending answers nil)" taggedAs (
      UnitTest,
      RPCTest
    ) in new CancunSetup:
      // a Prague block on a genesis without the EIP-7002 / EIP-7251 predeploys: every block there is invalid
      epoch = 9999999998L
      poolContents.set(Seq(transfer(0) -> 1L))
      source.pending() shouldBe None
      source.template.unsafeRunSync()(using IORuntime.global) shouldBe
        Left("the pending block on block 0 could not be executed")

    "before the merge, be ethash's block: its difficulty, and the block reward paid to its coinbase (B-629)" taggedAs (
      UnitTest,
      RPCTest
    ) in new PreMergeSetup():
      epoch = PreMergeTs + 10
      blockchainConfig.isPostMerge(BigInt(1), Timestamp(epoch)) shouldBe false
      val built: PendingBlockAndState = pendingNow()
      val header: BlockHeader = built.pendingBlock.block.header
      header.difficulty shouldBe com.chipprbots.ethereum.consensus.difficulty.DifficultyCalculator
        .calculateDifficulty(BigInt(1), Timestamp(epoch), genesisHeader)(using blockchainConfig)
      header.difficulty should not be Difficulty.Zero
      // London (the olympia block on this chain) from block 1: the base fee, and nothing of Shanghai or Cancun
      header.extraFields shouldBe HefPostOlympia(BaseFeeCalculator.calcBaseFee(genesisHeader, blockchainConfig))
      built.pendingBlock.block.body.withdrawals shouldBe None
      built.pendingBlock.block.body.uncleNodesList shouldBe empty
      // ethash's Finalize: the test chain's first-era reward, go-ethereum's FrontierBlockReward (5 ether)
      built.worldState.getAccount(feeRecipient).map(_.balance) shouldBe
        Some(UInt256(BigInt("5000000000000000000")))
      built.worldState.stateRootHash shouldBe header.stateRoot.value

    "after the merge by the configuration (terminal total difficulty 0), be a proof-of-stake block (B-629)" taggedAs (
      UnitTest,
      RPCTest
    ) in new PreMergeSetup(ttd = Some(BigInt(0))):
      epoch = PreMergeTs + 10
      val built: PendingBlockAndState = pendingNow()
      built.pendingBlock.block.header.difficulty shouldBe Difficulty.Zero
      built.worldState.getAccount(feeRecipient) shouldBe None

    "take the clock's second, or the head's + 1 when the clock is not past it" taggedAs (
      UnitTest,
      RPCTest
    ) in new CancunSetup:
      epoch = 1000L // behind the head
      pendingNow().pendingBlock.block.header.unixTimestamp shouldBe Timestamp(CancunTs + 1)

    "apply the pool's transactions, and give the state readers the world after them" taggedAs (
      UnitTest,
      RPCTest
    ) in new CancunSetup:
      val tx: SignedTransaction = transfer(0)
      poolContents.set(Seq(tx -> 1L))

      val built: PendingBlockAndState = pendingNow()
      built.pendingBlock.block.body.transactionList shouldBe Seq(tx)
      built.pendingBlock.receipts should have size 1
      built.worldState.getAccount(to).map(_.balance) shouldBe Some(UInt256(1))
      built.worldState.getAccount(bobAddress).map(_.nonce) shouldBe Some(UInt256(1))
      built.worldState.stateRootHash shouldBe built.pendingBlock.block.header.stateRoot.value

      // and so does the `pending` tag of a state reader (geth `StateAndHeaderByNumber`)
      val reader: BlockchainReader = blockchainReader
      val resolver: ResolveHeader = new ResolveHeader:
        def blockchainReader: BlockchainReader = reader
        protected def pendingSource: PendingSource = source
      val resolved: ResolvedHeader = resolver.resolveHeader(BlockParam.Pending).getOrElse(fail("not resolved"))
      resolved.header.number shouldBe BlockNumber(1)
      resolved.pendingState.flatMap(_.getAccount(to)).map(_.balance) shouldBe Some(UInt256(1))

    "write nothing of its state to the node store" taggedAs (UnitTest, RPCTest) in new CancunSetup:
      poolContents.set(Seq(transfer(0) -> 1L))
      val root: ByteString = pendingNow().pendingBlock.block.header.stateRoot.value
      val fromStore: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        blockchain.getReadOnlyMptStorage(),
        (n: BigInt) => blockchainReader.getBlockHeaderByNumber(n).map(_.hash.value),
        UInt256.Zero,
        root,
        noEmptyAccounts = false,
        ethCompatibleStorage = true
      )
      an[MPTException] should be thrownBy fromStore.getAccount(to)

    "serve one block for 2 s, and build it again after" taggedAs (UnitTest, RPCTest) in new CancunSetup:
      val first: Block = pendingNow().pendingBlock.block
      epoch = CancunTs + 2
      nanos = 1.second.toNanos
      pendingNow().pendingBlock.block shouldBe first

      nanos = 2.seconds.toNanos + 1
      val second: Block = pendingNow().pendingBlock.block
      second.header.unixTimestamp shouldBe Timestamp(CancunTs + 2)
      second.header.number shouldBe BlockNumber(1)

    "build it again on the new head when the head moves" taggedAs (UnitTest, RPCTest) in new CancunSetup:
      pendingNow().pendingBlock.block.header.number shouldBe BlockNumber(1)
      val head: BlockHeader = moveHead()
      source.peek() shouldBe None
      val next: Block = pendingNow().pendingBlock.block
      next.header.number shouldBe BlockNumber(2)
      next.header.parentHash shouldBe head.hash
  }

  "The pending block's attributes" should {

    val parisParent: BlockHeader = BlockHeader(
      parentHash = BlockHash(zero32),
      ommersHash = BlockHash(BlockHeader.EmptyOmmers),
      beneficiary = ByteString(new Array[Byte](20)),
      stateRoot = TrieRoot(BlockHeader.EmptyMpt),
      transactionsRoot = TrieRoot(BlockHeader.EmptyMpt),
      receiptsRoot = TrieRoot(BlockHeader.EmptyMpt),
      logsBloom = BloomFilter.Empty,
      difficulty = Difficulty.Zero,
      number = BlockNumber(10),
      gasLimit = GasAmount(30_000_000),
      gasUsed = GasAmount(0),
      unixTimestamp = Timestamp(1000L),
      extraData = ByteString.empty,
      mixHash = BlockHash(zero32),
      nonce = ByteString(new Array[Byte](8)),
      extraFields = HefPostOlympia(BaseFeeCalculator.InitialBaseFee)
    )

    "take max(now, parent + 1) as the timestamp" taggedAs (UnitTest, RPCTest) in {
      given BlockchainConfig = testConfig
      EnginePendingSource.attributesOn(parisParent, 5000L, feeRecipient).timestamp shouldBe 5000L
      EnginePendingSource.attributesOn(parisParent, 1000L, feeRecipient).timestamp shouldBe 1001L
      EnginePendingSource.attributesOn(parisParent, 10L, feeRecipient).timestamp shouldBe 1001L
    }

    "read every fork at that timestamp: no withdrawals before Shanghai, an empty list from it" taggedAs (
      UnitTest,
      RPCTest
    ) in {
      given BlockchainConfig = testConfig
      val paris = EnginePendingSource.attributesOn(parisParent, 2000L, feeRecipient)
      paris.withdrawals shouldBe None
      paris.slotNumber shouldBe None
      paris.prevRandao shouldBe zero32
      paris.suggestedFeeRecipient shouldBe feeRecipient
      paris.targetGasLimit shouldBe None
      EnginePendingSource.attributesOn(parisParent, ShanghaiTs, feeRecipient).withdrawals shouldBe Some(Nil)
      // go-ethereum `beaconRoot: nil`, at every fork
      EnginePendingSource.attributesOn(parisParent, CancunTs, feeRecipient).parentBeaconBlockRoot shouldBe None
    }

    "name the parent's slot + 1 from Amsterdam on, and slot 0 above a parent without one" taggedAs (
      UnitTest,
      RPCTest
    ) in {
      given BlockchainConfig = amsterdamConfig
      EnginePendingSource.attributesOn(parisParent, AmsterdamTs - 1, feeRecipient).slotNumber shouldBe None
      EnginePendingSource.attributesOn(parisParent, AmsterdamTs, feeRecipient).slotNumber shouldBe Some(BigInt(0))
      val amsterdamParent = parisParent.copy(
        unixTimestamp = Timestamp(AmsterdamTs),
        extraFields = HefPostAmsterdam(
          BaseFeeCalculator.InitialBaseFee,
          BlockHeader.EmptyMpt,
          BigInt(0),
          BigInt(0),
          zero32,
          requestsHash = zero32,
          blockAccessListHash = zero32,
          slotNumber = BigInt(41)
        )
      )
      EnginePendingSource.attributesOn(amsterdamParent, AmsterdamTs, feeRecipient).slotNumber shouldBe Some(BigInt(42))
    }

    "pay the operator's etherbase, or the zero address when none was chosen" taggedAs (UnitTest, RPCTest) in {
      EnginePendingSource.pendingFeeRecipient(Some(feeRecipient)) shouldBe feeRecipient
      EnginePendingSource.pendingFeeRecipient(None) shouldBe Address(0)
    }
  }
