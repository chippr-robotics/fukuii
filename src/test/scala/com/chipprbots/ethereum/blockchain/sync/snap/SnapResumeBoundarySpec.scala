package com.chipprbots.ethereum.blockchain.sync.snap

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.mpt.BranchNode
import com.chipprbots.ethereum.mpt.ExtensionNode
import com.chipprbots.ethereum.mpt.HashNode
import com.chipprbots.ethereum.mpt.MptTraversals
import com.chipprbots.ethereum.testing.Tags.*

/** Proves the boundary argument behind resuming an account range from a mid-range cursor (hash scheme).
  *
  * A range is built in two StackTrie runs: a prefix run that is `suspend()`ed (emitted nodes kept, open spine dropped)
  * and a fresh suffix run started at the cursor, possibly against a DIFFERENT root (pivot change). The on-disk node set
  * is then healed against the target trie the way state healing does it: walk from the root, fetch a node only when it
  * is missing, never descend into a node that is present.
  *
  * The two properties that make that walk correct:
  *   1. present ⇒ complete: every target-trie node that is on disk has its whole target subtree on disk (so stopping at
  *      present nodes never leaves a hole); 2. after the walk, every node of the target trie is on disk, and only a
  *      handful (the seam) had to be fetched.
  */
class SnapResumeBoundarySpec extends AnyFlatSpec with Matchers:

  private def key(i: Int): Array[Byte] = kec256(BigInt(i).toByteArray)
  private def value(i: Int, salt: Int): Array[Byte] = kec256(BigInt(i * 7 + salt).toByteArray) ++ kec256(
    BigInt(i).toByteArray
  )

  private def sorted(keys: Seq[Array[Byte]]): Seq[Array[Byte]] =
    keys.sortWith((a, b) => java.util.Arrays.compareUnsigned(a, b) < 0)

  /** (childPath, childHash) pairs of a node stored at `path`. Only hashed children are stored separately. */
  private def childPaths(path: ByteString, blob: Array[Byte]): Seq[(ByteString, ByteString)] =
    MptTraversals.decodeNode(blob) match
      case b: BranchNode =>
        b.children.toSeq.zipWithIndex.collect { case (HashNode(h), i) => (path ++ ByteString(i.toByte), ByteString(h)) }
      case e: ExtensionNode =>
        e.next match
          case HashNode(h) => Seq((path ++ e.sharedKey, ByteString(h)))
          case _           => Seq.empty
      case _ => Seq.empty

  private def buildPath(
      pairs: Seq[(Array[Byte], Array[Byte])],
      into: mutable.Map[ByteString, Array[Byte]],
      skipLeft: Boolean,
      finish: SnapPathTrie => Unit
  ): Unit =
    val t = new SnapPathTrie(
      owner = ByteString.empty,
      skipLeftBoundary = skipLeft,
      writePath = (p, _, b) => into.update(ByteString(p), b),
      deleteExact = p => into.remove(ByteString(p))
    )
    pairs.foreach { case (k, v) => t.update(k, v) }
    finish(t)

  private def checkPathSeamHealing(
      modifiedPrefixKeys: Set[Int],
      cursorIdx: Int = 1234,
      staleOlderAttempt: Boolean = true
  ): Int =
    val n = 3000
    val keys = sorted((0 until n).map(key))
    def targetValue(i: Int): Array[Byte] = if modifiedPrefixKeys.contains(i) then value(i, 1) else value(i, 0)
    def prefixValue(i: Int): Array[Byte] = if modifiedPrefixKeys.contains(i) then value(i, 99) else value(i, 0)

    val target = mutable.Map.empty[ByteString, Array[Byte]]
    var targetRoot = ByteString.empty
    buildPath(keys.indices.map(i => keys(i) -> targetValue(i)), target, skipLeft = false, t => targetRoot = t.commit())

    // Disk starts with a complete trie from an even older attempt (stale nodes at many paths), then the prefix run
    // (suspended at the cursor) and the resumed suffix run (left boundary skipped) write over it.
    val disk = mutable.Map.empty[ByteString, Array[Byte]]
    if staleOlderAttempt then
      buildPath(keys.indices.map(i => keys(i) -> value(i, 5)), disk, skipLeft = false, _.commit())
    if cursorIdx == 0 then
      // No resume: a single run over the whole range (baseline).
      buildPath(keys.indices.map(i => keys(i) -> targetValue(i)), disk, skipLeft = false, _.commit())
    else
      buildPath((0 until cursorIdx).map(i => keys(i) -> prefixValue(i)), disk, skipLeft = false, _.suspend())
      buildPath((cursorIdx until n).map(i => keys(i) -> targetValue(i)), disk, skipLeft = true, _.commit())

    def presentAt(path: ByteString, hash: ByteString): Boolean =
      disk.get(path).exists(b => ByteString(kec256(b)) == hash)

    // Heal: fetch a node only when the node at its path is absent or has the wrong hash; never descend into a match.
    var fetched = 0
    val queue = mutable.Queue((ByteString.empty, targetRoot))
    while queue.nonEmpty do
      val (p, h) = queue.dequeue()
      if !presentAt(p, h) then
        val blob = target(p)
        disk.update(p, blob)
        fetched += 1
        queue.enqueueAll(childPaths(p, blob))

    // Every node of the target trie is now at its path with the right hash: walk the target from the root.
    val walk = mutable.Stack((ByteString.empty, targetRoot))
    var checked = 0
    while walk.nonEmpty do
      val (p, h) = walk.pop()
      withClue(s"path ${p.map(_.toInt).mkString(",")}: ")(presentAt(p, h) shouldBe true)
      checked += 1
      walk.pushAll(childPaths(p, disk(p)))
    checked shouldBe target.size
    fetched

  "A range resumed from a mid-range cursor" should "heal correctly over stale nodes from an older attempt" taggedAs UnitTest in {
    val fetched = checkPathSeamHealing(modifiedPrefixKeys = Set(3, 400, 800, 1000, 1233))
    fetched should be > 0
    fetched should be < 120
  }

  it should "heal correctly with an unchanged prefix and an empty disk (left boundary must stay skipped)" taggedAs UnitTest in {
    // Regression: SnapPathTrie used to disarm its left-boundary filter at the first non-boundary node, then wrote an
    // ancestor of the skipped first node whose content verified — a verified node with a missing child (hole).
    checkPathSeamHealing(Set.empty, staleOlderAttempt = false) should be > 0
  }

  it should "heal correctly with a changed prefix and an empty disk" taggedAs UnitTest in {
    checkPathSeamHealing(Set(3, 400, 800, 1000, 1233), staleOlderAttempt = false) should be > 0
  }

  "A range downloaded in one run" should "heal correctly over stale nodes from an older attempt (baseline)" taggedAs UnitTest in {
    checkPathSeamHealing(Set(3, 400, 800, 1000, 1233), cursorIdx = 0) should be >= 0
  }
