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

This runbook provides comprehensive documentation of Fukuii's configuration system, covering chain configuration files, node configuration files, and command line options for launching nodes. Understanding these configuration options is essential for customizing node behavior for different networks, performance tuning, and operational requirements.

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

Fukuii uses the Typesafe Config (HOCON) format for configuration management. The configuration system provides:

- **Layered Configuration**: Base settings, network-specific overrides, and custom configurations
- **Environment Variable Support**: Override configuration values using environment variables
- **JVM System Properties**: Set configuration via `-D` flags
- **Type Safety**: Strongly-typed configuration with validation
- **Sensible Defaults**: Production-ready defaults that can be customized as needed

### Configuration File Locations

**Embedded Configurations** (in JAR/distribution):
```
src/main/resources/conf/
├── base.conf              # Base configuration with all defaults
├── app.conf               # Application entry point (includes base.conf)
├── etc.conf               # Ethereum Classic mainnet
├── eth.conf               # Ethereum mainnet
├── mordor.conf            # Mordor testnet
├── testmode.conf          # Test mode configuration
├── metrics.conf           # Metrics configuration
└── chains/
    ├── etc-chain.conf     # ETC chain parameters
    ├── mordor-chain.conf  # Mordor chain parameters
    ├── gorgoroth-chain.conf # Gorgoroth (private ETC test net) parameters
    └── test-chain.conf    # Test/dev chain parameters
```

**Runtime Configurations**:
```
<distribution>/conf/
├── app.conf               # Copied from embedded configs
├── logback.xml            # Logging configuration
└── <custom>.conf          # Your custom configuration files
```

## Configuration File Hierarchy

Fukuii loads configuration in the following order (later sources override earlier ones):

1. **base.conf** - Core defaults for all configurations
2. **Network-specific config** (e.g., etc.conf, mordor.conf) - Includes app.conf and sets network
3. **app.conf** - Application configuration (includes base.conf)
4. **Custom config** - Specified via `-Dconfig.file=<path>`
5. **Environment variables** - Override specific settings
6. **JVM system properties** - Highest priority overrides

### Example Configuration Chain

When starting with `./bin/fukuii etc`:

```
base.conf (defaults)
  ↓
app.conf (includes base.conf)
  ↓
etc.conf (includes app.conf, sets network="etc")
  ↓
etc-chain.conf (loaded automatically for "etc" network)
  ↓
Custom config (if specified with -Dconfig.file)
  ↓
Environment variables
  ↓
JVM system properties
```

## Chain Configuration Files

Chain configuration files define blockchain-specific parameters such as fork block numbers, network IDs, consensus rules, and bootstrap nodes. These files are located in `src/main/resources/conf/chains/`.

### Available Chain Configurations

| Chain File | Network | Network ID | Chain ID |
|------------|---------|------------|----------|
| `etc-chain.conf` | Ethereum Classic | 1 | 0x3d (61) |
| `mordor-chain.conf` | Mordor Testnet | 7 | 0x3f (63) |
| `gorgoroth-chain.conf` | Gorgoroth (private ETC test net) | 7 | 0x3f (63) |
| `test-chain.conf` | Test/Dev | Varies | Varies |

### Chain Configuration Parameters

#### Network Identity
```hocon
{
  # Network identifier for peer discovery and handshaking
  network-id = 1
  
  # Chain ID used for transaction signing (EIP-155)
  chain-id = "0x3d"
  
  # Supported Ethereum protocol capabilities
  capabilities = ["eth/63", "eth/64", "eth/65", "eth/66", "eth/67", "eth/68"]
}
```

#### Hard Fork Block Numbers

Chain configs define when specific protocol upgrades activate:

```hocon
{
  # Frontier (genesis)
  frontier-block-number = "0"
  
  # Homestead fork
  homestead-block-number = "1150000"
  
  # EIP-150 (Gas cost changes)
  eip150-block-number = "2500000"
  
  # EIP-155 (Replay protection)
  eip155-block-number = "3000000"
  
  # Atlantis (ETC-specific, includes Byzantium changes)
  atlantis-block-number = "8772000"
  
  # Agharta (ETC-specific, includes Constantinople + Petersburg)
  agharta-block-number = "9573000"
  
  # Phoenix (ETC-specific, includes Istanbul changes)
  phoenix-block-number = "10500839"
  
  # Magneto (ETC-specific)
  magneto-block-number = "13189133"
  
  # Mystique (ETC-specific, EIP-3529)
  mystique-block-number = "14525000"
  
  # Spiral (ETC-specific, EIP-3855, EIP-3651, EIP-3860)
  spiral-block-number = "19250000"

  # The forks after Spiral (spec 032: bastion, olympia-zero, frames; each <name>-block-number or <name>-timestamp)
  # are unscheduled, as on ETC mainnet and Mordor. olympia-block-number (the retired Olympia bundle) set to
  # "1000000000000000000" is accepted with a warning; any other value is refused at startup.
}
```

