package com.chipprbots.ethereum.jsonrpc.mcp

import org.apache.pekko.util.Timeout

import cats.effect.IO

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*
import org.json4s.native.JsonMethods.pretty
import org.json4s.native.JsonMethods.render

import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.utils.BuildInfo
import com.chipprbots.ethereum.utils.NetworkType

/** A resource with a fixed URI. Its content is a JSON object, built as JSON: no text of a caller's or a peer's is ever
  * pasted into it.
  */
sealed abstract class McpFixedResource(val uri: String, val name: String, val description: String):
  def read(deps: McpDependencies)(implicit timeout: Timeout): IO[JValue]

/** A family of resources, by an RFC 6570 template with one variable at its end. */
sealed abstract class McpResourceFamily(prefix: String, variable: String, val name: String, val description: String):
  val uriTemplate: String = s"$prefix{$variable}"

  /** The variable's value where `uri` is one of the family's. */
  def matches(uri: String): Option[String] =
    Option.when(uri.startsWith(prefix) && uri.length > prefix.length)(uri.drop(prefix.length))

  def read(value: String, deps: McpDependencies): IO[JValue]

/** The sync status, for the resources and the structured answers. */
private object SyncJson:
  def apply(status: SyncProtocol.Status): JObject = status match
    case SyncProtocol.Status.Syncing(start, blocks, stateNodes) =>
      ("state" -> "syncing") ~
        ("startingBlock" -> Exact.number(start)) ~
        ("currentBlock" -> Exact.number(blocks.current)) ~
        ("targetBlock" -> Exact.number(blocks.target)) ~
        ("remainingBlocks" -> Exact.number((blocks.target - blocks.current).max(0))) ~
        ("stateNodes" -> stateNodes
          .filter(_.nonEmpty)
          .map(s => ("current" -> Exact.number(s.current)) ~ ("target" -> Exact.number(s.target))))
    case SyncProtocol.Status.SyncDone        => JObject("state" -> JString("synced"))
    case SyncProtocol.Status.NotSyncing      => JObject("state" -> JString("not_syncing"))
    case SyncProtocol.Status.Stopped(reason) => ("state" -> "stopped") ~ ("reason" -> McpStratumTools.clean(reason))

private object HeadJson:
  def apply(deps: McpDependencies): JObject =
    val head = deps.blockchainReader.getBestBlockHeader
    ("bestBlock" -> deps.blockchainReader.getBestBlockNumber) ~
      ("bestBlockTimestamp" -> head.map(_.unixTimestamp.toUnsignedBigInt)) ~
      ("bestBlockAgeSeconds" -> head.map(McpNodeReads.ageSeconds))

private object HeaderJson:
  def apply(h: BlockHeader, deps: McpDependencies): JObject =
    ("number" -> h.number.value) ~
      ("hash" -> McpNodeReads.hex(h.hash.value)) ~
      ("parentHash" -> McpNodeReads.hex(h.parentHash.value)) ~
      ("miner" -> McpNodeReads.hex(h.beneficiary)) ~
      ("difficulty" -> h.difficulty.toString) ~
      ("totalDifficulty" -> McpNodeReads.totalDifficulty(deps, h).map(_.toString)) ~
      ("gasLimit" -> h.gasLimit.value) ~
      ("gasUsed" -> h.gasUsed.value) ~
      ("baseFeePerGas" -> h.baseFee.map(_.toString)) ~
      ("timestamp" -> h.unixTimestamp.toUnsignedBigInt) ~
      // absent while only the header is here: SNAP publishes the pivot's header before its body (B-739)
      ("transactionCount" -> deps.blockchainReader.getBlockBodyByHash(h.hash).map(_.transactionList.size)) ~
      ("stateRoot" -> McpNodeReads.hex(h.stateRoot.value)) ~
      ("extraData" -> McpNodeReads.hex(h.extraData))

