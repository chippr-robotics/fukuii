package com.chipprbots.ethereum.stratum.job

import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString

import com.typesafe.config.ConfigFactory
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImportResult
import com.chipprbots.ethereum.consensus.blocks.BlockTimestampProvider
import com.chipprbots.ethereum.consensus.mining.MiningConfig
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGeneratorImpl
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.crypto.keyPairFromPrvKey
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.BlockchainConfig

/** A Mordor node for the stratum job specs (spec 031 S2), as `PowBlockImportParitySpec` builds one: the shipped Mordor
  * config, the real proof-of-work block generator at a fixed clock, and block import with every proof-of-work header
  * rule but the Ethash seal (`Protocol.MockedPow`): no test can find a real seal for a fresh header.
  */
// scalastyle:off magic.number
class StratumTestChain extends EphemBlockchainTestSetup:
  import StratumTestChain.*

  implicit override lazy val blockchainConfig: BlockchainConfig = StratumTestChain.mordor
  override lazy val validators: ValidatorsExecutor = ValidatorsExecutor(Protocol.MockedPow)
  override lazy val miningConfig: MiningConfig =
    buildMiningConfig().copy(
      headerExtraData = ByteString("spec 031 S2"),
      gasLimitTarget = GasLimit,
      coinbase = Etherbase
    )

  /** The generator's clock, a block time after the parent. */
  val clock: FixedClock = new FixedClock(ParentTimestamp + BlockTime)

  override lazy val mining: TestMining =
    val mockedSeal = buildTestMining().withValidators(validators).withVM(vm)
    mockedSeal.withBlockGenerator(mockedSeal.blockGenerator.withBlockTimestampProvider(clock))

  /** The node's own generator, as `NodeBuilder` makes it for `Protocol.PoW`. */
  def nodeGenerator: PoWBlockGeneratorImpl = mining.blockGenerator match
    case generator: PoWBlockGeneratorImpl => generator
    case other                            => throw new IllegalStateException(s"not the PoW generator: $other")

  /** Saves block `number` as the best block, its state holding the funded sender. */
  def saveParent(number: BigInt = ParentNumber): Block =
    val world = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      blockchain.getBackingMptStorage(-1),
      (n: BigInt) => blockchainReader.getBlockHeaderByNumber(n).map(_.hash.value),
      blockchainConfig.accountStartNonce,
      ByteString(MerklePatriciaTrie.EmptyRootHash),
      noEmptyAccounts = false,
      ethCompatibleStorage = blockchainConfig.ethCompatibleStorage
    ).saveAccount(Sender, Account(nonce = blockchainConfig.accountStartNonce, balance = UInt256(SenderFunds)))
    val header = Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(number),
      beneficiary = Address(0xba5e).bytes,
      stateRoot = TrieRoot(InMemoryWorldStateProxy.persistState(world).stateRootHash),
      difficulty = Difficulty(ParentDifficulty),
      gasLimit = GasAmount(GasLimit),
      gasUsed = GasAmount.Zero,
      unixTimestamp = Timestamp(ParentTimestamp),
      extraFields = BlockHeader.HeaderExtraFields.HefEmpty
    )
    val block = Block(header, BlockBody.empty)
    blockchainWriter.save(block, Nil, ChainWeight.totalDifficultyOnly(ParentDifficulty), saveAsBestBlock = true)
    block

  /** A value transfer from the funded sender. */
  def transfer(nonce: BigInt): SignedTransaction =
    sign(LegacyTransaction(nonce, GasPrice(Gwei * 2), GasAmount(21_000), Some(Recipient), Gwei, ByteString.empty))

  /** A contract creation whose init code stores COINBASE (0x41) in slot 0: its state depends on the coinbase beyond the
    * fee and reward credits (research R-03).
    */
  def storeCoinbase(nonce: BigInt): SignedTransaction =
    sign(LegacyTransaction(nonce, GasPrice(Gwei * 2), GasAmount(150_000), None, 0, StoreCoinbaseInit))

  private def sign(tx: LegacyTransaction): SignedTransaction =
    SignedTransaction.sign(tx, senderKeyPair, Some(blockchainConfig.chainId.value))

  /** `block` with a made-up seal: the mocked seal rules take any. */
  def withSeal(block: Block): Block =
    block.copy(header = block.header.copy(nonce = SealNonce, mixHash = BlockHash(SealMixHash)))

  /** Block import's path for a mined block (`ConsensusAdapter.evaluateBranchBlock`). */
  def importBlock(block: Block): BlockImportResult =
    consensusAdapter.evaluateBranchBlock(block).unsafeRunSync()

object StratumTestChain:

  val mordor: BlockchainConfig =
    BlockchainConfig.fromRawConfig(ConfigFactory.load().getConfig("fukuii.blockchains.mordor"))

  /** Mordor block 14,999,998: after Spiral (EIP-3651's warm coinbase), before any fee market. */
  val ParentNumber: BigInt = BigInt(14_999_998)
  val ParentTimestamp: Long = 1_500_000_000L
  val BlockTime: Long = 13L
  val ParentDifficulty: BigInt = BigInt(1_000_000)
  val GasLimit: BigInt = BigInt(8_000_000)
  val Gwei: BigInt = BigInt(1_000_000_000)
  val SenderFunds: BigInt = BigInt(10).pow(19)

  // hive's well-known funded key, 0xa94f5374fce5edbc8e2a8697c15331677e6ebf0b
  val senderKeyPair: AsymmetricCipherKeyPair =
    keyPairFromPrvKey(Hex.decode("45a915e4d060149eb4365960e6a7a45f334393093061116b197e3240065ff2d8"))
  val Sender: Address = Address(senderKeyPair)
  val Recipient: Address = Address(0x5151)
  val Etherbase: Address = Address(0xe7e7)
  val SoloA: Address = Address(0xa11ce)
  val SoloB: Address = Address(0xb0b)

  val SealNonce: ByteString = ByteString(Hex.decode("0102030405060708"))
  val SealMixHash: ByteString = ByteString(Hex.decode("11" * 32))

  // COINBASE PUSH1 0 SSTORE STOP
  val StoreCoinbaseInit: ByteString = ByteString(Hex.decode("4160005500"))

  final class FixedClock(@volatile var now: Long) extends BlockTimestampProvider:
    override def getEpochSecond: Long = now

  /** A pool that holds `txs`, all from the funded sender. */
  def pool(txs: Seq[SignedTransaction]): Behavior[PendingTransactionsManager.Command] =
    Behaviors.receiveMessage {
      case PendingTransactionsManager.GetPendingTransactionsReq(replyTo) =>
        replyTo ! PendingTransactionsManager.PendingTransactionsResponse(
          txs.map(tx => PendingTransactionsManager.PendingTransaction(SignedTransactionWithSender(tx, Sender), 0L))
        )
        Behaviors.same
      case _ => Behaviors.same
    }

  /** An ommers pool with none. */
  val noOmmers: Behavior[OmmersPool.Command] =
    Behaviors.receiveMessage {
      case OmmersPool.GetOmmers(_, replyTo) =>
        replyTo ! OmmersPool.Ommers(Nil)
        Behaviors.same
      case _ => Behaviors.same
    }
