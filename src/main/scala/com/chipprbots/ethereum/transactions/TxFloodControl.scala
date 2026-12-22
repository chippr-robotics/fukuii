package com.chipprbots.ethereum.transactions

import scala.collection.mutable
import scala.concurrent.duration.*

import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Disconnect
import com.chipprbots.ethereum.utils.Logger

/** What the pool does about a peer that sends transactions it refuses (B-873). One window per peer, counted equally
  * whatever the refusal, as Nethermind's `TxFloodController`
  * (`Nethermind.Network/P2P/Subprotocols/Eth/V62/TxFloodController.cs`, master, read 2026-12-12): go-ethereum has a 200
  * ms sleep when a delivered batch is more than 25% refused, Besu has no per-peer accounting of refusals at all.
  *
  * The state machine, per peer (each rule cites that file):
  *   - A tumbling window of `config.window` (60 s), anchored at the first time the peer is seen. It is rolled by the
  *     next call that finds `now >= checkpoint + window` (`ResetIfElapsed`): the counts and the three flags clear, and
  *     the new checkpoint is that call's time, not an aligned boundary.
  *   - [[Outcome.Counted]] and [[Outcome.Deferred]] add to the window's count. When `count / windowSeconds` exceeds
  *     `config.throttlePerSecond` (10: a double division, so the 601st with a 60 s window) the peer is downgraded until
  *     the window ends, once ([[Decision.Throttled]]).
  *   - When `(count - deferred) / windowSeconds` exceeds `config.disconnectPerSecond` (100: the 6001st) and the report
  *     is not a [[Outcome.Deferred]], the peer is to be disconnected, once per window ([[Decision.DisconnectFlood]]).
  *     In Nethermind this is the `else if` of the throttle test: a report that fires the throttle does not evaluate it.
  *     A report of one item can never fire both (6001 is far past 601), so this only matters for a batch; a batch that
  *     crosses both thresholds returns the disconnect, the stronger.
  *   - The first [[Outcome.Invalid]] of a window is [[Decision.DisconnectInvalid]]; it is not counted, and the next one
  *     in the same window is [[Decision.None]].
  *   - [[Outcome.BadProof]] downgrades at once and is not counted (`InvalidBlobProofs`).
  *   - [[allowed]] is asked once per incoming message that may be dropped. While the peer is downgraded it lets 11 of
  *     every 99 through (`10 < _random.Next(0, 99)` drops); a dropped message is not decoded and not reported, so it
  *     counts nothing. Which messages are asked is the caller's: as in Nethermind, `Transactions` and
  *     `NewPooledTransactionHashes`, not the `PooledTransactions` replies to this node's own requests.
  *
  * Differences from Nethermind, all of them fukuii's:
  *   - `exempt`: a peer for which it is true (the operator's trusted and maintained peers) is neither throttled nor
  *     disconnected, as fukuii exempts them from its dial limits and blacklist. Nethermind has no such rule in the
  *     controller. Off with `config.exemptTrusted = false`.
  *   - `config.observeOnly`: decisions are computed and returned as usual, and [[allowed]] never drops. The caller logs
  *     and counts them and does not act. Nethermind has no such mode.
  *   - A bounded peer map (`config.maxTrackedPeers`), insertion ordered: a new peer past the bound evicts the one seen
  *     first, which starts a fresh window if it returns. Nethermind's controller lives and dies with the session; the
  *     caller [[remove]]s a peer on disconnect for the same effect.
  *   - [[report]] takes a count, so that a message judged as a batch is one call. Time is not spent per item.
  *
  * Thread-safe: the pool actor and the transaction filter actor share one instance. One lock, held for O(1) work per
  * call, as Nethermind's `_accountingLock`. `exempt` is called outside it.
  *
  * @param clock
  *   epoch milliseconds, the pool's clock, so that a spec moves it
  * @param random
  *   `random(bound)` is uniform in `[0, bound)`, as `java.util.Random.nextInt(bound)`; a spec fixes it
  * @param exempt
  *   whether a peer is trusted or maintained by the operator
  */
