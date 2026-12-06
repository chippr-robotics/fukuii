package com.chipprbots.ethereum.crypto.leansphincs

import org.bouncycastle.crypto.digests.KeccakDigest

import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincsParams.*

/** A leanSPHINCS public key: `PK.seed (16 bytes) || PK.root (16 bytes)`. Every 32-byte string is one (EthLib
  * `decodePublicKey`: length is the only check).
  */
opaque type LeanSphincsPublicKey = Array[Byte]

object LeanSphincsPublicKey:
  def fromBytes(bytes: Array[Byte]): Either[LeanSphincsError, LeanSphincsPublicKey] =
    if bytes.length == PublicKeySize then Right(bytes.clone())
    else Left(LeanSphincsError.BadPublicKeySize(bytes.length))

  extension (pk: LeanSphincsPublicKey) def toArray: Array[Byte] = pk.clone()

/** A leanSPHINCS signature: 7740 bytes. Every 7740-byte string decodes to exactly one signature (EthLib
  * `decodeSignature`), which is what lets EIP-8141 say that the encoding is unique.
  */
opaque type LeanSphincsSignature = Array[Byte]

object LeanSphincsSignature:
  def fromBytes(bytes: Array[Byte]): Either[LeanSphincsError, LeanSphincsSignature] =
    if bytes.length == SignatureSize then Right(bytes.clone())
    else Left(LeanSphincsError.BadSignatureSize(bytes.length))

  extension (sig: LeanSphincsSignature) def toArray: Array[Byte] = sig.clone()

/** The 32-byte message leanSPHINCS signs: a digest, never a document. */
opaque type LeanSphincsMessage = Array[Byte]

object LeanSphincsMessage:
  def fromBytes(bytes: Array[Byte]): Either[LeanSphincsError, LeanSphincsMessage] =
    if bytes.length == MessageLen then Right(bytes.clone())
    else Left(LeanSphincsError.BadMessageSize(bytes.length))

  extension (msg: LeanSphincsMessage) def toArray: Array[Byte] = msg.clone()

/** Bytes that do not parse. A well-formed signature that does not verify is an ordinary `false`, not an error. */
enum LeanSphincsError:
  case BadPublicKeySize(actual: Int)
  case BadSignatureSize(actual: Int)
  case BadMessageSize(actual: Int)

/** leanSPHINCS verification, ported from ethereum/EthLib `EthLib/Cryptography/Sphincs/Verify.lean` (and the modules it
  * imports: Address, TweakableHash, Encoding, Ots, Tree, Fors, Digest, Serialization) at
  * [[LeanSphincsParams.EthLibCommit]], the commit EIP-8141 names for `LEANSPHINCS_VERIFIER`.
  *
  * Verification is public: nothing here is constant time, and nothing needs to be. Signing is not shipped; the test
  * sources carry a reference signer to check the known answers end to end.
  *
  * Cost: a constant 515 Keccak-f[1600] permutations, whatever the input (EthLib `VERIFY_PERMUTATIONS`), so the gas the
  * EIP charges before calling this bounds the work.
  */
