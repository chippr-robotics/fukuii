package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.FiniteDuration
import scala.jdk.DurationConverters.*

import com.typesafe.config.Config as TsConfig
import com.typesafe.config.ConfigValueType

import com.chipprbots.ethereum.utils.Hex
import com.chipprbots.ethereum.utils.PruningConfig
import com.chipprbots.ethereum.utils.StateLayoutConfig

/** The configuration of the unified state layout (spec 018 data-model 10): the `state` section of the node's
  * configuration (`base/state.conf`), with the two `pruning` keys it is read with.
  */
final case class StateConfig(
    pathLive: Boolean,
    pruning: StateConfig.Pruning,
    changeset: StateConfig.Changeset,
    retention: StateConfig.Retention,
    overlay: StateConfig.Overlay,
    maxBlocksPerMoveBatch: Int,
    archiveViewReach: Int,
    recovery: StateConfig.Recovery,
    reorgMaxDepth: StateConfig.ReorgDepth,
    chainImport: StateConfig.ChainImport = StateConfig.ChainImport(),
    // gives the state history of an archive up, at a start under `basic` (B-1149)
    dropHistory: Boolean = false,
    // how many requests may read the state history of an archive at once (B-1149)
    archiveMaxHistoryReads: Int = 64,
    // how many blocks below the head an archive keeps the changeset records of (B-1149)
    archiveRecordBlocks: Int = HeadMovePlan.MaxBlocks,
    // what an archive that waits for its operator may be cleared for, once (B-1149): the block it names in its log
    archiveAllowClear: Option[ByteString] = None
):

  /** How many blocks below the anchor keep their changeset record (data-model 4.5), never fewer than the history and
    * never more than the bound.
    *
    * With a finalized block it is the distance to it, with a margin: the consensus client may reorganise down to its
    * finalized block and no further. With none it is `retention.without-finality`: a proof-of-work chain has no such
    * block, and nor has a node whose consensus client has not reported one yet. The history alone (64) is far less than
    * ETC has been reorganised by, and a reorganisation deeper than what is kept is refused and the state synced again
    * (user decision, 2026-11-11).
    *
    * '''Under `archive`''' both the number without a finalized block and the bound are `archive.record-blocks`, and
    * `retention.max-blocks` is not asked. A chain that finalizes still keeps the distance to its finalized block and
    * the margin only, never less than the history. The number is no promise that a branch as long is followed: on proof
    * of work regular sync follows one longer than `sync.max-ready-blocks-queue-size` only up to
    * `sync.max-deep-branch-bytes`. An archive that falls short of a reorganisation stops, and what it would take to go
    * on is its history (data-model 15.6).
    */
  def retained(anchorNumber: BigInt, finalized: Option[BigInt]): Int =
    val (withoutFinality, most) = pruning.mode match
      case StateConfig.Mode.Basic   => (retention.withoutFinality, retention.maxBlocks)
      case StateConfig.Mode.Archive => (archiveRecordBlocks, archiveRecordBlocks)
    val wanted = finalized.fold(BigInt(withoutFinality))(f => anchorNumber - f + retention.finalityMargin)
    wanted.max(pruning.history).min(most).toInt.max(pruning.history)

  /** How far below the head a fork point may lie for a move to be attempted: the retention floor, or a configured depth
    * below it. A configured depth above the floor cannot be honoured, since no record reaches that far.
    */
  def maxReorgDepth(anchorNumber: BigInt, finalized: Option[BigInt]): Int =
    val floor = retained(anchorNumber, finalized)
    reorgMaxDepth match
      case StateConfig.ReorgDepth.Floor        => floor
      case StateConfig.ReorgDepth.Fixed(depth) => depth.min(floor)