final class TxFloodControl(
    val config: TxFloodConfig,
    clock: () => Long,
    random: Int => Int,
    exempt: PeerId => Boolean = _ => false
):
  import TxFloodControl.*

  final private class State(var checkpoint: Long):
    var counted = 0L
    var deferred = 0L
    var downgraded = false
    var floodRequested = false
    var invalidRequested = false

  private val lock = new Object
  private val peers = mutable.LinkedHashMap.empty[PeerId, State]
  private val removed = mutable.LinkedHashMap.empty[PeerId, Long]
  private val windowMillis = config.window.toMillis
  private val tombstoneMillis = math.min(windowMillis, 10_000L)
  private val windowSeconds = windowMillis / 1000.0
  // Nethermind's keep 11 of Next(0, 99): the percentage of the 99 values that pass, rounded
  private val keepOf99 = math.round(config.throttleKeepPercent * 99 / 100.0).toInt

  /** Whether decisions are to be acted on: the control is on and not in observe-only mode. */
  def enforcing: Boolean = config.enabled && !config.observeOnly

  private def tracked(peer: PeerId): Boolean =
    config.enabled && !(config.exemptTrusted && exempt(peer))

  /** `s` with its window rolled if it has run out. Under the lock. */
  private def rolled(s: State): State =
    val now = clock()
    if now >= s.checkpoint + windowMillis then
      s.checkpoint = now
      s.counted = 0L
      s.deferred = 0L
      s.downgraded = false
      s.floodRequested = false
      s.invalidRequested = false
    s

  /** The peer's state, new if it is not tracked, with its window rolled if it has run out. Under the lock. Only
    * [[report]] makes one, and none for a peer removed a moment ago ([[remove]]).
    */
  private def stateOf(peer: PeerId): Option[State] =
    val now = clock()
    peers.get(peer) match
      case Some(s) => Some(rolled(s))
      case None =>
        if removed.get(peer).exists(until => now < until) then None
        else
          if peers.size >= config.maxTrackedPeers then
            peers.headOption.foreach { case (oldest, _) => peers.remove(oldest) }
          val s = new State(now)
          peers.update(peer, s)
          Some(s)

  private def rate(count: Long): Double = count / windowSeconds

  /** Record `n` items of one `outcome` from `peer`, as judged, and say what to do about the peer. An outcome that
    * charges nothing ([[Outcome.NotCounted]]) makes no state for a peer not yet seen.
    */
  def report(peer: PeerId, outcome: Outcome, n: Int = 1): Decision =
    if n <= 0 || !tracked(peer) || outcome == Outcome.NotCounted then Decision.None
    else
      lock.synchronized {
        stateOf(peer) match
          case None => Decision.None
          case Some(s) =>
            outcome match
              case Outcome.Invalid =>
                if s.invalidRequested then Decision.None
                else
                  s.invalidRequested = true
                  Decision.DisconnectInvalid
              case Outcome.BadProof =>
                if s.downgraded then Decision.None
                else
                  s.downgraded = true
                  Decision.Throttled
              case Outcome.Deferred => count(s, n, deferred = true)
              case _                => count(s, n, deferred = false)
      }

  private def count(s: State, n: Int, deferred: Boolean): Decision =
    s.counted += n
    if deferred then s.deferred += n
    var decision: Decision = Decision.None
    if !s.downgraded && rate(s.counted) > config.throttlePerSecond then
      s.downgraded = true
      decision = Decision.Throttled
    // the throttle's else-if: reached on a report where it did not fire. For a batch, the items after the one that
    // crossed the throttle are such reports, and the disconnect threshold is far past the throttle's.
    if !deferred && !s.floodRequested && rate(s.counted - s.deferred) > config.disconnectPerSecond then
      s.floodRequested = true
      decision = Decision.DisconnectFlood
    decision

  /** Whether an incoming message from `peer` may be dropped now, ignoring observe-only mode: the peer is downgraded and
    * the draw does not keep it. One draw of `random` only while downgraded.
    */
  def wouldDrop(peer: PeerId): Boolean =
    if !tracked(peer) then false
    else
      lock.synchronized {
        peers.get(peer) match
          case Some(state) =>
            val s = rolled(state)
            s.downgraded && random(99) >= keepOf99
          case None => false
      }

  /** Whether an incoming message from `peer` is to be processed: false drops it before it is decoded or reported. */
  def allowed(peer: PeerId): Boolean = !wouldDrop(peer) || config.observeOnly

  /** Forget `peer`, at its disconnect: a peer that returns starts a fresh window. */
  def remove(peer: PeerId): Unit = lock.synchronized {
    peers.remove(peer)
    // A report still in a mailbox when the peer left must not make its state again: for a short while no state is
    // made for it. A peer id is the remote address, so an inbound peer that returns has a new one; a peer this node
    // dials again at the same address within that while is not counted until it ends.
    val now = clock()
    removed.remove(peer)
    removed.update(peer, now + tombstoneMillis)
    while removed.size > config.maxTrackedPeers do removed.remove(removed.head._1)
    ()
  }

  /** How many peers are tracked. */
  def trackedPeers: Int = lock.synchronized(peers.size)

  /** Whether `peer` is downgraded in its current window. A peer not seen is not. */
  def isDowngraded(peer: PeerId): Boolean = lock.synchronized {
    peers.get(peer).exists(s => clock() < s.checkpoint + windowMillis && s.downgraded)
  }

