package com.chipprbots.ethereum.jsonrpc.mcp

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
  * @param advertised
  *   the address the node tells its peers, by what is wrong with it: none where other hosts can reach it
  * @param lines
  *   the distinct WARN and ERROR lines logged in the last hour
  */
final case class NodeVerdict(
    sync: Option[SyncProtocol.Status],
    headAge: Option[BigInt],
    behind: Option[BigInt],
    peers: Option[Int],
    minPeers: Option[Int],
    freeDisk: Option[Long],
    listening: Option[NodeVerdict.Listening],
    lines: Option[NodeVerdict.LogLines]
):
  import NodeVerdict.*

  private val syncing: Boolean = sync.exists {
    case SyncProtocol.Status.Syncing(_, _, _) => true
    case _                                    => false
  }

  /** What needs attention, the gravest first. `NotSyncing` is not among it: a node that follows the head answers it
    * while it imports a new block, and one whose peers are all behind it always.
    */
  val problems: List[String] = List(
    sync.collect { case SyncProtocol.Status.Stopped(reason) =>
      s"sync stopped until a restart: ${McpStratumTools.clean(reason, 200)}"
    },
    // a node that syncs is behind by right
    headAge.filter(a => !syncing && a > MaxHeadAge).map(a => s"the best block is $a s old"),
    behind.filter(b => !syncing && b > MaxBehind).map(b => s"the best block is $b blocks behind the peers' heads"),
    peers.filter(_ == 0).map(_ => "no peer is connected"),
    for
      have <- peers
      least <- minPeers
      if have > 0 && have < least
    yield s"$have peers are connected, fewer than the configured minimum of $least",
    freeDisk.filter(_ < MinFreeDisk).map(f => s"the disk has only ${Show.bytes(f)} free"),
    listening.collect {
      case Listening.No => "the node does not listen for peers"
      case Listening.Unreachable(address, why) =>
        s"it tells its peers the address $address, $why: hosts on the internet cannot dial it, though it can dial them"
    },
    lines
      .filter(l => l.errors + l.warnings > 0)
      .map(l => s"${l.errors} ERROR and ${l.warnings} WARN lines in the last hour: see mcp_recent_logs")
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

  def text: String =
    val thresholds = s"  Checked For: a best block older than $MaxHeadAge s or more than $MaxBehind blocks behind the " +
      "median of the heads its peers claim (neither while it syncs); fewer peers than the configured minimum" +
      s"${minPeers.fold("")(n => s" ($n)")}; less than ${Show.bytes(MinFreeDisk)} of free disk; an address for peers " +
      s"that hosts on the internet cannot reach; WARN and ERROR lines in the last hour${lines.fold("")(_.caveat)}"
    (s"  Verdict: $headline" :: problems.map(p => s"    - $p") :::
      Option.when(unknown.nonEmpty)(s"  Not Checked: ${unknown.mkString("; ")}").toList ::: List(thresholds))
      .mkString("\n")

object NodeVerdict:

  /** Five minutes: a chain with a block every 13 seconds leaves such a gap by chance about once in ten billion blocks.
    */
  val MaxHeadAge: Int = 300
  val MaxBehind: Int = 10
  val MinFreeDisk: Long = 20L << 30

  enum Listening:
    case No
    case Reachable
    case Unreachable(address: String, why: String)

  /** @param rootLevel the level most of the node logs at, where that keeps warnings out of the log */
  final case class LogLines(errors: Int, warnings: Int, quietLevel: Option[String]):
    def caveat: String =
      quietLevel.fold("")(l => s" (most of the node logs at level $l only, so few warnings are ever logged)")

  /** How far `best` is behind the median of `heads`: one peer that claims a head nobody has moves it little. */
  def behind(best: BigInt, heads: Seq[BigInt]): Option[BigInt] =
    Option.when(heads.nonEmpty)((heads.sorted.apply((heads.size - 1) / 2) - best).max(0))
