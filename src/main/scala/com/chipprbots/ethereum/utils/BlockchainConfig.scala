package com.chipprbots.ethereum.utils

import org.apache.pekko.util.ByteString

import scala.annotation.unused
import scala.jdk.CollectionConverters.*
import scala.util.Try

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigRenderOptions

import com.chipprbots.ethereum.consensus.mess.MESSConfig
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainId
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.utils.NumericUtils.*

/** A named history cutoff of a chain file (spec 018 C9 decision 1): the first block kept, and its hash. */
final case class HistoryPoint(number: BigInt, hash: ByteString)

object HistoryPoint:

  /** The names a chain file's `history-cutoffs` may hold: go-ethereum's three on ETH, `spiral` on ETC (forge, T293). */
  val Names: Seq[String] = Seq("merge", "prague", "osaka", "spiral")

/** Identifies whether the chain follows ETC (PoW indefinitely) or ETH (post-Merge PoS via CL). */
enum NetworkType:
  case ETC
  case ETH

object NetworkType:
  def fromString(s: String): NetworkType = s.toLowerCase match
    case "etc" => ETC
    case "eth" => ETH
    case other => throw new IllegalArgumentException(s"Unknown network-type: $other (expected 'etc' or 'eth')")

/** Timestamp-based fork activation for post-Merge Ethereum forks.
  *
  * The EIP-7892 blob-parameter-only forks are go-ethereum's `BPO1Time`..`BPO5Time` (chain conf `bpo1-timestamp` ..
  * `bpo5-timestamp`); [[bpoTimestamps]] is the same five in fork order, for code that treats them alike.
  *
  * `bogotaTimestamp` is Hegotá's execution-layer fork, go-ethereum's `BogotaTime` (genesis `bogotaTime`, chain conf
  * `bogota-timestamp`; spec 032 FR-012). No shipped chain declares it (a devnet branch or a custom chain conf may; spec
  * 033 T009); every shipped chain leaves it unset. A chain conf that declares it must declare Amsterdam at or before it
  * (`BlockchainConfig` and `BlobSchedule.validate` refuse otherwise).
  */
case class ForkTimestamps(
    shanghaiTimestamp: Option[Long] = None,
    cancunTimestamp: Option[Long] = None,
    pragueTimestamp: Option[Long] = None,
    osakaTimestamp: Option[Long] = None,
    amsterdamTimestamp: Option[Long] = None,
    bogotaTimestamp: Option[Long] = None,
    bpo1Timestamp: Option[Long] = None,
    bpo2Timestamp: Option[Long] = None,
    bpo3Timestamp: Option[Long] = None,
    bpo4Timestamp: Option[Long] = None,
    bpo5Timestamp: Option[Long] = None
):

  /** BPO1..BPO5 activation timestamps, in fork order (index 0 is BPO1). Always [[ForkTimestamps.BpoForkCount]] long. */
  def bpoTimestamps: List[Option[Long]] =
    List(bpo1Timestamp, bpo2Timestamp, bpo3Timestamp, bpo4Timestamp, bpo5Timestamp)

object ForkTimestamps:

  /** go-ethereum's BPO1..BPO5 (`params.ChainConfig.BPO{1..5}Time`): the most blob-parameter-only forks a chain config
    * can schedule.
    */
  val BpoForkCount: Int = 5

