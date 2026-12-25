package com.chipprbots.ethereum.blockchain.sync.snap.controller

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncConfig
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.PathNodeStorage

/** SNAP finalization's constants and its config decision (spec 016 M4): the deferred-backfill header-hold timing, the
  * ChainDownloader's empty-header back-off, and whether the backfill of bodies and receipts waits for finalization.
  * Re-exported by `object SNAPSyncController`, so every call site is unchanged.
  */
private[snap] object FinalizationPolicy:

  private[snap] val HeaderHoldTickInterval = 2.seconds
  private[snap] val HeaderHoldWarnIntervalMs = 60000L
  private[snap] val EmptyHeaderBackoff: FiniteDuration = 60.seconds
  private[snap] val HeaderHoldTimerKey = "HeaderHoldTick"

  /** Whether bodies and receipts are held back until SNAP state is finalised (headers keep downloading). */
  private[snap] def chainBackfillDeferredToFinalization(cfg: SNAPSyncConfig): Boolean =
    cfg.chainDownloadEnabled && cfg.deferChainBackfillUntilStateComplete

  /** #1555: true when the pivot state root's own node is not at its position, the empty path of the account trie, with
    * keccak256 equal to `root`. The hand-off's sample then cannot pass (it stops on an absent root), so a lazy hand-off
    * is refused before it. A node at the empty path whose hash differs is an older root's: absent.
    *
    * Read-only. A `false` is not a completeness claim; the sample still decides.
    */
  private[snap] def pathPivotRootAbsent(pathNodes: PathNodeStorage, root: ByteString): Boolean =
    !pathNodes.readAccountNode(Array.emptyByteArray).exists(rlp => java.util.Arrays.equals(kec256(rlp), root.toArray))
