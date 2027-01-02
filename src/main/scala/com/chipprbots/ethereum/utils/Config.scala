package com.chipprbots.ethereum.utils

import java.io.File

import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory

import com.chipprbots.ethereum.chainspec.ChainRegistry
import com.chipprbots.ethereum.chainspec.ChainSpecLoadException
import com.chipprbots.ethereum.chainspec.ConsensusType
import com.chipprbots.ethereum.db.storage.pruning.ArchivePruning
import com.chipprbots.ethereum.db.storage.pruning.BasicPruning
import com.chipprbots.ethereum.db.storage.pruning.PruningMode
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.utils.VmConfig.VmMode

import ConfigUtils.*

/** The node's configuration as a singleton: `InstanceConfig` over `ConfigFactory.load().getConfig("fukuii")`. */
object Config extends InstanceConfig(ConfigFactory.load().getConfig("fukuii")):

  case class SyncConfig(
      doSnapSync: Boolean,
      peersScanInterval: FiniteDuration,
      blacklistDuration: FiniteDuration,
      syncRetryInterval: FiniteDuration,
      peerResponseTimeout: FiniteDuration,
      printStatusInterval: FiniteDuration,
      blockHeadersPerRequest: Int,
      blockBodiesPerRequest: Int,
      receiptsPerRequest: Int,
      peersToFetchFrom: Int,
      blocksBatchSize: Int,
      maxFetcherQueueSize: Int,
      // Import backpressure threshold (readyBlocks queue). Decoupled from maxFetcherQueueSize
      // so the two signals (header pre-fetch depth vs. importer falling behind) tune independently.
      maxReadyBlocksQueueSize: Int = 512,
      // - `maxDeepBranchBytes`: a heavier proof-of-work branch longer than `maxReadyBlocksQueueSize`, whose headers were
      //   validated, is fetched whole up to this many bytes of blocks, this node's own above the fork counted with it
      //   (T362). 0: no such branch is fetched.
      maxDeepBranchBytes: Long = SyncConfig.DefaultMaxDeepBranchBytes,
      // Concurrent slice-fetcher workers for body fan-out. 1 = single-peer path (no fan-out).
      bodiesFetchConcurrency: Int = 1,
      checkForNewBlockInterval: FiniteDuration,
      branchResolutionRequestSize: Int,
      maxQueuedBlockNumberAhead: Int,
      maxQueuedBlockNumberBehind: Int,
      maxNewBlockHashAge: Int,
      maxNewHashes: Int,
      redownloadMissingStateNodes: Boolean,
      maxRetryDelay: FiniteDuration,
      maxBodyFetchRetries: Int,
      useBootstrapCheckpoints: Boolean,
      bootstrapCheckpoints: Seq[(BigInt, String)], // (blockNumber, blockHash)
      // Post-merge SNAP behavior. When the chain has TerminalTotalDifficulty configured
      // (Sepolia, mainnet) the EL must wait for the consensus layer to push a head via
      // engine_forkchoiceUpdated before SNAP can pick a sane pivot — TD is frozen at
      // TTD on these chains so peer-best-by-TD is unreliable. If `engineApiRequired` is
      // true (default for chains with TTD), SNAP waits indefinitely for the CL hint.
      // If false, SNAP falls back to peer-best-by-block-number after `clWaitTimeout`.
      // ETC mainnet (TTD = None) is unaffected: the listener is never registered,
      // `clPivotHint` is never set, and the existing TD-based path runs unchanged.
      // Closes #1207.
      engineApiRequired: Boolean,
      clWaitTimeout: FiniteDuration,
      // Checkpoint sync: bootstrap a fresh datadir by importing a pre-built `.checkpoint`
      // archive instead of running SNAP. The file is read once at startup when best-block == 0 and
      // SNAP isn't already done; on success, RegularSync resumes from `checkpoint.number + 1`.
      // All three fields default to None (disabled). Optional `.gz` decompression is automatic.
      //
      // - `checkpointSyncFile`: local path. Wins over URL when both are set.
      // - `checkpointSyncUrl`: remote URL fetched into `${datadir}/checkpoint.bin` (resumable).
      // - `checkpointSyncDownloadDir`: where to place the downloaded archive. Defaults to datadir.
      checkpointSyncFile: Option[java.nio.file.Path],
      checkpointSyncUrl: Option[String],
      // - `checkpointSyncExpectedHash`: the hash the archive's checkpoint block must have (spec 018 E.1 "Trust"). It
      //   wins over the chain config's pinned `checkpoint-expected-block-hash`; with neither, every archive is refused.
      checkpointSyncExpectedHash: Option[ByteString] = None,
      // - `checkpointSyncRetryRefused`: retry an archive this node refused before (spec 018 E.1, "no retry"). Off by
      //   default: a refused archive is recorded by its id and not run again on a restart.
      checkpointSyncRetryRefused: Boolean = false,
      blockFetcherTickInterval: FiniteDuration = 500.millis,
      // - `backfillStallTimeout`: how long the backfill's cursors may stand still before a gap at or below the SNAP
      //   pivot is no longer left to it, and a heavier proof-of-work branch over the gap is told to the escalation's
      //   feed as one over a gap above the pivot is (B-410; `BranchResolution.acrossAGap`). Key
      //   `sync.backfill-stall-timeout` (sync.conf; this default applies when the key is absent): 30 minutes,
      //   twenty times the longest wait of one backfill request (peer-response-timeout, 90 s), so a peer drought or a
      //   restart of the download is not taken for a stall; the watch then still needs the branch to grow past its
      //   threshold.
      backfillStallTimeout: FiniteDuration = 30.minutes,
      // - `chainDownloadHeaderWindow`: how many header ranges (of `blockHeadersPerRequest` each) the SNAP chain
      //   downloader keeps outstanding at once, each asked of another peer, within its request budget (B-522). Key
      //   `sync.chain-download-header-window`; 1 is one range at a time.
      chainDownloadHeaderWindow: Int = 8,
      // - `chainDownloadHeaderHedgeDelay`: how long the range right above the downloader's cursor may go unanswered
      //   before it is asked of one more peer. The dispatch tick during SNAP state sync, at which the single range was
      //   re-sent before B-522. No key.
      chainDownloadHeaderHedgeDelay: FiniteDuration = 2.seconds
  )

  object SyncConfig:

    /** 128 MiB, as `sync.max-deep-branch-bytes` ships. */
    val DefaultMaxDeepBranchBytes: Long = 134217728L

    def apply(etcClientConfig: TypesafeConfig): SyncConfig =
      val syncConfig = etcClientConfig.getConfig("sync")
      SyncConfig(
        doSnapSync = syncConfig.getBoolean("do-snap-sync"),
        peersScanInterval = syncConfig.getDuration("peers-scan-interval").toMillis.millis,
        blacklistDuration = syncConfig.getDuration("blacklist-duration").toMillis.millis,
        syncRetryInterval = syncConfig.getDuration("sync-retry-interval").toMillis.millis,
        peerResponseTimeout = syncConfig.getDuration("peer-response-timeout").toMillis.millis,
        printStatusInterval = syncConfig.getDuration("print-status-interval").toMillis.millis,
        blockHeadersPerRequest = syncConfig.getInt("block-headers-per-request"),
        blockBodiesPerRequest = syncConfig.getInt("block-bodies-per-request"),
        receiptsPerRequest = syncConfig.getInt("receipts-per-request"),
        peersToFetchFrom = syncConfig.getInt("peers-to-fetch-from"),
        blocksBatchSize = syncConfig.getInt("blocks-batch-size"),
        maxFetcherQueueSize = syncConfig.getInt("max-fetcher-queue-size"),
        maxReadyBlocksQueueSize =
          if syncConfig.hasPath("max-ready-blocks-queue-size") then syncConfig.getInt("max-ready-blocks-queue-size")
          else 512,
        maxDeepBranchBytes =
          if syncConfig.hasPath("max-deep-branch-bytes") then syncConfig.getLong("max-deep-branch-bytes")
          else DefaultMaxDeepBranchBytes,
        bodiesFetchConcurrency =
          if syncConfig.hasPath("bodies-fetch-concurrency") then syncConfig.getInt("bodies-fetch-concurrency")
          else 1,
        checkForNewBlockInterval = syncConfig.getDuration("check-for-new-block-interval").toMillis.millis,
        branchResolutionRequestSize = syncConfig.getInt("branch-resolution-request-size"),
        maxQueuedBlockNumberBehind = syncConfig.getInt("max-queued-block-number-behind"),
        maxQueuedBlockNumberAhead = syncConfig.getInt("max-queued-block-number-ahead"),
        maxNewBlockHashAge = syncConfig.getInt("max-new-block-hash-age"),
        maxNewHashes = syncConfig.getInt("max-new-hashes"),
        redownloadMissingStateNodes = syncConfig.getBoolean("redownload-missing-state-nodes"),
        maxRetryDelay =
          if syncConfig.hasPath("max-retry-delay") then syncConfig.getDuration("max-retry-delay").toMillis.millis
          else 30.seconds,
        maxBodyFetchRetries =
          if syncConfig.hasPath("max-body-fetch-retries") then syncConfig.getInt("max-body-fetch-retries")
          else 10,
        useBootstrapCheckpoints =
          if syncConfig.hasPath("use-bootstrap-checkpoints") then syncConfig.getBoolean("use-bootstrap-checkpoints")
          else false,
        engineApiRequired =
          if syncConfig.hasPath("engine-api-required") then syncConfig.getBoolean("engine-api-required")
          else true,
        clWaitTimeout =
          if syncConfig.hasPath("cl-wait-timeout") then syncConfig.getDuration("cl-wait-timeout").toMillis.millis
          else 5.minutes,
        bootstrapCheckpoints = if syncConfig.hasPath("bootstrap-checkpoints") then
          import scala.jdk.CollectionConverters.*
          syncConfig.getStringList("bootstrap-checkpoints").asScala.toSeq.flatMap { entry =>
            // Format: "blockNumber:0xblockHash"
            entry.split(":") match
              case Array(num, hash) =>
                try
                  val blockNum = BigInt(num.trim)
                  val blockHash = hash.trim
                  Some((blockNum, blockHash))
                catch case _: NumberFormatException => None
              case _ => None
          }
        else Seq.empty,
        checkpointSyncFile = if syncConfig.hasPath("checkpoint-sync-file") then
          val raw = syncConfig.getString("checkpoint-sync-file").trim
          if raw.isEmpty then None else Some(java.nio.file.Paths.get(raw))
        else None,
        checkpointSyncUrl = if syncConfig.hasPath("checkpoint-sync-url") then
          val raw = syncConfig.getString("checkpoint-sync-url").trim
          if raw.isEmpty then None else Some(raw)
        else None,
        checkpointSyncExpectedHash = Option
          .when(syncConfig.hasPath("checkpoint-sync-expected-hash"))(
            syncConfig.getString("checkpoint-sync-expected-hash").trim
          )
          .filter(_.nonEmpty)
          .map(BlockchainConfig.parseBlockHash("checkpoint-sync-expected-hash", _)),
        checkpointSyncRetryRefused =
          syncConfig.hasPath("checkpoint-sync-retry-refused") && syncConfig.getBoolean("checkpoint-sync-retry-refused"),
        backfillStallTimeout =
          if syncConfig.hasPath("backfill-stall-timeout") then
            syncConfig.getDuration("backfill-stall-timeout").toMillis.millis
          else 30.minutes,
        chainDownloadHeaderWindow =
          if syncConfig.hasPath("chain-download-header-window") then
            syncConfig.getInt("chain-download-header-window").max(1)
          else 8
      )

  // SyncConfig remains here as it's a case class used as a type throughout the codebase.
  // Db, Network, and cache configs are inherited from InstanceConfig.

