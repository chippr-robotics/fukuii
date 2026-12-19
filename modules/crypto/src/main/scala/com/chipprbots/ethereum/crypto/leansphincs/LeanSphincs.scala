package com.chipprbots.ethereum.crypto.leansphincs

import org.bouncycastle.crypto.digests.KeccakDigest

import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincsParams.*

/** A leanSPHINCS public key: `P (20 bytes) || root (20 bytes)`. Every 40-byte string is one (Spec.lean `verify`: the
  * length is the only check).
  */
opaque type LeanSphincsPublicKey = Array[Byte]

object LeanSphincsPublicKey:
  def fromBytes(bytes: Array[Byte]): Either[LeanSphincsError, LeanSphincsPublicKey] =
    if bytes.length == PublicKeySize then Right(bytes.clone())
    else Left(LeanSphincsError.BadPublicKeySize(bytes.length))

  extension (pk: LeanSphincsPublicKey) def toArray: Array[Byte] = pk.clone()

/** A leanSPHINCS signature: 6,772 bytes. Every 6,772-byte string is read as exactly one signature, with no check before
  * hashing, which is what lets EIP-8141 say that the encoding is unique.
  */
opaque type LeanSphincsSignature = Array[Byte]

object LeanSphincsSignature:
  def fromBytes(bytes: Array[Byte]): Either[LeanSphincsError, LeanSphincsSignature] =
    if bytes.length == SignatureSize then Right(bytes.clone())
    else Left(LeanSphincsError.BadSignatureSize(bytes.length))

  extension (sig: LeanSphincsSignature) def toArray: Array[Byte] = sig.clone()

/** The 40-byte message leanSPHINCS signs (`MSG_LEN`). EIP-8141's verifier passes its 40-byte `msg` unchanged
  * (ethereum/EIPs#12932): no padding.
  */
opaque type LeanSphincsMessage = Array[Byte]

object LeanSphincsMessage:
  def fromBytes(bytes: Array[Byte]): Either[LeanSphincsError, LeanSphincsMessage] =
    if bytes.length == MessageLen then Right(bytes.clone())
    else Left(LeanSphincsError.BadMessageSize(bytes.length))

  extension (msg: LeanSphincsMessage) def toArray: Array[Byte] = msg.clone()

/** Bytes of the wrong length. A well-formed signature that does not verify is an ordinary `false`, not an error. */
enum LeanSphincsError:
  case BadPublicKeySize(actual: Int)
  case BadSignatureSize(actual: Int)
  case BadMessageSize(actual: Int)

/** leanSPHINCS verification, ported definition by definition from ethereum/lean-sphincs `formal/Scheme/Spec.lean`
  * (`verify`, `verifyLayer`, `wotsPkFromSig`, `digits`, `forsPkFromSig`, `digest`, `position`, `climb`, `adrs`, `th`)
  * at [[LeanSphincsParams.SpecCommit]], the scheme EIP-8141 with ethereum/EIPs#12932 names for `LEANSPHINCS_VERIFIER`.
  *
  * Verification is public: nothing here is constant time, and nothing needs to be. Signing is not shipped; the test
  * sources carry a reference signer to check the known answers end to end.
  *
  * Cost: at most 900 Keccak-256 calls (920 Keccak-f[1600] permutations), whatever the input: the digit sum of every
  * accepted one-time signature is fixed, so its chains take exactly `V (W - 1) - T` steps, and a layer whose sum is not
  * `T` stops before its chains. The gas EIP-8141 charges before calling this therefore bounds the work.
  */