object NodeStatusResource
    extends McpFixedResource(
      "fukuii://node/status",
      "Node Status",
      "The node at a glance: sync state, best block and its age, and how many peers are connected and being dialled"
    ):
  def read(deps: McpDependencies)(implicit timeout: Timeout): IO[JValue] =
    // a part that could not be read is null with its reason beside it, never a value that reads as a fact
    IO.both(McpNodeReads.syncStatus(deps).attempt, McpNodeReads.peers(deps).attempt).map { (sync, peers) =>
      ("network" -> McpNodeReads.networkName(deps)) ~
        ("chainId" -> deps.blockchainConfig.chainId.value) ~
        ("networkId" -> deps.blockchainConfig.networkId) ~
        ("sync" -> sync.fold[JValue](_ => JNull, SyncJson(_))) ~
        ("syncError" -> sync.left.toOption.map(McpStratumTools.reason)) ~
        ("connectedPeers" -> peers.fold[JValue](_ => JNull, p => JInt(p.handshaked.size))) ~
        ("pendingPeers" -> peers.fold[JValue](_ => JNull, p => JInt(McpNodeReads.pendingCount(p)))) ~
        ("peersError" -> peers.left.toOption.map(McpStratumTools.reason)) ~
        HeadJson(deps)
    }

object NodeConfigResource
    extends McpFixedResource(
      "fukuii://node/config",
      "Node Configuration",
      "The node's version and its chain's configuration: network, consensus, chain id, code size " +
        "limits in force, and on ETC the monetary policy"
    ):
  def read(deps: McpDependencies)(implicit timeout: Timeout): IO[JValue] = IO {
    val cfg = deps.blockchainConfig
    val head = HeadView(deps)
    val rules = McpNodeReads.rules(deps, head)
    val monetary = Option.when(cfg.networkType == NetworkType.ETC)(
      ("eraDuration" -> cfg.monetaryPolicyConfig.eraDuration) ~
        ("rewardReductionRate" -> cfg.monetaryPolicyConfig.rewardReductionRate) ~
        ("firstEraBlockReward" -> cfg.monetaryPolicyConfig.firstEraBlockReward.toString)
    )
    ("version" -> BuildInfo.version) ~
      ("network" -> McpNodeReads.networkName(deps)) ~
      ("consensus" -> McpNodeReads.consensus(cfg)) ~
      ("chainId" -> cfg.chainId.value) ~
      ("networkId" -> cfg.networkId) ~
      ("accountStartNonce" -> cfg.accountStartNonce.toBigInt) ~
      // in force at the best block, where a fork may have changed what the chain began with
      ("maxCodeSize" -> rules.maxCodeSize) ~
      ("maxInitCodeSize" -> rules.maxInitCodeSize) ~
      ("inForceAtBlock" -> Exact.number(head.number)) ~
      ("monetaryPolicy" -> monetary)
  }

object SyncStatusResource
    extends McpFixedResource(
      "fukuii://sync/status",
      "Sync Status",
      "Synchronization state and progress, with the best block and its age"
    ):
  def read(deps: McpDependencies)(implicit timeout: Timeout): IO[JValue] =
    McpNodeReads.syncStatus(deps).map(status => SyncJson(status) ~ HeadJson(deps))

object ConnectedPeersResource
    extends McpFixedResource(
      "fukuii://peers/connected",
      "Connected Peers",
      "The connected peers with their client, protocol and head, those still being dialled, the configured limits, and " +
        "where the node listens"
    ):
  def read(deps: McpDependencies)(implicit timeout: Timeout): IO[JValue] =
    McpNodeReads.peerViews(deps).map { view =>
      def json(p: McpNodeReads.PeerView): JObject =
        ("id" -> p.id) ~
          ("address" -> p.address) ~
          ("direction" -> p.direction) ~
          ("status" -> p.status) ~
          ("client" -> p.client) ~
          ("capability" -> p.capability) ~
          ("snap" -> p.snap) ~
          ("head" -> p.head)
      val network = PeerNetwork(deps)
      val limits = deps.facts.peerLimits.map { l =>
        ("minOutgoing" -> l.minOutgoing) ~
          ("maxOutgoing" -> l.maxOutgoing) ~
          ("maxIncoming" -> l.maxIncoming) ~
          ("maxPending" -> l.maxPending)
      }
      ("connectedCount" -> view.connected.size) ~
        ("pendingCount" -> view.pending.size) ~
        ("limits" -> limits) ~
        ("listening" -> network.bound) ~
        ("toldToPeers" -> network.listening.flatMap(PeerNetwork.where)) ~
        ("discovery" -> network.discoveryBound) ~
        ("connected" -> view.connected.map(json)) ~
        ("pending" -> view.pending.map(json))
    }