case class AsyncConfig(askTimeout: Timeout)
object AsyncConfig:
  def apply(fukuiiConfig: TypesafeConfig): AsyncConfig =
    AsyncConfig(fukuiiConfig.getConfig("async").getDuration("ask-timeout").toMillis.millis)

//user keystore
trait KeyStoreConfig:
  val keyStoreDir: String
  val minimalPassphraseLength: Int
  val allowNoPassphrase: Boolean

object KeyStoreConfig:
  def apply(etcClientConfig: TypesafeConfig): KeyStoreConfig =
    val keyStoreConfig = etcClientConfig.getConfig("keyStore")

    new KeyStoreConfig:
      val keyStoreDir: String = keyStoreConfig.getString("keystore-dir")
      val minimalPassphraseLength: Int = keyStoreConfig.getInt("minimal-passphrase-length")
      val allowNoPassphrase: Boolean = keyStoreConfig.getBoolean("allow-no-passphrase")

  def customKeyStoreConfig(path: String): KeyStoreConfig =
    new KeyStoreConfig:
      val keyStoreDir: String = path
      val minimalPassphraseLength: Int = 7
      val allowNoPassphrase: Boolean = true

/** GraphQL endpoint config — EIP-1767 `/graphql` mounted on the JSON-RPC HTTP port. */
trait GraphQLConfig:
  val enabled: Boolean
  val maxQueryDepth: Int
  val executionTimeout: FiniteDuration

