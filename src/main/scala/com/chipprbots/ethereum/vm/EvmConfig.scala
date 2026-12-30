package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum

import com.chipprbots.ethereum.domain.AccessListItem
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm

import EvmConfig.*

// scalastyle:off magic.number
object EvmConfig:

  type EvmConfigBuilder = BlockchainConfigForEvm => EvmConfig

  val MaxCallDepth: Int = 1024

  val MaxMemory: UInt256 = UInt256(
    Int.MaxValue
  ) /* used to artificially limit memory usage by incurring maximum gas cost */

  /** The memory-cost out-of-gas sentinel, exactly 2^255 - 1 (spec 021 P15, F01): what `calcMemCost` charges when the
    * memory needed exceeds [[MaxMemory]]. Formerly `UInt256.MaxValue / 2`; `/` is retired (spec 021 D1, T032).
    */
  val MemCostSentinel: UInt256 = UInt256.MaxValue.div(UInt256.Two)

  /** [[MemCostSentinel]] as the `BigInt` `calcMemCost` returns, computed once (spec 021 RP-3, forge C9). */
  private[vm] val MemCostSentinelBigInt: BigInt = MemCostSentinel.toBigInt

  /** [[MaxMemory]] as a `Long`, for `calcMemCost`'s sum. */
  private val MaxMemoryLong: Long = MaxMemory.toLong

  /** returns the evm config that should be used for given block
    */
  def forBlock(blockNumber: BigInt, blockchainConfig: BlockchainConfig): EvmConfig =
    forBlock(blockNumber, BlockchainConfigForEvm(blockchainConfig))

  /** The EVM config of the block with this number and timestamp: the one every execution path builds.
    *
    * The block-number ladder first (the `forBlock` without a timestamp), then the ETH timestamp overlays, then on an
    * ETC chain the overlays of its scheduled forks (spec 032 FR-006). The ETH overlays are inert on ETC, whose chain
    * confs declare no fork timestamp (ChainConfigMatrixSpec).
    */
  def forBlock(blockNumber: BigInt, timestamp: Timestamp, blockchainConfig: BlockchainConfig): EvmConfig =
    val config = ethTimestampOverlays(forBlock(blockNumber, blockchainConfig), timestamp, blockchainConfig)
    if blockchainConfig.networkType == NetworkType.ETC then
      etcForkOverlays(config, blockNumber, timestamp, blockchainConfig.etcForkSchedule)
    else config

  /** ETC after Spiral (spec 032 FR-006, B-760): the ladder's config (Spiral, the last ETC block fork), then Wasp's
    * overlay if Wasp is active, then Stinger's. Each is applied when the block's own (number, timestamp) reaches its
    * activation; Stinger is never active without Wasp ([[EtcForkSchedule.isStingerActive]]).
    */
  private[vm] def etcForkOverlays(
      config: EvmConfig,
      blockNumber: BigInt,
      timestamp: Timestamp,
      schedule: EtcForkSchedule
  ): EvmConfig =
    val afterWasp = if schedule.isWaspActive(blockNumber, timestamp) then WaspOverlay(config) else config
    if schedule.isStingerActive(blockNumber, timestamp) then StingerOverlay(afterWasp) else afterWasp

  /** Wasp, its EVM part, as the ECIPs PR #592 Wasp Meta draft (efbf20d) lists it (B-924):
    *   - TLOAD/TSTORE (EIP-1153) and MCOPY (EIP-5656) in the opcode table; SELFDESTRUCT only in the creating
    *     transaction (EIP-6780);
    *   - EIP-7702's delegation rules (`eip7702Enabled`: calls, EXTCODE* and the authorization's code read follow a
    *     delegation designator), the same flag the Prague overlay sets on ETH. Type-4 admission follows
    *     `BlockchainConfig.isEip7702Active`; authorization processing is driven by the transaction type.
    *
    * The fee market (EIP-1559 with the base fee pinned to 0, the Zero Base Fee ECIP) is not the EVM's: the header
    * field, type-2 admission and the fee payment follow `BlockchainConfig.isFeeMarketActive`.
    *
    * Deferred by the draft to a later fork, and so NOT here: BASEFEE (EIP-3198; 0x48 stays an invalid opcode, so a
    * contract that reads `block.basefee` reverts, although the header carries a base fee of 0), CLZ (EIP-7939),
    * BLS12-381 (EIP-2537), P256VERIFY (EIP-7951) and the MODEXP bound and repricing (EIP-7823, EIP-7883: MODEXP keeps
    * its EIP-2565 pricing). B-760's Wasp carried all six; they stay implemented, behind their flags, for that fork.
    *
    * No fee schedule change: none of these reprices an existing operation.
    */
  val WaspOverlay: EvmConfig => EvmConfig = config =>
    config.copy(
      opCodeList = withEtcOpCodes(config.opCodeList, WaspOverlayOps),
      eip6780Enabled = true,
      eip7702Enabled = true
    )

  /** Wasp's opcodes: EIP-1153 and EIP-5656. */
  private val WaspOverlayOps: List[OpCode] = List(TLOAD, TSTORE, MCOPY)

  /** `base` with `ops` added, as a table built once where the base is Spiral's: the config is built for every
    * transaction, and an opcode table is not cheap to build. Any other base (a devnet that activates Wasp before
    * Spiral) gets a table built on the spot.
    */
  private def withEtcOpCodes(base: OpCodeList, ops: List[OpCode]): OpCodeList =
    if ops.forall(op => base.opCodeFor(op.code).contains(op)) then base
    else if (base eq SpiralOpCodes) && (ops eq WaspOverlayOps) then WaspOpCodes
    // General case: `OpCodeList` builds its byte table with `toMap`, so on a byte both lists define the later entry,
    // the BASE table's, wins: an overlay opcode cannot replace one the base already maps at that byte. Reached only
    // when Wasp is active on a pre-Spiral table (a schedule placing it before Spiral). No pre-Spiral table maps
    // 0x5c-0x5e (TLOAD, TSTORE, MCOPY), so nothing is shadowed. Review N5.
    else OpCodeList(ops.filterNot(op => base.opCodeFor(op.code).contains(op)) ++ base.opCodes)

  /** Stinger (B-760), its EVM part: empty. EIP-7623's floor and EIP-7825's cap are transaction rules, gated by
    * `BlockchainConfig.isEip7623Active` and `isEip7825Active`. The ETC profile of EIP-8141 adds its rules here (T086,
    * B-761).
    */
  val StingerOverlay: EvmConfig => EvmConfig = identity

  /** The ETH forks activated by timestamp (post-merge), applied in fork order over the block-number ladder's config. */
  private def ethTimestampOverlays(
      ladder: EvmConfig,
      timestamp: Timestamp,
      blockchainConfig: BlockchainConfig
  ): EvmConfig =
    var config = ladder
    // Apply timestamp-based fork upgrades for ETH chains
    if blockchainConfig.isShanghaiTimestamp(timestamp) then
      config = config.copy(
        opCodeList = ShanghaiOpCodes, // London + PUSH0 (EIP-3855); NOT SpiralOpCodes, which lacks BASEFEE
        eip3651Enabled = true, // Warm COINBASE
        eip3860Enabled = true // Initcode metering
      )
    if blockchainConfig.isCancunTimestamp(timestamp) then
      config = config.copy(
        // Adds TSTORE/TLOAD/MCOPY/BLOBHASH/BLOBBASEFEE, and not CLZ (EIP-7939), which is Osaka-only: the table once
        // borrowed here carried it, and hive consume-engine test_all_opcodes measured the leak at -49,898 gas.
        opCodeList = CancunOpCodes,
        feeSchedule = new FeeSchedule.OlympiaFeeSchedule,
        eip6780Enabled = true, // SELFDESTRUCT restriction
        eip4844PrecompileEnabled = true // KZG point evaluation at 0x0a
      )
    if blockchainConfig.isPragueTimestamp(timestamp) then
      config = config.copy(
        feeSchedule = new FeeSchedule.PragueFeeSchedule, // EIP-7623: increased calldata costs
        eip7702Enabled = true, // EIP-7702: delegation designators are followed
        eip4844PrecompileEnabled = true, // the Prague precompile set contains Cancun's
        eip2537Enabled = true // BLS12-381 precompiles 0x0b-0x11
      )
    if blockchainConfig.isOsakaTimestamp(timestamp) then
      config = config.copy(
        feeSchedule = new FeeSchedule.OsakaFeeSchedule,
        opCodeList = OsakaOpCodes, // EIP-7939: CLZ opcode
        // The Osaka precompile set is Prague's plus P256VERIFY, whatever the Cancun and Prague timestamps say: the
        // precompile dispatch picked `osakaContracts` first before these flags existed (spec 032 slice 3).
        eip4844PrecompileEnabled = true,
        eip2537Enabled = true,
        eip7951Enabled = true, // P256VERIFY at 0x100
        eip7823Enabled = true, // MODEXP input bounds
        eip7883Enabled = true // MODEXP gas increase
      )
    // Amsterdam (ETH-family only). Gated on a timestamp that no ETC-family config declares, so this
    // branch is unreachable on ETC/Mordor/Gorgoroth — asserted by ChainConfigMatrixSpec against the
    // SHIPPED config files, not left to convention.
    //
    // Opcodes: EIP-7843 SLOTNUM and EIP-8024 DUPN/SWAPN/EXCHANGE (AmsterdamOpCodes, the only table that
    // holds them). The rest is the gas model: EIP-8038 access/write repricing (fee schedule), EIP-8037
    // state-gas metering, EIP-2780 intrinsic decomposition, EIP-7778 block accounting, EIP-7708 transfer
    // logs and EIP-7954 size limits — each behind its own flag (spec 032 FR-009), all set here.
    if blockchainConfig.isAmsterdamTimestamp(timestamp) then
      config = config
        .copy(feeSchedule = new FeeSchedule.AmsterdamFeeSchedule, opCodeList = AmsterdamOpCodes)
        .withAmsterdamEips
    // Bogotá, Hegotá's execution-layer fork (ETH-family only, spec 032 FR-012). No shipped config
    // declares `bogota-timestamp` (spec 033 T009; a devnet branch or custom chain conf may). Its rules are Amsterdam's until EIP-8141 (slice 8),
    // as go-ethereum's `newBogotaInstructionSet` is `newAmsterdamInstructionSet` (core/vm/jump_table.go, master
    // 91bc0a9). A chain conf that declares Bogotá declares Amsterdam at or before it (BlockchainConfig refuses
    // otherwise), so on any loaded chain this overlay restates the Amsterdam one above; EIP-8141, EIP-8151 (spec 033
    // T019) and EIP-7851 (T018: the `0xef0101` indicator and SETSELFDELEGATE, which is in `BogotaOpCodes`) add their
    // rules here.
    if blockchainConfig.isBogotaTimestamp(timestamp) then
      config = config
        .copy(feeSchedule = new FeeSchedule.AmsterdamFeeSchedule, opCodeList = BogotaOpCodes)
        .withAmsterdamEips
        .copy(eip8141Enabled = true, eip8151Enabled = true, eip7851Enabled = true, eip4758Enabled = true)
    config

  /** returns the evm config that should be used for given block
    */
  def forBlock(blockNumber: BigInt, blockchainConfig: BlockchainConfigForEvm): EvmConfig =
    // Slot 17 is ETH London (EIP-1559/3198/3529/3541 only) at `london-block-number`, on an ETH-family chain only (spec
    // 032 FR-008, T023). ETC's ladder ends at Spiral: its later forks (Wasp, Stinger) are overlays on
    // the (number, timestamp) `forBlock`, and Olympia, which held this slot on ETC at `olympia-block-number`, is retired
    // (slice 6). No shipped ETC conf scheduled Olympia, so every ETC block gets the config it got before. Before
    // FR-008 the slot was inferred from `spiralBlockNumber > olympiaBlockNumber`; an ETH-family chain with London
    // unscheduled (hive's pre-London simulators, where London and Spiral share the 10^18 sentinel) got Olympia's
    // builder at that sentinel and now gets London's; only a `forBlock` at the sentinel itself sees it (the pool's
    // stateless-filter coordinate, SignedTransaction.admissionRules).
    val feeMarketFork: List[(BigInt, Int, EvmConfigBuilder)] =
      if blockchainConfig.isEthereum then List((blockchainConfig.londonBlockNumber, 17, LondonConfigBuilder))
      else Nil

    val transitionBlockToConfigWithPriorityMapping: List[(BigInt, Int, EvmConfigBuilder)] = List(
      (blockchainConfig.frontierBlockNumber, 1, FrontierConfigBuilder),
      (blockchainConfig.homesteadBlockNumber, 2, HomesteadConfigBuilder),
      (blockchainConfig.eip150BlockNumber, 3, PostEIP150ConfigBuilder),
      (blockchainConfig.eip160BlockNumber, 4, PostEIP160ConfigBuilder),
      (blockchainConfig.eip161BlockNumber, 5, PostEIP161ConfigBuilder),
      (blockchainConfig.byzantiumBlockNumber, 6, ByzantiumConfigBuilder),
      // ETC forks may intentionally share the same activation height as their ETH counterparts.
      // In that case we must prefer the ETC config, otherwise gas accounting/opcodes can diverge.
      (blockchainConfig.atlantisBlockNumber, 7, AtlantisConfigBuilder),
      (blockchainConfig.constantinopleBlockNumber, 8, ConstantinopleConfigBuilder),
      (blockchainConfig.aghartaBlockNumber, 9, AghartaConfigBuilder),
      (blockchainConfig.petersburgBlockNumber, 10, PetersburgConfigBuilder),
      (blockchainConfig.istanbulBlockNumber, 11, IstanbulConfigBuilder),
      (blockchainConfig.phoenixBlockNumber, 12, PhoenixConfigBuilder),
      (blockchainConfig.magnetoBlockNumber, 13, MagnetoConfigBuilder),
      (blockchainConfig.berlinBlockNumber, 14, BerlinConfigBuilder),
      (blockchainConfig.mystiqueBlockNumber, 15, MystiqueConfigBuilder),
      (blockchainConfig.spiralBlockNumber, 16, SpiralConfigBuilder)
    ) ++ feeMarketFork

    // highest transition block that is less/equal to `blockNumber`
    val evmConfigBuilder = transitionBlockToConfigWithPriorityMapping
      .filterNot { case (number, _, _) => number > blockNumber }
      .maxBy { case (number, priority, _) => (number, priority) }
      ._3

    evmConfigBuilder(blockchainConfig)

  val FrontierOpCodes: OpCodeList = OpCodeList(OpCodes.FrontierOpCodes)
  val HomesteadOpCodes: OpCodeList = OpCodeList(OpCodes.HomesteadOpCodes)
  val ByzantiumOpCodes: OpCodeList = OpCodeList(OpCodes.ByzantiumOpCodes)
  val AtlantisOpCodes = ByzantiumOpCodes
  val ConstantinopleOpCodes: OpCodeList = OpCodeList(OpCodes.ConstantinopleOpCodes)
  val AghartaOpCodes = ConstantinopleOpCodes
  val PhoenixOpCodes: OpCodeList = OpCodeList(OpCodes.PhoenixOpCodes)
  val MagnetoOpCodes: OpCodeList = PhoenixOpCodes
  val SpiralOpCodes: OpCodeList = OpCodeList(OpCodes.SpiralOpCodes)
  // Wasp's table on Spiral (B-924): TLOAD, TSTORE and MCOPY over Spiral.
  val WaspOpCodes: OpCodeList = OpCodeList(OpCodes.WaspOpCodes)
  // ETH-only tables — see OpCodes.LondonOpCodes for why none of these is reachable on ETC.
  val LondonOpCodes: OpCodeList = OpCodeList(OpCodes.LondonOpCodes)
  val ShanghaiOpCodes: OpCodeList = OpCodeList(OpCodes.ShanghaiOpCodes)
  val CancunOpCodes: OpCodeList = OpCodeList(OpCodes.CancunOpCodes)
  val OsakaOpCodes: OpCodeList = OpCodeList(OpCodes.OsakaOpCodes)
  val AmsterdamOpCodes: OpCodeList = OpCodeList(OpCodes.AmsterdamOpCodes)
  val BogotaOpCodes: OpCodeList = OpCodeList(OpCodes.BogotaOpCodes)

  val FrontierConfigBuilder: EvmConfigBuilder = config =>
    EvmConfig(
      blockchainConfig = config,
      feeSchedule = new FeeSchedule.FrontierFeeSchedule,
      opCodeList = FrontierOpCodes,
      exceptionalFailedCodeDeposit = false,
      subGasCapDivisor = None,
      chargeSelfDestructForNewAccount = false,
      traceInternalTransactions = false
    )

  val HomesteadConfigBuilder: EvmConfigBuilder = config =>
    EvmConfig(
      blockchainConfig = config,
      feeSchedule = new FeeSchedule.HomesteadFeeSchedule,
      opCodeList = HomesteadOpCodes,
      exceptionalFailedCodeDeposit = true,
      subGasCapDivisor = None,
      chargeSelfDestructForNewAccount = false,
      traceInternalTransactions = false
    )

  val PostEIP150ConfigBuilder: EvmConfigBuilder = config =>
    HomesteadConfigBuilder(config).copy(
      feeSchedule = new FeeSchedule.PostEIP150FeeSchedule,
      subGasCapDivisor = Some(64),
      chargeSelfDestructForNewAccount = true
    )

  val PostEIP160ConfigBuilder: EvmConfigBuilder = config =>
    PostEIP150ConfigBuilder(config).copy(feeSchedule = new FeeSchedule.PostEIP160FeeSchedule)

  val PostEIP161ConfigBuilder: EvmConfigBuilder = config => PostEIP160ConfigBuilder(config).copy(noEmptyAccounts = true)

  val ByzantiumConfigBuilder: EvmConfigBuilder = config =>
    PostEIP161ConfigBuilder(config).copy(
      feeSchedule = new FeeSchedule.ByzantiumFeeSchedule,
      opCodeList = ByzantiumOpCodes
    )

  val ConstantinopleConfigBuilder: EvmConfigBuilder = config =>
    ByzantiumConfigBuilder(config).copy(
      feeSchedule = new vm.FeeSchedule.ConstantionopleFeeSchedule,
      opCodeList = ConstantinopleOpCodes,
      eip1283Enabled = true // net gas metering for SSTORE; Constantinople only, Petersburg removed it (EIP-1716)
    )

  val PetersburgConfigBuilder: EvmConfigBuilder = config =>
    ConstantinopleConfigBuilder(config).copy(eip1283Enabled = false)

  val IstanbulConfigBuilder: EvmConfigBuilder = config => PhoenixConfigBuilder(config)

  // Ethereum classic forks only
  val AtlantisConfigBuilder: EvmConfigBuilder = config =>
    PostEIP160ConfigBuilder(config).copy(
      feeSchedule = new FeeSchedule.AtlantisFeeSchedule,
      opCodeList = AtlantisOpCodes,
      noEmptyAccounts = true
    )

  val AghartaConfigBuilder: EvmConfigBuilder = config =>
    AtlantisConfigBuilder(config).copy(
      feeSchedule = new vm.FeeSchedule.ConstantionopleFeeSchedule,
      opCodeList = AghartaOpCodes
    )

  val PhoenixConfigBuilder: EvmConfigBuilder = config =>
    AghartaConfigBuilder(config).copy(
      feeSchedule = new ethereum.vm.FeeSchedule.PhoenixFeeSchedule,
      opCodeList = PhoenixOpCodes,
      eip2200Enabled = true // Phoenix on ETC, Istanbul on ETH (IstanbulConfigBuilder is this builder)
    )

  val MagnetoConfigBuilder: EvmConfigBuilder = config =>
    PhoenixConfigBuilder(config).copy(
      feeSchedule = new ethereum.vm.FeeSchedule.MagnetoFeeSchedule,
      opCodeList = MagnetoOpCodes,
      eip2929Enabled = true // Magneto on ETC, Berlin on ETH (BerlinConfigBuilder is this builder)
    )

  val BerlinConfigBuilder: EvmConfigBuilder = MagnetoConfigBuilder

  val MystiqueConfigBuilder: EvmConfigBuilder = config =>
    MagnetoConfigBuilder(config).copy(
      feeSchedule = new ethereum.vm.FeeSchedule.MystiqueFeeSchedule,
      eip3541Enabled = true
    )

  val SpiralConfigBuilder: EvmConfigBuilder = config =>
    MystiqueConfigBuilder(config).copy(
      opCodeList = SpiralOpCodes,
      eip3651Enabled = true,
      eip3860Enabled = true,
      eip6049DeprecationEnabled = true
    )

  /** London-only config for ETH chains. Enables EIP-1559/3529/3541 without Shanghai+ EIPs. `forBlock` takes it at
    * `londonBlockNumber` on an ETH-family chain (spec 032 FR-008).
    */
  val LondonConfigBuilder: EvmConfigBuilder = config =>
    MagnetoConfigBuilder(config).copy(
      // EIP-3198 BASEFEE. MagnetoOpCodes (inherited above) is the ETC/Berlin table and has no 0x48; hive
      // consume-engine test_all_opcodes measured the omission at +15,002 gas on Paris and Shanghai.
      opCodeList = LondonOpCodes,
      feeSchedule = new ethereum.vm.FeeSchedule.MystiqueFeeSchedule, // EIP-3529 refund changes
      eip3541Enabled = true // EIP-3541: reject 0xEF contracts
    )

  case class OpCodeList(opCodes: List[OpCode]):
    val byteToOpCode: Map[Byte, OpCode] =
      opCodes.map(op => op.code -> op).toMap

    /** `byteToOpCode` as a 256-slot table indexed by the unsigned byte, holding the map's own lookup results: built
      * from the map, so the two cannot disagree. The interpreter looks an opcode up for every instruction it executes,
      * and there the map's hashing, boxing and fresh `Some` cost about as much as a simple instruction itself.
      */
    private val opCodeTable: Array[Option[OpCode]] =
      val table = Array.fill[Option[OpCode]](256)(None)
      byteToOpCode.foreach { case (byte, op) => table(byte & 0xff) = Some(op) }
      table

    /** `byteToOpCode.get(byte)`, without allocating. */
    def opCodeFor(byte: Byte): Option[OpCode] = opCodeTable(byte & 0xff)

