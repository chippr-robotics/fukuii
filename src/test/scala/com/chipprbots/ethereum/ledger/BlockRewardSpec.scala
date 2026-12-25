package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Mocks.MockVM
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.BlockRewardCalculatorOps.*
import com.chipprbots.ethereum.ledger.VMImpl
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.ForkBlockNumbers

class BlockRewardSpec extends AnyFlatSpec with Matchers with ScalaCheckPropertyChecks with MockFactory:

  it should "pay to the miner if no ommers included" taggedAs (UnitTest, StateTest) in new TestSetup:
    val block: Block = sampleBlock(validAccountAddress, Seq(validAccountAddress2, validAccountAddress3))
    val afterRewardWorldState: InMemoryWorldStateProxy = mining.blockPreparator.payBlockReward(block, worldState)
    val beforeExecutionBalance: BigInt = worldState.getGuaranteedAccount(Address(block.header.beneficiary)).balance
    afterRewardWorldState
      .getGuaranteedAccount(Address(block.header.beneficiary))
      .balance shouldEqual (beforeExecutionBalance + minerTwoOmmersReward)

  // scalastyle:off magic.number
  it should "be paid to the miner even if the account doesn't exist" taggedAs (UnitTest, StateTest) in new TestSetup:
    val block: Block = sampleBlock(Address(0xdeadbeef))
    val afterRewardWorldState: InMemoryWorldStateProxy = mining.blockPreparator.payBlockReward(block, worldState)
    val expectedRewardAsBigInt: BigInt =
      mining.blockPreparator.blockRewardCalculator.calculateMiningReward(block.header.number.value, 0)
    val expectedReward: UInt256 = UInt256(expectedRewardAsBigInt)
    afterRewardWorldState.getGuaranteedAccount(Address(block.header.beneficiary)).balance shouldEqual expectedReward

  it should "be paid if ommers are included in block" taggedAs (UnitTest, StateTest) in new TestSetup:
    val block: Block = sampleBlock(validAccountAddress, Seq(validAccountAddress2, validAccountAddress3))
    val afterRewardWorldState: InMemoryWorldStateProxy = mining.blockPreparator.payBlockReward(block, worldState)

    val beforeExecutionBalance1: BigInt = worldState.getGuaranteedAccount(Address(block.header.beneficiary)).balance
    val beforeExecutionBalance2: BigInt =
      worldState.getGuaranteedAccount(Address(block.body.uncleNodesList.head.beneficiary)).balance
    val beforeExecutionBalance3: BigInt =
      worldState.getGuaranteedAccount(Address(block.body.uncleNodesList(1).beneficiary)).balance

    val uncleBalance1: UInt256 =
      afterRewardWorldState.getGuaranteedAccount(Address(block.body.uncleNodesList.head.beneficiary)).balance
    val uncleBalance2: UInt256 =
      afterRewardWorldState.getGuaranteedAccount(Address(block.body.uncleNodesList(1).beneficiary)).balance

    afterRewardWorldState
      .getGuaranteedAccount(Address(block.header.beneficiary))
      .balance shouldEqual (beforeExecutionBalance1 + minerTwoOmmersReward)
    uncleBalance1 shouldEqual (beforeExecutionBalance2 + ommerFiveBlocksDifferenceReward)
    uncleBalance2 shouldEqual (beforeExecutionBalance3 + ommerFiveBlocksDifferenceReward)

  it should "be paid if ommers are included in block even if accounts don't exist" in new TestSetup:
    val block: Block = sampleBlock(Address(0xdeadbeef), Seq(Address(0x1111), Address(0x2222)))
    val afterRewardWorldState: InMemoryWorldStateProxy = mining.blockPreparator.payBlockReward(block, worldState)
    afterRewardWorldState
      .getGuaranteedAccount(Address(block.header.beneficiary))
      .balance shouldEqual minerTwoOmmersReward
    afterRewardWorldState
      .getGuaranteedAccount(Address(block.body.uncleNodesList.head.beneficiary))
      .balance shouldEqual ommerFiveBlocksDifferenceReward
    afterRewardWorldState
      .getGuaranteedAccount(Address(block.body.uncleNodesList(1).beneficiary))
      .balance shouldEqual ommerFiveBlocksDifferenceReward

  it should "be calculated correctly after byzantium fork" in new TestSetup:
    val block: Block = sampleBlockAfterByzantium(validAccountAddress)
    val afterRewardWorldState: InMemoryWorldStateProxy = mining.blockPreparator.payBlockReward(block, worldState)
    val address: Address = Address(block.header.beneficiary)
    val beforeExecutionBalance: BigInt = worldState.getGuaranteedAccount(address).balance
    afterRewardWorldState
      .getGuaranteedAccount(address)
      .balance shouldEqual beforeExecutionBalance + afterByzantiumNewBlockReward

  it should "be calculated correctly if ommers are included in block after byzantium fork " in new TestSetup:
    val block: Block = sampleBlockAfterByzantium(validAccountAddress4, Seq(validAccountAddress5, validAccountAddress6))

    val minerAddress: Address = Address(block.header.beneficiary)
    val ommer1Address: Address = Address(block.body.uncleNodesList.head.beneficiary)
    val ommer2Address: Address = Address(block.body.uncleNodesList(1).beneficiary)

    val afterRewardWorldState: InMemoryWorldStateProxy = mining.blockPreparator.payBlockReward(block, worldState)

    val beforeExecutionBalance1: BigInt = worldState.getGuaranteedAccount(minerAddress).balance
    val beforeExecutionBalance2: BigInt = worldState.getGuaranteedAccount(ommer1Address).balance
    val beforeExecutionBalance3: BigInt = worldState.getGuaranteedAccount(ommer2Address).balance

    // spec: https://github.com/ethereum/EIPs/blob/master/EIPS/eip-649.md
    val newBlockReward: BigInt = blockchainConfig.monetaryPolicyConfig.firstEraReducedBlockReward
    val ommersRewards: BigInt =
      (8 - (block.header.number.value - block.body.uncleNodesList.head.number.value)) * newBlockReward / 8
    val nephewRewards: BigInt = (newBlockReward / 32) * 2

    afterRewardWorldState
      .getGuaranteedAccount(minerAddress)
      .balance shouldEqual (beforeExecutionBalance1 + afterByzantiumNewBlockReward + nephewRewards)
    afterRewardWorldState
      .getGuaranteedAccount(ommer1Address)
      .balance shouldEqual (beforeExecutionBalance2 + ommersRewards)
    afterRewardWorldState
      .getGuaranteedAccount(ommer2Address)
      .balance shouldEqual (beforeExecutionBalance3 + ommersRewards)

  // scalastyle:off magic.number
  trait TestSetup extends EphemBlockchainTestSetup:
    // + cake overrides
    override lazy val vm: VMImpl = new MockVM()

    // - cake overrides

    val validAccountAddress: Address = Address(0xababab) // 11250603
    val validAccountAddress2: Address = Address(0xcdcdcd) // 13487565
    val validAccountAddress3: Address = Address(0xefefef) // 15724527

    val validAccountAddress4: Address = Address("0x29a2241af62c0001") // 3000000000000000001
    val validAccountAddress5: Address = Address("0x29a2241af64e2223") // 3000000000002236963
    val validAccountAddress6: Address = Address("0x29a2241af6704445") // 3000000000004473925

    val baseBlockchainConfig = Config.blockchains.blockchainConfig
    private val forkBlockNumbers: ForkBlockNumbers = baseBlockchainConfig.forkBlockNumbers
    implicit override lazy val blockchainConfig: BlockchainConfig = baseBlockchainConfig

    val minerTwoOmmersReward: BigInt = BigInt("5312500000000000000")
    val ommerFiveBlocksDifferenceReward: BigInt = BigInt("1875000000000000000")
    val afterByzantiumNewBlockReward: BigInt = BigInt(10).pow(18) * 3

    val worldState: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      scratchState,
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString(MerklePatriciaTrie.EmptyRootHash),
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )
      .saveAccount(validAccountAddress, Account(balance = 10))
      .saveAccount(validAccountAddress2, Account(balance = 20))
      .saveAccount(validAccountAddress3, Account(balance = 30))
      .saveAccount(validAccountAddress4, Account(balance = 10))
      .saveAccount(validAccountAddress5, Account(balance = 20))
      .saveAccount(validAccountAddress6, Account(balance = 20))

    // We don't care for this tests if block is not valid
    val sampleBlockNumber = 10
    def sampleBlock(
        minerAddress: Address,
        ommerMiners: Seq[Address] = Nil,
        blockNumber: BigInt = sampleBlockNumber
    ): Block =
      Block(
        header = Fixtures.Blocks.Genesis.header.copy(
          beneficiary = minerAddress.bytes,
          number = BlockNumber(blockNumber)
        ),
        body = Fixtures.Blocks.Genesis.body.copy(
          uncleNodesList = ommerMiners.map { address =>
            Fixtures.Blocks.Genesis.header.copy(beneficiary = address.bytes, number = BlockNumber(5))
          }
        )
      )

    def sampleBlockAfterByzantium(minerAddress: Address, ommerMiners: Seq[Address] = Nil): Block =
      val baseBlockNumber = forkBlockNumbers.byzantiumBlockNumber
      Block(
        header =
          Fixtures.Blocks.Genesis.header.copy(beneficiary = minerAddress.bytes, number = BlockNumber(baseBlockNumber)),
        body = Fixtures.Blocks.Genesis.body.copy(
          uncleNodesList = ommerMiners.map { address =>
            Fixtures.Blocks.Genesis.header.copy(beneficiary = address.bytes, number = BlockNumber(baseBlockNumber + 5))
          }
        )
      )