object GraphQLConfig:
  def apply(etcClientConfig: TypesafeConfig): GraphQLConfig =
    val path = "network.rpc.graphql"
    // Default to enabled when the block is absent so users pick up the feature transparently.
    val cfg =
      if etcClientConfig.hasPath(path) then etcClientConfig.getConfig(path)
      else ConfigFactory.empty()

    new GraphQLConfig:
      val enabled: Boolean =
        if cfg.hasPath("enabled") then cfg.getBoolean("enabled") else true
      val maxQueryDepth: Int =
        if cfg.hasPath("max-query-depth") then cfg.getInt("max-query-depth") else 20
      val executionTimeout: FiniteDuration =
        if cfg.hasPath("execution-timeout") then cfg.getDuration("execution-timeout").toMillis.millis
        else 30.seconds

trait FilterConfig:
  val filterTimeout: FiniteDuration
  val filterManagerQueryTimeout: FiniteDuration
  val maxBlockRange: Long = 0
  val maxLogs: Int = 0
  val maxConcurrentLogScans: Int = 4
  val logScanMemory: Long = Runtime.getRuntime.maxMemory / 8

object FilterConfig:
  def apply(etcClientConfig: TypesafeConfig): FilterConfig =
    val filterConfig = etcClientConfig.getConfig("filter")

    new FilterConfig:
      val filterTimeout: FiniteDuration = filterConfig.getDuration("filter-timeout").toMillis.millis
      val filterManagerQueryTimeout: FiniteDuration =
        filterConfig.getDuration("filter-manager-query-timeout").toMillis.millis
      // absent where an operator's own base configuration replaces the packaged one: the trait's defaults then
      override val maxBlockRange: Long = optional("max-block-range", 0)
      override val maxLogs: Int = optional("max-logs", 0L).toInt
      override val maxConcurrentLogScans: Int = optional("max-concurrent-log-scans", 4L).toInt
      override val logScanMemory: Long =
        if !filterConfig.hasPath("log-scan-memory") || filterConfig.getString("log-scan-memory") == "auto" then
          Runtime.getRuntime.maxMemory / 8
        else filterConfig.getBytes("log-scan-memory").longValue
      private def optional(key: String, default: Long): Long =
        if filterConfig.hasPath(key) then filterConfig.getLong(key) else default

