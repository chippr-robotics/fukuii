package com.chipprbots.ethereum.jsonrpc.mcp

import org.json4s.JsonAST.JObject
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.blockchain.sync.SyncProtocol

/** Whether the node does well, and by which measures (B-1279). None: that part could not be read, which is said and is
  * never taken for good.
  *
  * @param headAge
  *   the seconds since the best block was made
  * @param behind
  *   how many blocks the best block is behind the median of the heads its peers claim; none where no peer claims one
  * @param peers
  *   the connected peers, and the configured minimum the node dials for
  * @param listening
  *   whether the node listens for peers, and what is wrong with the address it tells them
  * @param lines
  *   the distinct WARN and ERROR lines logged in the last hour
  * @param archive
  *   whether an archive waits for its operator; None on a node that is no archive
  */
final case class NodeVerdict(
    sync: Option[SyncProtocol.Status],
    headAge: Option[BigInt],
    behind: Option[BigInt],
    peers: Option[Int],
    minPeers: Option[Int],
    freeDisk: Option[Long],
    listening: Option[NodeVerdict.Listening],
    lines: Option[NodeVerdict.LogLines],
    archive: Option[ArchiveFacts] = None
):
  import NodeVerdict.*

  private val syncing: Boolean = sync.exists {
    case SyncProtocol.Status.Syncing(_, _, _) => true
    case _                                    => false
  }

  private val hold: Option[String] = archive.flatMap(_.hold)

  /** The lines that tell of a chain the node cannot follow. An archive knows whether that lasts, for it waits as long
    * as it does (`ArchiveHolds`): there the wait is judged, and not the lines of its beginning (B-1301).
    */
  private val cannotFollow: Int = lines.fold(0)(_.cannotFollow)
  private val otherErrors: Int = lines.fold(0)(l => if archive.isDefined then l.errors - cannotFollow else l.errors)

  /** What needs attention, the gravest first. `NotSyncing` is not among it: a node that follows the head answers it
    * while it imports a new block, and one whose peers are all behind it always.
    */
  val problems: List[String] = List(
    // the reason is the log's too, and has text of no other party
    hold.map(why => s"a hold is on, and no work is done on the chain: ${McpStratumTools.clean(why, 500)}"),
    sync.filter(_ => hold.isEmpty).collect { case SyncProtocol.Status.Stopped(reason) =>
      s"sync stopped until a restart: ${McpStratumTools.clean(reason, 200)}"
    },
    // a node that syncs is behind by right
    headAge.filter(a => !syncing && a > MaxHeadAge).map(a => s"the best block is $a s old"),
    behind.filter(b => !syncing && b > MaxBehind).map(b => s"the best block is $b blocks behind the peers' heads"),
    peers.filter(_ < FewPeers).map {
      case 0    => "no peer is connected"
      case have => s"peers connected: $have, and it takes at least $FewPeers to judge the head"
    },
    freeDisk.filter(_ < MinFreeDisk).map(f => s"the disk has only ${Show.bytes(f)} free"),
    Option.when(otherErrors > 0) {
      val state =
        if archive.isDefined || cannotFollow == 0 then ""
        else
          s". Of them $cannotFollow say that the node cannot follow its chain: whether that lasts is not recorded here, " +
            "so go by the sync state and the best block's age"
      s"$otherErrors distinct ERROR lines in the last hour: see mcp_recent_logs$state"
    }
  ).flatten

  /** What is worth knowing and usual for a node that does well, one at home above all. */
  val notes: List[String] = List(
    Option.when(archive.isDefined && hold.isEmpty && cannotFollow > 0)(
      s"$cannotFollow ERROR lines of the last hour ([STATE-HOLD], [STATE-ESCALATION]) say that this archive cannot " +
        "follow its chain and waits for its operator: that has ended, no hold is on now"
    ),
    for
      have <- peers
      least <- minPeers
      if have >= FewPeers && have < least
    yield s"$have peers are connected, fewer than the configured minimum of $least",
    listening.collect {
      case Listening.No => "the node does not listen for peers, so none can dial it"
      case Listening.Unreachable(address, why) =>
        s"it tells its peers the address $address, $why: hosts on the internet cannot dial it, though it can dial them"
    },
    lines
      .filter(_.warnings > 0)
      .map(l => s"${l.warnings} distinct WARN lines in the last hour: see mcp_recent_logs")
  ).flatten

  /** What was not judged, and why the rest does not stand for all. */
  val unknown: List[String] = List(
    Option.when(sync.isEmpty)("sync state"),
    Option.when(headAge.isEmpty)("age of the best block"),
    Option.when(!syncing && behind.isEmpty)("distance to the peers' heads (none is known)"),
    Option.when(peers.isEmpty)("peers"),
    Option.when(freeDisk.isEmpty)("disk space"),
    Option.when(listening.isEmpty)("address for peers"),
    Option.when(lines.isEmpty)("log lines")
  ).flatten

  def headline: String =
    if problems.nonEmpty then s"needs attention (${problems.size})${if syncing then ", and still syncing" else ""}"
    else if syncing then "syncing, nothing wrong seen"
    else if unknown.nonEmpty then "nothing wrong seen, but not everything could be checked"
    else "healthy"

  /** By which measures, and what is told of without being one. */
  val checkedFor: String =
    s"a best block older than $MaxHeadAge s or more than $MaxBehind blocks behind the " +
      s"median of the heads its peers claim (neither while it syncs); fewer than $FewPeers peers; less than " +
      s"${Show.bytes(MinFreeDisk)} of free disk; ERROR lines in the last hour, less those of a hold, which is judged by whether it is on. Only noted, and still healthy: fewer " +
      s"peers than the configured minimum${minPeers.fold("")(n => s" ($n)")}; a node that does not listen for peers, or " +
      s"tells them an address that hosts on the internet cannot dial; WARN lines in the last hour${lines.fold("")(_.caveat)}. Log lines that differ only in " +
      "their numbers count once"

  /** The verdict without the [[notes]]. */
  def text: String =
    (s"  Verdict: $headline" :: problems.map(p => s"    - $p") :::
      Option.when(unknown.nonEmpty)(s"  Not Checked: ${unknown.mkString("; ")}").toList :::
      List(s"  Checked For: $checkedFor")).mkString("\n")

  /** What [[text]] says. */
  def json: JObject =
    val word =
      if problems.nonEmpty then "needs_attention"
      else if syncing then "syncing"
      else if unknown.nonEmpty then "not_fully_checked"
      else "healthy"
    ("verdict" -> word) ~
      ("problems" -> Some(problems).filter(_.nonEmpty)) ~
      ("notChecked" -> Some(unknown).filter(_.nonEmpty)) ~
      ("checkedFor" -> checkedFor)

object NodeVerdict:

  /** Five minutes: a chain with a block every 13 seconds leaves such a gap by chance about once in ten billion blocks.
    */
  val MaxHeadAge: Int = 300
  val MaxBehind: Int = 10

  /** A fixed floor: with fewer peers one or two of them decide what the head is. */
  val FewPeers: Int = 3
  val MinFreeDisk: Long = 20L << 30

  enum Listening:
    case No
    case Reachable
    case Unreachable(address: String, why: String)

  /** @param quietLevel
    *   the level most of the node logs at, where that keeps warnings out of the log
    * @param cannotFollow
    *   how many of the errors say that the node cannot follow its chain ([[RecentLogs.cannotFollow]])
    */
  final case class LogLines(errors: Int, warnings: Int, quietLevel: Option[String], cannotFollow: Int = 0):
    def caveat: String =
      quietLevel.fold("")(l => s" (most of the node logs at level $l only, so few warnings are ever logged)")

  /** How far `best` is behind the median of `heads`: one peer that claims a head nobody has moves it little. */
  def behind(best: BigInt, heads: Seq[BigInt]): Option[BigInt] =
    Option.when(heads.nonEmpty)((heads.sorted.apply((heads.size - 1) / 2) - best).max(0))
