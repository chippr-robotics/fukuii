package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures.Blocks as BlockFixtures
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.*
import com.chipprbots.ethereum.testing.Tags.*

import Fixtures.blockchainConfig

/** EIP-2929/2930 (ETC Magneto): a storage key listed in a type-1 transaction's access list, decoded from its canonical
  * 32-byte form, is warm for SLOAD. A transaction whose key is not exactly 32 bytes on the wire fails to decode, so it
  * never reaches execution.
  */
class AccessListStorageKeyWarmthSpec extends AnyFlatSpec with Matchers:

  private val Sender = Address(0xabcd)
  private val Target = Address(0xc0de)
  private val Slot32: Array[Byte] = Array.fill[Byte](31)(0) :+ 0x2a.toByte
  // PUSH1 0x2a SLOAD STOP
  private val Code = ByteString(0x60.toByte, 0x2a.toByte, 0x54.toByte, 0x00.toByte)

  private val config: EvmConfig = EvmConfig.MagnetoConfigBuilder(blockchainConfig)
  private val header: BlockHeader =
    BlockFixtures.ValidBlock.header.copy(number = BlockNumber(Fixtures.MagnetoBlockNumber))
  private val world: MockWorldState =
    MockWorldState().saveAccount(Sender, Account(balance = UInt256(BigInt(10).pow(18)))).saveCode(Target, Code)

  private def wireTx(keys: List[Array[Byte]]): Array[Byte] =
    val tx = TransactionWithAccessList(
      61,
      0,
      GasPrice(1),
      GasAmount(100000),
      Some(Target),
      0,
      ByteString.empty,
      List(AccessListItem(Target, Nil))
    )
    val canonical = SignedTransaction(tx, ECDSASignature(BigInt(1), BigInt(2), BigInt(27))).toBytes
    val body = rawDecode(canonical.tail).asInstanceOf[RLPList]
    val al = RLPList(RLPList(RLPValue(Target.bytes.toArray), RLPList(keys.map(RLPValue(_))*)))
    canonical.head +: rlp.encode(RLPList(body.items.updated(7, al)*))

  private def executionGas(txBytes: Array[Byte]): BigInt =
    val stx = txBytes.toSignedTransaction
    val context = ProgramContext[MockWorldState, MockStorage](stx, header, Sender, world, config)
    context.startGas - new VM[MockWorldState, MockStorage].run(context).gasRemaining

  "a type-1 transaction" should "make its canonical 32-byte key warm for SLOAD" taggedAs (UnitTest, VMTest) in {
    val warm = wireTx(List(Slot32))
    val stx = warm.toSignedTransaction
    ProgramContext[MockWorldState, MockStorage](stx, header, Sender, world, config).warmStorage shouldBe
      Set((Target, StorageKey(BigInt(0x2a))))
    // PUSH1 (3) + warm SLOAD (100)
    executionGas(warm) shouldBe BigInt(3 + 100)
    // control: the same transaction without the key pays the cold SLOAD (2,100)
    executionGas(wireTx(Nil)) shouldBe BigInt(3 + 2100)
  }

  it should "never reach execution when the key is not exactly 32 bytes on the wire" taggedAs (UnitTest, VMTest) in {
    for key <- List(Slot32.tail, 0.toByte +: Slot32, 1.toByte +: Slot32) do
      withClue(s"${key.length}-byte key: ")(an[RLPException] should be thrownBy wireTx(List(key)).toSignedTransaction)
  }