trait TxPoolConfig:
  val txPoolSize: Int
  val pendingTxManagerQueryTimeout: FiniteDuration
  val transactionTimeout: FiniteDuration
  val getTransactionFromPoolTimeout: FiniteDuration

  /** Upper bound on the bytes of EIP-4844 network-form sidecars (blobs, commitments, proofs) the pool keeps for the
    * blob transactions it holds. A sidecar past it goes in only in the place of blob transactions that rank lower,
    * which leave, sidecar and transaction together (`BlobEviction`). go-ethereum's blobpool works to a byte budget the
    * same way (`--blobpool.datacap`). Concrete here so pool configs that predate it keep the default.
    */
  val blobSidecarBudgetBytes: Long = TxPoolConfig.DefaultBlobSidecarBudgetBytes

  /** How long a blob transaction from a peer stays in the pool unmined (`blob-transaction-timeout`, B-1281); every
    * other type, [[transactionTimeout]].
    */
  val blobTransactionTimeout: FiniteDuration = TxPoolConfig.DefaultBlobTransactionTimeout

  /** Whether the pooled blob transactions are written to `<datadir>/blobpool`, to be pooled again after a restart
    * (`persist-blobs`, B-1281).
    */
  val persistBlobs: Boolean = true

  /** The most blob transactions the pool holds of one sender (`max-blob-txs-per-sender`, B-1281). At least 1. */
  val maxBlobTxsPerSender: Int = TxPoolConfig.DefaultMaxBlobTxsPerSender

  /** Upper bound on the bytes of the sidecars kept for blob transactions included in a block that is not final yet
    * (`included-blobs-budget`, B-1281), on top of [[blobSidecarBudgetBytes]]. The oldest go past it.
    */
  val includedBlobsBudgetBytes: Long = TxPoolConfig.DefaultIncludedBlobsBudgetBytes

  /** Of how many blob transactions in a hundred from eth/72 peers all the blobs are fetched, and not only the cells the
    * consensus client keeps (`blob-full-fetch-percent`, EIP-8070's provider role, B-1281).
    */
  val blobFullFetchPercent: Int = TxPoolConfig.DefaultBlobFullFetchPercent

  /** How many blob transactions from peers have their KZG proofs verified at once, each on a thread of its own beside
    * the pool (`blob-verify-threads`, B-1281). At least 1.
    */
  val blobVerifyThreads: Int = TxPoolConfig.DefaultBlobVerifyThreads

  /** Whether the pool takes an EIP-8141 frame transaction that carries blobs (type 0x06 with blob versioned hashes)
    * submitted to this node in its EIP-7594 network form (`local-blob-frame-transactions`, B-901). It is checked as a
    * blob transaction is, KZG cell proofs included, and can go into the node's own payloads; it is never announced or
    * served to a peer, and a peer's is refused whatever this says. Used only where type 0x06 is active (Bogotá on an
    * ETH chain).
    */
  val localBlobFrames: Boolean = false

  /** Most transaction hashes whose per-peer "known" sets are tracked, and how long an entry lives untouched. */
  val knownTxMaxEntries: Int = TxPoolConfig.DefaultKnownTxMaxEntries
  val knownTxTtl: FiniteDuration = TxPoolConfig.DefaultKnownTxTtl

  /** Most outstanding announced-hash requests tracked, and how long to wait for the reply before forgetting one. */
  val announcementMaxEntries: Int = TxPoolConfig.DefaultAnnouncementMaxEntries
  val announcementTimeout: FiniteDuration = TxPoolConfig.DefaultAnnouncementTimeout

  /** How long one peer has to answer a GetPooledTransactions before the hashes are asked of another peer that announced
    * them (go-ethereum's `txFetchTimeout`).
    */
  val announcementFetchTimeout: FiniteDuration = TxPoolConfig.DefaultAnnouncementFetchTimeout

  /** Percentage by which a replacement must raise a pooled transaction's fee cap and tip cap (go-ethereum
    * `--txpool.pricebump`, default 10; values below 1 are raised to the default, as go-ethereum's `sanitize` does).
    */
  val priceBump: Int = TxPoolConfig.DefaultPriceBump

  /** The same for a blob transaction replacing a pooled blob transaction (go-ethereum `--blobpool.pricebump`, default
    * 100: twice the fee caps; values below 1 are raised to the default).
    */
  val blobPriceBump: Int = TxPoolConfig.DefaultBlobPriceBump

  /** The evaluation of a peer's EIP-8141 frame transactions off the pool actor, and the per-peer debt that bounds it
    * (`frame-evaluation`, B-871): [[com.chipprbots.ethereum.transactions.FrameEvaluationConfig]]. Read only where type
    * 0x06 is active, which no shipped chain config has.
    */
  val frameEvaluation: com.chipprbots.ethereum.transactions.FrameEvaluationConfig =
    com.chipprbots.ethereum.transactions.FrameEvaluationConfig.Default

  /** EIP-8151's pending limit per recovered address (`frame-signers`, spec 033 T007 P7):
    * [[com.chipprbots.ethereum.transactions.FrameSignerConfig]]. Read only where type 0x06 is active, which no shipped
    * chain config has.
    */
  val frameSigners: com.chipprbots.ethereum.transactions.FrameSignerConfig =
    com.chipprbots.ethereum.transactions.FrameSignerConfig.Default

  /** EIP-8141 "Replacement and Eviction" (`frame-unpaid-builds`, B-878): a pooled frame transaction that fails to
    * approve payment in this many consecutive payload builds, on as many distinct parents, is evicted; the same number
    * of applied head revalidations in a row that cannot decide one evicts it too. At least
    * [[TxPoolConfig.MinFrameUnpaidBuilds]]. Used only where type 0x06 is active, which no shipped chain config has.
    */
  val frameUnpaidBuilds: Int = TxPoolConfig.DefaultFrameUnpaidBuilds

  /** What the pool does about a peer that sends it transactions it refuses (`flood-control`, B-873):
    * [[com.chipprbots.ethereum.transactions.TxFloodConfig]]. Applies to every transaction type, on every chain.
    */
  val floodControl: com.chipprbots.ethereum.transactions.TxFloodConfig =
    com.chipprbots.ethereum.transactions.TxFloodConfig.Default

