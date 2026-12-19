package com.chipprbots.ethereum.crypto.leansphincs

import java.nio.charset.StandardCharsets.US_ASCII

/** The leanSPHINCS parameter set, the one place it is written down.
  *
  * Source: ethereum/lean-sphincs `formal/Scheme/Spec.lean` at commit 27c690a43fef4df2077002ab50bbbd0fd5c79f49, the
  * 160-bit scheme EIP-8141 with ethereum/EIPs#12932 (hegota-devnet-1) names for `LEANSPHINCS_VERIFIER`, and the one
  * leanVM bindings-v0.25.0 implements. A change is a re-pin: edit this object and the vectors under
  * `crypto/src/test/resources/leansphincs/` together.
  *
  * SLH-DSA (FIPS 205) with WOTS+C one-time keys: FORS of 17 trees of height 10 under a hypertree of three layers of
  * heights 5, 5 and 20 from the bottom; Keccak-256 truncated to 20 bytes; 22-byte compressed addresses (FIPS 205
  * `ADRSc`, Section 11.2).
  */
object LeanSphincsParams:

  /** The lean-sphincs commit this parameter set and every vector in the tests come from. */
  val SpecCommit: String = "27c690a43fef4df2077002ab50bbbd0fd5c79f49"

  /** `N`: bytes of a hash value, of `P` and of a Merkle node. */
  val N: Int = 20

  /** The heights of the three layers of trees, the bottom layer first: 30 in all (`LAYERS`). */
  val LayerHeights: IndexedSeq[Int] = IndexedSeq(5, 5, 20)

  /** The height of the whole hypertree: the bits of a leaf index. */
  val Height: Int = LayerHeights.sum

  /** FORS: `K` trees of height `A`. */
  val ForsTrees: Int = 17
  val ForsHeight: Int = 10

  /** WOTS+C: `V` chains of `W` positions, digits of sum `T`. */
  val Chains: Int = 40
  val ChainLength: Int = 16
  val TargetSum: Int = 375

  /** Bytes of the signed message (`MSG_LEN`). EIP-8141 passes its 40-byte `msg` unchanged (ethereum/EIPs#12932). */
  val MessageLen: Int = 40

  /** Bytes of a WOTS+C counter, a big-endian 32-bit word. */
  val CounterLen: Int = 4

  /** Bytes of the compressed address: layer 1, tree 8, type 1, key pair 4, word 2 4, word 3 4. */
  val AdrsLen: Int = 22

  /** Bytes of a public key: `P || root`. */
  val PublicKeySize: Int = 2 * N

  /** Bytes of one FORS tree's opening: the secret, then the path. */
  val TreeOpeningSize: Int = (ForsHeight + 1) * N

  /** Bytes of the one-time signature of a layer: counter and chain values. */
  val WotsSigSize: Int = CounterLen + Chains * N

  /** Bytes of one layer's signature of the given height: the one-time signature, then the path. */
  def layerSigSize(height: Int): Int = WotsSigSize + height * N

  /** Bytes of a signature (`SIG`): 6,772. */
  val SignatureSize: Int = N + ForsTrees * TreeOpeningSize + LayerHeights.map(layerSigSize).sum

  /** The scheme's name, ASCII: the key-expansion tag (signing only). */
  val Tag: Array[Byte] = "leanSPHINCS".getBytes(US_ASCII)

  /** The context of a message, 18 bytes: the parameter set. */
  val Context: Array[Byte] = "leanSPHINCS:160-v1".getBytes(US_ASCII)

  /** FIPS 205's framing of a message under a context: `0x00 || len(CONTEXT) || CONTEXT`. */
  val Frame: Array[Byte] = Array[Byte](0, Context.length.toByte) ++ Context

  /** Pruning profiles of the signer: it keeps the first `2^b` leaves of the top tree. The verifier does not see them.
    */
  val StandardProfileB: Int = 10
  val AutomatedProfileB: Int = 20

  /** Bytes of the message digest that hold the `K` FORS indices, `A` bits each: 22 (`(K A + 7) / 8`). */
  val ForsDigestBytes: Int = (ForsTrees * ForsHeight + 7) / 8

  /** Bits of the hypertree index above the bottom layer, and the bytes `digest` reads them from: 25 bits from 4. */
  val UpperIndexBits: Int = Height - LayerHeights(0)
  val UpperIndexBytes: Int = (UpperIndexBits + 7) / 8

  // ── Address types: 0 to 6 are FIPS 205's ──
  val AdrsChain: Int = 0
  val AdrsWotsPk: Int = 1
  val AdrsTree: Int = 2
  val AdrsForsTree: Int = 3
  val AdrsForsRoots: Int = 4
  val AdrsWotsPrf: Int = 5
  val AdrsForsPrf: Int = 6
  val AdrsEncoding: Int = 7
  val AdrsSurrogate: Int = 8
  val AdrsKeys: Int = 9
