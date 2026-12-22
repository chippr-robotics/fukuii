package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

/** The hash of a transaction's exact bytes, what the pool and the wire track it by (EIP-8141 "Networking"): for a frame
  * transaction `keccak256(0x06 || payload)`, proofs included and never the pooled wrapper or sidecar, which differs
  * from its [[TxHash]]; for every other type the same bytes as its [[TxHash]].
  */
opaque type PayloadHash = ByteString
object PayloadHash:
  def apply(bs: ByteString): PayloadHash = bs
  extension (ph: PayloadHash)
    def value: ByteString = ph
    def toHex: String = ph.map("%02x".format(_)).mkString