object TxFloodControl:

  /** How one transaction (or one announced hash) a peer sent was judged. The caller maps each refusal to one of these;
    * the mapping is `TxAdmission.Rejection` to outcome, kept next to the pool, not here.
    */
  enum Outcome:
    /** Refused for a reason the peer controls or could have known, and any refusal that is not one of the others:
      * counts toward the throttle and the disconnect alike, whatever the reason (underpriced, nonce too low, already
      * known, balance, replacement, pool full, a frame that failed validation, a frame withheld for the peer's debt,
      * the peer's excess of one message, a head-dependent gas-schedule refusal).
      */
    case Counted

    /** Refused for a bound of this node's own that Nethermind still counts toward the throttle only
      * (`FrameSimulationDeferred`: the frame validation queue is full): never the disconnect.
      */
    case Deferred

    /** Refused for a reason that is the node's, reported to no one: no chain head to judge at, state not readable, a
      * type not yet active where the node cannot say, the node's own library unavailable. Not counted at all.
      */
    case NotCounted

    /** A malformation no head and no fork can make valid: the peer disconnects at the first one of a window. Not
      * counted. Fork-independent only: a refusal whose verdict follows the head's fork or gas schedule
      * (`IntrinsicGasTooLow`, `FloorDataGasTooLow`, `IntrinsicCostExceedsCap`, the type gate, init-code and
      * authorization-list limits) is [[Counted]], because an honest peer one block past a fork activation sends
      * transactions this node, still before it, refuses. Nethermind covers that window with a retry after sender
      * recovery; this node has none.
      */
    case Invalid

    /** A blob sidecar or cell proof that does not hold: the peer is throttled at once (Nethermind `InvalidBlobProofs`).
      * Not counted, and not a disconnect. Reachable in production only through `BlobProofCount`: every other proof
      * class is in [[TxAdmission.dropsPeer]], and disconnects the peer where it is found, so the pool reports nothing
      * more for it.
      */
    case BadProof

  /** The outcome of a transaction `TxAdmission` refused with `rejection`, for the one pool path every peer's delivery
    * goes through. Total and exhaustive on purpose: a [[TxAdmission.Rejection]] added later does not compile until it
    * is classified here (B-873).
    *
    *   - [[Outcome.Invalid]]: refused on a rule that holds under every fork and head: the wrong chain id, EIP-2681's
    *     nonce cap, a tip above the fee cap, a set-code transaction with no authorization, a blob transaction with no
    *     blob hash. And a frame transaction that breaks a static constraint or whose proof frame's claim to a protocol
    *     verifier does not hold: EIP-8141 "Peer Handling" has a node disconnect the peer that supplies one (B-1109).
    *     Not a refusal by the pool's policy, by the head's state or by the fork, for which it MUST NOT. The static
    *     constraints are checked before the type gate, so none of them may depend on the fork: when a fork adds a frame
    *     mode (EIP-7906), that one must move behind the gate first.
    *   - [[Outcome.BadProof]]: a sidecar or proof that does not hold. Those in [[TxAdmission.dropsPeer]] already
    *     disconnect the peer at the place they are found, which is why the pool reports nothing more for them.
    *   - [[Outcome.NotCounted]]: this node's own limit or state (no chain head to judge at, the KZG library
    *     unavailable, a block producer's own eviction).
    *   - [[Rejection.InvalidSignature]] is [[Outcome.Counted]], not Invalid: an ecrecover failure and a bad v, r, s are
    *     not told apart here, and Nethermind counts `FailedToResolveSender` too.
    *   - everything else [[Outcome.Counted]], among them the refusals that follow the head's fork or gas schedule
    *     (intrinsic gas and the data floor, the type gate, the init-code and blob limits): an honest peer one block
    *     past a fork activation sends what this node refuses.
    */
  def outcome(rejection: TxAdmission.Rejection): Outcome =
    import TxAdmission.Rejection.*
    rejection match
      case _: TypeNotSupported         => Outcome.Counted
      case _: InitCodeTooLarge         => Outcome.Counted
      case _: GasLimitTooHigh          => Outcome.Counted
      case ExceedsBlockGasLimit        => Outcome.Counted
      case TipAboveFeeCap              => Outcome.Invalid
      case _: InvalidChainId           => Outcome.Invalid
      case InvalidSignature            => Outcome.Counted // an ecrecover failure and a bad v, r, s are not told apart
      case NonceMax                    => Outcome.Invalid
      case _: IntrinsicGasTooLow       => Outcome.Counted
      case _: FloorDataGasTooLow       => Outcome.Counted
      case _: IntrinsicCostExceedsCap  => Outcome.Counted
      case _: TipBelowMinimum          => Outcome.Counted
      case _: BlobFeeCapBelowMinimum   => Outcome.Counted
      case MissingSidecar              => Outcome.BadProof
      case _: FrameStatic              => Outcome.Invalid
      case _: FramePrefix              => Outcome.Counted
      case _: FramePrefixGasLimit      => Outcome.Counted
      case _: FrameClaim               => Outcome.Invalid
      case _: FrameNotYet              => Outcome.NotCounted
      case _: FrameValidation          => Outcome.Counted
      case _: FrameTrace               => Outcome.Counted
      case _: FramePrefixInvalid       => Outcome.Counted
      case _: FrameExpired             => Outcome.Counted
      case _: FrameExpiresSoon         => Outcome.NotCounted
      case _: FramePayerExposure       => Outcome.Counted
      case _: FramePaymasterCap        => Outcome.Counted
      case _: FrameSignerCap           => Outcome.Counted
      case FrameCapacityUnderpriced    => Outcome.Counted
      case _: FrameUnpaidBuilds        => Outcome.NotCounted
      case FrameSenderPending          => Outcome.Counted
      case _: FrameRetry               => Outcome.NotCounted
      case _: NonceTooHigh             => Outcome.Counted
      case EmptyAuthList               => Outcome.Invalid
      case _: NonceTooLow              => Outcome.Counted
      case _: SenderNotEoa             => Outcome.Counted
      case _: InsufficientFunds        => Outcome.Counted
      case BloblessBlobTx              => Outcome.Invalid
      case _: BlobCommitmentCount      => Outcome.BadProof
      case _: BlobHashMismatch         => Outcome.BadProof
      case _: BlobLimitExceeded        => Outcome.Counted
      case _: TooManyBlobs             => Outcome.Counted
      case _: SidecarFormat            => Outcome.BadProof
      case _: BlobCountMismatch        => Outcome.BadProof
      case _: BlobProofCount           => Outcome.BadProof
      case _: KzgVerification          => Outcome.BadProof
      case _: InvalidBlobProof         => Outcome.BadProof
      case _: CellProofVerification    => Outcome.BadProof
      case CellProofNotSupported       => Outcome.Counted
      case _: KzgUnavailable           => Outcome.NotCounted
      case AlreadyKnown                => Outcome.Counted
      case _: InsufficientFundsQueued  => Outcome.Counted
      case _: InsufficientFundsBumped  => Outcome.Counted
      case ReplaceUnderpriced          => Outcome.Counted
      case _: ReplaceUnderpricedDetail => Outcome.Counted
      case OutOfOrderFromDelegated     => Outcome.Counted
      case InflightTxLimitReached      => Outcome.Counted
      case AuthorityReserved           => Outcome.Counted
      case AlreadyReserved             => Outcome.Counted

  /** Whether a refusal stays true, so that the pool remembers the hash and does not fetch it again (B-884): the
    * malformations and bad proofs, a signature that does not recover, an init code over its limit, a nonce below the
    * account's. Not the refusals a block, a fork, a balance, a pool's fullness or this node's own want can undo.
    */
  def remembered(rejection: TxAdmission.Rejection): Boolean =
    import TxAdmission.Rejection.*
    outcome(rejection) match
      case Outcome.Invalid | Outcome.BadProof => true
      case _ =>
        rejection match
          case InvalidSignature | _: InitCodeTooLarge | _: NonceTooLow => true
          case _                                                       => false

  /** What the caller does about a peer after a [[TxFloodControl.report]]. In observe-only mode the caller logs and
    * counts it, and does nothing.
    */
  enum Decision:
    /** Nothing, or nothing new. */
    case None

    /** The peer has just been downgraded for the rest of its window: [[TxFloodControl.allowed]] drops most of its
      * messages. Returned once per downgrade, for the log and the counter.
      */
    case Throttled

    /** Disconnect: the peer sent an [[Outcome.Invalid]] transaction. */
    case DisconnectInvalid

    /** Disconnect: the peer's refusals passed the flood threshold. */
    case DisconnectFlood

