package com.chipprbots.ethereum.stratum

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try

import com.typesafe.config.Config
import com.typesafe.config.ConfigException

import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.stratum.miners.ManagedMiner
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.stratum.share.Vardiff
import com.chipprbots.ethereum.stratum.share.VerificationMode
import com.chipprbots.ethereum.utils.NetworkType

/** One stratum listener of `fukuii.mining.stratum.listeners` (spec 031 `contracts/config.md`).
  *
  * @param index
  *   its place in the list, for the messages (`listeners.0`) and the name it registers with the TLS reload loop
  * @param tls
  *   its `tls.enabled`; the profile and client-auth mode are read by `TlsConfig.stratum`
  * @param minShareDifficulty
  *   its own `min-share-difficulty`, where it sets one: the floor of its sessions' share difficulty in place of the
  *   block's (spec 031 S5). An ASIC that will not work an easy target and a CPU client that cannot work a hard one can
  *   then share a node, each on its own port
  * @param backlog
  *   its `backlog` (B-838): the accept queue of its socket, 1 to 65535. The kernel caps it at `net.core.somaxconn`, so
  *   a larger value takes effect only where that is raised too
  */
final case class StratumListener(
    index: Int,
    interface: String,
    port: Int,
    dialects: Set[Dialect],
    tls: Boolean,
    minShareDifficulty: Option[BigInt] = None,
    backlog: Int = StratumListener.DefaultBacklog
):
  def path: String = s"${StratumConfig.Prefix}.listeners.$index"

  /** The name the listener's TLS context registers under with the reload loop: one per listener. */
  def reloadName: String = s"stratum-$index"

object StratumListener:

  /** `backlog`'s default: a farm that reconnects at once after a restart or a network blip opens hundreds of
    * connections within a second, and the 100 of Pekko's own default dropped the SYNs past it (B-838).
    */
  val DefaultBacklog: Int = 1024

/** Share difficulty, in expected hashes per share (research R-08): the unit of block difficulty, so a share target and
  * a block target compare directly.
  */
final case class StratumDifficulty(
    initialEthproxy: BigInt,
    initialEs1: BigInt,
    min: BigInt,
    max: BigInt,
    targetShareInterval: FiniteDuration = 5.seconds,
    retargetShares: Int = 16,
    retargetTime: FiniteDuration = 60.seconds
):
  /** The EthProxy session's difficulty, within [min, max]. */
  def ethproxy: BigInt = initialEthproxy.max(min).min(max)

  /** The ES1 session's difficulty, within [min, max]. */
  def es1: BigInt = initialEs1.max(min).min(max)

  /** A session's vardiff (research R-10), never below `floor` (`min-share-difficulty`). */
  def vardiff(floor: BigInt): Vardiff.Settings =
    Vardiff.Settings(targetShareInterval, retargetShares, retargetTime, min, max, floor)

/** `verification` beyond its `threads` and `queue` (spec 031 S4, research R-04, B-784).
  *
  * @param mode
  *   `light` (the default: the epoch's light cache, no DAG held) or `full-dag`
  * @param dagDir
  *   where full-dag mode keeps its DAG files; None is `<datadir>/pool-dag`. Never the miner's `ethash-dir`, whose
  *   manager deletes the files it does not use
  * @param dagLookahead
  *   blocks before an epoch boundary at which full-dag mode generates the next epoch's DAG
  * @param dagRetryBackoff
  *   the wait before a DAG whose generation failed is generated again, doubled at each failure in a row
  * @param siblingRearm
  *   the sibling safety valve (`verification.sibling-rearm`): where the chain has not moved past a parent this long
  *   after a block on it was handed to import, the next verified block on the parent is handed over too
  * @param deadline
  *   how long a submit's verification may take (`verification.deadline`, B-836) before its session is answered busy and
  *   reads its next request; 1s up to below idle-timeout
  */
