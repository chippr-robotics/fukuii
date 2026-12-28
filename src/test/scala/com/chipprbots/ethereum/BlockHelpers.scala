package com.chipprbots.ethereum

import org.apache.pekko.util.ByteString

import scala.util.Random

import mouse.all.*
import org.bouncycastle.crypto.AsymmetricCipherKeyPair

import com.chipprbots.ethereum.crypto.generateKeyPair
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields
import com.chipprbots.ethereum.security.SecureRandomBuilder

object BlockHelpers extends SecureRandomBuilder:

  // scalastyle:off magic.number
  val defaultHeader: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
    difficulty = Difficulty(1000000),
    number = BlockNumber(1),
    // the empty state: a block made here changes nothing of its parent's, so a node can hold it
    stateRoot = TrieRoot(BlockHeader.EmptyMpt),
    gasLimit = GasAmount(1000000),
    gasUsed = GasAmount(0),
    unixTimestamp = Timestamp(0)
  )

  val defaultTx: LegacyTransaction = LegacyTransaction(
    nonce = 42,
    gasPrice = GasPrice(1),
    gasLimit = GasAmount(90000),
    receivingAddress = Address(123),
    value = 0,
    payload = ByteString.empty
  )

  val genesis: Block = Block(defaultHeader.copy(number = BlockNumber(0)), BlockBody(Nil, Nil))

  val keyPair: AsymmetricCipherKeyPair = generateKeyPair(secureRandom)

  def randomHash(): ByteString =
    ObjectGenerators.byteStringOfLengthNGen(32).sample.get

  def generateChain(amount: Int, branchParent: Block, adjustBlock: Block => Block = identity): List[Block] =
    (1 to amount).toList.foldLeft[List[Block]](Nil) { (generated, _) =>
      val parent = generated.lastOption.getOrElse(branchParent)
      generated :+ (parent |> generateBlock |> adjustBlock)
    }

  def resetHeaderExtraFields(hef: BlockHeader.HeaderExtraFields): BlockHeader.HeaderExtraFields = hef match
    case HeaderExtraFields.HefEmpty                => HeaderExtraFields.HefEmpty
    case HeaderExtraFields.HefPostOlympia(baseFee) => HeaderExtraFields.HefPostOlympia(baseFee)
    case s: HeaderExtraFields.HefPostShanghai      => s
    case c: HeaderExtraFields.HefPostCancun        => c
    case p: HeaderExtraFields.HefPostPrague        => p
    case a: HeaderExtraFields.HefPostAmsterdam     => a

  def generateBlock(parent: Block): Block =
    val header = parent.header.copy(
      extraData = randomHash(),
      number = parent.number + 1,
      parentHash = parent.hash,
      nonce = ByteString(Random.nextLong())
    )
    val ommer = defaultHeader.copy(extraData = randomHash())
    val tx = defaultTx.copy(payload = randomHash())
    val stx = SignedTransaction.sign(tx, keyPair, None)

    Block(header, BlockBody(List(stx), List(ommer)))

  def updateHeader(block: Block, updater: BlockHeader => BlockHeader): Block =
    block.copy(header = updater(block.header))

  def withTransactions(block: Block, transactions: List[SignedTransaction]): Block =
    block.copy(body = block.body.copy(transactionList = transactions))
