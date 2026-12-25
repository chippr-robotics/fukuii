package com.chipprbots.ethereum.blockchain.sync.snap

import org.apache.pekko.util.ByteString

/** What a SNAP trie builder does: it assembles merkle-patricia trie state from ordered `(key, value)` pairs delivered
  * by remote peers. Its one implementation is [[SnapPathTrie]], which stores each node at its position: exactly one
  * node occupies a path, so what a prior run left stale there must be cleaned up (left-boundary skip, extension-gap
  * cleanup, right-boundary discard). The hash-keyed builder went with the hash layout (spec 018 C8a).
  *
  * The SNAP coordinators ([[actors.AccountRangeCoordinator]], [[actors.StorageRangeCoordinator]]) interact with a trie
  * only through this trait.
  */
trait SnapTrie:

  /** Insert `value` under `key`. Keys must arrive in strictly-ascending nibble order. */
  def update(key: Array[Byte], value: Array[Byte]): Unit

  /** Finalise all pending nodes, flush to storage, and return the 32-byte trie root hash. */
  def commit(): ByteString

  /** Abandon this trie without finalising. Implementations must clean up any partially-written boundary state so that
    * state healing is not disrupted.
    */
  def reset(): Unit

  /** Make every node emitted so far durable, and keep building. Used before an account-range cursor is checkpointed, so
    * a persisted cursor never runs ahead of the trie nodes it implies.
    */
  def flushEmitted(): Unit

  /** Abandon a range mid-way so it can be resumed later from its cursor (geth `commit(false)` + batch write in
    * `saveSyncStatus`): emitted nodes are kept and made durable; the in-memory right boundary (the open spine) is
    * discarded — those nodes are incomplete and are rebuilt by state healing.
    */
  def suspend(): Unit