object ForkScheduleResource
    extends McpFixedResource(
      "fukuii://chain/forks",
      "Fork Schedule",
      "The chain's hard forks by block number or time, whether each is active at the best block, when it began, and " +
        "what it changed"
    ):
  def read(deps: McpDependencies)(implicit timeout: Timeout): IO[JValue] = IO {
    val forks = McpNodeReads.forks(deps)
    val scheduled = forks.scheduled.map { f =>
      ("name" -> f.name) ~
        ((if f.byTime then "timestamp" else "block") -> f.at) ~
        ("active" -> f.active) ~
        ("activatedAt" -> f.activatedAt) ~
        ("summary" -> f.summary)
    }
    ("chainId" -> deps.blockchainConfig.chainId.value) ~
      ("forks" -> scheduled) ~
      ("notScheduled" -> forks.notScheduled)
  }

object LatestBlockResource
    extends McpFixedResource("fukuii://blockchain/latest", "Latest Block", "The node's best block"):
  def read(deps: McpDependencies)(implicit timeout: Timeout): IO[JValue] = IO {
    HeaderJson(
      deps.blockchainReader.getBestBlockHeader
        .getOrElse(throw new McpToolError(McpErrorCode.NotSynced, "the node has no block yet")),
      deps
    )
  }

object MiningStatusResource
    extends McpFixedResource(
      "fukuii://mining/status",
      "Mining Status",
      "This node's mining now: miners, hash rate, coinbase, its share of recent blocks, and the epochs with their DAGs"
    ):
  def read(deps: McpDependencies)(implicit timeout: Timeout): IO[JValue] =
    IO.blocking(MiningJson(MiningStatusTool.view(deps)))

/** A node's mining, for the resource and the structured answer. */
private object MiningJson:
  def apply(v: MiningView): JObject =
    val f = v.facts
    def epoch(number: Long, bytes: Long): JObject =
      ("epoch" -> number) ~ ("dagBytes" -> bytes) ~ ("dag" -> v.dagState(number))
    ("mining" -> v.by.nonEmpty) ~
      ("by" -> v.by) ~
      ("enabledInConfiguration" -> f.enabled) ~
      ("builtInMinerRunning" -> f.builtInRunning) ~
      ("reportedHashRate" -> Exact.number(f.hashRates.sum)) ~
      ("stratumHashRateEstimate" -> v.stratumHashRate.map(Exact.number)) ~
      ("coinbase" -> f.coinbase.map(_.toString)) ~
      ("recentBlocks" -> v.share.map(s => ("toCoinbase" -> s.own) ~ ("of" -> s.counted))) ~
      ("solutionsFoundSinceStart" -> f.blocksFound) ~
      ("currentEpoch" -> epoch(v.epoch.epoch, v.epoch.dagBytes)) ~
      ("nextEpoch" -> nextEpoch(v))

  def nextEpoch(v: MiningView): JObject =
    ("epoch" -> v.epoch.nextEpoch) ~
      ("dagBytes" -> v.epoch.nextDagBytes) ~
      ("dag" -> v.dagState(v.epoch.nextEpoch)) ~
      ("startsAtBlock" -> v.epoch.nextStart)

// --- Resource templates ---

object BlockResource
    extends McpResourceFamily(
      "fukuii://block/",
      "block",
      "Block",
      "A block's header by number (decimal or 0x hex), hash, 'latest' or 'earliest'"
    ):
  def read(value: String, deps: McpDependencies): IO[JValue] = IO {
    McpNodeReads
      .header(deps, value)
      .map(HeaderJson(_, deps))
      .getOrElse(throw new McpNotFound(s"Block not found: ${McpStratumTools.clean(value, 80)}"))
  }

