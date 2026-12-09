package com.chipprbots.ethereum.crypto.leansphincs

import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincs.*
import com.chipprbots.ethereum.crypto.leansphincs.LeanSphincsParams.*

/** TEST ONLY. Key generation and signing ported from ethereum/EthLib `Sphincs/KeyGen.lean` and `Sphincs/Sign.lean` at
  * [[LeanSphincsParams.EthLibCommit]], to check the committed `key_gen` and `sign` known answers end to end and to
  * produce fresh signatures for the differential and negative tests. Not constant time, keeps secrets in plain arrays,
  * and must never be used for a real key: fukuii ships verification only.
  */
object LeanSphincsReferenceSigner:

  final case class KeyPair(seed: Array[Byte], publicKey: Array[Byte])

  final private case class Expanded(pkSeed: Array[Byte], skPrf: Array[Byte])

  private def expand(h: Hasher, seed: Array[Byte]): Expanded =
    Expanded(
      h.keccak(SeedTag, seed, Array[Byte](0)).take(N),
      h.keccak(SeedTag, seed, Array[Byte](1))
    )

  private def be32(i: Int): Array[Byte] = Array((i >>> 24).toByte, (i >>> 16).toByte, (i >>> 8).toByte, i.toByte)

  /** A built tree: `levels(z)(j)` is node `j` at height `z`. */
  final private case class Built(levels: Vector[Vector[Array[Byte]]]):
    def root: Array[Byte] = levels.last.head
    def path(leaf: Int): IndexedSeq[Array[Byte]] =
      (0 until levels.size - 1).map(z => levels(z)((leaf >>> z) ^ 1))

  private def build(
      height: Int,
      leaf: Int => Array[Byte],
      node: (Int, Int, Array[Byte], Array[Byte]) => Array[Byte]
  ): Built =
    val leaves = Vector.tabulate(1 << height)(leaf)
    val levels = (1 to height).scanLeft(leaves) { (below, z) =>
      Vector.tabulate(below.size / 2)(j => node(z, j, below(2 * j), below(2 * j + 1)))
    }
    Built(levels.toVector)

  final private class Signer(seed: Array[Byte]):
    val h = new Hasher
    val ex: Expanded = expand(h, seed)
    import ex.pkSeed

    def prf(adrsBytes: Array[Byte]): Array[Byte] = h.th(pkSeed, adrsBytes, seed)

    def chainWalk(layer: Layer, tree: Long, leaf: Int, i: Int, start: Int, steps: Int, v0: Array[Byte]): Array[Byte] =
      var v = v0
      (start until start + steps).foreach(mu =>
        v = h.th(pkSeed, adrs(layer.number, tree, AdrsWotsHash, leaf, i, mu), v)
      )
      v

    def otsLeaf(layer: Layer, tree: Long, leaf: Int): Array[Byte] =
      val ends = (0 until Chains).map { i =>
        val start = prf(adrs(layer.number, tree, AdrsWotsPrf, leaf, i, 0))
        chainWalk(layer, tree, leaf, i, 0, ChainLength - 1, start)
      }
      h.th(pkSeed, adrs(layer.number, tree, AdrsWotsPk, leaf, 0, 0), ends.toArray.flatten)

    def buildLayerTree(layer: Layer, tree: Long): Built =
      build(
        layer.height,
        e => otsLeaf(layer, tree, e),
        (z, j, l, r) => h.th(pkSeed, adrs(layer.number, tree, AdrsTree, 0, z, j), l ++ r)
      )

    def signLayer(layer: Layer, idx: Long, built: Built, msg: Array[Byte]): Array[Byte] =
      val tree = keyTree(layer, idx)
      val leaf = keyLeaf(layer, idx)
      val (counter, x) = Iterator
        .from(0)
        .map(c => c -> codeword(h.th(pkSeed, adrs(layer.number, tree, AdrsWotsEnc, leaf, 0, 0), msg ++ be32(c))))
        .collectFirst { case (c, Some(x)) => (c, x) }
        .get
      val values = (0 until Chains).map { i =>
        val start = prf(adrs(layer.number, tree, AdrsWotsPrf, leaf, i, 0))
        chainWalk(layer, tree, leaf, i, 0, x(i), start)
      }
      be32(counter) ++ values.toArray.flatten ++ built.path(leaf).toArray.flatten

    def publicKey(top: Built): Array[Byte] = pkSeed ++ top.root

    def sign(msg: Array[Byte]): Array[Byte] =
      val top = buildLayerTree(Top, 0)
      val framed = Array[Byte](0, SeedTag.length.toByte) ++ SeedTag ++ msg
      val rho = h.keccak(ex.skPrf, pkSeed, framed).take(N)
      val d = hMsg(h, rho, pkSeed, top.root, msg)
      val idx = digestIndex(d)
      val leaves = digestLeaves(d)
      val forsTree = keyTree(Bottom, idx)
      val forsKeyPair = keyLeaf(Bottom, idx)
      val (openings, roots) = (0 until ForsTrees).map { kappa =>
        val secretOf = (s: Int) => prf(adrs(0, forsTree, AdrsForsPrf, forsKeyPair, 0, forsTreeIndex(kappa, 0, s)))
        val built = build(
          ForsHeight,
          s => h.th(pkSeed, adrsFors(idx, 0, forsTreeIndex(kappa, 0, s)), secretOf(s)),
          (z, j, l, r) => h.th(pkSeed, adrsFors(idx, z, forsTreeIndex(kappa, z, j)), l ++ r)
        )
        (secretOf(leaves(kappa)) ++ built.path(leaves(kappa)).toArray.flatten, built.root)
      }.unzip
      val forsPk = h.th(pkSeed, adrs(0, forsTree, AdrsForsRoots, forsKeyPair, 0, 0), roots.toArray.flatten)
      val bottom = buildLayerTree(Bottom, keyTree(Bottom, idx))
      val middle = buildLayerTree(Middle, keyTree(Middle, idx))
      rho ++ openings.toArray.flatten ++ signLayer(Bottom, idx, bottom, forsPk) ++
        signLayer(Middle, idx, middle, bottom.root) ++ signLayer(Top, idx, top, middle.root)

  def keyGen(seed: Array[Byte]): KeyPair =
    val s = new Signer(seed)
    KeyPair(seed, s.publicKey(s.buildLayerTree(Top, 0)))

  def sign(seed: Array[Byte], message: Array[Byte]): Array[Byte] =
    require(seed.length == 32 && message.length == MessageLen)
    new Signer(seed).sign(message)
