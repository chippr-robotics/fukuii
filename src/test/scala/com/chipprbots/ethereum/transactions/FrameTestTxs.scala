package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import org.bouncycastle.crypto.AsymmetricCipherKeyPair

import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlobVersionedHash
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.UInt256

/** Frame transactions for the pool's specs (spec 033 T007), signed for real: a secp256k1 proof frame first, whose claim
  * (`SECP256K1_VERIFIER`, the signer's address, the signature hash) holds, then the frames a spec names. With the
  * sender's own `self_verify` among them, the default code approves on that claim (EIP-8141 @ 2a8d5a46 "Default code").
  */
object FrameTestTxs:

  val Gwei: BigInt = BigInt(1_000_000_000)

  private val Zero32 = ByteString(new Array[Byte](32))

  private def word(v: BigInt): ByteString = UInt256(v).bytes

  /** The sender's `self_verify`: VERIFY, `APPROVE_EXECUTION_AND_PAYMENT`, target null (the sender), no data. */
  def selfVerify(exec: BigInt = 10_000, state: BigInt = 0, data: ByteString = ByteString.empty): Frame =
    Frame(Frame.ModeVerify, Frame.ApproveExecutionAndPayment, None, exec, state, 0, data)

  /** A SENDER frame: the transaction's body, after the prefix. */
  def call(target: Address = Address(0x42), exec: BigInt = 50_000, value: BigInt = 0): Frame =
    Frame(Frame.ModeSender, 0, Some(target), exec, 0, value, ByteString.empty)

  /** An expiry verifier frame with `deadline` as its 8 data bytes. */
  def expiry(deadline: Long, exec: BigInt = 5_000): Frame =
    Frame(
      Frame.ModeVerify,
      0,
      Some(FrameTransaction.ExpiryVerifier),
      exec,
      0,
      0,
      ByteString(java.nio.ByteBuffer.allocate(8).putLong(deadline).array())
    )

  /** The 66-byte claim `0x2020 || leftpad32(key) || msg` (EIP-8141 @ d2bd6d42 "Proof Frames"); a zero `msg` stands for
    * the signature hash.
    */
  def addressClaim(key: Address, msg: ByteString = Zero32): ByteString =
    FrameTransaction.encodeClaim(FrameTransaction.addressKey(key), msg)

  /** A proof frame to a contract verifier at `verifier` (its claim is decided by running its code). */
  def contractProof(verifier: Address, key: Address): Frame =
    Frame(Frame.ModeProof, 0, Some(verifier), 30_000, 0, 0, addressClaim(key))

  /** A DEFAULT frame with flags 0 directly after the proof frames: the prefix's `deploy`. */
  def deploy(factory: Address = Address(0xfac), exec: BigInt = 50_000, state: BigInt = 0): Frame =
    Frame(Frame.ModeDefault, 0, Some(factory), exec, state, 0, ByteString.empty)

  /** `only_verify` then `pay` to `paymaster`, the pay frame with `payExec` gas. */
  def onlyVerifyThenPay(paymaster: Address, payExec: BigInt = 10_000): Seq[Frame] =
    Seq(
      Frame(Frame.ModeVerify, Frame.ApproveExecution, None, 10_000, 0, 0, ByteString.empty),
      Frame(Frame.ModeVerify, Frame.ApprovePayment, Some(paymaster), payExec, 0, 0, ByteString.empty)
    )

  /** EVM code that writes `hash ‖ v ‖ r ‖ s` of `key`'s signature over `digest` to memory 0..128, calls ECRECOVER
    * (`0x01`) on it with `op` (STATICCALL `fa`, DELEGATECALL `f4`, CALL `f1` or CALLCODE `f2`, the last two with no
    * value), the GAS before the call, and pops the call's success flag. The returned word is left at memory 0..32,
    * unread (spec 033 T007 P7). `argsSize` (below 256) passes fewer or more input bytes than the 128 written: the
    * precompile zero-pads a short input and ignores what is past 128 bytes.
    */
  def ecRecoverCode(digest: ByteString, key: AsymmetricCipherKeyPair, op: String = "fa", argsSize: Int = 128): String =
    require(argsSize >= 0 && argsSize < 256, s"argsSize $argsSize does not fit PUSH1")
    val sig = ECDSASignature.sign(digest.toArray, key)
    def hex(b: ByteString) = org.bouncycastle.util.encoders.Hex.toHexString(b.toArray)
    val store = s"7f${hex(digest)}5f52" + f"60${sig.v.toInt}%02x602052" +
      s"7f${hex(word(sig.r))}604052" + s"7f${hex(word(sig.s))}606052"
    // retSize 32, retOffset 0, argsSize, argsOffset 0, [value 0,] address 1, GAS
    val args = f"60$argsSize%02x"
    val call = op match
      case "fa" | "f4" => s"60205f${args}5f60015a${op}50"
      case "f1" | "f2" => s"60205f${args}5f5f60015a${op}50"
      case other       => throw new IllegalArgumentException(s"not a call opcode: $other")
    store + call

  val OneBlob: List[BlobVersionedHash] = List(BlobVersionedHash(ByteString(Array(1.toByte) ++ Array.fill[Byte](31)(0))))

  /** A frame transaction from `sender` (by default the signer's address): a secp256k1 proof frame keyed by the signer
    * over the signature hash, then `frames`. The proof is signed last, over the hash that elides its own bytes.
    */
  def signed(
      key: AsymmetricCipherKeyPair,
      chainId: BigInt,
      frames: Seq[Frame],
      nonce: BigInt = 0,
      maxFee: BigInt = Gwei * 1_000_000,
      tip: BigInt = 2 * Gwei,
      blobs: List[BlobVersionedHash] = Nil,
      sender: Option[Address] = None,
      proofExec: BigInt = 5_000
  ): FrameTransaction =
    signedBy(Seq(key), chainId, frames, nonce, maxFee, tip, blobs, sender, proofExec)

  /** As [[signed]], with one secp256k1 proof frame per key, in order (the first key's address the default sender): a
    * default-code sponsor's `pay` frame approves on its own key's claim (EIP-8141 "Default code"). Every proof signs
    * the one signature hash, which elides every proof's bytes.
    */
  def signedBy(
      keys: Seq[AsymmetricCipherKeyPair],
      chainId: BigInt,
      frames: Seq[Frame],
      nonce: BigInt = 0,
      maxFee: BigInt = Gwei * 1_000_000,
      tip: BigInt = 2 * Gwei,
      blobs: List[BlobVersionedHash] = Nil,
      sender: Option[Address] = None,
      proofExec: BigInt = 5_000
  ): FrameTransaction =
    def placeholder(key: AsymmetricCipherKeyPair) = Frame(
      Frame.ModeProof,
      0,
      Some(FrameTransaction.Secp256k1Verifier),
      proofExec,
      0,
      0,
      addressClaim(Address(key)) ++ ByteString(new Array[Byte](65))
    )
    val proofs = keys.map(placeholder).toVector
    val unsigned = FrameTransaction(
      chainId,
      Vector.empty,
      nonce,
      sender.getOrElse(Address(keys.head)),
      proofs ++ frames,
      maxFee,
      tip,
      blobs
    )
    val sigHash = FrameTransaction.signatureHash(unsigned).toArray
    val signedProofs = keys.zip(proofs).map { case (key, proof) =>
      val sig = ECDSASignature.sign(sigHash, key)
      proof.copy(data = proof.data.take(66) ++ ByteString((sig.v - 27).toByte) ++ word(sig.r) ++ word(sig.s))
    }
    unsigned.copy(frames = (signedProofs ++ frames).toVector)
