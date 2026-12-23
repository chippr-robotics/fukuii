package com.chipprbots.ethereum.db.storage.pathstate

/** The mark of an offline chain import that has not given the head its undo depth yet (`state.import-incomplete`,
  * B-1145). Such an import writes no changeset record for the blocks far below its last one: on the way there the head
  * stands on blocks that cannot be moved back.
  *
  *   - '''Set''' in the batch of each block written without a record.
  *   - '''Removed''' in the batch of the first block that leaves the head with every record retention keeps below it
  *     ([[RetentionPolicy.fullReach]]): for an import that ends where it was to end, its last block. Not at the first
  *     block with a record: a head a few records deep cannot follow the reorganisation a synced node follows. It does
  *     not matter who commits that block, nor whether an import with a higher or a lower last block set the mark: what
  *     is looked at is the records that are there, and never what an import meant to do.
  *   - Removed with the state, by a clear or by the destruction for a new genesis.
  *
  * A node does not start on a datadir that has it, unless it is told to (`state.import.accept-incomplete`).
  *
  * @param recordsFrom
  *   the height from which the import that set it was to write records
  */
final case class StateImportIncomplete(recordsFrom: BigInt)

object StateImportIncomplete:
  val Key: String = "state.import-incomplete"

  def encode(mark: StateImportIncomplete): String = s"v1:${mark.recordsFrom}"

  /** @throws IllegalStateException
    *   for a value this build did not write: never taken for no mark
    */
  def decode(value: String): StateImportIncomplete =
    value.split(":", 2) match
      case Array("v1", height) if height.nonEmpty && height.forall(c => c >= '0' && c <= '9') =>
        StateImportIncomplete(BigInt(height))
      case _ => throw new IllegalStateException(s"$Key holds '$value', which this version cannot read")

  /** What it means for a node on this datadir, and the ways out of it. The same files again are one only where the
    * import was interrupted: a run that adds no block changes nothing, and one that adds fewer blocks than retention
    * keeps does not finish it.
    */
  def describe(mark: StateImportIncomplete, head: BigInt, recordsKeptFrom: Option[BigInt]): String =
    val undo = recordsKeptFrom.fold(BigInt(0))(from => (head - from + 1).max(0))
    s"An offline chain import into this data directory did not finish. It writes no undo (changeset) records below " +
      s"block ${mark.recordsFrom}, and the head, block $head, can be moved back by $undo block(s) only: a " +
      "reorganisation deeper than that would make a node sync its state again. It is finished once blocks added above " +
      "the head give it the whole undo depth that fukuii.state.retention keeps. If the import was interrupted, run " +
      "`fukuii <network> import <file>` again with the same files: it goes on from the head. If it stopped at a bad " +
      s"block, or its files end at or below block $head, the same files cannot finish it: import a corrected or " +
      "continuing file that reaches further. If that file may stop early too, set " +
      "fukuii.state.import.skip-changeset-records = false for it: every block it adds then counts towards the undo " +
      "depth. Or sync again: delete the database directory (fukuii.db.rocksdb.path) and start the node."
