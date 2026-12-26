package com.chipprbots.ethereum.blockchain.sync

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.db.storage.pathstate.DirectRowMptStorage
import com.chipprbots.ethereum.db.storage.pathstate.PositionRepairs
import com.chipprbots.ethereum.mpt.NibblePath

/** What the recovery scans (`CombinedRecoveryScanner`) read the state through (spec 018 C5b, T219): the anchor's rows,
  * read directly by position and judged against each parent ([[DirectRowMptStorage]]). The scan's root is the anchor's,
  * since no other state has rows to read.
  */
object RecoveryScanStores:

  /** Whether a scan of `root` can read the state: it is the anchor's, and it is held (one raw read). */
  def readable(positions: PositionRepairs, root: ByteString): Boolean =
    positions.anchor.exists(_.stateRoot == root) &&
      scala.util
        .Try(DirectRowMptStorage(positions, root).forOwner(None).holdsNodeAt(NibblePath.Empty, root))
        .getOrElse(false)