object LeanSphincs:

  /** `Ver(PK, M, sigma)` on raw bytes, as EIP-8141's `leansphincs_verify(key, msg, signature)` is called: exact lengths
    * or an error, then a yes or a no.
    */
  def verify(
      publicKey: Array[Byte],
      message: Array[Byte],
      signature: Array[Byte]
  ): Either[LeanSphincsError, Boolean] =
    for
      pk <- LeanSphincsPublicKey.fromBytes(publicKey)
      msg <- LeanSphincsMessage.fromBytes(message)
      sig <- LeanSphincsSignature.fromBytes(signature)
    yield verify(pk, msg, sig)

  def verify(pk: LeanSphincsPublicKey, msg: LeanSphincsMessage, sig: LeanSphincsSignature): Boolean =
    new Verifier(pk.toArray, msg.toArray, sig.toArray).run()

  // ── Offsets of the signature fields (EthLib Serialization: forsOffset, bottomOffset, middleOffset, topOffset) ──
  private[leansphincs] val ForsOffset: Int = RandomizerLen
  private[leansphincs] val BottomOffset: Int = ForsOffset + ForsTrees * TreeOpeningSize
  private[leansphincs] val MiddleOffset: Int = BottomOffset + layerSigSize(LowerHeight)
  private[leansphincs] val TopOffset: Int = MiddleOffset + layerSigSize(LowerHeight)

  /** The three layers of the hypertree, from the bottom: `(layer number, height, index bits below it)`. */
  final private[leansphincs] case class Layer(number: Int, height: Int, below: Int)
  private[leansphincs] val Bottom: Layer = Layer(0, LowerHeight, 0)
  private[leansphincs] val Middle: Layer = Layer(1, LowerHeight, LowerHeight)
  private[leansphincs] val Top: Layer = Layer(2, TopHeight, 2 * LowerHeight)

  /** `K_l(idx) = (l, tau, e)`: the one-time key of a layer on the way from index `idx` up (EthLib `OtsKey.ofIndex`). */
  private[leansphincs] def keyTree(layer: Layer, idx: Long): Long = idx >>> (layer.below + layer.height)
  private[leansphincs] def keyLeaf(layer: Layer, idx: Long): Int = ((idx >>> layer.below) % (1L << layer.height)).toInt

  /** `enc(l, tau, t, u1, u2, u3)`: 4 + 12 + 4 + 4 + 4 + 4 bytes, big-endian; the tree is a 96-bit word. */
  private[leansphincs] def adrs(layer: Int, tree: Long, tpe: Int, keyPair: Int, word2: Int, word3: Int): Array[Byte] =
    val out = new Array[Byte](AdrsLen)
    putInt(out, 0, layer)
    // bytes 4..7 are the high 32 bits of the 96-bit tree word: always zero
    putLong(out, 8, tree)
    putInt(out, 16, tpe)
    putInt(out, 20, keyPair)
    putInt(out, 24, word2)
    putInt(out, 28, word3)
    out

  private def putInt(out: Array[Byte], at: Int, v: Int): Unit =
    out(at) = (v >>> 24).toByte
    out(at + 1) = (v >>> 16).toByte
    out(at + 2) = (v >>> 8).toByte
    out(at + 3) = v.toByte

  private def putLong(out: Array[Byte], at: Int, v: Long): Unit =
    putInt(out, at, (v >>> 32).toInt)
    putInt(out, at + 4, v.toInt)

  /** The hash: Keccak-256 (original padding), one digest per caller, never shared between threads. */
  final private[leansphincs] class Hasher:
    private val digest = new KeccakDigest(256)
    private val out = new Array[Byte](32)

    def keccak(parts: Array[Byte]*): Array[Byte] =
      digest.reset()
      parts.foreach(p => digest.update(p, 0, p.length))
      val res = new Array[Byte](32)
      digest.doFinal(res, 0)
      res

    /** `Th(PK.seed, ADRS, M) = Trunc_16(H(PK.seed || ADRS || M))`. */
    def th(pkSeed: Array[Byte], adrsBytes: Array[Byte], payload: Array[Byte]): Array[Byte] =
      digest.reset()
      digest.update(pkSeed, 0, pkSeed.length)
      digest.update(adrsBytes, 0, adrsBytes.length)
      digest.update(payload, 0, payload.length)
      digest.doFinal(out, 0)
      java.util.Arrays.copyOf(out, N)

  /** Bit-level read of `base_2b`: `width` bits from bit `offset`, most significant bit first; bits past the end are 0.
    */
  private[leansphincs] def msbField(x: Array[Byte], offset: Int, width: Int): Int =
    var value = 0
    var j = 0
    while j < width do
      val p = offset + j
      val byteIx = p / 8
      val b = if byteIx < x.length then x(byteIx) & 0xff else 0
      value = 2 * value + ((b >>> (7 - p % 8)) & 1)
      j += 1
    value

  /** `H_msg(R, PK.seed, PK.root, M)`: the first 34 bytes of `H(Z || BE32(0)) || H(Z || BE32(1))`. */
  private[leansphincs] def hMsg(
      h: Hasher,
      rho: Array[Byte],
      pkSeed: Array[Byte],
      pkRoot: Array[Byte],
      msg: Array[Byte]
  ): Array[Byte] =
    val z = rho ++ pkSeed ++ pkRoot ++ msg
    val calls = (0 until DigestCalls).flatMap { i =>
      val ctr = new Array[Byte](4)
      putInt(ctr, 0, i)
      h.keccak(z, ctr).toSeq
    }
    calls.take(DigestBytes).toArray

  /** `idx = tree * 2^8 + leaf` and the 24 FORS leaves the digest names (EthLib `digestIndex`, `digestLeaves`). */
  private[leansphincs] def digestIndex(d: Array[Byte]): Long =
    var tree = 0L
    (0 until TreeIndexBytes).foreach(i => tree = (tree << 8) | (d(MdBytes + i) & 0xff))
    tree = tree % (1L << (Height - LowerHeight))
    var leaf = 0L
    (0 until LeafIndexBytes).foreach(i => leaf = (leaf << 8) | (d(MdBytes + TreeIndexBytes + i) & 0xff))
    leaf = leaf % (1L << LowerHeight)
    tree * (1L << LowerHeight) + leaf

  private[leansphincs] def digestLeaves(d: Array[Byte]): Array[Int] =
    Array.tabulate(ForsTrees)(kappa => msbField(d, ForsHeight * kappa, ForsHeight))

  /** The 64 two-bit digits of a 16-byte digest, or `None` when they do not sum to the target (EthLib `codeword?`). */
  private[leansphincs] def codeword(d: Array[Byte]): Option[Array[Int]] =
    val x = Array.tabulate(Chains)(i => ((d(i / 4) & 0xff) >>> (6 - 2 * (i % 4))) & 3)
    if x.sum == TargetSum then Some(x) else None

  /** FORS address of node `j` at height `z` of instance `idx` (EthLib `adrsFors`). */
  private[leansphincs] def adrsFors(idx: Long, z: Int, j: Int): Array[Byte] =
    adrs(0, keyTree(Bottom, idx), AdrsForsTree, keyLeaf(Bottom, idx), z, j)

  /** Tree index of node `j` at height `z` of FORS tree `kappa`: `kappa 2^(a - z) + j`. */
  private[leansphincs] def forsTreeIndex(kappa: Int, z: Int, j: Int): Int = kappa * (1 << (ForsHeight - z)) + j

  /** `Merkle.climb`: from the node at (level 0, index), hashing each parent at its own position, siblings in order. */
  private[leansphincs] def climb(
      startIndex: Int,
      leaf: Array[Byte],
      siblings: IndexedSeq[Array[Byte]],
      nodeHash: (Int, Int, Array[Byte], Array[Byte]) => Array[Byte]
  ): Array[Byte] =
    var level = 0
    var index = startIndex
    var current = leaf
    siblings.foreach { sibling =>
      val (left, right) = if index % 2 == 0 then (current, sibling) else (sibling, current)
      level += 1
      index = index / 2
      current = nodeHash(level, index, left, right)
    }
    current

  final private class Verifier(pk: Array[Byte], msg: Array[Byte], sig: Array[Byte]):
    private val h = new Hasher
    private val pkSeed = java.util.Arrays.copyOfRange(pk, 0, N)
    private val pkRoot = java.util.Arrays.copyOfRange(pk, N, 2 * N)

    private def slice(from: Int, len: Int): Array[Byte] = java.util.Arrays.copyOfRange(sig, from, from + len)

    def run(): Boolean =
      val d = hMsg(h, slice(0, RandomizerLen), pkSeed, pkRoot, msg)
      val idx = digestIndex(d)
      val forsPk = forsRecover(idx, digestLeaves(d))
      val root =
        for
          bottomRoot <- layerRoot(Bottom, idx, forsPk, BottomOffset)
          middleRoot <- layerRoot(Middle, idx, bottomRoot, MiddleOffset)
          topRoot <- layerRoot(Top, idx, middleRoot, TopOffset)
        yield topRoot
      root.exists(r => java.util.Arrays.equals(r, pkRoot))

    /** `Fors.recover`: each tree's root from its opening, tree 0 first, then `T_k` over the roots. */
    private def forsRecover(idx: Long, leaves: Array[Int]): Array[Byte] =
      val roots = Array.tabulate(ForsTrees) { kappa =>
        val base = ForsOffset + kappa * TreeOpeningSize
        val s = leaves(kappa)
        val secret = slice(base, N)
        val path = (0 until ForsHeight).map(z => slice(base + N + z * N, N))
        val leaf = h.th(pkSeed, adrsFors(idx, 0, forsTreeIndex(kappa, 0, s)), secret)
        climb(
          s,
          leaf,
          path,
          (level, index, left, right) =>
            h.th(pkSeed, adrsFors(idx, level, forsTreeIndex(kappa, level, index)), left ++ right)
        )
      }
      h.th(
        pkSeed,
        adrs(0, keyTree(Bottom, idx), AdrsForsRoots, keyLeaf(Bottom, idx), 0, 0),
        roots.flatten
      )

    /** The root one layer's signature leads to from the message it signs, or `None` if its counter gives no codeword.
      */
    private def layerRoot(layer: Layer, idx: Long, layerMsg: Array[Byte], offset: Int): Option[Array[Byte]] =
      val tree = keyTree(layer, idx)
      val leafIx = keyLeaf(layer, idx)
      val counterBytes = slice(offset, CounterLen)
      val encoded = h.th(pkSeed, adrs(layer.number, tree, AdrsWotsEnc, leafIx, 0, 0), layerMsg ++ counterBytes)
      codeword(encoded).map { x =>
        val ends = (0 until Chains).map { i =>
          var value = slice(offset + CounterLen + i * N, N)
          var mu = x(i)
          while mu < ChainLength - 1 do
            value = h.th(pkSeed, adrs(layer.number, tree, AdrsWotsHash, leafIx, i, mu), value)
            mu += 1
          value
        }
        val otsLeaf = h.th(pkSeed, adrs(layer.number, tree, AdrsWotsPk, leafIx, 0, 0), ends.toArray.flatten)
        val pathOffset = offset + CounterLen + Chains * N
        val path = (0 until layer.height).map(z => slice(pathOffset + z * N, N))
        climb(
          leafIx,
          otsLeaf,
          path,
          (level, index, left, right) =>
            h.th(pkSeed, adrs(layer.number, tree, AdrsTree, 0, level, index), left ++ right)
        )
      }
