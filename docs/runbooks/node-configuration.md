# Node Configuration Runbook

**Audience**: Operators and developers configuring Fukuii nodes  
**Estimated Time**: 20-30 minutes  
**Prerequisites**: Basic understanding of HOCON configuration format

!!! tip "Node Configurator"
    The **[Node Configurator](../tools/configurator.md)** lists every setting in `conf/base` with its default and
    documentation, starts from examples (Mordor quick start, ETC full, archive, miner, Sepolia with a consensus
    client, ETH mainnet, RPC behind a proxy, low-resource host, consortium), checks the result against the node's own
    start-up rules, and exports a ready-to-run `.conf` with its start command.

## Overview

This runbook documents Fukuii's configuration system: where the defaults live, how a node's configuration is
assembled, the chain files, the settings operators change most, the launcher's command line, and environment variables.

Every key and default below is the shipped value from `src/main/resources/conf/base/*.conf`. For the complete list,
with the comment that documents each setting, use the [Node Configurator](../tools/configurator.md) (its "All settings"
view is generated from those files) or read the files themselves.

## Table of Contents

1. [Configuration System Overview](#configuration-system-overview)
2. [Configuration File Hierarchy](#configuration-file-hierarchy)
3. [Chain Configuration Files](#chain-configuration-files)
4. [Node Configuration Files](#node-configuration-files)
5. [Command Line Options](#command-line-options)
6. [Environment Variables](#environment-variables)
7. [Common Configuration Examples](#common-configuration-examples)
8. [Configuration Reference](#configuration-reference)
9. [Developer Tools](#developer-tools)

## Configuration System Overview

Fukuii uses the Typesafe Config (HOCON) format. The configuration system provides:

- **Layered configuration**: shipped defaults, a network preset, and your own file on top
- **Environment variables**: a few defaults read an environment variable when it is set (see
  [Environment Variables](#environment-variables))
- **JVM system properties**: any key can be set with `-Dfukuii.<key>=<value>`, which wins over every file
- **Validation at start-up**: a malformed value, an unknown RPC namespace or an unsafe listener stops the node with
  an error that names the key

### Configuration File Locations

**In the source tree and the JAR** (`src/main/resources/`, on the classpath at runtime):
```
application.conf           # Default entry point: includes conf/base/fukuii.conf, pekko.conf, logging.conf
logback.xml                # Logging configuration
conf/
├── app.conf               # The launcher's entry point (same includes as application.conf)
├── etc.conf               # Network presets: include application.conf, then set the network
├── mordor.conf            #   and that network's own overrides
├── gorgoroth.conf
├── eth.conf
├── sepolia.conf
├── hoodi.conf
├── plataberget.conf
├── ephemery.conf
├── bootnode.conf, hive.conf, testmode.conf, faucet.conf, ...   # special-purpose presets
├── enterprise-template.conf   # A commented starting point for private networks
└── base/
    ├── fukuii.conf        # Node defaults; includes the files below inside fukuii { }
    ├── network.conf       # P2P, discovery, peers, JSON-RPC, Engine API
    ├── sync.conf          # SNAP and regular sync
    ├── db.conf            # RocksDB
    ├── mining.conf, pow.conf, txpool.conf, pruning.conf, history.conf, state.conf, vm.conf,
    ├── metrics.conf, tls.conf, tui.conf, keystore.conf, filter.conf, async.conf, ...
    ├── blockchains.conf   # Selects the chain; includes chains/<chain>-chain.conf
    ├── logging.conf       # Log level, directory, JSON output
    ├── pekko.conf         # Actor system
    └── chains/
        ├── etc-chain.conf, mordor-chain.conf, gorgoroth-chain.conf, test-chain.conf
        ├── eth-chain.conf, sepolia-chain.conf, hoodi-chain.conf, plataberget-chain.conf, hive-chain.conf
        └── *-genesis.json # Genesis files of the chains that are not built in
```

**In a release distribution**:
```
<distribution>/
├── bin/fukuii             # Launcher; passes -Dconfig.file=conf/app.conf and -Dlogback.configurationFile
└── conf/                  # A copy of src/main/resources/conf (app.conf, presets, base/, base/chains/)
    ├── application.ini    # Default JVM options of the launcher (heap, GC)
    └── logback.xml
```

Do not edit `conf/base/*`; override in your own file or with `-D`.

## Configuration File Hierarchy

Later sources override earlier ones:

1. **`conf/base/*.conf`** — every default, pulled in by `application.conf` / `conf/app.conf`
2. **Network preset** (`conf/<network>.conf`) — includes `application.conf`, sets `fukuii.blockchains.network` and
   the network's own overrides (the ETH-family presets turn the Engine API on, for example)
3. **Your file** — the file named by `-Dconfig.file`, when it includes a preset and sets keys after it
4. **JVM system properties** — `-Dfukuii.<key>=<value>`, highest priority

Environment variables are not a separate layer: a default reads one only where the shipped file says so
(`datadir = ${?FUKUII_DATADIR}`, for example), and a value your file sets wins over it.

### Example Configuration Chain

When starting with `./bin/fukuii etc`:

```
conf/etc.conf                       the launcher selects it for the `etc` argument
  └─ include application.conf
       └─ conf/base/fukuii.conf     defaults
            └─ blockchains.conf     includes chains/etc-chain.conf (fork blocks, bootnodes, ...)
  └─ fukuii.blockchains.network = "etc"
  ↓
-D system properties                override anything above
```

When starting with `./bin/fukuii -Dconfig.file=/path/my.conf` (no network argument):

```
/path/my.conf
  └─ include classpath("conf/etc.conf")   the preset, as above
  └─ fukuii { ... }                        your settings
  ↓
-D system properties
```

## Chain Configuration Files

Chain configuration files define the consensus parameters of a chain: network and chain id, fork activation blocks
(or timestamps on ETH-family chains), monetary policy, genesis and bootstrap nodes. They are in
`conf/base/chains/` and are loaded under `fukuii.blockchains.<chain>`. They are consensus data: a wrong value forks
your node off the network. For a private chain, write your own file and point `fukuii.blockchains.custom-chains-dir`
at its directory (see [Custom Networks](custom-networks.md)) instead of editing a shipped one.

### Available Chain Configurations

| Chain File | Network | Network ID | Chain ID |
|------------|---------|------------|----------|
| `etc-chain.conf` | Ethereum Classic | 1 | 0x3d (61) |
| `mordor-chain.conf` | Mordor (ETC testnet) | 7 | 0x3f (63) |
| `gorgoroth-chain.conf` | Gorgoroth (private ETC test network) | 7 | 0x3f (63) |
| `eth-chain.conf` | Ethereum | 1 | 0x01 (1) |
| `sepolia-chain.conf` | Sepolia (ETH testnet) | 11155111 | 0xaa36a7 (11155111) |
| `hoodi-chain.conf` | Hoodi (ETH testnet) | 560048 | 0x88bb0 (560048) |
| `plataberget-chain.conf` | Platåberget (Glamsterdam testnet) | 7091047534 | 0x1a6a8cc6e (7091047534) |
| `test-chain.conf` | Test mode | 1 | 0x3d (61) |

Ephemery's chain is resolved at start-up from its current iteration ([Ephemery](ephemery.md)).

### Chain Configuration Parameters

The examples are from `etc-chain.conf`.

#### Network Identity
```hocon
{
  # Network identifier for peer discovery and handshaking
  network-id = 1

  # Chain ID used for transaction signing (EIP-155)
  chain-id = "0x3d"
}
```

ETH-family chain files also set `network-type = "eth"`. The wire protocols a node offers are not chain parameters:
they are `fukuii.network.protocols` in `network.conf` (`eth68`, `eth69` and `snap1` on by default; `eth70`, `eth71`,
`eth72` and `snap2` opt-in; the ETH-family presets turn on `eth70` and `eth71`).

#### Hard Fork Block Numbers

ETC chain files activate forks by block number:

```hocon
{
  frontier-block-number = "0"
  homestead-block-number = "1150000"
  eip150-block-number = "2500000"   # gas cost changes
  eip155-block-number = "3000000"   # replay protection
  atlantis-block-number = "8772000" # ETC's Byzantium
  agharta-block-number = "9573000"  # Constantinople + Petersburg
  phoenix-block-number = "10500839" # Istanbul
  ecip1099-block-number = "11700000" # Thanos: Ethash epoch length doubled
  magneto-block-number = "13189133" # Berlin
  mystique-block-number = "14525000" # London without EIP-1559 (EIP-3529)
  spiral-block-number = "19250000"  # Shanghai subset (EIP-3855, EIP-3651, EIP-3860)

  # The forks after Spiral (B-760: wasp, stinger; each <name>-block-number or <name>-timestamp;
  # stinger-* is refused at load until it matches the ECIPs PR #592 Stinger draft, B-925)
  # are unscheduled, as on ETC mainnet and Mordor. olympia-block-number (the retired Olympia bundle) set to
  # "1000000000000000000" is accepted with a warning; any other value is refused at startup.
}
```

Ethereum's forks (`byzantium-block-number`, …) are set to `"1000000000000000000"` (never) in the ETC files. The
ETH-family files activate post-merge forks by timestamp (`shanghai-timestamp`, `cancun-timestamp`, …).

#### Consensus and Mining Parameters

```hocon
{
  # Monetary policy (ECIP-1017)
  monetary-policy {
    first-era-block-reward = "5000000000000000000"   # 5 ETC
    era-duration = 5000000                           # blocks per era
    reward-reduction-rate = 0.2                      # 20% less each era
  }

  # Difficulty bomb (ECIP-1010, then removed by ECIP-1041)
  difficulty-bomb-pause-block-number = "3000000"
  difficulty-bomb-continue-block-number = "5000000"
  difficulty-bomb-removal-block-number = "5900000"
}
```

#### Bootstrap Nodes

Chain files list the bootstrap nodes discovery starts from:

```hocon
{
  bootstrap-nodes = [
    "enode://<128 hex characters of node id>@<ip>:<port>",
    "enr:<signed record>",                                  # used by discv5 only
    # ...
  ]
}
```

`fukuii.network.discovery.use-bootstrap-nodes = false` turns them off (the `enterprise` launcher modifier does so
unless your file sets the key).

## Node Configuration Files

Node configuration controls how the client runs: storage, networking, RPC, mining and sync. The blocks below show
the shipped defaults; set only what you change.

### Key Configuration Sections

#### Data Directory

```hocon
fukuii {
  # Base directory for all node data; FUKUII_DATADIR overrides it when set (the Docker images set /app/data)
  datadir = ${user.home}"/.fukuii/"${fukuii.blockchains.network}

  # Temporary files (SNAP sync, RocksDB JNI extraction); the JVM's java.io.tmpdir is pointed here too
  tmpdir = ${fukuii.datadir}"/tmp"

  # Node private key
  node-key-file = ${fukuii.datadir}"/node.key"

  # Keystore for account keys
  keyStore {
    keystore-dir = ${fukuii.datadir}"/keystore"
    minimal-passphrase-length = 7
    allow-no-passphrase = true
  }
}
```

For ETC mainnet, the default data directory is `~/.fukuii/etc/`.

#### Network Configuration

**P2P Networking**:
```hocon
fukuii {
  network {
    server-address {
      # Listening interface; "::" is dual-stack (IPv4 + IPv6)
      interface = "::"

      # P2P port (TCP)
      port = 30303

      # Address advertised in the enode; null = detected at start-up
      advertised-address = null
    }

    # Ask the router to forward the port over UPnP
    automatic-port-forwarding = true

    discovery {
      discovery-enabled = true
      interface = "::"

      # Discovery port (UDP)
      port = 30303

      # Look for nodes over discv4, over discv5, or over both. With both false there is no discovery and no UDP port
      discv4-enabled = true
      discv5-enabled = true

      discv5 {
        # How long to wait for the next packet of an answer
        request-timeout = 700.milliseconds

        # The shortest pause between two lookups while the node wants peers; longer than 0
        lookup-interval = 1.second
      }

      # Use the bootstrap nodes and the nodes remembered from earlier runs as peer candidates
      reuse-known-nodes = true

      scan-interval = 2.minutes
    }
  }
}
```

With `discv5-enabled = false` the node still answers others over discv5, but does not look for nodes with it, and
bootstrap nodes written as `enr:` are not used. With `discv4-enabled = false` it does not answer over discv4 either. See
[Discovery Protocols](peering.md#discovery-protocols).

**Static Nodes Configuration**:

In addition to bootstrap nodes configured in chain configuration files, Fukuii supports loading static nodes from a `static-nodes.json` file in the data directory. This allows for dynamic peer configuration without modifying configuration files.

The `static-nodes.json` file should be placed in the data directory (e.g., `~/.fukuii/etc/static-nodes.json`) and contain a JSON array of enode URLs:

```json
[
  "enode://6eecbdcc74c0b672ce505b9c639c3ef2e8ee8cddd8447ca7ab82c65041932db64a9cd4d7e723ba180b0c3d88d1f0b2913fda48972cdd6742fea59f900af084af@192.168.1.1:30303",
  "enode://a335a7e86eab05929266de232bec201a49fdcfc1115e8f8b861656e8afb3a6e5d3ffd172d153ae6c080401a56e3d620db2ac0695038a19e9b0c5220212651493@192.168.1.2:30303"
]
```

**How it works**:
- **Default/Public mode**: Static nodes are merged with bootstrap nodes from config - both are used
- **Enterprise mode** (`fukuii enterprise <network>`): Only static nodes are used, bootstrap nodes are ignored
- This allows complete control over peer connections in private networks while preventing accidental connections to public infrastructure

**Modifier behavior**:
```bash
# Public mode - uses both bootstrap nodes and static-nodes.json
fukuii public etc

# Enterprise mode - uses ONLY static-nodes.json (ignores bootstrap nodes)
fukuii enterprise gorgoroth
```

**Use cases**:
- Private/permissioned networks where peer lists change frequently
- Test networks where nodes are dynamically created
- Automated deployments where peer configuration is managed externally
- Enterprise environments with scripted node management requiring strict peer control

**Notes**:
- The file is optional - if it doesn't exist, only bootstrap nodes from config are used (unless in enterprise mode)
- Invalid enode URLs are logged and skipped
- Changes to the file require a node restart to take effect
- For the Gorgoroth test network, this is the recommended way to configure peers


**Peer Management**:
```hocon
fukuii {
  network {
    peer {
      min-outgoing-peers = 20
      max-outgoing-peers = 50
      # Keep at least min-outgoing-peers, so total(max-in) >= total(min-out) across the network
      max-incoming-peers = 30

      connect-retry-delay = 15 seconds
      connect-max-retries = 2

      wait-for-hello-timeout = 5 seconds
      wait-for-status-timeout = 30 seconds

      # IP literals refused from the start (admin_blockIP adds to the list at runtime)
      blocked-ips = []

      # Consortium membership: only listed node ids may connect (see the Peering runbook)
      node-allowlist.enabled = false
    }
  }
}
```

#### RPC Configuration

**HTTP JSON-RPC**:
```hocon
fukuii {
  network {
    rpc {
      http {
        enabled = true

        # Loopback by default. A non-loopback interface needs tls.enabled = true or allow-insecure-bind = true,
        # or the node refuses to start (spec 030). FUKUII_RPC_INTERFACE overrides the default when set.
        interface = "localhost"
        allow-insecure-bind = false

        port = 8546

        # TLS on this port: a profile under fukuii.tls.profiles (see TLS Operations)
        tls {
          enabled = false
          profile = null
          client-auth = "none"
        }

        cors-allowed-origins = []

        # Host names the listener is reached by. Empty serves any name and logs the others; see the security runbook
        allowed-hosts = []

        rate-limit {
          enabled = false
          min-request-interval = 10.seconds
        }
      }

      ws {
        enabled = false
        interface = "localhost"
        port = 8552
      }

      # GraphQL at POST /graphql on the HTTP port
      graphql.enabled = true

      # Namespaces: not set in the shipped config; see "RPC namespaces" below
      # apis = "eth,net,web3,fukuii"
    }
  }
}
```

**RPC namespaces** (`fukuii.network.rpc.http.apis`, `ws.apis`, `ipc.apis`, and the shared `apis`):

Each transport serves the namespaces in its own key if you set one, else those in `fukuii.network.rpc.apis` if you set
it, else its default. The value is a comma-separated string (`"eth,net,web3"`) or a list; names are not case
sensitive; an unknown name stops the node at startup. The `rpc` namespace (`rpc_modules`) is always on.

| Transport | Default |
|-----------|---------|
| HTTP, WebSocket | `eth`, `net`, `web3`, `fukuii` |
| IPC | `eth`, `net`, `web3`, `fukuii`, `personal`, `debug`, `admin`, `miner`, `txpool`, `trace` |

These are go-ethereum's defaults: the network-facing transports serve the standard chain namespaces (`eth`, `net`,
`web3`) and fukuii's own `fukuii_getAccountTransactions`, and the IPC socket, which file permissions protect (the node
sets it to owner read/write only when it binds it), serves every production namespace. `qa` (`qa_mineBlocks`, a
dev-network tool), `test` and `testing` (test-mode tools) and `mcp` are not in the IPC default either.

`eth` includes submitting transactions (`eth_sendRawTransaction`). `net` keeps only `net_version`, `net_listening` and
`net_peerCount`, as in go-ethereum. The non-standard peer-management methods that carry a `net_` name (`net_nodeInfo`,
`net_listPeers`, `net_connectToPeer`, `net_disconnectPeer`, `net_listBlacklistedPeers`, `net_addToBlacklist`,
`net_removeFromBlacklist`) are served with `admin`, under the same names. On WebSocket, `eth_subscribe` and
`eth_unsubscribe` need `eth`. The GraphQL endpoint (`/graphql` on the HTTP port) is not governed by these keys;
`fukuii.network.rpc.graphql.enabled` controls it.

Mining control is its own namespace, as in go-ethereum: `miner` holds `miner_start`, `miner_stop`, `miner_getStatus`
and `miner_setEtherbase` (and `eth_setEtherbase`, a deprecated alias of the last one). `eth_mining`, `eth_hashrate`,
`eth_coinbase`, `eth_getWork`, `eth_submitWork` and `eth_submitHashrate` stay in `eth`, so mining pools and stratum
proxies work with the defaults. To start and stop mining over HTTP, add `miner` to `http.apis`.

Opt in per transport, and only on the transport that needs it:

```hocon
fukuii.network.rpc {
  http.apis = "eth,net,web3,fukuii,txpool"          # add a namespace
  ws.apis   = "eth,net,web3,fukuii"                 # WebSocket keeps the default
  ipc.apis  = "eth,net,web3,fukuii,personal,debug,admin,miner"   # narrow IPC
}
```

To get the previous behaviour on every transport (not recommended on a network-facing endpoint):

```hocon
fukuii.network.rpc.apis = "eth,web3,net,personal,fukuii,debug,qa,admin,miner"
```

or, from the command line, `-Dfukuii.network.rpc.apis=eth,web3,net,personal,fukuii,debug,qa,admin,miner` (`miner` and
`admin` now carry what `eth` and `net` used to: mining control and the non-standard `net_` peer methods). Enabling `personal`,
`debug`, `admin`, `qa` or `miner` on an HTTP or WebSocket endpoint that is not bound to loopback logs a warning at
startup. A key in a block the node does not read (for example a `websocket` block: the block is `ws`) is not an error
but is not used either: the keys are exactly `network.rpc.apis`, `network.rpc.http.apis`, `network.rpc.ws.apis` and
`network.rpc.ipc.apis`.

**IPC JSON-RPC**:
```hocon
fukuii {
  network {
    rpc {
      ipc {
        enabled = false

        # IPC socket file location (owner read/write only)
        socket-file = ${fukuii.datadir}"/fukuii.ipc"
      }
    }
  }
}
```

#### Engine API (Ethereum networks, Ephemery, Platåberget)

The chains that need a consensus client to sync (`eth`, `sepolia`, `hoodi`, `ephemery`, `plataberget`) have the Engine API on by default, on `localhost:8551` (`fukuii.network.engine-api.enabled = true`
in their confs). The ETC chains (`etc`, `mordor`, `gorgoroth`) leave it off.

The JWT secret is `<datadir>/jwt.hex` unless `fukuii.network.engine-api.jwt-secret-path` is set. Fukuii loads the file
if it exists, and creates it at the first start if not (32 random bytes as 64 hex characters, mode 0600). It refuses to
start on a file that is not exactly 64 hex characters (optionally `0x`-prefixed) or is readable by its group or by
others, and logs the path, never the secret. The consensus client takes `--execution-jwt <datadir>/jwt.hex`, or the
configured path. Use an absolute path when the secret must be shared or must not move with the datadir.

- **A refused secret or a port that cannot bind stops the node at once**, with one ERROR line and exit code 1, before
  P2P starts. A node with the Engine API on never runs without it, because it would look healthy and never sync.
- **An explicit `jwt-secret-path` is never created.** The file must already exist and hold 64 hex characters; a
  group- or world-readable one only draws a WARN. Only the default `<datadir>/jwt.hex` (and Ephemery's `<root>/jwt.hex`)
  is created by fukuii.
- **The consensus client must run as the same user**, because the default file is mode 0600, or use an explicit path
  that both can read.
- **Several instances on one host** each need their own `network.engine-api.port`, and their own datadir or their own
  `jwt-secret-path`. The default port is 8551.
- **The ETC chains (`etc`, `mordor`, `gorgoroth`) must opt in explicitly**
  (`fukuii.network.engine-api.enabled = true`): they never ran the Engine API by default and still do not.

#### Blob transactions

On ETH-family chains the transaction pool fetches the blobs of every blob transaction it takes. With eth/72 (EIP-8070)
a node can instead fetch only the cells its consensus client keeps, and leave the rest to other nodes:

```hocon
fukuii {
  network.protocols.eth72 = true
  txPool.blob-full-fetch-percent = 15   # default 100: every blob transaction whole
}
```

The value is the share of blob transactions still fetched whole, 15 to 100. The network needs every node to fetch
about 15% whole, so a lower value reads as 15. For the others the node fetches those cells and one more, taken at
random to check that the peer has what it says. It does so only where at least two peers have announced every cell of
the transaction.

**Who should lower it:** a node with little bandwidth whose consensus client neither proposes blocks nor keeps many
columns. Leave it at 100 on a node with validators. The first time the consensus client asks for a payload, the node
fetches everything whole until it is restarted. It then asks for the blobs it lacks, a few transactions a second, and
gets those that a connected peer still has. A consensus client set to prepare a payload for every slot has the same
effect, whether it proposes blocks or not: the log then says "This node builds blocks".

**What changes for the consensus client:** `engine_getBlobsV2` and `V3` do not have the blobs of a transaction held in
part; `V4` answers with the cells that are held.

**What peers learn:** the node tells its eth/72 peers which cells it has of such a transaction, and these are the
columns its consensus client keeps. Its requests for cells show the same. A peer can use them to link the execution
node to its consensus client. At 100 the node tells them only that it has every cell.

**What is not checked:** of a transaction held in part, only the proofs of the fetched cells are verified. Its other
proofs are passed on to peers as they came.

The setting has no effect without eth/72, before Osaka, or with a consensus client that sends no custody columns (they
come with `engine_forkchoiceUpdatedV4`) or keeps 64 or more. ETC and Mordor have no blob transactions.

#### Database Configuration

```hocon
fukuii {
  db {
    data-source = "rocksdb"

    rocksdb {
      path = ${fukuii.datadir}"/rocksdb/"
      create-if-missing = true
      paranoid-checks = true

      # Off-heap block cache, in bytes (512 MiB). Ignored when memory-budget is set.
      block-cache-size = 536870912

      # One number for blocks + memtables, in bytes. Unset by default; set it instead of the two above.
      # memory-budget = 2147483648

      # Compaction threads
      max-threads = 4
    }
  }
}
```

Process memory is roughly `-Xmx` + `MaxDirectMemorySize` (512 MiB in the launcher) + ~0.3 GiB + the RocksDB caches.
`conf/base/db.conf` sizes a 16 GiB ETH-mainnet host at `-Xmx8g` and `memory-budget = 2147483648`.

#### Mining Configuration

ETC (proof of work) only; ETH-family chains produce blocks through the consensus client.

```hocon
fukuii {
  mining {
    # Enable the Ethash miner and eth_getWork for external miners
    mining-enabled = false

    # Reward address (20 bytes hex, with or without 0x). The default is a placeholder: set it.
    coinbase = "0011223344556677889900112233445566778899"

    # Extra data in mined blocks
    header-extra-data = "fukuii"

    # Derived from the chain when unset (spec 024): "pow" on an ethash-pow chain, "engine-api" on an Engine API
    # chain. Set it only for a variant the chain accepts ("restricted-pow" or "mocked" on ethash-pow); any
    # other value stops the node at start with [ProfileConsensusMismatch].
    # protocol = "pow"

    # Gas limit the miner moves toward
    gas-limit-target = 60000000

    # HTTP endpoints posted every new work package (core-geth --miner.notify)
    notify-urls = []
  }

  pow {
    # Ethash DAG location
    ethash-dir = ${user.home}"/.ethash"
  }
}
```

The [Mining Operations](mining-operations.md) runbook covers external miners and the `miner` RPC namespace.

#### Sync and Blockchain

```hocon
fukuii {
  sync {
    # SNAP sync when true; otherwise import every block from genesis
    # (fast sync was removed; do-fast-sync is ignored with a warning). True on every live network;
    # false on ephemery, gorgoroth and hive, whose chains a node may have to build from block 1.
    do-snap-sync = true

    # How often to refresh the list of peers to sync from
    peers-scan-interval = 5.seconds

    # Per-request batch sizes
    block-headers-per-request = 1024
    block-bodies-per-request = 128

    # SNAP pivot: this many blocks behind the network head
    snap-sync.pivot-block-offset = 64
  }

  # State kept: basic (default, the last blocks) or archive (every block from where its history begins).
  pruning.mode = "basic"

  # History expiry: which bodies and receipts to keep ("none" keeps everything). A prune is one-way.
  history.chain = "none"
}
```

A custom genesis is a chain parameter, not a node one: `custom-genesis-file` in the chain file
([Custom Networks](custom-networks.md)). Checkpoint-based rapid sync is configured with `fukuii.sync.checkpoint-sync-*`
([Checkpoint Service](checkpoint-service.md)).

#### Test Mode

```hocon
fukuii {
  # Enable test mode (enables test validators and test_ RPC endpoints)
  testmode = false
}
```

## Command Line Options

Fukuii provides several command line options for launching the node with different configurations.

### Main Node Launcher

**Syntax**:
```bash
./bin/fukuii [public|enterprise] [network] [options]
```

**Networks** (positional argument; each selects `conf/<network>.conf`):

| Network | Description |
|---------|-------------|
| `etc` | Ethereum Classic mainnet (the default with no argument) |
| `mordor` | Mordor, the ETC testnet |
| `gorgoroth` | Gorgoroth, the private ETC test network |
| `eth` | Ethereum mainnet (needs a consensus client) |
| `sepolia` | Sepolia, ETH testnet (needs a consensus client) |
| `hoodi` | Hoodi, ETH testnet (needs a consensus client) |
| `plataberget` | Platåberget, the public Glamsterdam testnet (needs a consensus client) |
| `ephemery` | Ephemery, ETH testnet that resets every 28 days ([Ephemery](ephemery.md)) |
| `bootnode` | A discovery-only bootnode |

**Modifiers**: `public` turns discovery and the bootstrap nodes on; `enterprise` turns public discovery and UPnP off
and uses only `static-nodes.json` unless your config sets `use-bootstrap-nodes` (see
[Enterprise Deployment](enterprise-deployment.md)).

**Options**: `--tui` starts the terminal dashboard; `--help` lists commands; `--version` (or `-V`) prints
the version and exits, without a datadir or a configuration.

**Chain and role** (spec 023): one process serves one chain in one role. `--chain <network>` (or `--chain=<network>`)
is the positional network as a flag: `./bin/fukuii mordor` and `./bin/fukuii --chain mordor` are the same launch, and
giving both with different chains is refused. `--role <role>` sets `fukuii.role`: `ingest` (the default: sync, import
and serve RPC) or, in later releases, `replica`, `archive` (serve a store; no P2P, discovery, Engine API, sync or
mining) and `sim`; this release refuses them at start. A datadir records the role it was first started with (`fleet.role`, beside the chain record), and a
process of another role refuses to open it. A miner or stratum server on a role other than `ingest` is refused at start,
and a configured Engine API is off there. A bad `--chain` or `--role` exits 2 before any configuration is read. The
roles are in [Operating Modes](operating-modes.md#roles).

**Examples**:
```bash
# Start ETC mainnet node
./bin/fukuii etc

# Start Mordor testnet node with the terminal UI
./bin/fukuii mordor --tui

# Start Sepolia (then point a consensus client at localhost:8551)
./bin/fukuii sepolia

# Default (ETC mainnet)
./bin/fukuii
```

### Custom Configuration Files

Point the launcher at your file with the `-Dconfig.file` JVM system property, and give **no network argument**:

```bash
./bin/fukuii -Dconfig.file=/path/to/custom.conf
```

With a network argument (`./bin/fukuii etc -Dconfig.file=…`) the launcher selects that network's own
`conf/<network>.conf` (beside your file, under `conf/` in the working directory, or from the classpath) and your
file is not loaded. Choose the network inside the file instead, by including its preset.

**⚠️ Important: a custom file must include a network preset**

`-Dconfig.file` replaces the launcher's `conf/app.conf`, so the file has to pull the defaults in itself. Include the
preset of the network you run, from the classpath, so the include works wherever the file lives:

```hocon
# The network preset: conf/base defaults plus that network's settings
include classpath("conf/etc.conf")   # or mordor, gorgoroth, eth, sepolia, hoodi, plataberget

# Then only the settings you change
fukuii {
  network.rpc.http {
    interface = "0.0.0.0"
    allow-insecure-bind = true   # plaintext off loopback: only behind a TLS-terminating proxy (spec 030)
    port = 8545
  }
}
```

**Example: Custom Mining Configuration**

Create a file `mining-node.conf`:
```hocon
include classpath("conf/etc.conf")

fukuii {
  mining {
    mining-enabled = true
    coinbase = "0x1234567890123456789012345678901234567890"
  }

  # Mining control over HTTP (miner_start, miner_stop, miner_setEtherbase)
  network.rpc.http.apis = "eth,net,web3,fukuii,miner"
}
```

Then start with:
```bash
./bin/fukuii -J-Xmx4g -Dconfig.file=/path/to/mining-node.conf
```

The [Node Configurator](../tools/configurator.md) writes files in this form.

### Java System Properties

You can override any configuration value with a JVM system property:

**Override Specific Values**:
```bash
# Change RPC port
./bin/fukuii -Dfukuii.network.rpc.http.port=8545 etc

# Change data directory
./bin/fukuii -Dfukuii.datadir=/data/fukuii-etc etc

# Change P2P and discovery ports
./bin/fukuii -Dfukuii.network.server-address.port=30304 -Dfukuii.network.discovery.port=30304 etc

# Raise the log level
./bin/fukuii -Dlogging.logs-level=INFO etc
```

A property overrides the network preset too, so it works with or without a network argument.

**Multiple Overrides**:
```bash
./bin/fukuii \
  -Dfukuii.network.rpc.http.interface=0.0.0.0 \
  -Dfukuii.network.rpc.http.allow-insecure-bind=true \
  -Dfukuii.network.rpc.http.port=8545 \
  -Dfukuii.datadir=/custom/data \
  etc
```

### JVM Options

The launcher's defaults are in `conf/application.ini` (3 GiB heap, G1, a 512 MiB direct-memory cap, heap dump and
exit on out-of-memory). `JAVA_OPTS` wins over them, and a `-J` argument wins over both:

```bash
# Set heap size
./bin/fukuii -J-Xms2g -J-Xmx8g etc

# Enable GC logging
./bin/fukuii -J-Xlog:gc:file=gc.log etc
```

The EVM runs on threads of its own, each with a 16 MiB stack; `-Xss` does not change them. There is no need to set their
stack size. `-Dfukuii.evm.thread-stack-size=<bytes>` does, from 12582912 (12 MiB) to 268435456 (256 MiB). On any other
value the node does not start: it prints the value, the limit and the default, and exits with status 1. So do the
other `fukuii` commands.
The minimum was 8 MiB up to 1.0.1, so raise a value between 8 and 12 MiB, or remove the option.

Temporary files go to `fukuii.tmpdir` (`<datadir>/tmp`): the node points `java.io.tmpdir` there at start-up, so set
`-Dfukuii.tmpdir=/data/tmp` rather than `-Djava.io.tmpdir`.

### CLI Subcommands

Fukuii includes CLI utilities accessible via the `cli` subcommand. For help on any command, use the `--help` flag:

**Show All CLI Commands**:
```bash
./bin/fukuii cli --help
```

**Get Help on a Specific Command**:
```bash
./bin/fukuii cli <command> --help
```

#### Available CLI Commands

**Generate Private Key**:
```bash
./bin/fukuii cli generate-private-key
```
Generates a new random private key for use with Ethereum accounts.

**Secrets: from a file or standard input, not the command line.** A private key or a passphrase typed as an
argument stays in the shell's history, and every user of the machine can read it in the process list while the command
runs. `derive-address` and `encrypt-key` read the key from `--key-file <path>`, and `encrypt-key` reads the passphrase
from `--passphrase-file <path>`; in both, the path `-` means standard input, and the first line of the file is the
secret. An empty first line is refused: leave `--passphrase-file` out for a key with no passphrase. The argument forms (`<private-key-hex>`, `--passphrase`, `generate-allocs --key`) still work and print a
warning on standard error.

Every command prints its result on standard output and nothing else, so it can be redirected to a file or piped. A
usage error goes to standard error with exit code 2.

**Derive Address from Private Key**:
```bash
./bin/fukuii cli derive-address --key-file <path>
```
Derives the Ethereum address from a private key (hex, without 0x prefix).

Example:
```bash
./bin/fukuii cli derive-address --key-file ./account.key
# or, with the key from another program:
some-secret-store get account-key | ./bin/fukuii cli derive-address --key-file -
```

**Generate Key Pairs**:
```bash
./bin/fukuii cli generate-key-pairs [number]
```
Generates one or more private/public key pairs. If no number is specified, generates one key pair.

Example:
```bash
./bin/fukuii cli generate-key-pairs 5
```

**Encrypt Private Key**:
```bash
./bin/fukuii cli encrypt-key --key-file <path> [--passphrase-file <path>]
```
Encrypts a private key with an optional passphrase, producing JSON keystore format (Web3 Secret Storage version 3,
the only version the keystore reads).

Example:
```bash
(umask 077 && ./bin/fukuii cli encrypt-key --key-file ./account.key --passphrase-file ./account.pass > ./account.json)
```

**Generate Genesis Allocs**:
```bash
./bin/fukuii cli generate-allocs [--key <private-key>]... [--address <address>]... --balance <amount>
```
Generates genesis allocation JSON for creating private networks. You can specify multiple keys and addresses.
Prefer `--address`: an allocation needs only the address, and `--key` puts a private key on the command line.

Example:
```bash
./bin/fukuii cli generate-allocs --address c28e15ebdcbb0bdcb281d9d5084182c9c66d5d12 --balance 1000000000000000000000
```

**State Fault Injection** (test nodes only, node stopped):
```bash
./bin/fukuii cli state-fault-inject --help
```

### Other Launch Modes

For the complete list, use `./bin/fukuii --help`.

**Start Node (Default)**:
```bash
./bin/fukuii [network]
# Or explicitly:
./bin/fukuii fukuii [network]
```

**Key Management Tool**:
```bash
./bin/fukuii keytool
```

**Bootstrap Database Download**:
```bash
./bin/fukuii bootstrap [path]
```
Downloads and extracts blockchain bootstrap data to speed up initial sync.

**Faucet Server** (testnets):
```bash
./bin/fukuii faucet
```
Serves `faucet_sendFunds` and `faucet_status` over JSON-RPC (`conf/faucet.conf`).

**Chain Export and Import** (node stopped):
```bash
./bin/fukuii mordor export mordor.rlp.gz 0 100000   # go-ethereum chain format; .gz is gzipped
./bin/fukuii mordor import mordor.rlp.gz            # validates and executes every block
```

**Signature Validator**:
```bash
./bin/fukuii signature-validator <public-key> <signature> <message-hash>
```
Checks an ECDSA signature against a public key and message hash.

For RPC-based key generation, see the `personal_newAccount` method.

## Environment Variables

A few shipped defaults read an environment variable when it is set. A value in your file or a `-D` property wins.

| Variable | Sets | Notes |
|----------|------|-------|
| `FUKUII_DATADIR` | `fukuii.datadir` | The Docker images set `/app/data` |
| `FUKUII_RPC_INTERFACE` | `fukuii.network.rpc.http.interface`, `ws.interface` | e.g. `0.0.0.0` in a container; still needs TLS or `allow-insecure-bind` |
| `FUKUII_BLS12381_BACKEND` | `fukuii.vm.bls12-381-backend` | `auto`, `eth-pairings` or `blst` |
| `FUKUII_SECP256K1_BACKEND` | JVM property `fukuii.secp256k1.backend` (not a config key) | `native` (libsecp256k1 where fukuii has a build for the platform, else BouncyCastle; the default) or `jvm` (BouncyCastle); the startup log names the one in use |
| `FUKUII_BN254_BACKEND` | JVM property `fukuii.bn254.backend` (not a config key) | `native` (arkworks where fukuii has a build for the platform, else its JVM code; the default) or `jvm`; the startup log names the one in use |
| `FUKUII_CONF_DIR` | where the launcher looks for `<network>.conf` | Used with a network argument |
| `PEKKO_LOGLEVEL` | `pekko.loglevel` | Actor-system log level |
| `FUKUII_TUI_GLYPHS`, `FUKUII_TUI_READ_ONLY`, `FUKUII_TUI_NO_SPLASH`, `NO_COLOR` | terminal UI | See `conf/base/tui.conf` |
| `JAVA_OPTS` | JVM options | Added to the launcher's `conf/application.ini` |

```bash
export FUKUII_DATADIR=/data/fukuii-etc
./bin/fukuii etc
```

Any other key is set with `-Dfukuii.<key>=<value>`, or with an environment variable through a file of your own
(`datadir = ${?MY_DATADIR}`).

## Common Configuration Examples

The [Node Configurator](../tools/configurator.md) has nine tunable examples (Mordor quick start, ETC full node, ETC
archive, ETC solo miner, Sepolia with a consensus client, Ethereum mainnet, RPC behind a reverse proxy, low-resource
host, private network) and checks the result before you export it. The examples below are minimal files of the same
form: a preset, then the changes. Start each with `./bin/fukuii -Dconfig.file=/path/to/file.conf`.

### Example 1: Custom Data Directory

```hocon
include classpath("conf/etc.conf")

fukuii {
  datadir = "/data/fukuii-etc"
}
```

### Example 2: Expose RPC to Network

⚠️ **Security Warning**: plaintext JSON-RPC off loopback is for a TLS-terminating proxy on a private network. To
serve clients directly, turn TLS on instead (`network.rpc.http.tls`, see [TLS Operations](tls-operations.md)).

```hocon
include classpath("conf/etc.conf")

fukuii {
  network {
    rpc {
      http {
        interface = "0.0.0.0"
        # Required off loopback without TLS: the node refuses to start otherwise (spec 030)
        allow-insecure-bind = true
        port = 8545

        # Read-only namespaces for an endpoint others reach
        apis = "eth,net,web3"

        # Per-IP rate limit
        rate-limit {
          enabled = true
          min-request-interval = 1.second
        }

        # Restrict CORS origins
        cors-allowed-origins = ["https://mydapp.example.com"]

        # Serve only the host names clients, probes and the proxy use (loopback names and IP addresses are always served)
        allowed-hosts = ["rpc.example.com"]
      }
    }
  }
}
```

### Example 3: Custom Ports

For a second node on the same host: P2P and discovery move together, and each listener gets its own port.

```hocon
include classpath("conf/mordor.conf")

fukuii {
  datadir = "/data/fukuii-mordor-2"

  network {
    server-address.port = 30304  # P2P (TCP)
    discovery.port = 30304       # discovery (UDP)
    rpc.http.port = 8547         # JSON-RPC
  }

  metrics.port = 13799
}
```

### Example 4: Mining Configuration

```hocon
include classpath("conf/etc.conf")

fukuii {
  mining {
    mining-enabled = true

    # Your reward address
    coinbase = "0x1234567890123456789012345678901234567890"

    header-extra-data = "my-pool"

    # Push new work to a stratum proxy
    notify-urls = ["http://127.0.0.1:8888/work"]
  }

  # miner_start / miner_stop / miner_setEtherbase over HTTP (loopback)
  network.rpc.http.apis = "eth,net,web3,fukuii,miner"
}
```

### Example 5: Performance Tuning

For a host with RAM and a fast NVMe SSD:

```hocon
include classpath("conf/etc.conf")

fukuii {
  # More peers: more sources during sync, more inbound slots for the network
  network.peer {
    min-outgoing-peers = 30
    max-outgoing-peers = 80
    max-incoming-peers = 50
  }

  # One budget for RocksDB's off-heap caches (blocks + memtables): 4 GiB
  db.rocksdb.memory-budget = 4294967296

  # Prometheus metrics, to see whether the cache helps (rocksdb.enable-statistics adds hit rates)
  metrics.enabled = true
}
```

Launch with a larger heap:
```bash
./bin/fukuii -J-Xms4g -J-Xmx12g -Dconfig.file=/path/to/performance.conf
```

The sync batch sizes (`fukuii.sync.block-headers-per-request` and friends) are tuned to what peers serve; raising
them does not make sync faster. [SNAP Sync Performance Tuning](snap-sync-performance-tuning.md) covers the SNAP settings.

### Example 6: Development/Testing Node

```hocon
include classpath("conf/mordor.conf")

fukuii {
  # Every namespace, on loopback only
  network {
    rpc {
      http.interface = "localhost"
      http.port = 8545
      apis = "eth,web3,net,personal,fukuii,debug,admin,txpool,trace"
    }

    peer {
      min-outgoing-peers = 3
      max-outgoing-peers = 10
    }
  }
}

logging.logs-level = "DEBUG"
```

`testmode = true` is for the Ethereum test suites (retesteth), not for a development node: it swaps in test
validators and consensus (`conf/testmode.conf`).

## Configuration Reference

### Quick Reference: Common Settings

| Setting | Config Path | Default | Description |
|---------|-------------|---------|-------------|
| Data Directory | `fukuii.datadir` | `~/.fukuii/<network>` | Base data directory |
| P2P Port | `fukuii.network.server-address.port` | `30303` | Ethereum P2P port (TCP) |
| Discovery Port | `fukuii.network.discovery.port` | `30303` | Peer discovery port (UDP) |
| discv4 | `fukuii.network.discovery.discv4-enabled` | `true` | Look for nodes over discv4 |
| discv5 | `fukuii.network.discovery.discv5-enabled` | `true` | Look for nodes over discv5 |
| RPC Port | `fukuii.network.rpc.http.port` | `8546` | JSON-RPC HTTP port |
| RPC Interface | `fukuii.network.rpc.http.interface` | `localhost` | RPC bind address |
| WebSocket | `fukuii.network.rpc.ws.enabled` / `.port` | `false` / `8552` | JSON-RPC over WebSocket |
| Engine API | `fukuii.network.engine-api.enabled` / `.port` | ETH presets: `true` / `8551` | Consensus client endpoint |
| Min Peers | `fukuii.network.peer.min-outgoing-peers` | `20` | Minimum outgoing peers |
| Max Peers | `fukuii.network.peer.max-outgoing-peers` | `50` | Maximum outgoing peers |
| SNAP Sync | `fukuii.sync.do-snap-sync` | `true` (Ephemery, Gorgoroth: `false`) | Initial sync strategy |
| Pruning | `fukuii.pruning.mode` | `basic` | `basic`, `archive` |
| Metrics | `fukuii.metrics.enabled` / `.port` | `false` / `13798` | Prometheus endpoint |
| Log Level | `logging.logs-level` | `ERROR` | `ERROR`, `WARN`, `INFO`, `DEBUG` |
| Mining Enabled | `fukuii.mining.mining-enabled` | `false` | Enable mining (ETC) |
| Coinbase | `fukuii.mining.coinbase` | placeholder | Mining reward address |

### Configuration File Syntax

HOCON (Human-Optimized Config Object Notation) syntax basics:

**Include Files**:
```hocon
include classpath("conf/etc.conf")
```

**Nested Objects**:
```hocon
fukuii {
  network {
    peer {
      min-outgoing-peers = 20
    }
  }
}
```

**Dot Notation**:
```hocon
fukuii.network.peer.min-outgoing-peers = 20
```

**Variable Substitution**:
```hocon
fukuii {
  datadir = ${user.home}"/.fukuii/"${fukuii.blockchains.network}
  node-key-file = ${fukuii.datadir}"/node.key"
}
```

**Lists**:
```hocon
bootstrap-nodes = [
  "enode://...",
  "enode://..."
]
```

**Comments**:
```hocon
# This is a comment
// This is also a comment
```

## Troubleshooting

### Configuration Not Taking Effect

**Problem**: Changed configuration doesn't apply.

**Solutions**:
1. Start with your file and no network argument:
   ```bash
   ./bin/fukuii -Dconfig.file=/path/to/your.conf
   ```
   With a network argument, the launcher loads that network's `conf/<network>.conf` instead of your file.

2. Make sure the file includes a preset (`include classpath("conf/<network>.conf")`) before your settings: a key
   set before the include is overwritten by it.

3. Check precedence: `-D` properties override every file:
   ```bash
   ./bin/fukuii -Dfukuii.network.rpc.http.port=8545 etc
   ```

4. Check the key: a key the node does not read is ignored without an error. Search for it in the
   [Node Configurator](../tools/configurator.md) or in `conf/base/`.

5. Verify the HOCON syntax (quotes, braces), and read the log at start-up: errors name the key.

### Port Already in Use

**Problem**: Node fails to start with "port already in use" or "Address already in use".

**Solution**: Find what holds the port (`ss -ltnup | grep <port>`), or move the node's ports:
```bash
./bin/fukuii \
  -Dfukuii.network.server-address.port=30304 \
  -Dfukuii.network.discovery.port=30304 \
  -Dfukuii.network.rpc.http.port=8547 \
  etc
```

### Can't Connect to RPC

**Problem**: RPC requests fail with connection refused.

**Solutions**:
1. Check RPC is enabled:
   ```hocon
   fukuii.network.rpc.http.enabled = true
   ```

2. Check the interface. It is `localhost` by default; for another host, bind an address and either turn TLS on or
   allow plaintext explicitly (without one of them the node does not start):
   ```bash
   -Dfukuii.network.rpc.http.interface=0.0.0.0 -Dfukuii.network.rpc.http.allow-insecure-bind=true
   ```
   In Docker, set `FUKUII_RPC_INTERFACE=0.0.0.0` and publish the port as `127.0.0.1:8546:8546`.

3. Check firewall allows RPC port (default 8546)

4. Verify node is running:
   ```bash
   curl http://localhost:8546 \
     -X POST \
     -H "Content-Type: application/json" \
     -d '{"jsonrpc":"2.0","method":"web3_clientVersion","params":[],"id":1}'
   ```

## Related Documentation

- [Node Configurator](../tools/configurator.md) - Every setting, examples, and export
- [First Start Runbook](first-start.md) - Initial node setup and startup
- [Operating Modes](operating-modes.md) - Choosing a node profile
- [Peering Runbook](peering.md) - Network connectivity and peer management
- [Security Runbook](security.md) - Security configuration and best practices
- [TLS Operations](tls-operations.md) - TLS and mutual TLS on RPC, Engine API and metrics
- [Disk Management](disk-management.md) - Storage configuration and optimization
- [Docker Documentation](../deployment/docker.md) - Docker-based deployment

## Additional Resources

- [Typesafe Config Documentation](https://github.com/lightbend/config)
- [HOCON Syntax Guide](https://github.com/lightbend/config/blob/master/HOCON.md)
- [Ethereum Classic ECIPs](https://ecips.ethereumclassic.org/) - Protocol upgrade specifications
- [Fukuii GitHub Repository](https://github.com/chippr-robotics/fukuii)

---

**Last Updated**: 2026-12-07 (keys and defaults checked against `conf/base`)  
**Maintainer**: Chippr Robotics LLC

## Developer Tools

### Fukuii CLI Tool

The Fukuii CLI is a unified command-line toolkit for managing Fukuii node deployments and configurations. It consolidates all deployment and configuration operations into a single, consistent interface.

#### Installation (Linux)

```bash
# Copy the tool to a system-wide location
sudo cp ops/tools/fukuii-cli.sh /usr/local/bin/fukuii-cli
sudo chmod +x /usr/local/bin/fukuii-cli

# Verify installation
fukuii-cli help
```

#### Installation (User-specific)

```bash
# Create a local bin directory if it doesn't exist
mkdir -p ~/.local/bin

# Copy the tool
cp ops/tools/fukuii-cli.sh ~/.local/bin/fukuii-cli
chmod +x ~/.local/bin/fukuii-cli

# Add to PATH (add this to ~/.bashrc or ~/.zshrc)
export PATH="$HOME/.local/bin:$PATH"

# Reload your shell or run:
source ~/.bashrc  # or source ~/.zshrc

# Verify installation
fukuii-cli help
```

#### Features

The fukuii-cli tool provides a comprehensive set of commands:

**Network Deployment:**
- `start [config]` - Start the Gorgoroth test network with specified configuration
- `stop [config]` - Stop the network
- `restart [config]` - Restart the network
- `status [config]` - Show status of all containers
- `logs [config]` - Follow logs from all containers
- `clean [config]` - Stop and remove all containers and volumes

**Node Configuration:**
- `sync-static-nodes` - Collect enode URLs and synchronize static-nodes.json across all nodes
- `collect-logs [config]` - Collect logs from all containers for debugging

**Utility:**
- `help` - Show detailed usage information
- `version` - Show version information

#### Usage Examples

```bash
# Start a 3-node network
fukuii-cli start 3nodes

# Wait for nodes to initialize
sleep 45

# Synchronize peer connections
fukuii-cli sync-static-nodes

# Check network status
fukuii-cli status

# View logs
fukuii-cli logs 3nodes

# Collect logs for debugging
fukuii-cli collect-logs 3nodes

# Stop the network
fukuii-cli stop 3nodes
```

**Note**: The fukuii-cli tool is the primary interface for all deployment and configuration operations. Install it system-wide for easy access from anywhere.
