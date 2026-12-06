package com.chipprbots.ethereum.db.storage.history

import org.apache.pekko.util.ByteString

import scala.util.Try

import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Hex

/** The first block whose body and receipts a node keeps (spec 018 C9, decision 1): history is cut up to and excluding
  * `number`. `hash` is checked against the canonical chain at [[checkAt]]: the cutoff block itself for a named or a
  * custom point, and the block under it for `pivot` (`anchored`): its cutoff is P + 1 and its identity is P's hash,
  * because P + 1 is not stored at the hand-off and an ordinary PoW reorg can replace it while P stays (F-B2).
  */
final case class HistoryCutoff(
    number: BigInt,
    hash: ByteString,
    anchored: Boolean = false,
    anchorAt: Option[BigInt] = None
):
  require(number >= 1, s"a history cutoff is above the genesis block, not $number")
  require(hash.length == 32, s"a history cutoff's hash is 32 bytes, not ${hash.length}")
  require(anchorAt.isEmpty || anchored, "only an anchored cutoff has an anchor height")
  require(
    anchorAt.forall(a => a >= 1 && a < number - 1),
    s"an anchor height is below the block under the cutoff ($number), not ${anchorAt.getOrElse(0)}"
  )

  /** The block whose canonical hash must equal [[hash]]: the cutoff block for a named or custom point; for `pivot`, the
    * block under it (P), or, after a re-SNAP whose pivot P2 lies below P, P2 ([[anchorAt]]; spec 018 C9 d1a: the number
    * is never lowered, and P's hash on the chain the node is now on is not known until it imports P).
    */
  def checkAt: BigInt = if anchored then anchorAt.getOrElse(number - 1) else number

  /** Whether `header` is at [[checkAt]] with another hash than [[hash]]: the chain it is on is not the one this cutoff
    * names (go-ethereum checks the header at the cutoff so, `beaconsync.go:277-295`, `blockchain.go:742-823`). The one
    * check for its two callers: the backfill's header download (`HeaderChainCheck.offTheCutoff`) and the start-up check
    * ([[HistoryStartup]]). A header at another height is never contradicting.
    */
  def contradictedBy(header: com.chipprbots.ethereum.domain.BlockHeader): Boolean =
    header.number.value == checkAt && header.hash.value != hash

  /** As stored in AppState under `history.cutoff`: `<number>:<hash>`, with `:anchor` for `pivot`'s, and
    * `:anchor@<height>` for one anchored below the block under it.
    */
  def encode: String =
    s"$number:0x${Hex.toHexString(hash.toArray)}" + (if anchored then ":anchor" + anchorAt.fold("")(a => s"@$a")
                                                     else "")

  /** How it is named in a log line or a refusal. */
  def describe: String =
    if anchored then s"block $number (anchored on block $checkAt 0x${Hex.toHexString(hash.toArray)})"
    else s"block $number 0x${Hex.toHexString(hash.toArray)}"

object HistoryCutoff:

  /** The inverse of [[HistoryCutoff.encode]]; anything else is an `IllegalStateException` naming the value: a stored
    * cutoff that cannot be read is no cutoff to guess at.
    */
  def decode(raw: String): HistoryCutoff =
    def broken = new IllegalStateException(
      s"AppState history.cutoff is not <number>:<hash>[:anchor[@<height>]]: '$raw'"
    )
    raw.split(':').toList match
      case number :: hash :: rest if rest.isEmpty || rest.sizeIs == 1 && rest.head.startsWith("anchor") =>
        val n = Try(BigInt(number)).toOption.filter(_ >= 1).getOrElse(throw broken)
        val h = HistoryPolicy.parseHash(hash).getOrElse(throw broken)
        val anchorAt = rest.headOption.map(_.stripPrefix("anchor")) match
          case None | Some("") => None
          case Some(at) if at.startsWith("@") =>
            Some(Try(BigInt(at.drop(1))).toOption.filter(a => a >= 1 && a < n - 1).getOrElse(throw broken))
          case Some(_) => throw broken
        HistoryCutoff(n, h, anchored = rest.nonEmpty, anchorAt = anchorAt)
      case _ => throw broken

/** `fukuii.history.chain` (spec 018 C9, decision 1), resolved against the chain a node runs.
  *
  *   - [[HistoryPolicy.KeepAll]], `none` (geth's `all`, the default on every chain): keep every body and receipt;
  *   - [[HistoryPolicy.Point]]: a named fork point of the chain file (`merge`, `prague`, `osaka` on ETH; `spiral` on
  *     ETC), or a custom `<number>:<hash>`;
  *   - [[HistoryPolicy.Pivot]]: keep history from the SNAP pivot onward, a fukuii extension; its cutoff is the recorded
  *     hand-off's, found at start ([[HistoryStartup]]).
  */
sealed trait HistoryPolicy

