package com.chipprbots.ethereum.blockchain.sync.snap

import java.security.SecureRandom
import java.util.concurrent.Executor

import scala.util.control.NonFatal

import com.chipprbots.ethereum.consensus.engine.PoSBlockHeaderValidator
import com.chipprbots.ethereum.consensus.pow.EthashCacheAhead
import com.chipprbots.ethereum.consensus.pow.EthashCacheProvider
import com.chipprbots.ethereum.consensus.pow.EthashSealPrewarm
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValidator
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValidatorSkeleton
import com.chipprbots.ethereum.db.storage.history.HistoryCutoff
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.ledger.BlockValidation.SealsAhead
import com.chipprbots.ethereum.utils.BlockchainConfig

/** How the SNAP header download ([[ChainDownloader]]) checks the headers it stores, chosen once per chain when SNAP
  * starts ([[HeaderChainCheck.forChain]]).
  *
  *   - [[HeaderChainCheck.LinkOnly]]: each header must name the previous one as its parent, and nothing else is
  *     checked. A proof-of-work chain whose import validator does not separate the seal from the other rules (test
  *     mode).
  *   - [[HeaderChainCheck.Validated]]: proof-of-work chains (ETC, Mordor). Every header is also validated against its
  *     parent by the block-import header validator, and the stored chain is what SNAP finalisation anchors the pivot to
  *     ([[PivotAnchor]]).
  *   - [[HeaderChainCheck.ProofOfStake]]: chains with a terminal total difficulty (ETH, Sepolia, and the chains that
  *     were proof of stake from genesis). Headers before the merge are checked for their place in the chain, headers
  *     after it by the post-merge header rules, and the transition between them by the terminal total difficulty. The
  *     SNAP pivot comes from the consensus layer, and finalisation requires the stored chain to reach that pivot's
  *     hash.
  */
sealed trait HeaderChainCheck:

  /** True when every stored header is validated against its parent, so the downloaded chain can anchor the pivot. */
  def validatesChain: Boolean

  /** True when the persisted pivot hash, not the downloaded chain, decides which header is the pivot: the consensus
    * layer chose it. A downloaded chain that does not reach it is downloaded again from where the two agree; the pivot
    * is never moved to the downloaded chain's header.
    */
  def trustsPinnedPivot: Boolean = false

  /** True when the canonical chain is the one with the most proof of work, and a header's seal proves its share of it:
    * a peer's chain that does not follow the downloaded one is then weighed against it ([[HeaderForkProbe]]).
    */
  def choosesByWeight: Boolean = false

  /** For logs. */
  def description: String

  /** Which headers of one response get their seal checked, by position. `headers` is ascending and contiguous, as the
    * download stores it; `target` is the download's target block (the SNAP pivot).
    */
  def sealPositions(headers: IndexedSeq[BlockHeader], target: BigInt): IndexedSeq[Boolean]

  /** `header` against `parent`, with the seal when `checkSeal`. */
  def check(header: BlockHeader, parent: BlockHeader, checkSeal: Boolean): Either[BlockHeaderError, BlockHeaderValid]

  /** `header` against `parent`, where `parentWeight` is the parent's chain weight as the download stores it (its
    * parent's weight plus its difficulty, from genesis). The download calls this one. Only [[ProofOfStake]] reads the
    * weight; the other checks are [[check]].
    */
  def checkLinked(
      header: BlockHeader,
      parent: BlockHeader,
      @annotation.unused parentWeight: ChainWeight,
      checkSeal: Boolean
  ): Either[BlockHeaderError, BlockHeaderValid] =
    check(header, parent, checkSeal)

  /** The result of `checks`, which checks `headers` on top of `on`, in order, with the seals where `seals` says so
    * ([[sealPositions]]). [[Validated]] has those seals computed on other threads meanwhile (B-1246); it changes where
    * a seal is computed, and nothing else. Here, for the checks with no seal: `checks` alone.
    *
    * @param atMost
    *   how many headers were asked for: no seal after that many is computed ahead
    */
  def withSealsAhead[A](
      @annotation.unused on: BlockHeader,
      @annotation.unused headers: IndexedSeq[BlockHeader],
      @annotation.unused seals: IndexedSeq[Boolean],
      @annotation.unused atMost: Int
  )(checks: => A): A = checks

  /** The download's cursor is now at block `cursor`, validated and stored, on its way to block `target`. [[Validated]]
    * has what the next headers need made ready ([[EthashCacheAhead]], B-1246); elsewhere nothing is done.
    */
  def headersStored(@annotation.unused cursor: BigInt, @annotation.unused target: BigInt): Unit = ()

  /** The checks that need no parent (extra data, gas used, and the seal on proof of work): a pivot header's cheap gate.
    */
  def validateHeaderOnly(header: BlockHeader): Either[BlockHeaderError, BlockHeaderValid]

