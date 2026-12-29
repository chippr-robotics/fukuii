package com.chipprbots.ethereum.jsonrpc

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Role
import com.chipprbots.ethereum.utils.Role.*

/** Spec 023 S3: each row of `contracts/role-matrix.md` §"RPC namespaces and methods served", as the roles that serve
  * its methods. Forwarded transaction submission (F) is not served until the forwarder (S6): the "no endpoint" row.
  */
class RoleMethodPolicySpec extends AnyFlatSpec with Matchers:

  private val All = Set(Ingest, Replica, Archive, Sim)
  private val Followers = Set(Ingest, Replica, Archive)

  private val rows: List[(String, List[String], Set[Role])] = List(
    ("web3_*, net_version, rpc_modules", List("web3_clientVersion", "web3_sha3", "net_version", "rpc_modules"), All),
    ("net_peerCount, net_listening", List("net_peerCount", "net_listening"), All),
    (
      "chain facts",
      List(
        "eth_chainId",
        "eth_blockNumber",
        "eth_syncing",
        "eth_gasPrice",
        "eth_maxPriorityFeePerGas",
        "eth_feeHistory",
        "eth_blobBaseFee"
      ),
      All
    ),
    (
      "blocks, transactions, receipts, logs, uncles",
      List(
        "eth_getBlockByHash",
        "eth_getBlockByNumber",
        "eth_getTransactionByHash",
        "eth_getBlockReceipts",
        "eth_getTransactionReceipt",
        "eth_getLogs",
        "eth_getUncleByBlockHashAndIndex",
        "eth_newFilter",
        "eth_getFilterChanges"
      ),
      Followers
    ),
    (
      "state reads",
      List(
        "eth_getBalance",
        "eth_getCode",
        "eth_getStorageAt",
        "eth_getTransactionCount",
        "eth_getProof"
      ),
      Followers
    ),
    ("execution", List("eth_call", "eth_estimateGas", "eth_createAccessList", "eth_simulateV1"), All),
    (
      "traces",
      List(
        "debug_traceTransaction",
        "debug_traceCall",
        "debug_traceBlockByNumber",
        "trace_block",
        "trace_replayTransaction"
      ),
      Set(Ingest, Archive, Sim)
    ),
    ("the execution witness", List("debug_executionWitness"), Set(Ingest, Archive)),
    (
      "transaction submission (forwarded once S6 lands)",
      List("eth_sendRawTransaction", "eth_sendTransaction", "personal_sendTransaction"),
      Set(Ingest)
    ),
    ("subscriptions", List("eth_subscribe"), Followers),
    (
      "mining",
      List(
        "eth_mining",
        "eth_hashrate",
        "eth_getWork",
        "eth_submitWork",
        "eth_coinbase",
        "miner_start",
        "qa_mineBlocks"
      ),
      Set(Ingest)
    ),
    ("the transaction pool", List("txpool_status", "txpool_content", "eth_pendingTransactions"), Set(Ingest)),
    (
      "P2P admin",
      List(
        "admin_addPeer",
        "admin_removePeer",
        "admin_peers",
        "admin_nodeInfo",
        "admin_addTrustedPeer",
        "admin_blockIP",
        "admin_addNodesToAllowlist",
        "net_connectToPeer",
        "net_listPeers",
        "debug_listPeersInfo"
      ),
      Set(Ingest)
    ),
    ("the stratum pool", List("pool_status", "admin_stratumBan", "admin_stratumDrain"), Set(Ingest)),
    ("admin, not P2P", List("admin_changeLogLevel", "admin_datadir"), All),
    ("personal_*, as configured", List("personal_sign", "personal_listAccounts", "personal_ecRecover"), All),
    ("fukuii_* store reads", List("fukuii_getAccountTransactions"), Followers),
    ("engine_*", List("engine_newPayloadV4", "engine_forkchoiceUpdatedV3"), Set(Ingest)),
    ("testing_*, test_*", List("testing_buildBlockV1", "test_mineBlocks"), Set(Ingest)),
    ("MCP methods", List("initialize", "ping", "tools/call", "resources/read", "mcp_initialize"), All)
  )

  rows.foreach { case (row, methods, servedBy) =>
    s"the row '$row'" should s"be served by ${servedBy.map(_.key).toList.sorted.mkString(", ")} only" taggedAs UnitTest in {
      for
        method <- methods
        role <- Role.values
      do withClue(s"$method on ${role.key}: ")(RoleMethodPolicy.servedBy(role, method) shouldBe servedBy(role))
    }
  }

  "a method the table does not name" should "be served by every role, to answer as it did" taggedAs UnitTest in {
    Role.values.foreach(role => RoleMethodPolicy.servedBy(role, "foo_bar") shouldBe true)
  }

  "ingest" should "serve every method" taggedAs UnitTest in {
    rows.flatMap(_._2).foreach(m => RoleMethodPolicy.servedBy(Ingest, m) shouldBe true)
  }
