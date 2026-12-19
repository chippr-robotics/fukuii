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
  * frame's resolved claim `k || m || key || msg`, both length bytes included, then the `proof` (EIP-8141 @ e20631d9,
  * EIPs PR-12931; both verifiers take a 32-byte `msg`). The claim holds iff the frame's remaining execution gas covers
  * the verifier's cost AND the proof is a valid signature of `msg` under `key`; the gas is compared first, so no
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

    /** `key` = the public key `pk` (36 bytes); `proof` = `signature (5646)` (EIP-8141 @ e20631d9). 21,200 gas: 830
      * Keccak-f[1600] permutations at 25.5 gas each, rounded up (EIP-8141 "leanSPHINCS signatures").
      */
    case LeanSphincs extends Verifier(FrameTransaction.LeanSphincsVerifier, 21200)

  def forAddress(address: Address): Option[Verifier] = Verifier.values.find(_.address == address)

  def isProtocolVerifier(address: Address): Boolean = FrameTransaction.ProtocolVerifiers.contains(address)

  /** The claim holds: `gasAvailable` covers the cost, then `input` (`claim || proof`) verifies. */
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
  def proofFrameClaim(f: Frame, sender: Address, sigHash40: ByteString, warmAccess: BigInt): Option[Boolean] =
    forAddress(f.resolvedTarget(sender)).map { v =>
      warmAccess <= f.executionLimit &&
      claimHolds(v, FrameTransaction.proofInput(f, sigHash40), f.executionLimit - warmAccess)
    }

  private val Secp256k1N: BigInt =
    BigInt("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141", 16)

  private def leftPadAddress(addr: Array[Byte]): ByteString = ByteString(new Array[Byte](12) ++ addr)

  /** The two length bytes a `SECP256K1_VERIFIER` claim starts with: a 32-byte key (the address) and a 32-byte `msg`. */
  private val Secp256k1ClaimLengths: ByteString = ByteString(32, 32)

  /** The length of a `SECP256K1_VERIFIER` input: `0x2020 || key (32) || msg (32) || v (1) || r (32) || s (32)` = 131.
    */
  val Secp256k1InputSize: Int = 2 + 64 + 65

  /** `secp256k1_verifier`: exactly 131 bytes led by `0x2020`, `v` in {0, 1}, `0 < r < N`, low `s`, and the recovered
    * signer is `key`.
    */
  def secp256k1(input: ByteString): Boolean =
    input.length == Secp256k1InputSize && input.take(2) == Secp256k1ClaimLengths && {
      val key = input.slice(2, 34)
      val msg = input.slice(34, 66).toArray
      val v = input(66) & 0xff
      val r = BigInt(1, input.slice(67, 99).toArray)
      val s = BigInt(1, input.slice(99, 131).toArray)
      v <= 1 && r > 0 && r < Secp256k1N && s > 0 && s <= Secp256k1N / 2 &&
      ECDSASignature(r, s, BigInt(v + ECDSASignature.negativePointSign))
        .publicKey(msg)
        .exists(pub => leftPadAddress(kec256(pub).drop(12)) == key)
    }

  /** The `msg` length of a `LEANSPHINCS_VERIFIER` claim. */
  private val LeanSphincsMsgSize: Int = 32

  /** The length of a `LEANSPHINCS_VERIFIER` input: `k || m || pk (36) || msg (32) || signature (5646)` = 5,716
    * (EIP-8141 @ e20631d9: the public key is the claim's `key`, with no key hash and no copy of it in the proof).
    */
  val LeanSphincsInputSize: Int =
    2 + LeanSphincsParams.PublicKeySize + LeanSphincsMsgSize + LeanSphincsParams.SignatureSize

  /** The four zero bytes that extend the 32-byte `msg` to the scheme's 36-byte message. */
  private val MsgPadding: Array[Byte] = new Array[Byte](LeanSphincsParams.MessageLen - LeanSphincsMsgSize)

  /** `leansphincs_verifier` (EIP-8141 @ e20631d9): exactly 5,716 bytes led by `k = 36, m = 32`; then lean-sphincs
    * `verify(pk, msg || 00000000, signature)`. A 5,646-byte string is always one signature, so there is no encoding
    * check to make.
    */
  def leanSphincs(input: ByteString): Boolean =
    val pkSize = LeanSphincsParams.PublicKeySize
    input.length == LeanSphincsInputSize &&
    (input(0) & 0xff) == pkSize && (input(1) & 0xff) == LeanSphincsMsgSize && {
      val bytes = input.toArray
      val pkEnd = 2 + pkSize
      val msgEnd = pkEnd + LeanSphincsMsgSize
      LeanSphincs.verify(
        Arrays.copyOfRange(bytes, 2, pkEnd),
        Arrays.copyOfRange(bytes, pkEnd, msgEnd) ++ MsgPadding,
        Arrays.copyOfRange(bytes, msgEnd, bytes.length)
      ) == Right(true)
    }
