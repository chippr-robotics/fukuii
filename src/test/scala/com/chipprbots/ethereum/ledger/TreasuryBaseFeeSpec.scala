package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Mocks.MockVM
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation

/** ECIP-1111: Verify the treasury receives the baseFee * gasUsed credit under an ETC fee market.
  *
  * ETC's only fee market is Olympia Zero (spec 032 T060 retired Olympia), whose base fee is pinned at 0, so the credit
  * is 0 on every block a loadable config produces. The credit cases below put a non-zero base fee in a fee-market
  * header to pin ECIP-1111's arithmetic and its never-burn guard (TREASURY SAFETY), which a later fee-policy fork that
  * lifts the pin will reach: payBlockReward reads the header, it does not recompute the base fee.
  */
class TreasuryBaseFeeSpec extends AnyFlatSpec with Matchers with MockFactory:

  trait TestSetup extends EphemBlockchainTestSetup:
    override lazy val vm: VMImpl = new MockVM()

    val treasuryAddr: Address = Address(0xcdcdcd)
    val minerAddr: Address = Address(0xababab)
    val olympiaBlock: BigInt = 100

    val baseConfig: BlockchainConfig = Config.blockchains.blockchainConfig
      .copy(etcForkSchedule = EtcForkSchedule(olympiaZero = Some(ForkActivation.AtBlock(olympiaBlock))))
    implicit override lazy val blockchainConfig: BlockchainConfig = baseConfig.copy(treasuryAddress = treasuryAddr)

    val worldState: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      blockchain.getBackingMptStorage(-1),
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString(MerklePatriciaTrie.EmptyRootHash),
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )
      .saveAccount(treasuryAddr, Account(balance = 0))
      .saveAccount(minerAddr, Account(balance = 0))

    def makeBlock(
        number: BigInt,
        gasUsed: BigInt,
        baseFee: Option[BigInt] = None,
        miner: Address = minerAddr
    ): Block =
      val extraFields = baseFee match
        case Some(fee) => HefPostOlympia(fee)
        case None      => HefEmpty
      Block(
        header = Fixtures.Blocks.Genesis.header.copy(
          beneficiary = miner.bytes,
          number = BlockNumber(number),
          gasUsed = GasAmount(gasUsed),
          extraFields = extraFields
        ),
        body = BlockBody(Nil, Nil)
      )

  "ECIP-1111 treasury" should "credit baseFee * gasUsed to treasury under the ETC fee market" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in new TestSetup:
    val baseFee: BigInt = BigInt(1000000000) // 1 gwei
    val gasUsed: BigInt = BigInt(21000)
    val block: Block = makeBlock(olympiaBlock, gasUsed, Some(baseFee))

    val treasuryBalBefore: UInt256 = worldState.getGuaranteedAccount(treasuryAddr).balance
    val afterWorld: InMemoryWorldStateProxy = mining.blockPreparator.payBlockReward(block, worldState)
    val treasuryBalAfter: UInt256 = afterWorld.getGuaranteedAccount(treasuryAddr).balance

    val expectedCredit: BigInt = baseFee * gasUsed // 21_000_000_000_000
    // Under the fee market: treasury receives only baseFee * gasUsed (no 80/20 block reward split)
    (treasuryBalAfter - treasuryBalBefore) shouldBe UInt256(expectedCredit)

  it should "not credit baseFee to treasury before Olympia Zero" taggedAs (OlympiaTest, ConsensusTest) in new TestSetup:
    val block: Block = makeBlock(olympiaBlock - 1, gasUsed = 21000)

    val treasuryBalBefore: UInt256 = worldState.getGuaranteedAccount(treasuryAddr).balance
    val afterWorld: InMemoryWorldStateProxy = mining.blockPreparator.payBlockReward(block, worldState)
    val treasuryBalAfter: UInt256 = afterWorld.getGuaranteedAccount(treasuryAddr).balance

    // Before the fee market: treasury receives nothing (no baseFee redirect)
    (treasuryBalAfter - treasuryBalBefore) shouldBe UInt256.Zero

  it should "not credit baseFee when gasUsed is zero" taggedAs (OlympiaTest, ConsensusTest) in new TestSetup:
    val baseFee: BigInt = BigInt(1000000000)
    val block: Block = makeBlock(olympiaBlock, gasUsed = 0, Some(baseFee))

    val treasuryBalBefore: UInt256 = worldState.getGuaranteedAccount(treasuryAddr).balance
    val afterWorld: InMemoryWorldStateProxy = mining.blockPreparator.payBlockReward(block, worldState)
    val treasuryBalAfter: UInt256 = afterWorld.getGuaranteedAccount(treasuryAddr).balance

    // baseFee * 0 = 0, treasury receives nothing
    (treasuryBalAfter - treasuryBalBefore) shouldBe UInt256.Zero

  it should "fail loudly (TREASURY SAFETY) when treasury address is zero and a non-zero base fee would be burned" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in new TestSetup:
    override val treasuryAddr: Address = Address(0)

    val baseFee: BigInt = BigInt(1000000000)
    val block: Block = makeBlock(olympiaBlock, gasUsed = 21000, Some(baseFee))

    // ECIP-1111 TREASURY SAFETY (BlockRewards.creditBaseFeeToTreasury), formerly OLYMPIA SAFETY: a zero treasury
    // address beside a non-zero base fee is a misconfiguration — the base fee would otherwise be silently burned. The
    // guard fails loudly instead, so payBlockReward must throw.
    val ex: IllegalStateException = intercept[IllegalStateException] {
      mining.blockPreparator.payBlockReward(block, worldState)
    }
    ex.getMessage should include("TREASURY SAFETY")

  it should "not need a treasury address under Olympia Zero's pinned base fee of 0 (ECIPs PR #592 rule 5)" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in new TestSetup:
    override val treasuryAddr: Address = Address(0)

    val block: Block = makeBlock(olympiaBlock, gasUsed = 21000, Some(BigInt(0)))
    val afterWorld: InMemoryWorldStateProxy = mining.blockPreparator.payBlockReward(block, worldState)
    afterWorld.getAccount(Address(0)).map(_.balance).getOrElse(UInt256.Zero) shouldBe UInt256.Zero