object TxPoolConfig:

  /** go-ethereum legacypool DefaultConfig.PriceBump. */
  val DefaultPriceBump: Int = 10

  /** go-ethereum blobpool DefaultConfig.PriceBump. */
  val DefaultBlobPriceBump: Int = 100

  /** 256 MiB: ~2,000 single-blob or ~330 six-blob transactions in network form. */
  val DefaultBlobSidecarBudgetBytes: Long = 256L * 1024 * 1024

  /** FUKUII POLICY (B-1281). */
  val DefaultBlobTransactionTimeout: FiniteDuration = 3.hours

  /** FUKUII POLICY (B-1281). */
  val DefaultMaxBlobTxsPerSender: Int = 16

  val DefaultIncludedBlobsBudgetBytes: Long = 128L * 1024 * 1024

  /** Every blob transaction whole. The least is what EIP-8070 has every node fetch whole: with fewer, the network may
    * be without the blobs.
    */
  val DefaultBlobFullFetchPercent: Int = 100
  val LeastBlobFullFetchPercent: Int = 15

  val DefaultBlobVerifyThreads: Int = 2

  val DefaultKnownTxMaxEntries: Int = 131072
  val DefaultKnownTxTtl: FiniteDuration = 10.minutes
  val DefaultAnnouncementMaxEntries: Int = 32768
  val DefaultAnnouncementTimeout: FiniteDuration = 2.minutes
  val DefaultAnnouncementFetchTimeout: FiniteDuration = 5.seconds

  /** FUKUII POLICY (B-878): three builds. go-ethereum has no bound. */
  val DefaultFrameUnpaidBuilds: Int = 3

  /** EIP-8141 @ 2a8d5a46 "Replacement and Eviction": "the bound SHOULD permit more than one attempt before eviction".
    */
  val MinFrameUnpaidBuilds: Int = 2

  /** `txPool.frame-unpaid-builds`, the default where it is absent; below [[MinFrameUnpaidBuilds]] the node refuses to
    * start.
    */
  def frameUnpaidBuildsFrom(txPoolConfig: com.typesafe.config.Config): Int =
    val configured =
      if txPoolConfig.hasPath("frame-unpaid-builds") then txPoolConfig.getInt("frame-unpaid-builds")
      else DefaultFrameUnpaidBuilds
    require(
      configured >= MinFrameUnpaidBuilds,
      s"txPool.frame-unpaid-builds ($configured) must be at least $MinFrameUnpaidBuilds: EIP-8141 \"the bound SHOULD " +
        "permit more than one attempt before eviction\""
    )
    configured

  def apply(etcClientConfig: com.typesafe.config.Config): TxPoolConfig =
    val txPoolConfig = etcClientConfig.getConfig("txPool")

    new TxPoolConfig:
      override val priceBump: Int =
        if txPoolConfig.hasPath("price-bump") then
          val configured = txPoolConfig.getInt("price-bump")
          if configured < 1 then TxPoolConfig.DefaultPriceBump else configured
        else TxPoolConfig.DefaultPriceBump
      override val blobPriceBump: Int =
        if txPoolConfig.hasPath("blob-price-bump") then
          val configured = txPoolConfig.getInt("blob-price-bump")
          if configured < 1 then TxPoolConfig.DefaultBlobPriceBump else configured
        else TxPoolConfig.DefaultBlobPriceBump
      override val frameEvaluation: com.chipprbots.ethereum.transactions.FrameEvaluationConfig =
        com.chipprbots.ethereum.transactions.FrameEvaluationConfig(txPoolConfig)
      override val frameSigners: com.chipprbots.ethereum.transactions.FrameSignerConfig =
        com.chipprbots.ethereum.transactions.FrameSignerConfig(txPoolConfig)
      override val floodControl: com.chipprbots.ethereum.transactions.TxFloodConfig =
        com.chipprbots.ethereum.transactions.TxFloodConfig(txPoolConfig)
      override val frameUnpaidBuilds: Int = TxPoolConfig.frameUnpaidBuildsFrom(txPoolConfig)
      override val blobSidecarBudgetBytes: Long =
        if txPoolConfig.hasPath("blob-sidecar-budget") then txPoolConfig.getBytes("blob-sidecar-budget").longValue
        else TxPoolConfig.DefaultBlobSidecarBudgetBytes
      override val blobTransactionTimeout: FiniteDuration =
        if txPoolConfig.hasPath("blob-transaction-timeout") then
          txPoolConfig.getDuration("blob-transaction-timeout").toMillis.millis
        else TxPoolConfig.DefaultBlobTransactionTimeout
      override val persistBlobs: Boolean =
        !txPoolConfig.hasPath("persist-blobs") || txPoolConfig.getBoolean("persist-blobs")
      override val maxBlobTxsPerSender: Int =
        if txPoolConfig.hasPath("max-blob-txs-per-sender") then txPoolConfig.getInt("max-blob-txs-per-sender").max(1)
        else TxPoolConfig.DefaultMaxBlobTxsPerSender
      override val includedBlobsBudgetBytes: Long =
        if txPoolConfig.hasPath("included-blobs-budget") then txPoolConfig.getBytes("included-blobs-budget").longValue
        else TxPoolConfig.DefaultIncludedBlobsBudgetBytes
      override val blobFullFetchPercent: Int =
        if txPoolConfig.hasPath("blob-full-fetch-percent") then
          txPoolConfig
            .getInt("blob-full-fetch-percent")
            .max(TxPoolConfig.LeastBlobFullFetchPercent)
            .min(TxPoolConfig.DefaultBlobFullFetchPercent)
        else TxPoolConfig.DefaultBlobFullFetchPercent
      override val blobVerifyThreads: Int =
        if txPoolConfig.hasPath("blob-verify-threads") then txPoolConfig.getInt("blob-verify-threads").max(1)
        else TxPoolConfig.DefaultBlobVerifyThreads
      override val localBlobFrames: Boolean =
        txPoolConfig.hasPath("local-blob-frame-transactions") &&
          txPoolConfig.getBoolean("local-blob-frame-transactions")
      override val knownTxMaxEntries: Int =
        if txPoolConfig.hasPath("known-tx-max-entries") then txPoolConfig.getInt("known-tx-max-entries")
        else TxPoolConfig.DefaultKnownTxMaxEntries
      override val knownTxTtl: FiniteDuration =
        if txPoolConfig.hasPath("known-tx-ttl") then txPoolConfig.getDuration("known-tx-ttl").toMillis.millis
        else TxPoolConfig.DefaultKnownTxTtl
      override val announcementMaxEntries: Int =
        if txPoolConfig.hasPath("announcement-max-entries") then txPoolConfig.getInt("announcement-max-entries")
        else TxPoolConfig.DefaultAnnouncementMaxEntries
      override val announcementTimeout: FiniteDuration =
        if txPoolConfig.hasPath("announcement-timeout") then
          txPoolConfig.getDuration("announcement-timeout").toMillis.millis
        else TxPoolConfig.DefaultAnnouncementTimeout
      override val announcementFetchTimeout: FiniteDuration =
        if txPoolConfig.hasPath("announcement-fetch-timeout") then
          txPoolConfig.getDuration("announcement-fetch-timeout").toMillis.millis
        else TxPoolConfig.DefaultAnnouncementFetchTimeout
      val txPoolSize: Int = txPoolConfig.getInt("tx-pool-size")
      val pendingTxManagerQueryTimeout: FiniteDuration =
        txPoolConfig.getDuration("pending-tx-manager-query-timeout").toMillis.millis
      val transactionTimeout: FiniteDuration = txPoolConfig.getDuration("transaction-timeout").toMillis.millis
      val getTransactionFromPoolTimeout: FiniteDuration =
        txPoolConfig.getDuration("get-transaction-from-pool-timeout").toMillis.millis

