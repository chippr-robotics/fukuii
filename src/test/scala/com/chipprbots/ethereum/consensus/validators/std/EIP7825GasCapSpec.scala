package com.chipprbots.ethereum.consensus.validators.std

import java.security.SecureRandom

import org.apache.pekko.util.ByteString

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.validators.SignedTransactionError
import com.chipprbots.ethereum.consensus.validators.SignedTransactionError.*
import com.chipprbots.ethereum.consensus.validators.SignedTransactionValid
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.ForkTimestamps
import com.chipprbots.ethereum.utils.NetworkType

/** EIP-7825: the per-transaction gas limit cap of 2^24 (16,777,216).
  *
  * ETH caps from Osaka (by timestamp). ETC caps from ETC Fork 2 (B-760, by block number or timestamp), and not under
  * ETC Fork 1 alone. The block validator and the pool (`TxAdmission.txGasLimitCapped`) read one predicate,
  * `BlockchainConfig.isEip7825Active`.
  */
class EIP7825GasCapSpec
    extends AnyFlatSpec
    with Matchers
    with BlockchainConfigBuilder
    with com.chipprbots.ethereum.TestInstanceConfigProvider:

  val forkBlock: BigInt = 10
  val osakaTime: Long = 1_800_000_000L

  /** ETC with ETC Fork 1 at `forkBlock`. */
  val etcConfig: BlockchainConfig = blockchainConfig
    .withUpdatedForkBlocks(_.copy(homesteadBlockNumber = 0, eip155BlockNumber = 0))
    .copy(etcForkSchedule =
      EtcForkSchedule(
        fork1 = Some(ForkActivation.AtBlock(forkBlock))
      )
    )

  val fork2Block: BigInt = 20

  /** ETC with ETC Fork 1 at `forkBlock` and ETC Fork 2 at `fork2Block`. */
  val etcFork2Config: BlockchainConfig = etcConfig.copy(etcForkSchedule =
    EtcForkSchedule(Some(ForkActivation.AtBlock(forkBlock)), Some(ForkActivation.AtBlock(fork2Block)))
  )

  /** ETH with London from genesis and Osaka at `osakaTime`. */
  val ethConfig: BlockchainConfig = blockchainConfig
    .copy(networkType = NetworkType.ETH, forkTimestamps = ForkTimestamps(osakaTimestamp = Some(osakaTime)))
    .withUpdatedForkBlocks(_.copy(homesteadBlockNumber = 0, eip155BlockNumber = 0, londonBlockNumber = 0))

  val secureRandom = new SecureRandom()
  val senderKeys: AsymmetricCipherKeyPair = crypto.generateKeyPair(secureRandom)
  val senderAddress: Address = Address(senderKeys)
  val senderAccount: Account = Account(nonce = 0, balance = UInt256(BigInt("1000000000000000000000")))

  /** The header's base fee. The transactions pay exactly it, so EIP-1559's `gasPrice >= baseFee` holds and the gas cap
    * is the only rule under test.
    */
  val baseFee: BigInt = BigInt(1000000000)

  def makeTx(gasLimit: BigInt)(using config: BlockchainConfig): SignedTransaction =
    val tx = LegacyTransaction(
      nonce = 0,
      gasPrice = GasPrice(baseFee),
      gasLimit = GasAmount(gasLimit),
      receivingAddress = Address(1),
      value = 0,
      payload = ByteString.empty
    )
    SignedTransaction.sign(tx, senderKeys, Some(config.chainId.value))

  def makeHeader(number: BigInt, timestamp: Long = 0, feeMarket: Boolean = true): BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(number),
      unixTimestamp = Timestamp(timestamp),
      gasLimit = GasAmount(BigInt(100_000_000)),
      gasUsed = GasAmount.Zero,
      extraFields = if feeMarket then HefPostOlympia(baseFee) else HefEmpty
    )

  def validate(stx: SignedTransaction, header: BlockHeader)(using
      BlockchainConfig
  ): Either[SignedTransactionError, SignedTransactionValid] =
    StdSignedTransactionValidator.validate(stx, senderAccount, header, stx.tx.gasLimit.value * stx.tx.gasPrice.value, 0)

  "EIP-7825" should "reject tx with gas > 2^24 on ETH from Osaka" taggedAs (ConsensusTest) in {
    given BlockchainConfig = ethConfig
    val result = validate(makeTx(BigInt(16_777_217)), makeHeader(100, osakaTime))
    result shouldBe a[Left[?, ?]]
    result.left.toOption.get shouldBe a[TransactionGasLimitExceedsCap]
  }

  it should "accept tx at exactly 2^24 (16,777,216) on ETH from Osaka" taggedAs (ConsensusTest) in {
    given BlockchainConfig = ethConfig
    validate(makeTx(BigInt(16_777_216)), makeHeader(100, osakaTime)) shouldBe a[Right[?, ?]]
  }

  it should "accept tx > 2^24 on ETH before Osaka" taggedAs (ConsensusTest) in {
    given BlockchainConfig = ethConfig
    validate(makeTx(BigInt(50_000_000)), makeHeader(100, osakaTime - 1)) shouldBe a[Right[?, ?]]
  }

  it should "accept tx > 2^24 on ETC under ETC Fork 1 alone (the cap is Fork 2's)" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = etcConfig
    validate(makeTx(BigInt(50_000_000)), makeHeader(forkBlock, osakaTime)) shouldBe a[Right[?, ?]]
    validate(makeTx(BigInt(50_000_000)), makeHeader(forkBlock - 1, feeMarket = false)) shouldBe a[Right[?, ?]]
  }

  it should "reject tx > 2^24 on ETC from ETC Fork 2 by block number, and accept it one block before" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = etcFork2Config
    // the cap is not keyed on ETH's Osaka timestamp: the header's timestamp is past it either way
    validate(makeTx(BigInt(50_000_000)), makeHeader(fork2Block - 1, osakaTime)) shouldBe a[Right[?, ?]]
    val over = validate(makeTx(BigInt(16_777_217)), makeHeader(fork2Block))
    over.left.toOption.get shouldBe a[TransactionGasLimitExceedsCap]
    validate(makeTx(BigInt(16_777_216)), makeHeader(fork2Block)) shouldBe a[Right[?, ?]]
    validate(makeTx(BigInt(16_777_217)), makeHeader(fork2Block + 1)).left.toOption.get shouldBe
      a[TransactionGasLimitExceedsCap]
    // the pool asks the same predicate, at its admission point
    com.chipprbots.ethereum.transactions.TxAdmission
      .txGasLimitCapped(com.chipprbots.ethereum.transactions.ForkPoint(fork2Block - 1, Timestamp(osakaTime))) shouldBe
      false
    com.chipprbots.ethereum.transactions.TxAdmission
      .txGasLimitCapped(com.chipprbots.ethereum.transactions.ForkPoint(fork2Block, Timestamp(0L))) shouldBe true
  }

  it should "reject tx > 2^24 on ETC from ETC Fork 2 by timestamp, whatever the number" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = etcConfig.copy(etcForkSchedule =
      EtcForkSchedule(Some(ForkActivation.AtBlock(forkBlock)), Some(ForkActivation.AtTimestamp(osakaTime)))
    )
    validate(makeTx(BigInt(16_777_217)), makeHeader(fork2Block, osakaTime - 1)) shouldBe a[Right[?, ?]]
    validate(makeTx(BigInt(16_777_217)), makeHeader(fork2Block, osakaTime)).left.toOption.get shouldBe
      a[TransactionGasLimitExceedsCap]
    // Fork 2 requires Fork 1 in the same block: past the time but before Fork 1's block, no cap
    validate(makeTx(BigInt(50_000_000)), makeHeader(forkBlock - 1, osakaTime, feeMarket = false)) shouldBe
      a[Right[?, ?]]
  }

  "TxGasLimitCap constant" should "be 2^24 (16,777,216)" taggedAs (OlympiaTest, ConsensusTest) in {
    StdSignedTransactionValidator.TxGasLimitCap shouldBe BigInt(16_777_216)
  }