object LeanSphincs:

  /** `verify(pk, m, sig)` on raw bytes: exact lengths or an error, then a yes or a no. Spec.lean answers `false` for a
    * wrong length; the error keeps the reason, and a caller that needs Spec.lean's answer compares with `Right(true)`.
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
    new Verifier(new Hasher, pk.toArray, msg.toArray, sig.toArray).run()

  /** As [[verify]], with the caller's hasher, so a test can count the Keccak-256 calls a verification makes. */
  private[leansphincs] def verifyWith(h: Hasher, pk: Array[Byte], msg: Array[Byte], sig: Array[Byte]): Boolean =
    new Verifier(h, pk, msg, sig).run()

  // ── Offsets of the signature fields: R, FORS, then each layer from the bottom ──
  private[leansphincs] val ForsOffset: Int = N
  private[leansphincs] val LayerOffsets: IndexedSeq[Int] =
    LayerHeights.scanLeft(ForsOffset + ForsTrees * TreeOpeningSize)((at, h) => at + layerSigSize(h)).take(3)

  /** `position(index, layer)`: the `(tree, leaf)` of the index at a layer. */
  private[leansphincs] def positionTree(index: Long, layer: Int): Long =
    (index >>> LayerHeights.take(layer).sum) >>> LayerHeights(layer)

  private[leansphincs] def positionLeaf(index: Long, layer: Int): Int =
    ((index >>> LayerHeights.take(layer).sum) & ((1L << LayerHeights(layer)) - 1)).toInt

  /** `adrs layer tree typ keypair word2 word3`: 1 + 8 + 1 + 4 + 4 + 4 bytes, big-endian. */
  private[leansphincs] def adrs(
      layer: Int,
      tree: Long,
      tpe: Int,
      keyPair: Int = 0,
      word2: Int = 0,
      word3: Int = 0
  ): Array[Byte] =
    val out = new Array[Byte](AdrsLen)
    out(0) = layer.toByte
    putInt(out, 1, (tree >>> 32).toInt)
    putInt(out, 5, tree.toInt)
    out(9) = tpe.toByte
    putInt(out, 10, keyPair)
    putInt(out, 14, word2)
    putInt(out, 18, word3)
    out

  private[leansphincs] def be32(v: Int): Array[Byte] =
    val out = new Array[Byte](4)
    putInt(out, 0, v)
    out

  private def putInt(out: Array[Byte], at: Int, v: Int): Unit =
    out(at) = (v >>> 24).toByte
    out(at + 1) = (v >>> 16).toByte
    out(at + 2) = (v >>> 8).toByte
    out(at + 3) = v.toByte

  /** Keccak-256 (original padding), one digest per caller, never shared between threads. Counts its calls. */
  final private[leansphincs] class Hasher:
    private val digest = new KeccakDigest(256)
    private val out = new Array[Byte](32)
    private var count = 0L

    def calls: Long = count

    def keccak(parts: Array[Byte]*): Array[Byte] =
      digest.reset()
      parts.foreach(p => digest.update(p, 0, p.length))
      val res = new Array[Byte](32)
      digest.doFinal(res, 0)
      count += 1
      res

    /** `th P address x = Trunc_N(Keccak256(P || address || x))`. */
    def th(p: Array[Byte], address: Array[Byte], x: Array[Byte]): Array[Byte] =
      digest.reset()
      digest.update(p, 0, p.length)
      digest.update(address, 0, address.length)
      digest.update(x, 0, x.length)
      digest.doFinal(out, 0)
      count += 1
      java.util.Arrays.copyOf(out, N)

  /** `digits`: the `V` digits of what a one-time key signs, 4 bits each, most significant first, from the whole
    * (untruncated) Keccak-256 of `P || ADRSc(ENCODING) || M || counter`.
    */
  private[leansphincs] def digits(
      h: Hasher,
      p: Array[Byte],
      layer: Int,
      tree: Long,
      leaf: Int,
      m: Array[Byte],
      counter: Array[Byte]
  ): Array[Int] =
    val d = h.keccak(p, adrs(layer, tree, AdrsEncoding, leaf), m, counter)
    Array.tabulate(Chains)(i => ((d(i / 2) & 0xff) >>> (if i % 2 == 0 then 4 else 0)) & 0xf)

  /** `digest R P root m`: the 30-bit hypertree index (the bottom layer lowest) and the `K` FORS indices.
    *
    * Spec.lean: the FORS indices are the first `K A` bits of the first 22 bytes of the digest; the index is the next 4
    * bytes, big-endian, modulo `2^25`, above the low 5 bits of the byte after them.
    */
  private[leansphincs] def digest(
      h: Hasher,
      r: Array[Byte],
      p: Array[Byte],
      root: Array[Byte],
      m: Array[Byte]
  ): (Long, Array[Int]) =
    val d = h.keccak(r, p, root, Frame, m)
    var upper = 0L
    var i = 0
    while i < UpperIndexBytes do
      upper = upper << 8 | (d(ForsDigestBytes + i) & 0xffL)
      i += 1
    val bottom = LayerHeights(0)
    val index =
      (upper % (1L << UpperIndexBits)) * (1L << bottom) + (d(ForsDigestBytes + UpperIndexBytes) & 0xff) % (1 << bottom)
    (index, Array.tabulate(ForsTrees)(c => msbField(d, ForsHeight * c, ForsHeight)))

  /** `width` bits from bit `offset`, most significant bit first. */
  private[leansphincs] def msbField(x: Array[Byte], offset: Int, width: Int): Int =
    var value = 0
    var j = 0
    while j < width do
      val bit = offset + j
      value = 2 * value + (((x(bit / 8) & 0xff) >>> (7 - bit % 8)) & 1)
      j += 1
    value

  /** `climb node value index path`: the root from a leaf and its siblings; `node z i x` hashes the children `x` of node
    * `i` at height `z`.
    */
  private[leansphincs] def climb(
      value0: Array[Byte],
      index: Long,
      path: IndexedSeq[Array[Byte]],
      node: (Int, Long, Array[Byte]) => Array[Byte]
  ): Array[Byte] =
    var value = value0
    var z = 0
    while z < path.length do
      val children = if ((index >>> z) & 1L) == 0 then value ++ path(z) else path(z) ++ value
      value = node(z + 1, index >>> (z + 1), children)
      z += 1
    value

  /** `forsNode P tree leaf c z i`: node `i` at height `z` of FORS tree `c`, at tree index `c 2^(A - z) + i`. */
  private[leansphincs] def forsAdrs(tree: Long, leaf: Int, c: Int, z: Int, i: Long): Array[Byte] =
    adrs(0, tree, AdrsForsTree, leaf, z, (c.toLong * (1L << (ForsHeight - z)) + i).toInt)

  final private class Verifier(h: Hasher, pk: Array[Byte], msg: Array[Byte], sig: Array[Byte]):
    private val p = java.util.Arrays.copyOfRange(pk, 0, N)
    private val root = java.util.Arrays.copyOfRange(pk, N, 2 * N)

    private def slice(from: Int, len: Int): Array[Byte] = java.util.Arrays.copyOfRange(sig, from, from + len)

    def run(): Boolean =
      val (index, indices) = digest(h, slice(0, N), p, root, msg)
      var m: Option[Array[Byte]] = Some(forsPkFromSig(index, indices))
      var layer = 0
      while layer < LayerHeights.length && m.isDefined do
        m = verifyLayer(index, layer, m.get)
        layer += 1
      m.exists(java.util.Arrays.equals(_, root))

    /** `forsPkFromSig`: each tree's root from its opening, tree 0 first, then `th` over the roots. */
    private def forsPkFromSig(index: Long, indices: Array[Int]): Array[Byte] =
      val tree = positionTree(index, 0)
      val leaf = positionLeaf(index, 0)
      val roots = Array.tabulate(ForsTrees) { c =>
        val at = ForsOffset + c * TreeOpeningSize
        val s = indices(c)
        val leafHash = h.th(p, forsAdrs(tree, leaf, c, 0, s), slice(at, N))
        val path = (0 until ForsHeight).map(z => slice(at + N + z * N, N))
        climb(leafHash, s, path, (z, i, x) => h.th(p, forsAdrs(tree, leaf, c, z, i), x))
      }
      h.th(p, adrs(0, tree, AdrsForsRoots, leaf), roots.flatten)

    /** `verifyLayer`: the root a layer's signature reaches from `m`, or `None` if its digits do not sum to `T`. */
    private def verifyLayer(index: Long, layer: Int, m: Array[Byte]): Option[Array[Byte]] =
      val tree = positionTree(index, layer)
      val leaf = positionLeaf(index, layer)
      val at = LayerOffsets(layer)
      val x = digits(h, p, layer, tree, leaf, m, slice(at, CounterLen))
      Option.when(x.sum == TargetSum) {
        val ends = Array.tabulate(Chains) { i =>
          var value = slice(at + CounterLen + i * N, N)
          var j = x(i)
          while j < ChainLength - 1 do
            value = h.th(p, adrs(layer, tree, AdrsChain, leaf, i, j), value)
            j += 1
          value
        }
        val pk = h.th(p, adrs(layer, tree, AdrsWotsPk, leaf), ends.flatten)
        val pathAt = at + WotsSigSize
        val path = (0 until LayerHeights(layer)).map(z => slice(pathAt + z * N, N))
        climb(pk, leaf, path, (z, i, x) => h.th(p, adrs(layer, tree, AdrsTree, 0, z, i.toInt), x))
      }