trait DaoForkConfig:

  val forkBlockNumber: BigInt
  val forkBlockHash: ByteString
  val blockExtraData: Option[ByteString]
  val range: Int
  val refundContract: Option[Address]
  val drainList: Seq[Address]
  val includeOnForkIdList: Boolean

  private lazy val extratadaBlockRange = forkBlockNumber until (forkBlockNumber + range)

  def isDaoForkBlock(blockNumber: BigInt): Boolean = forkBlockNumber == blockNumber

  def requiresExtraData(blockNumber: BigInt): Boolean =
    blockExtraData.isDefined && (extratadaBlockRange contains blockNumber)

  def getExtraData(blockNumber: BigInt): Option[ByteString] =
    if requiresExtraData(blockNumber) then blockExtraData
    else None

object DaoForkConfig:
  def apply(daoConfig: TypesafeConfig): DaoForkConfig =

    val theForkBlockNumber = BigInt(daoConfig.getString("fork-block-number"))

    val theForkBlockHash = ByteString(Hex.decode(daoConfig.getString("fork-block-hash")))

    new DaoForkConfig:
      override val forkBlockNumber: BigInt = theForkBlockNumber
      override val forkBlockHash: ByteString = theForkBlockHash
      override val blockExtraData: Option[ByteString] =
        Try(daoConfig.getString("block-extra-data")).toOption.map(ByteString(_))
      override val range: Int = Try(daoConfig.getInt("block-extra-data-range")).toOption.getOrElse(0)
      override val refundContract: Option[Address] =
        Try(daoConfig.getString("refund-contract-address")).toOption.map(Address(_))
      override val drainList: List[Address] =
        Try(daoConfig.getStringList("drain-list").asScala.toList).toOption.getOrElse(List.empty).map(Address(_))
      override val includeOnForkIdList: Boolean = daoConfig.getBoolean("include-on-fork-id-list")

/** @param customChainsDir
  *   `fukuii.blockchains.custom-chains-dir` as configured, for the message of a network that is not found
  */
/** The chains this node knows and the one it runs.
  *
  * @param consensus
  *   the selected chain's consensus type, from which the profile's `mining.protocol` is derived (spec 024 DC-5,
  *   [[com.chipprbots.ethereum.chainspec.DeploymentDerivation]]); `None` when the legacy loader finds no `consensus`
  *   key
  * @param defaultSnapSync
  *   the selected chain's `sync.do-snap-sync`, the default of the profile's key of the same name
  * @param fromRegistry
  *   loaded through the chain registry, which refuses a profile that contradicts the chain; the legacy loader
  *   (`registry.enabled = false`) only derives
  */
