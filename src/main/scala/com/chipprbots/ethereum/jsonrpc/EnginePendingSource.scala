package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.engine.EngineApiService
import com.chipprbots.ethereum.consensus.engine.PayloadAttributes
import com.chipprbots.ethereum.consensus.pow.miners.SettledHeadBuild
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockHeaderImplicits
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The pending block of an Engine-API (proof-of-stake) node (B-624): go-ethereum >= 1.14's `Miner.getPending`
  * (miner/miner.go), the block the `pending` tag shows and its state, built on demand on the head and served for
  * `pendingTTL` (miner/pending.go, 2 s) or until the head moves.
  *
  * go-ethereum builds it with `generateWork` on the current head, with these parameters, which
  * [[EnginePendingSource.attributesOn]] gives the Engine API's proposer build:
  *   - timestamp: the clock's second, raised to `parent.time + 1` when the clock is not past the head (`getPending`
  *     raises it itself "so the fork rules match the block", and `prepareWork` would anyway); every fork rule is read
  *     at that timestamp;
  *   - fee recipient: `miner.config.PendingFeeRecipient`, the operator's etherbase, else the zero address: here the
  *     coinbase when it was chosen ([[com.chipprbots.ethereum.consensus.mining.CoinbaseProvider.ownBlocksEtherbase]]),
  *     else zero, never the shipped default no one owns;
  *   - random (prevRandao): the zero hash;
  *   - withdrawals: an empty list from Shanghai on, none before;
  *   - beacon root: nil. go-ethereum's Cancun header then has no `parentBeaconBlockRoot` and the EIP-4788 call does not
  *     run. The EIP-4788 call does not run here either (`BlockExecution.executeForPending`, B-628), so the pending
  *     state, its root and (Amsterdam) its block access list are go-ethereum's. This node's Cancun header cannot leave
  *     the field out, so the block's header carries the zero hash there; nothing reads it as consensus, the block is
  *     never imported, and its hash is never served;
  *   - slot number (EIP-7843, Amsterdam on): the parent's slot + 1, or 0 for a parent without one ("the pending block
  *     is synthetic and has no canonical slot");
  *   - gas limit: `CalcGasLimit(parent, GasCeil)`, no target from a consensus client;
  *   - extra data: `miner.ExtraData`, here the node's `mining.header-extra-data` (B-631);
  *   - transactions: the pool's, as the payload builder takes them; requests (Prague) and the block access list
  *     (Amsterdam) as its execution makes them.
  *
  * Before the merge (go-ethereum's `IsPostMerge(number, time)`: a terminal total difficulty of 0, the merge netsplit
  * block, or Shanghai), go-ethereum's beacon engine hands the block to ethash: an ethash difficulty, and the block
  * reward paid to its coinbase (B-629). [[EngineApiService.buildPendingBlock]] does the same. On mainnet, Sepolia and
  * Hoodi every pending block is after the merge by its timestamp, whatever the head.
  *
  * The block is built by [[EngineApiService.buildPendingBlock]], the Engine API's own proposer path, never by the PoW
  * block generator (which would give it a difficulty and no withdrawals), and on scratch state: nothing of it is
  * stored, and no payload of engine_forkchoiceUpdated / engine_getPayload depends on it.
  *
  * As [[PoWPendingSource]], the build is made on the head read under its generation and kept only if the head stayed
  * settled for the whole of it ([[SettledHeadBuild]]: a head-settling helper of the unified state layout, shared with
  * the PoW source; nothing of Ethash). A block that could not be executed at all is no pending block: go-ethereum's
  * `getPending` answers nil when `generateWork` fails.
  *
  * @param feeRecipient
  *   the pending block's coinbase, read at each build (`miner_setEtherbase` moves it)
  * @param extraData
  *   the pending block's extra data: the node's `mining.header-extra-data`, go-ethereum's `miner.ExtraData`
  * @param epochSecond
  *   the clock the timestamp is read from
  */
final class EnginePendingSource(
    blockchainReader: BlockchainReader,
    engine: EngineApiService,
    feeRecipient: () => Address,
    blockchainConfig: BlockchainConfig,
    runtime: IORuntime,
    extraData: ByteString = EnginePendingSource.DefaultExtraData,
    ttl: FiniteDuration = EnginePendingSource.PendingTTL,
    readerWait: FiniteDuration = PendingSource.ReaderWait,
    nanoTime: () => Long = () => System.nanoTime(),
    epochSecond: () => Long = () => java.time.Instant.now().getEpochSecond
// no memory of a failed build: go-ethereum >= 1.14's getPending builds again on every call (B-644 is the PoW source's)
) extends HeadBoundPendingSource(blockchainReader, ttl, runtime, readerWait, nanoTime, failureBackoff = Duration.Zero):
  import HeadBoundPendingSource.Built

  /** No pending logs: go-ethereum ≥ 1.14 serves none (`eth_getLogs` and filters stop at the head), and a held block is
    * only there when some other caller read "pending" in the last 2 s (beacon review of B-624, B-630).
    */
  override def peek(): Option[PendingBlock] = None

  private val settledHead =
    new SettledHeadBuild(blockchainReader, EnginePendingSource.SettleWaitMillis, SettledHeadBuild.Builds)

  protected def build: IO[Either[String, Built]] =
    settledHead { parent =>
      // read as the build begins: SettledHeadBuild keeps the build only if the head is still on this generation
      val generation = blockchainReader.headGeneration
      val attrs = EnginePendingSource.attributesOn(parent.header, epochSecond(), feeRecipient())(using blockchainConfig)
      engine.buildPendingBlock(parent, attrs, extraData).map(generation -> _)
    }.map(_.flatMap { case (parent, (generation, built)) =>
      built.world
        .toRight(s"the pending block on block ${parent.header.number} could not be executed")
        .map(world =>
          Built(parent.hash, generation, PendingBlockAndState(PendingBlock(built.block, built.receipts), world))
        )
    })