case class EvmConfig(
    blockchainConfig: BlockchainConfigForEvm,
    feeSchedule: FeeSchedule,
    opCodeList: OpCodeList,
    exceptionalFailedCodeDeposit: Boolean,
    subGasCapDivisor: Option[Long],
    chargeSelfDestructForNewAccount: Boolean,
    traceInternalTransactions: Boolean,
    noEmptyAccounts: Boolean = false,
    eip3541Enabled: Boolean = false,
    eip3651Enabled: Boolean = false,
    eip3860Enabled: Boolean = false,
    eip6049DeprecationEnabled: Boolean = false,
    eip6780Enabled: Boolean = false,
    /** EIP-7702: code of the form 0xef0100 ++ address is a delegation designator — CALL-family and tx-level calls run
      * the target's code, warm the target and (CALL family) pay its access cost. Enabled at Prague on ETH (timestamp),
      * the fork that admits Type-4 transactions; on ETC at Wasp, by block or timestamp (B-760). Before that, such code
      * is ordinary bytecode: 0xEF is an undefined opcode, so executing it is an exceptional halt. That matters on ETC,
      * where a 23-byte 0xef0100 contract could be deployed before Mystique (EIP-3541); core-geth, which has no
      * EIP-7702, executes it as INVALID, and from Wasp on such a contract would read as a delegation.
      */
    eip7702Enabled: Boolean = false,
    // ── Per-EIP flags (spec 032 FR-009, slice 3) ──────────────────────────────────────────────────────────────
    // Each is set by the builder or overlay of the fork that carries the EIP, so EVM code asks the config which EIPs
    // are on instead of re-deriving a fork from the block number. ETH sets them from its block ladder and timestamp
    // overlays; ETC from its block ladder (to Spiral) and the Wasp / Stinger
    // overlays. The opcode EIPs (1153, 5656, 3198, 7939, 7843, 8024) are not fields: they are read off the opcode
    // table below, which is what decides them.
    /** EIP-1283 SSTORE net gas metering: ETH Constantinople only (Petersburg removed it). Never on ETC. */
    eip1283Enabled: Boolean = false,
    /** EIP-2200 SSTORE gas metering: ETC Phoenix, ETH Istanbul. */
    eip2200Enabled: Boolean = false,
    /** EIP-2929 cold/warm access costs: ETC Magneto, ETH Berlin. */
    eip2929Enabled: Boolean = false,
    /** EIP-4844's KZG point evaluation precompile (0x0a): ETH Cancun on. Never on ETC (ECIP-1121 defers 4844, B-548).
      */
    eip4844PrecompileEnabled: Boolean = false,
    /** EIP-2537 BLS12-381 precompiles (0x0b-0x11): ETH Prague. No ETC fork (Wasp defers it, B-924). */
    eip2537Enabled: Boolean = false,
    /** EIP-7951 P256VERIFY (0x100): ETH Osaka. No ETC fork (B-924). */
    eip7951Enabled: Boolean = false,
    /** EIP-7823 MODEXP operand bound (1024 bytes): ETH Osaka. No ETC fork (B-924). */
    eip7823Enabled: Boolean = false,
    /** EIP-7883 MODEXP repricing: ETH Osaka. No ETC fork (B-924). */
    eip7883Enabled: Boolean = false,
    // ── Amsterdam's execution EIPs (ETH Amsterdam; on ETC, the subset Stinger's EIP-8141 profile carries) ────────
    // One flag each, not one `amsterdamEnabled`: Stinger may reuse some (EIP-8037, 7976, 2780) and not others (EIP-7954,
    // 7981, SLOTNUM, EIP-8024), beacon § 3. The ETH Amsterdam and Bogotá overlays set all of them ([[withAmsterdamEips]]).
    /** EIP-2780: the flat 21,000 decomposed into named primitives, and the pre-execution state charges. */
    eip2780Enabled: Boolean = false,
    /** EIP-7708: value transfers (CALL, CREATE, SELFDESTRUCT, the transaction itself) emit a transfer log. */
    eip7708Enabled: Boolean = false,
    /** EIP-7778: block gas accounting without refunds (the block's execution dimension). */
    eip7778Enabled: Boolean = false,
    /** EIP-7928: block-level access lists. No EVM code reads it: the access list is built and checked by
      * `BlockExecution`, gated on the block (`BlockchainConfig.isAmsterdamTimestamp`) until slice 8 gives the block
      * gates per-EIP predicates; kept here so the flag set names every EIP of the fork.
      */
    eip7928Enabled: Boolean = false,
    /** EIP-7954: contract code limit 64 KiB, initcode limit 128 KiB. */
    eip7954Enabled: Boolean = false,
    /** EIP-7976: the calldata floor at 64 gas per byte (replaces EIP-7623's floor function). */
    eip7976Enabled: Boolean = false,
    /** EIP-7981: the access list's data cost, in intrinsic gas and in the floor. */
    eip7981Enabled: Boolean = false,
    /** EIP-8037: state-gas metering (the reservoir, CPSB, the state dimension of SSTORE, CREATE, new accounts, code
      * deposit) and the per-transaction gas cap TX_MAX_GAS_LIMIT.
      */
    eip8037Enabled: Boolean = false,
    /** EIP-8038: access and write repricing. Its constants are the Amsterdam fee schedule; the flag gates the two
      * charges outside it (EXTCODESIZE/EXTCODECOPY's code read, SELFDESTRUCT's ACCOUNT_WRITE).
      */
    eip8038Enabled: Boolean = false,
    /** EIP-8246: SELFDESTRUCT no longer burns a same-transaction contract's balance sent to itself. */
    eip8246Enabled: Boolean = false,
    /** EIP-8141 frame transactions (ETH Bogotá; spec 032 slice 8), pinned at 2a8d5a46 (spec 033 FR-018): type 0x06, the
      * frame opcodes, APPROVE, PROOF frames and the claim-only protocol verifiers. Set by the Bogotá overlay only.
      */
    eip8141Enabled: Boolean = false,
    /** Seam for EIP-7906 (spec 033): frame mode 4 (ASSERT). Off on every config; while off, mode 4 is invalid. */
    eip7906Enabled: Boolean = false,
    /** EIP-8151 (ETH Bogotá; spec 033 T019): ECRECOVER returns the recovered address only when its raw code is empty or
      * exactly an EIP-7702 delegation indicator, or when the account vouches for the input in its vouch storage
      * (EIP-8565, VOUCH); a successful recovery pays the account access and code read, and warms and records the
      * account (`EllipticCurveRecovery.run`). ECRECOVER is a state-reading precompile, so a STATICCALL to it halts in a
      * PROOF frame's pure context (`FrameOpCodes.pureForbids`). Set by the Bogotá overlay only.
      */
    eip8151Enabled: Boolean = false,
    /** EIP-7851 (ETH Bogotá; spec 033 T018), pinned at EIPs 3e077bf4 and execution-specs hegota-devnet-0 58942c65: an
      * ECDSA-disabled delegation `0xef0101 || address` is a delegation indicator for execution ([[delegationTarget]]),
      * an authority whose code is one authorizes nothing, its key sends no transaction, and SETSELFDELEGATE records a
      * pending indicator that the top-level frame writes when it ends successfully (`VM.run`). Set by the Bogotá
      * overlay only.
      */
    eip7851Enabled: Boolean = false,
    /** EIP-4758 (ETH Bogotá, execution-specs `sendall` at tests-hegota-devnet@v1.0.0): 0xff sends the balance and
      * halts, in every transaction type, and never deletes the account, not even one created in the same transaction.
      * Its gas and its transfer log are SELFDESTRUCT's at Amsterdam. Set by the Bogotá overlay only.
      */
    eip4758Enabled: Boolean = false
):

  import feeSchedule.*
  import EvmConfig.*

  def opCodes: List[OpCode] =
    opCodeList.opCodes

  def byteToOpCode: Map[Byte, OpCode] =
    opCodeList.byteToOpCode

  /** `byteToOpCode.get(byte)`, without allocating: see [[EvmConfig.OpCodeList.opCodeFor]]. */
  def opCodeFor(byte: Byte): Option[OpCode] =
    opCodeList.opCodeFor(byte)

  private def hasOpCode(op: OpCode): Boolean = opCodeList.opCodeFor(op.code).contains(op)

  /** Spec 039 S3 (contracts/live-pc-gas.md §8): the cost of each constant-cost stack-only instruction of THIS config,
    * as a 64-bit value indexed by the opcode byte, or `OpCode.NoConstCost` (negative) for every other byte.
    *
    * Built from this config's own resolved opcode table (`opCodeFor`, not the list, where a duplicate byte could
    * resolve differently) and its own fee schedule, so the values are the ones `calcGas` gives. A cost that is negative
    * or does not fit 64 bits has no entry, so it keeps what the `BigInt` path does with it: out of gas above 2^63 - 1,
    * and for a negative one whatever that path did (no shipped schedule has one).
    *
    * A plain `lazy val`: filled completely in a local array before any thread can read it, and never written again (a
    * reader that saw a zero would run an instruction for nothing). Lazy, because configs are built and copied far more
    * often than they execute code; a body member, so `copy` builds a fresh one and case-class equality ignores it.
    */
  private lazy val constGasTable: Array[Long] =
    val table = Array.fill(256)(OpCode.NoConstCost)
    var byte = 0
    while byte < 256 do
      opCodeList.opCodeFor(byte.toByte) match
        case Some(op) if op.constCostEligible =>
          val cost = op.baseGasFn(feeSchedule)
          if cost.signum >= 0 && cost.isValidLong then table(byte) = ProgramState.frameGas(cost)
        case _ => ()
      byte += 1
    table

  /** The constant cost of the instruction at `code`, or a negative value when it has none: see `constGasTable`. */
  private[vm] def constGas(code: Byte): Long = constGasTable(code & 0xff)

  /** The delegate an account's code names, if the code is a delegation indicator this fork recognises: `0xef0100 ||
    * address` (EIP-7702), and from EIP-7851 (`eip7851Enabled`) also `0xef0101 || address`. Whether EIP-7702 is active
    * at all stays with each caller, as it was. One Boolean test on top of the EIP-7702 parse, so a CALL on any other
    * fork pays nothing more.
    */
  def delegationTarget(code: ByteString): Option[Address] =
    if eip7851Enabled then SetCodeTransaction.parseAnyDelegation(code) else SetCodeTransaction.parseDelegation(code)

  /** Whether `code` is a delegation indicator this fork recognises; see [[delegationTarget]]. */
  def isDelegationIndicator(code: ByteString): Boolean =
    if eip7851Enabled then SetCodeTransaction.isAnyDelegation(code) else SetCodeTransaction.isDelegation(code)

  /** EIP-1153 TLOAD/TSTORE: in the opcode table (ETH Cancun, Wasp). */
  def eip1153Enabled: Boolean = hasOpCode(TLOAD) && hasOpCode(TSTORE)

  /** EIP-5656 MCOPY: in the opcode table (ETH Cancun, Wasp). */
  def eip5656Enabled: Boolean = hasOpCode(MCOPY)

  /** EIP-3198 BASEFEE: in the opcode table (ETH London; no ETC fork, B-924). */
  def eip3198Enabled: Boolean = hasOpCode(BASEFEE)

  /** EIP-8565 VOUCH: in the opcode table (ETH Bogotá; no ETC fork). */
  def eip8565Enabled: Boolean = hasOpCode(VOUCH)

  /** EIP-7939 CLZ: in the opcode table (ETH Osaka; no ETC fork, B-924). */
  def eip7939Enabled: Boolean = hasOpCode(CLZ)

  /** EIP-7843 SLOTNUM: in the opcode table (ETH Amsterdam). */
  def eip7843Enabled: Boolean = hasOpCode(SLOTNUM)

  /** EIP-8024 DUPN/SWAPN/EXCHANGE: in the opcode table (ETH Amsterdam). */
  def eip8024Enabled: Boolean = hasOpCode(DUPN) && hasOpCode(SWAPN) && hasOpCode(EXCHANGE)

  /** Every Amsterdam execution EIP flag on: what the single `amsterdamEnabled` field meant before spec 032 slice 3
    * split it (the opcode EIPs 7843 and 8024 are the table's, as they were). A derived alias for tests and diagnostics;
    * no consensus code reads it, each reads its EIP's flag.
    */
  def amsterdamEnabled: Boolean =
    eip2780Enabled && eip7708Enabled && eip7778Enabled && eip7928Enabled && eip7954Enabled && eip7976Enabled &&
      eip7981Enabled && eip8037Enabled && eip8038Enabled && eip8246Enabled

  /** This config with every Amsterdam execution EIP flag set. The opcode table (EIP-7843, EIP-8024) and the fee
    * schedule (EIP-8038's constants) are the caller's: the ETH Amsterdam and Bogotá overlays set both.
    */
  def withAmsterdamEips: EvmConfig =
    copy(
      eip2780Enabled = true,
      eip7708Enabled = true,
      eip7778Enabled = true,
      eip7928Enabled = true,
      eip7954Enabled = true,
      eip7976Enabled = true,
      eip7981Enabled = true,
      eip8037Enabled = true,
      eip8038Enabled = true,
      eip8246Enabled = true
    )

  /** Calculate gas cost of memory usage. Incur a blocking gas cost if memory usage exceeds reasonable limits.
    *
    * @param memSize
    *   current memory size in bytes
    * @param offset
    *   memory offset to be written/read
    * @param dataSize
    *   size of data to be written/read in bytes
    * @return
    *   gas cost
    */
  def calcMemCost(memSize: Long, offset: UInt256, dataSize: UInt256): BigInt =
    // Spec 021 S2 (RP-3, forge C9), in the order the BigInt form had: (1) size zero, on the whole word, needs no
    // memory; (2) an operand of 2^31 or more needs more than MaxMemory, decided by `isValidInt` on every limb (a
    // signed compare on w0 or a truncating `toInt` would read 2^63 or 2^32 as small, and a wrapping UInt256 `+`
    // turns (2^31, 2^256 - 2^31) into 0); (3) otherwise the sum fits a Long, and more than MaxMemory is the
    // sentinel; (4) no expansion costs 0; (5) else c(memNeeded) - c(memSize). The sentinel is a value (P15, F01).
    if !dataSize.isZero && (!offset.isValidInt || !dataSize.isValidInt) then MemCostSentinelBigInt
    else
      val memNeeded: Long = if dataSize.isZero then 0L else offset.toLong + dataSize.toLong
      if memNeeded > MaxMemoryLong then MemCostSentinelBigInt
      else if memNeeded <= memSize then 0
      else memCostOf(memNeeded) - memCostOf(memSize)

  /** See YP H.1 (222): G_memory · a + a² / 512 for a = ceil(m / 32), with 0 <= m < 2^31 (a < 2^26, so a² fits a Long).
    * `calcMemCost` reaches it only when memSize < memNeeded <= MaxMemory, so both arguments are below 2^31 even though
    * its `memSize` parameter is a `Long` (a larger memSize returns 0 one step earlier).
    */
  private def memCostOf(m: Long): BigInt =
    val a = if m == 0L then 0L else (m - 1) / UInt256.Size + 1
    G_memory * a + a * a / 512

  /** Calculates transaction intrinsic gas. See YP section 6.2
    *
    * `to`, `value` and `sender` exist for EIP-2780 (Amsterdam), which decomposes the flat 21,000 into named primitives
    * whose applicability depends on the destination and the value. They are required rather than defaulted on purpose:
    * a default would silently mis-price every Amsterdam transaction at a call site that forgot them, and the compiler
    * is the only thing that reliably notices. Pre-Amsterdam they are ignored.
    */
  def calcTransactionIntrinsicGas(
      txData: ByteString,
      isContractCreation: Boolean,
      accessList: Seq[AccessListItem],
      authorizationListSize: Int,
      to: Option[Address],
      value: UInt256,
      sender: Address
  ): BigInt =
    val txDataZero = txData.count(_ == 0)
    val txDataNonZero = txData.length - txDataZero

    val calldataPrice: BigInt = txDataZero * G_txdatazero + txDataNonZero * G_txdatanonzero

    val accessListPrice =
      accessList.size * G_access_list_address +
        accessList.map(_.storageKeys.size).sum * G_access_list_storage

    val initCodeCost: BigInt = if isContractCreation then calcInitCodeCost(txData) else BigInt(0)

    // EIP-7981: the access list's data surcharge, which the calldata floor carries too (AmsterdamGas.accessListDataCost).
    // The access list keeps its per-entry charges (EIP-8038's 2,900 / 2,000 under Amsterdam) either way.
    val accessListDataPrice: BigInt = if eip7981Enabled then AmsterdamGas.accessListDataCost(accessList) else BigInt(0)

    if eip2780Enabled then
      // EIP-2780 replaces the flat base AND EIP-7702's flat PER_AUTH_BASE_COST. Calldata metering is unchanged.
      val authListPrice: BigInt = BigInt(authorizationListSize) * AmsterdamGas.ExecutionPerAuthBaseCost
      transactionBaseCost(to, value, sender) + calldataPrice + accessListPrice +
        accessListDataPrice + authListPrice + initCodeCost
    else
      // EIP-7702: Per-authorization intrinsic gas = PER_AUTH_BASE_COST (25000) per EIP spec
      val authListPrice: BigInt = BigInt(authorizationListSize) * BigInt(25000)
      calldataPrice + accessListPrice + authListPrice +
        (if isContractCreation then G_txcreate else 0) +
        G_transaction +
        initCodeCost + accessListDataPrice

  /** EIP-2780's decomposed transaction base cost — the state-INDEPENDENT part of intrinsic gas.
    *
    * This is also the base the EIP-7623 calldata floor sits on once Amsterdam is active (EIP-2780, "Interactions with
    * other EIPs"): the floor's fixed term is no longer the stale 21,000 but this same sum, with per-authorization and
    * initcode-word charges excluded. That is not a nicety — a floor still anchored at 21,000 would drag the measured
    * 12,000 self-transfer back up to 21,000 and the measured 17,201 `tx-callrevert` up to 21,040, contradicting the
    * fixture on both.
    *
    * Pre-Amsterdam this returns the legacy flat cost, so the floor keeps its EIP-7623 meaning unchanged.
    */
  def transactionBaseCost(to: Option[Address], value: UInt256, sender: Address): BigInt =
    // Pre-Amsterdam this is EIP-7623's flat 21,000 and NOTHING else. In particular it must not include
    // `G_txcreate`: EIP-7623's floor is `21000 + tokens * 10` for every transaction shape, creation
    // included, and folding the 32,000 creation surcharge into it would raise the floor on contract
    // deployments — a live pre-Amsterdam and ETC behaviour change with no EIP behind it.
    if !eip2780Enabled then G_transaction
    else
      val isSelfTransfer = to.contains(sender)
      val recipientCost: BigInt =
        if isSelfTransfer then 0 // no charge at all for tx.to == tx.sender
        else if to.isEmpty then AmsterdamGas.CreateAccess // deployment account access + write
        else AmsterdamGas.ColdAccountAccess // recipient touch, always at the cold rate
      val valueCost: BigInt =
        // A creation's recipient balance write is already covered by CREATE_ACCESS; a self-transfer
        // moves nothing and emits no EIP-7708 log, so it pays nothing.
        if value.isZero || isSelfTransfer || to.isEmpty then 0
        else AmsterdamGas.TxValueCost
      AmsterdamGas.TxBaseCost + recipientCost + valueCost

  /** The Amsterdam calldata floor — EIP-7976's 64 gas per byte plus EIP-7981's access-list data cost, on EIP-2780's
    * decomposed base ([[AmsterdamGas.calldataFloorGas]]).
    *
    * Amsterdam-only: every caller selects it inside an `eip7976Enabled` branch. The pre-Amsterdam EIP-7623 floor (ETH
    * Prague/Osaka) stays `BlockPreparator.calcFloorDataGas`; under a pre-Amsterdam config this method's base would be
    * the legacy 21,000 and its result meaningless.
    */
  def calcAmsterdamCalldataFloorGas(
      txData: ByteString,
      accessList: Seq[AccessListItem],
      to: Option[Address],
      value: UInt256,
      sender: Address
  ): BigInt =
    AmsterdamGas.calldataFloorGas(transactionBaseCost(to, value, sender), txData, accessList)

  /** If the initialization code completes successfully, a final contract-creation cost is paid, the code-deposit cost,
    * proportional to the size of the created contract’s code. See YP equation (96)
    *
    * @param executionResultData
    *   Transaction code initialization result
    * @return
    *   Calculated gas cost
    */
  def calcCodeDepositCost(executionResultData: ByteString): BigInt =
    G_codedeposit * executionResultData.size

  /** a helper method used for gas adjustment in CALL and CREATE opcode, see YP eq. (224)
    */
  def gasCap(g: BigInt): BigInt =
    subGasCapDivisor.map(d => g - g / d).getOrElse(g)

  /** EIP-7954 (Amsterdam) raises EIP-170's 24 KiB code limit to 64 KiB. The chain-config value is what every
    * pre-Amsterdam path — including every ETC fork — continues to read.
    */
  def maxCodeSize: Option[BigInt] =
    if eip7954Enabled then Some(AmsterdamGas.MaxCodeSize) else blockchainConfig.maxCodeSize

  /** EIP-3860: Maximum initcode size (2 * MAX_CODE_SIZE). EIP-7954 raises it to a flat 128 KiB, which is 2 x the new
    * code limit — stated as its own constant in the EIP rather than derived, so it is stated as its own constant here.
    */
  def maxInitCodeSize: Option[BigInt] =
    if eip7954Enabled then Some(AmsterdamGas.MaxInitCodeSize)
    else if eip3860Enabled then maxCodeSize.map(_ * 2)
    else None

  /** EIP-3860: Calculate gas cost for initcode
    * @param initCode
    *   The initialization code
    * @return
    *   Gas cost (INITCODE_WORD_COST * ceil(len(initcode) / 32))
    */
  def calcInitCodeCost(initCode: ByteString): BigInt =
    if eip3860Enabled then
      val words = wordsForBytes(initCode.size)
      feeSchedule.G_initcode_word * words
    else BigInt(0)

