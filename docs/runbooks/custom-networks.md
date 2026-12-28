# Custom Network Configuration Runbook

**Audience**: Operators deploying Fukuii on private or custom Ethereum networks  
**Estimated Time**: 30-45 minutes  
**Prerequisites**: 
- Basic understanding of Ethereum network parameters
- Familiarity with HOCON configuration format
- Knowledge of your network's genesis block and fork schedule

## Overview

This runbook explains how to configure Fukuii to connect to custom or private Ethereum networks without modifying the codebase. This is particularly useful for:

- Private consortium networks
- Development and testing environments
- Custom testnets
- Forked networks with modified parameters

## Table of Contents

1. [Quick Start](#quick-start)
2. [Understanding Chain Configuration](#understanding-chain-configuration)
3. [Creating a Custom Chain Configuration](#creating-a-custom-chain-configuration)
4. [Deploying Custom Configurations](#deploying-custom-configurations)
5. [Configuration Reference](#configuration-reference)
6. [Examples](#examples)
7. [Troubleshooting](#troubleshooting)

## Quick Start

### Step 1: Create Chain Configuration Directory

```bash
# Create directory for custom chain configurations
mkdir -p /etc/fukuii/chains
```

### Step 2: Create Chain Configuration File

Create a file named `<network-name>-chain.conf` in your chains directory. For example, `/etc/fukuii/chains/mynetwork-chain.conf`.
The name is the chain's key: lowercase letters, digits and `-`, and not a key the node already has (`fukuii chains list`
shows them). The quickest start is a copy of the shipped entry closest to your chain (`fukuii chains list --verbose`
names each file), edited:

```hocon
{
  # The consensus engine: ethash-pow (an ETC-family PoW chain) or engine-api (an ETH-family chain driven by a
  # consensus client). Every entry declares it. It also sets the node's fukuii.mining.protocol (pow, or
  # engine-api): leave that key out of your profile unless you want a variant the chain accepts
  # (restricted-pow or mocked on ethash-pow). A value the chain does not accept stops the node at start.
  consensus = "ethash-pow"

  # Whether the node SNAP-syncs this chain by default. Every entry declares it; a profile's
  # fukuii.sync.do-snap-sync overrides it.
  sync { do-snap-sync = false }

  # MESS (ECBP-1100). Every ethash-pow entry declares it; leave it off for a private chain.
  mess { enabled = false }

  # Network identifier for peer discovery
  network-id = 12345
  
  # Chain ID for transaction signing (EIP-155)
  # IMPORTANT: Chain IDs are stored as positive integers (BigInt) for full EIP-155 compliance.
  # You may use any valid positive integer value for chain-id, e.g. 1 (mainnet), 1337 (Gorgoroth), 42161 (Arbitrum).
  # Use hex format if desired: "0x7B" = 123 in decimal, "0xA4B1" = 42161.
  chain-id = "0x7B"
  
  # Fork block numbers - set to 0 or appropriate values for your network
  frontier-block-number = "0"
  homestead-block-number = "0"
  eip106-block-number = "1000000000000000000"
  eip150-block-number = "0"
  eip155-block-number = "0"
  eip160-block-number = "0"
  eip161-block-number = "1000000000000000000"
  byzantium-block-number = "0"
  constantinople-block-number = "1000000000000000000"
  petersburg-block-number = "1000000000000000000"
  istanbul-block-number = "1000000000000000000"
  
  # ETC-specific forks (set to far future if not applicable)
  atlantis-block-number = "1000000000000000000"
  agharta-block-number = "1000000000000000000"
  phoenix-block-number = "1000000000000000000"
  magneto-block-number = "1000000000000000000"
  mystique-block-number = "1000000000000000000"
  spiral-block-number = "1000000000000000000"

  # Treasury (ETC-specific, usually disabled for custom networks)
  treasury-address = "0011223344556677889900112233445566778899"
  ecip1099-block-number = "1000000000000000000"
  
  # Difficulty bomb (usually disabled for custom networks)
  difficulty-bomb-pause-block-number = "0"
  difficulty-bomb-continue-block-number = "0"
  difficulty-bomb-removal-block-number = "0"
  
  # ETH-specific forks (set to far future if not applicable)
  muir-glacier-block-number = "1000000000000000000"
  berlin-block-number = "1000000000000000000"
  
  # Max code size (EIP-170)
  max-code-size = "24576"
  
  # DAO fork (usually disabled for custom networks)
  dao = null
  
  # Account starting nonce
  account-start-nonce = "0"
  
  # Custom genesis file
  custom-genesis-file = { include required("mynetwork-genesis.json") }
  
  # Monetary policy
  monetary-policy {
    first-era-block-reward = "5000000000000000000"
    first-era-reduced-block-reward = "3000000000000000000"
    first-era-constantinople-reduced-block-reward = "2000000000000000000"
    era-duration = 5000000
    reward-reduction-rate = 0.2
  }
  
  # Storage format
  eth-compatible-storage = true
  
  # Bootstrap nodes for your network
  bootstrap-nodes = [
    "enode://PUBKEY@IP:PORT",
    "enode://PUBKEY@IP:PORT"
  ]
}
```

Check the directory before you start a node: `fukuii chains validate /etc/fukuii/chains` reports every error of every
entry (an unknown or retired key, a missing required key, an ETH key on an `ethash-pow` chain, a `genesis-hash` that
does not match the genesis) and exits 1 if any entry is refused. The node runs the same check at start, before it
creates a datadir.

`gas-tie-breaker` is no longer a chain key. No fork choice has read it since 2020: branches of equal total difficulty
are decided by core-geth's rule (the lower block first; at the same height this node's miner's block, else a coin).
The chain registry refuses a chain file that still sets it, as an unknown field.

### Step 3: Create Genesis File (Optional)

If your network uses a custom genesis, create `mynetwork-genesis.json` in the same directory:

```json
{
  "difficulty": "0x20000",
  "extraData": "0x",
  "gasLimit": "0x2fefd8",
  "alloc": {
    "0x1234567890123456789012345678901234567890": {
      "balance": "0x200000000000000000000000000000000000000000000000000000000000000"
    }
  }
}
```

### Step 4: Configure Fukuii to Use Custom Chains

Create a custom configuration file `custom-network.conf`:

```hocon
# Include base configuration
include "app.conf"

fukuii {
  blockchains {
    # Set the network name to match your chain config file name
    network = "mynetwork"
    
    # Point to the directory containing your custom chain configs
    custom-chains-dir = "/etc/fukuii/chains"
  }
}
```

### Step 5: Launch Fukuii

```bash
# Launch with custom configuration
./bin/fukuii -Dconfig.file=/path/to/custom-network.conf

# Or name the chain on the command line: any key in the registry is a launcher word. A key with no
# conf/<key>.conf profile runs on the default configuration.
./bin/fukuii -Dfukuii.blockchains.custom-chains-dir=/etc/fukuii/chains mynetwork
```

## Understanding Chain Configuration

Chain configurations define the fundamental parameters and rules for a blockchain network. These parameters include:

### Network Identity

- **network-id**: Used for peer discovery and handshaking. Each network should have a unique ID.
- **chain-id**: Used for transaction signing (EIP-155). Prevents replay attacks across different chains.
  - **Important**: Chain IDs are now stored as positive integers (BigInt) for full EIP-155 compliance.
  - You may use any positive integer value for chain IDs, including large values for custom or public networks.
  - Common values: 1 (ETH), 61/0x3d (ETC), 63/0x3f (Mordor), 1337 (Gorgoroth), 42161 (Arbitrum)
  - For custom networks, choose any positive integer (e.g., 77/0x4D, 80/0x50, 100/0x64, 123/0x7B, 1337, 42161)

### Fork Activation Blocks

Fork block numbers determine when specific protocol upgrades activate. Common forks include:

- **frontier**: Genesis block features
- **homestead**: First major upgrade (EIP-2)
- **eip150**: Gas cost changes
- **eip155**: Replay protection
- **byzantium**: Multiple improvements (EIP-609)
- **constantinople**: Various optimizations
- **istanbul**: Latest Ethereum improvements

For custom networks, you typically:
- Set forks you want to `"0"` (active from genesis)
- Set forks you don't want to `"1000000000000000000"` (far future, effectively disabled)

### Monetary Policy

Defines block rewards and how they change over time:

```hocon
monetary-policy {
  # Initial reward (in wei)
  first-era-block-reward = "5000000000000000000"  # 5 ETH
  
  # Era duration in blocks
  era-duration = 5000000
  
  # Reduction rate per era (0.0 = no reduction, 1.0 = full reduction)
  reward-reduction-rate = 0.2  # 20% reduction per era
}
```

### Bootstrap Nodes

Enode URLs of nodes that help new nodes discover peers:

```hocon
bootstrap-nodes = [
  "enode://PUBLIC_KEY@IP:PORT",
  "enode://PUBLIC_KEY@IP:PORT"
]
```

#### Generating Node Keys

Before setting up your network, you'll need to generate node keys for each node:

```bash
# Generate a node key pair for a node
(umask 077 && ./bin/fukuii cli generate-key-pairs > node.key)

# The output contains:
# Line 1: Private key (64 hex characters) - this is what Fukuii reads from node.key
# Line 2: Public key (128 hex characters) - this is the node ID used in enode URLs
```

**Where to store node keys:**
- For source/binary installations: `~/.fukuii/<network>/node.key` (e.g., `~/.fukuii/mynetwork/node.key`)
- For Docker deployments: Mount the key file to `/app/data/node.key` in the container
- Permissions: the `umask 077` above creates the file for its owner only (0600). The node restricts a `node.key`
  that its group or others can read when it starts, and logs that it did

#### Getting Enode URLs

To get the enode URL of a running node, query its admin API (the `admin` namespace is off by default over HTTP, so
add it with `fukuii.network.rpc.http.apis = "eth,net,web3,fukuii,admin"`; `net_nodeInfo` is served with `admin` too):
```bash
curl -X POST --data '{"jsonrpc":"2.0","method":"admin_nodeInfo","params":[],"id":1}' http://localhost:8546
```

The response will include the full enode URL in the format:
```
enode://PUBLIC_KEY@IP:PORT
```

You can also construct the enode URL manually using:
- The public key (second line from `generate-key-pairs` output)
- The node's IP address
- The P2P port (default: 30303)


## Creating a Custom Chain Configuration

### Minimal Configuration Template

For a simple private network, this minimal configuration is sufficient:

```hocon
{
  network-id = YOUR_NETWORK_ID
  chain-id = "YOUR_CHAIN_ID_HEX"
  
  # Enable all forks from genesis
  frontier-block-number = "0"
  homestead-block-number = "0"
  eip150-block-number = "0"
  eip155-block-number = "0"
  eip160-block-number = "0"
  byzantium-block-number = "0"
  constantinople-block-number = "0"
  petersburg-block-number = "0"
  istanbul-block-number = "0"
  
  # Disable ETC-specific forks
  eip161-block-number = "1000000000000000000"
  atlantis-block-number = "1000000000000000000"
  agharta-block-number = "1000000000000000000"
  phoenix-block-number = "1000000000000000000"
  magneto-block-number = "1000000000000000000"
  mystique-block-number = "1000000000000000000"
  spiral-block-number = "1000000000000000000"
  ecip1099-block-number = "1000000000000000000"
  muir-glacier-block-number = "1000000000000000000"
  berlin-block-number = "1000000000000000000"

  # Disable difficulty bomb
  difficulty-bomb-pause-block-number = "0"
  difficulty-bomb-continue-block-number = "0"
  difficulty-bomb-removal-block-number = "0"
  
  max-code-size = "24576"
  dao = null
  account-start-nonce = "0"
  custom-genesis-file = null
  treasury-address = "0011223344556677889900112233445566778899"
  
  monetary-policy {
    first-era-block-reward = "5000000000000000000"
    first-era-reduced-block-reward = "5000000000000000000"
    first-era-constantinople-reduced-block-reward = "5000000000000000000"
    era-duration = 500000000
    reward-reduction-rate = 0
  }
  
  eth-compatible-storage = true
  bootstrap-nodes = []
}
```

### Configuration Checklist

When creating a custom chain configuration, ensure you:

- [ ] Choose a unique `network-id` not used by existing networks
- [ ] Choose a unique `chain-id` for replay protection
- [ ] Define fork activation blocks appropriate for your network
- [ ] Configure monetary policy (block rewards, era duration)
- [ ] Set bootstrap nodes for peer discovery
- [ ] Create genesis file if needed (or set `custom-genesis-file = null`)
- [ ] Verify all ETC-specific parameters are disabled if not needed
- [ ] Test configuration on a single node before deploying to network

## Deploying Custom Configurations

### Method 1: Using Custom Chains Directory (Recommended)

This method keeps chain configurations separate from the main config file and allows easy management of multiple custom networks.

**Step 1**: Create chains directory structure:
```bash
mkdir -p /opt/fukuii/chains
```

**Step 2**: Place chain config file:
```bash
# Create mynetwork-chain.conf
cat > /opt/fukuii/chains/mynetwork-chain.conf << 'EOF'
{
  network-id = 12345
  # Chain ID 0x7B (123 in decimal) - any positive integer supported
  chain-id = "0x7B"
  # ... rest of configuration
}
EOF
```

**Step 3**: Create node configuration:
```bash
cat > /opt/fukuii/mynetwork.conf << 'EOF'
include "app.conf"

fukuii {
  blockchains {
    network = "mynetwork"
    custom-chains-dir = "/opt/fukuii/chains"
  }
}
EOF
```

**Step 4**: Launch:
```bash
./bin/fukuii -Dconfig.file=/opt/fukuii/mynetwork.conf
```

### Method 2: Using System Properties

For quick testing or scripted deployments:

```bash
./bin/fukuii \
  -Dfukuii.blockchains.network=mynetwork \
  -Dfukuii.blockchains.custom-chains-dir=/opt/fukuii/chains
```

### Method 3: Inline Configuration

For development or Docker deployments where you want everything in one file:

```hocon
include "app.conf"

fukuii {
  blockchains {
    network = "mynetwork"
    
    mynetwork {
      network-id = 12345
      # Chain ID 0x7B (123 in decimal) - chain IDs can be any positive integer value
      chain-id = "0x7B"
      # ... rest of chain configuration
    }
  }
}
```

### Docker Deployment

When deploying with Docker, mount your custom chains directory:

```bash
docker run -d \
  --name fukuii-custom \
  -v /opt/fukuii/chains:/app/chains:ro \
  -e FUKUII_BLOCKCHAINS_NETWORK=mynetwork \
  -e FUKUII_BLOCKCHAINS_CUSTOM_CHAINS_DIR=/app/chains \
  chipprbots/fukuii:latest
```

Or using docker-compose:

```yaml
version: '3.8'
services:
  fukuii:
    image: chipprbots/fukuii:latest
    volumes:
      - ./chains:/app/chains:ro
      - fukuii-data:/app/data
    environment:
      - FUKUII_BLOCKCHAINS_NETWORK=mynetwork
      - FUKUII_BLOCKCHAINS_CUSTOM_CHAINS_DIR=/app/chains
    ports:
      - "8546:8546"
      - "30303:30303"
volumes:
  fukuii-data:
```

## Configuration Reference

### Network Identity Parameters

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `network-id` | Integer | Yes | Network identifier for peer discovery |
| `chain-id` | String (hex) | Yes | Chain ID for EIP-155 transaction signing |

### Fork Block Numbers

All fork parameters are strings (decimal numbers):

| Parameter | Default | Description |
|-----------|---------|-------------|
| `frontier-block-number` | "0" | Genesis features |
| `homestead-block-number` | varies | Homestead fork (EIP-2) |
| `eip150-block-number` | varies | Gas cost changes |
| `eip155-block-number` | varies | Replay protection |
| `eip160-block-number` | varies | EXP cost increase |
| `byzantium-block-number` | varies | Byzantium fork (EIP-609) |
| `constantinople-block-number` | varies | Constantinople fork |
| `petersburg-block-number` | varies | Petersburg fork |
| `istanbul-block-number` | varies | Istanbul fork |
| `berlin-block-number` | varies | Berlin fork (EIP-2929, EIP-2930) |
| `london-block-number` | unscheduled | **ETH-family only** (`network-type = "eth"`): London (EIP-1559 base fee, EIP-3198, EIP-3529, EIP-3541); go-ethereum's `londonBlock` |
| `wasp-block-number` / `wasp-timestamp` | unscheduled | **ETC-family only** (spec 032, B-760): Wasp, as the ECIPs PR #592 Wasp Meta draft lists it (B-924): EIP-1153, 5656 and 6780, the fee market with the base fee pinned to 0 (EIP-1559, without EIP-3198) and EIP-7702. One of the two, not both |
| `stinger-block-number` / `stinger-timestamp` | refused | **ETC-family only** (spec 032, B-760): Stinger. Refused at load (B-925): fukuii's Stinger is only EIP-7623 and EIP-7825, not the ECIPs PR #592 Stinger draft (EIP-8141's ETC profile and the EIPs it requires), so a chain scheduled with it would follow no other client. `null` is accepted. Once lifted: requires Wasp, at or after it; a timestamp Stinger may follow a block-number Wasp, the reverse is refused |
| `bastion-*`, `olympia-zero-*`, `frames-*` | refused | Retired by B-760: any of them stops the node at load, naming the `wasp-*` or `stinger-*` key that replaces it |

A key that is absent reads as unscheduled. A value that is not a non-negative integer stops the node at start.

Before spec 032 FR-008 (#2215) an ETH-family chain configured London as `olympia-block-number`. On a
`network-type = "eth"` chain that key is still read as London for one release, with a deprecation warning at start:
rename it to `london-block-number`. The node refuses to start when both are set to different blocks, or when
`london-block-number` is set on an ETC-family chain (ETC's fee market is Wasp's).

On an ETC-family chain `olympia-block-number` was the retired Olympia bundle's key (ECIP-1111/1112/1121). Since spec
032 slice 6 the node refuses to start when it is set to anything but `"1000000000000000000"` (accepted, with a warning,
so an old conf that parked it there still loads), and the message names the keys that replace it: `wasp-*`. `olympia-gas-target` is no longer read.

### Timestamp Forks and Blob Schedule (ETH-family, post-merge)

ETH-family chains (`network-type = "eth"`) activate post-merge forks by timestamp (Unix seconds, integers):
`shanghai-timestamp`, `cancun-timestamp`, `prague-timestamp`, `osaka-timestamp`, `bpo1-timestamp` ..
`bpo5-timestamp`, `amsterdam-timestamp`, `bogota-timestamp`. Each is go-ethereum's genesis `config.<fork>Time`.
ETC-family chains declare none of them. `bogota-timestamp` (Hegotá's execution-layer fork) is set by no shipped
chain (it is dormant; a devnet declares it in its own branch or a custom chain config), and it needs
`amsterdam-timestamp` at or before it.

Blob parameters (EIP-7840 `blobSchedule`, EIP-7892 BPO forks) are per chain, in `blob-schedule`, one entry per
blob fork, mapped from genesis.json `config.blobSchedule` (`baseFeeUpdateFraction` becomes
`base-fee-update-fraction`):

```hocon
  cancun-timestamp = 0
  prague-timestamp = 0
  osaka-timestamp = 0
  bpo1-timestamp = 1791063432
  blob-schedule {
    cancun { target = 3, max = 6, base-fee-update-fraction = 3338477 }
    prague { target = 6, max = 9, base-fee-update-fraction = 5007716 }
    bpo1   { target = 8, max = 12, base-fee-update-fraction = 6676955 }
  }
```

An entry applies from its fork's timestamp; Osaka, Amsterdam and Bogotá carry no entry and keep the latest one, as in
go-ethereum. Every consumer reads it: excess blob gas and blob base fee, the per-block blob limit (header
validation, block building), `BLOBBASEFEE`, `eth_blobBaseFee`, `eth_feeHistory`, `eth_config`. The per-transaction
blob limit (6, EIP-7594) is a protocol constant, not part of the schedule.

The node refuses to load a chain config that:
- declares `cancun-`, `prague-` or a `bpo1-` .. `bpo5-timestamp` without a `blob-schedule` entry for that fork;
- has an entry with `target` <= 0, `max` < `target`, or `base-fee-update-fraction` <= 0, or an unknown key;
- orders the declared fork timestamps other than cancun <= prague <= osaka <= bpo1 <= bpo2 <= amsterdam <= bogota
  <= bpo3 <= bpo4 <= bpo5 (go-ethereum's fork order, which puts BPO3..BPO5 after Amsterdam and Bogotá);
- declares `bogota-timestamp` without `amsterdam-timestamp`;
- declares `bpo6-timestamp` or later (go-ethereum schedules at most five BPO forks), or an `osaka` / `amsterdam` /
  `bogota` entry that differs from the entry it inherits (go-ethereum ignores such an entry, so honouring it would split
  from it).

Any chain file in `custom-chains-dir` that fails to load stops the node at start, with the file's path and every
reason, whichever network is selected; so does a `custom-chains-dir` that does not exist. A file with a built-in
network's name (`sepolia-chain.conf`, for example) does not override the built-in: the node refuses to start with
`[ChainKeyCollision]`. Give your chain its own key, or, for development only, start with
`--chain-registry-allow-shadow`.

### Monetary Policy Parameters

| Parameter | Type | Description |
|-----------|------|-------------|
| `first-era-block-reward` | String | Initial block reward in wei |
| `era-duration` | Integer | Number of blocks per era |
| `reward-reduction-rate` | Double | Reduction rate per era (0.0-1.0) |

### Network Parameters

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `bootstrap-nodes` | Array | [] | List of enode URLs for peer discovery |
| `account-start-nonce` | String | "0" | Starting nonce for new accounts |
| `max-code-size` | String | "24576" | Maximum contract code size (EIP-170) |
| `eth-compatible-storage` | Boolean | true | Use Ethereum storage format |

## Examples

### Example 1: Simple Development Network

Perfect for local testing with all modern features enabled:

**File**: `/opt/fukuii/chains/devnet-chain.conf`
```hocon
{
  network-id = 9999
  # Chain ID 0x64 (100 in decimal) – chain IDs can be any positive integer value
  chain-id = "0x64"
  
  # All forks enabled from genesis
  frontier-block-number = "0"
  homestead-block-number = "0"
  eip150-block-number = "0"
  eip155-block-number = "0"
  eip160-block-number = "0"
  eip161-block-number = "0"
  byzantium-block-number = "0"
  constantinople-block-number = "0"
  petersburg-block-number = "0"
  istanbul-block-number = "0"
  
  # Disable ETC-specific features
  atlantis-block-number = "1000000000000000000"
  agharta-block-number = "1000000000000000000"
  phoenix-block-number = "1000000000000000000"
  magneto-block-number = "1000000000000000000"
  mystique-block-number = "1000000000000000000"
  spiral-block-number = "1000000000000000000"
  ecip1099-block-number = "1000000000000000000"
  muir-glacier-block-number = "1000000000000000000"
  berlin-block-number = "1000000000000000000"

  difficulty-bomb-pause-block-number = "0"
  difficulty-bomb-continue-block-number = "0"
  difficulty-bomb-removal-block-number = "0"

  max-code-size = "24576"
  dao = null
  account-start-nonce = "0"
  custom-genesis-file = null
  treasury-address = "0011223344556677889900112233445566778899"
  
  # Fixed 5 ETH reward, no reduction
  monetary-policy {
    first-era-block-reward = "5000000000000000000"
    first-era-reduced-block-reward = "5000000000000000000"
    first-era-constantinople-reduced-block-reward = "5000000000000000000"
    era-duration = 500000000
    reward-reduction-rate = 0
  }
  
  eth-compatible-storage = true
  
  # Single local node for development
  bootstrap-nodes = []
}
```

**Launch**:
```bash
./bin/fukuii \
  -Dfukuii.blockchains.network=devnet \
  -Dfukuii.blockchains.custom-chains-dir=/opt/fukuii/chains \
  -Dfukuii.mining.mining-enabled=true \
  -Dfukuii.mining.coinbase=0x1234567890123456789012345678901234567890
```

### Example 2: Multi-Node Consortium Network

Configuration for a permissioned consortium network:

**File**: `/opt/fukuii/chains/consortium-chain.conf`
```hocon
{
  network-id = 8888
  # Chain ID 0x50 (80 in decimal) - chain IDs can be any positive integer value (BigInt)
  chain-id = "0x50"
  
  frontier-block-number = "0"
  homestead-block-number = "0"
  eip150-block-number = "0"
  eip155-block-number = "0"
  eip160-block-number = "0"
  byzantium-block-number = "0"
  constantinople-block-number = "0"
  petersburg-block-number = "0"
  istanbul-block-number = "100000"  # Scheduled upgrade at block 100,000
  
  # Disable all other forks
  eip161-block-number = "1000000000000000000"
  atlantis-block-number = "1000000000000000000"
  agharta-block-number = "1000000000000000000"
  phoenix-block-number = "1000000000000000000"
  magneto-block-number = "1000000000000000000"
  mystique-block-number = "1000000000000000000"
  spiral-block-number = "1000000000000000000"
  ecip1099-block-number = "1000000000000000000"
  muir-glacier-block-number = "1000000000000000000"
  berlin-block-number = "1000000000000000000"

  difficulty-bomb-pause-block-number = "0"
  difficulty-bomb-continue-block-number = "0"
  difficulty-bomb-removal-block-number = "0"

  max-code-size = "24576"
  dao = null
  account-start-nonce = "0"

  # Reference genesis file with pre-allocated accounts
  custom-genesis-file = { include required("consortium-genesis.json") }
  
  treasury-address = "0011223344556677889900112233445566778899"
  
  monetary-policy {
    first-era-block-reward = "2000000000000000000"  # 2 ETH
    first-era-reduced-block-reward = "2000000000000000000"
    first-era-constantinople-reduced-block-reward = "2000000000000000000"
    era-duration = 500000000
    reward-reduction-rate = 0
  }
  
  eth-compatible-storage = true
  
  # Bootstrap nodes for consortium members
  bootstrap-nodes = [
    "enode://NODE1_PUBKEY@192.168.1.10:30303",
    "enode://NODE2_PUBKEY@192.168.1.11:30303",
    "enode://NODE3_PUBKEY@192.168.1.12:30303"
  ]
}
```

**Genesis file** `/opt/fukuii/chains/consortium-genesis.json`:
```json
{
  "difficulty": "0x20000",
  "extraData": "0x",
  "gasLimit": "0x47b760",
  "alloc": {
    "0x1234567890123456789012345678901234567890": {
      "balance": "0x200000000000000000000000000000000000000000000000000000000000000"
    },
    "0x0987654321098765432109876543210987654321": {
      "balance": "0x200000000000000000000000000000000000000000000000000000000000000"
    }
  }
}
```

### Example 3: Testnet with Scheduled Forks

Configuration for a test network with planned fork activations:

**File**: `/opt/fukuii/chains/testnet-chain.conf`
```hocon
{
  network-id = 7777
  # Chain ID 0x4D (77 in decimal) - chain IDs are BigInt and can be any positive integer value
  chain-id = "0x4D"
  
  # Progressive fork activation
  frontier-block-number = "0"
  homestead-block-number = "100"
  eip150-block-number = "500"
  eip155-block-number = "1000"
  eip160-block-number = "1000"
  byzantium-block-number = "5000"
  constantinople-block-number = "10000"
  petersburg-block-number = "10000"
  istanbul-block-number = "50000"
  
  # Future planned forks
  berlin-block-number = "100000"
  
  # Disable ETC-specific
  eip161-block-number = "1000000000000000000"
  atlantis-block-number = "1000000000000000000"
  agharta-block-number = "1000000000000000000"
  phoenix-block-number = "1000000000000000000"
  magneto-block-number = "1000000000000000000"
  mystique-block-number = "1000000000000000000"
  spiral-block-number = "1000000000000000000"
  ecip1099-block-number = "1000000000000000000"
  muir-glacier-block-number = "1000000000000000000"

  difficulty-bomb-pause-block-number = "0"
  difficulty-bomb-continue-block-number = "0"
  difficulty-bomb-removal-block-number = "0"
  
  max-code-size = "24576"
  dao = null
  account-start-nonce = "0"
  custom-genesis-file = null
  treasury-address = "0011223344556677889900112233445566778899"
  
  monetary-policy {
    first-era-block-reward = "5000000000000000000"
    first-era-reduced-block-reward = "3000000000000000000"
    first-era-constantinople-reduced-block-reward = "2000000000000000000"
    era-duration = 25000
    reward-reduction-rate = 0.2
  }
  
  eth-compatible-storage = true
  
  bootstrap-nodes = [
    "enode://TESTNET_NODE1@testnet1.example.com:30303",
    "enode://TESTNET_NODE2@testnet2.example.com:30303"
  ]
}
```

## Troubleshooting

### Configuration Not Loaded

**Problem**: Custom chain configuration is not being used.

**Solutions**:

1. Verify the chain config file name matches the pattern `<network>-chain.conf`:
   ```bash
   ls -la /opt/fukuii/chains/
   # Should show: mynetwork-chain.conf
   ```

2. Validate the directory, which lists every entry and every error:
   ```bash
   ./bin/fukuii chains validate /opt/fukuii/chains
   ```

3. Check that `custom-chains-dir` property is set correctly:
   ```bash
   ./bin/fukuii \
     -Dfukuii.blockchains.custom-chains-dir=/opt/fukuii/chains \
     -Dfukuii.blockchains.network=mynetwork
   ```

4. Verify directory permissions:
   ```bash
   ls -ld /opt/fukuii/chains
   # Should be readable by the user running Fukuii
   ```

5. Check logs for configuration loading errors:
   ```bash
   tail -f ~/.fukuii/mynetwork/logs/fukuii.log
   ```

### Network ID Mismatch

**Problem**: Node cannot connect to peers, shows network ID mismatch.

**Solution**: Ensure all nodes in your network use the same `network-id`:

```bash
# Check your node's network ID via RPC
curl -X POST --data '{"jsonrpc":"2.0","method":"net_version","params":[],"id":1}' \
  http://localhost:8546
```

### Genesis Hash Mismatch

**Problem**: Nodes reject each other due to different genesis hashes.

**Solution**: Ensure all nodes use the exact same genesis file:

1. Generate genesis on one node
2. Distribute the same genesis file to all nodes
3. Verify genesis hash matches:
   ```bash
   curl -X POST --data '{"jsonrpc":"2.0","method":"eth_getBlockByNumber","params":["0x0",false],"id":1}' \
     http://localhost:8546 | jq '.result.hash'
   ```

### Fork Configuration Errors

**Problem**: Node fails to validate blocks after a fork activation.

**Solution**:

1. Verify fork block numbers are in ascending order
2. Ensure all nodes upgrade before fork activation
3. Check that fork blocks align with network consensus:
   ```bash
   # Verify current block number
   curl -X POST --data '{"jsonrpc":"2.0","method":"eth_blockNumber","params":[],"id":1}' \
     http://localhost:8546
   ```

### Missing Bootstrap Nodes

**Problem**: Node cannot discover peers.

**Solutions**:

1. Add at least one bootstrap node to the configuration
2. Verify bootstrap nodes are reachable:
   ```bash
   # Test connection to bootstrap node
   nc -zv 192.168.1.10 30303
   ```

3. Temporarily add peer manually via admin API:
   ```bash
   curl -X POST --data '{
     "jsonrpc":"2.0",
     "method":"admin_addPeer",
     "params":["enode://PUBKEY@IP:PORT"],
     "id":1
   }' http://localhost:8546
   ```

4. Check firewall rules allow P2P traffic:
   ```bash
   # Ensure ports 30303 (TCP) and 30303 (UDP/TCP) are open
   sudo ufw allow 30303/tcp
   sudo ufw allow 30303/tcp
   sudo ufw allow 30303/udp
   ```

## Related Documentation

- [Node Configuration Runbook](node-configuration.md) - General configuration options
- [First Start Runbook](first-start.md) - Initial node setup
- [Peering Runbook](peering.md) - Network connectivity troubleshooting

## Additional Resources

- [EIP-155: Simple replay attack protection](https://eips.ethereum.org/EIPS/eip-155)
- [EIP-170: Contract code size limit](https://eips.ethereum.org/EIPS/eip-170)
- [Ethereum Fork History](https://ethereum.org/ethereum-forks/)
- [Private Networks Guide](https://geth.ethereum.org/docs/fundamentals/private-network)

---

**Document Version**: 1.0  
**Last Updated**: 2025-12-05  
**Maintainer**: Chippr Robotics LLC