#### Consensus and Mining Parameters

```hocon
{
  # Monetary policy (ECIP-1017 for ETC)
  monetary-policy {
    # Initial block reward (5 ETC)
    first-era-block-reward = "5000000000000000000"
    
    # Era duration in blocks
    era-duration = 5000000
    
    # Reward reduction rate per era (20%)
    reward-reduction-rate = 0.2
  }
  
  # Difficulty bomb configuration
  difficulty-bomb-pause-block-number = "3000000"
  difficulty-bomb-continue-block-number = "5000000"
  difficulty-bomb-removal-block-number = "5900000"
}
```

#### Bootstrap Nodes

Chain configs include a list of bootstrap nodes for peer discovery:

```hocon
{
  bootstrap-nodes = [
    "enode://158ac5a4817265d0d8b977660b3dbe9abee5694ed212f7091cbf784ddf47623ed015e1cb54594d10c1c46118747ddabe86ebf569cf24ae91f2daa0f1adaae390@159.203.56.33:30303",
    "enode://942bf2f0754972391467765be1d98206926fc8ad0be8a49cd65e1730420c37fa63355bddb0ae5faa1d3505a2edcf8fad1cf00f3c179e244f047ec3a3ba5dacd7@176.9.51.216:30355",
    # ... more bootstrap nodes
  ]
}
```

## Node Configuration Files

Node configuration files control the operational behavior of the Fukuii client, including networking, storage, RPC endpoints, mining, and synchronization settings.

### Key Configuration Sections

#### Data Directory

```hocon
fukuii {
  # Base directory for all node data
  datadir = ${user.home}"/.fukuii/"${fukuii.blockchains.network}
  
  # Node private key location
  node-key-file = ${fukuii.datadir}"/node.key"
  
  # Keystore directory for account keys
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
      # Listening interface for P2P connections
      interface = "0.0.0.0"
      
      # P2P port
      port = 30303
    }
    
    # Enable UPnP port forwarding
    automatic-port-forwarding = true
    
    discovery {
      # Enable peer discovery
      discovery-enabled = true
      
      # Discovery protocol interface
      interface = "0.0.0.0"
      
      # Discovery port (UDP)
      port = 30303
      
      # Reuse previously known nodes on restart
      reuse-known-nodes = true
      
      # Discovery scan interval
      scan-interval = 1.minutes
    }
  }
}
```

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
      # Minimum outgoing peer connections
      min-outgoing-peers = 20
      
      # Maximum outgoing peer connections
      max-outgoing-peers = 50
      
      # Maximum incoming peer connections
      max-incoming-peers = 30
      
      # Connection retry configuration
      connect-retry-delay = 5.seconds
      connect-max-retries = 1
      
      # Timeouts
      wait-for-hello-timeout = 3.seconds
      wait-for-status-timeout = 30.seconds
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
        # Enable HTTP RPC endpoint
        enabled = true
        
        # RPC mode: "http" or "https"
        mode = "http"
        
        # Listening interface (use "localhost" for security)
        interface = "localhost"
        
        # RPC port
        port = 8546
        
        # CORS configuration
        cors-allowed-origins = []
        
        # Rate limiting
        rate-limit {
          enabled = false
          min-request-interval = 10.seconds
        }
      }
      
      # Enabled RPC namespaces for every transport that has no `apis` key of its own (see "RPC namespaces" below).
      # Not set in the shipped config: HTTP and WebSocket then serve "eth,net,web3,fukuii".
      apis = "eth,web3,net,fukuii,txpool"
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
        # Enable IPC endpoint
        enabled = false
        
        # IPC socket file location
        socket-file = ${fukuii.datadir}"/fukuii.ipc"
      }
    }
  }
}
```

#### Engine API (Ethereum networks, Ephemery, Platåberget)

The chains that need a consensus client to sync (`eth`, `sepolia`, `hoodi`, `ephemery`, `plataberget`) have the
Engine API on by default, on `localhost:8551` (`fukuii.network.engine-api.enabled = true` in their confs). The ETC
chains (`etc`, `mordor`, `gorgoroth`) leave it off.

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

#### Database Configuration

```hocon
fukuii {
  db {
    # Data source: "rocksdb"
    data-source = "rocksdb"
    
    rocksdb {
      # Database path
      path = ${fukuii.datadir}"/rocksdb"
      
      # Create if missing
      create-if-missing = true
      
      # Paranoid checks
      paranoid-checks = true
      
      # Block cache size (in bytes)
      block-cache-size = 33554432
    }
  }
}
```

#### Mining Configuration

```hocon
fukuii {
  mining {
    # Miner coinbase address
    coinbase = "0011223344556677889900112233445566778899"
    
    # Extra data in mined blocks
    header-extra-data = "fukuii"
    
    # Mining protocol: "pow", "mocked", "restricted-pow"
    protocol = pow
    
    # Enable mining on this node
    mining-enabled = false
    
    # Number of parallel mining threads
    num-threads = 1
  }
}
```

#### Sync and Blockchain

```hocon
fukuii {
  sync {
    # Initial sync: SNAP when true, otherwise import every block from genesis
    # (fast sync was removed; do-fast-sync is ignored with a warning)
    do-snap-sync = true
    
    # How often to refresh the list of peers to sync from
    peers-scan-interval = 3.seconds
    
    # Block resolving properties
    block-headers-per-request = 128
    block-bodies-per-request = 128
    
    # SNAP pivot: this many blocks behind the network head
    snap-sync.pivot-block-offset = 64
  }
  
  blockchain {
    # Custom genesis file (null = use default)
    custom-genesis-file = null
    
    # Checkpoint configuration
    checkpoint-interval = 1000
  }
}
```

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
./bin/fukuii [network] [options]
```

