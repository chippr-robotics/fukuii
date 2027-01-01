package com.chipprbots.ethereum.jsonrpc.mcp

import java.time.Instant

import org.apache.pekko.actor.typed
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO

import scala.util.Try

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.console.ChainFacts
import com.chipprbots.ethereum.console.ForkPoint
import com.chipprbots.ethereum.console.ForkSchedule
import com.chipprbots.ethereum.domain.AccessListItem
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlobTransaction
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.FailureOutcome
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.FrameTxReceipt
import com.chipprbots.ethereum.domain.HashOutcome
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.domain.SetCodeAuthorization
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.SuccessOutcome
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.domain.TransactionWithAccessList
import com.chipprbots.ethereum.domain.TransactionWithDynamicFee
import com.chipprbots.ethereum.domain.TxLogEntry
import com.chipprbots.ethereum.forkbanner.ForkBanner
import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps.*
import com.chipprbots.ethereum.jsonrpc.BlockParam
import com.chipprbots.ethereum.jsonrpc.CallErrors
import com.chipprbots.ethereum.jsonrpc.CanonicalTxLookup
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.jsonrpc.StateRead
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.EvmConfig

/** What a tool or resource was asked for by name and the node does not have. */
final class McpNotFound(message: String) extends Exception(message)

/** The reads the MCP tools and resources share: each is made once here, and shown as text by a tool and as JSON by a
  * resource. A read that fails raises [[McpToolError]] with what the caller can do about it; it is never answered with
  * a value that reads as a fact (no peers, not syncing).
  */
