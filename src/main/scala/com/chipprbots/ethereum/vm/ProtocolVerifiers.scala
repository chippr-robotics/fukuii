package com.chipprbots.ethereum.vm

import java.util.Arrays

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincs
import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincsParams
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameTransaction

/** EIP-8141's two claim-only protocol verifiers (EIP-8141 @ 2a8d5a46, "Protocol Verifiers"; EELS `devnets/hegota/0` @
  * 58942c65, `forks/bogota/vm/protocol_verifiers/`), evaluated natively.
  *
  * A protocol verifier is not a precompile: only a PROOF frame targeting its address evaluates it. Its input is the
  * 32-byte `key`, then the 32-byte `msg`, then the `proof`. The claim holds iff the frame's remaining execution gas
  * covers the verifier's cost AND the proof is a valid signature of `msg` under `key`; the gas is compared first, so no
  * verification runs on a budget that does not pay for it. Every other call to the address halts in the called context;
  * that rule, and the delegation-to-verifier rule, live in the VM (EIP-8141 slice 8, T084a) and read
  * [[isProtocolVerifier]].
  *
  * Verification only: fukuii never signs with these schemes (watchword rule 6). secp256k1 is the vetted BouncyCastle
  * recovery the client already uses ([[ECDSASignature]]); leanSPHINCS is [[LeanSphincs]], the port of ethereum/
  * lean-sphincs `formal/Scheme/Spec.lean` at [[LeanSphincsParams.SpecCommit]], the scheme the EIP names.
  */
object ProtocolVerifiers:

  enum Verifier(val address: Address, val gasCost: BigInt):
    /** `key` = signer address, left-padded; `proof` = `v (1) || r (32) || s (32)`. */
    case Secp256k1 extends Verifier(FrameTransaction.Secp256k1Verifier, 3000)

    /** `key` = `keccak256(pk)`; `proof` = `pk (36) || signature (5646)`. 21,200 gas: 830 Keccak-f[1600] permutations at
      * 25.5 gas each, rounded up (EIP-8141 "leanSPHINCS signatures").
      */
    case LeanSphincs extends Verifier(FrameTransaction.LeanSphincsVerifier, 21200)

  def forAddress(address: Address): Option[Verifier] = Verifier.values.find(_.address == address)

  def isProtocolVerifier(address: Address): Boolean = FrameTransaction.ProtocolVerifiers.contains(address)

  /** The claim holds: `gasAvailable` covers the cost, then `input` (`key || msg || proof`) verifies. */
  def claimHolds(verifier: Verifier, input: ByteString, gasAvailable: BigInt): Boolean =
    gasAvailable >= verifier.gasCost && (verifier match
      case Verifier.Secp256k1   => secp256k1(input)
      case Verifier.LeanSphincs => leanSphincs(input)
    )

  /** A proof frame whose resolved target is a protocol verifier: whether its claim holds, `None` for any other target
    * (a contract verifier runs code, a precompile or empty code fails; those are the frame loop's).
    *
    * The frame first pays the access to its target from `limits.execution`. A proof frame's own access set holds the
    * precompiles and the protocol verifiers ("Pure Context"), so the charge is always `warmAccess`; the verifier then
    * runs on what is left ([[claimHolds]]). Reads no state: the frame loop asks it for each such proof frame, and the
    * pool asks it before it reads any state (EIP-8141 "Acceptance Algorithm", step 5).
    */
  def proofFrameClaim(f: Frame, sender: Address, sigHash: ByteString, warmAccess: BigInt): Option[Boolean] =
    forAddress(f.resolvedTarget(sender)).map { v =>
      warmAccess <= f.executionLimit &&
      claimHolds(v, FrameTransaction.proofInput(f, sigHash), f.executionLimit - warmAccess)
    }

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

  /** The length of a `LEANSPHINCS_VERIFIER` input: `key (32) || msg (32) || pk (36) || signature (5646)` = 5,746. */
  val LeanSphincsInputSize: Int = 64 + LeanSphincsParams.PublicKeySize + LeanSphincsParams.SignatureSize

  /** The four zero bytes that extend the 32-byte `msg` to the scheme's 36-byte message. */
  private val MsgPadding: Array[Byte] = new Array[Byte](LeanSphincsParams.MessageLen - 32)

  /** `leansphincs_verifier` (EELS order): exactly 5,746 bytes; `key == keccak256(pk)`, checked before the signature;
    * then lean-sphincs `verify(pk, msg || 00000000, signature)`. A 5,646-byte string is always one signature, so there
    * is no encoding check to make.
    */
  def leanSphincs(input: ByteString): Boolean =
    input.length == LeanSphincsInputSize && {
      val bytes = input.toArray
      val pkEnd = 64 + LeanSphincsParams.PublicKeySize
      val pk = Arrays.copyOfRange(bytes, 64, pkEnd)
      Arrays.equals(kec256(pk), Arrays.copyOfRange(bytes, 0, 32)) &&
      LeanSphincs.verify(
        pk,
        Arrays.copyOfRange(bytes, 32, 64) ++ MsgPadding,
        Arrays.copyOfRange(bytes, pkEnd, bytes.length)
      ) == Right(true)
    }
