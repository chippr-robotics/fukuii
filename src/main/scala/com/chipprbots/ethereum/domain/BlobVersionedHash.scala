package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.rlp.RLPCodec
import com.chipprbots.ethereum.rlp.RLPCodec.xmap
import com.chipprbots.ethereum.rlp.RLPImplicits.byteStringEncDec

/** An EIP-4844 blob versioned hash: exactly 32 bytes, as go-ethereum's `common.Hash`. The version byte is not checked
  * here; that is a transaction validity rule (StdSignedTransactionValidator), not a shape rule.
  */
opaque type BlobVersionedHash = ByteString
object BlobVersionedHash:
  val Length: Int = 32

  /** @throws IllegalArgumentException if `bs` is not [[Length]] bytes */
  def apply(bs: ByteString): BlobVersionedHash =
    require(bs.length == Length, s"blob versioned hash must be $Length bytes, got ${bs.length}")
    bs
  extension (bvh: BlobVersionedHash)
    def value: ByteString = bvh
    def toArray: Array[Byte] = bvh.toArray[Byte]
  given rlpCodec: RLPCodec[BlobVersionedHash] =
    byteStringEncDec.xmap(BlobVersionedHash.apply, _.value)
