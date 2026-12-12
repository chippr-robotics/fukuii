package com.chipprbots.ethereum.jsonrpc.mcp

import org.apache.pekko.actor.typed
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO

import scala.annotation.unused
import scala.concurrent.ExecutionContext
import scala.util.Try

import org.json4s.DefaultFormats
import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*
import org.json4s.jvalue2extractable
import org.json4s.jvalue2monadic

import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps
import com.chipprbots.ethereum.jsonrpc.CanonicalTxLookup
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.jsonrpc.McpService.*
import com.chipprbots.ethereum.jsonrpc.StateRead
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.utils.BuildInfo
import com.chipprbots.ethereum.utils.ByteStringUtils

import AkkaTaskOps.*

implicit private val formats: org.json4s.Formats = DefaultFormats

// --- Status Tools (replace stubs) ---

object NodeInfoTool:
  val name = "mcp_node_info"
  val description: Some[String] = Some(
    "Get detailed information about the Fukuii ETC node including version, network, and build info"
  )

  def execute(deps: McpDependencies): IO[String] =
    val networkName =
      deps.blockchainConfig.chainId.value match
        case id if id == BigInt(1)        => "Ethereum Mainnet"
        case id if id == BigInt(61)       => "ETC Mainnet"
        case id if id == BigInt(63)       => "Mordor Testnet"
        case id if id == BigInt(11155111) => "Sepolia Testnet"
        case id                           => s"Chain $id"
    IO.pure(s"""Fukuii Node Information:
      |  Version: ${BuildInfo.version}
      |  Scala Version: ${BuildInfo.scalaVersion}
      |  Git Commit: ${BuildInfo.gitHeadCommit}
      |  Git Branch: ${BuildInfo.gitCurrentBranch}
      |  Network: $networkName
      |  Chain ID: ${deps.blockchainConfig.chainId}
      |  Network ID: ${deps.blockchainConfig.networkId}
      |  Client ID: Fukuii/${BuildInfo.version}""".stripMargin)

object NodeStatusTool:
  val name = "mcp_node_status"
  val description: Some[String] = Some(
    "Get the current status of the Fukuii node including sync state, peer count, and block numbers"
  )

  def execute(deps: McpDependencies)(implicit timeout: Timeout, @unused ec: ExecutionContext): IO[String] =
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
      val (syncState, progress) = syncStatus match
        case SyncProtocol.Status.Syncing(start, blocks, _) =>
          val pct =
            if blocks.target > 0 then f"${(blocks.current.toDouble / blocks.target.toDouble * 100)}%.1f%%" else "N/A"
          (s"Syncing (from block $start)", s"Block ${blocks.current}/${blocks.target} ($pct)")
        case SyncProtocol.Status.SyncDone        => ("Synced", "Complete")
        case SyncProtocol.Status.NotSyncing      => ("Not syncing", "N/A")
        case SyncProtocol.Status.Stopped(reason) => ("Stopped", reason)
      s"""Node Status:
        |  Running: true
        |  Sync State: $syncState
        |  Sync Progress: $progress
        |  Best Block: $bestBlock
        |  Peers: $peerCount total ($handshakedCount handshaked)""".stripMargin