object HeaderChainCheck:

  /** One seal is checked at a random position in every window of this many headers of a response: go-ethereum and
    * core-geth's `fsHeaderCheckFrequency` (eth/downloader/downloader.go), used by `HeaderChain.ValidateHeaderChain`.
    */
  val DefaultSealSampleWindow: Int = 100

  /** Uniform in `[0, bound)` from a CSPRNG, so a peer cannot tell which headers of a response will be seal-checked. */
  val secureRandomBelow: Int => Int =
    val rng = new SecureRandom()
    bound => rng.nextInt(bound)

  /** A chain with no terminal total difficulty is proof of work end to end: ETC, Mordor and the PoW test chains. */
  def isProofOfWork(blockchainConfig: BlockchainConfig): Boolean =
    blockchainConfig.terminalTotalDifficulty.isEmpty

  /** The log tag of every header rejection: the header download, the pivot bootstrap and the pivot gate. */
  val LogTag: String = "[HEADER-CHECK]"

  /** Where a header was rejected: the `phase` of the `chain.header.rejected` metric. */
  object Phase:
    val HeaderDownload: String = "header-download"
    val PivotBootstrap: String = "pivot-bootstrap"
    val PivotGate: String = "pivot-gate"
    val Finalisation: String = "finalisation"

  /** The `reason` of the `chain.header.rejected` metric for a header whose parent hash does not name the previous one.
    */
  val ParentLinkReason: String = "ParentLink"

  /** The `reason` of the `chain.header.rejected` metric when the downloaded chain's header at the pivot is not the
    * pinned pivot (a pivot the consensus layer chose).
    */
  val PinnedPivotReason: String = "PinnedPivot"

  /** The `reason` of the `chain.header.rejected` metric for a rule `error`: its name, so the label set stays bounded.
    */
  /** The metric's reason for a header at the history cutoff whose hash is not the configured one (spec 018 C9 d4). */
  val HistoryCutoffReason: String = "HistoryCutoff"

  /** Whether `header` is at the block a configured history cutoff names and has another hash: the header chain is not
    * the one the point names (go-ethereum `beaconsync.go:277-295` checks the header at the cutoff the same way). No
    * cutoff, or another height, is never off it.
    *
    * An anchored cutoff (`pivot`'s, or a checkpoint import's) is not a configured point but this node's record of where
    * its last hand-off was (spec 018 C9 d1a): a re-SNAP onto a heavier branch that forks below it downloads that
    * branch's headers through the anchor's height before its hand-off re-anchors it
    * ([[com.chipprbots.ethereum.db.storage.history.PivotCutoff]]). Fork choice decides the chain, not the record:
    * refusing those headers would blacklist every peer that serves the heavier chain and hold the hand-off for ever. So
    * it is never off an anchored cutoff.
    */
  def offTheCutoff(header: BlockHeader, cutoff: Option[HistoryCutoff]): Boolean =
    cutoff.exists(c => !c.anchored && c.contradictedBy(header))

  def rejectionReason(error: BlockHeaderError): String = error.getClass.getSimpleName.stripSuffix("$")

  case object LinkOnly extends HeaderChainCheck:
    val validatesChain: Boolean = false
    val description: String = "parent-hash link only"
    def sealPositions(headers: IndexedSeq[BlockHeader], target: BigInt): IndexedSeq[Boolean] =
      IndexedSeq.fill(headers.size)(false)
    def check(
        header: BlockHeader,
        parent: BlockHeader,
        checkSeal: Boolean
    ): Either[BlockHeaderError, BlockHeaderValid] =
      Right(BlockHeaderValid)
    def validateHeaderOnly(header: BlockHeader): Either[BlockHeaderError, BlockHeaderValid] = Right(BlockHeaderValid)

  /** Every header is validated against its parent by `validator`, the block-import header validator (extra data
    * including the DAO fork rule, timestamp, difficulty, gas used and gas limit, number, fork fields, base fee). The
    * seal is checked on a sample (go-ethereum/core-geth's header-chain sampling, `HeaderChain.ValidateHeaderChain`):
    *   - one header at a random position in every window of `sealSampleWindow` headers of a response;
    *   - the last header of every response;
    *   - every header within `sealSampleWindow` blocks of the download target (the SNAP pivot).
    *
    * Unsampled headers still pass every other rule, difficulty included, against a parent that is itself validated back
    * to genesis, and their descendants' sampled seals commit to them through the parent hash.
    *
    * @param random
    *   uniform in `[0, bound)`; a CSPRNG in production ([[secureRandomBelow]]), a fixed sequence in tests.
    * @param sealsAhead
    *   where [[withSealsAhead]] has seals computed; None: each where it is checked. [[forChain]] gives the import's
    *   Ethash prewarm.
    * @param onStored
    *   what [[headersStored]] does; [[forChain]] has the next epoch's light cache built.
    */
  final class Validated(
      val validator: BlockHeaderValidatorSkeleton,
      blockchainConfig: BlockchainConfig,
      val sealSampleWindow: Int = DefaultSealSampleWindow,
      random: Int => Int = secureRandomBelow,
      sealsAhead: Option[SealsAhead] = None,
      onStored: (BigInt, BigInt) => Unit = (_, _) => ()
  ) extends HeaderChainCheck:
    require(sealSampleWindow >= 1, s"sealSampleWindow must be at least 1, was $sealSampleWindow")

    val validatesChain: Boolean = true
    override val choosesByWeight: Boolean = true

    def description: String =
      s"validated against the parent by ${validator.getClass.getSimpleName.stripSuffix("$")}, seal checked on one " +
        s"header in every $sealSampleWindow, the last of each response and the last $sealSampleWindow before the target"

    def sealPositions(headers: IndexedSeq[BlockHeader], target: BigInt): IndexedSeq[Boolean] =
      val n = headers.size
      val seal = Array.fill(n)(false)
      if n > 0 then
        var window = 0
        while window * sealSampleWindow < n do
          val r = random(sealSampleWindow)
          require(r >= 0 && r < sealSampleWindow, s"random($sealSampleWindow) returned $r")
          seal(math.min(window * sealSampleWindow + r, n - 1)) = true
          window += 1
        seal(n - 1) = true
        val forceFrom = target - sealSampleWindow // every header numbered above this is checked
        var i = 0
        while i < n do
          if headers(i).number.value > forceFrom then seal(i) = true
          i += 1
      seal.toIndexedSeq

    /** Hands the headers whose seal is to be checked to `sealsAhead`, runs `checks`, and drops what `checks` did not
      * come to (a run that failed before it), so that a worker computes no more of it. `checks` still validates every
      * header in order on this thread, and the validator takes a seal's result where it computed it before, after the
      * header's other rules: the first failure and its error are what they were.
      *
      * Only the first headers that follow `on` by number and parent hash are handed over, `atMost` of them. A peer
      * writes any number in a header: a response whose headers all claim to be near the target has every seal picked,
      * and `checks` ends at the first that does not follow.
      */
    override def withSealsAhead[A](
        on: BlockHeader,
        headers: IndexedSeq[BlockHeader],
        seals: IndexedSeq[Boolean],
        atMost: Int
    )(checks: => A): A =
      sealsAhead match
        case None => checks
        case Some(ahead) =>
          val following = headers.iterator
            .take(atMost)
            .zip(Iterator.single(on) ++ headers.iterator)
            .takeWhile { case (header, parent) => parent.isParentOf(header) }
            .size
          val toSeal = headers.take(following).zip(seals).collect { case (header, true) => header }
          try
            ahead.begin(toSeal)
            checks
          finally ahead.end(toSeal)

    override def headersStored(cursor: BigInt, target: BigInt): Unit = onStored(cursor, target)

    def check(
        header: BlockHeader,
        parent: BlockHeader,
        checkSeal: Boolean
    ): Either[BlockHeaderError, BlockHeaderValid] =
      rejectingThrows(header) {
        if checkSeal then validator.validate(header, parent)(using blockchainConfig)
        else validator.validateParentRules(header, parent)(using blockchainConfig)
      }

    def validateHeaderOnly(header: BlockHeader): Either[BlockHeaderError, BlockHeaderValid] =
      rejectingThrows(header)(validator.validateHeaderOnly(header)(using blockchainConfig))

    /** A peer's header the validator cannot evaluate is rejected with the reason, not thrown into the actor that asked.
      * The Ethash seal check used to throw for a difficulty its target arithmetic did not handle (0 and 1; fixed in
      * B-164, where 0 and below is HeaderDifficultyError and 1 is evaluated); the guard stays for any other throw,
      * since the header-only check runs the seal on a header with no parent.
      */
    private def rejectingThrows(header: BlockHeader)(
        validation: => Either[BlockHeaderError, BlockHeaderValid]
    ): Either[BlockHeaderError, BlockHeaderValid] =
      try validation
      catch
        case NonFatal(e) =>
          Left(
            BlockHeaderError.HeaderUnexpectedError(
              s"header ${header.idTag} (difficulty ${header.difficulty.value}) could not be validated: " +
                s"${e.getClass.getSimpleName}: ${e.getMessage}"
            )
          )

  /** Chains with a terminal total difficulty `terminalTotalDifficulty` (ETH, Sepolia; 0 on a chain that was proof of
    * stake from genesis). A header is checked by its difficulty and its parent's total difficulty (`parentWeight`):
    *   - after a proof-of-stake parent (difficulty 0) no proof-of-work header follows (go-ethereum
    *     `beacon.VerifyHeader`, `ErrInvalidTerminalBlock`);
    *   - a proof-of-work header (difficulty above 0) needs a parent below the terminal total difficulty (EIP-3675: the
    *     terminal block is the first at or above it, and its children are proof of stake). Its number must follow the
    *     parent's; nothing else is checked, because this client has no difficulty schedule for these chains' history;
    *   - a proof-of-stake header needs a parent at or above the terminal total difficulty, the field layout of its fork
    *     ([[BlockHeader.validateFieldCount]]) and the post-merge header rules against its parent
    *     ([[PoSBlockHeaderValidator]], the import validator's proof-of-stake rules).
    *
    * A post-merge header has no seal, so these rules check a header's shape and its consistency with its parent, not
    * who made it. The chain is authenticated by its link to the pivot's hash, which the consensus layer supplied:
    * finalisation holds until the download reaches that hash ([[trustsPinnedPivot]]).
    */
  final class ProofOfStake(blockchainConfig: BlockchainConfig, val terminalTotalDifficulty: BigInt)
      extends HeaderChainCheck:

    val validatesChain: Boolean = true
    override val trustsPinnedPivot: Boolean = true

    def description: String =
      s"post-merge header rules against the parent, the terminal total difficulty $terminalTotalDifficulty at the " +
        "transition, and parent links before it; the pivot's hash comes from the consensus layer"

    def sealPositions(headers: IndexedSeq[BlockHeader], target: BigInt): IndexedSeq[Boolean] =
      IndexedSeq.fill(headers.size)(false)

    /** Without the parent's total difficulty: the rules above but the two that read it, which is go-ethereum's
      * `beacon.VerifyHeader` (difficulty decides the era). The download calls [[checkLinked]].
      */
    def check(
        header: BlockHeader,
        parent: BlockHeader,
        checkSeal: Boolean
    ): Either[BlockHeaderError, BlockHeaderValid] =
      checkWithParentTd(header, parent, None)

    override def checkLinked(
        header: BlockHeader,
        parent: BlockHeader,
        parentWeight: ChainWeight,
        checkSeal: Boolean
    ): Either[BlockHeaderError, BlockHeaderValid] =
      checkWithParentTd(header, parent, Some(parentWeight.totalDifficulty.value))

    private def checkWithParentTd(
        header: BlockHeader,
        parent: BlockHeader,
        parentTd: Option[BigInt]
    ): Either[BlockHeaderError, BlockHeaderValid] =
      val proofOfStake = header.difficulty == Difficulty.Zero
      // Unknown (no weight): neither TD rule applies.
      val terminalReached = parentTd.map(_ >= terminalTotalDifficulty)
      if parent.difficulty == Difficulty.Zero && !proofOfStake then Left(BlockHeaderError.HeaderDifficultyError)
      else if !proofOfStake then
        if terminalReached.contains(true) then Left(BlockHeaderError.HeaderDifficultyError)
        else if header.number.value != parent.number.value + 1 then Left(BlockHeaderError.HeaderNumberError)
        else Right(BlockHeaderValid)
      else if terminalReached.contains(false) then Left(BlockHeaderError.HeaderDifficultyError)
      else
        for
          _ <- fieldLayout(header)
          _ <- PoSBlockHeaderValidator.validate(header, parent)(using blockchainConfig)
        yield BlockHeaderValid

    /** A proof-of-stake header: its field layout and the post-merge header-only rules. A proof-of-work header: nothing
      * (no rule of this chain's proof of work applies to a header alone here).
      */
    def validateHeaderOnly(header: BlockHeader): Either[BlockHeaderError, BlockHeaderValid] =
      if header.difficulty != Difficulty.Zero then Right(BlockHeaderValid)
      else
        for
          _ <- fieldLayout(header)
          _ <- PoSBlockHeaderValidator.validateHeaderOnly(header)(using blockchainConfig)
        yield BlockHeaderValid

    private def fieldLayout(header: BlockHeader): Either[BlockHeaderError, BlockHeaderValid] =
      BlockHeader
        .validateFieldCount(header, blockchainConfig)
        .left
        .map(_ => BlockHeaderError.HeaderExtraFieldsError(header.extraFields))
        .map(_ => BlockHeaderValid)

  /** Ethash seals computed ahead by the import's own prewarm, which the seal validator
    * ([[com.chipprbots.ethereum.consensus.pow.validators.EthashBlockHeaderValidator]]) takes its results from: on the
    * verification pool, cores - 1 threads. It builds no light cache: a seal of an epoch whose cache is not held is
    * checked by the caller, which builds it. Inert for a validator that checks no Ethash.
    */
  private def ethashSealsAhead(blockchainConfig: BlockchainConfig, prewarm: EthashSealPrewarm): SealsAhead =
    new SealsAhead:
      def begin(headers: Seq[BlockHeader]): Unit =
        val _ = prewarm.prewarm(headers)(using blockchainConfig)
      def end(headers: Seq[BlockHeader]): Unit =
        prewarm.release(headers)(using blockchainConfig)

  /** The seal validator's light cache of the epoch after the cursor's, built ahead on a thread of its own. */
  private def ethashCacheAhead(
      blockchainConfig: BlockchainConfig,
      caches: EthashCacheProvider,
      builder: Executor
  ): (BigInt, BigInt) => Unit =
    val ecip1099 = blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong
    val ahead = new EthashCacheAhead(caches, ecip1099, builder)
    (cursor, target) => ahead.headersStored(cursor.toLong, target)

  /** The check for this chain. Chains with a terminal total difficulty get [[ProofOfStake]]. Proof-of-work chains get
    * [[Validated]] with `importValidator`, the validator block import uses (`Validators.blockHeaderValidator`); a
    * proof-of-work chain whose import validator is not a [[BlockHeaderValidatorSkeleton]] (test mode's) gets
    * [[LinkOnly]]: the caller logs that.
    *
    * `prewarm` and `caches` are the ones `importValidator` takes its seals and light caches from, and `cacheBuilder` is
    * where the next epoch's cache is built: the process's, except in tests. Read on proof of work only.
    */
  def forChain(
      blockchainConfig: BlockchainConfig,
      importValidator: BlockHeaderValidator,
      prewarm: => EthashSealPrewarm = EthashSealPrewarm.shared,
      caches: => EthashCacheProvider = EthashCacheProvider.shared,
      cacheBuilder: => Executor = EthashCacheAhead.builder
  ): HeaderChainCheck =
    blockchainConfig.terminalTotalDifficulty match
      case Some(ttd) => new ProofOfStake(blockchainConfig, ttd)
      case None =>
        importValidator match
          case skeleton: BlockHeaderValidatorSkeleton =>
            new Validated(
              skeleton,
              blockchainConfig,
              sealsAhead = Some(ethashSealsAhead(blockchainConfig, prewarm)),
              onStored = ethashCacheAhead(blockchainConfig, caches, cacheBuilder)
            )
          case _ => LinkOnly

  /** Whether SNAP finalisation must wait for the header download (the header hold, [[enforceHeaderHold]]): on
    * proof-of-work chains, and wherever the download's chain anchors the pivot.
    */
  def headerHoldRequired(blockchainConfig: BlockchainConfig, check: HeaderChainCheck): Boolean =
    isProofOfWork(blockchainConfig) || check.validatesChain

  /** The SNAP config with the header hold on, where it is required ([[headerHoldRequired]]; `proofOfWork` names the
    * proof-of-work case, the first one): `chain-download-enabled` and `defer-chain-backfill-until-state-complete` are
    * both forced on, because finalisation anchors the pivot to the downloaded, validated header chain and must wait for
    * it to reach the pivot. Returns the config and the keys that were set off (and are now ignored), for the caller's
    * warning. Otherwise: unchanged, no keys.
    */
  def enforceHeaderHold(cfg: SNAPSyncConfig, proofOfWork: Boolean): (SNAPSyncConfig, Seq[String]) =
    if !proofOfWork then (cfg, Nil)
    else
      val ignored =
        Seq("chain-download-enabled" -> cfg.chainDownloadEnabled)
          .appended("defer-chain-backfill-until-state-complete" -> cfg.deferChainBackfillUntilStateComplete)
          .collect { case (key, false) => key }
      (cfg.copy(chainDownloadEnabled = true, deferChainBackfillUntilStateComplete = true), ignored)
