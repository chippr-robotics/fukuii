package com.chipprbots.ethereum.vm

import com.chipprbots.ethereum.domain.ChainId
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.utils.BlobParams
import com.chipprbots.ethereum.utils.BlobSchedule
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks.Agharta
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks.Atlantis
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks.BeforeAtlantis
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks.EtcFork
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks.Magneto
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks.Mystique
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks.Olympia
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks.Phoenix
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EtcForks.Spiral
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EthForks.BeforeByzantium
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EthForks.Berlin
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EthForks.Byzantium
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EthForks.Constantinople
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EthForks.Istanbul
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm.EthForks.Petersburg

/** A subset of [[com.chipprbots.ethereum.utils.BlockchainConfig]] that is required for instantiating an [[EvmConfig]]
  * Note that `accountStartNonce` is required for a [[WorldStateProxy]] implementation that is used by a given VM
  */
case class BlockchainConfigForEvm(
    // ETH forks
    frontierBlockNumber: BigInt,
    homesteadBlockNumber: BigInt,
    eip150BlockNumber: BigInt,
    eip160BlockNumber: BigInt,
    eip161BlockNumber: BigInt,
    byzantiumBlockNumber: BigInt,
    constantinopleBlockNumber: BigInt,
    istanbulBlockNumber: BigInt,
    maxCodeSize: Option[BigInt],
    accountStartNonce: UInt256,
    // ETC forks
    atlantisBlockNumber: BigInt,
    aghartaBlockNumber: BigInt,
    petersburgBlockNumber: BigInt,
    phoenixBlockNumber: BigInt,
    magnetoBlockNumber: BigInt,
    berlinBlockNumber: BigInt,
    mystiqueBlockNumber: BigInt,
    spiralBlockNumber: BigInt,
    olympiaBlockNumber: BigInt,
    chainId: ChainId,
    // Timestamp-based ETH forks (post-merge)
    pragueTimestamp: Option[Long] = None,
    osakaTimestamp: Option[Long] = None,
    bpo1Timestamp: Option[Long] = None,
    bpo2Timestamp: Option[Long] = None,
    // Network type — true for Ethereum chains, false for Ethereum Classic.
    // Needed to distinguish ECIP Olympia (enables EIP-7883 MODEXP gas) from ETH London, which until spec 032
    // FR-008 was configured in olympiaBlockNumber, and which must NOT enable EIP-7883 before Osaka. EvmConfig.forBlock
    // also picks slot 17 (London or Olympia) by it.
    isEthereum: Boolean = false,
    // EIP-7840 blob schedule and the Cancun activation it starts at (#1637), for BLOBBASEFEE's update fraction.
    // The default is BlockchainConfig's in-code default (go-ethereum's Default*BlobConfig).
    cancunTimestamp: Option[Long] = None,
    blobSchedule: BlobSchedule = BlobSchedule.GethDefaults,
    bpo3Timestamp: Option[Long] = None,
    bpo4Timestamp: Option[Long] = None,
    bpo5Timestamp: Option[Long] = None,
    // ETH London (spec 032 FR-008): the block EvmConfig.forBlock selects LondonConfigBuilder from on an ETH-family
    // chain. Long.MaxValue (not scheduled) on ETC, where the same ladder slot is Olympia's.
    londonBlockNumber: BigInt = Long.MaxValue
):

  /** BPO1..BPO5 activation timestamps in fork order, as [[com.chipprbots.ethereum.utils.ForkTimestamps.bpoTimestamps]].
    */
  def bpoTimestamps: List[Option[Long]] =
    List(bpo1Timestamp, bpo2Timestamp, bpo3Timestamp, bpo4Timestamp, bpo5Timestamp)

  /** The chain's blob parameters at `timestamp` ([[BlobSchedule.paramsAt]]), or the EIP-4844 Cancun constants before
    * its first blob fork — the same answer [[com.chipprbots.ethereum.consensus.engine.BlobGasUtils.paramsAt]] gives, so
    * BLOBBASEFEE and the block's blob base fee cannot disagree.
    */
  def blobParamsAt(timestamp: Timestamp): BlobParams =
    blobSchedule
      .paramsAt(timestamp, cancunTimestamp, pragueTimestamp, bpoTimestamps)
      .getOrElse(BlobParams.Cancun)

  /** EIP-4844 KZG point evaluation (0x0a) — activates at Cancun on ETH chains, as
    * [[com.chipprbots.ethereum.utils.BlockchainConfig.isCancunTimestamp]]. No ETC config sets a Cancun timestamp.
    */
  def isCancunTimestamp(timestamp: Timestamp): Boolean =
    cancunTimestamp.exists(ts => timestamp.isAtOrAfter(ts))

  /** EIP-7623 calldata cost floor — activates at Prague on ETH chains. Note: EIP-7883/EIP-7823 MODEXP changes activate
    * at Osaka, not Prague (per execution-specs).
    */
  def isPragueTimestamp(timestamp: Timestamp): Boolean =
    pragueTimestamp.exists(ts => timestamp.isAtOrAfter(ts))

  /** EIP-7883 MODEXP gas increase, EIP-7823 MODEXP input bounds, EIP-7951 P256VERIFY, EIP-7939 CLZ, EIP-7825 tx gas
    * cap, EIP-7934 block RLP size — gated by Osaka timestamp on ETH chains.
    */
  def isOsakaTimestamp(timestamp: Timestamp): Boolean =
    osakaTimestamp.exists(ts => timestamp.isAtOrAfter(ts))

  /** EIP-7892 BPO1 activation (blob parameters from [[blobSchedule]]). */
  def isBpo1Timestamp(timestamp: Timestamp): Boolean =
    bpo1Timestamp.exists(ts => timestamp.isAtOrAfter(ts))

  /** EIP-7892 BPO2 activation (blob parameters from [[blobSchedule]]). */
  def isBpo2Timestamp(timestamp: Timestamp): Boolean =
    bpo2Timestamp.exists(ts => timestamp.isAtOrAfter(ts))

  def etcForkForBlockNumber(blockNumber: BigInt): EtcFork = blockNumber match
    case _ if blockNumber < atlantisBlockNumber => BeforeAtlantis
    case _ if blockNumber < aghartaBlockNumber  => Atlantis
    case _ if blockNumber < phoenixBlockNumber  => Agharta
    case _ if blockNumber < magnetoBlockNumber  => Phoenix
    case _ if blockNumber < mystiqueBlockNumber => Magneto
    case _ if blockNumber < spiralBlockNumber   => Mystique
    case _ if blockNumber < olympiaBlockNumber  => Spiral
    case _ if blockNumber >= olympiaBlockNumber => Olympia

  def ethForkForBlockNumber(blockNumber: BigInt): BlockchainConfigForEvm.EthForks.Value = blockNumber match
    case _ if blockNumber < byzantiumBlockNumber      => BeforeByzantium
    case _ if blockNumber < constantinopleBlockNumber => Byzantium
    case _ if blockNumber < petersburgBlockNumber     => Constantinople
    case _ if blockNumber < istanbulBlockNumber       => Petersburg
    case _ if blockNumber < berlinBlockNumber         => Istanbul
    case _ if blockNumber >= berlinBlockNumber        => Berlin