/** Acts on what a [[TxFloodControl]] decides: counts it, logs it, and disconnects the peer. The pool actor and the
  * transaction filter actor each hold the same one, so it touches no actor state: the metrics are atomic and the
  * disconnect is a message.
  *
  * In observe-only mode ([[TxFloodConfig.observeOnly]]) every decision is counted and logged as it would have been and
  * nobody is disconnected or dropped.
  *
  * @param disconnect
  *   `disconnect(peer, reason)` with a devp2p disconnect code: `PeerManagerActor.DisconnectPeerFireAndForgetCmd`
  */
final class TxFloodEnforcer(
    val control: TxFloodControl,
    metrics: TxPoolMetrics,
    disconnect: (PeerId, Int) => Unit
) extends Logger:
  import TxFloodControl.*

  private def observing: Boolean = control.config.observeOnly

  /** Whether flood control is on at all. Off, no hook of the pool or the filter does anything. */
  def enabled: Boolean = control.config.enabled

  /** Whether an incoming message of `messageType` (`transactions`, `announcements`) from `peer` is read: false means it
    * is dropped unread. A message that would be dropped is counted, in observe-only mode too, and then read.
    */
  def allowed(peer: PeerId, messageType: String): Boolean =
    if !enabled then true
    else if control.wouldDrop(peer) then
      metrics.floodMessageThrottled(messageType)
      log.trace(
        "Dropping {} message from throttled peer {}{}",
        messageType,
        peer,
        if observing then " (observed)" else ""
      )
      observing
    else true

  /** Record `n` refusals of one `outcome` from `peer`, and act on the decision. Returns it, so that a caller that has
    * more work to do for the peer (decoding, recovering senders) can stop when it is to be disconnected.
    */
  def report(peer: PeerId, outcome: Outcome, n: Int = 1): Decision =
    if !enabled then Decision.None
    else reportEnabled(peer, outcome, n)

  private def reportEnabled(peer: PeerId, outcome: Outcome, n: Int): Decision =
    outcome match
      case Outcome.Counted  => metrics.floodRefusalsCounted(n)
      case Outcome.Deferred => metrics.floodRefusalsDeferred(n)
      case _                => ()
    val decision = control.report(peer, outcome, n)
    decision match
      case Decision.None => ()
      case Decision.Throttled =>
        log.info(
          "Peer {} sends refused transactions faster than {}/s: throttled until its window ends",
          peer,
          control.config.throttlePerSecond
        )
      case Decision.DisconnectInvalid =>
        disconnectFor(peer, "invalid", "sent a provably invalid transaction")
      case Decision.DisconnectFlood =>
        disconnectFor(peer, "flood", s"sent refused transactions faster than ${control.config.disconnectPerSecond}/s")
    decision

  private def disconnectFor(peer: PeerId, reason: String, why: String): Unit =
    metrics.floodDisconnect(reason)
    if observing then log.info("Peer {} {} (observe-only: not disconnected)", peer, why)
    else
      log.info("Peer {} {}: disconnecting", peer, why)
      disconnect(peer, Disconnect.Reasons.UselessPeer)

  /** Whether a decision means the peer is, or in observe-only mode would be, gone. */
  def disconnects(decision: Decision): Boolean =
    (decision == Decision.DisconnectInvalid || decision == Decision.DisconnectFlood) && !observing