case class BlockchainConfig(
    powTargetTime: Option[Long] = None,
    forkBlockNumbers: ForkBlockNumbers,
    maxCodeSize: Option[BigInt],
    customGenesisFileOpt: Option[String],
    customGenesisJsonOpt: Option[String],
    daoForkConfig: Option[DaoForkConfig],
    accountStartNonce: UInt256,
    chainId: ChainId,
    networkId: Long,
    monetaryPolicyConfig: MonetaryPolicyConfig,
    ethCompatibleStorage: Boolean,
    bootstrapNodes: Set[String],
    dnsDiscoveryDomains: Seq[String] = Seq.empty,
    allowedMinersPublicKeys: Set[ByteString] = Set.empty,
    messConfig: MESSConfig = MESSConfig(),
    treasuryAddress: Address = Address(0),
    baseFeeFloor: BigInt = BigInt(0),
    minTip: BigInt = BigInt(1000000000),
    networkType: NetworkType = NetworkType.ETC,
    terminalTotalDifficulty: Option[BigInt] = None,
    forkTimestamps: ForkTimestamps = ForkTimestamps(),
    // EIP-6110 deposit contract address. Genesis-declared on ETH-family chains (geth
    // `config.depositContractAddress`) and NOT a universal constant: hive's rpc-compat
    // fixture declares the zero address, Sepolia uses its own. `None` means "not declared",
    // and readers fall back to the mainnet contract. ETC/Mordor never declare it.
    depositContractAddress: Option[Address] = None,
    // EIP-8483 (Bogotá, spec 033 FR-019) validator and builder PQ registration request predeploys, chain conf
    // `validator-pq-registration-request-predeploy-address` / `builder-pq-registration-request-predeploy-address`.
    // PROVISIONAL: the EIP leaves both TBD and the defaults are execution-specs' devnet values
    // (`BlockExecution.ValidatorPqRegistrationAddress` / `BuilderPqRegistrationAddress`), which the hegota-devnet
    // genesis may move (genesis-generator#358), so a chain overrides them here. `None` takes the default. Read only from
    // Bogotá (`isEip8483Active`); no shipped chain declares either. ETH family only.
    validatorPqRegistrationAddress: Option[Address] = None,
    builderPqRegistrationAddress: Option[Address] = None,
    // Start price of the RPC gas price oracle (chain conf `gpo-default-price`, wei). `None` takes the chain family's
    // reference client: 1 mwei on ETH-family chains (geth), 1 gwei on ETC (core-geth). Not consensus: eth_gasPrice,
    // eth_maxPriorityFeePerGas and the send/sign/fill fee defaults only. See jsonrpc.GasPriceOracle.
    gasPriceOracleDefault: Option[BigInt] = None,
    // How old the head may be while the node says it is ready (chain conf `ready-max-head-age`; zero: not judged).
    // `None` takes the chain family's. Not consensus: the health paths only. See admin.ReadinessLimits (B-1336).
    readyMaxHeadAge: Option[scala.concurrent.duration.FiniteDuration] = None,
    // EIP-7840 / EIP-7892 blob parameters per fork (#1637). Read from the chain conf's `blob-schedule`; a conf without
    // one gets BlobSchedule.Empty and may declare no blob fork. The default here applies only to configs built in
    // code (tests, fixture replays): go-ethereum's default Cancun/Prague/BPO1/BPO2 values, the pre-#1637 constants.
    blobSchedule: BlobSchedule = BlobSchedule.GethDefaults,
    // The block hash a checkpoint archive must have to be imported on this chain, when the operator gives none (chain
    // conf `checkpoint-expected-block-hash`; spec 018 data-model E.1 "Trust"). ETH and ETC share a genesis hash, so
    // the chain id and this hash are what tell their archives apart. `None`: the operator must give one.
    checkpointExpectedBlockHash: Option[ByteString] = None,
    // The named history cutoffs of this chain (chain conf `history-cutoffs`; spec 018 C9 decision 1): for each name the
    // first block kept and its hash. Empty on a chain that names none, where every named `fukuii.history.chain` mode is
    // refused at start. Not consensus: what the node keeps of history, never what it validates.
    historyPoints: Map[String, HistoryPoint] = Map.empty,
    // The ETC forks after Spiral (Wasp, Stinger), each by block number or timestamp (spec 032, B-760). Empty
    // on every shipped chain. Advertised in the fork id; each gates its EIPs.
    etcForkSchedule: EtcForkSchedule = EtcForkSchedule.Empty
):
  def isPoS(totalDifficulty: BigInt): Boolean =
    terminalTotalDifficulty.exists(ttd => totalDifficulty >= ttd)

  /** go-ethereum's `ChainConfig.IsPostMerge` (params/config.go, v1.17.9): a block at `blockNumber` and `timestamp` is
    * taken to be after the merge on a chain merged at genesis (terminal total difficulty 0), from the merge netsplit
    * block, or from Shanghai. A fact of the configuration, for a block that has no header to ask yet (eth_simulateV1
    * building one); block import asks the header (`BlockHeader.isPoS`). False on every ETC chain: none declares a
    * terminal total difficulty, a netsplit block (`Long.MaxValue` when absent) or a Shanghai timestamp.
    */
  def isPostMerge(blockNumber: BigInt, timestamp: Timestamp): Boolean =
    terminalTotalDifficulty.contains(BigInt(0)) ||
      blockNumber >= forkBlockNumbers.mergeNetsplitBlockNumber ||
      isShanghaiTimestamp(timestamp)

  /** Whether EIP-1559's fee market is on in the block at (`number`, `timestamp`): the one answer to "is 1559 on" for
    * both chain families (spec 032 FR-008). The base fee, the header's `baseFeePerGas` field, type-2 admission, the
    * miner's template and the EIP-3529 refund quotient all ask here.
    *
    *   - ETH: London, by block number (`london-block-number` → [[ForkBlockNumbers.londonBlockNumber]]; go-ethereum
    *     `ChainConfig.IsLondon(num)`). The timestamp is not read.
    *   - ETC: Wasp's activation at the block's own (number, timestamp) (spec 032 slice 4, B-760), the only ETC fee
    *     market since slice 6 retired the Olympia bundle. Unscheduled on every shipped ETC chain, so false at every
    *     block there, as `number >= 10^18` was before.
    */
  def isFeeMarketActive(number: BigInt, timestamp: Timestamp): Boolean = networkType match
    case NetworkType.ETH => number >= forkBlockNumbers.londonBlockNumber
    case NetworkType.ETC => etcForkSchedule.isWaspActive(number, timestamp)

  /** True on an ETC chain whose fee market is Wasp's (the zero-base-fee EIP-1559): its base fee is pinned to 0 at every
    * block the fee market is active in, never computed from the parent, and its elasticity multiplier is 1 (spec Q4),
    * so no fork-block gas-limit scaling. A fact of the configuration, not of a block: before Wasp no header carries a
    * base fee (every caller asks `isFeeMarketActive` first), and Wasp's is the only ETC fee market.
    */
  def isPinnedZeroBaseFee: Boolean =
    networkType == NetworkType.ETC && etcForkSchedule.wasp.isDefined

  /** Whether EIP-7702 (set-code transactions, type 4, and delegation) is active in the block at (`number`,
    * `timestamp`): the type-4 admission of the block validator and the pool, and the empty-authorization-list rule.
    *
    *   - ETH: Prague, by timestamp (go-ethereum `IsPrague(num, time)`). The number is not read.
    *   - ETC: Wasp, by block number or timestamp as the chain conf chose (B-760). Never Prague: an ETC chain declares
    *     no ETH fork timestamp (ChainConfigMatrixSpec).
    *
    * The EVM's delegation rules follow `EvmConfig.eip7702Enabled`, which the same two forks set (the Prague overlay on
    * ETH, `EvmConfig.WaspOverlay` on ETC).
    */
  def isEip7702Active(number: BigInt, timestamp: Timestamp): Boolean = networkType match
    case NetworkType.ETH => isPragueTimestamp(timestamp)
    case NetworkType.ETC => etcForkSchedule.isWaspActive(number, timestamp)

  /** Whether EIP-7623's calldata floor applies to the block at (`number`, `timestamp`): from the Prague timestamp, and
    * on ETC from Stinger (B-760). On ETH the schedule is always empty (refused at load), so this is Prague there.
    */
  def isEip7623Active(number: BigInt, timestamp: Timestamp): Boolean =
    isPragueTimestamp(timestamp) || etcForkSchedule.isStingerActive(number, timestamp)

  /** Whether EIP-7825's per-transaction gas cap (2^24) applies to the block at (`number`, `timestamp`): from the Osaka
    * timestamp, and on ETC from Stinger (B-760). On ETH the schedule is always empty, so this is Osaka there. Amsterdam
    * redefines the cap (EIP-8037); the callers handle that first.
    */
  def isEip7825Active(number: BigInt, timestamp: Timestamp): Boolean =
    isOsakaTimestamp(timestamp) || etcForkSchedule.isStingerActive(number, timestamp)

  /** The one-shot gas-limit elasticity at the fee market's activation block: `olympia-gas-limit-elasticity` (London's 2
    * on the ETH-family chains), except on a Wasp chain, whose multiplier is 1 (spec Q4): no scaling.
    */
  def feeMarketGasLimitElasticity: Option[Int] =
    if isPinnedZeroBaseFee then None else forkBlockNumbers.olympiaGasLimitElasticity

  /** True when the fee market is off at the parent and on at the child: the fork-boundary predicate (the base fee's
    * initial value, the one-shot gas-limit elasticity scale). Two independent evaluations, never `number == fork`, so a
    * caller that has not yet checked `child = parent + 1` gets go-ethereum's answer.
    */
  def feeMarketActivatesAt(
      parentNumber: BigInt,
      parentTimestamp: Timestamp,
      number: BigInt,
      timestamp: Timestamp
  ): Boolean =
    !isFeeMarketActive(parentNumber, parentTimestamp) && isFeeMarketActive(number, timestamp)

  /** The parent gas limit a child at (`number`, `timestamp`) moves from: the parent's, scaled by
    * [[feeMarketGasLimitElasticity]] where the fee market activates between the parent and the child
    * ([[feeMarketActivatesAt]]), as go-ethereum's `VerifyGaslimit` caller and its miner's `prepareWork` both scale
    * `parent.GasLimit * ElasticityMultiplier` at London. Block import's gas-limit rule
    * (`BlockHeaderValidatorSkeleton.validateGasLimit`) and the miner (`BlockGeneratorSkeleton.calculateGasLimit`) both
    * call this, at the child's own (number, timestamp), so a block built at an activation is one import accepts
    * (proposer-import parity, Rule 1). On a Wasp chain the multiplier is 1: the parent's limit.
    */
  def gasLimitParentFor(parent: BlockHeader, number: BigInt, timestamp: Timestamp): GasAmount =
    feeMarketGasLimitElasticity match
      case Some(multiplier) if feeMarketActivatesAt(parent.number.value, parent.unixTimestamp, number, timestamp) =>
        parent.gasLimit * BigInt(multiplier)
      case _ => parent.gasLimit

  /** The gas-limit target the fork schedule sets for a block at (`number`, `timestamp`), or None (the miner's
    * `gas-limit-target` then applies). Miner policy, not a consensus rule: import checks only the bound. Today only the
    * block-number schedule has an opinion ([[ForkBlockNumbers.gasLimitAdjustmentStartAt]]: Spiral's target); no ETC
    * fork of [[etcForkSchedule]] carries one (EIP-7935 is off on ETC, spec 032 Q2). A fork that brings a target, by
    * block or by timestamp, adds it here, where the miner already asks with its template's own (number, timestamp).
    */
  // `timestamp` is read by no target yet; the miner passes its template's, so a timestamp-activated target needs no new
  // caller (B-706).
  def gasLimitTargetAt(number: BigInt, @unused timestamp: Timestamp): Option[BigInt] =
    forkBlockNumbers.gasLimitAdjustmentStartAt(number)

  def isShanghaiTimestamp(timestamp: Timestamp): Boolean =
    forkTimestamps.shanghaiTimestamp.exists(ts => timestamp.isAtOrAfter(ts))

  def isCancunTimestamp(timestamp: Timestamp): Boolean =
    forkTimestamps.cancunTimestamp.exists(ts => timestamp.isAtOrAfter(ts))

  def isPragueTimestamp(timestamp: Timestamp): Boolean =
    forkTimestamps.pragueTimestamp.exists(ts => timestamp.isAtOrAfter(ts))

  def isOsakaTimestamp(timestamp: Timestamp): Boolean =
    forkTimestamps.osakaTimestamp.exists(ts => timestamp.isAtOrAfter(ts))

  /** Amsterdam fork activation (ETH-family only). No ETC-family config declares `amsterdam-timestamp`, so this reads
    * `None` and always returns `false` for ETC/Mordor.
    */
  def isAmsterdamTimestamp(timestamp: Timestamp): Boolean =
    forkTimestamps.amsterdamTimestamp.exists(ts => timestamp.isAtOrAfter(ts))

  /** Bogotá, Hegotá's execution-layer fork (ETH-family only; go-ethereum `ChainConfig.IsBogota`). No shipped config
    * declares `bogota-timestamp` (spec 033 T009; a devnet branch or custom chain conf may); on every shipped chain, ETC
    * and Mordor included, this reads `None` and returns `false` (spec 032 FR-012). A chain conf that declares it
    * declares Amsterdam at or before it, so every Bogotá timestamp is also an Amsterdam timestamp.
    */
  def isBogotaTimestamp(timestamp: Timestamp): Boolean =
    forkTimestamps.bogotaTimestamp.exists(ts => timestamp.isAtOrAfter(ts))

  /** Whether EIP-8483's two PQ registration system calls (request types 0x05 and 0x06) run at the end of the block at
    * `timestamp`: from Bogotá (spec 033 FR-008, FR-019; the hegota-devnet-0 set). Its own predicate, so that a later
    * devnet can schedule the EIP apart from the rest of Bogotá by changing this one line. Dormant on every shipped
    * chain: none declares `bogota-timestamp`.
    */
  def isEip8483Active(timestamp: Timestamp): Boolean = isBogotaTimestamp(timestamp)

  /** EIP-7892 Blob Parameter Only (BPO) fork activation. BPOs raise the blob target/max without other consensus
    * changes. Sepolia activated BPO1 on 2025-10-21.
    */
  def isBpo1Timestamp(timestamp: Timestamp): Boolean =
    forkTimestamps.bpo1Timestamp.exists(ts => timestamp.isAtOrAfter(ts))

  /** EIP-7892 BPO2: second blob-target bump. Sepolia activated 2025-10-28. */
  def isBpo2Timestamp(timestamp: Timestamp): Boolean =
    forkTimestamps.bpo2Timestamp.exists(ts => timestamp.isAtOrAfter(ts))

  /** The highest EIP-7892 BPO fork (1..5) active at `timestamp`, or `None` before the first scheduled one. Ordered
    * timestamps (enforced by [[BlobSchedule.validate]] for a chain conf) make this the latest BPO in time as well.
    */
  def latestBpoAt(timestamp: Timestamp): Option[Int] =
    forkTimestamps.bpoTimestamps.zipWithIndex.reverse.collectFirst {
      case (Some(ts), i) if timestamp.isAtOrAfter(ts) => i + 1
    }

  /** The blob parameters (target, max, base-fee update fraction) in force at `timestamp`: go-ethereum
    * `eip4844.latestBlobConfig` over this chain's `blob-schedule`. `None` before the chain's first blob fork.
    */
  def blobParamsAt(timestamp: Timestamp): Option[BlobParams] =
    blobSchedule.paramsAt(timestamp, forkTimestamps)

  def withUpdatedForkBlocks(update: (ForkBlockNumbers) => ForkBlockNumbers): BlockchainConfig =
    copy(forkBlockNumbers = update(forkBlockNumbers))