object EnginePendingSource:

  /** go-ethereum's `pendingTTL` (miner/pending.go): how long a pending block built on the head is served. */
  val PendingTTL: FiniteDuration = 2.seconds

  /** How long a build waits for a move of the head to end, as the PoW source does. */
  val SettleWaitMillis: Long = 1000L

  /** The extra data of a source given none: what `conf/base/mining.conf` ships as `mining.header-extra-data`. The node
    * passes its configured value.
    */
  val DefaultExtraData: ByteString = ByteString("fukuii".getBytes(java.nio.charset.StandardCharsets.UTF_8))

  /** go-ethereum's `Block.Size()` of a pending block (B-665): the RLP length of the block with no
    * `parentBeaconBlockRoot` in its header, which is how go-ethereum builds it (`getPending` passes `beaconRoot: nil`).
    * This node's Cancun-on header cannot leave the field out (it carries the zero hash, 33 bytes), so the length is
    * worked out from its own encoding, with no second header shape.
    *
    * go-ethereum's header encoder (core/types/gen_header_rlp.go) writes an optional field that is nil as `0x80` when a
    * later optional field is set (`RequestsHash` from Prague, the Amsterdam fields), and not at all when no later one
    * is: the header is 32 bytes shorter from Prague on, 33 at Cancun. The header's and the block's list prefixes are
    * then those of the shorter payloads (a block that drops below 65,536 bytes of payload loses a length byte). A block
    * whose header has no beacon root (before Cancun, an ETC block) is measured as it is.
    */
  def gethPendingSize(block: Block): Long =
    val header = block.header
    val ours = Block.size(block)
    if header.parentBeaconBlockRoot.isEmpty then ours
    else
      val laterFieldSet =
        header.requestsHash.isDefined || header.blockAccessListHash.isDefined || header.slotNumber.isDefined
      val dropped = if laterFieldSet then 32L else 33L
      val headerBytes: Array[Byte] = BlockHeaderImplicits.BlockHeaderEnc(header).toBytes
      val headerPayload = headerBytes.length - listPrefixLength(headerBytes)
      val gethHeaderLength = encodedListLength(headerPayload - dropped)
      val blockBytes: Array[Byte] = Block.BlockEnc(block).toBytes
      val blockPayload = blockBytes.length - listPrefixLength(blockBytes)
      encodedListLength(blockPayload - (headerBytes.length - gethHeaderLength))

  /** The length of the prefix of the RLP list `encoded` begins with. */
  private def listPrefixLength(encoded: Array[Byte]): Int =
    val first = encoded(0) & 0xff
    require(first >= 0xc0, "not an RLP list")
    if first <= 0xf7 then 1 else 1 + (first - 0xf7)

  /** The length of an RLP list whose payload is `payload` bytes long, its prefix included. */
  private def encodedListLength(payload: Long): Long =
    if payload < 56 then 1 + payload
    else 1 + (64 - java.lang.Long.numberOfLeadingZeros(payload) + 7) / 8 + payload

  /** The pending fee recipient of a node: its etherbase when an operator chose one, else the zero address (go-ethereum
    * `miner.Config.PendingFeeRecipient`, unset by default).
    */
  def pendingFeeRecipient(chosen: Option[Address]): Address = chosen.getOrElse(Address(0))

  /** The attributes of the pending block on `parent` at the clock's second `now`, as go-ethereum's `getPending` passes
    * them to `generateWork` (see [[EnginePendingSource]]). Every fork is read at the block's timestamp
    * (`is*Timestamp`): no block-number dispatch.
    */
  def attributesOn(parent: BlockHeader, now: Long, feeRecipient: Address)(using
      config: BlockchainConfig
  ): PayloadAttributes =
    // `if header.Time >= timestamp { timestamp = header.Time + 1 }`, unsigned as go-ethereum's uint64
    val timestamp =
      if parent.unixTimestamp >= Timestamp(now) then parent.unixTimestamp + 1L else Timestamp(now)
    PayloadAttributes(
      timestamp = timestamp.toLong,
      prevRandao = ByteString(new Array[Byte](32)),
      suggestedFeeRecipient = feeRecipient,
      withdrawals = Option.when(config.isShanghaiTimestamp(timestamp))(Nil),
      // go-ethereum `beaconRoot: nil`; the proposer build seals the zero hash (see the class's note)
      parentBeaconBlockRoot = None,
      slotNumber = Option.when(config.isAmsterdamTimestamp(timestamp))(parent.slotNumber.fold(BigInt(0))(_ + 1)),
      targetGasLimit = None
    )
