package com.chipprbots.ethereum.chainspec

import java.nio.file.Path

import cats.data.NonEmptyList

import scala.util.Try
import scala.util.control.NonFatal

import com.chipprbots.ethereum.db.dataSource.RocksDbReadOnly
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BlockHeadersStorage
import com.chipprbots.ethereum.db.storage.BlockNumberMappingStorage
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Role

import DatadirChainRecord.Never

/** The datadir's head, as the compatibility check compares it (spec 024 DC-6, data-model §7).
  *
  * @param number
  *   the best block number: on a datadir mid-SNAP, the pivot, which the datadir has synced past as far as the rule
  *   cares
  * @param timestamp
  *   the best header's timestamp, read only when a timestamp activation changed; `None` when the header is missing
  */
final case class DatadirHead(number: BigInt, timestamp: () => Option[Long])

/** The record a datadir keeps as AppState stores it: three strings, or none on a datadir from before spec 024 or one
  * whose first start ended before the record was written.
  */
final case class StoredDatadirRecord(chainKey: String, genesisHash: String, schedule: String)

/** Whether a datadir may be opened for the requested chain and schedule (spec 024 DC-6, FR-005).
  *
  * go-ethereum's `ChainConfig.CheckCompatible`, as core-geth applies it to ETC: an activation that changed is refused
  * when the recorded or the requested value is at or below the head (block number, or the head's timestamp for a
  * timestamp fork); one that is still in the future of both may move, and the record is rewritten. Every change is
  * accepted while the head is genesis. Where go-ethereum rewinds, fukuii refuses: a SNAP-synced datadir has no state to
  * rewind to. The chain id is refused once EIP-155 is behind the head. The terminal total difficulty is recorded and
  * not compared, as in go-ethereum.
  *
  * The genesis is not compared here: `GenesisDataLoader` already refuses a datadir whose stored genesis is not the
  * chain's, and the record's hash is the stored one.
  */
