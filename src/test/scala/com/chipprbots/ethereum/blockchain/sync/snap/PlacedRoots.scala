package com.chipprbots.ethereum.blockchain.sync.snap

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.mpt.BranchNode
import com.chipprbots.ethereum.mpt.HashNode
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.mpt.NullNode

/** State roots a spec can put at the empty path, where a lazy hand-off looks for the pivot's root (spec 018 C8a: it is
  * refused while that node is absent). Each is a branch over two nodes stored nowhere, so a healing coordinator that
  * finds the root there can never report the trie complete: what hands off is what the spec does.
  */
object PlacedRoots:

  private def node(tag: Int): MptNode =
    val children = Array.fill[MptNode](16)(NullNode)
    Seq(0, 1).foreach(i => children(i) = HashNode(Array.fill[Byte](32)((tag ^ (0x40 + i)).toByte)))
    BranchNode(children, None)

  private lazy val byRoot: Map[ByteString, Array[Byte]] =
    (0 to 255).map { tag =>
      val n = node(tag)
      ByteString(n.hash) -> n.encode
    }.toMap

  def root(tag: Int): ByteString = ByteString(node(tag).hash)

  /** Puts `root`, one of [[root]]'s, at the empty path of the account trie, over what is there. */
  def place(source: DataSource, root: ByteString): Unit =
    new PathNodeStorage(source).writeAccountNode(Array.emptyByteArray, byRoot(root))