**Network Options** (positional argument):

| Network | Description |
|---------|-------------|
| `etc` | Ethereum Classic mainnet (default if no argument) |
| `eth` | Ethereum mainnet |
| `mordor` | Mordor testnet (ETC testnet) |
| `testnet-internal` | Internal test network |
| (none) | Defaults to ETC mainnet |

**Examples**:
```bash
# Start ETC mainnet node
./bin/fukuii etc

# Start Ethereum mainnet node
./bin/fukuii eth

# Start Mordor testnet node
./bin/fukuii mordor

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

You can override any configuration value using JVM system properties with the `-D` flag:

**Override Specific Values**:
```bash
# Change RPC port
./bin/fukuii -Dfukuii.network.rpc.http.port=8545 etc

# Change data directory
./bin/fukuii -Dfukuii.datadir=/data/fukuii-etc etc

# Enable test mode
./bin/fukuii -Dfukuii.testmode=true testnet-internal

# Change P2P port
./bin/fukuii -Dfukuii.network.server-address.port=30303 etc
```

**Multiple Overrides**:
```bash
./bin/fukuii \
  -Dfukuii.network.rpc.http.interface=0.0.0.0 \
  -Dfukuii.network.rpc.http.port=8545 \
  -Dfukuii.datadir=/custom/data \
  etc
```

### JVM Options

Control JVM behavior using options in `.jvmopts` file or via command line:

```bash
# Set heap size
./bin/fukuii -J-Xms2g -J-Xmx8g etc

# Enable GC logging
./bin/fukuii -J-Xlog:gc:file=gc.log etc