final case class StratumVerification(
    mode: VerificationMode = VerificationMode.Light,
    dagDir: Option[String] = None,
    dagLookahead: Long = 1000L,
    dagRetryBackoff: FiniteDuration = 1.minute,
    siblingRearm: FiniteDuration = 15.seconds,
    deadline: FiniteDuration = 30.seconds
):
  /** The full-DAG directory, absolute: `dag-dir`, or `<datadir>/pool-dag`. Left where it is the miner's `ethash-dir`,
    * whose `EthashDAGManager` deletes the DAG files there that it does not use (B-784).
    */
  def dagDirectory(datadir: String, minerEthashDir: String): Either[String, java.nio.file.Path] =
    val dir = java.nio.file.Paths.get(dagDir.getOrElse(s"$datadir/pool-dag")).toAbsolutePath.normalize
    val minerDir = java.nio.file.Paths.get(minerEthashDir).toAbsolutePath.normalize
    Either.cond(
      dir != minerDir,
      dir,
      s"${StratumConfig.Prefix}.verification.dag-dir ($dir) must not be the miner's ethash-dir: its DAG manager " +
        "deletes the DAG files there that it does not use"
    )

/** `fukuii.mining.stratum` (spec 031 `contracts/config.md`), the keys this release reads.
  *
  * The JobManager's own keys are in [[com.chipprbots.ethereum.stratum.job.JobManagerConfig]], which reads the same
  * block: `enabled` and `solo.max-coinbases` here, and the hidden `internal` keys of the S2 measurement.
  *
  * @param verificationThreads
  *   the threads that check submitted work, apart from import and sync (FR-017)
  * @param verificationQueue
  *   the checks that may wait for a thread; one more is answered busy (error 26)
  * @param firstRequestTimeout
  *   how long a connection has, from its accept, to log in (`first-request-timeout`): a TLS handshake, blank lines and
  *   requests before the login all count against it
  * @param malformedLimit
  *   the protocol errors a connection may cause before it is closed (`abuse.malformed-limit`): malformed requests and
  *   unknown methods
  * @param minShareDifficulty
  *   the floor of a session's share difficulty (`min-share-difficulty`; 0, the default, is no floor): a share target is
  *   never easier than this, for ASICs that will not work a target too easy for them. Above the network difficulty it
  *   hides the blocks the miner finds below the floor
  * @param invalidShareLimit
  *   the invalid or low-difficulty submits in a row a session may send before it is closed
  *   (`abuse.invalid-share-limit`), so that a few connections cannot keep the verification threads busy with work that
  *   is never a block
  * @param abuse
  *   the abuse policy across connections (S6, research R-15): on whenever stratum is
  * @param statsRetention
  *   how long a worker's statistics are kept after its last session closes (`stats-retention`)
  * @param perLogin
  *   `metrics.per-login`: the per-login series, off by default
  * @param maxLogins
  *   `metrics.max-logins`: the logins with a series of their own; the rest are `login="other"`
  * @param managedMiners
  *   `managed-miners` (S8c, FR-068): the miners whose cgminer API the node polls, and with `write = true` may change
  */
final case class StratumConfig(
    enabled: Boolean,
    listeners: Seq[StratumListener],
    allowPlaintextPublic: Boolean,
    maxConnections: Int,
    maxConnectionsPerIp: Int,
    idleTimeout: FiniteDuration,
    firstRequestTimeout: FiniteDuration,
    maxLineBytes: Int,
    extranonceBytes: Int,
    difficulty: StratumDifficulty,
    minShareDifficulty: BigInt,
    verificationThreads: Int,
    verificationQueue: Int,
    soloMaxCoinbases: Int,
    malformedLimit: Int,
    invalidShareLimit: Int,
    verification: StratumVerification = StratumVerification(),
    abuse: AbuseSettings = AbuseSettings(),
    statsRetention: FiniteDuration = 1.hour,
    perLogin: Boolean = false,
    maxLogins: Int = 200,
    events: StratumEventsConfig = StratumEventsConfig(),
    managedMiners: Vector[ManagedMiner] = Vector.empty,
    quietResend: FiniteDuration = 15.seconds
)