object StateConfig:

  /** The two pruning modes of the unified layout: one write path, with different changeset retention. */
  enum Mode:
    /** Changeset records are kept down to the retention floor. */
    case Basic

    /** The state history is kept, and changeset records for `archive.record-blocks` blocks. */
    case Archive

  /** The fewest records an archive may be told to keep: what `basic` keeps. */
  val MinArchiveRecordBlocks: Int = 512

  final case class Pruning(mode: Mode, history: Int)
  final case class Changeset(maxEntriesPerOwnerDelete: Long, maxRecordBytes: Long)
  final case class Retention(finalityMargin: Int, maxBlocks: Int, withoutFinality: Int)
  final case class Overlay(
      maxBytes: Long,
      pinnedMaxBytes: Long,
      maxForwardLayers: Int,
      residentReverseBlocks: Int,
      maxLayerBytes: Long,
      maxViewAgeMoves: Int,
      maxReadsBehindHead: Int,
      maxSharersPerBlockBehindHead: Int,
      nearHeadBlocks: Int = 8,
      maxReadsNearHead: Int = 16
  )
  final case class Recovery(
      maxBlocks: Int,
      escalationRefusals: Int,
      escalationCooldown: FiniteDuration,
      forgetGivenUpBranches: Boolean = false,
      maxCatchUp: Int = 0,
      // B-1341: never fewer than `escalationRefusals`, which an operator may have set above it
      escalationRefusalsAtMost: Int = 256
  )

  /** The offline chain import (B-1145).
    *
    * @param skipRecords
    *   it writes no changeset record for blocks that will be too deep to be reorganised when it ends
    * @param acceptIncomplete
    *   a node starts on a datadir whose import has not finished ([[StateImportIncomplete]])
    */
  final case class ChainImport(skipRecords: Boolean = true, acceptIncomplete: Boolean = false)

  enum ReorgDepth:
    /** The retention floor: what the changeset records cover. */
    case Floor
    case Fixed(depth: Int)

  /** The configuration under `fukuii`, the node's own section. A key that is missing or of the wrong kind throws, as
    * does `pruning.mode = "inmemory"`: that mode has no place on this layout.
    */
  def apply(fukuii: TsConfig): StateConfig =
    val state = fukuii.getConfig("state")
    require(
      state.getInt("retention.max-blocks") >= fukuii.getInt("pruning.history"),
      "state.retention.max-blocks is below pruning.history: the history is the least that is kept"
    )
    require(
      state.getInt("retention.without-finality") <= state.getInt("retention.max-blocks"),
      "state.retention.without-finality is above state.retention.max-blocks, which bounds everything that is kept"
    )
    val mode = pruningMode(fukuii.getString("pruning.mode"))
    val recordBlocks =
      if state.hasPath("archive.record-blocks") then state.getInt("archive.record-blocks") else HeadMovePlan.MaxBlocks
    require(
      recordBlocks >= MinArchiveRecordBlocks && recordBlocks <= HeadMovePlan.MaxBlocks,
      s"state.archive.record-blocks ($recordBlocks) is not between $MinArchiveRecordBlocks and " +
        s"${HeadMovePlan.MaxBlocks}: a reorganisation deeper than the records kept stops an archive until its operator " +
        s"acts, and none deeper than ${HeadMovePlan.MaxBlocks} blocks is made"
    )
    require(
      mode != Mode.Archive || recordBlocks >= fukuii.getInt("pruning.history"),
      s"state.archive.record-blocks ($recordBlocks) is below pruning.history: the history is the least that is kept"
    )
    StateConfig(
      pathLive = StateLayoutConfig.pathLiveIn(fukuii),
      pruning = Pruning(mode, fukuii.getInt("pruning.history")),
      changeset = Changeset(
        maxEntriesPerOwnerDelete = state.getLong("changeset.max-entries-per-owner-delete"),
        maxRecordBytes = state.getLong("changeset.max-record-bytes")
      ),
      retention = Retention(
        finalityMargin = state.getInt("retention.finality-margin"),
        maxBlocks = state.getInt("retention.max-blocks"),
        withoutFinality = state.getInt("retention.without-finality")
      ),
      overlay = Overlay(
        maxBytes = state.getLong("overlay.max-bytes"),
        pinnedMaxBytes = state.getLong("overlay.pinned-max-bytes"),
        maxForwardLayers = state.getInt("overlay.max-forward-layers"),
        residentReverseBlocks = state.getInt("overlay.resident-reverse-blocks"),
        maxLayerBytes = state.getLong("overlay.max-layer-bytes"),
        maxViewAgeMoves = state.getInt("overlay.max-view-age-moves"),
        maxReadsBehindHead = state.getInt("overlay.max-reads-behind-head"),
        maxSharersPerBlockBehindHead = state.getInt("overlay.max-sharers-per-block-behind-head"),
        // B-616: optional, so that a datadir's own configuration written before them reads as it did; the defaults
        // are `Overlay`'s. `near-head-blocks = 0` counts every read behind the head as a deep one.
        nearHeadBlocks =
          if state.hasPath("overlay.near-head-blocks") then state.getInt("overlay.near-head-blocks") else 8,
        maxReadsNearHead =
          if state.hasPath("overlay.max-reads-near-head") then state.getInt("overlay.max-reads-near-head") else 16
      ),
      maxBlocksPerMoveBatch = state.getInt("move.max-blocks-per-batch"),
      archiveViewReach = state.getInt("archive.view-reach"),
      recovery = Recovery(
        maxBlocks = state.getInt("recovery.max-blocks"),
        escalationRefusals = state.getInt("recovery.escalation-refusals"),
        escalationCooldown = state.getDuration("recovery.escalation-cooldown").toScala,
        forgetGivenUpBranches = state.getBoolean("recovery.forget-given-up-branches"),
        maxCatchUp = state.getInt("recovery.max-catch-up"),
        // optional, as B-616's keys above
        escalationRefusalsAtMost = (if state.hasPath("recovery.escalation-refusals-at-most") then
                                      state.getInt("recovery.escalation-refusals-at-most")
                                    else 256).max(state.getInt("recovery.escalation-refusals"))
      ),
      reorgMaxDepth = reorgDepth(state),
      chainImport = ChainImport(
        // optional, as B-616's keys above: a configuration written before them reads as it did
        skipRecords =
          !state.hasPath("import.skip-changeset-records") || state.getBoolean("import.skip-changeset-records"),
        acceptIncomplete = state.hasPath("import.accept-incomplete") && state.getBoolean("import.accept-incomplete")
      ),
      // optional, for the same reason
      dropHistory = state.hasPath("archive.drop-history") && state.getBoolean("archive.drop-history"),
      archiveMaxHistoryReads =
        if state.hasPath("archive.max-history-reads") then state.getInt("archive.max-history-reads") else 64,
      archiveRecordBlocks = recordBlocks,
      archiveAllowClear = if state.hasPath("archive.allow-clear") then blockHash(state, "archive.allow-clear") else None
    )

  /** The block hash at `path`, or none where it is empty. */
  private def blockHash(state: TsConfig, path: String): Option[ByteString] =
    val value = state.getString(path).trim
    val hex = value.stripPrefix("0x").stripPrefix("0X")
    require(
      value.isEmpty || (hex.length == 64 && hex.forall(Character.digit(_, 16) >= 0)),
      s"state.$path = \"$value\" is not a block hash: the 64 hex digits the log names at [STATE-HOLD], or empty"
    )
    Option.when(value.nonEmpty)(ByteString(Hex.decode(hex)))

  private def pruningMode(mode: String): Mode = mode match
    case "basic"   => Mode.Basic
    case "archive" => Mode.Archive
    case "inmemory" =>
      throw new IllegalArgumentException(PruningConfig.RetiredInMemoryMessage)
    case other =>
      throw new IllegalArgumentException(
        s"pruning.mode = \"$other\" is not a pruning mode: use \"basic\" or \"archive\""
      )

  private def reorgDepth(state: TsConfig): ReorgDepth =
    val path = "reorg.max-depth"
    if state.getValue(path).valueType == ConfigValueType.NUMBER then
      val depth = state.getInt(path)
      require(depth > 0, s"state.$path must be positive, or \"floor\"")
      ReorgDepth.Fixed(depth)
    else if state.getString(path) == "floor" then ReorgDepth.Floor
    else
      throw new IllegalArgumentException(
        s"state.$path = \"${state.getString(path)}\": a number of blocks, or \"floor\""
      )