object FeeSchedule:

  class FrontierFeeSchedule extends FeeSchedule:
    override val G_zero = 0
    override val G_base = 2
    override val G_verylow = 3
    override val G_low = 5
    override val G_mid = 8
    override val G_high = 10
    override val G_balance = 20
    override val G_sload = 50
    override val G_jumpdest = 1
    override val G_sset = 20000
    override val G_sreset = 5000
    override val R_sclear = 15000
    override val R_selfdestruct = 24000
    override val G_selfdestruct = 0
    override val G_create = 32000
    override val G_codedeposit = 200
    override val G_call = 40
    override val G_callvalue = 9000
    override val G_callstipend = 2300
    override val G_newaccount = 25000
    override val G_exp = 10
    override val G_expbyte = 10
    override val G_memory = 3
    override val G_txcreate = 0
    override val G_txdatazero = 4
    override val G_txdatanonzero = 68
    override val G_transaction = 21000
    override val G_log = 375
    override val G_logdata = 8
    override val G_logtopic = 375
    override val G_sha3 = 30
    override val G_sha3word = 6
    override val G_copy = 3
    override val G_blockhash = 20
    override val G_extcode = 20

    // note: the access list and cold/warm access do not exist until magneto hard fork
    override val G_cold_sload = 2100
    override val G_cold_account_access = 2600
    override val G_warm_storage_read = 100
    override val G_access_list_address = 2400
    override val G_access_list_storage = 1900
    // note: initcode metering does not exist until spiral hard fork (EIP-3860)
    override val G_initcode_word = 0

  class HomesteadFeeSchedule extends FrontierFeeSchedule:
    override val G_txcreate = 32000

  class PostEIP150FeeSchedule extends HomesteadFeeSchedule:
    override val G_sload = 200
    override val G_call = 700
    override val G_balance = 400
    override val G_selfdestruct = 5000
    override val G_extcode = 700

  class PostEIP160FeeSchedule extends PostEIP150FeeSchedule:
    override val G_expbyte = 50

  class ByzantiumFeeSchedule extends PostEIP160FeeSchedule

  class ConstantionopleFeeSchedule extends ByzantiumFeeSchedule

  class AtlantisFeeSchedule extends PostEIP160FeeSchedule

  class AghartaFeeSchedule extends ByzantiumFeeSchedule

  class PhoenixFeeSchedule extends AghartaFeeSchedule:
    override val G_sload: BigInt = 800
    override val G_balance: BigInt = 700
    override val G_txdatanonzero = 16

  class MagnetoFeeSchedule extends PhoenixFeeSchedule:
    override val G_sload: BigInt = G_warm_storage_read
    override val G_sreset: BigInt = 5000 - G_cold_sload
    override val G_sset: BigInt = 20000 // EIP-2929: G_sset remains 20000, cold access cost added separately in SSTORE
    override val G_access_list_address: BigInt = 2400
    override val G_access_list_storage: BigInt = 1900

  class MystiqueFeeSchedule extends MagnetoFeeSchedule:
    // EIP-3529: Reduce refunds for SSTORE
    // R_sclear = SSTORE_RESET_GAS + ACCESS_LIST_STORAGE_KEY_COST = 2900 + 1900 = 4800
    override val R_sclear: BigInt = 4800
    // EIP-3529: Remove SELFDESTRUCT refund
    override val R_selfdestruct: BigInt = 0
    // EIP-3860: Initcode metering (activated in Spiral fork)
    override val G_initcode_word: BigInt = 2

  class OlympiaFeeSchedule extends MystiqueFeeSchedule

  /** Prague fee schedule — EIP-7623 does NOT modify G_txdatazero/G_txdatanonzero (still 4/16). Instead it adds a
    * calldata floor via `calcFloorDataGas` applied by BlockPreparator as `max(executionGasBase, 21000 + tokens * 10)`.
    * See BlockPreparator.calcFloorDataGas.
    */
  class PragueFeeSchedule extends OlympiaFeeSchedule

  /** Osaka fee schedule — same as Prague. MODEXP cost doubling (EIP-7883) and input bounds (EIP-7823) are enforced
    * inside the MODEXP precompile itself, not the fee schedule.
    */
  class OsakaFeeSchedule extends PragueFeeSchedule

  /** Amsterdam fee schedule (ETH-family only).
    *
    * Only the slots EIP-8038 actually reprices are overridden. Everything else — `COLD_STORAGE_ACCESS` 2,100,
    * `WARM_ACCESS` 100, the EIP-2929 cold/warm rules, calldata pricing, `CALL_STIPEND` — is unchanged by the EIP and
    * therefore unchanged here.
    *
    * Three of these overrides set a slot to **zero** because the charge has moved to the state-gas dimension rather
    * than disappeared: `G_newaccount` (EIP-8037 `GAS_NEW_ACCOUNT`), `G_codedeposit` (CPSB per byte) and, implicitly,
    * `G_sset`, whose SSTORE branch the Amsterdam path no longer reaches. A zero here with no corresponding state charge
    * would under-price state growth by exactly the amount the fork exists to raise, so each is paired with an explicit
    * charge site: `CallOp`/`SELFDESTRUCT`/`CreateOp` for the account leaf, `VM.saveNewContract` for the code deposit,
    * `SSTORE` for the slot.
    *
    * Validated against go-ethereum's devp2p reference chain: these values reproduce block 41's measured receipt figure
    * of 326,947 and header figure of 183,600 exactly (AmsterdamGasAccountingSpec).
    */
  class AmsterdamFeeSchedule extends OsakaFeeSchedule:
    // ── EIP-8038: access repricing ──────────────────────────────────────────
    /** COLD_ACCOUNT_ACCESS 2,600 -> 3,000 (+15%). */
    override val G_cold_account_access: BigInt = AmsterdamGas.ColdAccountAccess

    /** ACCESS_LIST_ADDRESS_COST 2,400 -> 2,900 (+21%). */
    override val G_access_list_address: BigInt = 2900

    /** ACCESS_LIST_STORAGE_KEY_COST 1,900 -> 2,000 (+5%). */
    override val G_access_list_storage: BigInt = 2000

    /** STORAGE_CLEAR_REFUND 4,800 -> 11,616 (+142%). */
    override val R_sclear: BigInt = AmsterdamGas.StorageClearRefund

    // ── EIP-8038: write surcharges folded into existing composites ──────────
    /** CALL_VALUE is redefined as ACCOUNT_WRITE (9,000) + CALL_STIPEND (2,300). The stipend itself is unchanged. */
    override val G_callvalue: BigInt = AmsterdamGas.AccountWrite + 2300

    /** GAS_CREATE 32,000 -> CREATE_ACCESS 12,000 = ACCOUNT_WRITE + COLD_ACCOUNT_ACCESS. */
    override val G_create: BigInt = AmsterdamGas.CreateAccess

    // ── EIP-8037: charges that leave the execution dimension entirely ───────
    /** GAS_NEW_ACCOUNT leaves execution gas; charged as STATE_BYTES_PER_NEW_ACCOUNT x CPSB in state gas. */
    override val G_newaccount: BigInt = 0

    /** Code deposit leaves execution gas at 200/byte; charged as CPSB per byte in state gas, with only the 6-per-word
      * hash cost remaining in execution (applied in `VM.saveNewContract`).
      */
    override val G_codedeposit: BigInt = 0

    // ── EIP-2780: the decomposed transaction base ───────────────────────────
    /** TX_BASE_COST. Read only through `EvmConfig.transactionBaseCost`, which adds the recipient and value terms. */
    override val G_transaction: BigInt = AmsterdamGas.TxBaseCost