object DatadirCompatibility:

  /** `Right(None)`: nothing to write. `Right(Some(r))`: compatible, and the record to write is `r`. */
  type Outcome = Either[NonEmptyList[ChainSpecError], Option[DatadirChainRecord]]

  /** The check on open, from what AppState holds. A datadir with no record passes: the record is written once the
    * genesis is stored (first start), or from the stored genesis (a datadir from before spec 024).
    */
  def onOpen(
      stored: Option[StoredDatadirRecord],
      chainKey: String,
      config: BlockchainConfig,
      head: DatadirHead
  ): Outcome =
    stored match
      case None => Right(None)
      case Some(s) =>
        for
          genesis <- GenesisHash
            .parse(s.genesisHash)
            .toRight(one(ChainSpecError.DatadirRecordUnreadable("chain.spec.genesisHash", s"'${s.genesisHash}'")))
          schedule <- DatadirChainRecord
            .parseSchedule(s.schedule)
            .left
            .map(d => one(ChainSpecError.DatadirRecordUnreadable("chain.spec.forkSchedule", d)))
          recorded = DatadirChainRecord(s.chainKey, genesis, schedule)
          outcome <- check(recorded, DatadirChainRecord.of(chainKey, genesis, config), head)
        yield outcome

  /** The check as a node start runs it, on the datadir's AppState: the refusal, one line per error, or the record it
    * rewrote (committed synchronously before this returns). Reads the head header only when a timestamp fork changed.
    */
  def atStart(
      appState: AppStateStorage,
      reader: BlockchainReader,
      chainKey: String,
      config: BlockchainConfig
  ): Either[String, Option[DatadirChainRecord]] =
    val head = headOf(
      appState,
      () => reader.getBestBlockHeader,
      number => reader.getBlockHeaderByNumber(number)
    )
    onOpen(appState.getDatadirChainRecord(), chainKey, config, head) match
      case Left(errors) => Left(errors.toList.map(_.render).mkString("\n"))
      case Right(rewritten) =>
        rewritten.foreach(r => appState.putDatadirChainRecord(r).commitSync())
        Right(rewritten)

  /** The datadir's head as a node start reads it: shared by [[atStart]] and the read-only check, so the two cannot
    * disagree about the head.
    */
  private def headOf(
      appState: AppStateStorage,
      bestHeader: () => Option[BlockHeader],
      headerByNumber: BigInt => Option[BlockHeader]
  ): DatadirHead =
    // On the unified layout the start-up reconcile may move the best block to the held state's block, after this check:
    // the higher of the two is the head, so a change between them is not passed.
    val number = appState.getBestBlockNumber().max(appState.getStateAnchor().fold(BigInt(0))(_.number))
    // Before the start-up repairs: a best-block row whose hash names no header (what `fixDatabase` repairs) falls back to
    // the header the number index names, so a repairable datadir is not refused as headless.
    DatadirHead(number, () => bestHeader().orElse(headerByNumber(number)).map(_.unixTimestamp.toLong))

  /** What the read-only check found. */
  enum ReadOnlyResult:
    /** There is no database in the datadir: nothing was created. */
    case NoDatabase(dir: Path)

    /** The database could not be opened or read. */
    case Unreadable(message: String)

    /** The check ran. `stored` is the record the datadir holds; `outcome` what [[onOpen]] says of it: `Right(None)`
      * nothing to change (or no record), `Right(Some(r))` the next start would rewrite the record as `r`, `Left` the
      * start would refuse.
      */
    case Checked(stored: Option[StoredDatadirRecord], outcome: Outcome)

  /** [[atStart]] on a datadir opened read-only (`<datadir>/rocksdb`), for `fukuii chains validate --datadir`: the same
    * head, the same [[onOpen]], and nothing written, not even the rewrite a node start commits. Safe while a node has
    * the database open ([[RocksDbReadOnly]]). Only AppState and the headers are read.
    */
  def readOnly(datadir: Path, chainKey: String, config: BlockchainConfig): ReadOnlyResult =
    RocksDbReadOnly.open(datadir.resolve(DatabaseDir)) match
      case Left(RocksDbReadOnly.Unavailable.NoDatabase(dir)) => ReadOnlyResult.NoDatabase(dir)
      case Left(other)                                       => ReadOnlyResult.Unreadable(other.message)
      case Right(db) =>
        try
          val appState = new AppStateStorage(db)
          val headers = new BlockHeadersStorage(db)
          val numbers = new BlockNumberMappingStorage(db)
          val head = headOf(
            appState,
            () => headers.get(appState.getBestBlockInfo().hash),
            number => numbers.get(number).flatMap(headers.get)
          )
          com.chipprbots.ethereum.db.storage.DatabaseFormat.refusalOf(appState) match
            case Some(why) => ReadOnlyResult.Unreadable(why)
            case None =>
              val stored = appState.getDatadirChainRecord()
              ReadOnlyResult.Checked(stored, onOpen(stored, chainKey, config, head))
        catch case NonFatal(e) => ReadOnlyResult.Unreadable(s"${e.getClass.getSimpleName}: ${e.getMessage}")
        finally db.close()

  /** The database directory under a datadir (`fukuii.db.rocksdb.path` is `<datadir>/rocksdb/`). */
  val DatabaseDir = "rocksdb"

  /** Writes the record when the datadir has none and its genesis is stored: on a first start once the genesis is, and
    * once on a datadir from before spec 024, from the genesis it holds (which `GenesisDataLoader` has checked).
    */
  def recordIfAbsent(
      appState: AppStateStorage,
      reader: BlockchainReader,
      chainKey: String,
      config: BlockchainConfig
  ): Option[DatadirChainRecord] =
    if appState.getDatadirChainRecord().isDefined then None
    else
      reader.getBlockHeaderByNumber(0).map { genesis =>
        val record = DatadirChainRecord.of(chainKey, genesis.hash.value, config)
        appState.putDatadirChainRecord(record).commitSync()
        record
      }

  /** The role beside the chain (spec 023 data-model §4): a datadir recorded for another role is refused, one with no
    * role yet (a first start, or a datadir from before spec 023 S2) is accepted.
    */
  def roleAtStart(appState: AppStateStorage, role: Role): Either[String, Unit] =
    appState.getFleetRole().filter(_ != role.key).map(Role.datadirOwnedByOtherRole(_, role)).toLeft(())

  /** Records `role` when the datadir has a chain record and no role; whether it did (a role implies a chain record).
    * Its own synced write, after the chain record: a crash between the two leaves no role, which the next start records
    * from its configuration, as for a datadir from before spec 023 S2. In that one crash window a restart under another
    * role is recorded as that role (vault, accepted: the role is the operator's choice).
    */
  def recordRoleIfAbsent(appState: AppStateStorage, role: Role): Boolean =
    appState.getDatadirChainRecord().isDefined && appState.getFleetRole().isEmpty && {
      appState.putFleetRole(role.key).commitSync()
      true
    }

  def check(recorded: DatadirChainRecord, requested: DatadirChainRecord, head: DatadirHead): Outcome =
    if recorded.chainKey != requested.chainKey then
      Left(one(ChainSpecError.DatadirChainKeyMismatch(recorded.chainKey, requested.chainKey)))
    else if recorded == requested then Right(None)
    else if head.number == 0 then Right(Some(requested))
    else
      val keys = (recorded.schedule.keySet ++ requested.schedule.keySet).toSeq.sorted
      lazy val headTime = head.timestamp()
      val errors = keys.flatMap { key =>
        val was = recorded.schedule.getOrElse(key, Never)
        val now = requested.schedule.getOrElse(key, Never)
        if was == now || DatadirChainRecord.InformationalKeys(key) then None
        else if DatadirChainRecord.isCorrection(requested.chainKey, key, was, now) then None
        else if key == DatadirChainRecord.ChainIdKey then chainIdChange(was, now, requested, head)
        else if DatadirChainRecord.ValueKeys(key) then
          // in force from genesis, and the head is past it
          Some(ChainSpecError.ForkScheduleIncompatible(key, was, now, s"block ${head.number}", None))
        else if DatadirChainRecord.DaoValueKeys(key) then
          val guard = recorded.schedule.getOrElse(DatadirChainRecord.DaoGuardKey, Never)
          Option.when(reachedBlock(guard, head.number))(
            ChainSpecError.ForkScheduleIncompatible(key, was, now, s"block ${head.number}", None)
          )
        else if DatadirChainRecord.isTimestampKey(key) then
          headTime match
            case None => Some(ChainSpecError.DatadirHeadHeaderMissing(key, head.number))
            case Some(t) =>
              Option.when(reachedTime(was, t) || reachedTime(now, t))(
                ChainSpecError
                  .ForkScheduleIncompatible(key, was, now, s"timestamp ${java.lang.Long.toUnsignedString(t)}", None)
              )
        else
          Option.when(reachedBlock(was, head.number) || reachedBlock(now, head.number))(
            ChainSpecError.ForkScheduleIncompatible(key, was, now, s"block ${head.number}", rewindTo(was, now))
          )
      }
      NonEmptyList.fromList(errors.toList).toLeft(Some(requested))

  private def one(e: ChainSpecError) = NonEmptyList.one(e)

  private def number(v: String): Option[BigInt] = if v == Never then None else Try(BigInt(v)).toOption

  /** A value the datadir has synced past. A value that is not a number cannot be compared, so it counts as reached: a
    * damaged record refuses rather than passes.
    */
  private def reachedBlock(v: String, head: BigInt): Boolean =
    v != Never && number(v).forall(_ <= head)

  private def reachedTime(v: String, head: Long): Boolean =
    v != Never && Try(java.lang.Long.parseUnsignedLong(v)).toOption.forall(t =>
      java.lang.Long.compareUnsigned(t, head) <= 0
    )

  private def rewindTo(was: String, now: String): Option[BigInt] =
    (number(was).toList ++ number(now).toList).minOption.map(b => (b - 1).max(0))

  private def chainIdChange(was: String, now: String, requested: DatadirChainRecord, head: DatadirHead) =
    val guard = requested.schedule.getOrElse(DatadirChainRecord.ChainIdGuardKey, Never)
    Option.when(reachedBlock(guard, head.number))(
      ChainSpecError.ForkScheduleIncompatible(DatadirChainRecord.ChainIdKey, was, now, s"block ${head.number}", None)
    )
