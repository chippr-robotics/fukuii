package com.chipprbots.ethereum.domain

import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.scalacheck.Arbitrary
import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.generateKeyPair
import com.chipprbots.ethereum.domain.SignedTransaction.FirstByteOfAddress
import com.chipprbots.ethereum.security.SecureRandomBuilder

trait SignedTransactionBehavior extends Matchers with ScalaCheckPropertyChecks with SecureRandomBuilder:
  this: AnyFlatSpec =>

  def SignedTransactionBehavior(
      signedTransactionGenerator: Gen[Transaction],
      allowedPointSigns: BigInt => Set[BigInt]
  ): Unit =
    it should "correctly set pointSign for chainId with chain specific signing schema" in {
      forAll(signedTransactionGenerator, Arbitrary.arbitrary[Unit].map(_ => generateKeyPair(secureRandom))) {
        (tx, key) =>
          val chainId: BigInt = 0x3d
          // byte 0 of encoded ECC point indicates that it is uncompressed point, it is part of bouncycastle encoding
          val address = Address(
            crypto
              .kec256(key.getPublic.asInstanceOf[ECPublicKeyParameters].getQ.getEncoded(false).tail)
              .drop(FirstByteOfAddress)
          )
          val signedTransaction = SignedTransaction.sign(tx, key, Some(chainId))
          val result = SignedTransactionWithSender(signedTransaction, Address(key))

          allowedPointSigns(chainId) should contain(result.tx.ecdsaSignature.get.v)
          address shouldEqual result.senderAddress
      }
    }