object BlockchainInfoTool:
  val name = "mcp_blockchain_info"
  val description: Some[String] = Some(
    "Get information about the blockchain state including best block, total difficulty, and genesis hash"
  )

  def execute(deps: McpDependencies): IO[String] = IO {
    val bestBlockNum = deps.blockchainReader.getBestBlockNumber
    val bestBlock = deps.blockchainReader.getBestBlock
    val bestHash = bestBlock.map(b => ByteStringUtils.hash2string(b.header.hash.value)).getOrElse("unknown")
    val td = bestBlock
      .flatMap(b => deps.blockchainReader.getChainWeightByHash(b.header.hash))
      .map(_.totalDifficulty.toString)
      .getOrElse("unknown")
    val genesisHash = deps.blockchainReader
      .getBlockHeaderByNumber(0)
      .map(h => ByteStringUtils.hash2string(h.hash.value))
      .getOrElse("unknown")
    s"""Blockchain Information:
      |  Network: ${deps.blockchainConfig.chainId.value match
        case id if id == BigInt(1)        => "Ethereum Mainnet"
        case id if id == BigInt(61)       => "Ethereum Classic (ETC)"
        case id if id == BigInt(63)       => "Mordor Testnet (ETC)"
        case id if id == BigInt(11155111) => "Sepolia Testnet (ETH)"
        case id                           => s"Chain $id"
      }
      |  Best Block Number: $bestBlockNum
      |  Best Block Hash: $bestHash
      |  Chain ID: ${deps.blockchainConfig.chainId}
      |  Total Difficulty: $td
      |  Genesis Hash: $genesisHash""".stripMargin
  }

object SyncStatusTool:
  val name = "mcp_sync_status"
  val description: Some[String] = Some(
    "Get detailed synchronization status including mode, progress, and remaining blocks"
  )

  def execute(deps: McpDependencies)(implicit timeout: Timeout, @unused ec: ExecutionContext): IO[String] =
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
            val remaining = blocks.target - blocks.current
            val pct =
              if blocks.target > 0 then f"${(blocks.current.toDouble / blocks.target.toDouble * 100)}%.1f%%" else "N/A"
            val stateInfo =
              stateNodes.filter(_.nonEmpty).map(s => s"\n  State Nodes: ${s.current}/${s.target}").getOrElse("")
            s"""Sync Status:
            |  Mode: Fast/SNAP Sync
            |  Syncing: true
            |  Starting Block: $start
            |  Current Block: ${blocks.current}
            |  Target Block: ${blocks.target}
            |  Remaining Blocks: $remaining
            |  Progress: $pct$stateInfo""".stripMargin
          case SyncProtocol.Status.SyncDone =>
            s"""Sync Status:
            |  Mode: Regular Sync
            |  Syncing: false
            |  Best Block: $bestBlock
            |  Status: Fully synced""".stripMargin
          case SyncProtocol.Status.NotSyncing =>
            s"""Sync Status:
            |  Mode: Not syncing
            |  Syncing: false
            |  Best Block: $bestBlock
            |  Status: Idle""".stripMargin
          case SyncProtocol.Status.Stopped(reason) =>
            s"""Sync Status:
            |  Mode: Stopped
            |  Syncing: false
            |  Best Block: $bestBlock
            |  Status: Stopped: $reason""".stripMargin
      }

object PeerListTool:
  val name = "mcp_peer_list"
  val description: Some[String] = Some(
    "List all connected peers with their addresses, status, and connection direction"
  )

  def execute(deps: McpDependencies)(implicit timeout: Timeout, @unused ec: ExecutionContext): IO[String] =
    given scheduler: typed.Scheduler = deps.scheduler
    deps.peerManager
      .askForTyped[PeerManagerActor.Peers](PeerManagerActor.GetPeersCmd(_))
      .recover { case _ =>
        PeerManagerActor.Peers(Map.empty)
      }
      .map { peers =>
        if peers.peers.isEmpty then "Connected Peers: 0\n  No peers connected."
        else
          val peerLines = peers.peers.toList.sortBy(_._1.id.value).map { case (peer, status) =>
            val direction = if peer.incomingConnection then "inbound" else "outbound"
            val addr = peer.remoteAddress.toString
            val statusStr = status match
              case com.chipprbots.ethereum.network.PeerActor.Status.Handshaked   => "handshaked"
              case com.chipprbots.ethereum.network.PeerActor.Status.Connecting   => "connecting"
              case com.chipprbots.ethereum.network.PeerActor.Status.Disconnected => "disconnected"
              case s: com.chipprbots.ethereum.network.PeerActor.Status.Handshaking =>
                s"handshaking (retry ${s.numRetries})"
              case _ => "idle"
            s"  ${peer.id.value}: $addr ($direction, $statusStr)"
          }
          s"Connected Peers: ${peers.peers.size}\n${peerLines.mkString("\n")}"
      }

