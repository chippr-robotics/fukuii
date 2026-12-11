package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincs
import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincsParams
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.FrameTransaction

/** EIP-8141's two claim-only protocol verifiers (EIP-8141 @ 2a8d5a46, "Protocol Verifiers"), evaluated natively.
  *
  * A protocol verifier is not a precompile: only a PROOF frame targeting its address evaluates it. Its input is the
  * 32-byte `key`, then the 32-byte `msg`, then the `proof`. The claim holds iff the proof is a valid signature of `msg`
  * under `key` AND the frame's remaining execution gas covers the verifier's cost. Every other call to the address
  * halts in the called context; that rule, and the delegation-to-verifier rule, live in the VM (EIP-8141 slice 8,
  * T084a) and read [[isProtocolVerifier]].
  *
  * Verification only: fukuii never signs with these schemes (watchword rule 6). secp256k1 is the vetted BouncyCastle
  * recovery the client already uses ([[ECDSASignature]]).
  *
  * leanSPHINCS is still [[LeanSphincs]] at EthLib f0e41b61 (the 75fa26cc verifier: 32-byte key, 7740-byte signature,
  * 13200 gas). The pinned EIP moved it to ethereum/lean-sphincs e03316d (key = keccak256(pk), proof = pk || signature,
  * 21200 gas); that re-pin is spec 033 T015 and has not landed, so a hegota-devnet-0 leanSPHINCS proof does not verify.
  */
object ProtocolVerifiers:

  enum Verifier(val address: Address, val gasCost: BigInt):
    /** `key` = signer address; `proof` = `v (1) || r (32) || s (32)`. */
    case Secp256k1 extends Verifier(FrameTransaction.Secp256k1Verifier, 3000)

    /** `key` = the 32-byte public key; `proof` = the 7740-byte signature. */
    case LeanSphincs extends Verifier(FrameTransaction.LeanSphincsVerifier, 13200)

  def forAddress(address: Address): Option[Verifier] = Verifier.values.find(_.address == address)

  def isProtocolVerifier(address: Address): Boolean = FrameTransaction.ProtocolVerifiers.contains(address)

  /** The claim holds: `input` is `key || msg || proof`, the proof checks, and `gasAvailable` covers the cost. */
  def claimHolds(verifier: Verifier, input: ByteString, gasAvailable: BigInt): Boolean =
    gasAvailable >= verifier.gasCost && (verifier match
      case Verifier.Secp256k1   => secp256k1(input)
      case Verifier.LeanSphincs => leanSphincs(input)
    )

  private val Secp256k1N: BigInt =
    BigInt("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141", 16)

  private def leftPadAddress(addr: Array[Byte]): ByteString = ByteString(new Array[Byte](12) ++ addr)

  /** `secp256k1_verifier`: exactly 129 bytes, `v` in {0, 1}, `0 < r < N`, low `s`, and the recovered signer is `key`.
    */
  def secp256k1(input: ByteString): Boolean =
    input.length == 129 && {
      val key = input.take(32)
      val msg = input.slice(32, 64).toArray
      val v = input(64) & 0xff
      val r = BigInt(1, input.slice(65, 97).toArray)
      val s = BigInt(1, input.slice(97, 129).toArray)
      v <= 1 && r > 0 && r < Secp256k1N && s > 0 && s <= Secp256k1N / 2 &&
      ECDSASignature(r, s, BigInt(v + ECDSASignature.negativePointSign))
        .publicKey(msg)
        .exists(pub => leftPadAddress(kec256(pub).drop(12)) == key)
    }

  /** `leansphincs_verifier`: exactly `32 + 32 + 7740` bytes and EthLib's `verify(pk, msg, signature)`. */
  def leanSphincs(input: ByteString): Boolean =
    input.length == 64 + LeanSphincsParams.SignatureSize && {
      val bytes = input.toArray
      LeanSphincs.verify(bytes.take(32), bytes.slice(32, 64), bytes.drop(64)) == Right(true)
    }
