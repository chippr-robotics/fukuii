package com.chipprbots.ethereum.jsonrpc.mcp

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

/** Node health check prompt for MCP. Guides users through a comprehensive health check.
  */
object NodeHealthCheckPrompt:
  val name = "mcp_node_health_check"
  val description: Some[String] = Some("Perform a comprehensive health check of the Fukuii node")

  def get(): (String, List[JValue]) =
    val text = """Please check the health of my Fukuii ETC node. Use the available tools to verify:
      |1. Node status and responsiveness
      |2. Blockchain sync progress
      |3. Peer connectivity
      |4. Recent block production
      |5. Any concerning metrics or errors
      |
      |Provide a comprehensive health assessment.""".stripMargin

    val message = ("role" -> "user") ~ ("content" -> (("type" -> "text") ~ ("text" -> text)))
    (s"Prompt: $name", List(message))

/** Sync troubleshooting prompt for MCP. Guides users through diagnosing sync issues.
  */
object SyncTroubleshootingPrompt:
  val name = "mcp_sync_troubleshooting"
  val description: Some[String] = Some("Troubleshoot blockchain synchronization issues")

  def get(): (String, List[JValue]) =
    val text = """My Fukuii node seems to be having sync issues. Please diagnose:
      |1. Current sync status and progress
      |2. Peer connectivity quality
      |3. Comparison with network best block
      |4. Identify if sync is stalled or slow
      |5. Check for error patterns
      |6. Recommend specific actions
      |
      |Analyze the node state and provide recommendations.""".stripMargin

    val message = ("role" -> "user") ~ ("content" -> (("type" -> "text") ~ ("text" -> text)))
    (s"Prompt: $name", List(message))

/** Peer management prompt for MCP. Guides users through managing peer connections.
  */
object PeerManagementPrompt:
  val name = "mcp_peer_management"
  val description: Some[String] = Some("Manage and optimize peer connections")

  def get(): (String, List[JValue]) =
    val text = """Help me manage peer connections for my Fukuii node:
      |1. List currently connected peers
      |2. Analyze peer quality and diversity
      |3. Identify problematic peers
      |4. Check peer diversity
      |5. Recommend optimal peer count
      |6. Suggest strategies to improve connectivity
      |
      |Provide detailed peer analysis and recommendations.""".stripMargin

    val message = ("role" -> "user") ~ ("content" -> (("type" -> "text") ~ ("text" -> text)))
    (s"Prompt: $name", List(message))

/** Mining operations prompt for MCP. Guides users through validating and controlling mining endpoints.
  */
object MiningOperationsPrompt:
  val name = "mcp_mining_operations"
  val description: Some[String] = Some("Validate Node1 mining RPC endpoints and control the miner")

  def get(): (String, List[JValue]) =
    val text = """Use the verified mining RPC endpoints on Node1 (http://127.0.0.1:8545):
      |• Read status via eth_mining, eth_hashrate, miner_getStatus
      |• Fetch work with eth_getWork and note the latest pow header hash 0xff69bb2fce4542288b4616d50c220997b527da3f180043283b93e23b5bff2107
      |• Control mining via miner_start and miner_stop (be sure to restore miner_start afterward); the miner_* methods need the `miner` namespace to be enabled for this endpoint
      |• Report coinbase 0x1000000000000000000000000000000000000001 and hashrate submissions (hashRate 0x1, minerId 0x1234…)
      |
      |Confirm each endpoint responds successfully and summarize any anomalies.""".stripMargin

    val message = ("role" -> "user") ~ ("content" -> (("type" -> "text") ~ ("text" -> text)))
    (s"Prompt: $name", List(message))

/** Stratum health check prompt (B-896): the stratum service and its managed miners, read-only. */
object StratumHealthCheckPrompt:
  val name = "mcp_stratum_health_check"
  val description: Some[String] = Some(
    "Check the stratum service and its managed miners with the read-only stratum tools (ETC/Mordor only)"
  )

  def get(): (String, List[JValue]) =
    val text = """Check the health of this Fukuii node's stratum service. Use only the read-only tools:
      |1. stratum_status: is stratum enabled and serving; its listeners, sessions, workers, shares per minute,
      |   draining, the current job's height (compare it with mcp_blockchain_info's best block), the event outbox
      |   state, and the quiet re-send and fresh-job counters.
      |2. stratum_workers: workers with stale or invalid shares, and workers whose last share is old.
      |3. stratum_found_blocks: recent found blocks and their status (pending, canonical, uncle, orphaned).
      |4. stratum_bans: active bans and their reasons.
      |5. stratum_miners, then stratum_miner for any miner that is down, has no active pool, or is not working
      |   for this node when it should be.
      |
      |If a tool answers that stratum is not enabled or that no miners are configured, report that and stop there:
      |do not suggest a change you cannot see is needed. The tools cannot change the stratum service (no ban, kick
      |or drain); those are admin RPC calls for the operator. Do not call the miner write tools
      |(stratum_miner_point_here, stratum_miner_restore, stratum_miner_restart, stratum_miner_enable_pool,
      |stratum_miner_disable_pool).
      |
      |Give a verdict (HEALTHY, DEGRADED or ACTION REQUIRED) with the values you read as evidence.""".stripMargin

    val message = ("role" -> "user") ~ ("content" -> (("type" -> "text") ~ ("text" -> text)))
    (s"Prompt: $name", List(message))

