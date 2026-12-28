package com.chipprbots.ethereum.blockchain.sync.snap

import org.apache.pekko.util.ByteString

/** The production trie builder with its writes dropped: for a spec that needs a root, not the nodes under it. */
object TestTries:

  def rootOnly(): SnapTrie = new SnapPathTrie(ByteString.empty, skipLeftBoundary = false, (_, _, _) => (), _ => ())

  /** The root of the trie of `leaves`, which are in strictly ascending key order. */
  def rootOf(leaves: Seq[(ByteString, ByteString)]): ByteString =
    val trie = rootOnly()
    leaves.foreach { case (k, v) => trie.update(k.toArray, v.toArray) }
    trie.commit()
