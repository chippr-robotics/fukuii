package com.chipprbots.ethereum.db.storage.history

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.utils.Hex

/** The history policy's start-up check (spec 018 C9, decision 3; beacon's Bc-B1): run in Phase -1 of `StdNode.start()`,
  * before the metrics listener, the start-up repairs, the genesis load, the stored-body repair, the chain import, P2P
  * and the RPC servers. Only the RocksDB open and AppState reads have happened when it refuses.
  *
  * It refuses (go-ethereum `core/blockchain.go:742-831`, the fukuii extensions marked):
  *   - a datadir that keeps less than asked: a cutoff recorded above the configured one ("database pruned beyond
  *     requested history"; history is never fetched back), or another cutoff recorded at the same block;
  *   - a canonical header at the cutoff (at the anchor, for `pivot`) whose hash is not the configured one. An absent
  *     header passes: a sync has yet to write it (`blockchain.go:760-763`), and the backfill checks it on arrival. An
  *     anchored cutoff whose anchor is no longer canonical, with no SNAP sync under way, is refused as that: the chain
  *     left the node's own record, which is not a wrong configured hash;
  *   - `pivot` (fukuii) where it has no pivot: a full sync certain (`do-snap-sync = false` and no checkpoint import), a
  *     datadir synced from genesis or older than C9a, or a checkpoint import that recorded no cutoff (one older than
  *     C9a PR4).
  *
  * `pivot` on a datadir with no hand-off yet starts and records nothing: the SNAP hand-off, or the checkpoint import,
  * records (P + 1, anchored on P) in its own synced write ([[PivotCutoff]]). An anchored cutoff whose canonical block
  * at the anchor has another hash while a SNAP sync is under way (an escalation's re-SNAP onto a heavier branch, whose
  * header download has passed the anchor) starts too, with one WARN: that sync's hand-off re-anchors it.
  *
  * It starts, with one WARN, `none` on a datadir with a recorded cutoff (it keeps it as its floor: no history is
  * fetched again below it), and a datadir that already holds history below a new cutoff (the rows stay until the prune
  * reaches them, answered 4444 meanwhile). On a proof-of-stake chain, a `pivot` cutoff or a custom point younger than
  * the consensus client's block-serving window is one WARN naming the consensus-client setting (`pivot` on a datadir
  * with no hand-off yet too: its cutoff will be the pivot, at the head).
  */