object TxFloodEnforcer:

  /** One that never throttles or disconnects, for a pool built without flood control. */
  def disabled(metrics: TxPoolMetrics = TxPoolMetrics.Node): TxFloodEnforcer =
    new TxFloodEnforcer(
      new TxFloodControl(TxFloodConfig.Default.copy(enabled = false), () => 0L, _ => 0),
      metrics,
      (_, _) => ()
    )

/** `txPool.flood-control` (B-873). Every number is Nethermind's, from
  * `Nethermind.Network/P2P/Subprotocols/Eth/V62/TxFloodController.cs` (master, read 2026-12-12); the keys that are
  * fukuii's own say so.
  *
  * @param enabled
  *   off: nothing is tracked, counted or dropped. FUKUII POLICY (Nethermind's controller has `IsEnabled`, which turns
  *   off the throttle only)
  * @param window
  *   the window of one peer's count: `_checkInterval = TimeSpan.FromSeconds(60)`
  * @param throttlePerSecond
  *   downgrade when the window's refusals per second exceed this: `_notAcceptedSinceLastCheck / _checkInterval > 10`,
  *   (601 in 60 s)
  * @param disconnectPerSecond
  *   disconnect when the window's refusals, deferrals excluded, per second exceed this: `> 100` (6001 in 60 s)
  * @param throttleKeepPercent
  *   the share of a downgraded peer's messages let through: Nethermind drops when `10 < Next(0, 99)`, so keeps 11 of 99
  *   , which 11 rounds to exactly
  * @param maxTrackedPeers
  *   the most peers tracked at once, the first seen forgotten first. FUKUII POLICY (Nethermind's is one controller per
  *   session)
  * @param exemptTrusted
  *   exempt the operator's trusted and maintained peers from both stages. FUKUII POLICY (not in Nethermind)
  * @param observeOnly
  *   compute, log and count every decision and act on none. FUKUII POLICY (not in Nethermind)
  */