case class BlockchainsConfig(
    network: String,
    blockchains: Map[String, BlockchainConfig],
    customChainsDir: Option[String] = None,
    consensus: Option[ConsensusType] = None,
    defaultSnapSync: Option[Boolean] = None,
    fromRegistry: Boolean = false
):
  // Same exception type as the plain `blockchains(network)` lookup this replaces; only the message is new (FR-023).
  val blockchainConfig: BlockchainConfig = blockchains.getOrElse(
    network,
    throw new NoSuchElementException(
      s"blockchain network '$network' is not configured (known: ${blockchains.keys.toSeq.sorted.mkString(", ")}). " +
        s"A custom network is loaded from <custom-chains-dir>/$network-chain.conf; " + customChainsDirNote +
        " Run 'fukuii chains list' for the chains this node knows."
    )
  )

  /** Where that file would be, and whether it is: the directory resolved, so a relative path is not a guess. */
  private def customChainsDirNote: String = customChainsDir match
    case None => "fukuii.blockchains.custom-chains-dir is not set."
    case Some(dir) =>
      val resolved = new File(dir).getAbsoluteFile
      val state =
        if !resolved.isDirectory then "it does not exist"
        else s"it has no $network-chain.conf"
      s"that directory is $resolved ($state)."
object BlockchainsConfig extends Logger:
  private val networkKey = "network"
  private val customChainsDirKey = "custom-chains-dir"

  def apply(rawConfig: TypesafeConfig): BlockchainsConfig =
    if ChainRegistry.enabled(rawConfig) then fromRegistry(rawConfig)
    else legacy(rawConfig)

  /** Every chain through the registry (spec 024), which validates each entry and refuses with every problem at once.
    * The default since slice 3; `fukuii.blockchains.registry.enabled = false` keeps [[legacy]] for one release.
    */
  private def fromRegistry(rawConfig: TypesafeConfig): BlockchainsConfig =
    ChainRegistry.load(rawConfig) match
      case Left(errors) => throw new ChainSpecLoadException(errors)
      case Right(registry) =>
        registry.warnings.foreach(w => log.warn(w))
        // An unknown network fails on `blockchainConfig`, with the custom-chains-dir note of FR-023 (spec 028).
        registry.toBlockchainsConfig(rawConfig.getString(networkKey))

  /** The consensus of an entry written before spec 024, which has no `consensus` key (beacon, B-794 review): an ETH
    * family chain or one with a terminal total difficulty follows the Engine API, anything else is proof of work. The
    * bundled profiles used to pin `engine-api` for the ETH chains; without this, an old operator `sepolia-chain.conf`
    * on the legacy loader would run the proof-of-work header validator on post-merge headers.
    */
  private def inferredConsensus(network: String, chain: BlockchainConfig): ConsensusType =
    val inferred =
      if chain.networkType == NetworkType.ETH || chain.terminalTotalDifficulty.isDefined then ConsensusType.EngineApi
      else ConsensusType.EthashPow
    log.warn(
      s"Chain '$network' declares no consensus (or one this build does not know); taking '${inferred.key}' from its " +
        "network-type and terminal-total-difficulty. Add consensus to the entry (spec 024)."
    )
    inferred

  private def legacy(rawConfig: TypesafeConfig): BlockchainsConfig =
    // Get the network name first
    val network = rawConfig.getString(networkKey)

    // Load built-in blockchain configs
    val builtInBlockchains = keys(rawConfig)
      .filterNot(ChainRegistry.SettingKeys.contains)
      .map(name => name -> BlockchainConfig.fromRawConfig(rawConfig.getConfig(name)))
      .toMap

    // The operator's directory, then the one fukuii manages (Ephemery's iteration, spec 024 D-4): with the registry
    // switched off, a managed entry must still load, or `fukuii ephemery` is "not configured".
    def dirChains(dirKey: String): Map[String, BlockchainConfig] = if rawConfig.hasPath(dirKey) then
      val customChainsDir = rawConfig.getString(dirKey)
      val chainsDir = new File(customChainsDir)

      if chainsDir.exists() && chainsDir.isDirectory then
        log.info(s"Loading custom chain configurations from: $customChainsDir")
        val chainFiles = chainsDir.listFiles().filter { f =>
          f.isFile && f.getName.endsWith("-chain.conf")
        }

        // A file that fails to load is skipped, so that one broken file does not stop the others (ca4385bb). That
        // tolerance is only for files nobody is reading: a file for the selected network, or one that shadows a built-in
        // name, refuses to start. Skipping those would run a different chain than the operator configured (the built-in
        // conf in place of the override) or fail later with "not configured" and without the reason.
        chainFiles.flatMap { chainFile =>
          val chainName = chainFile.getName.stripSuffix("-chain.conf")
          val result = Try {
            log.info(s"Loading custom chain config: $chainName from ${chainFile.getName}")
            val chainConfig = ConfigFactory.parseFile(chainFile)
            chainName -> BlockchainConfig.fromRawConfig(chainConfig)
          }

          result.failed.foreach { e =>
            if chainName == network || builtInBlockchains.contains(chainName) then
              val role =
                if chainName == network then "the selected network" else s"an override of built-in '$chainName'"
              throw new IllegalArgumentException(
                s"Custom chain config ${chainFile.getAbsolutePath} ($role) failed to load: ${e.getMessage}",
                e
              )
            log.error(s"Failed to load chain config from ${chainFile.getName}, skipping it: ${e.getMessage}", e)
          }

          result.toOption
        }.toMap
      else
        if chainsDir.exists() then log.warn(s"Custom chains directory is not a directory: $customChainsDir")
        else log.warn(s"Custom chains directory does not exist: $customChainsDir")
        Map.empty[String, BlockchainConfig]
    else Map.empty[String, BlockchainConfig]

    val customBlockchains = dirChains(customChainsDirKey) ++ dirChains(ChainRegistry.ManagedChainsDirKey)

    // Merge blockchains, with custom configs taking precedence
    val allBlockchains = builtInBlockchains ++ customBlockchains

    if customBlockchains.nonEmpty then
      log.info(
        s"Loaded ${customBlockchains.size} custom chain configuration(s): ${customBlockchains.keys.mkString(", ")}"
      )

    // What the profile derivation reads (spec 024 DC-5): the selected entry's own keys, from the directory file that
    // supplies it (the managed one wins, as in the merge above), else from the built-in. Unreadable: nothing, and the
    // derivation keeps the old defaults.
    def dirEntry(dirKey: String): Option[TypesafeConfig] =
      Option
        .when(rawConfig.hasPath(dirKey))(new File(rawConfig.getString(dirKey), s"$network${ChainRegistry.FileSuffix}"))
        .filter(_.isFile)
        .flatMap(f => Try(ConfigFactory.parseFile(f)).toOption)
    val entry =
      if customBlockchains.contains(network) then
        dirEntry(ChainRegistry.ManagedChainsDirKey).orElse(dirEntry(customChainsDirKey))
      else Option.when(builtInBlockchains.contains(network))(rawConfig.getConfig(network))
    BlockchainsConfig(
      network,
      allBlockchains,
      Option.when(rawConfig.hasPath(customChainsDirKey))(rawConfig.getString(customChainsDirKey)),
      consensus = entry
        .filter(_.hasPath("consensus"))
        .flatMap(e => ConsensusType.fromKey(e.getString("consensus")))
        .orElse(allBlockchains.get(network).map(inferredConsensus(network, _))),
      defaultSnapSync =
        entry.filter(_.hasPath("sync.do-snap-sync")).flatMap(e => Try(e.getBoolean("sync.do-snap-sync")).toOption)
    )