object McpNodeReads:

  private val log = LoggerFactory.getLogger("com.chipprbots.ethereum.jsonrpc.mcp.McpNodeReads")

  // ---- the chain --------------------------------------------------------------------------------------------------

  /** The network by its public name (`Mordor`, `Sepolia`), with the configured name beside it where that says more; for
    * a chain without a public name the configured one, and without either `Chain <id>`.
    */
  def networkName(config: BlockchainConfig, configured: Option[String]): String =
    configured.fold(ForkBanner.NetworkNames.getOrElse(config.chainId.value, s"Chain ${config.chainId}"))(
      ForkBanner.networkName(_, config.chainId.value)
    )

  def networkName(deps: McpDependencies): String = networkName(deps.blockchainConfig, deps.facts.network)

  /** [[networkName]] with the chain id, which is what a network of its own is told by: its configured name may be the
    * name of the file it was made from (B-1301).
    */
  def networkLabel(deps: McpDependencies): String =
    val id = deps.blockchainConfig.chainId
    val name = networkName(deps)
    if name == s"Chain $id" then name else s"$name (chain id $id)"

  /** The rules of the EVM in force at `head`. */
  def rules(deps: McpDependencies, head: HeadView): EvmConfig =
    EvmConfig.forBlock(head.number, head.header.fold(Timestamp(0))(_.unixTimestamp), deps.blockchainConfig)

  /** The chain's currency symbol. */
  def currency(config: BlockchainConfig): String = config.networkType match
    case NetworkType.ETC => "ETC"
    case NetworkType.ETH => "ETH"

  def consensus(config: BlockchainConfig): String = config.networkType match
    case NetworkType.ETC => "proof of work (Ethash)"
    case NetworkType.ETH => "proof of stake (driven by a consensus client)"

  /** `wei` in whole coins, exactly: a balance has up to 78 digits, more than a `BigDecimal` division keeps. */
  def coins(wei: BigInt): String = plain(new java.math.BigDecimal(wei.bigInteger, CoinDecimals))

  val CoinDecimals: Int = 18

  def plain(value: java.math.BigDecimal): String =
    if value.signum == 0 then "0" else value.stripTrailingZeros.toPlainString

  def hex(bytes: ByteString): String = "0x" + Hex.toHexString(bytes.toArray)

  /** One fork of the chain's schedule: at a block or at a time, and whether the head has passed it. `activatedAt` is
    * the Unix time an active block fork's first block was made at, where this node has that header.
    */
  final case class ForkState(
      name: String,
      at: Long,
      byTime: Boolean,
      active: Boolean,
      activatedAt: Option[Long] = None
  ):
    def summary: Option[String] = McpForkSummaries.of(name)
    def when: String = if byTime then ChainFacts.utc(at) else s"block $at"

  final case class Forks(scheduled: Seq[ForkState], notScheduled: Seq[String])

  /** The chain's forks against its head. ETC's forks go by block number and those after Spiral may go by time; ETH's go
    * by time.
    */
  def forks(deps: McpDependencies): Forks =
    val facts = ChainFacts.from(deps.blockchainConfig)
    val head = deps.blockchainReader.getBestBlockHeader
    val number = head.fold(BigInt(0))(_.number.value)
    val time = head.fold(BigInt(0))(_.unixTimestamp.toUnsignedBigInt)
    def byTime(f: ForkPoint) = ForkState(f.name, f.at, byTime = true, active = BigInt(f.at) <= time)
    val main = facts.forks.map { f =>
      facts.schedule match
        case ForkSchedule.ByBlock =>
          val active = BigInt(f.at) <= number
          // block 0 is the genesis, whose time is no activation
          val since = Option
            .when(active && f.at > 0)(deps.blockchainReader.getBlockHeaderByNumber(f.at))
            .flatten
            .map(_.unixTimestamp.toLong)
          ForkState(f.name, f.at, byTime = false, active, since)
        case ForkSchedule.ByTimestamp => byTime(f)
    }
    Forks(main ++ facts.byTimestamp.map(byTime), facts.notScheduled)

  // ---- the node's actors ------------------------------------------------------------------------------------------

  /** The sync controller's status, or a refusal where it does not answer in time. */
  def syncStatus(deps: McpDependencies)(implicit timeout: Timeout): IO[SyncProtocol.Status] =
    given scheduler: typed.Scheduler = deps.scheduler
    unanswered("sync controller")(
      deps.syncController.askForTyped[SyncProtocol.Status](replyTo =>
        SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo))
      )
    )

  def peers(deps: McpDependencies)(implicit timeout: Timeout): IO[PeerManagerActor.Peers] =
    given scheduler: typed.Scheduler = deps.scheduler
    unanswered("peer manager")(
      deps.peerManager.askForTyped[PeerManagerActor.Peers](PeerManagerActor.GetPeersCmd(_))
    )

  def unanswered[A](who: String)(ask: IO[A])(implicit timeout: Timeout): IO[A] =
    ask.handleErrorWith { e =>
      IO(log.debug("MCP read: the {} did not answer", who, e)) *>
        IO.raiseError(
          new McpToolError(
            McpErrorCode.Timeout,
            s"the $who did not answer within ${timeout.duration.toSeconds} s: the node is busy or stopping"
          )
        )
    }

  /** One peer as the node knows it. `client` is the peer's own text, cleaned: it is not the node's word. */
  final case class PeerView(
      id: String,
      address: String,
      inbound: Boolean,
      status: String,
      client: Option[String],
      capability: Option[String],
      snap: Option[Boolean],
      head: Option[BigInt]
  ):
    def direction: String = if inbound then "inbound" else "outbound"

  private val Handshaked = "handshaked"
  private val Disconnected = "disconnected"

  /** How many of `peers` are being dialled or in the handshake ([[PeersView.pending]]). */
  def pendingCount(peers: PeerManagerActor.Peers): Int =
    peers.peers.values.map(peerStatus).count(s => s != Handshaked && s != Disconnected)

  final case class PeersView(peers: List[PeerView]):
    /** The connected peers, and those the node is still dialling or shaking hands with. One that has disconnected and
      * is about to be forgotten is neither.
      */
    val connected: List[PeerView] = peers.filter(_.status == Handshaked)
    val pending: List[PeerView] = peers.filterNot(p => p.status == Handshaked || p.status == Disconnected)

  /** The peers, each handshaked one with its client, protocol and advertised head. Those come from a second actor: the
    * list stands without them where it does not answer.
    */
  def peerViews(deps: McpDependencies)(implicit timeout: Timeout): IO[PeersView] =
    given scheduler: typed.Scheduler = deps.scheduler
    val infos: IO[Map[Peer, NetworkPeerManagerActor.PeerInfo]] =
      deps.networkPeerManager.fold(IO.pure(Map.empty[Peer, NetworkPeerManagerActor.PeerInfo])) { manager =>
        manager
          .askForTyped[NetworkPeerManagerActor.HandshakedPeers](NetworkPeerManagerActor.GetHandshakedPeersCmd(_))
          .map(_.peers)
          .handleErrorWith(e =>
            IO(log.debug("MCP read: no peer details", e)).as(Map.empty[Peer, NetworkPeerManagerActor.PeerInfo])
          )
      }
    IO.both(peers(deps), infos).map { (all, details) =>
      val byId = details.map((peer, info) => peer.id -> info)
      PeersView(all.peers.toList.sortBy(_._1.id.value).map { (peer, status) =>
        val info = byId.get(peer.id)
        PeerView(
          id = peer.id.value,
          address = peer.remoteAddress.toString.stripPrefix("/"),
          inbound = peer.incomingConnection,
          status = peerStatus(status),
          client = info.map(i => McpStratumTools.clean(i.remoteStatus.remoteClientId, ClientChars)).filter(_.nonEmpty),
          capability = info.map(_.remoteStatus.capability.toString),
          snap = info.map(_.remoteStatus.supportsSnap),
          head = info.map(_.maxBlockNumber).filter(_ > 0)
        )
      })
    }

  private val ClientChars = 96

  private def peerStatus(status: PeerActor.Status): String = status match
    case PeerActor.Status.Handshaked     => Handshaked
    case PeerActor.Status.Connecting     => "connecting"
    case PeerActor.Status.Disconnected   => Disconnected
    case _: PeerActor.Status.Handshaking => "handshaking"
    case _                               => "idle"

  // ---- blocks, transactions, accounts -----------------------------------------------------------------------------

  /** A header's timestamp as `<unix> (<UTC>)`. The number is the unsigned value of the uint64; the UTC time stays on
    * the signed one, since `java.time.Instant` cannot hold a time near 2^64.
    */
  def timestamp(h: BlockHeader): String =
    s"${java.lang.Long.toUnsignedString(h.unixTimestamp.toLong)} (${Instant.ofEpochSecond(h.unixTimestamp.toLong)})"

  /** How many seconds ago the header was made, by this host's clock. */
  def ageSeconds(h: BlockHeader): BigInt =
    (BigInt(Instant.now().getEpochSecond) - h.unixTimestamp.toUnsignedBigInt).max(0)

  def totalDifficulty(deps: McpDependencies, h: BlockHeader): Option[BigInt] =
    deps.blockchainReader.getChainWeightByHash(h.hash).map(_.totalDifficulty.value)

  /** The header `block` names: `latest`, `earliest`, a number (decimal, or 0x hex), or a hash with or without 0x. By
    * its header at every height (spec 018 C9 d7), `latest` included: SNAP publishes the best header before its body
    * (B-739).
    *
    * @param tags
    *   the names the caller takes, for the refusal of what is no block
    */
  def header(deps: McpDependencies, block: String, tags: String = Tags): Option[BlockHeader] =
    val reader = deps.blockchainReader
    block.trim.toLowerCase match
      case "" | "latest"         => reader.getBestBlockHeader
      case "earliest"            => reader.getBlockHeaderByNumber(0)
      case Hash32(digits)        => reader.getBlockHeaderByHash(BlockHash(ByteString(Hex.decode(digits))))
      case HexNumber(digits)     => reader.getBlockHeaderByNumber(BigInt(digits, 16))
      case DecimalNumber(digits) => reader.getBlockHeaderByNumber(BigInt(digits))
      case _                     => notABlock(block, tags)

  /** The names of blocks every tool takes. */
  private val Tags = "'latest', 'earliest'"

  private def notABlock(block: String, tags: String = Tags): Nothing =
    throw new McpArgumentError(
      s"not a block: ${McpStratumTools.clean(block, 80)}. Give $tags, a number (decimal or 0x hex) " +
        "or a 32-byte hash"
    )

  /** The block `block` names, as the JSON-RPC methods take it; whether the node has it is theirs to say. */
  def blockParam(block: String): BlockParam = block.trim.toLowerCase match
    case "" | "latest"         => BlockParam.Latest
    case "earliest"            => BlockParam.Earliest
    case Hash32(digits)        => BlockParam.WithHash(ByteString(Hex.decode(digits)))
    case HexNumber(digits)     => BlockParam.WithNumber(BigInt(digits, 16))
    case DecimalNumber(digits) => BlockParam.WithNumber(BigInt(digits))
    case _                     => notABlock(block)

  /** The number of the block `block` names; a hash must be one of the canonical chain. */
  def blockNumber(deps: McpDependencies, block: String): BigInt = blockParam(block) match
    case BlockParam.WithNumber(n) => n
    case _ =>
      header(deps, block)
        .filter(h => deps.blockchainReader.getBlockHeaderByNumber(h.number.value).exists(_.hash == h.hash))
        .map(_.number.value)
        .getOrElse(throw noSuchBlock(block))

  /** The blocks `from_block` and `to_block` name, by default `defaultBlocks` that end with the best one of `head`.
    *
    * @param named
    *   the block of a name the caller takes beside those of [[blockNumber]]
    */
  def range(
      args: Option[JValue],
      deps: McpDependencies,
      head: HeadView,
      defaultBlocks: Int,
      named: String => Option[BlockHeader] = _ => None
  ): (BigInt, BigInt) =
    // 'latest' is the head this answer is made at: one read anew may be higher by now
    def number(block: String): BigInt =
      named(block).fold(
        if blockParam(block) == BlockParam.Latest then head.number else blockNumber(deps, block)
      )(_.number.value)
    val to = text(args, "to_block").fold(head.number)(number)
    val from = text(args, "from_block").fold((to - defaultBlocks + 1).max(0))(number)
    if to > head.number then throw new McpArgumentError(s"to_block $to is above the best block, ${head.number}")
    if from > to then throw new McpArgumentError(s"from_block $from is above to_block $to")
    (from, to)

  def noSuchBlock(block: String): McpToolError =
    new McpToolError(McpErrorCode.NotFound, s"no such block in the chain: ${McpStratumTools.clean(block, 80)}")

  private val Hash32 = "(?:0x)?([0-9a-f]{64})".r
  private val HexNumber = "0x([0-9a-f]{1,16})".r
  private val DecimalNumber = "([0-9]{1,20})".r
  private val Address20 = "(?:0x)?([0-9a-fA-F]{40})".r

  /** A transaction in a canonical block, with what its receipt says where the node holds it.
    *
    * @param logsBefore
    *   how many logs the block's earlier transactions made: the first of `logs` has that number in the block
    */
  final case class TxView(
      hash: ByteString,
      header: BlockHeader,
      index: Int,
      from: Option[Address],
      to: Option[Address],
      creates: Boolean,
      value: BigInt,
      nonce: BigInt,
      gasLimit: BigInt,
      inputBytes: Int,
      gasUsed: Option[BigInt],
      succeeded: Option[Boolean],
      logs: Option[Seq[TxLogEntry]],
      logsBefore: Int,
      payment: TxPayment,
      created: Option[Address],
      input: ByteString,
      accessList: List[AccessListItem],
      authorizations: List[SetCodeAuthorization],
      intrinsicGas: Option[BigInt],
      calldataFloor: Option[BigInt],
      actions: Vector[TxAction],
      frames: Option[FrameTransaction] = None,
      frameReceipt: Option[FrameTxReceipt] = None
  )

  def authorizations(tx: Transaction): List[SetCodeAuthorization] = tx match
    case t: SetCodeTransaction => t.authorizationList
    case _                     => Nil

  /** What a mined transaction offered and paid for gas, in wei.
    *
    * @param maxFee
    *   the most it would pay per gas, and `maxTip` the most of that to the miner or proposer: of a transaction with a
    *   fee cap, none for a plain gas price
    * @param maxTotal
    *   the most a frame transaction would pay in all, blobs included: it caps the total, not the price per gas
    * @param payer
    *   who paid a frame transaction, which need not be its sender; none for the others, or without a receipt
    * @param price
    *   what it paid per gas, base fee included
    * @param fee
    *   what it paid in all, blobs included; none without a receipt
    * @param blobFee
    *   what of that was for blobs; none for a transaction without any
    */
  final case class TxPayment(
      kind: String,
      maxFee: Option[BigInt],
      maxTip: Option[BigInt],
      maxTotal: Option[BigInt],
      payer: Option[Address],
      price: BigInt,
      blobs: Int,
      blobPrice: Option[BigInt],
      fee: Option[BigInt],
      blobFee: Option[BigInt]
  )

  private def payment(tx: Transaction, header: BlockHeader, gasUsed: Option[BigInt], receipt: Option[Receipt])(using
      config: BlockchainConfig
  ): TxPayment =
    val blobs = Transaction.blobVersionedHashes(tx).size
    val blobPrice = BlobGasUtils.blobBaseFeeOf(header, config)
    val price = Transaction.effectiveGasPrice(tx, header.baseFee, blobPrice)
    val blobFee = BlobGasUtils.GAS_PER_BLOB * blobs * blobPrice
    val (kind, maxFee, maxTip) = tx match
      case _: LegacyTransaction         => ("0 (legacy)", None, None)
      case _: TransactionWithAccessList => ("1 (access list)", None, None)
      case t: TransactionWithDynamicFee => ("2 (fee cap and tip)", Some(t.maxFeePerGas), Some(t.maxPriorityFeePerGas))
      case t: BlobTransaction           => ("3 (blobs)", Some(t.maxFeePerGas), Some(t.maxPriorityFeePerGas))
      case t: SetCodeTransaction        => ("4 (set code)", Some(t.maxFeePerGas), Some(t.maxPriorityFeePerGas))
      case t: FrameTransaction          => ("6 (frames)", None, Some(t.maxPriorityFeePerGas))
    TxPayment(
      kind = kind,
      maxFee = maxFee,
      maxTip = maxTip,
      maxTotal = Some(tx).collect { case t: FrameTransaction => t.maxFee },
      payer = receipt.collect { case r: FrameTxReceipt => r.payer },
      price = price,
      blobs = blobs,
      blobPrice = Option.when(blobs > 0)(blobPrice),
      fee = gasUsed.map { gas =>
        tx match
          // EIP-8141 settlement (FrameTxExecutor): the tip is the full one for the gas used, as far as the maximum fee
          // goes. GASPRICE spreads the maximum over the gas limit instead, so at a tight maximum gas times price is less
          case t: FrameTransaction =>
            val base = header.baseFee.getOrElse(BigInt(0))
            val burnt = gas * base + blobFee
            burnt + (t.maxPriorityFeePerGas * gas).min(FrameTransaction.maxCost(t, base, blobPrice) - burnt)
          case _ => gas * price + blobFee
      },
      blobFee = Option.when(blobs > 0)(blobFee)
    )

  /** The transaction's 32-byte hash, or a refusal. */
  def txHash(text: String): ByteString = text.trim.toLowerCase match
    case Hash32(digits) => ByteString(Hex.decode(digits))
    case _ =>
      throw new McpArgumentError(
        s"not a transaction hash: ${McpStratumTools.clean(text, 80)} (expected 32 bytes of hex)"
      )

  def transaction(deps: McpDependencies, hash: ByteString): Option[TxView] =
    CanonicalTxLookup(deps.transactionMappingStorage, deps.blockchainReader, hash).map { found =>
      val receipts = deps.blockchainReader.getReceiptsByHash(found.block.header.hash)
      view(deps, found.block.header, found.block.body.transactionList(found.txIndex), found.txIndex, receipts)
    }

  /** The transactions of `body`, the block `header` names, from index `from` on, `limit` of them at most. The senders
    * of the others are not recovered.
    */
  def transactions(deps: McpDependencies, header: BlockHeader, body: BlockBody, from: Int, limit: Int): Seq[TxView] =
    val receipts = deps.blockchainReader.getReceiptsByHash(header.hash)
    body.transactionList.zipWithIndex.slice(from, from + limit).map((stx, i) => view(deps, header, stx, i, receipts))

  /** Whether a receipt says success; None for one of before EIP-658, which carries a state root and no status. */
  def succeeded(receipt: Receipt): Option[Boolean] = receipt.postTransactionStateHash match
    case SuccessOutcome => Some(true)
    case FailureOutcome => Some(false)
    case HashOutcome(_) => None

  private[mcp] def view(
      deps: McpDependencies,
      header: BlockHeader,
      stx: SignedTransaction,
      index: Int,
      held: Option[Seq[Receipt]]
  ): TxView =
    given BlockchainConfig = deps.blockchainConfig
    val receipts = held.filter(_.sizeIs > index)
    val receipt = receipts.map(_(index))
    val from = SignedTransaction.getSender(stx)
    val gasUsed = receipts.map { all =>
      val before = if index == 0 then BigInt(0) else all(index - 1).cumulativeGasUsed
      all(index).cumulativeGasUsed - before
    }
    // by the rules of the transaction's own block; from Amsterdam they ask who sent it
    val (intrinsicGas, calldataFloor) = stx.tx match
      case t: FrameTransaction => (Some(FrameTransaction.intrinsicGas(t)), Some(FrameTransaction.calldataFloorGas(t)))
      case t => from.map(StxLedger.intrinsicAndFloor(t, _, header)).fold((None, None))((i, f) => (Some(i), f))
    TxView(
      hash = stx.hash.value,
      header = header,
      index = index,
      from = from,
      to = stx.tx.receivingAddress,
      creates = stx.tx.isContractInit,
      value = stx.tx.value,
      nonce = stx.tx.nonce,
      gasLimit = stx.tx.gasLimit.value,
      inputBytes = stx.tx.payload.size,
      gasUsed = gasUsed,
      succeeded = receipt.flatMap(succeeded),
      logs = receipt.map(_.logs),
      logsBefore = receipts.fold(0)(_.iterator.take(index).map(_.logs.size).sum),
      payment = payment(stx.tx, header, gasUsed, receipt),
      created = from.filter(_ => stx.tx.isContractInit).map(CallErrors.createAddress(_, stx.tx.nonce)),
      input = stx.tx.payload,
      accessList = Transaction.accessList(stx.tx),
      authorizations = authorizations(stx.tx),
      intrinsicGas = intrinsicGas,
      calldataFloor = calldataFloor,
      actions = TxAction.of(stx.tx),
      frames = Some(stx.tx).collect { case t: FrameTransaction => t },
      frameReceipt = receipt.collect { case r: FrameTxReceipt => r }
    )

  /** An account at the best block: `account` is None for an address the state has nothing at. */
  final case class AccountView(address: Address, head: HeadView, account: Option[Account])

  /** The 20-byte address, or a refusal. */
  def address(text: String): Address = text.trim match
    case Address20(digits) => Address(ByteString(Hex.decode(digits)))
    case _ =>
      throw new McpArgumentError(s"not an address: ${McpStratumTools.clean(text, 80)} (expected 20 bytes of hex)")

  /** Reads it. A state that cannot be read now is thrown as its own fault: the resource leaves it to the controller,
    * whose JSON-RPC code it is, and the tool makes an error of its own of it.
    */
  def account(deps: McpDependencies, text: String): AccountView =
    val address = McpNodeReads.address(text)
    try
      // in a scope of reads (spec 018, B-238), and with the best block read again where the state moved under it
      StateRead
        .attemptingOrThrow {
          val head = HeadView(deps)
          head.header.map(h => AccountView(address, head, deps.blockchainReader.accountAt(h, address)))
        }
        .getOrElse(throw new McpToolError(McpErrorCode.NotSynced, "the header of the best block is not available"))
    catch
      case _: MissingNodeException =>
        throw new McpToolError(
          McpErrorCode.NotSynced,
          s"the state of $address is not available at the best block: the node is still syncing it"
        )

  // ---- arguments --------------------------------------------------------------------------------------------------

  /** Argument `key` as text. A number is taken as its digits: a model asked for a block often sends one. */
  def text(args: Option[JValue], key: String): Option[String] =
    args.fold[JValue](JNothing)(_ \ key) match
      case JNothing | JNull => None
      case JString(s)       => Some(s)
      case JInt(n)          => Some(n.toString)
      case JLong(n)         => Some(n.toString)
      case _                => throw new McpArgumentError(s"$key must be a string")

  def required(args: Option[JValue], key: String): String =
    text(args, key).filter(_.trim.nonEmpty).getOrElse(throw new McpArgumentError(s"$key is required"))

  /** Argument `key` as an integer from `min` to `max`, or `default` where it is not given. */
  def int(args: Option[JValue], key: String, default: Int, min: Int, max: Int): Int =
    text(args, key).fold(default) { s =>
      Try(s.trim.toInt).toOption
        .filter(n => n >= min && n <= max)
        .getOrElse(throw new McpArgumentError(s"$key must be an integer from $min to $max"))
    }

  /** Argument `key` as a list, empty where it is not given. */
  def list(args: Option[JValue], key: String): List[JValue] =
    args.fold[JValue](JNothing)(_ \ key) match
      case JNothing | JNull => Nil
      case JArray(items)    => items
      case _                => throw new McpArgumentError(s"$key must be an array")

  def flag(args: Option[JValue], key: String): Boolean =
    args.fold[JValue](JNothing)(_ \ key) match
      case JNothing | JNull => false
      case JBool(b)         => b
      case _                => throw new McpArgumentError(s"$key must be true or false")
