package com.chipprbots.ethereum.jsonrpc.mcp

import org.apache.pekko.actor.typed
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO

import scala.annotation.unused
import scala.concurrent.ExecutionContext
import scala.util.Try

import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps
import com.chipprbots.ethereum.jsonrpc.CanonicalTxLookup
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.jsonrpc.StateRead
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.utils.BuildInfo
import com.chipprbots.ethereum.utils.ByteStringUtils

import AkkaTaskOps.*

// --- Static Resources ---

object NodeStatusResource:
  val uri = "fukuii://node/status"
  val name = "Node Status"
  val description: Some[String] = Some("Current status of the Fukuii node including sync state and peer count")
  val mimeType: Some[String] = Some("application/json")

  def read(deps: McpDependencies)(implicit timeout: Timeout, @unused ec: ExecutionContext): IO[String] =
    given scheduler: typed.Scheduler = deps.scheduler
    val syncStatusIO = deps.syncController.askForTyped[SyncProtocol.Status](replyTo =>
      SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo))
    )
    val peersIO = deps.peerManager.askForTyped[PeerManagerActor.Peers](PeerManagerActor.GetPeersCmd(_))

    for
      syncStatus <- syncStatusIO.recover { case _ => SyncProtocol.Status.NotSyncing }
      peers <- peersIO.recover { case _ => PeerManagerActor.Peers(Map.empty) }
    yield
      val bestBlock = deps.blockchainReader.getBestBlockNumber
      val peerCount = peers.peers.size
      val handshakedCount = peers.handshaked.size
      val (syncing, syncState) = syncStatus match
        case SyncProtocol.Status.Syncing(start, blocks, _) =>
          (
            true,
            s""""syncing", "startBlock": $start, "currentBlock": ${blocks.current}, "targetBlock": ${blocks.target}"""
          )
        case SyncProtocol.Status.SyncDone   => (false, """"synced"""")
        case SyncProtocol.Status.NotSyncing => (false, """"not_syncing"""")
        case SyncProtocol.Status.Stopped(_) => (false, """"stopped"""")
      s"""{
        |  "running": true,
        |  "syncing": $syncing,
        |  "syncState": $syncState,
        |  "bestBlock": $bestBlock,
        |  "peerCount": $peerCount,
        |  "handshakedPeers": $handshakedCount,
        |  "networkId": ${deps.blockchainConfig.networkId},
        |  "chainId": ${deps.blockchainConfig.chainId}
        |}""".stripMargin

object NodeConfigResource:
  val uri = "fukuii://node/config"
  val name = "Node Configuration"
  val description: Some[String] = Some("Current node configuration including chain ID, network, and monetary policy")
  val mimeType: Some[String] = Some("application/json")

  def read(deps: McpDependencies): IO[String] = IO {
    val cfg = deps.blockchainConfig
    s"""{
      |  "chainId": ${cfg.chainId},
      |  "networkId": ${cfg.networkId},
      |  "network": "${cfg.chainId.value match
        case id if id == BigInt(1)           => "ethereum"; case id if id == BigInt(61)     => "etc"
        case id if id == BigInt(63)          => "mordor"; case id if id == BigInt(11155111) => "sepolia"
        case id if id == BigInt(7091047534L) => "plataberget"
        case id if id == BigInt(560048)      => "hoodi"
        case id if id == BigInt(705632405)   => "hegota-devnet-0"
        case id                              => s"chain-$id"
      }",
      |  "accountStartNonce": ${cfg.accountStartNonce},
      |  "maxCodeSize": ${cfg.maxCodeSize.map(_.toString).getOrElse("null")},
      |  "monetaryPolicy": {
      |    "eraDuration": ${cfg.monetaryPolicyConfig.eraDuration},
      |    "rewardReductionRate": ${cfg.monetaryPolicyConfig.rewardReductionRate},
      |    "firstEraBlockReward": "${cfg.monetaryPolicyConfig.firstEraBlockReward}"
      |  },
      |  "version": "${BuildInfo.version}",
      |  "scalaVersion": "${BuildInfo.scalaVersion}"
      |}""".stripMargin
  }

object SyncStatusResource:
  val uri = "fukuii://sync/status"
  val name = "Sync Status"
  val description: Some[String] = Some("Current blockchain synchronization status and progress")
  val mimeType: Some[String] = Some("application/json")

  def read(deps: McpDependencies)(implicit timeout: Timeout, @unused ec: ExecutionContext): IO[String] =
    given scheduler: typed.Scheduler = deps.scheduler
    deps.syncController
      .askForTyped[SyncProtocol.Status](replyTo => SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo)))
      .recover { case _ =>
        SyncProtocol.Status.NotSyncing
      }
      .map { status =>
        val bestBlock = deps.blockchainReader.getBestBlockNumber
        status match
          case SyncProtocol.Status.Syncing(start, blocks, stateNodes) =>
            val pct =
              if blocks.target > 0 then f"${(blocks.current.toDouble / blocks.target.toDouble * 100)}%.2f" else "0"
            val stateJson = stateNodes
              .filter(_.nonEmpty)
              .map(s => s""", "stateNodes": {"current": ${s.current}, "target": ${s.target}}""")
              .getOrElse("")
            s"""{
            |  "syncing": true,
            |  "mode": "fast",
            |  "startingBlock": $start,
            |  "currentBlock": ${blocks.current},
            |  "targetBlock": ${blocks.target},
            |  "remainingBlocks": ${blocks.target - blocks.current},
            |  "progressPercent": $pct$stateJson
            |}""".stripMargin
          case SyncProtocol.Status.SyncDone =>
            s"""{
            |  "syncing": false,
            |  "mode": "regular",
            |  "bestBlock": $bestBlock,
            |  "status": "synced"
            |}""".stripMargin
          case SyncProtocol.Status.NotSyncing =>
            s"""{
            |  "syncing": false,
            |  "mode": "idle",
            |  "bestBlock": $bestBlock,
            |  "status": "not_syncing"
            |}""".stripMargin
          case SyncProtocol.Status.Stopped(reason) =>
            s"""{
            |  "syncing": false,
            |  "mode": "stopped",
            |  "bestBlock": $bestBlock,
            |  "status": "stopped",
            |  "reason": ${org.json4s.native.JsonMethods.compact(
                org.json4s.native.JsonMethods.render(org.json4s.JString(reason))
              )}
            |}""".stripMargin
      }

object ConnectedPeersResource:
  val uri = "fukuii://peers/connected"
  val name = "Connected Peers"
  val description: Some[String] = Some("List of currently connected peers with addresses and status")
  val mimeType: Some[String] = Some("application/json")

  def read(deps: McpDependencies)(implicit timeout: Timeout, @unused ec: ExecutionContext): IO[String] =
    given scheduler: typed.Scheduler = deps.scheduler
    deps.peerManager
      .askForTyped[PeerManagerActor.Peers](PeerManagerActor.GetPeersCmd(_))
      .recover { case _ =>
        PeerManagerActor.Peers(Map.empty)
      }
      .map { peers =>
        val peerEntries = peers.peers.toList.sortBy(_._1.id.value).map { case (peer, status) =>
          val direction = if peer.incomingConnection then "inbound" else "outbound"
          val addr = peer.remoteAddress.toString
          val statusStr = status match
            case com.chipprbots.ethereum.network.PeerActor.Status.Handshaked     => "handshaked"
            case com.chipprbots.ethereum.network.PeerActor.Status.Connecting     => "connecting"
            case com.chipprbots.ethereum.network.PeerActor.Status.Disconnected   => "disconnected"
            case _: com.chipprbots.ethereum.network.PeerActor.Status.Handshaking => "handshaking"
            case _                                                               => "idle"
          s"""    {"id": "${peer.id.value}", "address": "$addr", "direction": "$direction", "status": "$statusStr"}"""
        }
        s"""{
        |  "count": ${peers.peers.size},
        |  "handshakedCount": ${peers.handshaked.size},
        |  "peers": [
        |${peerEntries.mkString(",\n")}
        |  ]
        |}""".stripMargin
      }

object MiningRpcResource:
  val uri = "fukuii://mining/rpc"
  val name = "Mining RPC Endpoints"
  val description: Some[String] = Some("Mining JSON-RPC method coverage and usage information")
  val mimeType: Some[String] = Some("application/json")

  def read(): IO[String] =
    IO.pure("""{
      |  "endpoints": [
      |    {"method": "eth_mining", "description": "Check if the node is mining", "params": []},
      |    {"method": "eth_hashrate", "description": "Get the current hash rate", "params": []},
      |    {"method": "eth_getWork", "description": "Get current work package (powHash, dagSeed, target)", "params": []},
      |    {"method": "eth_coinbase", "description": "Get the coinbase (etherbase) address", "params": []},
      |    {"method": "eth_submitWork", "description": "Submit a proof-of-work solution", "params": ["nonce", "powHash", "mixDigest"]},
      |    {"method": "eth_submitHashrate", "description": "Submit external hashrate for monitoring", "params": ["hashrate", "id"]},
      |    {"method": "miner_start", "description": "Start mining", "params": ["threadCount (optional)"]},
      |    {"method": "miner_stop", "description": "Stop mining", "params": []},
      |    {"method": "miner_getStatus", "description": "Get mining status", "params": []},
      |    {"method": "miner_setEtherbase", "description": "Set the coinbase (etherbase) address", "params": ["address"]}
      |  ],
      |  "note": "miner_* methods need the miner namespace to be enabled for the endpoint (not served over HTTP and WebSocket by default)"
      |}""".stripMargin)

object LatestBlockResource:
  val uri = "fukuii://blockchain/latest"
  val name = "Latest Block"
  val description: Some[String] = Some("Information about the latest block on the chain")
  val mimeType: Some[String] = Some("application/json")

  def read(deps: McpDependencies): IO[String] = IO {
    val bestBlock = deps.blockchainReader.getBestBlock
    bestBlock match
      case Some(block) =>
        val h = block.header
        val td = deps.blockchainReader
          .getChainWeightByHash(h.hash)
          .map(_.totalDifficulty.toString)
          .getOrElse("unknown")
        val txCount = block.body.transactionList.size
        s"""{
          |  "number": ${h.number},
          |  "hash": "${ByteStringUtils.hash2string(h.hash.value)}",
          |  "parentHash": "${ByteStringUtils.hash2string(h.parentHash.value)}",
          |  "miner": "0x${org.bouncycastle.util.encoders.Hex.toHexString(h.beneficiary.toArray)}",
          |  "difficulty": "${h.difficulty}",
          |  "totalDifficulty": "$td",
          |  "gasLimit": ${h.gasLimit},
          |  "gasUsed": ${h.gasUsed},
          |  "timestamp": ${h.unixTimestamp.toUnsignedBigInt},
          |  "transactionCount": $txCount,
          |  "stateRoot": "${ByteStringUtils.hash2string(h.stateRoot.value)}",
          |  "extraData": "0x${org.bouncycastle.util.encoders.Hex.toHexString(h.extraData.toArray)}"
          |}""".stripMargin
      case None =>
        """{"error": "No blocks available"}"""
  }

// --- URI-Templated Resources ---

object BlockByNumberResource:
  val uri = "fukuii://block/{number}"
  val name = "Block by Number"
  val description: Some[String] = Some("Get a specific block by its number")
  val mimeType: Some[String] = Some("application/json")

  def read(number: BigInt, deps: McpDependencies): IO[String] = IO {
    deps.blockchainReader.getBlockHeaderByNumber(number) match
      case Some(h) =>
        val td = deps.blockchainReader
          .getChainWeightByHash(h.hash)
          .map(_.totalDifficulty.toString)
          .getOrElse("unknown")
        s"""{
          |  "number": ${h.number},
          |  "hash": "${ByteStringUtils.hash2string(h.hash.value)}",
          |  "parentHash": "${ByteStringUtils.hash2string(h.parentHash.value)}",
          |  "miner": "0x${org.bouncycastle.util.encoders.Hex.toHexString(h.beneficiary.toArray)}",
          |  "difficulty": "${h.difficulty}",
          |  "totalDifficulty": "$td",
          |  "gasLimit": ${h.gasLimit},
          |  "gasUsed": ${h.gasUsed},
          |  "timestamp": ${h.unixTimestamp.toUnsignedBigInt},
          |  "stateRoot": "${ByteStringUtils.hash2string(h.stateRoot.value)}",
          |  "extraData": "0x${org.bouncycastle.util.encoders.Hex.toHexString(h.extraData.toArray)}"
          |}""".stripMargin
      case None =>
        s"""{"error": "Block $number not found"}"""
  }

object TransactionByHashResource:
  val uri = "fukuii://tx/{hash}"
  val name = "Transaction by Hash"
  val description: Some[String] = Some("Get transaction location by its hash")
  val mimeType: Some[String] = Some("application/json")

  def read(hashStr: String, deps: McpDependencies): IO[String] = IO {
    val hashBytes =
      Try(org.bouncycastle.util.encoders.Hex.decode(hashStr.stripPrefix("0x"))).getOrElse(Array.empty[Byte])
    if hashBytes.length != 32 then s"""{"error": "Invalid transaction hash: $hashStr"}"""
    else
      CanonicalTxLookup(deps.transactionMappingStorage, deps.blockchainReader, ByteString(hashBytes)) match
        case Some(found) =>
          s"""{
            |  "hash": "$hashStr",
            |  "blockHash": "${ByteStringUtils.hash2string(found.block.header.hash.value)}",
            |  "transactionIndex": ${found.txIndex}
            |}""".stripMargin
        case None =>
          s"""{"error": "Transaction not found: $hashStr"}"""
  }

object AccountByAddressResource:
  val uri = "fukuii://account/{address}"
  val name = "Account by Address"
  val description: Some[String] = Some("Get account state (nonce, balance) by address at the latest block")
  val mimeType: Some[String] = Some("application/json")

  def read(addrStr: String, deps: McpDependencies): IO[String] = IO {
    Try {
      val addrBytes = org.bouncycastle.util.encoders.Hex.decode(addrStr.stripPrefix("0x"))
      val address = Address(org.apache.pekko.util.ByteString(addrBytes))
      // in a scope of reads (spec 018, B-238): the disk may have moved past the best block read here
      val (blockNum, accountOpt) = StateRead.scoped {
        val blockNum = deps.blockchainReader.getBestBlockNumber
        blockNum -> deps.blockchainReader.getBlockHeaderByNumber(blockNum).flatMap { head =>
          deps.blockchainReader.accountAt(head, address)
        }
      }
      accountOpt match
        case Some(account) =>
          val balanceEtc = BigDecimal(account.balance.toBigInt) / BigDecimal("1000000000000000000")
          s"""{
            |  "address": "$addrStr",
            |  "block": $blockNum,
            |  "nonce": ${account.nonce},
            |  "balance": "${account.balance}",
            |  "balanceETC": "$balanceEtc",
            |  "storageRoot": "${ByteStringUtils.hash2string(account.storageRoot.value)}",
            |  "codeHash": "${ByteStringUtils.hash2string(account.codeHash.value)}"
            |}""".stripMargin
        case None =>
          s"""{
            |  "address": "$addrStr",
            |  "block": $blockNum,
            |  "status": "empty"
            |}""".stripMargin
    }.recover {
      case _: MissingNodeException => s"""{"error": "Account state unavailable (node is syncing)"}"""
      case e: Exception            => s"""{"error": "Error querying account: ${e.getMessage}"}"""
    }.get
  }

// --- Resource Registry ---

object McpResourceRegistry:

  def getAllResources(): List[McpResourceDefinition] = List(
    McpResourceDefinition(
      NodeStatusResource.uri,
      NodeStatusResource.name,
      NodeStatusResource.description,
      NodeStatusResource.mimeType
    ),
    McpResourceDefinition(
      NodeConfigResource.uri,
      NodeConfigResource.name,
      NodeConfigResource.description,
      NodeConfigResource.mimeType
    ),
    McpResourceDefinition(
      SyncStatusResource.uri,
      SyncStatusResource.name,
      SyncStatusResource.description,
      SyncStatusResource.mimeType
    ),
    McpResourceDefinition(
      ConnectedPeersResource.uri,
      ConnectedPeersResource.name,
      ConnectedPeersResource.description,
      ConnectedPeersResource.mimeType
    ),
    McpResourceDefinition(
      MiningRpcResource.uri,
      MiningRpcResource.name,
      MiningRpcResource.description,
      MiningRpcResource.mimeType
    ),
    McpResourceDefinition(
      LatestBlockResource.uri,
      LatestBlockResource.name,
      LatestBlockResource.description,
      LatestBlockResource.mimeType
    ),
    McpResourceDefinition(
      BlockByNumberResource.uri,
      BlockByNumberResource.name,
      BlockByNumberResource.description,
      BlockByNumberResource.mimeType
    ),
    McpResourceDefinition(
      TransactionByHashResource.uri,
      TransactionByHashResource.name,
      TransactionByHashResource.description,
      TransactionByHashResource.mimeType
    ),
    McpResourceDefinition(
      AccountByAddressResource.uri,
      AccountByAddressResource.name,
      AccountByAddressResource.description,
      AccountByAddressResource.mimeType
    )
  )

  def readResource(
      uri: String,
      deps: McpDependencies
  )(implicit timeout: Timeout, ec: ExecutionContext): Either[String, IO[String]] =
    uri match
      case NodeStatusResource.uri     => Right(NodeStatusResource.read(deps))
      case NodeConfigResource.uri     => Right(NodeConfigResource.read(deps))
      case SyncStatusResource.uri     => Right(SyncStatusResource.read(deps))
      case ConnectedPeersResource.uri => Right(ConnectedPeersResource.read(deps))
      case MiningRpcResource.uri      => Right(MiningRpcResource.read())
      case LatestBlockResource.uri    => Right(LatestBlockResource.read(deps))
      case s if s.startsWith("fukuii://block/") =>
        val numStr = s.stripPrefix("fukuii://block/")
        Try(BigInt(numStr)).toOption match
          case Some(n) => Right(BlockByNumberResource.read(n, deps))
          case None    => Left(s"Invalid block number: $numStr")
      case s if s.startsWith("fukuii://tx/") =>
        val hash = s.stripPrefix("fukuii://tx/")
        Right(TransactionByHashResource.read(hash, deps))
      case s if s.startsWith("fukuii://account/") =>
        val addr = s.stripPrefix("fukuii://account/")
        Right(AccountByAddressResource.read(addr, deps))
      case _ => Left(s"Unknown resource: $uri")

case class McpResourceDefinition(
    uri: String,
    name: String,
    description: Option[String],
    mimeType: Option[String]
)
