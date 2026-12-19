package com.chipprbots.ethereum.crypto.leansphincs

import org.bouncycastle.crypto.digests.SHAKEDigest

import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincs.*
import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincsParams.*

/** TEST ONLY. Key generation and signing ported from ethereum/lean-sphincs `formal/Scheme/Spec.lean` (`keygen`, `sign`,
  * `randomizer`, `signLayer`, `wotsSign`, `forsSign`, `secrets`, `merkle`) at [[LeanSphincsParams.SpecCommit]], to
  * check the Spec.lean known answers end to end and to make fresh signatures for the negative tests. Not constant time,
  * keeps secrets in plain arrays, and must never be used for a real key: fukuii ships verification only.
  *
  * Only the standard profile (`b = 10`) is practical here: the automated profile builds all 2^20 top leaves.
  */
object LeanSphincsReferenceSigner:

  /** The secret key of Spec.lean (`SecretKey`): seed, public parameter, randomizer secret, root, profile, the kept part
    * of the top tree (levels, leaves first) and the surrogates above it.
    */
  final case class SecretKey(
      s: Array[Byte],
      p: Array[Byte],
      prf: Array[Byte],
      root: Array[Byte],
      b: Int,
      kept: Vector[Vector[Array[Byte]]],
      surrogates: Vector[Array[Byte]]
  ):
    def publicKey: Array[Byte] = p ++ root

  def shake256(length: Int, parts: Array[Byte]*): Array[Byte] =
    val d = new SHAKEDigest(256)
    parts.foreach(x => d.update(x, 0, x.length))
    val out = new Array[Byte](length)
    d.doFinal(out, 0, length)
    out

  /** `secrets P S count address`: `count` secrets from one SHAKE256 call, `N` bytes each, in order. */
  def secrets(p: Array[Byte], s: Array[Byte], count: Int, address: Array[Byte]): Vector[Array[Byte]] =
    shake256(count * N, p, address, s).grouped(N).toVector

  /** `merkle`: the levels of a tree, leaves first. */
  private def merkle(
      leaves: Vector[Array[Byte]],
      height: Int,
      node: (Int, Long, Array[Byte]) => Array[Byte]
  ): Vector[Vector[Array[Byte]]] =
    (1 to height)
      .scanLeft(leaves)((low, z) => Vector.tabulate(low.size / 2)(i => node(z, i, low(2 * i) ++ low(2 * i + 1))))
      .toVector

  private def path(levels: Vector[Vector[Array[Byte]]], height: Int, leaf: Long): Vector[Array[Byte]] =
    Vector.tabulate(height)(z => levels(z)(((leaf >>> z) ^ 1).toInt))

  final private class Ops(val h: Hasher, p: Array[Byte], s: Array[Byte]):
    def chain(layer: Int, tree: Long, leaf: Int, i: Int, v0: Array[Byte], start: Int, stop: Int): Array[Byte] =
      (start until stop).foldLeft(v0)((v, j) => h.th(p, adrs(layer, tree, AdrsChain, leaf, i, j), v))

    def wotsSecrets(layer: Int, tree: Long, leaf: Int): Vector[Array[Byte]] =
      secrets(p, s, Chains, adrs(layer, tree, AdrsWotsPrf, leaf))

    def wotsPk(layer: Int, tree: Long, leaf: Int): Array[Byte] =
      val ends =
        wotsSecrets(layer, tree, leaf).zipWithIndex.map((x, i) => chain(layer, tree, leaf, i, x, 0, ChainLength - 1))
      h.th(p, adrs(layer, tree, AdrsWotsPk, leaf), ends.toArray.flatten)

    def treeNode(layer: Int, tree: Long): (Int, Long, Array[Byte]) => Array[Byte] =
      (z, i, x) => h.th(p, adrs(layer, tree, AdrsTree, 0, z, i.toInt), x)

    /** `wotsSign`: the least counter whose digits sum to `T`, then the chains to the digits. */
    def wotsSign(layer: Int, tree: Long, leaf: Int, m: Array[Byte]): Array[Byte] =
      val (c, x) = Iterator
        .from(0)
        .map(c => c -> digits(h, p, layer, tree, leaf, m, be32(c)))
        .find(_._2.sum == TargetSum)
        .get
      val values = wotsSecrets(layer, tree, leaf).zipWithIndex.map((v, i) => chain(layer, tree, leaf, i, v, 0, x(i)))
      be32(c) ++ values.toArray.flatten

  /** `keygen S b`. */
  def keygen(s: Array[Byte], b: Int = StandardProfileB): SecretKey =
    require(s.length == 32)
    // The profile in P's place: TAG, then N - 12 zero bytes and b, so the 11-byte tag and the profile fill N bytes.
    val o = shake256(N + 32, Tag, new Array[Byte](N - 12), Array(b.toByte), adrs(0, 0, AdrsKeys), s)
    val p = o.take(N)
    val prf = o.drop(N)
    val ops = new Ops(new Hasher, p, s)
    val node = ops.treeNode(2, 0)
    val kept = merkle(Vector.tabulate(1 << b)(j => ops.wotsPk(2, 0, j)), b, node)
    val top = LayerHeights(2)
    val surrogates = if b < top then secrets(p, s, top - b, adrs(2, 0, AdrsSurrogate)) else Vector.empty
    val root = surrogates.zipWithIndex.foldLeft(kept(b)(0))((r, sj) => node(b + sj._2 + 1, 0, r ++ sj._1))
    SecretKey(s, p, prf, root, b, kept, surrogates)

  /** The base of the randomizer search: the first `N` bytes of `Keccak256(prf || P || FRAME || m)`. */
  def randomizerBase(sk: SecretKey, m: Array[Byte]): Array[Byte] =
    new Hasher().keccak(sk.prf, sk.p, Frame, m).take(N)

  private def beN(x: BigInt): Array[Byte] =
    val raw = x.toByteArray.dropWhile(_ == 0)
    new Array[Byte](N - raw.length) ++ raw

  /** `randomizer`: the first `R` from the base on (big-endian, modulo `2^(8 N)`) whose top leaf is a kept one. */
  def randomizer(sk: SecretKey, m: Array[Byte]): (Array[Byte], Long, Array[Int]) =
    val h = new Hasher
    val r0 = BigInt(1, randomizerBase(sk, m))
    Iterator
      .from(0)
      .map { i =>
        val r = beN((r0 + i).mod(BigInt(1) << (8 * N)))
        val (index, indices) = digest(h, r, sk.p, sk.root, m)
        (r, index, indices)
      }
      .find((_, index, _) => positionLeaf(index, 2) < (1 << sk.b))
      .get

  /** `sign sk m`. */
  def sign(sk: SecretKey, m: Array[Byte]): Array[Byte] =
    require(m.length == MessageLen)
    val ops = new Ops(new Hasher, sk.p, sk.s)
    val h = ops.h
    val (r, index, indices) = randomizer(sk, m)
    val tree0 = positionTree(index, 0)
    val leaf0 = positionLeaf(index, 0)
    val (roots, openings) = indices.toVector.zipWithIndex.map { (s, c) =>
      val node = (z: Int, i: Long, x: Array[Byte]) => h.th(sk.p, forsAdrs(tree0, leaf0, c, z, i), x)
      val sk0 = secrets(sk.p, sk.s, 1 << ForsHeight, adrs(0, tree0, AdrsForsPrf, leaf0, 0, c * (1 << ForsHeight)))
      val levels = merkle(sk0.zipWithIndex.map((x, j) => node(0, j, x)), ForsHeight, node)
      (levels(ForsHeight)(0), sk0(s) ++ path(levels, ForsHeight, s).toArray.flatten)
    }.unzip
    var m1 = h.th(sk.p, adrs(0, tree0, AdrsForsRoots, leaf0), roots.toArray.flatten)
    val layers = (0 until 3).map { layer =>
      val tree = positionTree(index, layer)
      val leaf = positionLeaf(index, layer)
      val wots = ops.wotsSign(layer, tree, leaf, m1)
      if layer < 2 then
        val height = LayerHeights(layer)
        val leaves = Vector.tabulate(1 << height)(j => ops.wotsPk(layer, tree, j))
        val levels = merkle(leaves, height, ops.treeNode(layer, tree))
        m1 = levels(height)(0)
        wots ++ path(levels, height, leaf).toArray.flatten
      else wots ++ path(sk.kept, sk.b, leaf).toArray.flatten ++ sk.surrogates.toArray.flatten
    }
    r ++ openings.toArray.flatten ++ layers.toArray.flatten

  /** `wotsPk P S layer tree leaf` and `wotsSecrets`, for the key-generation known answers. */
  def wotsPk(p: Array[Byte], s: Array[Byte], layer: Int, tree: Long, leaf: Int): Array[Byte] =
    new Ops(new Hasher, p, s).wotsPk(layer, tree, leaf)

  def wotsSecrets(p: Array[Byte], s: Array[Byte], layer: Int, tree: Long, leaf: Int): Vector[Array[Byte]] =
    new Ops(new Hasher, p, s).wotsSecrets(layer, tree, leaf)
