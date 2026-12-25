package com.chipprbots.ethereum.db.storage

import com.chipprbots.ethereum.db.storage.pathstate.StateLayout

/** The format of a whole database (spec 018 data-model 4.4, 5.2): one number, under the AppState key `db.format`, over
  * every column family and not the state alone.
  *
  * '''The rule.''' Any change to the bytes a released build has written raises [[Current]]: a changeset record or its
  * key, a row key, the text of `state.anchor`, the key or the value format of any column family. So does any change of
  * what stored bytes '''mean''', though none of them changes: a new marker an older build would have to honour and does
  * not know, a row that may now be absent, an order of writes a start relies on. A release that raises it reads every
  * format since 1 and upgrades a database in place; it asks no one to sync again. It writes the higher number, synced,
  * '''before''' its first write in the new format, so that a build that does not know the format never finds such a
  * write under a number it takes for its own.
  *
  * The number is written with the genesis, in the write that says who created the database
  * ([[AppStateStorage.markDatadirCreated]]). Every database begins with one: a sync and a checkpoint start from a
  * stored genesis, and the hand-off of a sync refuses a database without the number.
  *
  * A later release that adds a column family raises the number too, but an older build does not get to read it: RocksDB
  * does not open a database with a family it is not given, and `RocksDbDataSource` says why. A release that has no more
  * use for a family goes on opening it, and may drop it only in the upgrade of a database. The stratum event store
  * (`<datadir>/pool-events`, `EventOutbox`) is a RocksDB of its own, which this number is not of: it has its own
  * version, `EventOutbox.StoreVersion`, and refuses every other.
  */
object DatabaseFormat:

  val Key: String = "db.format"

  /** The format this build writes, and the highest it opens. */
  val Current: Int = 1

  /** Why a database may not be opened by this build, by its number; `None` when it may.
    *
    * A database of the hash layout made before there was a number has none, and is [[StateLayoutGuard]]'s to judge. One
    * whose layout stamp is this build's was given a number in the same batch, so there a missing number is damage.
    *
    * @param layout
    *   the database's `state.layout`, if it has one
    * @param stored
    *   its `db.format`, if it has one
    */
  def refusal(layout: Option[String], stored: Option[String]): Option[String] =
    stored match
      case Some(text) =>
        // as it is written: digits with no zero before them
        text match
          case Number(digits) if BigInt(digits) <= Current => None
          case Number(digits) =>
            Some(
              s"This data directory is of database format $digits, and this build knows formats up to $Current: it " +
                "was written by a later version of fukuii. Start that version, or a later one, on it."
            )
          case _ => Some(s"This data directory's database format cannot be read ($Key = '$text'). $Damaged")
      case None if layout.contains(StateLayout.PathLive2) =>
        Some(
          s"This data directory holds its state in the layout '${StateLayout.PathLive2}' and has no database format " +
            s"($Key), which is written with it: it is damaged. $Damaged"
        )
      case None => None

  /** What to do with a damaged one. */
  private val Damaged =
    "Restore the data directory from a backup; or stop the node, move or delete the rocksdb directory under the data " +
      "directory, and start again: the node syncs from the beginning."

  /** [[refusal]] for a database as it is on disk. Reads only. */
  def refusalOf(appState: AppStateStorage): Option[String] =
    refusal(appState.getStateLayout(), appState.getDatabaseFormat())

  private val Number = "([1-9][0-9]*)".r