object TransactionByHashResource
    extends McpResourceFamily(
      "fukuii://tx/",
      "hash",
      "Transaction by Hash",
      "A mined transaction: its block, type, sender, recipient or created contract, value, gas, fee paid and status"
    ):
  def read(value: String, deps: McpDependencies): IO[JValue] = IO {
    val hash = McpNodeReads.txHash(value)
    val t = McpNodeReads
      .transaction(deps, hash)
      .getOrElse(throw new McpNotFound(s"Transaction not found: ${McpNodeReads.hex(hash)}"))
    ("hash" -> McpNodeReads.hex(t.hash)) ~
      ("blockNumber" -> t.header.number.value) ~
      ("blockHash" -> McpNodeReads.hex(t.header.hash.value)) ~
      ("transactionIndex" -> t.index) ~
      ("succeeded" -> t.succeeded) ~
      ("from" -> t.from.map(_.toString)) ~
      ("to" -> t.to.map(_.toString)) ~
      ("value" -> t.value.toString) ~
      ("nonce" -> t.nonce) ~
      ("gasLimit" -> t.gasLimit) ~
      ("gasUsed" -> t.gasUsed) ~
      ("type" -> t.payment.kind) ~
      ("effectiveGasPrice" -> t.payment.price.toString) ~
      ("maxFeePerGas" -> t.payment.maxFee.map(_.toString)) ~
      ("maxPriorityFeePerGas" -> t.payment.maxTip.map(_.toString)) ~
      ("feePaidWei" -> t.payment.fee.map(_.toString)) ~
      ("createdContract" -> t.created.filter(_ => !t.succeeded.contains(false)).map(_.toString)) ~
      ("inputBytes" -> t.inputBytes) ~
      ("logCount" -> t.logs.map(_.size))
  }

object AccountByAddressResource
    extends McpResourceFamily(
      "fukuii://account/",
      "address",
      "Account by Address",
      "An account at the best block: balance, nonce and code hash"
    ):
  def read(value: String, deps: McpDependencies): IO[JValue] = IO {
    val view = McpNodeReads.account(deps, value)
    val account = view.account.getOrElse(Account.empty(deps.blockchainConfig.accountStartNonce))
    ("address" -> view.address.toString) ~
      ("block" -> view.head.number) ~
      ("exists" -> view.account.isDefined) ~
      ("nonce" -> account.nonce.toBigInt) ~
      ("balanceWei" -> account.balance.toBigInt.toString) ~
      ("balance" -> McpNodeReads.coins(account.balance.toBigInt)) ~
      ("currency" -> McpNodeReads.currency(deps.blockchainConfig)) ~
      ("hasCode" -> (account.codeHash != Account.EmptyCodeHash)) ~
      ("storageRoot" -> McpNodeReads.hex(account.storageRoot.value)) ~
      ("codeHash" -> McpNodeReads.hex(account.codeHash.value))
  }

// --- Resource Registry ---

object McpResourceRegistry:

  val MimeType: String = "application/json"

  private val common: List[McpFixedResource] = List(
    NodeStatusResource,
    NodeConfigResource,
    SyncStatusResource,
    ConnectedPeersResource,
    LatestBlockResource,
    ForkScheduleResource
  )

  /** The resources a node on this family of chains lists and answers. */
  def resourcesFor(networkType: NetworkType): List[McpFixedResource] = networkType match
    case NetworkType.ETC => common :+ MiningStatusResource
    case NetworkType.ETH => common

  val templates: List[McpResourceFamily] = List(BlockResource, TransactionByHashResource, AccountByAddressResource)

  /** The content of `uri`, as JSON text; [[McpNotFound]] for a URI the node has nothing at. */
  def readResource(uri: String, deps: McpDependencies)(implicit timeout: Timeout): IO[String] =
    val fixed = resourcesFor(deps.blockchainConfig.networkType).find(_.uri == uri).map(_.read(deps))
    def templated = templates.collectFirst(Function.unlift(t => t.matches(uri).map(t.read(_, deps))))
    fixed
      .orElse(templated)
      .getOrElse(IO.raiseError(new McpNotFound(s"Unknown resource: ${McpStratumTools.clean(uri)}")))
      .map(json => pretty(render(json)))