case class ForkBlockNumbers(
    frontierBlockNumber: BigInt,
    homesteadBlockNumber: BigInt,
    eip106BlockNumber: BigInt,
    eip150BlockNumber: BigInt,
    eip155BlockNumber: BigInt,
    eip160BlockNumber: BigInt,
    eip161BlockNumber: BigInt,
    difficultyBombPauseBlockNumber: BigInt,
    difficultyBombContinueBlockNumber: BigInt,
    difficultyBombRemovalBlockNumber: BigInt,
    byzantiumBlockNumber: BigInt,
    constantinopleBlockNumber: BigInt,
    istanbulBlockNumber: BigInt,
    atlantisBlockNumber: BigInt,
    aghartaBlockNumber: BigInt,
    phoenixBlockNumber: BigInt,
    petersburgBlockNumber: BigInt,
    ecip1099BlockNumber: BigInt,
    muirGlacierBlockNumber: BigInt,
    magnetoBlockNumber: BigInt,
    berlinBlockNumber: BigInt,
    mystiqueBlockNumber: BigInt,
    spiralBlockNumber: BigInt,
    // EIP-3675 / Sepolia post-Merge net-split block (1735371). Block-based fork that
    // must be in the EIP-2124 fork-id checksum chain — go-ethereum's params/config.go
    // lists this for Sepolia. Without it, our forkId hashes for Shanghai+ are off by
    // one CRC32 round and ForkIdValidator.checkSuperset rejects all chain-head peers.
    mergeNetsplitBlockNumber: BigInt = Long.MaxValue,
    // EIP-4345 (Arrow Glacier) and EIP-5133 (Gray Glacier): ETH difficulty-bomb delays.
    //
    // They change no EVM or state rule. `EthashDifficultyCalculator` reads them for the total bomb delay (B-1315), and
    // go-ethereum's `gatherForks` enumerates every `*Block` field of ChainConfig, so both numbers also enter the
    // EIP-2124 fork-id checksum chain. Omitting them makes our fork hash diverge from every geth peer on any chain that
    // declares them, and the handshake is then rejected with "wrong fork ID in status".
    //
    // Measured on hive's rpc-compat fixture (arrowGlacierBlock 30, grayGlacierBlock 33,
    // mergeNetsplitBlock 36): with all three present the checksum is 0xe272ecbe, which is
    // what the chain expects; with them absent it is 0x5e0cb820.
    //
    // Long.MaxValue is the "not configured" sentinel that ForkId.gatherBlockForks filters
    // out, so these are inert for every chain that does not declare them — ETC included.
    arrowGlacierBlockNumber: BigInt = Long.MaxValue,
    grayGlacierBlockNumber: BigInt = Long.MaxValue,
    // ETH London (EIP-1559, 3198, 3529, 3541): chain conf `london-block-number`, ETH-family chains only (spec 032
    // FR-008). Before it, `olympia-block-number` doubled as London on ETH; that key is still read there as a deprecated
    // alias for one release (BlockchainConfig.readLondonBlockNumber, B-702). Long.MaxValue on ETC. A block fork, so it
    // enters the fork-id checksum chain through `all`, where Olympia's value sat before: the fork id does not move.
    londonBlockNumber: BigInt = Long.MaxValue,
    // Gas limit target embedded in the fork schedule.
    // When Some(target), the miner converges toward that target from the fork activation
    // block onward via the standard ±1/1024 mechanism — the schedule is authoritative
    // regardless of operator config. None → fall back to miningConfig.gasLimitTarget.
    spiralGasTarget: Option[BigInt] = None,
    // EIP-1559 §"gas limit" one-shot elasticity scaling at ETH London's activation block (the name predates spec 032
    // FR-008, which made London its own key). Wasp never reads it (isPinnedZeroBaseFee).
    // On ETH/London (go-ethereum core/block_validator.go + consensus/misc/eip1559.go
    // `VerifyEip1559Header`), the FIRST post-fork block validates its ±1/1024 window
    // against parent.gasLimit * ElasticityMultiplier, not against the raw parent —
    // the activation block is allowed to double. Every later block uses the raw parent.
    //
    // Some(n) → the fork-activation block scales the parent gas limit by n before the
    // bound check. None → no scaling at activation; the ordinary ±1/1024 window applies
    // at every block including the fork block.
    //
    // ETC leaves this None: Wasp's multiplier is 1 (spec 032 Q4), so its activation block is not scaled.
    olympiaGasLimitElasticity: Option[Int] = None
):
  def all: List[BigInt] = this.productIterator.toList.collect { case i: BigInt =>
    i
  }

  /** Returns the convergence target that
    * [[com.chipprbots.ethereum.consensus.blocks.BlockGeneratorSkeleton.calculateGasLimit]] should aim for at the given
    * block number, based on the fork-embedded gas schedule. None means no fork schedule opinion for this era — caller
    * falls back to miningConfig.gasLimitTarget.
    */
  def gasLimitAdjustmentStartAt(blockNumber: BigInt): Option[BigInt] =
    // Spec 032 T042: EIP-7935 is off on ETC and assigned to no fork; Spiral's target holds from Spiral on. Slice 6
    // removed the unread `olympia-gas-target`, which no shipped chain set.
    if blockNumber >= spiralBlockNumber then spiralGasTarget
    else None

