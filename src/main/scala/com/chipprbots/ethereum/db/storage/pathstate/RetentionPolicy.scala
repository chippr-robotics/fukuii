package com.chipprbots.ethereum.db.storage.pathstate

/** Which changeset records a canonical commit deletes (spec 018 data-model 4.5, 4.6).
  *
  * The records of the last `retained` blocks are kept, the anchor's own among them, and the rest are deleted in the
  * batch of the block that puts them below the floor. The two pruning modes differ in how many that is, and in nothing
  * else here: an archive keeps the priors of its records for good in the state history, which is written in the batch
  * that writes the record, so no record goes before its history is there (data-model 15.6).
  *
  * @param retained
  *   how many blocks keep their record, given the anchor's number and the finalized block's, if there is one
  *   ([[StateConfig.retained]])
  */
sealed class RetentionPolicy(retained: (BigInt, Option[BigInt]) => Int):

  /** The lowest height that keeps its record once block `number` is the anchor, or `None` when every record is kept.
    * Never above `number`: the block being committed keeps its own.
    */
  def floor(number: BigInt, finalized: Option[BigInt]): Option[BigInt] = Some(fullReach(number, finalized))

  /** The lowest height whose record is there when the anchor, at `number`, can be moved back as far as this node goes.
    */
  def fullReach(number: BigInt, finalized: Option[BigInt]): BigInt =
    (number - retained(number, finalized) + 1).max(0).min(number)

  /** How many heights one batch prunes when the floor is `behind` heights above what has been pruned. Following the
    * head it is one or two; after a floor that jumped (an archive that kept every record, a state synced again far
    * above the last one) it catches up in larger steps, each still one read for a height that has no record.
    */
  def heightsPerBatch(behind: BigInt): Int =
    if behind <= RetentionPolicy.FollowingHeights then RetentionPolicy.FollowingHeights
    else behind.min(RetentionPolicy.CatchUpHeights).toInt

object RetentionPolicy:
  val FollowingHeights: Int = ChangesetStorage.DefaultPruneHeights

  /** The most heights a batch prunes, whichever way it comes to. */
  val CatchUpHeights: Int = 1024

  def apply(config: StateConfig): RetentionPolicy = new RetentionPolicy(config.retained)

  /** Every record is kept: what a test that is not about retention runs on. No node does. */
  val KeepAll: RetentionPolicy = new RetentionPolicy((_, _) => 0):
    override def floor(number: BigInt, finalized: Option[BigInt]): Option[BigInt] = None
