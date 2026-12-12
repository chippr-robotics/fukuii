package com.chipprbots.ethereum.jsonrpc

import com.chipprbots.ethereum.utils.Role

/** Which JSON-RPC methods a role serves (spec 023 S3; `contracts/role-matrix.md` §"RPC namespaces and methods served").
  *
  * `ingest` serves everything it is configured to serve. Every other role refuses, with -32020
  * ([[JsonRpcError.NotServedByRole]]), what only the ingest can answer truthfully: peers and P2P control, the
  * transaction pool, transaction admission, mining and the stratum pool, block production for tests, and the Engine
  * API. A follower (`replica`, `archive`) holds a store and serves its history and state; `sim` holds none and serves
  * execution only. Traces are `archive`'s and `sim`'s, not `replica`'s.
  *
  * The check runs before the configured namespaces are looked at (`JsonRpcBaseController.handleRequest`), so a method
  * that is neither configured nor served by the role answers -32020: the client learns the structural reason. A method
  * the table does not name is served, and answers as it did (-32601 when it does not exist).
  *
  * Transaction submission is the ingest's. On another role `eth_sendRawTransaction` is [[forwardedBy]] the role to the
  * chain's ingest (spec 023 S6, FR-010; `transactions.TxForwarder`), and answers -32020 where no endpoint is
  * configured. `eth_sendTransaction` and `personal_sendTransaction` sign with a key the ingest holds, against the
  * ingest's pending nonce: they are not forwarded, and answer -32020.
  */
object RoleMethodPolicy:

  def servedBy(role: Role, method: String): Boolean = role match
    case Role.Ingest  => true
    case Role.Replica => !ingestOnly(method) && !traces(method) && !archiveOnly(method)
    case Role.Archive => !ingestOnly(method)
    case Role.Sim     => !ingestOnly(method) && !storeReads(method) && !archiveOnly(method)

  /** The methods a non-ingest role sends to the chain's ingest rather than serve (FR-010). Not served by the role:
    * without an endpoint they answer -32020.
    */
  def forwardedBy(role: Role, method: String): Boolean = role != Role.Ingest && method == "eth_sendRawTransaction"

  /** Namespaces only `ingest` serves. */
  private val IngestOnlyNamespaces: Set[String] = Set("txpool", "miner", "pool", "testing", "test", "engine")

  /** Methods only `ingest` serves, in namespaces the other roles serve otherwise. */
  private val IngestOnlyMethods: Set[String] = Set(
    // peers and P2P control
    "admin_addPeer",
    "admin_removePeer",
    "admin_peers",
    "admin_nodeInfo",
    "admin_addTrustedPeer",
    "admin_removeTrustedPeer",
    "admin_maxPeers",
    "admin_blockIP",
    "admin_unblockIP",
    "admin_listBlockedIPs",
    "admin_addNodesToAllowlist",
    "admin_removeNodesFromAllowlist",
    "admin_getNodesAllowlist",
    "net_addToBlacklist",
    "net_removeFromBlacklist",
    "net_listBlacklistedPeers",
    "net_connectToPeer",
    "net_disconnectPeer",
    "net_listPeers",
    "net_nodeInfo",
    "debug_listPeersInfo",
    // the store is written by the ingest's import, and a follower's by its apply loop (spec 026), never by a call
    "admin_importChain",
    // transaction admission and the pool
    "eth_sendRawTransaction",
    "eth_sendTransaction",
    "personal_sendTransaction",
    "eth_pendingTransactions",
    "eth_newPendingTransactionFilter",
    // mining
    "eth_mining",
    "eth_hashrate",
    "eth_getWork",
    "eth_submitWork",
    "eth_submitHashrate",
    "eth_coinbase",
    "eth_setEtherbase",
    "qa_mineBlocks"
  )

  private def namespaceOf(method: String): String = method.takeWhile(_ != '_')

  private def ingestOnly(method: String): Boolean =
    IngestOnlyNamespaces.contains(namespaceOf(method)) || IngestOnlyMethods.contains(method) ||
      method.startsWith("admin_stratum")

  /** Re-execution of past blocks and transactions: `archive` and `sim` (017 row 1, 018 R1); not `replica`. */
  private def traces(method: String): Boolean =
    method.startsWith("debug_trace") || namespaceOf(method) == "trace" || method == "debug_intermediateRoots"

  /** The execution witness (spec 017): `archive` only. */
  private def archiveOnly(method: String): Boolean = method == "debug_executionWitness"

  /** Reads of a store's blocks, receipts, logs and state: a follower's; `sim` holds no store. */
  private val StoreReadMethods: Set[String] = Set(
    "eth_getBlockByHash",
    "eth_getBlockByNumber",
    "eth_getHeaderByHash",
    "eth_getHeaderByNumber",
    "eth_getBlockReceipts",
    "eth_getBlockTransactionCountByHash",
    "eth_getBlockTransactionCountByNumber",
    "eth_getTransactionByHash",
    "eth_getTransactionByBlockHashAndIndex",
    "eth_getTransactionByBlockNumberAndIndex",
    "eth_getRawTransactionByHash",
    "eth_getRawTransactionByBlockHashAndIndex",
    "eth_getRawTransactionByBlockNumberAndIndex",
    "eth_getTransactionReceipt",
    "eth_getLogs",
    "eth_getUncleByBlockHashAndIndex",
    "eth_getUncleByBlockNumberAndIndex",
    "eth_getUncleCountByBlockHash",
    "eth_getUncleCountByBlockNumber",
    "eth_newFilter",
    "eth_newBlockFilter",
    "eth_getFilterChanges",
    "eth_getFilterLogs",
    "eth_uninstallFilter",
    "eth_subscribe",
    "eth_unsubscribe",
    "eth_getBalance",
    "eth_getCode",
    "eth_getStorageAt",
    "eth_getStorageRoot",
    "eth_getStorageValues",
    "eth_getTransactionCount",
    "eth_getProof",
    "debug_getRawBlock",
    "debug_getRawHeader",
    "debug_getRawReceipts",
    "debug_getRawTransaction",
    "debug_accountRange",
    "debug_storageRangeAt",
    "fukuii_getAccountTransactions",
    "admin_exportChain"
  )

  private def storeReads(method: String): Boolean = StoreReadMethods.contains(method)