object SetEtherbaseTool:
  val name = "mcp_etherbase_info"
  val description: Some[String] = Some(
    "Get information about setting the etherbase (coinbase) address for mining rewards via JSON-RPC"
  )

  def execute(): IO[String] =
    IO.pure(s"""Etherbase (Coinbase) Configuration:
      |  Method: miner_setEtherbase (eth_setEtherbase is a deprecated alias)
      |  Description: Sets the coinbase address for mining rewards
      |  Usage: Send JSON-RPC request with method "miner_setEtherbase" and address parameter
      |  Example: {"jsonrpc":"2.0","method":"miner_setEtherbase","params":["0x1234..."],"id":1}
      |  Requires: the `miner` namespace, which HTTP and WebSocket do not serve unless it is listed in
      |            fukuii.network.rpc.http.apis (or ws.apis); IPC serves it by default
      |  Note: Changes take effect immediately for newly generated blocks""".stripMargin)

object MiningRpcSummaryTool:
  val name = "mcp_mining_rpc_summary"
  val description: Some[String] = Some("List mining RPC endpoints and their usage")

  def execute(): IO[String] =
    IO.pure("""Mining RPC Endpoints:
      |  eth_mining -> Check if the node is mining
      |  eth_hashrate -> Get the current hash rate
      |  eth_getWork -> Get current work package (powHash, dagSeed, target)
      |  eth_coinbase -> Get the coinbase (etherbase) address
      |  eth_submitWork -> Submit a proof-of-work solution (nonce, powHash, mixDigest)
      |  eth_submitHashrate -> Submit external hashrate for monitoring
      |  miner_start -> Start mining (params: optional thread count)
      |  miner_stop -> Stop mining
      |  miner_getStatus -> Get mining status (isMining, coinbase, hashRate)
      |  miner_setEtherbase -> Set the coinbase (etherbase) address
      |
      |The miner_* methods need the `miner` namespace, which HTTP and WebSocket do not serve unless it is listed in
      |fukuii.network.rpc.http.apis (or ws.apis); IPC serves it by default. The eth_* methods are served by default.
      |""".stripMargin)

// --- Blockchain Query Tools (new) ---

object GetBlockTool:
  val name = "get_block"
  val description: Some[String] = Some(
    "Get block information by number, hash, or 'latest'. Returns header details including hash, parent, miner, gas, and timestamps."
  )

  val inputSchema: JValue =
    ("type" -> "object") ~
      ("properties" -> ("block" -> (("type" -> "string") ~ ("description" -> "Block number, block hash (0x-prefixed), or 'latest'")))) ~
      ("required" -> List("block"))

  def execute(args: Option[JValue], deps: McpDependencies): IO[String] = IO {
    val blockArg = args.flatMap(a => (a \ "block").extractOpt[String]).getOrElse("latest")
    val headerOpt = blockArg.toLowerCase match
      case "latest" =>
        // the best header, which SNAP publishes before its body (the pivot): as by hash and by number (B-739)
        deps.blockchainReader.getBestBlockHeader
      case s if s.startsWith("0x") && s.length > 10 =>
        val hash = org.apache.pekko.util.ByteString(org.bouncycastle.util.encoders.Hex.decode(s.drop(2)))
        // by its header, as by number: headers are answered at every height (spec 018 C9 d7)
        deps.blockchainReader.getBlockHeaderByHash(BlockHash(hash))
      case s =>
        Try(BigInt(s)).toOption.flatMap(n => deps.blockchainReader.getBlockHeaderByNumber(n))
    headerOpt match
      case Some(h) =>
        val td = deps.blockchainReader.getChainWeightByHash(h.hash).map(_.totalDifficulty.toString).getOrElse("unknown")
        // uint64 bit pattern -> unsigned decimal for the raw Timestamp number below (see Timestamp.scala).
        // The Instant conversion stays on the signed value on purpose: java.time.Instant's epoch-second
        // range (roughly +/-31.7e15 s) is far too small to hold a true uint64 value near 2^64 at all, so
        // there is no unsigned rendering of it that wouldn't throw DateTimeException.
        val unsignedTimestamp = java.lang.Long.toUnsignedString(h.unixTimestamp.toLong)
        s"""Block #${h.number}:
          |  Hash: ${ByteStringUtils.hash2string(h.hash.value)}
          |  Parent: ${ByteStringUtils.hash2string(h.parentHash.value)}
          |  Miner: 0x${org.bouncycastle.util.encoders.Hex.toHexString(h.beneficiary.toArray)}
          |  Difficulty: ${h.difficulty}
          |  Total Difficulty: $td
          |  Gas Limit: ${h.gasLimit}
          |  Gas Used: ${h.gasUsed}
          |  Timestamp: $unsignedTimestamp (${java.time.Instant.ofEpochSecond(h.unixTimestamp.toLong)})
          |  Transactions Root: ${ByteStringUtils.hash2string(h.transactionsRoot.value)}
          |  State Root: ${ByteStringUtils.hash2string(h.stateRoot.value)}
          |  Extra Data: 0x${org.bouncycastle.util.encoders.Hex.toHexString(h.extraData.toArray)}""".stripMargin
      case None => s"Block not found: $blockArg"
  }