object BlockchainConfigForEvm:

  object EtcForks extends Enumeration:
    type EtcFork = Value
    val BeforeAtlantis, Atlantis, Agharta, Phoenix, Magneto, Mystique, Spiral, Olympia = Value

  object EthForks extends Enumeration:
    type EthFork = Value
    val BeforeByzantium, Byzantium, Constantinople, Petersburg, Istanbul, Berlin = Value

  def isEip2929Enabled(etcFork: EtcFork, ethFork: BlockchainConfigForEvm.EthForks.Value): Boolean =
    etcFork >= EtcForks.Magneto || ethFork >= EthForks.Berlin

  def isEip3529Enabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Mystique

  def isEip3541Enabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Mystique

  def isEip3651Enabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Spiral

  def isEip3855Enabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Spiral

  def isEip3860Enabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Spiral

  def isEip6049DeprecationEnabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Spiral

  // Olympia fork EIP enablement (ECIP-1111/1112/1121)
  def isEip1559Enabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Olympia

  def isEip1153Enabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Olympia

  def isEip5656Enabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Olympia

  def isEip6780Enabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Olympia

  def isEip7702Enabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Olympia

  def isEip2935Enabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Olympia

  def isEip2537Enabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Olympia

  def isEip7951Enabled(etcFork: EtcFork): Boolean =
    etcFork >= EtcForks.Olympia

  def apply(blockchainConfig: BlockchainConfig): BlockchainConfigForEvm =
    import blockchainConfig.*
    val isEth = networkType == com.chipprbots.ethereum.utils.NetworkType.ETH
    BlockchainConfigForEvm(
      frontierBlockNumber = forkBlockNumbers.frontierBlockNumber,
      homesteadBlockNumber = forkBlockNumbers.homesteadBlockNumber,
      eip150BlockNumber = forkBlockNumbers.eip150BlockNumber,
      eip160BlockNumber = forkBlockNumbers.eip160BlockNumber,
      eip161BlockNumber = forkBlockNumbers.eip161BlockNumber,
      byzantiumBlockNumber = forkBlockNumbers.byzantiumBlockNumber,
      constantinopleBlockNumber = forkBlockNumbers.constantinopleBlockNumber,
      istanbulBlockNumber = forkBlockNumbers.istanbulBlockNumber,
      maxCodeSize = maxCodeSize,
      accountStartNonce = accountStartNonce,
      atlantisBlockNumber = forkBlockNumbers.atlantisBlockNumber,
      aghartaBlockNumber = forkBlockNumbers.aghartaBlockNumber,
      petersburgBlockNumber = forkBlockNumbers.petersburgBlockNumber,
      phoenixBlockNumber = forkBlockNumbers.phoenixBlockNumber,
      magnetoBlockNumber = forkBlockNumbers.magnetoBlockNumber,
      berlinBlockNumber = forkBlockNumbers.berlinBlockNumber,
      mystiqueBlockNumber = forkBlockNumbers.mystiqueBlockNumber,
      spiralBlockNumber = forkBlockNumbers.spiralBlockNumber,
      olympiaBlockNumber = forkBlockNumbers.olympiaBlockNumber,
      chainId = chainId,
      pragueTimestamp = forkTimestamps.pragueTimestamp,
      osakaTimestamp = forkTimestamps.osakaTimestamp,
      bpo1Timestamp = forkTimestamps.bpo1Timestamp,
      bpo2Timestamp = forkTimestamps.bpo2Timestamp,
      isEthereum = isEth,
      cancunTimestamp = forkTimestamps.cancunTimestamp,
      blobSchedule = blockchainConfig.blobSchedule,
      bpo3Timestamp = forkTimestamps.bpo3Timestamp,
      bpo4Timestamp = forkTimestamps.bpo4Timestamp,
      bpo5Timestamp = forkTimestamps.bpo5Timestamp,
      londonBlockNumber = forkBlockNumbers.londonBlockNumber
    )