object ForkBlockNumbers:
  val Empty: ForkBlockNumbers = ForkBlockNumbers(
    frontierBlockNumber = 0,
    homesteadBlockNumber = Long.MaxValue,
    difficultyBombPauseBlockNumber = Long.MaxValue,
    difficultyBombContinueBlockNumber = Long.MaxValue,
    difficultyBombRemovalBlockNumber = Long.MaxValue,
    eip106BlockNumber = Long.MaxValue,
    eip150BlockNumber = Long.MaxValue,
    eip160BlockNumber = Long.MaxValue,
    eip155BlockNumber = Long.MaxValue,
    eip161BlockNumber = Long.MaxValue,
    byzantiumBlockNumber = Long.MaxValue,
    constantinopleBlockNumber = Long.MaxValue,
    istanbulBlockNumber = Long.MaxValue,
    atlantisBlockNumber = Long.MaxValue,
    aghartaBlockNumber = Long.MaxValue,
    phoenixBlockNumber = Long.MaxValue,
    petersburgBlockNumber = Long.MaxValue,
    ecip1099BlockNumber = Long.MaxValue,
    muirGlacierBlockNumber = Long.MaxValue,
    magnetoBlockNumber = Long.MaxValue,
    berlinBlockNumber = Long.MaxValue,
    mystiqueBlockNumber = Long.MaxValue,
    spiralBlockNumber = Long.MaxValue,
    mergeNetsplitBlockNumber = Long.MaxValue,
    arrowGlacierBlockNumber = Long.MaxValue,
    grayGlacierBlockNumber = Long.MaxValue,
    londonBlockNumber = Long.MaxValue
  )

