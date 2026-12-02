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
import com.chipprbots.ethereum.domain.BlockHeader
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
  *     run. This node's Cancun header always carries the field, so the proposer build writes the zero hash there and
  *     runs the EIP-4788 call with it: the pending state's beacon-roots contract holds one more (timestamp, zero) pair
  *     than go-ethereum's. Nothing reads the pending block's root as consensus;
  *   - slot number (EIP-7843, Amsterdam on): the parent's slot + 1, or 0 for a parent without one ("the pending block
  *     is synthetic and has no canonical slot");
  *   - gas limit: `CalcGasLimit(parent, GasCeil)`, no target from a consensus client;
  *   - transactions: the pool's, as the payload builder takes them; requests (Prague) and the block access list
  *     (Amsterdam) as its execution makes them.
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
  * @param epochSecond
  *   the clock the timestamp is read from
  */
final class EnginePendingSource(
    blockchainReader: BlockchainReader,
    engine: EngineApiService,
    feeRecipient: () => Address,
    blockchainConfig: BlockchainConfig,
    runtime: IORuntime,
    ttl: FiniteDuration = EnginePendingSource.PendingTTL,
    readerWait: FiniteDuration = PendingSource.ReaderWait,
    nanoTime: () => Long = () => System.nanoTime(),
    epochSecond: () => Long = () => java.time.Instant.now().getEpochSecond
) extends HeadBoundPendingSource(blockchainReader, ttl, runtime, readerWait, nanoTime):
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
      engine.buildPendingBlock(parent, attrs).map(generation -> _)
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
