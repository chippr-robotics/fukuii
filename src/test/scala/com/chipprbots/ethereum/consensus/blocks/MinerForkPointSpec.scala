package com.chipprbots.ethereum.consensus.blocks

import org.apache.pekko.util.ByteString

import com.typesafe.config.ConfigFactory
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImportResult
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImportedToTop
import com.chipprbots.ethereum.consensus.mining.MiningConfig
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation

/** B-706: the proof-of-work miner selects its ommers and its gas limit at the template's own (number, timestamp),
  * chosen before either runs, by calling block import's code (`.claude/agent-protocols/proposer-import-parity.md`).
  *
  *   - Ommers: import's ommers check (`StdOmmersValidator`, through `ValidatorsExecutor`) judges each ommer under its
  *     own (number, timestamp) against its own parent (spec 032 Q6, Olympia Zero ECIP rule 9). The miner keeps exactly
  *     the offered ommers import accepts, so an Olympia Zero activated by timestamp moves its choice at the ommers' own
  *     boundary: one second before it an ommer without the base fee field, from it one with the field.
  *   - Gas limit: the parent limit the child moves from is import's (`BlockchainConfig.gasLimitParentFor`), scaled by
  *     the fee market's elasticity where it activates between parent and child. On Olympia Zero the multiplier is 1; on
  *     ETH's London block it is 2, and a block mined there was invalid before (the miner moved from the unscaled
  *     limit).
  *
  * Every mined block is checked against import's header rules and imported through `ConsensusAdapter`, as
  * `PowBlockImportParitySpec` does; the header rules are the PoW validator's without the Ethash seal.
  */