# Set custom tmp directory
./bin/fukuii -J-Djava.io.tmpdir=/data/tmp etc
```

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

**Derive Address from Private Key**:
```bash
./bin/fukuii cli derive-address <private-key-hex>
```
Derives the Ethereum address from a given private key (without 0x prefix).

Example:
```bash
./bin/fukuii cli derive-address 00b11c32957057651d56cd83085ef3b259319057e0e887bd0fdaee657e6f75d0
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
./bin/fukuii cli encrypt-key <private-key-hex> [--passphrase <passphrase>]
```
Encrypts a private key with an optional passphrase, producing JSON keystore format.

Example:
```bash
./bin/fukuii cli encrypt-key 00b11c32957057651d56cd83085ef3b259319057e0e887bd0fdaee657e6f75d0 --passphrase mypassword
```

**Generate Genesis Allocs**:
```bash
./bin/fukuii cli generate-allocs [--key <private-key>]... [--address <address>]... --balance <amount>
```
Generates genesis allocation JSON for creating private networks. You can specify multiple keys and addresses.

Example:
```bash
./bin/fukuii cli generate-allocs --key 00b11c32957057651d56cd83085ef3b259319057e0e887bd0fdaee657e6f75d0 --balance 1000000000000000000000
```

### Other Launch Modes

The `App.scala` entry point supports additional modes. For a complete list of available commands, use:

```bash
./bin/fukuii --help
```

Available launch modes include:

**Start Node (Default)**:
```bash
./bin/fukuii [network]
# Or explicitly:
./bin/fukuii fukuii [network]
```
Networks: `etc`, `eth`, `mordor`, `testnet-internal`

**CLI Utilities**:
```bash
./bin/fukuii cli [subcommand]
```
See the [CLI Subcommands](#cli-subcommands) section above for details.

**Key Management Tool**:
```bash
./bin/fukuii keytool
```
Interactive tool for managing keystores and keys.

**Bootstrap Database Download**:
```bash
./bin/fukuii bootstrap [path]
```
Downloads and extracts blockchain bootstrap data to speed up initial sync.

**Faucet Server**:
```bash
./bin/fukuii faucet
```
Runs a faucet service for testnet token distribution.

**CLI Utilities**:
```bash
./bin/fukuii cli --help
./bin/fukuii cli generate-key-pairs
./bin/fukuii cli generate-key-pairs 5
```
Command-line utilities for key generation, address derivation, and more.
Use `--help` to see all available subcommands.

For RPC-based key generation, see `personal_newAccount` endpoint.

**Signature Validator**:
```bash
./bin/fukuii signature-validator
```
Tool for validating cryptographic signatures.

## Environment Variables

While Fukuii primarily uses configuration files and JVM properties, you can set environment variables that are referenced in configuration files:

**Data Directory**:
```bash
export FUKUII_DATADIR=/data/fukuii-etc
./bin/fukuii -Dfukuii.datadir=$FUKUII_DATADIR etc
```

**Test Mode**:
```bash
export FUKUII_TESTMODE=true
./bin/fukuii -Dfukuii.testmode=$FUKUII_TESTMODE testnet-internal
```

**User Home** (automatically used):
```bash
# Fukuii respects ${user.home} in config paths
# Default datadir: ${user.home}/.fukuii/<network>
```

## Common Configuration Examples

### Example 1: Custom Data Directory

Create a custom configuration file `custom-datadir.conf`:

```hocon
include classpath("conf/etc.conf")

fukuii {
  datadir = "/data/fukuii-etc"
}
```

Launch:
```bash
./bin/fukuii -Dconfig.file=/path/to/custom-datadir.conf
```

### Example 2: Expose RPC to Network

⚠️ **Security Warning**: Only expose RPC on trusted networks with proper firewall rules.

```hocon
include classpath("conf/etc.conf")

fukuii {
  network {
    rpc {
      http {
        interface = "0.0.0.0"
        port = 8545
        
        # Enable rate limiting for external access
        rate-limit {
          enabled = true
          min-request-interval = 1.second
        }
        
        # Restrict CORS origins
        cors-allowed-origins = ["https://mydapp.example.com"]
      }
    }
  }
}
```

### Example 3: Custom Ports

```hocon
include classpath("conf/etc.conf")

fukuii {
  network {
    server-address {
      port = 30304  # P2P port
    }
    
    discovery {
      port = 30305  # Discovery port
    }
    
    rpc {
      http {
        port = 8547  # RPC port
      }
    }
  }
}
```

### Example 4: Mining Configuration

```hocon
include classpath("conf/etc.conf")

fukuii {
  mining {
    # Set your mining address
    coinbase = "0xYOUR_ADDRESS_HERE"
    
    # Enable mining
    mining-enabled = true
    
    # Number of mining threads
    num-threads = 4
    
    # Custom extra data
    header-extra-data = "My Mining Pool"
  }
}
```

### Example 5: Performance Tuning

```hocon
include classpath("conf/etc.conf")