/** `events` (spec 031 S7, FR-022, FR-026, FR-027; research R-11, R-13): the durable event outbox.
  *
  * @param enabled
  *   the outbox is kept at `<datadir>/pool-events`; no consumer is required
  * @param retentionCount
  *   the events kept at most
  * @param retentionAge
  *   the oldest an event kept may be; at least twice the largest PPLNS window plus maturity at the expected share rate
  * @param includeRemoteAddr
  *   `session.opened` carries the miner's `IP:port` (FR-027); off by default
  * @param statusFinalDepth
  *   a found block's status is followed until this depth
  * @param subscriptionBuffer
  *   the events a live `pool_subscribe` stream holds for a reader that is slower than the pool; past it the stream ends
  *   with -32051 lagging
  * @param shares
  *   `share.*` and `session.*` events are written too (B-845). Off by default: they are one event per share, so a
  *   farm's store grows by gigabytes a day whether or not anything reads it, while the `block.*` events and the
  *   found-block tracker they carry are a few a day. Turn it on once a payout consumer reads the outbox.
  */
final case class StratumEventsConfig(
    enabled: Boolean = true,
    retentionCount: Long = 50000000L,
    retentionAge: FiniteDuration = 7.days,
    includeRemoteAddr: Boolean = false,
    statusFinalDepth: Int = 128,
    subscriptionBuffer: Int = 4096,
    shares: Boolean = false
)