object BlockchainConfig extends Logger:

  /** ETH London's activation key (spec 032 FR-008). */
  val LondonKey: String = "london-block-number"

  /** On an ETH-family chain, the deprecated alias of [[LondonKey]] for one release (B-702). On ETC, the key of the
    * retired Olympia bundle (spec 032 slice 6), refused at load unless absent or [[OlympiaUnscheduled]].
    */
  val OlympiaKey: String = "olympia-block-number"

  /** The "not scheduled" value every shipped ETC conf carried for [[OlympiaKey]] before slice 6. Accepted, with a
    * warning, so an operator's copied conf still loads; any other value is refused.
    */
  val OlympiaUnscheduled: String = "1000000000000000000"

  /** The block at and above which a chain conf's block fork is "not scheduled": the shipped confs and hive's
    * `fukuii.sh` write 10^18, and an absent `london-block-number` reads as Long.MaxValue.
    */
  private val UnscheduledBlock: BigInt = BigInt(OlympiaUnscheduled)

  /** go-ethereum's `ChainConfig.CheckConfigForkOrder` (params/config.go; v1.17.11 for the timestamp forks, B-705, and
    * v1.16.4 for the block forks, B-720, whose list is the same in both) on a `network-type = eth` chain. Refuses:
    *   - a fork declared while the last non-optional fork before it is not. In go-ethereum's order: Homestead, the DAO
    *     fork (optional), EIP-150, EIP-155, EIP-158, Byzantium, Constantinople, Petersburg, Istanbul, Muir Glacier
    *     (optional), Berlin, London, Arrow Glacier, Gray Glacier and the merge netsplit (all three optional), Shanghai;
    *     then Cancun, Prague, Osaka, BPO1, BPO2, Amsterdam, Bogotá, BPO3..BPO5, all optional: an undeclared optional
    *     fork is skipped, so `osaka-timestamp` without `prague-timestamp` loads (hive runs that shape);
    *   - two declared block forks out of that order (a later fork at a lower block), and two declared timestamp forks
    *     out of it (uint64 comparison).
    *
    * A block fork at or above 10^18 ([[UnscheduledBlock]], the shipped confs' and hive's "never") is not declared.
    * go-ethereum's EIP-158 block is fukuii's `eip161-block-number` (state clearing; go-ethereum activates EIP-158, 160
    * and 161 at the one block); `eip160-block-number` is not checked. A block fork and a timestamp fork are never
    * compared by value, as in go-ethereum. Bogotá without Amsterdam is refused separately (fromRawConfig), stricter
    * than go-ethereum. Never applied to an ETC chain, whose ladder and fork names are its own.
    */
  private[utils] def checkEthForkOrder(
      blocks: ForkBlockNumbers,
      daoForkBlock: Option[BigInt],
      forks: ForkTimestamps
  ): Unit =
    final case class Fork(key: String, block: Option[BigInt], timestamp: Option[Long], optional: Boolean):
      def declared: Boolean = block.isDefined || timestamp.isDefined
      def at: String = block.map(b => s"block $b").orElse(timestamp.map(t => s"timestamp $t")).getOrElse("")
    def ts(name: String, t: Option[Long]): Fork = Fork(s"$name-timestamp", None, t, optional = true)
    def block(key: String, number: BigInt, optional: Boolean = false): Fork =
      Fork(key, Some(number).filter(_ < UnscheduledBlock), None, optional)
    val sequence = List(
      block("homestead-block-number", blocks.homesteadBlockNumber),
      Fork("dao.fork-block-number", daoForkBlock.filter(_ < UnscheduledBlock), None, optional = true),
      block("eip150-block-number", blocks.eip150BlockNumber),
      block("eip155-block-number", blocks.eip155BlockNumber),
      block("eip161-block-number", blocks.eip161BlockNumber),
      block("byzantium-block-number", blocks.byzantiumBlockNumber),
      block("constantinople-block-number", blocks.constantinopleBlockNumber),
      block("petersburg-block-number", blocks.petersburgBlockNumber),
      block("istanbul-block-number", blocks.istanbulBlockNumber),
      block("muir-glacier-block-number", blocks.muirGlacierBlockNumber, optional = true),
      block("berlin-block-number", blocks.berlinBlockNumber),
      block(LondonKey, blocks.londonBlockNumber),
      block("arrow-glacier-block-number", blocks.arrowGlacierBlockNumber, optional = true),
      block("gray-glacier-block-number", blocks.grayGlacierBlockNumber, optional = true),
      block("merge-netsplit-block-number", blocks.mergeNetsplitBlockNumber, optional = true),
      ts("shanghai", forks.shanghaiTimestamp).copy(optional = false),
      ts("cancun", forks.cancunTimestamp),
      ts("prague", forks.pragueTimestamp),
      ts("osaka", forks.osakaTimestamp),
      ts("bpo1", forks.bpo1Timestamp),
      ts("bpo2", forks.bpo2Timestamp),
      ts("amsterdam", forks.amsterdamTimestamp),
      ts("bogota", forks.bogotaTimestamp),
      ts("bpo3", forks.bpo3Timestamp),
      ts("bpo4", forks.bpo4Timestamp),
      ts("bpo5", forks.bpo5Timestamp)
    )
    sequence.foldLeft(Option.empty[Fork]) { (last, cur) =>
      last.foreach { prev =>
        if !prev.declared && cur.declared then
          throw new IllegalArgumentException(
            s"unsupported fork ordering: ${prev.key} is not scheduled, but ${cur.key} is scheduled at ${cur.at} " +
              "(go-ethereum CheckConfigForkOrder)"
          )
        (prev.block, cur.block) match
          case (Some(a), Some(b)) if a > b =>
            throw new IllegalArgumentException(
              s"unsupported fork ordering: ${prev.key} ($a) is after ${cur.key} ($b) " +
                "(go-ethereum CheckConfigForkOrder)"
            )
          case _ => ()
        (prev.timestamp, cur.timestamp) match
          case (Some(a), Some(b)) if java.lang.Long.compareUnsigned(a, b) > 0 =>
            throw new IllegalArgumentException(
              s"unsupported fork ordering: ${prev.key} ($a) is after ${cur.key} ($b) " +
                "(go-ethereum CheckConfigForkOrder)"
            )
          case _ => ()
      }
      if !cur.optional || cur.declared then Some(cur) else last
    }
    ()

  /** An optional fork block: `None` when the key is absent, refused when it is not a non-negative number. */
  private def readOptionalBlockNumber(chainConfig: TypesafeConfig, key: String): Option[BigInt] =
    Option.when(chainConfig.hasPath(key)) {
      val raw = Try(chainConfig.getString(key)).getOrElse("<not a string>").trim
      Try(BigInt(raw)).toOption.filter(_ >= 0).getOrElse {
        throw new IllegalArgumentException(s"$key must be a non-negative block number, found '$raw'")
      }
    }

  /** The block of an optional block fork that only ETH-family chains have: Arrow Glacier, Gray Glacier and the merge
    * netsplit (B-1317). Long.MaxValue when the key is absent.
    *
    * A malformed value is refused, not read as unscheduled: the glaciers set the difficulty a header must carry, the
    * netsplit block says from where a block is after the merge, and all three enter the fork id. On ETC, any block is
    * refused for the same reasons, except the two "never" values the fork id leaves out (`ForkId.isBlockForkEntry`):
    * 10^18, which a copied conf may carry, and Long.MaxValue.
    */
  private def readEthOnlyBlockFork(chainConfig: TypesafeConfig, key: String, networkType: NetworkType): BigInt =
    val absent = BigInt(Long.MaxValue)
    val block = readOptionalBlockNumber(chainConfig, key).getOrElse(absent)
    if networkType == NetworkType.ETC && block != UnscheduledBlock && block != absent then
      throw new IllegalArgumentException(
        s"$key = $block on a network-type = etc chain (the default when network-type is absent or unknown): it is an " +
          "ETH fork. Remove the key, or set network-type = eth on an ETH chain. A datadir already synced past that block " +
          "with the key set must be synced again"
      )
    block

  /** ETH London's activation block of a chain conf (spec 032 FR-008).
    *
    *   - ETH-family: London is `london-block-number`. A conf that still names it `olympia-block-number`, the key that
    *     doubled as London before, is read as London with a deprecation warning, for one release (B-702). The two keys
    *     set to different blocks is a configuration error; set to the same block, the alias is redundant and warned
    *     about.
    *   - ETC: always unscheduled. London is not an ETC fork, and the Olympia bundle is retired (spec 032 slice 6): a
    *     conf that sets `london-block-number`, or `olympia-block-number` to anything but the unscheduled sentinel, is
    *     refused, naming the keys that replace it (`wasp-*`). An ETC conf that named a real Olympia block meant a fee
    *     market and EVM set fukuii no longer implements; reading it as unscheduled would run a different chain than the
    *     operator configured.
    *
    * A missing (or null) value reads as Long.MaxValue (not scheduled). `london-block-number`, and on an ETH-family
    * chain its alias, must otherwise be a non-negative integer: anything else is refused, not read as unscheduled.
    */
  private[utils] def readLondonBlockNumber(chainConfig: TypesafeConfig, networkType: NetworkType): BigInt =
    def strict(key: String): Option[BigInt] = readOptionalBlockNumber(chainConfig, key)
    val unscheduled = BigInt(Long.MaxValue)
    networkType match
      case NetworkType.ETC =>
        val london = Option.when(chainConfig.hasPath(LondonKey))(Try(chainConfig.getString(LondonKey)).getOrElse(""))
        london.foreach { l =>
          throw new IllegalArgumentException(
            s"$LondonKey = $l on a network-type = etc chain: London is an ETH fork; ETC's fee market activates with " +
              "wasp-block-number or wasp-timestamp"
          )
        }
        if chainConfig.hasPath(OlympiaKey) then
          val raw = Try(chainConfig.getString(OlympiaKey)).getOrElse("<not a string>").trim
          if raw == OlympiaUnscheduled then
            log.warn(
              s"$OlympiaKey = $raw on a network-type = etc chain is ignored: the Olympia bundle is retired (spec 032); " +
                "remove the key"
            )
          else
            throw new IllegalArgumentException(
              s"$OlympiaKey = $raw on a network-type = etc chain: the Olympia bundle is retired (spec 032) and its " +
                "rules no longer exist. Schedule its successor instead: wasp-block-number or wasp-timestamp " +
                "(EIP-1153, 5656 and 6780, the zero-base-fee fee market and EIP-7702); or remove the " +
                s"key (only $OlympiaUnscheduled, unscheduled, is accepted)"
            )
        unscheduled
      case NetworkType.ETH =>
        val olympia = strict(OlympiaKey)
        val london = strict(LondonKey)
        (london, olympia) match
          case (Some(l), Some(o)) if l != o =>
            throw new IllegalArgumentException(
              s"$LondonKey = $l and $OlympiaKey = $o disagree; on a network-type = eth chain $OlympiaKey is a " +
                s"deprecated alias of $LondonKey: remove it"
            )
          case (Some(l), Some(_)) =>
            log.warn(
              s"$OlympiaKey = $l is a deprecated alias of $LondonKey on a network-type = eth chain and is ignored; " +
                "remove it"
            )
            l
          case (Some(l), None) => l
          case (None, Some(o)) =>
            log.warn(
              s"$OlympiaKey = $o read as London ($LondonKey) on a network-type = eth chain; the alias is deprecated " +
                s"and goes in the next release: rename the key to $LondonKey"
            )
            o
          case (None, None) => unscheduled

  // scalastyle:off method.length
  def fromRawConfig(blockchainConfig: TypesafeConfig): BlockchainConfig =
    val powTargetTime: Option[Long] =
      ConfigUtils
        .getOptionalValue(blockchainConfig, _.getDuration, "pow-target-time")
        .map(_.getSeconds)
    val frontierBlockNumber: BigInt = BigInt(blockchainConfig.getString("frontier-block-number"))
    val homesteadBlockNumber: BigInt = BigInt(blockchainConfig.getString("homestead-block-number"))
    val eip106BlockNumber: BigInt = BigInt(blockchainConfig.getString("eip106-block-number"))
    val eip150BlockNumber: BigInt = BigInt(blockchainConfig.getString("eip150-block-number"))
    val eip155BlockNumber: BigInt = BigInt(blockchainConfig.getString("eip155-block-number"))
    val eip160BlockNumber: BigInt = BigInt(blockchainConfig.getString("eip160-block-number"))
    val eip161BlockNumber: BigInt = BigInt(blockchainConfig.getString("eip161-block-number"))
    val byzantiumBlockNumber: BigInt = BigInt(blockchainConfig.getString("byzantium-block-number"))
    val constantinopleBlockNumber: BigInt = BigInt(blockchainConfig.getString("constantinople-block-number"))
    val istanbulBlockNumber: BigInt = BigInt(blockchainConfig.getString("istanbul-block-number"))

    val atlantisBlockNumber: BigInt = BigInt(blockchainConfig.getString("atlantis-block-number"))
    val aghartaBlockNumber: BigInt = BigInt(blockchainConfig.getString("agharta-block-number"))
    val phoenixBlockNumber: BigInt = BigInt(blockchainConfig.getString("phoenix-block-number"))
    val petersburgBlockNumber: BigInt = BigInt(blockchainConfig.getString("petersburg-block-number"))
    val maxCodeSize: Option[BigInt] = Try(BigInt(blockchainConfig.getString("max-code-size"))).toOption
    val difficultyBombPauseBlockNumber: BigInt = BigInt(
      blockchainConfig.getString("difficulty-bomb-pause-block-number")
    )
    val difficultyBombContinueBlockNumber: BigInt = BigInt(
      blockchainConfig.getString("difficulty-bomb-continue-block-number")
    )
    val difficultyBombRemovalBlockNumber: BigInt = BigInt(
      blockchainConfig.getString("difficulty-bomb-removal-block-number")
    )
    val customGenesisFileOpt: Option[String] = Try(blockchainConfig.getString("custom-genesis-file")).toOption
    val customGenesisJsonOpt: Option[String] = Try(
      blockchainConfig.getObject("custom-genesis-file").render(ConfigRenderOptions.concise())
    ).toOption

    val daoForkConfig = Try(blockchainConfig.getConfig("dao")).toOption.map(DaoForkConfig(_))
    val accountStartNonce: UInt256 = UInt256(BigInt(blockchainConfig.getString("account-start-nonce")))

    val chainId: ChainId =
      val s = blockchainConfig.getString("chain-id")
      ChainId(parseHexOrDecNumber(s))

    val networkId: Long = Try(blockchainConfig.getLong("network-id")).getOrElse {
      Try(BigInt(blockchainConfig.getString("network-id")).toLong).getOrElse(1L)
    }

    val monetaryPolicyConfig = MonetaryPolicyConfig(blockchainConfig.getConfig("monetary-policy"))

    val ethCompatibleStorage: Boolean = blockchainConfig.getBoolean("eth-compatible-storage")

    val bootstrapNodes: Set[String] = blockchainConfig.getStringList("bootstrap-nodes").asScala.toSet
    val dnsDiscoveryDomains: Seq[String] = ConfigUtils
      .getOptionalValue(blockchainConfig, _.getStringList, "dns-discovery-domains")
      .map(_.asScala.toSeq)
      .getOrElse(Seq.empty)
    val allowedMinersPublicKeys = readPubKeySet(blockchainConfig, "allowed-miners")

    val ecip1099BlockNumber: BigInt = BigInt(blockchainConfig.getString("ecip1099-block-number"))
    val muirGlacierBlockNumber: BigInt = BigInt(blockchainConfig.getString("muir-glacier-block-number"))
    val magnetoBlockNumber: BigInt = BigInt(blockchainConfig.getString("magneto-block-number"))
    val berlinBlockNumber: BigInt = BigInt(blockchainConfig.getString("berlin-block-number"))
    val mystiqueBlockNumber: BigInt = BigInt(blockchainConfig.getString("mystique-block-number"))
    val spiralBlockNumber: BigInt = BigInt(blockchainConfig.getString("spiral-block-number"))
    val spiralGasTarget: Option[BigInt] =
      Try(BigInt(blockchainConfig.getString("spiral-gas-target"))).toOption
    // Absent key → None → no one-shot gas-limit scaling at the fork block (ETC default).
    val olympiaGasLimitElasticity: Option[Int] =
      Try(blockchainConfig.getInt("olympia-gas-limit-elasticity")).toOption

    val treasuryAddress: Address =
      Try(Address(blockchainConfig.getString("treasury-address"))).getOrElse(Address(0))

    val baseFeeFloor: BigInt =
      Try(BigInt(blockchainConfig.getString("base-fee-floor"))).getOrElse(BigInt(0))

    val minTip: BigInt =
      Try(BigInt(blockchainConfig.getString("min-tip"))).getOrElse(BigInt(1))

    val networkType: NetworkType =
      Try(NetworkType.fromString(blockchainConfig.getString("network-type"))).getOrElse(NetworkType.ETC)

    // London on ETH-family chains (spec 032 FR-008); refuses a scheduled Olympia on ETC. See readLondonBlockNumber.
    val londonBlockNumber = readLondonBlockNumber(blockchainConfig, networkType)

    // Absent key → Long.MaxValue sentinel → filtered out of the fork-id chain. ETH-family only (B-1317).
    val arrowGlacierBlockNumber = readEthOnlyBlockFork(blockchainConfig, "arrow-glacier-block-number", networkType)
    val grayGlacierBlockNumber = readEthOnlyBlockFork(blockchainConfig, "gray-glacier-block-number", networkType)
    val mergeNetsplitBlockNumber = readEthOnlyBlockFork(blockchainConfig, "merge-netsplit-block-number", networkType)

    // A negative terminal TD fails here, outside the Try (#1654): it is a uint256 (EIP-3675), and
    // HeadChainWeight.posFromGenesis would read one as "PoS from genesis" on any chain.
    val terminalTotalDifficulty: Option[BigInt] =
      Try(BigInt(blockchainConfig.getString("terminal-total-difficulty"))).toOption.map { ttd =>
        if ttd < 0 then
          throw new IllegalArgumentException(
            s"terminal-total-difficulty = $ttd: a terminal total difficulty cannot be negative (EIP-3675: a uint256)"
          )
        ttd
      }

    val depositContractAddress: Option[Address] =
      Try(Address(blockchainConfig.getString("deposit-contract-address"))).toOption

    // EIP-8483: an absent key takes the default; a declared one that is not a 20-byte address refuses to start, since a
    // wrong system-call target makes every Bogotá block invalid (SYSTEM_CONTRACT_EMPTY).
    def readPredeployAddress(key: String): Option[Address] =
      Option.when(blockchainConfig.hasPath(key))(blockchainConfig.getString(key).trim).map { raw =>
        val hex = raw.stripPrefix("0x").stripPrefix("0X")
        if hex.length != 40 || !hex.forall(c => Character.digit(c, 16) >= 0) then
          throw new IllegalArgumentException(s"$key = \"$raw\": not a 20-byte hex address")
        Address("0x" + hex)
      }
    val validatorPqRegistrationAddress: Option[Address] =
      readPredeployAddress("validator-pq-registration-request-predeploy-address")
    val builderPqRegistrationAddress: Option[Address] =
      readPredeployAddress("builder-pq-registration-request-predeploy-address")

    val gasPriceOracleDefault: Option[BigInt] =
      Option.when(blockchainConfig.hasPath("gpo-default-price"))(
        BigInt(blockchainConfig.getString("gpo-default-price"))
      )

    val readyMaxHeadAge: Option[scala.concurrent.duration.FiniteDuration] =
      Option.when(blockchainConfig.hasPath("ready-max-head-age")) {
        val age = blockchainConfig.getDuration("ready-max-head-age")
        if age.isNegative then throw new IllegalArgumentException(s"ready-max-head-age = $age: must not be negative")
        scala.concurrent.duration.FiniteDuration(age.toMillis, scala.concurrent.duration.MILLISECONDS)
      }

    val checkpointExpectedBlockHash: Option[ByteString] =
      Option
        .when(blockchainConfig.hasPath("checkpoint-expected-block-hash"))(
          blockchainConfig.getString("checkpoint-expected-block-hash").trim
        )
        .filter(_.nonEmpty)
        .map(BlockchainConfig.parseBlockHash("checkpoint-expected-block-hash", _))

    val forkTimestamps: ForkTimestamps = ForkTimestamps(
      shanghaiTimestamp = readForkTimestamp(blockchainConfig, "shanghai-timestamp"),
      cancunTimestamp = readForkTimestamp(blockchainConfig, "cancun-timestamp"),
      pragueTimestamp = readForkTimestamp(blockchainConfig, "prague-timestamp"),
      osakaTimestamp = readForkTimestamp(blockchainConfig, "osaka-timestamp"),
      amsterdamTimestamp = readForkTimestamp(blockchainConfig, "amsterdam-timestamp"),
      bogotaTimestamp = readForkTimestamp(blockchainConfig, "bogota-timestamp"),
      bpo1Timestamp = readForkTimestamp(blockchainConfig, "bpo1-timestamp"),
      bpo2Timestamp = readForkTimestamp(blockchainConfig, "bpo2-timestamp"),
      bpo3Timestamp = readForkTimestamp(blockchainConfig, "bpo3-timestamp"),
      bpo4Timestamp = readForkTimestamp(blockchainConfig, "bpo4-timestamp"),
      bpo5Timestamp = readForkTimestamp(blockchainConfig, "bpo5-timestamp")
    )

    // Bogotá (spec 032 FR-012) is built on Amsterdam: go-ethereum's `newBogotaInstructionSet` starts from Amsterdam's,
    // and fukuii's Amsterdam rules (header shape, block access list, gas model) are gated on `isAmsterdamTimestamp`.
    // A chain with Bogotá but no Amsterdam would run Bogotá's EVM on pre-Amsterdam blocks, a rule set no network has.
    // go-ethereum's CheckConfigForkOrder lets the optional Amsterdam be skipped; fukuii refuses to start instead. The
    // order amsterdam <= bogota is checked with the other timestamp forks in BlobSchedule.validate.
    (forkTimestamps.bogotaTimestamp, forkTimestamps.amsterdamTimestamp) match
      case (Some(bogota), None) =>
        throw new IllegalArgumentException(
          s"bogota-timestamp = $bogota is declared without amsterdam-timestamp: Bogota (Hegota) is built on " +
            "Amsterdam, declare amsterdam-timestamp at or before it"
        )
      case _ => ()

    // Throws BlobSchedule.InvalidBlobSchedule on a schedule fukuii would mis-execute (missing entry for a declared
    // blob fork, max < target, zero fraction, unordered blob-fork timestamps, a BPO fork beyond bpo5).
    val blobSchedule: BlobSchedule = BlobSchedule.fromConfig(blockchainConfig, forkTimestamps)

    val messConfig: MESSConfig = Try {
      val messConf = blockchainConfig.getConfig("mess")
      MESSConfig(
        enabled = Try(messConf.getBoolean("enabled")).getOrElse(false),
        activationBlock = Try(BigInt(messConf.getString("ecbp1100-block-number"))).toOption,
        deactivationBlock = Try(BigInt(messConf.getString("ecbp1100-deactivate-block-number"))).toOption,
        // Only the explicit key (spec 032 Q3: no fork reactivates MESS). It used to fall back to olympia-block-number.
        reactivationBlock = Try(BigInt(messConf.getString("ecbp1100-reactivate-block-number"))).toOption
      )
    }.getOrElse(MESSConfig())

    val config = BlockchainConfig(
      powTargetTime = powTargetTime,
      forkBlockNumbers = ForkBlockNumbers(
        frontierBlockNumber = frontierBlockNumber,
        homesteadBlockNumber = homesteadBlockNumber,
        eip106BlockNumber = eip106BlockNumber,
        eip150BlockNumber = eip150BlockNumber,
        eip155BlockNumber = eip155BlockNumber,
        eip160BlockNumber = eip160BlockNumber,
        eip161BlockNumber = eip161BlockNumber,
        difficultyBombPauseBlockNumber = difficultyBombPauseBlockNumber,
        difficultyBombContinueBlockNumber = difficultyBombContinueBlockNumber,
        difficultyBombRemovalBlockNumber = difficultyBombRemovalBlockNumber,
        byzantiumBlockNumber = byzantiumBlockNumber,
        constantinopleBlockNumber = constantinopleBlockNumber,
        istanbulBlockNumber = istanbulBlockNumber,
        atlantisBlockNumber = atlantisBlockNumber,
        aghartaBlockNumber = aghartaBlockNumber,
        phoenixBlockNumber = phoenixBlockNumber,
        petersburgBlockNumber = petersburgBlockNumber,
        ecip1099BlockNumber = ecip1099BlockNumber,
        muirGlacierBlockNumber = muirGlacierBlockNumber,
        magnetoBlockNumber = magnetoBlockNumber,
        berlinBlockNumber = berlinBlockNumber,
        mystiqueBlockNumber = mystiqueBlockNumber,
        spiralBlockNumber = spiralBlockNumber,
        mergeNetsplitBlockNumber = mergeNetsplitBlockNumber,
        arrowGlacierBlockNumber = arrowGlacierBlockNumber,
        grayGlacierBlockNumber = grayGlacierBlockNumber,
        londonBlockNumber = londonBlockNumber,
        spiralGasTarget = spiralGasTarget,
        olympiaGasLimitElasticity = olympiaGasLimitElasticity
      ),
      maxCodeSize = maxCodeSize,
      customGenesisFileOpt = customGenesisFileOpt,
      customGenesisJsonOpt = customGenesisJsonOpt,
      daoForkConfig = daoForkConfig,
      accountStartNonce = accountStartNonce,
      chainId = chainId,
      networkId = networkId,
      monetaryPolicyConfig = monetaryPolicyConfig,
      ethCompatibleStorage = ethCompatibleStorage,
      bootstrapNodes = bootstrapNodes,
      dnsDiscoveryDomains = dnsDiscoveryDomains,
      allowedMinersPublicKeys = allowedMinersPublicKeys,
      messConfig = messConfig,
      treasuryAddress = treasuryAddress,
      baseFeeFloor = baseFeeFloor,
      minTip = minTip,
      networkType = networkType,
      terminalTotalDifficulty = terminalTotalDifficulty,
      depositContractAddress = depositContractAddress,
      validatorPqRegistrationAddress = validatorPqRegistrationAddress,
      builderPqRegistrationAddress = builderPqRegistrationAddress,
      forkTimestamps = forkTimestamps,
      gasPriceOracleDefault = gasPriceOracleDefault,
      readyMaxHeadAge = readyMaxHeadAge,
      blobSchedule = blobSchedule,
      checkpointExpectedBlockHash = checkpointExpectedBlockHash,
      historyPoints = readHistoryPoints(blockchainConfig),
      etcForkSchedule = EtcForkSchedule.fromConfig(blockchainConfig, networkType)
    )
    // go-ethereum CheckConfigForkOrder (B-705, B-720). After the blob schedule, which already orders Cancun onwards and
    // keeps its InvalidBlobSchedule refusals; this adds the block forks, London and Shanghai. ETH-family only: ETC's
    // ladder and fork names are its own, its forks after Spiral are scheduled in etcForkSchedule, and London is never
    // scheduled on ETC.
    if networkType == NetworkType.ETH then
      checkEthForkOrder(config.forkBlockNumbers, daoForkConfig.map(_.forkBlockNumber), forkTimestamps)
    config
  // scalastyle:on method.length

  /** The chain conf's `history-cutoffs` (spec 018 C9 decision 1, F-W1): per name a `hash`, and a `number` that, where
    * the chain has a fork key for the name (`<name>-block-number`, `spiral-block-number` on ETC and Mordor), is read
    * from it so the two cannot drift; a `number` written beside such a key must equal it. On ETH, where forks activate
    * by timestamp, the number is written beside the hash. A name outside the known points, a missing number, block 0 or
    * a malformed hash is a configuration error.
    */
  private def readHistoryPoints(blockchainConfig: TypesafeConfig): Map[String, HistoryPoint] =
    val key = "history-cutoffs"
    if !blockchainConfig.hasPath(key) then Map.empty
    else
      val block = blockchainConfig.getConfig(key)
      block
        .root()
        .keySet()
        .asScala
        .toSeq
        .sorted
        .map { name =>
          val at = s"$key.$name"
          require(
            HistoryPoint.Names.contains(name),
            s"$at: '$name' is not a history point (known: ${HistoryPoint.Names.mkString(", ")})"
          )
          val point = block.getConfig(name)
          val written = Try(BigInt(point.getString("number"))).toOption
          val forkKey = s"$name-block-number"
          val fromFork = Try(BigInt(blockchainConfig.getString(forkKey))).toOption
          val number = (written, fromFork) match
            case (Some(w), Some(f)) =>
              require(w == f, s"$at.number is $w, but $forkKey is $f: a point's number is its fork's block")
              w
            case (Some(w), None) => w
            case (None, Some(f)) => f
            case (None, None) =>
              throw new IllegalArgumentException(s"$at has no number and this chain has no $forkKey")
          require(number >= 1, s"$at.number must be above the genesis block, found $number")
          name -> HistoryPoint(number, parseBlockHash(s"$at.hash", point.getString("hash")))
        }
        .toMap

  /** An ETH fork timestamp key (`shanghai-timestamp` .. `bpo5-timestamp`): `None` when absent or `null` (unscheduled),
    * else a non-negative integer up to Long.MaxValue. A value present but unparsable, negative or wider throws
    * IllegalArgumentException naming the key (B-709); it used to read as unscheduled, dropping the fork from the node's
    * rules and fork id while its peers kept it. The ETC fork keys read through the same parser
    * ([[EtcForkSchedule.readNumber]]).
    */
  def readForkTimestamp(chainConfig: TypesafeConfig, key: String): Option[Long] =
    EtcForkSchedule.readNumber(chainConfig, key).map { value =>
      require(value <= Long.MaxValue, s"$key must be at most ${Long.MaxValue}, found $value")
      value.toLong
    }

  /** A 32-byte block hash written as hex, with or without `0x`; anything else is a configuration error. */
  def parseBlockHash(key: String, raw: String): ByteString =
    val digits = raw.stripPrefix("0x").stripPrefix("0X")
    require(
      digits.length == 64 && digits.forall(Character.digit(_, 16) >= 0),
      s"$key must be a 32-byte block hash in hex, found '$raw'"
    )
    ByteString(Hex.decode(digits))

  private def readPubKeySet(blockchainConfig: TypesafeConfig, path: String): Set[ByteString] =
    val keys: Seq[String] = ConfigUtils
      .getOptionalValue(blockchainConfig, _.getStringList, path)
      .map(_.asScala.toSeq)
      .getOrElse(Nil)
    keys.map(ByteStringUtils.string2hash).toSet
