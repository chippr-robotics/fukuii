# Mining Operations Runbook

**Version**: 1.0  
**Last Updated**: 2025-12-09  
**Audience**: Node Operators, Mining Pool Operators

## Overview

This runbook covers mining operations for Fukuii nodes on Ethereum Classic (ETC). Since Ethereum mainnet no longer supports mining, Fukuii provides enhanced mining RPC endpoints specifically designed for ETC mining operations.

## Table of Contents

- [Prerequisites](#prerequisites)
- [Configuration](#configuration)
- [Starting Mining](#starting-mining)
- [Stopping Mining](#stopping-mining)
- [Monitoring Mining Status](#monitoring-mining-status)
- [External Miner Integration](#external-miner-integration)
- [Troubleshooting](#troubleshooting)
- [Best Practices](#best-practices)

## Prerequisites

### Node Requirements
- Fukuii node fully synced with the ETC network
- Sufficient disk space for blockchain data
- Adequate CPU and memory resources
- Network connectivity for peer-to-peer communication

### Mining Requirements
- **Consensus Type**: Ethash (Proof of Work) - required for all mining operations
- **Coinbase Address**: Configured in node configuration file
- **Mining Enabled**: Set `mining.mining-enabled = true` in configuration

### Configuration File Location
```
conf/fukuii.conf
```

## Configuration

### Basic Mining Configuration

Edit your `fukuii.conf` file to enable mining:

```hocon
mining {
  mining-enabled = true
  coinbase = "0xYourEthereumAddress"
  
  ethash {
    mine-rounds = 100000
    ommerPoolQueryTimeout = 60 seconds
  }
}
```

### Key Configuration Parameters

| Parameter | Description | Default |
|-----------|-------------|---------|
| `mining.mining-enabled` | Enable/disable mining on node startup | `false` |
| `mining.coinbase` | Address to receive mining rewards | Required |
| `mining.ethash.mine-rounds` | Number of mining rounds per iteration | `100000` |
| `mining.ethash.ommerPoolQueryTimeout` | Timeout for ommer pool queries | `60s` |
| `mining.recommit-interval` | How often the pending block is built again for new transactions while a miner works on it ([How work is built](#how-work-is-built)); not less than `1s` | `2s` |
| `mining.stale-threshold` | How many blocks behind the work being made a solution is still taken | `7` |
| `mining.block-cache-size` | How many of the last blocks prepared are kept, as blocks and not with their state (not the work `eth_submitWork` finds) | `30` |
| `mining.notify-urls` | HTTP endpoints told of each new work package; with an etherbase set, the node counts as serving work to miners that only listen to them ([How work is built](#how-work-is-built)) | none |
| `pow.ethash-dir` | Directory of the built-in miner's DAG file | `~/.ethash` |

### The DAG and memory (built-in CPU miner only)

Only the built-in CPU miner (`mining.mining-enabled = true`) builds the full Ethash dataset, the DAG. Header
validation and external miners (`eth_getWork` / `eth_submitWork`, for ASIC and GPU rigs) use the light cache, tens of
MB, so a node with mining off never builds a DAG.

The DAG is a memory-mapped file in `pow.ethash-dir`, named `full-R23-<seed>` in the same layout as geth's and
core-geth's DAG files. It is not on the Java heap: the heap holds the light cache and a 1 MiB write buffer while the
DAG is generated, and nothing of it afterwards. Its size is `EthashUtils.dagSize(epoch)`, 1 GiB plus 8 MiB per epoch:

| Network | Epoch (ECIP-1099, 60,000 blocks) | DAG file |
|---------|----------------------------------|----------|
| Mordor | 290 | 3.27 GiB |
| ETC mainnet | 364 (block 21.9M) | 3.84 GiB |

For a good hashrate the OS page cache needs roughly the DAG's size in free RAM, beside the heap: with less, the miner
reads the DAG from disk. Do not raise `-Xmx` for the DAG. A DAG file of the current epoch is reused across restarts
once its size, header and a sample of its items check out; a truncated or corrupt file is regenerated. Generation
writes a temporary file and renames it, so a crash never leaves a file that looks complete. On an epoch change the
last epoch's file is deleted. Generation is single-threaded: about 5 minutes per GiB on one core.

## Starting Mining

### Via RPC (Recommended)

The `miner_*` methods are in the `miner` namespace, which HTTP and WebSocket do not serve by default (IPC does). Enable
it for the endpoint you call, for example `fukuii.network.rpc.http.apis = "eth,net,web3,fukuii,miner"`, and keep that
endpoint on `localhost`: the node logs a warning at startup when `miner` is enabled on a non-loopback HTTP or WebSocket
endpoint. Without it these calls answer `-32601 Method not found`. The read-only queries (`eth_mining`, `eth_hashrate`,
`eth_coinbase`) and the external-miner methods (`eth_getWork`, `eth_submitWork`, `eth_submitHashrate`) stay in `eth`
and work with the defaults.

Start mining without restarting the node using the `miner_start` RPC endpoint:

```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "miner_start",
    "params": []
  }'
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": true
}
```

### On Node Startup

Set `mining.mining-enabled = true` in your configuration file. Mining will start automatically when the node starts.

### Verification

Verify mining has started:

```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "eth_mining",
    "params": []
  }'
```

**Expected Response:**
```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": true
}
```

## Stopping Mining

### Via RPC

Stop mining without restarting the node:

```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "miner_stop",
    "params": []
  }'
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": true
}
```

### Via Configuration

Set `mining.mining-enabled = false` and restart the node.

## Monitoring Mining Status

### Comprehensive Status Check

Get all mining information in a single call using `miner_getStatus`:

```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "miner_getStatus",
    "params": []
  }'
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "isMining": true,
    "coinbase": "0x742d35Cc6634C0532925a3b844Bc454e4438f44e",
    "hashRate": "0x64",
    "blocksMinedCount": null
  }
}
```

**Response Fields:**
- `isMining`: Boolean - whether the node is actively mining
- `coinbase`: Address - the address receiving mining rewards
- `hashRate`: Hex string - current aggregate hashrate (in hashes/second)
- `blocksMinedCount`: Always `null` in current version (reserved for future use)

### Individual Status Checks

**Check if mining:**
```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc": "2.0", "id": 1, "method": "eth_mining", "params": []}'
```

**Get current hashrate:**
```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc": "2.0", "id": 1, "method": "eth_hashrate", "params": []}'
```

**Get coinbase address:**
```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc": "2.0", "id": 1, "method": "eth_coinbase", "params": []}'
```

## External Miner Integration

Fukuii supports external miners using the standard Ethereum mining protocol.

### Get Work for External Miner

External miners can request work using `eth_getWork`:

```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "eth_getWork",
    "params": []
  }'
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": [
    "0x1234567890abcdef...",  // Current block header hash
    "0x5eed00000000000...",   // Seed hash for DAG
    "0x0000000112e0be82..."   // Target (difficulty boundary)
  ]
}
```

### Submit Work from External Miner

Submit a proof-of-work solution:

```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "eth_submitWork",
    "params": [
      "0x0000000000000001",
      "0x1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef",
      "0xD1FE5700000000000000000000000000D1FE5700000000000000000000000001"
    ]
  }'
```

**Parameters:**
1. Nonce (8 bytes)
2. Header hash (32 bytes)
3. Mix digest (32 bytes)

### How work is built

The work `eth_getWork` gives is the node's pending block, the one the `pending` tag shows, built as core-geth's miner
worker (`miner/worker.go`) builds it:

- **One template for each head.** It is built when the node starts and on each new head the importer announces, with no
  miner asking, and the last one built is kept until the next is made. `eth_getWork` and `pending` read that one block.
- **Built again for new transactions, while work is served.** Work is served when `eth_getWork` was read within
  `miner-active-timeout` (30 s by default), the built-in miner is mining, or `mining.notify-urls` is set and the node has
  an etherbase (core-geth's `notifyWork` pushes every new work, recommits included, so a miner that only listens to the
  URLs and never reads `eth_getWork` is served as one that polls). Then the template is built again at
  `mining.recommit-interval` (core-geth's `--miner.recommit`), but only if the pool took in transactions since it was
  built (core-geth's timer does nothing when `newTxs` is 0), and with the timestamp, and so the difficulty, of the first
  template built on that head. Each such template is new work: the notify URLs are told of it, once for a sealhash.
  An interval below `1s` is raised to `1s`, as core-geth does; `0s` does not switch recommits off.
- **Refreshed for `pending`, while none is.** With no work served (no notify URLs, or no etherbase, and no miner that
  polls), the transactions the pool takes in are built into the pending block, on the same head with the same timestamp,
  so that readers of `pending` see them (core-geth applies each batch to its pending block when it is not sealing). A
  build is the whole block over, so this happens at most once in 500 ms.
- **One timestamp for each head.** As core-geth's `newWorkLoop`, which reads the clock when a head comes and hands that
  `timestamp` to every commit on it, the first block built on a head fixes the timestamp (and so the difficulty) of every
  later block built on it, whatever the reason: new transactions, a recommit, the block let go (below), or a new
  etherbase from `miner_setEtherbase`. A head that comes takes the clock's second again, and so does work serving when it
  begins, as core-geth's worker does when it starts: `miner_start`, a `miner_setEtherbase` that makes a node with
  `mining.notify-urls` push its work, and the first `eth_getWork` after none was read for `miner-active-timeout`. The
  block is then built again at once (if the head's timestamp is a second old or more, for `eth_getWork`), and the notify
  URLs are told of it. A timestamp is never at or before its parent's: it is raised to one second past it.
- **Not while the node is syncing.** As core-geth's `commitWork`, no template is built while the sync controller says the
  node is syncing (`eth_syncing`). The last block is then let go, as it is stale and holds the state it was built on, and
  `pending` answers `null` (`-32000 pending state is not available` for the methods that read state) at once, with no
  wait, until the node is at the head and builds the next. `eth_getWork` answers `-32000 no mining work available yet`.
- **The pending block's state is read through the view its build was made on.** On the unified state layout the disk
  moves away from a view (`state.overlay.max-view-age-moves`, 8): a reader of `pending` that finds the view stale is
  answered `-32000 pending state is not available`, as geth answers a node with no pending state, and the block is let
  go, so that the next reader is given one built on a fresh view. Calls on `pending` (`eth_call`, `eth_estimateGas`,
  `eth_createAccessList`, the trace calls) run on a world of their own over that state and write nothing into it.
- **A failed build is not begun again for each reader.** A build that makes no block (the head is not settled, a pool did
  not answer, the execution failed) is remembered for a second, for the head it was made on, and answered as it was to
  the readers that come meanwhile. A build for new transactions waits the same time after a failure.

`eth_submitWork` finds the work by its header hash for as long as a solution for it can be taken: until the work being
made is `mining.stale-threshold` blocks above it (core-geth's `works` map is cut by block number, not by count), however
many times each head was built again. Only a head that has stood for more than ten minutes reaches a safety bound of 1201
works for one block number, and then its oldest are let go, and no other number's. A backstop on the whole (1201 plus 121
for each other block of the window: 2048 at the default threshold) is reached only where blocks have been far slower than
a minute for the whole window; it takes the oldest blocks' excess first, down to 121 works each, never the head's own,
and logs a warning once when it begins to. No work is kept for a block that pays
the zero address, which is what the node builds while it has no etherbase. A solution that fails the Ethash seal answers
`false` and takes nothing from the work. A valid solution sent again answers `true` and is imported once; `pow_blocks_mined_total` counts a sealhash once.

### Submit Hashrate

External miners should report their hashrate:

```bash
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "eth_submitHashrate",
    "params": [
      "0x500000",
      "0x59daa26581d0acd1fce254fb7e85952f4c09d0915afd33d3886cd914bc7d283c"
    ]
  }'
```

**Parameters:**
1. Hashrate (hex-encoded)
2. Miner ID (32 bytes, unique identifier for the miner)

## Troubleshooting

### Mining Not Starting

**Symptom:** `miner_start` returns `true` but `eth_mining` returns `false`

**Possible Causes:**
1. Node not fully synced
2. No peers connected
3. Consensus type is not Ethash

**Solutions:**
```bash
# Check sync status
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc": "2.0", "id": 1, "method": "eth_syncing", "params": []}'

# Check peer count
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc": "2.0", "id": 1, "method": "net_peerCount", "params": []}'
```

### Error: "Mining is not Ethash"

**Symptom:** RPC calls return error: `"Mining is not Ethash"`

**Cause:** The node is not configured for Proof of Work mining.

**Solution:** Verify your configuration file has:
```hocon
consensus {
  protocol = "pow"  # or "ethash"
}
```

### Low Hashrate

**Symptom:** `eth_hashrate` returns a very low value

**Possible Causes:**
1. Limited CPU resources
2. External miners not reporting hashrate
3. Hashrate submissions timing out
4. Built-in miner: too little free RAM for the DAG file in the page cache (see [The DAG and memory](#the-dag-and-memory-built-in-cpu-miner-only))

**Solutions:**
- Ensure external miners call `eth_submitHashrate` regularly
- Check system resource usage
- Verify hashrate submissions are within the timeout window (default: 2 minutes)

### No Work Available

**Symptom:** `eth_getWork` returns `-32000 no mining work available yet`

**Possible Causes:**
1. The node is syncing: it gives no work, and builds no new pending block, until the sync controller says it is not
   (`eth_syncing`).
2. The node has no etherbase: like core-geth, it refuses to give work without one. `mining.coinbase` still at its
   shipped default (`0x0011223344556677889900112233445566778899`) counts as none, and the node logs
   "Refusing to give mining work without an etherbase" at WARN once a minute. Set `mining.coinbase`, or call
   `miner_setEtherbase` (the `miner` API must be enabled).
3. The head is still being moved (briefly, after a reorganization or while a long branch is adopted).

**Solutions:**
```bash
# Set an etherbase when there is none
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc": "2.0", "id": 1, "method": "miner_setEtherbase", "params": ["0xYourEthereumAddress"]}'

# Or start the built-in miner
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc": "2.0", "id": 1, "method": "miner_start", "params": []}'

# Verify mining is active
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc": "2.0", "id": 1, "method": "miner_getStatus", "params": []}'
```

## Best Practices

### 1. Monitor Mining Status Regularly

Use `miner_getStatus` to get a comprehensive view of mining operations:

```bash
# Check status every 30 seconds
watch -n 30 'curl -s -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"miner_getStatus\", \"params\": []}" | jq'
```

### 2. Proper Coinbase Configuration

- Use a secure wallet address you control
- Never use exchange addresses for mining rewards
- Backup your wallet's private keys securely

### 3. Resource Management

- Monitor CPU and memory usage
- Ensure adequate cooling for mining hardware
- Set appropriate `mine-rounds` based on your hardware capabilities

### 4. Network Considerations

- Maintain stable peer connections (recommended: 15-25 peers)
- Use low-latency network connection
- Consider running multiple nodes for redundancy

### 5. External Miner Integration

- Configure miners to submit hashrate every 60 seconds
- Use unique miner IDs to track individual miner performance
- Implement retry logic for work submission failures

### 6. Security

- Restrict RPC access to trusted networks only
- Use firewall rules to limit RPC endpoint access
- Never expose mining RPC endpoints to the public internet
- Consider using TLS for RPC connections (see [TLS Operations](tls-operations.md))

### 7. Logging and Monitoring

Monitor these log events:
- `Mining started via RPC` - Mining successfully initiated
- `Mining stopped via RPC` - Mining successfully stopped
- Mining errors or exceptions

Example log monitoring:
```bash
tail -f /path/to/fukuii/logs/fukuii.log | grep -i mining
```

### 8. Graceful Shutdown

Always stop mining gracefully before shutting down the node:

```bash
# Stop mining
curl -X POST http://localhost:8546 \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc": "2.0", "id": 1, "method": "miner_stop", "params": []}'

# Wait a few seconds
sleep 5

# Shutdown node
systemctl stop fukuii
```

## API Reference

For complete API documentation of all mining endpoints, see:
- [JSON-RPC API Reference - Mining Section](../api/JSON_RPC_API_REFERENCE.md#mining)

## Related Documentation

- [Node Configuration](node-configuration.md) - General node configuration
- [Operating Modes](operating-modes.md) - Different node operating modes
- [Security](security.md) - Security best practices
- [TLS Operations](tls-operations.md) - Securing RPC connections

## Support

For mining-related issues:
1. Check logs: `tail -f /path/to/fukuii/logs/fukuii.log`
2. Review [Known Issues](known-issues.md)
3. Open an issue on GitHub: https://github.com/chippr-robotics/fukuii/issues

---

**Note**: Mining is only supported on Ethereum Classic (ETC) networks. Ethereum mainnet has transitioned to Proof of Stake and no longer supports mining.