case class MonetaryPolicyConfig(
    eraDuration: Int,
    rewardReductionRate: Double,
    firstEraBlockReward: BigInt,
    firstEraReducedBlockReward: BigInt,
    firstEraConstantinopleReducedBlockReward: BigInt = 0
):
  require(
    rewardReductionRate >= 0.0 && rewardReductionRate <= 1.0,
    "reward-reduction-rate should be a value in range [0.0, 1.0]"
  )

object MonetaryPolicyConfig:
  def apply(mpConfig: TypesafeConfig): MonetaryPolicyConfig =
    MonetaryPolicyConfig(
      mpConfig.getInt("era-duration"),
      mpConfig.getDouble("reward-reduction-rate"),
      BigInt(mpConfig.getString("first-era-block-reward")),
      BigInt(mpConfig.getString("first-era-reduced-block-reward")),
      BigInt(mpConfig.getString("first-era-constantinople-reduced-block-reward"))
    )

trait PruningConfig:
  val mode: PruningMode

object PruningConfig:
  def apply(etcClientConfig: com.typesafe.config.Config): PruningConfig =
    val pruningConfig = etcClientConfig.getConfig("pruning")

    val pruningMode: PruningMode = pruningConfig.getString("mode") match
      case "basic"    => BasicPruning(pruningConfig.getInt("history"))
      case "archive"  => ArchivePruning
      case "inmemory" => throw new IllegalArgumentException(RetiredInMemoryMessage)
      case other =>
        throw new IllegalArgumentException(
          "Unknown pruning.mode \"" + other + "\": expected \"basic\" or \"archive\"."
        )

    new PruningConfig:
      override val mode: PruningMode = pruningMode

  /** Why `pruning.mode = "inmemory"` is refused, wherever it is read: at start (`ConfigValidator`), and by whatever
    * builds the pruning or the state's configuration without it. It cached the nodes of the hash layout, which is gone.
    */
  val RetiredInMemoryMessage: String =
    "fukuii.pruning.mode = \"inmemory\" was retired in 1.0.0: the unified state layout has no cache that defers " +
      "state. Set pruning.mode to \"basic\" (the default) or \"archive\"."

case class VmConfig(mode: VmMode, externalConfig: Option[VmConfig.ExternalConfig])

object VmConfig:

  enum VmMode:
    case Internal
    case External

  object ExternalConfig:
    val VmTypeFukuii = "fukuii"
    val VmTypeNone = "none"

    val supportedVmTypes: Set[String] = Set(VmTypeFukuii, VmTypeNone)

  case class ExternalConfig(vmType: String, executablePath: Option[String], host: String, port: Int)

  def apply(mpConfig: TypesafeConfig): VmConfig =
    def parseExternalConfig(): ExternalConfig =
      import ExternalConfig.*

      val extConf = mpConfig.getConfig("vm.external")
      val vmType = extConf.getString("vm-type").toLowerCase
      require(
        supportedVmTypes.contains(vmType),
        "vm.external.vm-type must be one of: " + supportedVmTypes.mkString(", ")
      )

      ExternalConfig(
        vmType,
        Try(extConf.getString("executable-path")).toOption,
        extConf.getString("host"),
        extConf.getInt("port")
      )

    mpConfig.getString("vm.mode") match
      case "internal" => VmConfig(VmMode.Internal, None)
      case "external" => VmConfig(VmMode.External, Some(parseExternalConfig()))
      case other      => throw new RuntimeException(s"Unknown VM mode: $other. Expected one of: local, external")
