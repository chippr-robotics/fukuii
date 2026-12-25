package com.chipprbots.ethereum.db.storage

import scala.util.control.NonFatal

import com.chipprbots.ethereum.utils.Logger

/** Whether basic pruning may delete a trie node by its reference count (#1692).
  *
  * A count is the number of positions that emitted a node. Block import emits once per position, so its counts are
  * exact. A writer that skips a node already present leaves a count too low where a subtree is shared, and a prune then
  * deletes a node another position still reads: SNAP heal and resume, the checkpoint importer, an old fast sync, and a
  * Path publish over a store that still has holes. Such a datadir keeps every trie node until it is re-synced, and
  * still prunes its death rows, snapshot rows, count rows and undo records.
  *
  * One stamp, `state.refcounts.exact`, on both schemes; the rule is one way, and it fails safe:
  *   - The genesis write sets it (`AppStateStorage.markDatadirCreated`) when the genesis counts every position
  *     (`GenesisDataLoader.countsExact`). Nothing else sets it again: counts can go negative, so a stamp set after a
  *     stretch without pruning, plus a republish, could meet a live node at zero in a death row.
  *   - It is taken away in a synced write before the first write that could count a node short: a checkpoint import
  *     (`AppStateStorage.beginCheckpointImport`). SNAP took it away too while it wrote this store (until spec 018 C8a).
  *   - The one exception to "nothing sets it again": a hash-layout checkpoint import that succeeds, over a datadir that
  *     had it when the import began, puts it back in its final batch (B-377). Archive format version 2 holds a shared
  *     subtree under each position and the importer stores each, so the counts equal block import's.
  *   - A datadir an older binary made has none, whatever it holds, so every one keeps its trie nodes.
  *   - A read that fails answers no.
  */
object RefCountTrust extends Logger:

  /** Read at each prune, since SNAP can start in the same process. */
  def nodesMayBeDeleted(appState: AppStateStorage): Boolean =
    try appState.hasRefCountsExact()
    catch
      case NonFatal(e) =>
        log.error("Could not read whether reference counts can be trusted; trie nodes are kept (#1692)", e)
        false