object GetTransactionTool:
  val name = "get_transaction"
  val description: Some[String] = Some(
    "Get transaction location by hash. Returns the block hash and transaction index where the transaction was included."
  )

  val inputSchema: JValue =
    ("type" -> "object") ~
      ("properties" -> ("hash" -> (("type" -> "string") ~ ("description" -> "Transaction hash (0x-prefixed)")))) ~
      ("required" -> List("hash"))

  def execute(args: Option[JValue], deps: McpDependencies): IO[String] = IO {
    val hashStr = args.flatMap(a => (a \ "hash").extractOpt[String]).getOrElse("")
    val hashBytes =
      Try(org.bouncycastle.util.encoders.Hex.decode(hashStr.stripPrefix("0x"))).getOrElse(Array.empty[Byte])
    if hashBytes.length != 32 then s"Invalid transaction hash: $hashStr (expected 32 bytes)"
    else
      CanonicalTxLookup(deps.transactionMappingStorage, deps.blockchainReader, ByteString(hashBytes)) match
        case Some(found) =>
          s"""Transaction Found:
            |  Hash: $hashStr
            |  Block Hash: ${ByteStringUtils.hash2string(found.block.header.hash.value)}
            |  Transaction Index: ${found.txIndex}""".stripMargin
        case None =>
          s"Transaction not found: $hashStr"
  }

object GetAccountTool:
  val name = "get_account"
  val description: Some[String] = Some(
    "Get account state (nonce, balance) at the current best block. May fail during sync if state is unavailable."
  )

  val inputSchema: JValue =
    ("type" -> "object") ~
      ("properties" -> ("address" -> (("type" -> "string") ~ ("description" -> "Account address (0x-prefixed)")))) ~
      ("required" -> List("address"))

  def execute(args: Option[JValue], deps: McpDependencies): IO[String] = IO {
    val addrStr = args.flatMap(a => (a \ "address").extractOpt[String]).getOrElse("")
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
          s"""Account: $addrStr
            |  Block: $blockNum
            |  Nonce: ${account.nonce}
            |  Balance: ${account.balance} wei ($balanceEtc ETC)
            |  Storage Root: ${ByteStringUtils.hash2string(account.storageRoot.value)}
            |  Code Hash: ${ByteStringUtils.hash2string(account.codeHash.value)}""".stripMargin
        case None =>
          s"""Account: $addrStr
            |  Block: $blockNum
            |  Status: Empty (no state)""".stripMargin
    }.recover {
      case _: MissingNodeException => s"Account state unavailable (node is syncing): $addrStr"
      case e: Exception            => s"Error querying account $addrStr: ${e.getMessage}"
    }.get
  }

