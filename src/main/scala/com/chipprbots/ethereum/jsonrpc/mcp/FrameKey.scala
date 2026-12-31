package com.chipprbots.ethereum.jsonrpc.mcp

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.vm.FrameDefaultCode

/** A public key as an EIP-8141 verifier reads it: what a proof is of, and what authenticates a keyed account. */
final private[ethereum] case class FrameKey(verifier: Address, key: ByteString):

  /** The secp256k1 verifier's key is an address, padded to a word. */
  val address: Option[Address] =
    val pad = key.size - Address.Length
    Option.when(verifier == FrameTransaction.Secp256k1Verifier && pad == 12 && key.take(pad).forall(_ == 0))(
      Address(key.drop(pad))
    )

private[ethereum] object FrameKey:

  def verifierName(a: Address): Option[String] =
    if a == FrameTransaction.Secp256k1Verifier then Some("the secp256k1 verifier")
    else if a == FrameTransaction.LeanSphincsVerifier then Some("the leanSPHINCS verifier")
    else None

  def isKeyLength(n: Int): Boolean =
    n >= FrameTransaction.MinClaimFieldLength && n <= FrameTransaction.MaxClaimFieldLength

  /** The storage slots a keyed account's key is in: enough of them for the longest. */
  val Slots: Vector[BigInt] = Vector(0, 1, 2).map(FrameDefaultCode.KeySlot.toBigInt + _)

  /** The key in `words`, the values of [[Slots]]: `verifier (20) || length (1) || key`. None where the length is no
    * key's, which authenticates nothing.
    */
  def stored(words: Seq[ByteString]): Option[FrameKey] =
    val all = words.foldLeft(ByteString.empty)(_ ++ _)
    val start = Address.Length + 1
    val length = all(Address.Length) & 0xff
    Option.when(isKeyLength(length))(FrameKey(Address(all.take(Address.Length)), all.slice(start, start + length)))