final case class TxFloodConfig(
    enabled: Boolean,
    window: FiniteDuration,
    throttlePerSecond: Int,
    disconnectPerSecond: Int,
    throttleKeepPercent: Int,
    maxTrackedPeers: Int,
    exemptTrusted: Boolean,
    observeOnly: Boolean
):
  require(window >= 1.second, "flood-control.window must be at least 1 second")
  require(throttlePerSecond >= 1, "flood-control.throttle-per-second must be at least 1")
  require(
    disconnectPerSecond >= throttlePerSecond,
    "flood-control.disconnect-per-second must not be below flood-control.throttle-per-second"
  )
  require(
    throttleKeepPercent >= 0 && throttleKeepPercent <= 100,
    "flood-control.throttle-keep-percent must be within [0, 100]"
  )
  require(maxTrackedPeers >= 1, "flood-control.max-tracked-peers must be at least 1")

object TxFloodConfig:

  val Default: TxFloodConfig = TxFloodConfig(
    enabled = true,
    window = 60.seconds,
    throttlePerSecond = 10,
    disconnectPerSecond = 100,
    throttleKeepPercent = 11,
    maxTrackedPeers = 1024,
    exemptTrusted = true,
    observeOnly = false
  )

  /** `txPool.flood-control`, each key optional: a key left out takes its [[Default]]. */
  def apply(txPool: com.typesafe.config.Config): TxFloodConfig =
    if !txPool.hasPath("flood-control") then Default
    else
      val c = txPool.getConfig("flood-control")
      def int(key: String, default: Int) = if c.hasPath(key) then c.getInt(key) else default
      def bool(key: String, default: Boolean) = if c.hasPath(key) then c.getBoolean(key) else default
      TxFloodConfig(
        enabled = bool("enabled", Default.enabled),
        window = if c.hasPath("window") then c.getDuration("window").toNanos.nanos else Default.window,
        throttlePerSecond = int("throttle-per-second", Default.throttlePerSecond),
        disconnectPerSecond = int("disconnect-per-second", Default.disconnectPerSecond),
        throttleKeepPercent = int("throttle-keep-percent", Default.throttleKeepPercent),
        maxTrackedPeers = int("max-tracked-peers", Default.maxTrackedPeers),
        exemptTrusted = bool("exempt-trusted", Default.exemptTrusted),
        observeOnly = bool("observe-only", Default.observeOnly)
      )