// --- ETC-Specific Tools (new) ---

object DetectReorgTool:
  val name = "detect_reorg"
  val description: Some[String] = Some(
    "Check recent blocks for chain reorganization by verifying parent hash consistency"
  )

  val inputSchema: JValue =
    ("type" -> "object") ~
      ("properties" -> ("depth" -> (("type" -> "integer") ~ ("description" -> "Number of recent blocks to check (default: 20)")))) ~
      ("required" -> List.empty[String])

  def execute(args: Option[JValue], deps: McpDependencies): IO[String] = IO {
    val depth = args.flatMap(a => (a \ "depth").extractOpt[Int]).getOrElse(20)
    val bestNum = deps.blockchainReader.getBestBlockNumber
    val startNum = (bestNum - depth).max(0)

    val headers = (startNum to bestNum).flatMap(n => deps.blockchainReader.getBlockHeaderByNumber(n))
    val inconsistencies = headers
      .sliding(2)
      .flatMap {
        case Seq(parent, child) if child.parentHash != parent.hash =>
          Some(
            s"  Reorg detected: block ${child.number} parent ${ByteStringUtils.hash2string(child.parentHash.value)} != block ${parent.number} hash ${ByteStringUtils.hash2string(parent.hash.value)}"
          )
        case _ => None
      }
      .toList

    if inconsistencies.isEmpty then s"No reorgs detected in blocks $startNum to $bestNum ($depth blocks checked)"
    else s"Reorg(s) detected in blocks $startNum to $bestNum:\n${inconsistencies.mkString("\n")}"
  }

object ConvertUnitsTool:
  val name = "convert_units"
  val description: Some[String] = Some("Convert between ETC denominations: wei, gwei, and etc")

  val inputSchema: JValue =
    ("type" -> "object") ~
      ("properties" -> (
        ("value" -> (("type" -> "string") ~ ("description" -> "Numeric value to convert"))) ~
          ("from_unit" -> (("type" -> "string") ~ ("description" -> "Source unit: wei, gwei, or etc"))) ~
          ("to_unit" -> (("type" -> "string") ~ ("description" -> "Target unit: wei, gwei, or etc")))
      )) ~
      ("required" -> List("value", "from_unit", "to_unit"))

  def execute(args: Option[JValue]): IO[String] = IO {
    val value = args.flatMap(a => (a \ "value").extractOpt[String]).getOrElse("0")
    val fromUnit = args.flatMap(a => (a \ "from_unit").extractOpt[String]).getOrElse("wei").toLowerCase
    val toUnit = args.flatMap(a => (a \ "to_unit").extractOpt[String]).getOrElse("etc").toLowerCase

    Try {
      val weiValue: BigDecimal = fromUnit match
        case "wei"           => BigDecimal(value)
        case "gwei"          => BigDecimal(value) * BigDecimal("1000000000")
        case "etc" | "ether" => BigDecimal(value) * BigDecimal("1000000000000000000")
        case _               => throw new IllegalArgumentException(s"Unknown unit: $fromUnit")
      val result: BigDecimal = toUnit match
        case "wei"           => weiValue
        case "gwei"          => weiValue / BigDecimal("1000000000")
        case "etc" | "ether" => weiValue / BigDecimal("1000000000000000000")
        case _               => throw new IllegalArgumentException(s"Unknown unit: $toUnit")
      s"$value $fromUnit = ${result.bigDecimal.toPlainString} $toUnit"
    }.recover { case e: Exception =>
      s"Conversion error: ${e.getMessage}"
    }.get
  }