object HistoryPolicy:

  case object KeepAll extends HistoryPolicy

  /** `name` is the named mode (`merge`, ...) or `None` for a custom point. */
  final case class Point(cutoff: HistoryCutoff, name: Option[String]) extends HistoryPolicy

  case object Pivot extends HistoryPolicy

  /** The value as written, before it is resolved against a chain. */
  enum Setting:
    case All
    case Named(name: String)
    case Custom(number: BigInt, hash: ByteString)
    case UsePivot

  /** The named fork points a chain file may hold (`history-cutoffs`). Each is a permanent promise (forge, T293): a
    * datadir pruned to it never goes back lower, so a name is added only once its block is pinned and signed. No
    * `amsterdam` until go-ethereum's table has one; no `olympia` until a release after its activation.
    */
  val PointNames: Seq[String] = Seq("merge", "prague", "osaka", "spiral")

  /** go-ethereum's spellings (`--history.chain`), accepted as aliases. */
  val Aliases: Map[String, String] =
    Map("all" -> "none", "postmerge" -> "merge", "postprague" -> "prague", "postosaka" -> "osaka")

  private val Expected = s"none, ${PointNames.mkString(", ")}, pivot, or \"<number>:<hash>\""

  def parseHash(raw: String): Option[ByteString] =
    val digits = raw.stripPrefix("0x").stripPrefix("0X")
    Option.when(digits.length == 64 && digits.forall(Character.digit(_, 16) >= 0))(ByteString(Hex.decode(digits)))

  /** `fukuii.history.chain` as written: a mode, an alias or a custom point. A custom point needs both halves (a number
    * alone is not trusted: a reorged block has one too), above the genesis block, with a hash that is not zero.
    */
  def parse(raw: String): Either[String, Setting] =
    val value = raw.trim
    val key = "fukuii.history.chain"
    value.toLowerCase match
      case v if Aliases.get(v).contains("none") || v == "none" => Right(Setting.All)
      case "pivot"                                             => Right(Setting.UsePivot)
      case v if PointNames.contains(Aliases.getOrElse(v, v))   => Right(Setting.Named(Aliases.getOrElse(v, v)))
      case _ if value.contains(':') =>
        val (number, hash) = value.span(_ != ':')
        val n = Try(BigInt(number.trim)).toOption
        (n, parseHash(hash.drop(1).trim)) match
          case (None, _) => Left(s"$key = \"$value\": the block number '$number' is not a number")
          case (Some(b), _) if b <= 0 =>
            Left(s"$key = \"$value\": a custom point is above the genesis block (block $b)")
          case (_, None) => Left(s"$key = \"$value\": the block hash is not 32 bytes of hex")
          case (Some(_), Some(h)) if h.forall(_ == 0) =>
            Left(s"$key = \"$value\": a custom point's block hash is not zero")
          case (Some(b), Some(h)) => Right(Setting.Custom(b, h))
      case _ if value.nonEmpty && value.forall(_.isDigit) =>
        Left(s"$key = \"$value\": a custom point needs its block hash too, as \"<number>:<hash>\"")
      case _ => Left(s"$key = \"$value\" is not a history mode (expected $Expected)")

  /** The setting on chain `chainName`: a named mode takes the chain file's point, and a named mode the chain has no
    * point for is refused, with one rule for every chain (`merge` on Hoodi or ETC, `spiral` on Sepolia, any on
    * Gorgoroth).
    */
  def resolve(setting: Setting, chainName: String, chain: BlockchainConfig): Either[String, HistoryPolicy] =
    setting match
      case Setting.All      => Right(KeepAll)
      case Setting.UsePivot => Right(Pivot)
      case Setting.Custom(number, hash) =>
        Right(Point(HistoryCutoff(number, hash), name = None))
      case Setting.Named(name) =>
        chain.historyPoints.get(name) match
          case Some(point) => Right(Point(HistoryCutoff(point.number, point.hash), name = Some(name)))
          case None =>
            val has =
              if chain.historyPoints.isEmpty then "it has none"
              else s"it has ${chain.historyPoints.keys.toSeq.sorted.mkString(", ")}"
            Left(
              s"fukuii.history.chain = \"$name\": there is no $name point on this chain ($chainName; $has). Use " +
                "none, another named point of this chain, or a custom \"<number>:<hash>\""
            )

  /** [[parse]], then [[resolve]]. */
  def of(raw: String, chainName: String, chain: BlockchainConfig): Either[String, HistoryPolicy] =
    parse(raw).flatMap(resolve(_, chainName, chain))

  /** How long a proof-of-stake consensus client must serve `BlocksByRange` (consensus-specs `phase0/p2p-interface.md`,
    * `MIN_EPOCHS_FOR_BLOCK_REQUESTS` = 256 + 65,536 / 2 = 33,024 epochs of 32 slots of 12 s, about 146.8 days). A
    * consensus client that rebuilds payloads from the execution layer gets null for every block below a cutoff inside
    * it (Bc warning, decision 1a).
    */
  val ConsensusClientServingWindowSeconds: Long = 33024L * 32L * 12L
