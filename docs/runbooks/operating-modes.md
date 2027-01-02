# Operating Modes Runbook

**Audience**: Node operators, system administrators, and DevOps engineers  
**Estimated Time**: 45-60 minutes  
**Prerequisites**: Basic understanding of Ethereum Classic, Linux command line, and Fukuii configuration

## Overview

This runbook provides comprehensive guidance on running Fukuii in different operating modes. Each mode serves specific operational requirements, from running a lightweight bootstrap node to maintaining a complete archive of all historical blockchain state.

Understanding these modes helps operators:
- Choose the right configuration for their use case
- Optimize resource utilization (disk, CPU, memory, network)
- Meet specific operational requirements (serving historical data, mining, peer discovery)
- Plan capacity and infrastructure requirements

## Table of Contents

1. [Operating Mode Overview](#operating-mode-overview)
2. [Full Node (Default)](#full-node-default)
3. [Archive Node](#archive-node)
4. [Boot Node](#boot-node)
5. [Mining Node](#mining-node)
6. [SNAP Sync vs Full Sync](#snap-sync-vs-full-sync)
7. [Sync Strategy Comparison](#sync-strategy-comparison)
8. [Mode Selection Guide](#mode-selection-guide)
9. [Configuration Examples](#configuration-examples)
10. [Migration Between Modes](#migration-between-modes)
11. [Several Chains on One Host](#several-chains-on-one-host)
12. [Roles](#roles)
13. [Troubleshooting](#troubleshooting)

## Operating Mode Overview

Fukuii supports several operating modes, each optimized for different use cases:

| Mode | Disk Space | Sync Time | Use Case | Serves Historical Data |
|------|-----------|-----------|----------|----------------------|
| **Full Node (SNAP Sync)** | ~400 GB | Hours to days | Standard operation, RPC queries | Recent blocks only (~64 blocks history) |
| **Full Node (Full Sync)** | ~400 GB | Days/Weeks | From-genesis validation | Recent blocks only (~64 blocks history) |
| **Archive Node** | ~600-800 GB | Days/Weeks | Deep reorgs, recent historical queries | The state of every block from the one its history begins at |
| **Boot Node** | Minimal | Minutes | Peer discovery only | No blockchain data |
| **Mining Node** | ~400 GB+ | Hours+ | Block production | Depends on sync mode |

### Mode Characteristics

```mermaid
graph LR
    A[Node Modes] --> B[Full Node]
    A --> C[Archive Node]
    A --> D[Boot Node]
    A --> E[Mining Node]
    
    B --> B1[SNAP Sync<br/>Quick, Recent History]
    B --> B2[Full Sync<br/>Slow, Full Validation]
    
    C --> C1[Complete History<br/>Large Storage]
    
    D --> D1[Discovery Only<br/>No Blockchain]
    
    E --> E1[Block Production<br/>Requires Full State]
    
    style B fill:#90EE90
    style C fill:#FFD700
    style D fill:#87CEEB
    style E fill:#FF6B6B
```

## Full Node (Default)

A **Full Node** validates all blocks and maintains the current state of the blockchain. This is the default and most common operating mode.

### Characteristics

- **Default Mode**: No special configuration required
- **Sync Strategy**: SNAP sync (downloads recent state from snap/1 peers, then imports blocks from there)
- **State Storage**: Maintains current state with limited history (default: 64 blocks)
- **Pruning**: Enabled (`basic` mode): the changeset records of the last `state.retention` blocks are kept
- **Deep reorgs**: on a proof-of-work chain (ETC, Mordor) a reorganisation deeper than
  `fukuii.state.retention.without-finality` (512 blocks, about two hours of ETC) cannot be followed in place, and the
  node syncs its state again. Run an archive node to follow one of any depth
- **RPC Capabilities**: Full current state queries, limited historical queries
- **Disk Requirements**: ~400 GB (Ethereum Classic as of 2025)
- **Initial Sync Time**: hours on Mordor, a day or more on ETC mainnet (peer-bound; see [Sync Lifecycle](../operations/sync-lifecycle.md))

### When to Use

✅ **Use Full Node when:**
- Running a standard ETC node for personal or business use
- Providing RPC endpoints for dApps (current state queries)
- Wallet operations and transaction submission
- General blockchain monitoring and participation
- Resource efficiency is important

❌ **Don't use Full Node when:**
- Need complete historical state queries (use Archive Node)
- Only need peer discovery (use Boot Node)
- Mining blocks (use Mining Node)

### Configuration

Full node is the **default configuration**. No changes needed to `base.conf`:

```hocon
fukuii {
  # SNAP sync enabled (default)
  sync {
    do-snap-sync = true
    snap-sync.pivot-block-offset = 64
  }
  
  # Basic pruning enabled (default)
  pruning {
    mode = "basic"
    history = 64
  }
}
```

### Starting a Full Node

**Docker:**
```bash
docker run -d \
  --name fukuii-full \
  --restart unless-stopped \
  -p 30303:30303 \
  -p 30303:30303/udp \
  -v fukuii-data:/app/data \
  ghcr.io/chippr-robotics/fukuii:latest
```

**From Distribution:**
```bash
# Default starts in full node mode
./bin/fukuii etc
```

**With Custom Configuration:**
```bash
./bin/fukuii -Dconfig.file=/path/to/full-node.conf etc
```

### Monitoring Full Node

Check sync status:
```bash
curl -X POST --data '{
  "jsonrpc":"2.0",
  "method":"eth_syncing",
  "params":[],
  "id":1
}' http://localhost:8546
```

Expected response (syncing):
```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "startingBlock": "0x0",
    "currentBlock": "0x5f5e10",
    "highestBlock": "0xc9d0b0"
  }
}
```

When synced, returns `false`:
```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": false
}
```

### Resource Requirements

| Resource | Minimum | Recommended |
|----------|---------|-------------|
| CPU | 4 cores | 8 cores |
| RAM | 8 GB | 16 GB |
| Disk | 500 GB SSD | 1 TB NVMe SSD |
| Network | 10 Mbps | 100 Mbps |

## Archive Node

An **Archive Node** keeps the history of its state: `eth_call`, `eth_getBalance`, `eth_getStorageAt`, `eth_getCode`,
`eth_getProof`, traces and the other state reads are answered at any block, however far behind the head, from the block
its history begins at. **The history begins where the node starts:** at the genesis when it executes the chain from
there, at the block a SNAP sync handed off at, or, on a data directory that was no archive, at its head on the first
start with `pruning.mode = "archive"`. A state read of an earlier block is refused, with an error that names the block
the history begins at. An archive also keeps changeset records, with which it moves its head back in a reorganisation:
see [how deep a reorganisation it follows](#how-deep-a-reorganisation-an-archive-follows). What it cannot follow it does
not clear its state for: it [stops and waits](#when-an-archive-stops-and-waits).

### Characteristics

- **State Storage**: The current state, its history, and changeset records (the last 65,536 blocks on proof of work)
- **Pruning**: None of the state history (`archive` mode)
- **Sync Strategy**: Full sync from genesis for the state of every block; after a SNAP sync the history begins at the block it handed off at
- **RPC Capabilities**: State queries (e.g., `eth_getBalance`) at any block from the one the history begins at
- **Disk Requirements**: ~600-800 GB initial, growing ~50-60 GB/year (ETC)
- **Initial Sync Time**: 7-14 days (full validation from genesis)

### When to Use

✅ **Use Archive Node when:**
- Need state queries, traces or proofs at past blocks
- Auditing and compliance requirements
- Research and data analysis

❌ **Don't use Archive Node when:**
- Only need current blockchain state (use Full Node)
- Limited disk space or budget constraints
- Fast initial sync is critical
- Running a personal wallet node

### Configuration

Create `archive-node.conf`:

```hocon
include "base.conf"

fukuii {
  # Disable SNAP sync - the history then begins at the genesis, and not at the block SNAP hands off at
  # Also optimize sync performance
  sync {
    do-snap-sync = false
    block-headers-per-request = 256
    block-bodies-per-request = 256
  }
  
  # Archive mode: the state history of every block
  pruning {
    mode = "archive"
  }
  
  # Optional: Increase peer limits for better connectivity during long sync
  network {
    peer {
      min-outgoing-peers = 30
      max-outgoing-peers = 100
      max-incoming-peers = 50
    }
  }
}
```

### Starting an Archive Node

**Docker:**
```bash
# Create custom config volume
docker run -d \
  --name fukuii-archive \
  --restart unless-stopped \
  -p 30303:30303 \
  -p 30303:30303/udp \
  -v fukuii-archive-data:/app/data \
  -v fukuii-archive-conf:/app/conf \
  -e JAVA_OPTS="-Xms8g -Xmx16g" \
  ghcr.io/chippr-robotics/fukuii:latest \
  -Dfukuii.sync.do-snap-sync=false \
  -Dfukuii.pruning.mode=archive
```

**From Distribution:**
```bash
# Start with archive configuration
./bin/fukuii \
  -J-Xms8g -J-Xmx16g \
  -Dfukuii.sync.do-snap-sync=false \
  -Dfukuii.pruning.mode=archive \
  etc
```

**With Configuration File:**
```bash
./bin/fukuii -Dconfig.file=/path/to/archive-node.conf etc
```

### Verifying Archive Mode

Query state at an old block:

```bash
# Replace 0x... with any block number from the one the history begins at
curl -X POST --data '{
  "jsonrpc":"2.0",
  "method":"eth_getBalance",
  "params":["0x0000000000000000000000000000000000000000", "0x..."],
  "id":1
}' http://localhost:8546
```

The archive node returns the balance at that block. For a block before the history the error says where it begins:
`missing trie node: the state of that block is not held; the state history of this node begins at block N, and traces, which run on the state of the parent block, at block N+1`.
So the first block that can be traced is the one after the first that can be read. The metric
`app_db_state_history_first` has the same number, and -1 on a node that is no archive.

### An Archive Synced by SNAP

A SNAP sync downloads one state, that of the block it hands off at, and the history begins there. Two things follow:

- **No earlier state is ever held.** For the state of every block, import or sync the chain from its genesis with
  `pruning.mode = "archive"` and `do-snap-sync = false`. Both have to be set before the first start: with SNAP on,
  which is the default, the first start clears the genesis state, and the data directory then has to be deleted. The
  mode has to be set before the first block: a `basic` data directory that is opened as an archive has a history from
  its head on.
- **A trie node the sync did not get can be missing from the history for good.** While the node is still part of the
  current state it is fetched when it is first needed. Once a later block has replaced it (a storage slot written, a
  contract destroyed and created again) nothing can fetch it any more: peers serve recent states only. A read of the
  old state that needs it is then refused with `missing trie node`, at every try. It never returns a wrong value, reads
  of other accounts, slots and blocks are not affected, and the node follows the chain as before. It is logged at
  `[STATE-HISTORY]` and counted in `app_db_state_history_faults_total{kind="hole"}`. An archive executed from the
  genesis has no such holes.

### How Deep a Reorganisation an Archive Follows

Two bounds apply, and the smaller one decides.

| | Proof of work (ETC, Mordor) | With a consensus client (ETH and its test networks) |
|---|---|---|
| Records kept | The last 65,536 blocks (`fukuii.state.archive.record-blocks`) | The distance to the finalized block and 16 more, at least 64: about 80 to 100 blocks while the chain finalizes. With no finalized block, `record-blocks` |
| What the node takes in | **512 blocks** above the fork as it meets them, counted on the longer of the branch and this node's own chain (`fukuii.sync.max-ready-blocks-queue-size`). **A longer branch** once its headers, 8,192 at most, are found valid and heavier than the head, and up to **128 MiB** of blocks, this node's own above the fork counted with them (`fukuii.sync.max-deep-branch-bytes`). A branch is weighed and handed to the import whole, so all its blocks wait in memory | Of a branch that leaves this node's chain, up to 64 blocks it has not executed yet (`fukuii.state.recovery.max-blocks`, which is `pruning.history` unless set). Of a straight extension of its chain, up to 8,192 (`fukuii.state.recovery.max-catch-up`) |

So with the shipped settings a proof-of-work archive follows a reorganisation of up to 512 blocks as it meets it, and a
longer one by itself too, with no restart, in this order:

1. The headers of the branch are asked of the peer that has it, until they outweigh the head by the difficulty of 64
   blocks, or the peer has no more. They are checked as an import checks them, the seals with them, and imports go on
   meanwhile. No block is asked for before that, so a peer cannot make the node hold the blocks of a branch that no one
   mined. The seal of the first header, and of one in each answer, is checked as they arrive, and a peer whose headers are
   not valid is blacklisted. One that sends fewer than 20 a second, after a grace of three `peer-response-timeout`s (270 s
   as shipped), is given up; what it sent is kept, and the next peer asked goes on from there. A peer that was too slow,
   or whose headers do not outweigh the head, or that offers a branch refused a while ago, is not asked for such headers
   again for 15 minutes, or for twice as long as it held the fetch where that is more, 30 minutes at most (one minute at
   least where a request failed). It serves blocks as before, but no fork is resolved with it meanwhile, a short one
   neither: another peer is asked, and with no other the node goes on with its own chain and looks at the fork again
   when it next meets it.
2. Exactly the blocks of those headers are fetched, from any peer. Meanwhile the head stays and is served, but **the
   node imports no block of its own chain from its peers**; blocks its own miner seals are imported. A try ends when no
   block came for 270 s, or after 270 s and one second for each block of the branch: for 7,000 blocks, two hours at the
   very most. `app_regularsync_deepbranch_blocks_missing_gauge` and `app_regularsync_deepbranch_bytes_gauge` show how far
   it is, and the log names the peer that answered last when a try is given up.
3. The branch is executed in one reorganisation. If a block of it fails, the head goes back to the old
   one, unless the blocks before it already outweigh that: they then stay. **The reorganisation is many writes, not
   one.** A node that is killed during it starts again on a valid head with that head's state: the old head, a block of
   the old chain on the way down, the fork, or a block of the branch. It goes on from there and follows the heavier chain
   as its peers offer it. This is tested with a kill after every single write, on a branch of ten blocks.

It stops, with the reason in the `[STATE-HOLD]` line, where the heavier branch forks below its records, where the blocks
take more than `max-deep-branch-bytes`, where it takes more than 8,192 headers to outweigh the head, or where no peer
served the blocks in three tries. A branch refused for one of the last three is not followed until the node starts again.
To know that a branch is the heavier, an archive reads its headers up to 73,728, also where the fork is below its records:
it never waits at a branch it has not seen to be the heavier. Past 8,192 it goes on only while the branch, at the
difficulty it has, will outweigh the head within the 73,728. **A branch that is not shown the heavier by then decides
nothing**: the node stays on its chain and goes on mining. A `basic` node reads 8,192 headers at most and does the same
past them, without a clear.

**Alert on `app_regularsync_deepbranch_undecided_total`**: any increase is such a branch, with the line
`[STATE-REORG-TOO-DEEP] ... decides nothing` at ERROR. Nothing stops, so this counter is the only sign besides the log.
Compare the node's head with an explorer's or another client's. If theirs is the same chain, there is nothing to do: a
peer offered a long, lighter branch. If theirs is the branch, stop mining on this node, and sync it again.
`app_regularsync_deepbranch_headerfetches_total` counts how the header fetches ended: many `TooSlow`, `NoMore` or
`OffTrack` with no reorganisation known elsewhere are peers that offer branches for nothing.

The reorganisations of Ethereum Classic in 2020 were 3,000 to 7,000 blocks long.
In 128 MiB, a branch and the node's own blocks of 7,000 each may be 9.6 kB a block on average.

A `basic` node does the same for a fork within its own records, 512 blocks as shipped: a longer branch that leaves its
chain there no longer costs it its state. With a consensus client none of this applies.

Automated tests drive this with a branch of 530 blocks, through the node's own fetcher, importer and store; the peer is
simulated and is told to have the fork, and the blocks are nearly empty. Moves of the head back over 7,000 blocks are
tested by themselves. **Not measured:** how long the execution of a branch of 7,000 blocks takes, and the heap it needs
beyond its blocks.
None has been run on a live node. Up to as many blocks as the setting says are held in memory whenever the node is
behind, so raise it for this only, and restart the node without it afterwards.

### When an Archive Stops and Waits

A `basic` node that cannot follow the chain with the state it has clears that state and syncs again. An archive would
lose its history by that, so it **stops and waits for its operator**. It happens when

- a heavier chain (proof of work) of more than 512 blocks takes more memory than one may (128 MiB of blocks as shipped,
  `fukuii.sync.max-deep-branch-bytes`), or no peer serves its blocks, or
- such a chain leaves it below the blocks it has changeset records for, or
- the consensus client names a head on a chain the node cannot reach by the bounds above: at once where the chain is too
  long, and after 64 refused fork choices where the head could not be moved to it, or
- the node's own state is at fault, and has refused its chain for some time (64 blocks, or 64 fork choices).

A node that is only behind its consensus client is not such a node. While the blocks between its head and the client's
are still to come, however many, a refused fork choice does not count as long as the node gets nearer: its head rises
by import. The 64 fork choices, and 64 slots (about 13 minutes), are counted from its last progress. They are not
counted while it has no peers either, and begin afresh when it has one. A head that goes back and forth is no progress,
nor is one found to be on another chain than the client's. A fault of the node's own state always counts.

Time in which the node was not asked is no part of the 64 slots: it was paused, its machine slept, or its consensus
client was off. After two minutes of it the count begins afresh, so the node has about 13 minutes from its return to
import its first block. Nor does a fork choice count while the node executes one block for the first time, however long
that takes. Both have an end: a node that makes no progress for 256 fork choices, and 256 slots in which it was asked
(about 51 minutes), gives its state up, or waits for its operator, all the same
(`fukuii.state.recovery.escalation-refusals-at-most`). Once it has met a fault of its own state, nothing is excused until
its head moves.

The log says at `[STATE-WAIT]` what is counted, every 16 refused fork choices, and when a pause or a long block is the
reason that it is not. If the node follows its client again before the state is cleared, it keeps the state and says so
there.

While it waits:

| | |
|---|---|
| Head, state, history | Kept, and served over JSON-RPC as before |
| Mining, `eth_getWork`, stratum | No work: on proof of work the chain this node is on is the lighter one. Stratum jobs are withdrawn, `eth_submitWork` answers `false`, and a block that is sealed all the same is dropped (`app_regularsync_mined_dropped_total{reason="held"}`). Hashrate reports are taken as before |
| Consensus client | Answered `SYNCING` for heads of the chain it cannot follow. **A validator on this node is not on duty**: see below |
| `eth_syncing` | On the public port an error, `the sync stopped: ...`, with the reason. On the Engine API port the usual sync object, so that the consensus client goes on sending the fork choices that can end the wait |
| `/health` of the RPC port | 200, as always: it says that the process runs |
| `/readiness` (503) and `/healthcheck` (500) of the RPC port; `/ready` of the admin API | Not ready, with the reason (`sync_stopped` in `notReady`, and `syncStopped`, in the admin body) |
| Log | One ERROR line at `[STATE-HOLD]` when it begins, each hour, and at each start |
| Metric | `app_db_state_archive_held` is 1 |

**Probes.** Use `/health` for liveness, and `/readiness` to take the node out of a load balancer. Do not let a failing
`/readiness` or `/healthcheck` restart it: a restart ends no hold, and the probe would restart it for
ever. The images' own health check asks for the client version and is not affected.

**Validators.** While the node answers `SYNCING`, its consensus client is optimistic: it proposes no block and attests
to nothing. Do not run a validator on an archive as its only execution client. Give the consensus client or the
validator client a second one to fail over to, a `basic` node for example, which syncs again by itself.

A restart by itself changes nothing: the hold is stored in the data directory. What you can do:

1. **Nothing on this node, if the refused chain is not the one to follow.** Look at the block the log names in an
   explorer, and at your peers or your consensus client. On proof of work the hold ends by itself when this node's chain
   is heavier than the refused branch; at equal weight only if the node took the branch. With a consensus client it ends
   when a refused head is on this node's chain, or when the client sets a head above all of them. The head
   the node has already counts too, if it is higher than every refused one: the client is back on this chain. A fork
   choice for an older block, or for a head no higher than a refused one, does not end it, though it is answered `VALID`.
2. **Follow the branch and keep the history, where it was refused for its length or its size only.** The log then offers
   it. If the reason names `sync.max-deep-branch-bytes`, stop the node and start it with a higher value, with the heap
   for it: that setting can stay. Or, whatever the size, start it with the value of
   `-Dfukuii.sync.max-ready-blocks-queue-size` the log gives, about twice the length of the branch. Both need a
   connected peer that serves the branch. With the second one, once it is followed, restart the node without the
   setting: the default stays 512, since it also holds the fetch back while the import is behind.
3. **Keep a full history.** Go on from a copy of the data directory that was made below the fork, or import the chain
   from its genesis into a new directory.
4. **Give the history up.** Stop the node, copy the data directory if you may want it, and start it once with the hash
   from the log:

    ```bash
    ./bin/fukuii -Dfukuii.state.archive.allow-clear=0x<hash from the [STATE-HOLD] line> etc
    ```

    When the chain is refused again, the state and the history are deleted and the node syncs. The history then begins
    where that sync ends. The value permits **one** clear, for that chain: another chain, or the same one a second time,
    makes the node wait again, also if the setting was left in place. (For the same proof-of-work branch a second time,
    start once with `-Dfukuii.state.recovery.forget-given-up-branches=true` as well.)

If the record of the hold cannot be read, the node is held and says so. The next chain it refuses names what it waits
for. If none is refused, start it once with `-Dfukuii.state.recovery.forget-given-up-branches=true`: that removes the
record and clears nothing.

### Going Back to Basic

`pruning.mode = "basic"` is refused on a data directory that has a history, since the history would stop and could not
be continued. To give it up for good, start once with `-Dfukuii.pruning.mode=basic
-Dfukuii.state.archive.drop-history=true`. The state stays: no sync is needed. Storage rows of contracts that were
destroyed meanwhile stay on disk.

### Disk and Time, Measured

One import of ETH blocks 0 to 1,000,000 with every changeset record still kept (B-1149, 2026-12-24, one host): 2,742
seconds and 7.51 GB. This release keeps the records of the last 65,536 blocks at most, which was 5.4 kB a block on that
range, so its database is smaller; that import has not been measured yet. The history itself took about 1.6 kB a block
on blocks 900,000 to 999,999. Reads at every depth down to block 1 took 14 to 35 ms. There is no measurement for ETC,
Mordor or later, larger blocks: the figures under Characteristics and below are estimates. An archive of Ethereum
mainnet is not promised in 1.0.0.

An archive database from a build that kept every record drops the old ones by itself: each new block removes up to 1,024
of them, until those named [above](#how-deep-a-reorganisation-an-archive-follows) are left.

### Resource Requirements

| Resource | Minimum | Recommended |
|----------|---------|-------------|
| CPU | 8 cores | 16 cores |
| RAM | 16 GB | 32 GB |
| Disk | 1 TB SSD | 2 TB NVMe SSD |
| Network | 100 Mbps | 1 Gbps |

### Archive Node Considerations

**Advantages:**
- ✅ The state of every block from the one its history begins at
- ✅ Never clears its state on its own
- ✅ Support all RPC queries without limitations
- ✅ Ideal for analytics and block explorers
- ✅ Can serve as authoritative data source

**Disadvantages:**
- ❌ Very long initial sync time (1-2 weeks)
- ❌ Requires significant disk space
- ❌ Higher operational costs
- ❌ More resource-intensive

## Boot Node

A **Boot Node** (or **Discovery Node**) serves as an entry point for new nodes joining the network. It participates in peer discovery but doesn't sync or store blockchain data.

### Characteristics

- **Purpose**: Peer discovery and network bootstrapping
- **Blockchain Sync**: Disabled
- **State Storage**: None
- **Disk Requirements**: Minimal (~100 MB)
- **RPC Capabilities**: None (discovery only)
- **Resource Usage**: Very low

### When to Use

✅ **Use Boot Node when:**
- Operating network infrastructure for peer discovery
- Running a public bootstrap service
- Testing network connectivity
- Lightweight monitoring of network health
- Need to minimize resource usage

❌ **Don't use Boot Node when:**
- Need blockchain data or RPC endpoints
- Want to validate transactions or blocks
- Need to mine or produce blocks

### Configuration

Fukuii includes a pre-configured bootnode configuration file optimized for peer discovery. The configuration file is located at:
- **In source:** `src/main/resources/conf/bootnode.conf`
- **In distribution:** `conf/bootnode.conf`

The bootnode configuration includes:
- SNAP sync disabled
- RPC endpoints disabled
- Maximized peer limits (500 outgoing, 200 incoming)
- Aggressive discovery settings (30s scan interval, 64 bucket size)
- Enhanced known-nodes persistence (2000 nodes)
- Comprehensive inline documentation

**Quick Start with Pre-configured File:**

```bash
# Using the included bootnode.conf
./bin/fukuii -Dconfig.file=conf/bootnode.conf etc
```

**Custom Configuration Example:**

If you need to customize the bootnode settings, you can create your own configuration file:

```hocon
include "app.conf"

fukuii {
  # Keep SNAP's state download off (bootnode.conf does the same)
  sync {
    do-snap-sync = false
  }
  
  # Disable RPC (bootnodes don't serve RPC)
  network {
    rpc {
      http {
        enabled = false
      }
      ipc {
        enabled = false
      }
    }
    
    # Enable and optimize discovery
    discovery {
      discovery-enabled = true
      scan-interval = 30.seconds
      kademlia-bucket-size = 64
      kademlia-alpha = 5
      
      # Set your public IP/hostname
      # host = "boot.example.com"
    }
    
    # High peer limits for boot node
    peer {
      min-outgoing-peers = 100
      max-outgoing-peers = 500
      max-incoming-peers = 200
    }
    
    # Enhanced peer persistence
    known-nodes {
      persist-interval = 10.seconds
      max-persisted-nodes = 2000
    }
  }
}
```

For complete documentation and all available settings, see `conf/bootnode.conf` in your Fukuii distribution.

### Starting a Boot Node

**Recommended: Using Pre-configured File**

The easiest way to start a bootnode is using the included `bootnode.conf`:

```bash
# From distribution
./bin/fukuii -Dconfig.file=conf/bootnode.conf etc
```

**Docker with Pre-configured File:**
```bash
docker run -d \
  --name fukuii-bootnode \
  --restart unless-stopped \
  -p 30303:30303/udp \
  -p 30303:30303 \
  -v fukuii-bootnode-data:/app/data \
  -v $(pwd)/conf:/app/conf:ro \
  ghcr.io/chippr-robotics/fukuii:latest \
  -Dconfig.file=/app/conf/bootnode.conf etc
```

**Alternative: Docker with Inline Configuration:**
```bash
docker run -d \
  --name fukuii-bootnode \
  --restart unless-stopped \
  -p 30303:30303/udp \
  -p 30303:30303 \
  -v fukuii-bootnode-data:/app/data \
  -e JAVA_OPTS="-Xms2g -Xmx4g" \
  ghcr.io/chippr-robotics/fukuii:latest \
  -Dfukuii.sync.do-snap-sync=false \
  -Dfukuii.network.rpc.http.enabled=false \
  -Dfukuii.network.peer.max-outgoing-peers=500 \
  -Dfukuii.network.peer.max-incoming-peers=200 \
  etc
```

**Alternative: From Distribution with Inline Flags:**
```bash
./bin/fukuii \
  -J-Xms2g -J-Xmx4g \
  -Dfukuii.sync.do-snap-sync=false \
  -Dfukuii.network.rpc.http.enabled=false \
  -Dfukuii.network.peer.max-outgoing-peers=500 \
  -Dfukuii.network.peer.max-incoming-peers=200 \
  etc
```

### Getting Boot Node Address

To use your boot node, others need your enode URL:

1. **Find Node ID:** the second line of `node.key` in the data directory; the first is the private key.
```bash
sed -n 2p ~/.fukuii/etc/node.key
```

2. **Construct enode URL:**
```
enode://<node-id>@<public-ip>:30303
```

3. **Share with Network:**
Others can add your boot node to their configuration:

```hocon
fukuii.blockchains.etc.bootstrap-nodes = [
  "enode://your-node-id@your-ip:30303",
  # ... other boot nodes
]
```

### Monitoring Boot Node

Check peer connectivity:
```bash
# View logs for peer connections
tail -f ~/.fukuii/etc/logs/fukuii.log | grep -i "peer\|discovery"
```

Look for messages like:
```
[INFO] Discovery - Found 45 peers in routing table
[INFO] PeerManager - Connected to peer enode://abc123...
```

### Resource Requirements

| Resource | Minimum | Recommended |
|----------|---------|-------------|
| CPU | 1 core | 2 cores |
| RAM | 1 GB | 2 GB |
| Disk | 1 GB | 5 GB |
| Network | 10 Mbps | 50 Mbps |

## Mining Node

A **Mining Node** validates transactions, creates blocks, and participates in consensus by mining new blocks using Proof of Work.

### Characteristics

- **Block Production**: Creates and proposes new blocks
- **Consensus Participation**: Competes in PoW mining
- **State Requirements**: Requires full current state
- **Sync Strategy**: SNAP sync acceptable, but must stay synchronized
- **Resource Usage**: High CPU usage during mining

### When to Use

✅ **Use Mining Node when:**
- Participating in network consensus
- Running a mining pool
- Testing mining functionality
- Contributing hashrate to ETC network

❌ **Don't use Mining Node when:**
- On networks that don't use PoW (not applicable to ETC)
- Don't have GPU/ASIC mining hardware
- Only need to observe the network

### Configuration

Create `mining-node.conf`:

```hocon
include "base.conf"

fukuii {
  # Mining configuration
  mining {
    # Your Ethereum address to receive mining rewards
    coinbase = "0xYOUR_ETHEREUM_ADDRESS_HERE"
    
    # Enable mining
    mining-enabled = true
    
    # Number of CPU mining threads (CPU mining is not profitable)
    # For GPU mining, use external mining software with this node's RPC
    num-threads = 4
    
    # Optional: Custom extra data in mined blocks
    header-extra-data = "Fukuii Miner"
    
    # Mining protocol
    protocol = "pow"
  }
  
  # SNAP sync for a quick start (the default)
  sync {
    do-snap-sync = true
  }
  
  # Use basic pruning (mining needs current state, not full history)
  pruning {
    mode = "basic"
    history = 64
  }
  
  # Network configuration
  network {
    # Optimize peer connectivity for miners
    peer {
      min-outgoing-peers = 30
      max-outgoing-peers = 100
    }
    
    # Enable RPC for external miners (getWork/submitWork)
    rpc {
      http {
        enabled = true
        interface = "localhost"  # Use "0.0.0.0" for external miners (SECURITY RISK)
        port = 8546
      }
      
      # Enable mining-related APIs
      # Note: 'personal' API removed for security - manage keys separately
      # 'fukuii' API provides Fukuii-specific methods; use localhost interface for security
      apis = "eth,web3,net,fukuii"
    }
  }
}
```

### Starting a Mining Node

**From Distribution:**
```bash
./bin/fukuii \
  -J-Xms8g -J-Xmx16g \
  -Dfukuii.mining.mining-enabled=true \
  -Dfukuii.mining.coinbase=0xYOUR_ADDRESS \
  etc
```

**With Configuration File:**
```bash
./bin/fukuii -Dconfig.file=/path/to/mining-node.conf etc
```

### Mining with External Software

For GPU/ASIC mining, use external mining software with Fukuii's RPC:

**Example with ethminer:**
```bash
# Start Fukuii mining node (RPC only, no CPU mining)
./bin/fukuii \
  -Dfukuii.mining.coinbase=0xYOUR_ADDRESS \
  -Dfukuii.network.rpc.http.interface=0.0.0.0 \
  etc

# Connect ethminer to Fukuii (use -U for CUDA, -G for OpenCL)
# For local mining on the same machine:
ethminer -U http://127.0.0.1:8546

# For remote mining:
ethminer -U http://YOUR_SERVER_IP:8546
```

### Verifying Mining Status

Check if mining is active:
```bash
curl -X POST --data '{
  "jsonrpc":"2.0",
  "method":"eth_mining",
  "params":[],
  "id":1
}' http://localhost:8546
```

Response:
```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": true
}
```

Get current hashrate:
```bash
curl -X POST --data '{
  "jsonrpc":"2.0",
  "method":"eth_hashrate",
  "params":[],
  "id":1
}' http://localhost:8546
```

### Mining Considerations

**Important Notes:**
- ⚠️ **CPU mining is NOT profitable** - Modern ETC mining requires GPUs or ASICs
- ⚠️ **Keep node synchronized** - Mining on an outdated chain wastes resources
- ⚠️ **Set correct coinbase** - Double-check your reward address
- ⚠️ **Monitor network difficulty** - Ensure competitive hashrate

**Mining Pool Alternative:**
Instead of solo mining, consider joining a mining pool for more consistent rewards.

### Resource Requirements

| Resource | Mining with External Miner | CPU Mining (Not Recommended) |
|----------|---------------------------|------------------------------|
| CPU | 8 cores | 16+ cores |
| RAM | 16 GB | 16 GB |
| Disk | 500 GB SSD | 500 GB SSD |
| Network | 100 Mbps | 100 Mbps |
| GPU | Mining GPU required | N/A |

## SNAP Sync vs Full Sync

Fukuii supports two synchronization strategies that affect initial sync time and validation approach.

### Sync Strategy Comparison

```mermaid
graph TB
    subgraph "SNAP Sync"
        A[Start] --> B[Pick a Pivot ~64 Blocks Behind the Head]
        B --> C[Download Account, Storage & Bytecode Ranges]
        C --> D[Heal the State Trie to the Pivot Root]
        D --> E[Continue Regular Sync]
        E --> F[Synced]
    end
    
    subgraph "Full Sync"
        G[Start] --> H[Download Block Headers from Genesis]
        H --> I[Download All Block Bodies]
        I --> J[Execute All Transactions]
        J --> K[Build Complete State]
        K --> L[Synced]
    end
    
    style A fill:#90EE90
    style G fill:#FFD700
    style F fill:#87CEEB
    style L fill:#87CEEB
```

### SNAP Sync (Default)

**How It Works:**
1. Picks a pivot block ~64 blocks behind the network head (`snap-sync.pivot-block-offset`)
2. Downloads the pivot's state from snap/1 peers as account, storage and bytecode ranges, and the chain's headers, bodies and receipts alongside
3. Heals the state trie until it matches the pivot's state root, then validates it
4. Continues with regular synchronization

**Configuration:**
```hocon
fukuii.sync.do-snap-sync = true
```

**Characteristics:**
- ⚡ **Fast**: hours on Mordor, a day or more on ETC mainnet
- 💾 **Efficient**: Downloads state, not all historical transactions
- ✅ **Secure**: Every range is checked against its Merkle proof and the pivot's state root
- 📊 **Limited History**: Only maintains ~64 blocks of state history
- 🔌 **Needs snap/1 peers**: with none reachable, SNAP goes dormant and retries on a fresh pivot (3 minutes, doubling to a 20-minute cap). On a network with no snap-serving peers, use full sync.

**When to Use:**
- Default for most deployments
- When fast initial sync is priority
- Standard full node operation
- Resource-efficient setup

### Fast Sync (Removed)

Fast sync is gone: it could not finish on today's networks (eth/67 and later peers do not serve
`GetNodeData`), no other client supports it, and SNAP sync replaces it. What an upgraded node does:

- **`fukuii.sync.do-fast-sync` and the other fast-sync keys are ignored.** The node logs one warning
  per key it finds and starts normally. The keys are listed in the
  [CHANGELOG](https://github.com/chippr-robotics/fukuii/blob/main/CHANGELOG.md).
- **If you set `do-fast-sync = false` to sync from genesis** (an archive node, for example), set
  `fukuii.sync.do-snap-sync = false` instead. Otherwise the node uses SNAP sync.
- **A node that was part-way through fast sync** starts SNAP sync on its next start, with the pivot
  kept above the block fast sync had reached (that block has no state behind it). The floor
  survives restarts and is cleared when SNAP completes; fast sync's progress record is deleted. With
  `do-snap-sync = false` the node starts regular sync and logs an error: regular sync fetches the
  missing state node by node and, if peers cannot serve it, re-syncs with SNAP anyway.
- **A node where fast sync finished earlier** continues with regular sync, even with
  `do-snap-sync` on, unless SNAP has progress there (then SNAP resumes). If fast sync left gaps in
  the state, regular sync fetches them from peers and, failing that, re-syncs with SNAP from a newer
  pivot.
- **`fukuii_resetFastSync` and `fukuii_restartFastSync` were removed**, along with the
  `app_fastsync_*` metrics.

### Full Sync

**How It Works:**
1. Downloads all block headers from genesis to current
2. Downloads all block bodies and transactions
3. Executes every transaction from genesis
4. Builds complete state by replaying entire chain history

**Configuration:**
```hocon
fukuii.sync.do-snap-sync = false
```

**Characteristics:**
- 🐢 **Slow**: 7-14 days to sync
- 🔍 **Complete Validation**: Executes and validates every transaction
- 📚 **Full History**: Can maintain complete historical state (with archive mode)
- 💪 **Maximum Security**: Independent verification of entire chain

**When to Use:**
- Running an archive node (required)
- Maximum security and independence
- Research and auditing purposes
- When time is not critical

### Sync Mode Configuration Examples

**SNAP Sync (Default):**
```bash
./bin/fukuii etc  # SNAP sync enabled by default
```

**Full Sync:**
```bash
./bin/fukuii -Dfukuii.sync.do-snap-sync=false etc
```

**SNAP Sync with Custom Pivot Offset:**
```bash
./bin/fukuii \
  -Dfukuii.sync.snap-sync.pivot-block-offset=128 \
  etc
```

## Sync Strategy Comparison

| Aspect | SNAP Sync | Full Sync |
|--------|-----------|-----------|
| **Initial Sync Time** | Hours to days | 7-14 days |
| **Disk I/O During Sync** | Moderate | Very High |
| **Network Bandwidth** | State plus chain data | ~400 GB+ |
| **CPU Usage During Sync** | Moderate | High |
| **Historical State** | Limited (~64 blocks) | Can be complete (with archive mode) |
| **Security Model** | Merkle-proof-checked state at the pivot | Full transaction execution |
| **Archive Node Compatible** | ❌ No | ✅ Yes |
| **Mining Ready** | ✅ Yes (after sync) | ✅ Yes (after sync) |
| **Recommended For** | Most users, production deployments | Archive nodes, maximum security |

### Detailed Sync Process Flow

```mermaid
sequenceDiagram
    participant N as Fukuii Node
    participant P as Peer Nodes
    participant DB as Local Database
    
    Note over N,P: SNAP Sync Process
    
    N->>P: Request pivot block (tip - offset)
    P->>N: Pivot block header
    N->>P: GetAccountRange / GetStorageRanges / GetByteCodes at the pivot root
    P->>N: State ranges with Merkle proofs
    N->>DB: Verify proofs and store state
    N->>P: GetTrieNodes for nodes still missing (healing)
    P->>N: Trie nodes
    N->>P: Request headers, bodies and receipts
    P->>N: Chain data
    N->>DB: Validate and store blocks
    
    Note over N: Switch to regular sync
    
    N->>P: Request new blocks
    P->>N: Latest blocks
    N->>N: Execute transactions
    N->>DB: Update state
    
    Note over N: Synced - Regular Operation
```

## Mode Selection Guide

Choose the right operating mode based on your requirements:

### Decision Matrix

```mermaid
graph TD
    A[What is your primary use case?] --> B{Need historical<br/>state queries?}
    A --> C{Need blockchain<br/>data at all?}
    A --> D{Mine blocks?}
    
    B -->|Yes| E[Archive Node<br/>~800 GB, 7-14 days sync]
    B -->|No| F[Full Node<br/>~400 GB, hours-days sync]
    
    C -->|No| G[Boot Node<br/>~1 GB, minutes]
    C -->|Yes| B
    
    D -->|Yes| H[Mining Node<br/>~400 GB, hours-days sync<br/>+ mining hardware]
    D -->|No| C
    
    style E fill:#FFD700
    style F fill:#90EE90
    style G fill:#87CEEB
    style H fill:#FF6B6B
```

### Use Case Recommendations

| Use Case | Recommended Mode | Rationale |
|----------|------------------|-----------|
| **Personal Wallet** | Full Node (SNAP Sync) | Quick sync, minimal resources, full functionality |
| **dApp Backend** | Full Node (SNAP Sync) | Current state queries, reasonable resources |
| **Block Explorer** | Archive Node (Full Sync) | Complete historical queries required |
| **Analytics Platform** | Archive Node (Full Sync) | Historical state analysis |
| **Public RPC Service** | Archive Node (Full Sync) | Serve all RPC query types |
| **Mining Operation** | Mining Node (SNAP Sync) | Quick start, focus on mining |
| **Network Infrastructure** | Boot Node | Peer discovery service, minimal resources |
| **Development/Testing** | Full Node (SNAP Sync) | Quick setup for development |
| **Regulatory Compliance** | Archive Node (Full Sync) | Complete audit trail required |

## Configuration Examples

### Example 1: Standard Full Node

**File:** `full-node.conf`

```hocon
include "base.conf"

fukuii {
  # Network selection is in base.conf via include chain
  
  # SNAP sync for a quick start (the default)
  sync {
    do-snap-sync = true
  }
  
  # Basic pruning
  pruning {
    mode = "basic"
    history = 64
  }
  
  # Standard peer configuration
  network {
    peer {
      min-outgoing-peers = 20
      max-outgoing-peers = 50
      max-incoming-peers = 30
    }
    
    rpc {
      http {
        enabled = true
        interface = "localhost"
        port = 8546
      }
      apis = "eth,web3,net"
    }
  }
}
```

**Start:**
```bash
./bin/fukuii -Dconfig.file=full-node.conf etc
```

### Example 2: High-Performance Archive Node

**File:** `archive-node-optimized.conf`

```hocon
include "base.conf"

fukuii {
  # Full sync from genesis
  sync {
    do-snap-sync = false
    
    # Optimize sync performance
    block-headers-per-request = 384
    block-bodies-per-request = 384
  }
  
  # Archive mode - no pruning
  pruning {
    mode = "archive"
  }
  
  # High peer limits for better connectivity
  network {
    peer {
      min-outgoing-peers = 40
      max-outgoing-peers = 150
      max-incoming-peers = 75
    }
    
    rpc {
      http {
        enabled = true
        interface = "0.0.0.0"  # ⚠️ Use firewall/proxy
        port = 8546
        
        # Rate limiting for public access
        rate-limit {
          enabled = true
          min-request-interval = 100.milliseconds
        }
      }
      
      # Full API suite for archive node
      # Note: 'personal' API removed for security - manage keys separately
      apis = "eth,web3,net,fukuii,debug"
    }
  }
  
  # Optimize database
  db {
    rocksdb {
      # Larger cache for better performance
      block-cache-size = 268435456  # 256 MB
      
      # Optimize write performance during sync
      # (these are advanced settings, use with caution)
    }
  }
}
```

**Start with JVM optimization:**
```bash
./bin/fukuii \
  -J-Xms16g \
  -J-Xmx32g \
  -J-XX:+UseG1GC \
  -J-XX:MaxGCPauseMillis=200 \
  -Dconfig.file=archive-node-optimized.conf \
  etc
```

### Example 3: Public Boot Node

**File:** `boot-node.conf`

```hocon
include "base.conf"

fukuii {
  # Keep SNAP's state download off (bootnode.conf does the same)
  sync {
    do-snap-sync = false
  }
  
  # Minimal pruning config (not used since not syncing)
  pruning {
    mode = "basic"
  }
  
  network {
    # Set your public IP/hostname
    discovery {
      discovery-enabled = true
      host = "boot.example.com"  # Your public hostname
      port = 30303
      scan-interval = 20.seconds
      kademlia-bucket-size = 64
    }
    
    # High peer capacity
    peer {
      min-outgoing-peers = 100
      max-outgoing-peers = 500
      max-incoming-peers = 200
    }
    
    # Disable RPC
    rpc {
      http {
        enabled = false
      }
      ipc {
        enabled = false
      }
    }
  }
}
```

**Using the Built-in Configuration:**
```bash
# Recommended: Use the included bootnode.conf
./bin/fukuii \
  -J-Xms2g \
  -J-Xmx4g \
  -Dconfig.file=conf/bootnode.conf \
  etc
```

**Note:** The included `conf/bootnode.conf` provides a comprehensive, production-ready configuration with detailed documentation. See that file for all available settings and best practices.

### Example 4: Mining Pool Node

**File:** `mining-pool.conf`

```hocon
include "base.conf"

fukuii {
  mining {
    coinbase = "0xYOUR_POOL_ADDRESS"
    mining-enabled = false  # External miners via RPC
    header-extra-data = "My Mining Pool"
    protocol = "pow"
  }
  
  # SNAP sync for a quick start (the default)
  sync {
    do-snap-sync = true
  }
  
  # Basic pruning sufficient for mining
  pruning {
    mode = "basic"
    history = 64
  }
  
  # Strong peer connectivity
  network {
    peer {
      min-outgoing-peers = 50
      max-outgoing-peers = 150
      max-incoming-peers = 100
    }
    
    rpc {
      http {
        enabled = true
        # ⚠️ SECURITY WARNING: Exposes RPC to all network interfaces
        # Ensure proper firewall rules, consider reverse proxy with authentication
        # or use VPN for production deployments
        interface = "0.0.0.0"
        port = 8546
        
        # Rate limiting for miner requests
        rate-limit {
          enabled = true
          min-request-interval = 50.milliseconds
        }
      }
      
      # Mining-related APIs (includes fukuii for mining-specific methods)
      # ⚠️ SECURITY: fukuii API may contain administrative methods
      # Consider restricting API list for public-facing deployments
      apis = "eth,web3,net,fukuii"
    }
  }
}
```

**Start:**
```bash
./bin/fukuii \
  -J-Xms8g \
  -J-Xmx16g \
  -Dconfig.file=mining-pool.conf \
  etc
```

### Example 5: Docker Compose Multi-Mode Setup

**File:** `docker-compose.yml`

```yaml
version: '3.8'

services:
  # Full node for general use
  fukuii-full:
    image: ghcr.io/chippr-robotics/fukuii:latest
    container_name: fukuii-full
    restart: unless-stopped
    ports:
      - "30303:30303"
      - "30303:30303/udp"
      - "127.0.0.1:8546:8546"
    volumes:
      - fukuii-full-data:/app/data
    environment:
      - JAVA_OPTS=-Xms8g -Xmx16g
    command: etc
    
  # Archive node for historical queries
  fukuii-archive:
    image: ghcr.io/chippr-robotics/fukuii:latest
    container_name: fukuii-archive
    restart: unless-stopped
    ports:
      - "9077:30303"
      - "30304:30303/udp"
      - "127.0.0.1:8547:8546"
    volumes:
      - fukuii-archive-data:/app/data
    environment:
      - JAVA_OPTS=-Xms16g -Xmx32g
    command: >
      etc
      -Dfukuii.sync.do-snap-sync=false
      -Dfukuii.pruning.mode=archive
      -Dfukuii.network.server-address.port=9077
      -Dfukuii.network.discovery.port=30304
    
  # Boot node for peer discovery
  fukuii-boot:
    image: ghcr.io/chippr-robotics/fukuii:latest
    container_name: fukuii-boot
    restart: unless-stopped
    ports:
      - "30305:30303/udp"
      - "9078:30303"
    volumes:
      - fukuii-boot-data:/app/data
      - ./conf:/app/conf:ro  # Mount config directory
    environment:
      - JAVA_OPTS=-Xms2g -Xmx4g
    command: >
      etc
      -Dconfig.file=/app/conf/bootnode.conf
      -Dfukuii.network.discovery.port=30305
      -Dfukuii.network.server-address.port=9078

volumes:
  fukuii-full-data:
  fukuii-archive-data:
  fukuii-boot-data:
```

**Start all services:**
```bash
docker-compose up -d
```

## Migration Between Modes

Switching between operating modes requires careful planning and may involve re-syncing.

### Full Node → Archive Node

**Requirements:**
- Must re-sync from genesis with archive mode
- Cannot convert pruned database to archive

**Steps:**

1. **Stop Current Node:**
```bash
# Docker
docker stop -t 180 fukuii

# Direct
pkill -f fukuii
```

2. **Backup Data (Optional):**
```bash
cp -r ~/.fukuii/etc ~/.fukuii/etc.backup
```

3. **Clear Database:**
```bash
rm -rf ~/.fukuii/etc/rocksdb/
```

4. **Update Configuration:**
```bash
# Create archive-node.conf with archive settings
cat > archive-node.conf << 'EOF'
include "base.conf"

fukuii {
  sync.do-snap-sync = false
  pruning.mode = "archive"
}
EOF
```

5. **Restart with Archive Mode:**
```bash
./bin/fukuii -Dconfig.file=archive-node.conf etc
```

6. **Monitor Sync Progress:**
```bash
tail -f ~/.fukuii/etc/logs/fukuii.log
```

**Expected Downtime:** 7-14 days (full sync)

### Archive Node → Full Node

**Requirements:**
- Can keep existing data if desired
- Option B re-syncs with SNAP sync

**Steps:**

1. **Stop Archive Node:**
```bash
docker stop -t 180 fukuii-archive
```

2. **Option A: Keep Archive Data (Safe)**
```bash
# Just change configuration
# Archive data includes full node data
# Simply run with new config
./bin/fukuii \
  -Dfukuii.pruning.mode=basic \
  etc
```

3. **Option B: Fresh Sync (Faster, Less Disk)**
```bash
# Remove database
rm -rf ~/.fukuii/etc/rocksdb/

# Start with full node config
./bin/fukuii etc  # Uses defaults (SNAP sync + basic pruning)
```

**Expected Downtime:** 
- Option A: Immediate (just restart)
- Option B: hours to days (SNAP sync)

### Full Node → Mining Node

**Requirements:**
- Keep existing synchronized data
- Add mining configuration

**Steps:**

1. **Verify Sync Status:**
```bash
curl -X POST --data '{"jsonrpc":"2.0","method":"eth_syncing","params":[],"id":1}' \
  http://localhost:8546
```

2. **Stop Node:**
```bash
docker stop -t 180 fukuii
```

3. **Update Configuration:**
```bash
# Add to configuration file
fukuii.mining.mining-enabled = true
fukuii.mining.coinbase = "0xYOUR_ADDRESS"
```

4. **Restart with Mining:**
```bash
./bin/fukuii \
  -Dfukuii.mining.mining-enabled=true \
  -Dfukuii.mining.coinbase=0xYOUR_ADDRESS \
  etc
```

**Expected Downtime:** Seconds to minutes (just restart)

### Mode Migration Summary

| Migration | Data Preservation | Sync Required | Downtime |
|-----------|------------------|---------------|----------|
| Full → Archive | ❌ Must re-sync | ✅ Full sync from genesis | 7-14 days |
| Archive → Full | ✅ Can keep data | ❌ No re-sync needed | Minutes |
| Full → Mining | ✅ Keep data | ❌ No re-sync needed | Minutes |
| Mining → Full | ✅ Keep data | ❌ No re-sync needed | Minutes |
| Any → Boot | ❌ Remove blockchain data | ❌ No blockchain sync | Minutes |
| Boot → Any | ❌ No blockchain data | ✅ Full sync required | Varies |

## Several Chains on One Host

One fukuii process serves one chain (spec 023). To run ETC and Mordor, or Mordor and Sepolia, on one host, start one
process per chain, each with its own datadir, P2P and discovery port, JSON-RPC port, metrics port and, for an Engine
API chain, its own `network.engine-api.port` and JWT secret:

```bash
./bin/fukuii etc                                        # ~/.fukuii/etc, P2P 30303, RPC 8545, metrics 9095
./bin/fukuii -Dconfig.file=/etc/fukuii/mordor-host.conf # second process: moved datadir and ports
```

where `mordor-host.conf` is:

```hocon
include classpath("conf/mordor.conf")
fukuii {
  datadir = ${user.home}"/.fukuii/mordor"
  network.server-address.port = 30304
  network.discovery.port = 30304
  network.rpc.http.port = 8547
  metrics.port = 9096
}
```

In Docker, that is one service per chain; `ops/barad-dur/multi-etc-mordor/docker-compose.yml` is a worked example.

The in-process multi-instance runtime (`fukuii runtime`, `conf/multi-instance.conf`) was removed in 0.14.x. `fukuii
runtime` exits 2 with a pointer here, and a configuration that holds a `fukuii-runtime.instances` block is refused at
start. To migrate, move each `instances.<chain> { fukuii { ... } }` block into its own file under `fukuii { ... }` and
start one process with it (`-Dconfig.file=<file>`). Each instance already had its own datadir, so the data carries over with no resync; give
each process its own heap (`-Xmx`) where one JVM's covered both.

## Roles

A fukuii process runs one chain in one **role** (spec 023): `ingest` syncs, imports, serves RPC and (on ETC) mines; it
is the single-node profile and every launch without `--role` is one.

| | `ingest` | `replica`, `archive` | `sim` |
| --- | --- | --- | --- |
| P2P (30303), discovery, port forwarding | yes | no | no |
| Engine API (8551) | if enabled | never | never |
| Sync | yes | no: the follower apply loop is spec 026's | no |
| Mining, stratum | if enabled | never (a config error) | never |
| JSON-RPC HTTP, WS, IPC | yes | yes | yes |

A role serves only the JSON-RPC methods it can answer truthfully; any other answers `-32020` ("method m is not served
by role r", with `data: {role, method}`), before the namespace check: peers and P2P control, the transaction pool,
transaction submission, mining and the stratum pool, `engine_*` and `testing_*` are `ingest`'s; traces are `archive`'s
(and `sim`'s); a follower serves blocks, receipts, logs and state. The full table is spec 023's
`contracts/role-matrix.md`.

Transactions enter the chain through `ingest` only. A `replica`, `archive` or `sim` process forwards each
`eth_sendRawTransaction` to the URL in `fukuii.tx-forward.endpoint`, the chain's ingest JSON-RPC listener, and returns
the ingest's answer unchanged, its errors included (`-32021` while the ingest is fenced). It never sends a transaction to
a peer. Each process forwards at most `tx-forward.max-per-second` a second (default 50); a request over the cap answers
`-32022` ("transaction forwarding rate cap exceeded", `data: {maxPerSecond}`) and is not sent. With no endpoint the
method answers `-32020`. When the ingest does not answer within `tx-forward.timeout` (default 5 s), cannot be reached or
answers something that is not JSON-RPC, the caller gets `-32603` "transaction forwarding to the ingest failed: <reason>"
and the transaction may or may not be in the ingest's pool: resend it. Point the endpoint at the
ingest itself: each forwarded request carries `X-Fukuii-Forwarded: 1`, and a non-ingest process that receives one answers
`-32020` instead of forwarding it again, with one WARN line that names the misconfiguration. `eth_sendTransaction` and
`personal_sendTransaction` are not forwarded: they sign with a key the ingest holds, so send them to the ingest. An
`https` endpoint uses the TLS profile `tx-forward.tls-profile` (default `system`). The counter
`app_txforward_requests_total{outcome=answered|capped|failed}` counts what the forwarder did, and on the ingest
`app_txpool_admission_duration_seconds{outcome=admitted|refused}` times each local admission.

```hocon
fukuii.tx-forward {
  endpoint = "http://mordor-ingest:8545"
  max-per-second = 50
  timeout = "5.seconds"
}
```

In this release only `ingest` starts: `replica` and `archive` are refused at start until they follow the chain (spec
026), and `sim` until spec 018 Track R lands. The table is what each role binds once it does.

```bash
./bin/fukuii mordor                          # ingest
./bin/fukuii --chain mordor --role ingest    # the same launch
```

A datadir records the role it was made for; a process of another role refuses it (`[DatadirOwnedByOtherRole]`), so a
follower's store is never opened by an ingest and the reverse.

## Troubleshooting

### General Issues

#### Node Not Syncing

**Symptoms:**
- Sync progress stuck
- No new blocks received
- `eth_syncing` shows same block for extended period

**Solutions:**

1. **Check peer connectivity:**
```bash
# View peer count via RPC
curl -X POST --data '{"jsonrpc":"2.0","method":"net_peerCount","params":[],"id":1}' \
  http://localhost:8546
```

Expected: `"result": "0x14"` (20 peers or more)

2. **Verify network ports:**
```bash
# Check if ports are open
netstat -tulpn | grep -E "30303|30303"
```

3. **Check logs for errors:**
```bash
tail -f ~/.fukuii/etc/logs/fukuii.log | grep -i "error\|exception"
```

4. **Restart with known peers:**
```bash
./bin/fukuii -Dfukuii.network.discovery.reuse-known-nodes=true etc
```

#### Out of Disk Space

**Symptoms:**
- Node crashes or stops syncing
- Database errors in logs
- `df -h` shows 100% disk usage

**Solutions:**

1. **Check disk space:**
```bash
df -h ~/.fukuii/
du -sh ~/.fukuii/etc/*
```

2. **Clear logs:**
```bash
rm ~/.fukuii/etc/logs/fukuii.*.log.zip
```

3. **For full node, verify pruning is enabled:**
```bash
# Should see: mode = "basic" in config
grep -r "pruning" ~/.fukuii/etc/
```

4. **Consider upgrading to larger disk or switching mode**

### Mode-Specific Issues

#### Archive Node: Slow Sync

**Problem:** Archive node taking very long to sync

**Solutions:**

1. **Fetch bodies from more peers at once:**
```bash
./bin/fukuii \
  -Dfukuii.sync.bodies-fetch-concurrency=8 \
  etc
```

2. **More peers:**
```bash
./bin/fukuii \
  -Dfukuii.network.peer.max-outgoing-peers=150 \
  etc
```

3. **Optimize JVM:**
```bash
./bin/fukuii \
  -J-Xms16g \
  -J-Xmx32g \
  -J-XX:+UseG1GC \
  -J-XX:MaxGCPauseMillis=200 \
  etc
```

4. **Use faster storage (NVMe SSD)**

#### Boot Node: No Incoming Connections

**Problem:** Boot node not receiving incoming peer connections

**Solutions:**

1. **Verify port forwarding:**
```bash
# Test from external host
nc -zvu YOUR_PUBLIC_IP 30303
```

2. **Check firewall:**
```bash
# Allow UDP 30303
sudo ufw allow 30303/udp
```

3. **Set public hostname:**
```bash
./bin/fukuii \
  -Dfukuii.network.discovery.host=your.public.ip \
  etc
```

4. **Verify node is discoverable:**
```bash
# Check logs for "Bound" message
grep "Bound" ~/.fukuii/etc/logs/fukuii.log
```

#### Mining Node: Not Mining Blocks

**Problem:** Mining enabled but no blocks produced

**Solutions:**

1. **Verify mining is enabled:**
```bash
curl -X POST --data '{"jsonrpc":"2.0","method":"eth_mining","params":[],"id":1}' \
  http://localhost:8546
```

Expected: `"result": true`

2. **Check node is synced:**
```bash
curl -X POST --data '{"jsonrpc":"2.0","method":"eth_syncing","params":[],"id":1}' \
  http://localhost:8546
```

Expected: `"result": false` (synced)

3. **Verify coinbase set:**
```bash
curl -X POST --data '{"jsonrpc":"2.0","method":"eth_coinbase","params":[],"id":1}' \
  http://localhost:8546
```

4. **Check hashrate:**
```bash
curl -X POST --data '{"jsonrpc":"2.0","method":"eth_hashrate","params":[],"id":1}' \
  http://localhost:8546
```

5. **Note: CPU mining is not profitable**
   - Consider connecting external GPU/ASIC miners
   - Or join a mining pool

#### SNAP Sync: Dormant Mode

**Problem:** The log shows `Entering dormant mode (attempt N): ...` and sync does not progress.
Common reasons are `no snap-capable peers after the capability grace period` and
`no peers found after N bootstrap retries`.

SNAP keeps what it has downloaded and retries on a fresh pivot after a back-off (3 minutes,
doubling to a 20-minute cap). It does not fall back to another sync mode.

**Solutions:**

1. **Check that peers offer snap/1:**
```bash
# The `Network [60s]` line at INFO shows the snap count: active=N (M snap). The per-peer
# PEER_HANDSHAKE_SUCCESS line is DEBUG (B-415); with the network logger at DEBUG:
grep "PEER_HANDSHAKE_SUCCESS" ~/.fukuii/etc/logs/fukuii.log | grep -c "supportsSnap=true"
```

2. **Pin a snap-serving peer** (in your configuration file):
```hocon
fukuii.sync.snap-sync.snap-server-peers = ["enode://PUBKEY@HOST:30303"]
```

3. **Ensure sufficient peers:**
```bash
curl -X POST --data '{"jsonrpc":"2.0","method":"net_peerCount","params":[],"id":1}' \
  http://localhost:8546
```

4. **No snap-serving peers on this network:** sync from genesis instead.
```bash
./bin/fukuii -Dfukuii.sync.do-snap-sync=false etc
```

### Performance Issues

#### High CPU Usage

**Problem:** Fukuii consuming too much CPU

**Causes & Solutions:**

1. **During sync (expected):**
   - Transaction execution is CPU-intensive
   - Will decrease after sync completes

2. **Mining enabled:**
```bash
# Reduce mining threads or disable
-Dfukuii.mining.num-threads=2
-Dfukuii.mining.mining-enabled=false
```

3. **Too many peers:**
```bash
# Reduce peer limits
-Dfukuii.network.peer.max-outgoing-peers=30
```

#### High Memory Usage

**Problem:** Fukuii using too much RAM

**Solutions:**

1. **Reduce JVM heap:**
```bash
./bin/fukuii -J-Xms4g -J-Xmx8g etc
```

2. **Reduce the trie node cache** (512 MiB by default, at most 12.5% of the heap):
```bash
-Dfukuii.state-read-caches.path-node-cache-bytes=134217728
```

3. **Monitor with:**
```bash
# Check JVM memory
jps | grep Fukuii
jstat -gc <PID> 1000
```

#### Slow RPC Responses

**Problem:** RPC queries taking too long

**Solutions:**

1. **Enable rate limiting (if overloaded):**
```bash
-Dfukuii.network.rpc.http.rate-limit.enabled=true
```

2. **Increase database cache:**
```bash
-Dfukuii.db.rocksdb.block-cache-size=536870912  # 512 MB
```

3. **For historical queries, use archive node**

4. **Consider dedicated RPC infrastructure**

## Related Documentation

- **[Node Configuration](node-configuration.md)** - Detailed configuration reference
- **[First Start](first-start.md)** - Initial node setup guide
- **[Peering](peering.md)** - Network connectivity and peer management
- **[Disk Management](disk-management.md)** - Storage optimization and monitoring
- **[Security](security.md)** - Security best practices for node operation
- **[Metrics & Monitoring](../operations/metrics-and-monitoring.md)** - Observability and monitoring

## Additional Resources

- [Ethereum Classic Documentation](https://ethereumclassic.org/)
- [Fukuii GitHub Repository](https://github.com/chippr-robotics/fukuii)
- [Docker Documentation](../deployment/docker.md)
- [Architecture Overview](../architecture/architecture-overview.md)

---

**Document Version**: 1.1  
**Last Updated**: 2026-09-26  
**Maintainer**: Chippr Robotics LLC