object GetEtcEmissionTool:
  val name = "get_etc_emission"
  val description: Some[String] = Some(
    "Get the ETC emission schedule and current era information based on the best block number"
  )

  def execute(deps: McpDependencies): IO[String] = IO {
    val bestBlock = deps.blockchainReader.getBestBlockNumber
    val eraLength = BigInt(5000000)
    val currentEra = (bestBlock / eraLength).toInt
    val blocksInEra = bestBlock % eraLength
    val nextEraBlock = (currentEra + 1) * eraLength

    val baseReward = BigDecimal("5")
    val currentReward = baseReward * BigDecimal(0.8).pow(currentEra)

    s"""ETC Emission Schedule:
      |  Best Block: $bestBlock
      |  Current Era: $currentEra (era length: $eraLength blocks)
      |  Blocks Into Era: $blocksInEra
      |  Next Era Block: $nextEraBlock
      |  Base Reward: 5 ETC (Era 0)
      |  Current Reward: ~${currentReward.setScale(4, BigDecimal.RoundingMode.HALF_UP)} ETC/block
      |  Reduction: 20% per era (ECIP-1017)""".stripMargin
  }

object GetEtcForksTool:
  val name = "get_etc_forks"
  val description: Some[String] = Some("Get the ECIP hard fork history and activation blocks for this network")

  def execute(deps: McpDependencies): IO[String] = IO {
    val forks = deps.blockchainConfig.forkBlockNumbers
    val bestBlock = deps.blockchainReader.getBestBlockNumber

    def status(block: BigInt): String =
      if block <= bestBlock then "ACTIVE" else s"PENDING (in ${block - bestBlock} blocks)"

    s"""ETC Fork History (Chain ID: ${deps.blockchainConfig.chainId}):
      |  Frontier:       block ${forks.frontierBlockNumber} [${status(forks.frontierBlockNumber)}]
      |  Homestead:      block ${forks.homesteadBlockNumber} [${status(forks.homesteadBlockNumber)}]
      |  EIP-150:        block ${forks.eip150BlockNumber} [${status(forks.eip150BlockNumber)}]
      |  EIP-155/160:    block ${forks.eip155BlockNumber} [${status(forks.eip155BlockNumber)}]
      |  Atlantis:       block ${forks.atlantisBlockNumber} [${status(forks.atlantisBlockNumber)}]
      |  Agharta:        block ${forks.aghartaBlockNumber} [${status(forks.aghartaBlockNumber)}]
      |  Phoenix:        block ${forks.phoenixBlockNumber} [${status(forks.phoenixBlockNumber)}]
      |  Magneto:        block ${forks.magnetoBlockNumber} [${status(forks.magnetoBlockNumber)}]
      |  Mystique:       block ${forks.mystiqueBlockNumber} [${status(forks.mystiqueBlockNumber)}]
      |  Spiral:         block ${forks.spiralBlockNumber} [${status(forks.spiralBlockNumber)}]
      |  Best Block: $bestBlock""".stripMargin
  }

object GetChainConfigTool:
  val name = "get_chain_config"
  val description: Some[String] = Some(
    "Get the blockchain configuration as structured output including chain ID, network ID, and monetary policy"
  )

  def execute(deps: McpDependencies): IO[String] = IO {
    val cfg = deps.blockchainConfig
    s"""Chain Configuration:
      |  Chain ID: ${cfg.chainId}
      |  Network ID: ${cfg.networkId}
      |  Account Start Nonce: ${cfg.accountStartNonce}
      |  ETH Compatible Storage: ${cfg.ethCompatibleStorage}
      |  Max Code Size: ${cfg.maxCodeSize.getOrElse("unlimited")}
      |  Monetary Policy:
      |    Era Duration: ${cfg.monetaryPolicyConfig.eraDuration} blocks
      |    Reward Reduction Rate: ${cfg.monetaryPolicyConfig.rewardReductionRate}
      |    First Era Block Reward: ${cfg.monetaryPolicyConfig.firstEraBlockReward} wei
      |    First Era Reduced Block Reward: ${cfg.monetaryPolicyConfig.firstEraReducedBlockReward} wei""".stripMargin
  }

// --- Tool Registry ---