object StratumConfig:

  /** The block, under the node's `fukuii` config. */
  val Path: String = "mining.stratum"

  /** The block as the operator writes it, for the messages. */
  val Prefix: String = s"fukuii.$Path"

  /** The defaults of `contracts/config.md` for the keys an operator's file may leave out. */
  val Defaults: StratumConfig = StratumConfig(
    enabled = false,
    listeners = Seq(StratumListener(0, "127.0.0.1", 8008, Set(Dialect.EthProxy, Dialect.Es1), tls = false)),
    allowPlaintextPublic = false,
    maxConnections = 10000,
    maxConnectionsPerIp = 64,
    idleTimeout = 120.seconds,
    firstRequestTimeout = 10.seconds,
    maxLineBytes = 4096,
    extranonceBytes = 2,
    difficulty = StratumDifficulty(
      initialEthproxy = BigInt(4000000000L),
      initialEs1 = BigInt(8589934592L),
      min = BigInt(100000000L),
      max = BigInt(1000000000000000L)
    ),
    minShareDifficulty = BigInt(0),
    verificationThreads = 2,
    verificationQueue = 4096,
    soloMaxCoinbases = 64,
    malformedLimit = 5,
    invalidShareLimit = 10
  )

  /** The smallest `max-line-bytes`: an EthProxy `eth_submitWork` with its 0x-hex fields is about 250 bytes. */
  val MinLineBytes: Int = 256

  /** The largest `max-line-bytes`: no EthProxy or EthereumStratum request comes near it. */
  val MaxLineBytes: Int = 65536

  /** The block in `fukuii` (the node's config, rooted at `fukuii`), every bound checked. Left: the first key out of
    * range or of the wrong type, named as the operator wrote it.
    */
  def from(fukuii: Config): Either[String, StratumConfig] =
    if !fukuii.hasPath(Path) then Right(Defaults)
    else
      val block = fukuii.getConfig(Path)
      val d = Defaults
      for
        enabled <- read(block, "enabled", d.enabled)(_.getBoolean(_))
        listeners <- listenersOf(block)
        plaintext <- read(block, "allow-plaintext-public", d.allowPlaintextPublic)(_.getBoolean(_))
        maxConnections <- read(block, "max-connections", d.maxConnections)(_.getInt(_))
        perIp <- read(block, "max-connections-per-ip", d.maxConnectionsPerIp)(_.getInt(_))
        idle <- read(block, "idle-timeout", d.idleTimeout)((c, k) => c.getDuration(k).toMillis.millis)
        firstRequest <- read(block, "first-request-timeout", d.firstRequestTimeout)((c, k) =>
          c.getDuration(k).toMillis.millis
        )
        maxLine <- read(block, "max-line-bytes", d.maxLineBytes)(_.getInt(_))
        extranonce <- read(block, "extranonce-bytes", d.extranonceBytes)(_.getInt(_))
        initialEthproxy <- read(block, "difficulty.initial-ethproxy", d.difficulty.initialEthproxy)(big)
        initialEs1 <- read(block, "difficulty.initial-es1", d.difficulty.initialEs1)(big)
        min <- read(block, "difficulty.min", d.difficulty.min)(big)
        max <- read(block, "difficulty.max", d.difficulty.max)(big)
        interval <- read(block, "difficulty.target-share-interval", d.difficulty.targetShareInterval)(duration)
        retargetShares <- read(block, "difficulty.retarget-shares", d.difficulty.retargetShares)(_.getInt(_))
        retargetTime <- read(block, "difficulty.retarget-time", d.difficulty.retargetTime)(duration)
        minShare <- read(block, "min-share-difficulty", d.minShareDifficulty)(big)
        threads <- read(block, "verification.threads", d.verificationThreads)(_.getInt(_))
        queue <- read(block, "verification.queue", d.verificationQueue)(_.getInt(_))
        modeName <- read(block, "verification.mode", "light")(_.getString(_))
        mode <- VerificationMode
          .parse(modeName)
          .toRight(s"$Prefix.verification.mode: '$modeName' is not a mode (light or full-dag)")
        dagDir <- read[Option[String]](block, "verification.dag-dir", None)((c, k) => Some(c.getString(k).trim))
        dagLookahead <- read(block, "verification.dag-lookahead", d.verification.dagLookahead)(_.getLong(_))
        dagBackoff <- read(block, "verification.dag-retry-backoff", d.verification.dagRetryBackoff)(duration)
        siblingRearm <- read(block, "verification.sibling-rearm", d.verification.siblingRearm)(duration)
        deadline <- read(block, "verification.deadline", d.verification.deadline)(duration)
        coinbases <- read(block, "solo.max-coinbases", d.soloMaxCoinbases)(_.getInt(_))
        malformed <- read(block, "abuse.malformed-limit", d.malformedLimit)(_.getInt(_))
        invalidShares <- read(block, "abuse.invalid-share-limit", d.invalidShareLimit)(_.getInt(_))
        abuse <- abuseOf(block, malformed)
        statsRetention <- read(block, "stats-retention", d.statsRetention)(duration)
        perLogin <- read(block, "metrics.per-login", d.perLogin)(_.getBoolean(_))
        maxLogins <- read(block, "metrics.max-logins", d.maxLogins)(_.getInt(_))
        eventsOn <- read(block, "events.enabled", d.events.enabled)(_.getBoolean(_))
        retentionCount <- read(block, "events.retention-count", d.events.retentionCount)(_.getLong(_))
        retentionAge <- read(block, "events.retention-age", d.events.retentionAge)(duration)
        remoteAddr <- read(block, "events.include-remote-addr", d.events.includeRemoteAddr)(_.getBoolean(_))
        finalDepth <- read(block, "events.status-final-depth", d.events.statusFinalDepth)(_.getInt(_))
        subscriptionBuffer <- read(block, "events.subscription-buffer", d.events.subscriptionBuffer)(_.getInt(_))
        shareEvents <- read(block, "events.shares", d.events.shares)(_.getBoolean(_))
        managedMiners <- ManagedMiner.listOf(block, Prefix)
        quiet <- read(block, "quiet-resend", d.quietResend)((c, k) => c.getDuration(k).toMillis.millis)
        config = StratumConfig(
          enabled,
          listeners,
          plaintext,
          maxConnections,
          perIp,
          idle,
          firstRequest,
          maxLine,
          extranonce,
          StratumDifficulty(initialEthproxy, initialEs1, min, max, interval, retargetShares, retargetTime),
          minShare,
          threads,
          queue,
          coinbases,
          malformed,
          invalidShares,
          StratumVerification(mode, dagDir, dagLookahead, dagBackoff, siblingRearm, deadline),
          abuse,
          statsRetention,
          perLogin,
          maxLogins,
          StratumEventsConfig(
            eventsOn,
            retentionCount,
            retentionAge,
            remoteAddr,
            finalDepth,
            subscriptionBuffer,
            shareEvents
          ),
          managedMiners,
          quiet
        )
        _ <- bounds(config)
      yield config

  /** The bounds of `contracts/config.md` (T028). */
  def bounds(c: StratumConfig): Either[String, Unit] =
    val d = c.difficulty
    val a = c.abuse
    val checks: Seq[(Boolean, String)] = Seq(
      (c.maxConnections >= 1 && c.maxConnections <= 1000000) -> s"$Prefix.max-connections must be within 1 and 1000000",
      (c.maxConnectionsPerIp >= 1) -> s"$Prefix.max-connections-per-ip must be at least 1",
      (c.maxConnectionsPerIp <= c.maxConnections) ->
        s"$Prefix.max-connections-per-ip (${c.maxConnectionsPerIp}) must not exceed max-connections (${c.maxConnections})",
      (c.idleTimeout >= 1.second && c.idleTimeout <= 1.hour) -> s"$Prefix.idle-timeout must be within 1s and 1h",
      (c.quietResend == Duration.Zero || (c.quietResend >= 1.second && c.quietResend < c.idleTimeout)) ->
        s"$Prefix.quiet-resend must be 0 (off) or at least 1s and below idle-timeout (${c.idleTimeout})",
      (c.verification.deadline >= 1.second && c.verification.deadline < c.idleTimeout) ->
        s"$Prefix.verification.deadline must be at least 1s and below idle-timeout (${c.idleTimeout})",
      (c.firstRequestTimeout >= 1.second && c.firstRequestTimeout <= c.idleTimeout) ->
        s"$Prefix.first-request-timeout must be at least 1s and not exceed idle-timeout (${c.idleTimeout})",
      (c.maxLineBytes >= MinLineBytes && c.maxLineBytes <= MaxLineBytes) ->
        s"$Prefix.max-line-bytes must be within $MinLineBytes and $MaxLineBytes",
      Set(2, 3).contains(c.extranonceBytes) -> s"$Prefix.extranonce-bytes must be 2 or 3",
      // every ES1 session holds a distinct extranonce: the node must not admit more connections than there are values
      (!c.listeners.exists(_.dialects(Dialect.Es1)) || c.maxConnections.toLong <= (1L << (8 * c.extranonceBytes))) ->
        (s"$Prefix.max-connections (${c.maxConnections}) must not exceed ${1L << (8 * c.extranonceBytes)}, the " +
          s"extranonces of extranonce-bytes = ${c.extranonceBytes}, while a listener serves es1: set extranonce-bytes = 3"),
      (d.min >= 1) -> s"$Prefix.difficulty.min must be at least 1",
      (d.min <= d.max) -> s"$Prefix.difficulty.min (${d.min}) must not exceed difficulty.max (${d.max})",
      (d.min <= d.initialEthproxy && d.initialEthproxy <= d.max) ->
        s"$Prefix.difficulty.initial-ethproxy (${d.initialEthproxy}) must be within difficulty.min and difficulty.max",
      (d.min <= d.initialEs1 && d.initialEs1 <= d.max) ->
        s"$Prefix.difficulty.initial-es1 (${d.initialEs1}) must be within difficulty.min and difficulty.max",
      (c.minShareDifficulty >= 0 && c.minShareDifficulty <= d.max) ->
        s"$Prefix.min-share-difficulty (${c.minShareDifficulty}) must be within 0 and difficulty.max (${d.max})",
      c.listeners.forall(_.minShareDifficulty.forall(m => m >= 0 && m <= d.max)) -> {
        val l = c.listeners.find(_.minShareDifficulty.exists(m => m < 0 || m > d.max))
        s"${l.fold(Prefix)(_.path)}.min-share-difficulty (${l.flatMap(_.minShareDifficulty).getOrElse("")}) must be " +
          s"within 0 and difficulty.max (${d.max})"
      },
      (c.verificationThreads >= 1 && c.verificationThreads <= 64) ->
        s"$Prefix.verification.threads must be within 1 and 64",
      (c.verificationQueue >= 1 && c.verificationQueue <= 1000000) ->
        s"$Prefix.verification.queue must be within 1 and 1000000",
      (d.targetShareInterval >= 100.millis && d.targetShareInterval <= 10.minutes) ->
        s"$Prefix.difficulty.target-share-interval must be within 100ms and 10m",
      (d.retargetShares >= 1 && d.retargetShares <= 10000) ->
        s"$Prefix.difficulty.retarget-shares must be within 1 and 10000",
      (d.retargetTime >= 1.second && d.retargetTime <= 1.hour) ->
        s"$Prefix.difficulty.retarget-time must be within 1s and 1h",
      c.verification.dagDir.forall(_.nonEmpty) -> s"$Prefix.verification.dag-dir must not be empty",
      (c.verification.dagLookahead >= 0 && c.verification.dagLookahead <= 30000) ->
        s"$Prefix.verification.dag-lookahead must be within 0 and 30000",
      (c.verification.dagRetryBackoff >= 1.second && c.verification.dagRetryBackoff <= 1.hour) ->
        s"$Prefix.verification.dag-retry-backoff must be within 1s and 1h",
      (c.verification.siblingRearm >= 1.second && c.verification.siblingRearm <= 10.minutes) ->
        s"$Prefix.verification.sibling-rearm must be within 1s and 10m",
      (c.soloMaxCoinbases >= 0 && c.soloMaxCoinbases <= 4096) ->
        s"$Prefix.solo.max-coinbases must be within 0 and 4096",
      (c.malformedLimit >= 1 && c.malformedLimit <= 1000) -> s"$Prefix.abuse.malformed-limit must be within 1 and 1000",
      (c.invalidShareLimit >= 1 && c.invalidShareLimit <= 100000) ->
        s"$Prefix.abuse.invalid-share-limit must be within 1 and 100000",
      (!c.enabled || c.listeners.nonEmpty) -> s"$Prefix.listeners: enabled = true needs at least one listener",
      (a.invalidRatio > 0 && a.invalidRatio <= 1) -> s"$Prefix.abuse.invalid-ratio must be above 0 and at most 1",
      (a.staleRatio > 0 && a.staleRatio <= 1) -> s"$Prefix.abuse.stale-ratio must be above 0 and at most 1",
      (a.maxRequestsPerSecond >= 1 && a.maxRequestsPerSecond <= 100000) ->
        s"$Prefix.abuse.max-requests-per-second must be within 1 and 100000",
      (a.checkAfterShares >= 1 && a.checkAfterShares <= 100000) ->
        s"$Prefix.abuse.check-after-shares must be within 1 and 100000",
      (a.busyLimit >= 1 && a.busyLimit <= 1000000) -> s"$Prefix.abuse.busy-limit must be within 1 and 1000000",
      (a.authorizeFailureLimit >= 1 && a.authorizeFailureLimit <= 10000) ->
        s"$Prefix.abuse.authorize-failure-limit must be within 1 and 10000",
      (a.connectionRefusalLimit >= 1 && a.connectionRefusalLimit <= 1000000) ->
        s"$Prefix.abuse.connection-refusal-limit must be within 1 and 1000000",
      (a.maxCoinbasesPerIp >= 1 && a.maxCoinbasesPerIp <= 4096) ->
        s"$Prefix.abuse.max-coinbases-per-ip must be within 1 and 4096",
      (a.window >= 1.second && a.window <= 24.hours) -> s"$Prefix.abuse.window must be within 1s and 24h",
      (a.banDuration >= 1.second && a.banDuration <= 30.days) -> s"$Prefix.abuse.ban-duration must be within 1s and 30d",
      (a.throttleDifficultyFactor >= 1 && a.throttleDifficultyFactor <= 1024) ->
        s"$Prefix.abuse.throttle.difficulty-factor must be within 1 and 1024",
      (a.throttleSubmitsPerMinute >= 1 && a.throttleSubmitsPerMinute <= 60000) ->
        s"$Prefix.abuse.throttle.submits-per-minute must be within 1 and 60000",
      (a.maxTracked >= 1000 && a.maxTracked <= 10000000) -> s"$Prefix.abuse.max-tracked must be within 1000 and 10000000",
      (c.statsRetention >= 1.minute && c.statsRetention <= 7.days) ->
        s"$Prefix.stats-retention must be within 1m and 7d",
      (c.maxLogins >= 1 && c.maxLogins <= 10000) -> s"$Prefix.metrics.max-logins must be within 1 and 10000",
      (c.events.retentionCount >= 1000 && c.events.retentionCount <= 10000000000L) ->
        s"$Prefix.events.retention-count must be within 1000 and 10000000000",
      (c.events.retentionAge >= 1.hour && c.events.retentionAge <= 365.days) ->
        s"$Prefix.events.retention-age must be within 1h and 365d",
      (c.events.statusFinalDepth >= 1 && c.events.statusFinalDepth <= 10000) ->
        s"$Prefix.events.status-final-depth must be within 1 and 10000",
      (c.events.subscriptionBuffer >= 16 && c.events.subscriptionBuffer <= 1000000) ->
        s"$Prefix.events.subscription-buffer must be within 16 and 1000000"
    )
    checks.collectFirst { case (false, message) => message }.toLeft(())

  /** Why a node on `networkType` with mining protocol `protocol` must not run stratum, if it must not: Ethereum Classic
    * proof of work only (FR-013, constitution I). The message names stratum and the key that turned it on.
    */
  def chainRefusal(networkType: NetworkType, protocol: Protocol): Option[String] =
    if networkType != NetworkType.ETC then
      Some(
        s"$Prefix.enabled = true: stratum mining is for Ethereum Classic proof-of-work chains only, and this chain is " +
          s"$networkType. Set $Prefix.enabled = false"
      )
    else if protocol != Protocol.PoW then
      Some(s"$Prefix.enabled = true: stratum mining needs mining protocol pow, and this node runs $protocol")
    else None

  /** FR-068: managed miners are Ethereum Classic proof of work's, as stratum is: a list on another chain refuses the
    * start, whether or not stratum is enabled.
    */
  def managedMinersRefusal(networkType: NetworkType, miners: Seq[ManagedMiner]): Option[String] =
    Option.when(networkType != NetworkType.ETC && miners.nonEmpty)(
      s"$Prefix.${ManagedMiner.Key}: managed miners are for Ethereum Classic proof-of-work chains only, and this chain " +
        s"is $networkType. Set $Prefix.${ManagedMiner.Key} = []"
    )

  /** `contracts/pool-rpc.md`, FR-013: the `pool` namespace is ETC proof-of-work's; on another chain, enabled on any
    * transport, it refuses the start, naming the transports.
    */
  def poolApiRefusal(networkType: NetworkType, transports: Seq[(String, Seq[String])]): Option[String] =
    val with_ = transports.collect { case (name, apis) if apis.contains("pool") => name }
    Option.when(networkType != NetworkType.ETC && with_.nonEmpty)(
      s"the pool JSON-RPC namespace is for Ethereum Classic proof-of-work chains only, and this chain is $networkType: " +
        s"remove pool from the apis of ${with_.mkString(", ")}"
    )

  private def listenersOf(block: Config): Either[String, Seq[StratumListener]] =
    if !block.hasPath("listeners") then Right(Defaults.listeners)
    else
      guard(s"$Prefix.listeners")(block.getConfigList("listeners").asScala.toList).flatMap { list =>
        list.zipWithIndex.foldLeft[Either[String, Vector[StratumListener]]](Right(Vector.empty)) {
          case (acc, (entry, index)) =>
            acc.flatMap(done => listener(entry, index).map(done :+ _))
        }
      }

  private def listener(entry: Config, index: Int): Either[String, StratumListener] =
    val path = s"$Prefix.listeners.$index"
    for
      interface <- guard(s"$path.interface")(entry.getString("interface").trim)
      _ <- Either.cond(interface.nonEmpty, (), s"$path.interface must not be empty")
      port <- guard(s"$path.port")(entry.getInt("port"))
      // a miner is configured with the port, so an ephemeral one (0) cannot be found
      _ <- Either.cond(port >= 1 && port <= 65535, (), s"$path.port must be within 1 and 65535")
      names <- guard(s"$path.dialects")(
        if entry.hasPath("dialects") then entry.getStringList("dialects").asScala.toList else List("ethproxy")
      )
      dialects <- names.foldLeft[Either[String, Set[Dialect]]](Right(Set.empty)) { (acc, name) =>
        acc.flatMap(done =>
          Dialect.parse(name).map(done + _).toRight(s"$path.dialects: '$name' is not a dialect (ethproxy or es1)")
        )
      }
      _ <- Either.cond(dialects.nonEmpty, (), s"$path.dialects must name at least one dialect")
      tls <- guard(s"$path.tls.enabled")(entry.hasPath("tls.enabled") && entry.getBoolean("tls.enabled"))
      floor <- guard(s"$path.min-share-difficulty")(
        Option.when(entry.hasPath("min-share-difficulty") && !entry.getIsNull("min-share-difficulty"))(
          big(entry, "min-share-difficulty")
        )
      )
      backlog <- guard(s"$path.backlog")(
        if entry.hasPath("backlog") then entry.getInt("backlog") else StratumListener.DefaultBacklog
      )
      _ <- Either.cond(backlog >= 1 && backlog <= 65535, (), s"$path.backlog must be within 1 and 65535")
    yield StratumListener(index, interface, port, dialects, tls, floor, backlog)

  // `abuse.*` beyond S3's two keys; `malformed-limit` is S3's, the per-IP count uses it too
  private def abuseOf(block: Config, malformedLimit: Int): Either[String, AbuseSettings] =
    val d = AbuseSettings()
    for
      ratio <- read(block, "abuse.invalid-ratio", d.invalidRatio)(_.getDouble(_))
      staleRatio <- read(block, "abuse.stale-ratio", d.staleRatio)(_.getDouble(_))
      perSecond <- read(block, "abuse.max-requests-per-second", d.maxRequestsPerSecond)(_.getInt(_))
      checkAfter <- read(block, "abuse.check-after-shares", d.checkAfterShares)(_.getInt(_))
      busy <- read(block, "abuse.busy-limit", d.busyLimit)(_.getInt(_))
      authorize <- read(block, "abuse.authorize-failure-limit", d.authorizeFailureLimit)(_.getInt(_))
      refusals <- read(block, "abuse.connection-refusal-limit", d.connectionRefusalLimit)(_.getInt(_))
      perIp <- read(block, "abuse.max-coinbases-per-ip", d.maxCoinbasesPerIp)(_.getInt(_))
      window <- read(block, "abuse.window", d.window)(duration)
      ban <- read(block, "abuse.ban-duration", d.banDuration)(duration)
      factor <- read(block, "abuse.throttle.difficulty-factor", d.throttleDifficultyFactor)(_.getInt(_))
      perMinute <- read(block, "abuse.throttle.submits-per-minute", d.throttleSubmitsPerMinute)(_.getInt(_))
      tracked <- read(block, "abuse.max-tracked", d.maxTracked)(_.getInt(_))
      entries <- read(block, "abuse.whitelist", List.empty[String])((c, k) => c.getStringList(k).asScala.toList)
      whitelist <- entries.foldLeft[Either[String, Vector[Cidr]]](Right(Vector.empty)) { (acc, entry) =>
        acc.flatMap(done => Cidr.parse(entry).map(done :+ _).left.map(why => s"$Prefix.abuse.whitelist: $why"))
      }
    yield AbuseSettings(
      invalidRatio = ratio,
      staleRatio = staleRatio,
      checkAfterShares = checkAfter,
      malformedLimit = malformedLimit,
      busyLimit = busy,
      authorizeFailureLimit = authorize,
      connectionRefusalLimit = refusals,
      maxCoinbasesPerIp = perIp,
      window = window,
      banDuration = ban,
      throttleDifficultyFactor = factor,
      throttleSubmitsPerMinute = perMinute,
      maxRequestsPerSecond = perSecond,
      whitelist = whitelist,
      maxTracked = tracked
    )

  private def read[A](block: Config, key: String, default: A)(get: (Config, String) => A): Either[String, A] =
    if !block.hasPath(key) || block.getIsNull(key) then Right(default)
    else guard(s"$Prefix.$key")(get(block, key))

  private def duration(c: Config, key: String): FiniteDuration = c.getDuration(key).toMillis.millis

  // an integer of any size, written as a number or a string: difficulty.max is above Int and may be above Long
  private def big(c: Config, key: String): BigInt =
    Try(BigInt(c.getString(key).trim)).getOrElse(throw new ConfigException.BadValue(key, "not an integer"))

  private def guard[A](path: String)(body: => A): Either[String, A] =
    try Right(body)
    catch case e: ConfigException => Left(s"$path: ${e.getMessage}")