// scalastyle:off magic.number
class MinerForkPointSpec extends AnyFlatSpec with Matchers:

  private lazy val shippedRoot = ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()
  private def shipped(name: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(shippedRoot.getConfig(s"fukuii.blockchains.$name"))

  private val GrandparentTimestamp = 1_500_000_000L
  private val BlockTime = 13L

  /** Olympia Zero's activation time: after the parent (grandparent + 13), before a template 13 s later. */
  private val T = GrandparentTimestamp + 20

  private val GasLimit = BigInt(8_000_000)
  private val Miner: Address = Address(0xa11ce)
  private val SealNonce: ByteString = ByteString(Hex.decode("0102030405060708"))
  private val SealMixHash: ByteString = ByteString(Hex.decode("11" * 32))

  /** Mordor with Olympia Zero at timestamp T. */
  private lazy val mordorZeroAtT: BlockchainConfig =
    val mordor = shipped("mordor")
    val schedule = EtcForkSchedule(wasp = Some(ForkActivation.AtTimestamp(T)))
    EtcForkSchedule.validate(schedule, mordor.networkType)
    mordor.copy(etcForkSchedule = schedule)

  final private class FixedClock(var now: Long) extends BlockTimestampProvider:
    override def getEpochSecond: Long = now

  private class Chain(config: BlockchainConfig) extends EphemBlockchainTestSetup:
    implicit override lazy val blockchainConfig: BlockchainConfig = config
    override lazy val validators: ValidatorsExecutor = ValidatorsExecutor(Protocol.MockedPow)
    override lazy val miningConfig: MiningConfig =
      buildMiningConfig().copy(gasLimitTarget = GasLimit, coinbase = Miner)

    val clock = new FixedClock(GrandparentTimestamp)

    override lazy val mining: TestMining =
      val mockedSeal = buildTestMining().withValidators(validators).withVM(vm)
      mockedSeal.withBlockGenerator(mockedSeal.blockGenerator.withBlockTimestampProvider(clock))

    private def generator: PoWBlockGenerator = mining.blockGenerator match
      case pow: PoWBlockGenerator => pow
      case other                  => fail(s"not a PoW block generator: $other")

    /** Saves empty blocks `number - 7` to `number`, 13 s apart and ending at the grandparent's time, the last as the
      * best block: the ommers check walks the seven ancestors of the block being built, and refuses to judge ommers
      * where it does not hold them (B-283).
      */
    def saveGrandparent(number: BigInt): Block =
      (7 to 0 by -1)
        .foldLeft(Option.empty[Block]) { (previous, back) =>
          val header = Fixtures.Blocks.ValidBlock.header.copy(
            parentHash = previous.fold(Fixtures.Blocks.ValidBlock.header.parentHash)(_.hash),
            number = BlockNumber(number - back),
            stateRoot = TrieRoot(ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash)),
            difficulty = Difficulty(BigInt(1_000_000)),
            gasLimit = GasAmount(GasLimit),
            gasUsed = GasAmount.Zero,
            unixTimestamp = Timestamp(GrandparentTimestamp - BlockTime * back),
            ommersHash =
              BlockHash(ByteString(Hex.decode("1dcc4de8dec75d7aab85b567b6ccd41ad312451b948a7413f0a142fd40d49347"))),
            extraFields = HefEmpty
          )
          val block = Block(header, BlockBody.empty)
          val weight = ChainWeight.totalDifficultyOnly(header.difficulty.value * (8 - back))
          if previous.isEmpty then holdState(block, weight) else commitExecuted(block, weight)
          Some(block)
        }
        .get

    /** A sibling of `grandparent`'s child at `timestamp`, with the header fields `fields`, valid against its parent
      * except where `fields` are not the ones its own (number, timestamp) asks for.
      */
    def ommer(grandparent: Block, timestamp: Long, fields: HeaderExtraFields, tag: String): BlockHeader =
      val number = grandparent.number.value + 1
      grandparent.header.copy(
        parentHash = grandparent.hash,
        number = BlockNumber(number),
        beneficiary = Address(0x0de).bytes,
        unixTimestamp = Timestamp(timestamp),
        difficulty = mining.difficultyCalculator.calculateDifficulty(number, Timestamp(timestamp), grandparent.header),
        extraData = ByteString(tag),
        extraFields = fields
      )

    /** Builds the next block at the clock's second with the ommers offered, and seals it. */
    def mine(parent: Block, at: Long, ommers: Seq[BlockHeader] = Nil): Block =
      clock.now = at
      val pending = generator.generateBlock(parent, Nil, Miner, ommers, None).pendingBlock
      pending.block.copy(header = pending.block.header.copy(nonce = SealNonce, mixHash = BlockHash(SealMixHash)))

    def validateHeader(block: Block): Either[BlockHeaderError, BlockHeaderValid] =
      validators.blockHeaderValidator.validate(block.header, h => blockchainReader.getBlockHeaderByHash(BlockHash(h)))

    def importBlock(block: Block): BlockImportResult =
      consensusAdapter.evaluateBranchBlock(block).unsafeRunSync()

  private def importedOn(chain: Chain, block: Block): Unit =
    withClue(s"block ${block.number} header ${block.header}: ") {
      chain.validateHeader(block) shouldBe Right(BlockHeaderValid)
      chain.importBlock(block) shouldBe a[BlockImportedToTop]
    }

  /** Grandparent and parent before T; the four offered ommers are the parent's siblings at T - 1 and at T, each with
    * the header shape its own timestamp asks for and with the other.
    */
  private def straddling(chain: Chain): (Block, Seq[BlockHeader], Seq[BlockHeader]) =
    val grandparent = chain.saveGrandparent(BigInt(14_999_997))
    val parent = chain.mine(grandparent, GrandparentTimestamp + BlockTime)
    parent.header.extraFields shouldBe HefEmpty
    importedOn(chain, parent)
    val beforeT = chain.ommer(grandparent, T - 1, HefEmpty, "ommer T-1")
    val atT = chain.ommer(grandparent, T, HefPostOlympia(0), "ommer T")
    val beforeTWithField = chain.ommer(grandparent, T - 1, HefPostOlympia(0), "ommer T-1, field")
    val atTWithoutField = chain.ommer(grandparent, T, HefEmpty, "ommer T, no field")
    (parent, Seq(beforeTWithField, atTWithoutField, beforeT, atT), Seq(beforeT, atT))

  "The PoW miner on a timestamp-activated Olympia Zero" should "keep exactly the ommers import accepts, each judged at its own timestamp, and build a block import accepts" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val chain = new Chain(mordorZeroAtT)
    val (parent, offered, valid) = straddling(chain)
    val block = chain.mine(parent, GrandparentTimestamp + 2 * BlockTime, offered)
    block.header.unixTimestamp.toLong should be >= T
    // the template is past T: Olympia Zero's header
    block.header.extraFields shouldBe HefPostOlympia(0)
    // one second either side of T, the ommer's own header decides; the two with the other side's shape are left out
    block.body.uncleNodesList shouldBe valid
    // multiplier 1: the gas limit moves from the parent's own, unscaled
    block.header.gasLimit shouldBe GasAmount(GasLimit)
    importedOn(chain, block)
  }

  it should "keep the same ommers in a template one second before T, which carries no base fee field" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val chain = new Chain(mordorZeroAtT)
    val (parent, offered, valid) = straddling(chain)
    val block = chain.mine(parent, T - 1, offered)
    block.header.extraFields shouldBe HefEmpty
    // the including block's timestamp does not judge its ommers (spec 032 Q6): an ommer at T is still kept
    block.body.uncleNodesList shouldBe valid
    importedOn(chain, block)
  }

  "The PoW miner at a fee market's activation with elasticity 2 (ETH London)" should "move from the scaled parent gas limit, as import's rule does" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val eth = shipped("eth")
    val london = eth.forkBlockNumbers.londonBlockNumber
    eth.feeMarketGasLimitElasticity shouldBe Some(2)
    val chain = new Chain(eth)
    val parent = chain.saveGrandparent(london - 1)
    val block = chain.mine(parent, GrandparentTimestamp + BlockTime)
    block.number.value shouldBe london
    // go-ethereum: CalcGasLimit(parent.GasLimit * 2, gasCeil): 16,000,000 - (16,000,000 / 1024 - 1) toward 8,000,000
    block.header.gasLimit shouldBe GasAmount(GasLimit * 2 - (GasLimit * 2 / 1024 - 1))
    chain.validateHeader(block) shouldBe Right(BlockHeaderValid)
    importedOn(chain, block)
  }

  "BlockchainConfig.gasLimitParentFor" should "scale only at the fee market's activation, judged at the child's (number, timestamp)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val eth = shipped("eth")
    val london = eth.forkBlockNumbers.londonBlockNumber
    val parent =
      Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(london - 1), gasLimit = GasAmount(GasLimit))
    eth.gasLimitParentFor(parent, london, Timestamp(0L)) shouldBe GasAmount(GasLimit * 2)
    eth.gasLimitParentFor(parent.copy(number = BlockNumber(london)), london + 1, Timestamp(0L)) shouldBe
      GasAmount(GasLimit)
    // Olympia Zero by timestamp: multiplier 1 on either side of T
    val beforeT = parent.copy(number = BlockNumber(100), unixTimestamp = Timestamp(T - 1))
    mordorZeroAtT.gasLimitParentFor(beforeT, 101, Timestamp(T)) shouldBe GasAmount(GasLimit)
  }
// scalastyle:on magic.number
