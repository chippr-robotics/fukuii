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
  *     header passes: a sync has yet to write it (`blockchain.go:760-763`), and the backfill checks it on arrival;
  *   - `pivot` (fukuii) where it has no pivot: a full sync certain (`do-snap-sync = false`), a datadir synced from
  *     genesis or older than C9a, a checkpoint import, or a datadir with no SNAP hand-off yet (its hand-off does not
  *     record a cutoff in this build).
  *
  * It starts, with one WARN, `none` on a datadir with a recorded cutoff (it keeps it as its floor: no history is
  * fetched again below it), and a datadir that already holds history below a new cutoff (the rows stay until the prune
  * reaches them, answered 4444 meanwhile). On a proof-of-stake chain, `pivot` or a custom point younger than the
  * consensus client's block-serving window is one WARN naming the consensus-client setting.
  */
object HistoryStartup:

  private val log = LoggerFactory.getLogger(getClass)

  /** What the check reads of the datadir. `canonicalHeader(n)` is the header the number index names at `n`. */
  final case class Facts(
      recorded: Option[HistoryCutoff],
      snapDone: Boolean,
      snapPivot: Option[BigInt],
      best: BigInt,
      bodyCursor: BigInt,
      fullSyncCertain: Boolean,
      proofOfStake: Boolean,
      nowSeconds: Long,
      canonicalHeader: BigInt => Option[BlockHeader]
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
          started(cutoff, facts, consensusClientWarning = young)
        }.merge
      case HistoryPolicy.Pivot =>
        pivotCutoff(facts).flatMap(cutoff =>
          check(cutoff, s"the pivot cutoff ${cutoff.describe}", facts).map(_ => cutoff)
        ) match
          case Left(refusal) => refusal
          case Right(cutoff) => started(cutoff, facts, consensusClientWarning = facts.proofOfStake)

  private def started(cutoff: HistoryCutoff, facts: Facts, consensusClientWarning: Boolean): Outcome =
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
        .when(consensusClientWarning)(
          s"[HISTORY] the history cutoff ${cutoff.describe} is inside the consensus client's block-serving window " +
            s"(about ${HistoryPolicy.ConsensusClientServingWindowSeconds / 86400} days, MIN_EPOCHS_FOR_BLOCK_REQUESTS): a " +
            "consensus client that rebuilds old payloads from this node (engine_getPayloadBodiesBy*) gets null for every " +
            "block below it, and cannot serve BlocksByRange there. Keep full payloads in the consensus client (for " +
            "Lighthouse, do not prune payloads) or choose an older cutoff"
        )
        .toSeq
    Outcome.Start(record = Option.unless(facts.recorded.contains(cutoff))(cutoff), effective = Some(cutoff), warnings)

  /** The refusals that do not depend on the mode: a datadir that keeps less, another cutoff at the same block, a
    * canonical header with another hash.
    */
  private def check(cutoff: HistoryCutoff, what: String, facts: Facts): Either[Outcome.Refuse, Unit] =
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
          case Some(header) if cutoff.contradictedBy(header) =>
            Left(
              new Outcome.Refuse(
                s"Refusing to start: fukuii.history.chain asks for $what, but this node's canonical block " +
                  s"${cutoff.checkAt} is ${header.hashAsHexString}. The point is not on this chain: check the hash " +
                  "(and the network)"
              )
            )
          case _ => Right(())

  /** `pivot`'s cutoff: the recorded one, or a recorded SNAP hand-off's (P + 1, anchored on P's hash). */
  private def pivotCutoff(facts: Facts): Either[Outcome.Refuse, HistoryCutoff] =
    def refuse(why: String): Either[Outcome.Refuse, HistoryCutoff] = Left(
      new Outcome.Refuse(
        s"Refusing to start: fukuii.history.chain = pivot, but $why. Use a named point of this chain or a custom " +
          "\"<number>:<hash>\" instead"
      )
    )
    (facts.recorded, facts.snapDone, facts.snapPivot) match
      case (Some(r), _, _) if r.anchored => Right(r)
      case (_, true, Some(pivot)) if pivot > 0 =>
        facts.canonicalHeader(pivot) match
          case Some(header) => Right(HistoryCutoff(pivot + 1, header.hash.value, anchored = true))
          case None =>
            refuse(
              s"the header of the recorded SNAP pivot $pivot is not on the canonical chain, so it cannot anchor it"
            )
      case (_, true, _) =>
        refuse("this datadir was synced from a checkpoint import, which records no pivot in this build")
      case _ if facts.fullSyncCertain =>
        refuse("this node syncs from genesis (sync.do-snap-sync = false): a full sync has no pivot")
      case _ if facts.best > 0 =>
        refuse(
          s"this datadir records no SNAP hand-off (its best block is ${facts.best}: synced from genesis, or older " +
            "than history expiry)"
        )
      case _ =>
        refuse(
          "no SNAP hand-off is recorded yet, and this build does not record its pivot as the cutoff at the hand-off " +
            "(spec 018 C9a PR4)"
        )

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
      nowSeconds: Long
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
      canonicalHeader = canonicalHeader
    )

  /** Decides, and on a start records the cutoff (cursors raised in the same synced write) and logs each WARN once.
    * Returns the refusal's message, for the caller to throw as the start-up refusal; nothing is written then.
    */
  def run(policy: HistoryPolicy, appState: AppStateStorage, facts: Facts): Option[String] =
    decide(policy, facts) match
      case Outcome.Refuse(message) => Some(message)
      case Outcome.Start(record, effective, warnings) =>
        record.foreach { cutoff =>
          appState.recordHistoryCutoff(cutoff).commitSync()
          log.info("[HISTORY] history cutoff recorded: {}", cutoff.describe)
        }
        warnings.foreach(w => log.warn(w))
        log.info(
          "[HISTORY] policy {}: {}",
          describe(policy),
          effective.fold("every body and receipt is kept")(c => s"bodies and receipts are kept from ${c.describe}")
        )
        None

  def describe(policy: HistoryPolicy): String = policy match
    case HistoryPolicy.KeepAll              => "none"
    case HistoryPolicy.Pivot                => "pivot"
    case HistoryPolicy.Point(_, Some(name)) => name
    case HistoryPolicy.Point(cutoff, None)  => s"${cutoff.number}:0x${Hex.toHexString(cutoff.hash.toArray)}"