trait FeeSchedule:
  val G_zero: BigInt
  val G_base: BigInt
  val G_verylow: BigInt
  val G_low: BigInt
  val G_mid: BigInt
  val G_high: BigInt
  val G_balance: BigInt
  val G_sload: BigInt
  val G_jumpdest: BigInt
  val G_sset: BigInt
  val G_sreset: BigInt
  val R_sclear: BigInt
  val R_selfdestruct: BigInt
  val G_selfdestruct: BigInt
  val G_create: BigInt
  val G_codedeposit: BigInt
  val G_call: BigInt
  val G_callvalue: BigInt
  val G_callstipend: BigInt
  val G_newaccount: BigInt
  val G_exp: BigInt
  val G_expbyte: BigInt
  val G_memory: BigInt
  val G_txcreate: BigInt
  val G_txdatazero: BigInt
  val G_txdatanonzero: BigInt
  val G_transaction: BigInt
  val G_log: BigInt
  val G_logdata: BigInt
  val G_logtopic: BigInt
  val G_sha3: BigInt
  val G_sha3word: BigInt
  val G_copy: BigInt
  val G_blockhash: BigInt
  val G_extcode: BigInt
  val G_cold_sload: BigInt
  val G_cold_account_access: BigInt
  val G_warm_storage_read: BigInt
  val G_access_list_address: BigInt
  val G_access_list_storage: BigInt
  val G_initcode_word: BigInt