object HistoryStartup:

  private val log = LoggerFactory.getLogger(getClass)

  /** What the check reads of the datadir. `canonicalHeader(n)` is the header the number index names at `n`;
    * `namedPoints` are the chain file's named history points, oldest first (for a WARN's advice).
    */
  final case class Facts(
      recorded: Option[HistoryCutoff],
      snapDone: Boolean,
      snapPivot: Option[BigInt],
      best: BigInt,
      bodyCursor: BigInt,
      fullSyncCertain: Boolean,
      proofOfStake: Boolean,
      nowSeconds: Long,
      canonicalHeader: BigInt => Option[BlockHeader],
      namedPoints: Seq[String] = Nil
  )

  /** The decision: the cutoff to record (with the cursors raised, in one batch) and the WARNs, or the refusal. */
  enum Outcome:
    case Refuse(message: String)
    case Start(record: Option[HistoryCutoff], effective: Option[HistoryCutoff], warnings: Seq[String])

  def decide(policy: HistoryPolicy, facts: Facts): Outcome =
    policy match
      case HistoryPolicy.KeepAll =>
        val warnings = facts.recorded.toSeq.map { r =>
          s"[HISTORY] fukuii.history.chain = none, and this datadir recorded the history cutoff ${r.describe}: it is " +
            "kept as the floor (history below it is not fetched again; go-ethereum records the real tail the same way)"
        }
        Outcome.Start(record = None, effective = facts.recorded, warnings)
      case HistoryPolicy.Point(cutoff, name) =>
        val what = name.fold(s"the custom point ${cutoff.describe}")(n => s"the $n point ${cutoff.describe}")
        check(cutoff, what, facts).map { _ =>
          val young = facts.proofOfStake && name.isEmpty && youngerThanTheServingWindow(cutoff, facts)
          started(cutoff, facts, consensusClientWarning = young, older = "an older cutoff")
        }.merge
      case HistoryPolicy.Pivot =>
        pivotCutoff(facts).flatMap {
          case None => Right(None)
          case Some(cutoff) =>
            check(cutoff, s"the pivot cutoff ${cutoff.describe}", facts).map(reanchoring => Some((cutoff, reanchoring)))
        } match
          case Left(refusal) => refusal
          case Right(None) =>
            Outcome.Start(
              record = None,
              effective = None,
              Option
                .when(facts.proofOfStake)(
                  consensusClientWarning("the SNAP pivot (recorded at the hand-off)", olderThanThePivot(facts))
                )
                .toSeq
            )
          case Right(Some((cutoff, reanchoring))) =>
            // the cutoff a hand-off recorded ages as the chain grows past it: past the consensus client's
            // block-serving window it is no concern of the consensus client's, as for a custom point
            val young = facts.proofOfStake && youngerThanTheServingWindow(cutoff, facts)
            started(cutoff, facts, consensusClientWarning = young, older = olderThanThePivot(facts)) match
              case Outcome.Start(record, effective, warnings) =>
                Outcome.Start(record, effective, warnings ++ reanchoring.toSeq)
              case refused => refused

  private def started(cutoff: HistoryCutoff, facts: Facts, consensusClientWarning: Boolean, older: String): Outcome =
    val fresh = facts.recorded.isEmpty
    val holdsBelow =
      (fresh || facts.recorded.exists(_.number < cutoff.number)) &&
        (facts.best > 0 || facts.bodyCursor > 0) && cutoff.number > 1
    val warnings =
      Option
        .when(holdsBelow)(
          s"[HISTORY] the history cutoff is now ${cutoff.describe}; this datadir already holds bodies and receipts " +
            "below it: they are answered 4444 \"pruned history unavailable\" from now on, and stay on disk until the " +
            "background history prune (docs/operations/history-expiry.md) deletes them"
        )
        .toSeq ++ Option
        .when(consensusClientWarning)(this.consensusClientWarning(s"the history cutoff ${cutoff.describe}", older))
        .toSeq
    Outcome.Start(record = Option.unless(facts.recorded.contains(cutoff))(cutoff), effective = Some(cutoff), warnings)

  private def consensusClientWarning(what: String, older: String): String =
    s"[HISTORY] $what is inside the consensus client's block-serving window " +
      s"(about ${HistoryPolicy.ConsensusClientServingWindowSeconds / 86400} days, MIN_EPOCHS_FOR_BLOCK_REQUESTS): a " +
      "consensus client that rebuilds old payloads from this node (engine_getPayloadBodiesBy*) gets null for every " +
      "block below it, and cannot serve BlocksByRange there. Keep full payloads in the consensus client " +
      s"(Lighthouse: `--prune-payloads=false`; Prysm: `--save-full-execution-payloads`) or choose $older"

  /** `pivot`'s older alternative: the chain's named points, where it has any. */
  private def olderThanThePivot(facts: Facts): String =
    if facts.namedPoints.isEmpty then "an older custom \"<number>:<hash>\" point"
    else s"an older cutoff (this chain's named points: ${facts.namedPoints.mkString(", ")})"

  /** The refusals that do not depend on the mode: a datadir that keeps less, another cutoff at the same block, a
    * canonical header with another hash. On a start, the WARN of an anchored cutoff a SNAP sync under way re-anchors.
    */
  private def check(cutoff: HistoryCutoff, what: String, facts: Facts): Either[Outcome.Refuse, Option[String]] =
    facts.recorded match
      case Some(r) if r.number > cutoff.number =>
        Left(
          new Outcome.Refuse(
            s"Refusing to start: fukuii.history.chain asks for $what, but this datadir keeps history only from " +
              s"${r.describe}. History below a recorded cutoff is never fetched back (go-ethereum: \"database pruned " +
              "beyond requested history\"): set fukuii.history.chain to that cutoff or later, or resync into a new datadir"
          )
        )
      case Some(r) if r.number == cutoff.number && r != cutoff =>
        Left(
          new Outcome.Refuse(
            s"Refusing to start: fukuii.history.chain asks for $what, but this datadir recorded another cutoff at the " +
              s"same block, ${r.describe}. Check the configured hash"
          )
        )
      case _ =>
        facts.canonicalHeader(cutoff.checkAt) match
          // the node's own record, not the operator's point: a SNAP sync under way (an escalation's re-SNAP onto a
          // heavier branch) re-anchors it at its hand-off (decision 1a, F-B2)
          case Some(header)
              if cutoff.contradictedBy(header) && cutoff.anchored && !facts.snapDone &&
                facts.snapPivot.isDefined =>
            Right(
              Some(
                s"[HISTORY] the canonical block ${cutoff.checkAt} is ${header.hashAsHexString}, not the anchor of the " +
                  s"history cutoff ${cutoff.describe}: the SNAP sync under way (pivot ${facts.snapPivot.get}) follows " +
                  "another branch, and its hand-off re-anchors the cutoff, keeping its number"
              )
            )
          // the node's own record again, with no SNAP sync under way to re-anchor it: the chain this node follows has
          // left the block the cutoff is anchored on. Not a configured point with a wrong hash
          case Some(header) if cutoff.contradictedBy(header) && cutoff.anchored =>
            Left(
              new Outcome.Refuse(
                s"Refusing to start: fukuii.history.chain asks for $what, which this node recorded at a SNAP hand-off " +
                  s"(or a checkpoint import), but its canonical block ${cutoff.checkAt} is now " +
                  s"${header.hashAsHexString}: the chain it follows no longer holds the block the cutoff is anchored " +
                  "on, and no SNAP sync is under way to re-anchor it. Resync into a new datadir, or set " +
                  "fukuii.history.chain = none to keep the recorded cutoff as the floor"
              )
            )
          case Some(header) if cutoff.contradictedBy(header) =>
            Left(
              new Outcome.Refuse(
                s"Refusing to start: fukuii.history.chain asks for $what, but this node's canonical block " +
                  s"${cutoff.checkAt} is ${header.hashAsHexString}. The point is not on this chain: check the hash " +
                  "(and the network)"
              )
            )
          case _ => Right(None)

  /** `pivot`'s cutoff: the recorded one, or a recorded SNAP hand-off's (P + 1, anchored on P's hash); none yet on a
    * datadir whose SNAP sync (or checkpoint import) has not handed off, where the hand-off records it.
    */
  private def pivotCutoff(facts: Facts): Either[Outcome.Refuse, Option[HistoryCutoff]] =
    def refuse(why: String): Either[Outcome.Refuse, Option[HistoryCutoff]] = Left(
      new Outcome.Refuse(
        s"Refusing to start: fukuii.history.chain = pivot, but $why. Use a named point of this chain or a custom " +
          "\"<number>:<hash>\" instead"
      )
    )
    (facts.recorded, facts.snapDone, facts.snapPivot) match
      case (Some(r), _, _) if r.anchored => Right(Some(r))
      case (_, true, Some(pivot)) if pivot > 0 =>
        facts.canonicalHeader(pivot) match
          case Some(header) => Right(Some(HistoryCutoff(pivot + 1, header.hash.value, anchored = true)))
          case None =>
            refuse(
              s"the header of the recorded SNAP pivot $pivot is not on the canonical chain, so it cannot anchor it"
            )
      case (_, true, _) =>
        refuse(
          "this datadir was synced from a checkpoint import that recorded no history cutoff (an import older than " +
            "spec 018 C9a PR4)"
        )
      case _ if facts.fullSyncCertain =>
        refuse("this node syncs from genesis (sync.do-snap-sync = false): a full sync has no pivot")
      // a SNAP sync under way, its pivot chosen: not at its hand-off yet (best block 0), or killed inside the hash
      // layout's hand-off, which writes the best block (the pivot) before the synced write that marks SNAP done and
      // records the cutoff. It resumes, and its hand-off records the cutoff.
      case (_, false, Some(pivot)) if facts.best == 0 || facts.best == pivot => Right(None)
      case _ if facts.best > 0 =>
        refuse(
          s"this datadir records no SNAP hand-off (its best block is ${facts.best}: synced from genesis, or older " +
            "than history expiry)"
        )
      // no hand-off yet: the SNAP sync's (or the checkpoint import's) records it in its own synced write
      case _ => Right(None)

  /** A point whose header is not held is ahead of this node, so inside the window; one held is judged by its time. */
  private def youngerThanTheServingWindow(cutoff: HistoryCutoff, facts: Facts): Boolean =
    facts.canonicalHeader(cutoff.number) match
      case None => true
      case Some(header) =>
        facts.nowSeconds - header.unixTimestamp.toLong < HistoryPolicy.ConsensusClientServingWindowSeconds

  /** The facts of this datadir, as AppState and the number index have them. */
  def factsOf(
      appState: AppStateStorage,
      canonicalHeader: BigInt => Option[BlockHeader],
      fullSyncCertain: Boolean,
      proofOfStake: Boolean,
      nowSeconds: Long,
      namedPoints: Seq[String] = Nil
  ): Facts =
    Facts(
      recorded = appState.getHistoryCutoff(),
      snapDone = appState.isSnapSyncDone(),
      snapPivot = appState.getSnapSyncPivotBlock(),
      best = appState.getBestBlockNumber(),
      bodyCursor = appState.getBackfillBestBody(),
      fullSyncCertain = fullSyncCertain,
      proofOfStake = proofOfStake,
      nowSeconds = nowSeconds,
      canonicalHeader = canonicalHeader,
      namedPoints = namedPoints
    )

  /** Decides, and on a start records the cutoff (cursors raised in the same synced write) and logs each WARN once.
    * Returns the refusal's message, for the caller to throw as the start-up refusal; nothing is written then.
    */
  def run(policy: HistoryPolicy, appState: AppStateStorage, facts: Facts): Option[String] =
    decide(policy, facts) match
      case Outcome.Refuse(message) => Some(message)
      case Outcome.Start(record, effective, warnings) =>
        appState.setHistoryPolicy(policy)
        record.foreach { cutoff =>
          appState.recordHistoryCutoff(cutoff).commitSync()
          log.info("[HISTORY] history cutoff recorded: {}", cutoff.describe)
        }
        warnings.foreach(w => log.warn(w))
        log.info(
          "[HISTORY] policy {}: {}",
          describe(policy),
          effective.fold(
            if policy == HistoryPolicy.Pivot then
              "bodies and receipts are kept from the SNAP pivot + 1, recorded at the hand-off (or the checkpoint import)"
            else "every body and receipt is kept"
          )(c => s"bodies and receipts are kept from ${c.describe}")
        )
        None

  /** `pivot` on a node that syncs from genesis after all (decision 1a): a SNAP-configured proof-of-work node with no
    * snap peer within `pow-snap-peer-wait`, or a node of either kind with `do-snap-sync = false` whose checkpoint
    * import did not happen (no file, a failed download or import). A chain with a terminal total difficulty reaches it
    * by the second route. A full sync has no pivot: no anchor is recorded, and this run goes on as `none`. The WARN,
    * once; None when `pivot` is not in force.
    */
  def pivotFallsBackToGenesis(appState: AppStateStorage): Option[String] =
    Option.when(appState.historyPolicy == HistoryPolicy.Pivot) {
      appState.setHistoryPolicy(HistoryPolicy.KeepAll)
      "[HISTORY] fukuii.history.chain = pivot, and this node syncs from its genesis instead of by SNAP: a full sync has " +
        "no pivot, so no cutoff is recorded and this run keeps every body and receipt (it runs as none). A restart with " +
        "pivot on this datadir is refused, unless a SNAP sync hands off on it later: use a named point of this chain " +
        "or a custom \"<number>:<hash>\""
    }

  def describe(policy: HistoryPolicy): String = policy match
    case HistoryPolicy.KeepAll              => "none"
    case HistoryPolicy.Pivot                => "pivot"
    case HistoryPolicy.Point(_, Some(name)) => name
    case HistoryPolicy.Point(cutoff, None)  => s"${cutoff.number}:0x${Hex.toHexString(cutoff.hash.toArray)}"
