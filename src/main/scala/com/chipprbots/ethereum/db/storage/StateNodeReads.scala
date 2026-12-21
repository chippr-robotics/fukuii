package com.chipprbots.ethereum.db.storage

import com.typesafe.config.Config as TsConfig
import com.typesafe.config.ConfigFactory
import org.slf4j.LoggerFactory

/** Switches of three reads on the block-import path (`fukuii.db.state-node-reads` in `base/db.conf`), so one build can
  * compare each against the code before it on the same database (B-1077). None of them changes a byte the database
  * holds: each pair is the same reads and the same decisions, made another way, and the differential specs compare the
  * two positions write by write.
  *
  * @param pruneBatchedReads
  *   a prune reads its death row's nodes in batches (B-1073, `ReferenceCountNodeStorage.pruneReporting`); false, one
  *   `get` per node.
  * @param upsertBatchedReads
  *   a reference-count update reads the stored records of the nodes it touches in one batch before it computes (B-1074,
  *   `ReferenceCountNodeStorage.storedRecords`); false, one `get` per node when the update first meets it.
  * @param ownWriteHashSkip
  *   a staged block reads the trie nodes it wrote back without a keccak (B-1074, `SerializingMptStorage.ownWrites`);
  *   false, every read is hashed.
  */
final case class StateNodeReads(pruneBatchedReads: Boolean, upsertBatchedReads: Boolean, ownWriteHashSkip: Boolean):

  /** The own-write budget of a staged block's trie storage: 0 (remember nothing) when the skip is off. */
  def stagedOwnWritesBudget: Long = if ownWriteHashSkip then SerializingMptStorage.StagedOwnWritesBudget else 0L

object StateNodeReads:

  val Path: String = "fukuii.db.state-node-reads"

  /** What the code does with no key set: per-key reads and the own-write keccak skip (B-1048 A/B). */
  val Defaults: StateNodeReads =
    // B-1048 c4 A/B: batched reads saved no time without async_io, so they are off; the keccak skip stays on.
    StateNodeReads(pruneBatchedReads = false, upsertBatchedReads = false, ownWriteHashSkip = true)

  /** The switches under [[Path]] of `root`; a missing section or key is its [[Defaults]] value. */
  def fromConfig(root: TsConfig): StateNodeReads =
    if !root.hasPath(Path) then Defaults
    else
      val section = root.getConfig(Path)
      def flag(key: String, default: Boolean): Boolean =
        if section.hasPath(key) then section.getBoolean(key) else default
      StateNodeReads(
        pruneBatchedReads = flag("prune-batched-reads", Defaults.pruneBatchedReads),
        upsertBatchedReads = flag("upsert-batched-reads", Defaults.upsertBatchedReads),
        ownWriteHashSkip = flag("own-write-hash-skip", Defaults.ownWriteHashSkip)
      )

  /** The node's switches, read once from the typesafe config (as `StateReadCacheConfig` reads its section, so the
    * storage classes that ask do not drag the whole node configuration into a unit test), and logged once.
    */
  lazy val configured: StateNodeReads =
    val reads = fromConfig(ConfigFactory.load())
    LoggerFactory
      .getLogger(getClass)
      .info(
        s"state-node-reads: prune-batched-reads=${reads.pruneBatchedReads} " +
          s"upsert-batched-reads=${reads.upsertBatchedReads} own-write-hash-skip=${reads.ownWriteHashSkip}"
      )
    reads