object McpToolRegistry:

  def getAllTools(): List[McpToolDefinition] = List(
    // Status tools
    McpToolDefinition(
      NodeStatusTool.name,
      NodeStatusTool.description,
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true)))
    ),
    McpToolDefinition(
      NodeInfoTool.name,
      NodeInfoTool.description,
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true)))
    ),
    McpToolDefinition(
      BlockchainInfoTool.name,
      BlockchainInfoTool.description,
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true)))
    ),
    McpToolDefinition(
      SyncStatusTool.name,
      SyncStatusTool.description,
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true)))
    ),
    McpToolDefinition(
      PeerListTool.name,
      PeerListTool.description,
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true)))
    ),
    McpToolDefinition(
      SetEtherbaseTool.name,
      SetEtherbaseTool.description,
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true)))
    ),
    McpToolDefinition(
      MiningRpcSummaryTool.name,
      MiningRpcSummaryTool.description,
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true)))
    ),
    // Blockchain query tools
    McpToolDefinition(
      GetBlockTool.name,
      GetBlockTool.description,
      inputSchema = Some(GetBlockTool.inputSchema),
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true), idempotentHint = Some(true)))
    ),
    McpToolDefinition(
      GetTransactionTool.name,
      GetTransactionTool.description,
      inputSchema = Some(GetTransactionTool.inputSchema),
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true), idempotentHint = Some(true)))
    ),
    McpToolDefinition(
      GetAccountTool.name,
      GetAccountTool.description,
      inputSchema = Some(GetAccountTool.inputSchema),
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true), idempotentHint = Some(true)))
    ),
    // ETC-specific tools
    McpToolDefinition(
      DetectReorgTool.name,
      DetectReorgTool.description,
      inputSchema = Some(DetectReorgTool.inputSchema),
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true)))
    ),
    McpToolDefinition(
      ConvertUnitsTool.name,
      ConvertUnitsTool.description,
      inputSchema = Some(ConvertUnitsTool.inputSchema),
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true), idempotentHint = Some(true)))
    ),
    McpToolDefinition(
      GetEtcEmissionTool.name,
      GetEtcEmissionTool.description,
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true)))
    ),
    McpToolDefinition(
      GetEtcForksTool.name,
      GetEtcForksTool.description,
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true)))
    ),
    McpToolDefinition(
      GetChainConfigTool.name,
      GetChainConfigTool.description,
      annotations = Some(McpToolAnnotations(readOnlyHint = Some(true)))
    )
  ) ++ McpStratumTools.definitions // the stratum service and its managed miners (B-896)

  def executeTool(
      toolName: String,
      arguments: Option[JValue],
      deps: McpDependencies
  )(implicit timeout: Timeout, ec: ExecutionContext): IO[String] =
    toolName match
      case NodeStatusTool.name       => NodeStatusTool.execute(deps)
      case NodeInfoTool.name         => NodeInfoTool.execute(deps)
      case BlockchainInfoTool.name   => BlockchainInfoTool.execute(deps)
      case SyncStatusTool.name       => SyncStatusTool.execute(deps)
      case PeerListTool.name         => PeerListTool.execute(deps)
      case SetEtherbaseTool.name     => SetEtherbaseTool.execute()
      case MiningRpcSummaryTool.name => MiningRpcSummaryTool.execute()
      case GetBlockTool.name         => GetBlockTool.execute(arguments, deps)
      case GetTransactionTool.name   => GetTransactionTool.execute(arguments, deps)
      case GetAccountTool.name       => GetAccountTool.execute(arguments, deps)
      case DetectReorgTool.name      => DetectReorgTool.execute(arguments, deps)
      case ConvertUnitsTool.name     => ConvertUnitsTool.execute(arguments)
      case GetEtcEmissionTool.name   => GetEtcEmissionTool.execute(deps)
      case GetEtcForksTool.name      => GetEtcForksTool.execute(deps)
      case GetChainConfigTool.name   => GetChainConfigTool.execute(deps)
      case _                         => McpStratumTools.execute(toolName, arguments, deps) // stratum (B-896)

case class McpToolDefinition(
    name: String,
    description: Option[String],
    inputSchema: Option[JValue] = None,
    annotations: Option[McpToolAnnotations] = None
)