fukuii {
  # Increase peer limits for better connectivity
  network {
    peer {
      min-outgoing-peers = 30
      max-outgoing-peers = 100
      max-incoming-peers = 50
    }
  }
  
  # Optimize sync settings
  sync {
    max-concurrent-requests = 20
    block-headers-per-request = 256
    block-bodies-per-request = 256
  }
  
  # Larger database cache
  db {
    rocksdb {
      block-cache-size = 134217728  # 128 MB
    }
  }
}
```

Launch with JVM tuning:
```bash
./bin/fukuii \
  -J-Xms4g \
  -J-Xmx16g \
  -J-XX:+UseG1GC \
  -Dconfig.file=/path/to/performance.conf
```

### Example 6: Development/Testing Node

```hocon
include classpath("conf/etc.conf")

fukuii {
  # Enable test mode
  testmode = true
  
  # Local-only RPC
  network {
    rpc {
      http {
        interface = "localhost"
        port = 8545
      }
      
      # Enable all APIs for testing
      apis = "eth,web3,net,personal,fukuii,debug,qa,test"
    }
    
    # Minimal peers for faster startup
    peer {
      min-outgoing-peers = 1
      max-outgoing-peers = 5
    }
  }
}
```

## Configuration Reference

### Quick Reference: Common Settings

| Setting | Config Path | Default | Description |
|---------|-------------|---------|-------------|
| Data Directory | `fukuii.datadir` | `~/.fukuii/<network>` | Base data directory |
| P2P Port | `fukuii.network.server-address.port` | `30303` | Ethereum P2P port |
| Discovery Port | `fukuii.network.discovery.port` | `30303` | Peer discovery port |
| RPC Port | `fukuii.network.rpc.http.port` | `8546` | JSON-RPC HTTP port |
| RPC Interface | `fukuii.network.rpc.http.interface` | `localhost` | RPC bind address |
| Min Peers | `fukuii.network.peer.min-outgoing-peers` | `20` | Minimum peer connections |
| Max Peers | `fukuii.network.peer.max-outgoing-peers` | `50` | Maximum peer connections |
| Test Mode | `fukuii.testmode` | `false` | Enable test mode |
| Mining Enabled | `fukuii.mining.mining-enabled` | `false` | Enable mining |
| Coinbase | `fukuii.mining.coinbase` | - | Mining reward address |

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
1. Ensure you're using the correct config file:
   ```bash
   ./bin/fukuii -Dconfig.file=/path/to/your.conf
   ```
   Without a network argument: with one, the launcher loads that network's `conf/<network>.conf` instead.

2. Check configuration precedence - JVM properties override config files:
   ```bash
   # This override takes precedence over config file
   ./bin/fukuii -Dfukuii.network.rpc.http.port=8545 etc
   ```

3. Verify HOCON syntax is correct (quotes, braces, commas)

4. Check logs for configuration parsing errors on startup

### Port Already in Use

**Problem**: Node fails to start with "port already in use" error.

**Solution**: Change ports in configuration:
```bash
./bin/fukuii \
  -Dfukuii.network.server-address.port=9077 \
  -Dfukuii.network.discovery.port=30304 \
  etc
```

### Can't Connect to RPC

**Problem**: RPC requests fail with connection refused.

**Solutions**:
1. Check RPC is enabled:
   ```hocon
   fukuii.network.rpc.http.enabled = true
   ```

2. Verify interface binding:
   ```bash
   # For remote access (INSECURE without firewall)
   -Dfukuii.network.rpc.http.interface=0.0.0.0
   ```

3. Check firewall allows RPC port (default 8546)

4. Verify node is running:
   ```bash
   curl http://localhost:8546 \
     -X POST \
     -H "Content-Type: application/json" \
     -d '{"jsonrpc":"2.0","method":"web3_clientVersion","params":[],"id":1}'
   ```

## Related Documentation

- [First Start Runbook](first-start.md) - Initial node setup and startup
- [Peering Runbook](peering.md) - Network connectivity and peer management
- [Security Runbook](security.md) - Security configuration and best practices
- [Disk Management](disk-management.md) - Storage configuration and optimization
- [Docker Documentation](../deployment/docker.md) - Docker-based deployment

## Additional Resources

- [Typesafe Config Documentation](https://github.com/lightbend/config)
- [HOCON Syntax Guide](https://github.com/lightbend/config/blob/master/HOCON.md)
- [Ethereum Classic ECIPs](https://ecips.ethereumclassic.org/) - Protocol upgrade specifications
- [Fukuii GitHub Repository](https://github.com/chippr-robotics/fukuii)

---

**Document Version**: 1.0  
**Last Updated**: 2025-11-04  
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
