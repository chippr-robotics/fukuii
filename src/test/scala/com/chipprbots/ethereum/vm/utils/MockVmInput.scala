package com.chipprbots.ethereum.vm.utils

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.Fixtures.Blocks as BlockFixtures
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.GasPrice
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.TxSignature

object MockVmInput:

  class MockTransaction(
      tx: LegacyTransaction,
      @scala.annotation.unused senderAddress: Address,
      pointSign: Byte = 0,
      signatureRandom: BigInt = 0,
      signature: BigInt = 0
  ) extends SignedTransaction(
        tx,
        TxSignature.Ecdsa(ECDSASignature(r = signatureRandom, s = signature, v = BigInt(pointSign)))
      )

  val defaultGasPrice: BigInt = 1000

  def transaction(
      senderAddress: Address,
      payload: ByteString,
      value: BigInt,
      gasLimit: GasAmount,
      gasPrice: BigInt = defaultGasPrice,
      receivingAddress: Option[Address] = None,
      nonce: BigInt = 0
  ): SignedTransaction =
    new MockTransaction(
      LegacyTransaction(nonce, GasPrice(gasPrice), gasLimit, receivingAddress, value, payload),
      senderAddress
    )

  def blockHeader: BlockHeader = BlockFixtures.ValidBlock.header