/** Miner window prompt (B-896): point a managed miner at this node for a bounded window, then restore it. */
object StratumMinerWindowPrompt:
  val name = "mcp_stratum_miner_window"
  val description: Some[String] = Some(
    "Point a managed cgminer miner at this node's stratum for a bounded window, then restore it, with confirmation"
  )

  def get(): (String, List[JValue]) =
    val text = """Help me point one of my managed miners at this node's stratum for a short window and restore it.
      |
      |Before anything is sent:
      |1. stratum_status: stratum must be enabled and serving, and the node synced (mcp_sync_status).
      |2. stratum_miners, then stratum_miner <name>: the miner must be up, allow writes (write = true), and have
      |   no point-here record. Note its active pool's URL and user exactly as shown: they are expect_url and
      |   expect_user.
      |3. Tell me what you will call, with its arguments, and ask me to confirm. Agree the window's length first;
      |   on shared hardware keep it to one hour or less.
      |
      |Then, only after I confirm:
      |4. stratum_miner_point_here with name, expect_url and expect_user. It adds this node's own listener as
      |   <coinbase>.<name>; it takes no URL or user.
      |5. Check with stratum_miner that its active pool is this node, and within a few minutes with stratum_workers
      |   that its shares arrive.
      |6. At the end of the window, ask me, then call stratum_miner_restore and check with stratum_miner that it
      |   works for its old pool again and has no point-here record.
      |
      |What the tools cannot do: the writes are refused unless fukuii.network.rpc.mcp.miner-writes = true and the
      |miner has write = true; the point-here record is held in memory, so a node restart forgets it (switch the
      |miner back by hand, then); nothing on the miner is saved; a write is sent once and never retried. If a write
      |times out or its outcome is unknown, read stratum_miner before anything else, and never call it again blind.
      |Report every write you made and its answer.""".stripMargin

    val message = ("role" -> "user") ~ ("content" -> (("type" -> "text") ~ ("text" -> text)))
    (s"Prompt: $name", List(message))

/** Registry of all available MCP prompts. This makes it easy to add/remove prompts and track changes.
  */
object McpPromptRegistry:

  /** Get all available prompt definitions. Each prompt is defined in its own object for modularity.
    */
  def getAllPrompts(): List[McpPromptDefinition] = List(
    McpPromptDefinition(NodeHealthCheckPrompt.name, NodeHealthCheckPrompt.description),
    McpPromptDefinition(SyncTroubleshootingPrompt.name, SyncTroubleshootingPrompt.description),
    McpPromptDefinition(PeerManagementPrompt.name, PeerManagementPrompt.description),
    McpPromptDefinition(MiningOperationsPrompt.name, MiningOperationsPrompt.description),
    McpPromptDefinition(StratumHealthCheckPrompt.name, StratumHealthCheckPrompt.description),
    McpPromptDefinition(StratumMinerWindowPrompt.name, StratumMinerWindowPrompt.description)
  )

  /** Get a prompt by name.
    */
  def getPrompt(promptName: String): (String, List[JValue]) =
    promptName match
      case NodeHealthCheckPrompt.name     => NodeHealthCheckPrompt.get()
      case SyncTroubleshootingPrompt.name => SyncTroubleshootingPrompt.get()
      case PeerManagementPrompt.name      => PeerManagementPrompt.get()
      case MiningOperationsPrompt.name    => MiningOperationsPrompt.get()
      case StratumHealthCheckPrompt.name  => StratumHealthCheckPrompt.get()
      case StratumMinerWindowPrompt.name  => StratumMinerWindowPrompt.get()
      case _                              => (s"Unknown prompt: $promptName", List.empty)

/** Simple prompt definition for registration.
  */
case class McpPromptDefinition(
    name: String,
    description: Option[String]
)
