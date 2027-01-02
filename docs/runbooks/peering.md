# Peering Runbook

**Audience**: Operators managing network connectivity and peer relationships  
**Estimated Time**: 15-30 minutes  
**Prerequisites**: Running Fukuii node

## Overview

This runbook covers peer discovery, network connectivity troubleshooting, and optimization of peer relationships in Fukuii. A healthy peer network is essential for reliable blockchain synchronization and staying up-to-date with the network.

## Table of Contents

1. [Understanding Peering](#understanding-peering)
2. [Peer Discovery Process](#peer-discovery-process)
3. [Monitoring Peer Health](#monitoring-peer-health)
4. [Troubleshooting Connectivity](#troubleshooting-connectivity)
5. [Advanced Configuration](#advanced-configuration), including the [Consortium Node Allowlist](#consortium-node-allowlist)
6. [Best Practices](#best-practices)

## Understanding Peering

### Peer Types

Fukuii distinguishes between two types of peer connections:

1. **Outgoing Peers**: Connections initiated by your node
   - Default min: 20 peers
   - Default max: 50 peers
   - Your node actively seeks these connections

2. **Incoming Peers**: Connections from other nodes to yours
   - Default max: 30 peers
   - Requires open/forwarded ports
   - Indicates your node is publicly accessible

### Network Protocols

Fukuii uses two network protocols:

1. **Discovery Protocol** (UDP)
   - Port: 30303 (default)
   - Purpose: Find peers on the network
   - Protocols: Ethereum Node Discovery Protocol v4 and v5, on the same port; see
     [Discovery Protocols](#discovery-protocols)

2. **Ethereum Protocol** (TCP)
   - Port: 30303 (default)
   - Purpose: Exchange blockchain data
   - Protocol: RLPx with ETH/66 capability

### Discovery Protocols

`fukuii.network.discovery` has a switch for each protocol; the
[settings table](node-configuration.md#quick-reference-common-settings) has the defaults.

| `discv4-enabled` | `discv5-enabled` | The node looks for others over |
|---|---|---|
| `true` | `true` | both; each has its own node table, and a node found over either can be dialled |
| `true` | `false` | discv4. It still answers others over discv5 |
| `false` | `true` | discv5. discv4 is off, and the node does not answer over it |
| `false` | `false` | nothing: no discovery, and no UDP port |

With `discovery-enabled = false`, or with the [node allowlist](#consortium-node-allowlist) on, there is no discovery
and no UDP port, whatever the switches say.

- **discv4** is what the older clients speak, core-geth among them. A node learns the chain of another from its record.
- **discv5** is one network for all chains, consensus clients included. The node dials only those whose record names its
  own chain and fork (`eth` entry), so most nodes it sees are not candidates.

Bootstrap nodes (`bootstrap-nodes` of the chain configuration) can be written in two ways:

- `enode://<128 hex>@<ip>:<port>`: used by both protocols, and dialled.
- `enr:...`, a signed record: used by discv5 only, and not dialled for being listed. While discv5 is off, the log warns
  `<n> bootstrap node(s) written as enr: are not used, because discv5 is off`.

### Healthy Peer Count

- **Minimum**: 5-10 peers for basic operation
- **Typical**: 20-40 peers for stable synchronization
- **Maximum**: 80 total peers (50 outgoing + 30 incoming)

## Peer Discovery Process

### Bootstrap Process

When Fukuii starts, it follows this discovery sequence:

1. **Load Known Nodes**
   - Reads previously discovered peers from: `~/.fukuii/<network>/knownNodes.json`
   - Enabled by default with `reuse-known-nodes = true`

2. **Contact Bootstrap Nodes**
   - Asks the bootstrap nodes of the network configuration, over each protocol that is on
   - Bootstrap nodes are maintained by the ETC community

3. **Perform Kademlia Lookup**
   - Uses DHT (Distributed Hash Table) to discover more peers
   - Gradually builds routing table of network peers

4. **Establish Connections**
   - Attempts TCP connections to discovered peers
   - Performs RLPx handshake
   - Exchanges status and capabilities

   - Of its own choice, the node holds or makes at most two outgoing connections to one address (IPv4 address, IPv6
     /64), four to one network (IPv4 /24, IPv6 /48) and 16 to one IPv6 /32 at one time. When one ends, another can take
     its place. Bootstrap, static, trusted and allowlisted peers, explicit requests, remembered snap peers and
     addresses of the local network are exempt
   - The searches offer only nodes that have answered, and at most as many new ones of one address and network within
     half an hour. A node offered before can be dialled again
   - Local addresses in a DNS list are left out, unless `network.discovery.host` is a local address too

5. **Persist Known Nodes**
   - Periodically saves discovered peers to disk
   - Interval: 20 seconds (default)
   - Max persisted: 200 nodes (default)

### Configuration Parameters

Key configuration parameters (in `base.conf`):

```hocon
fukuii.network {
  discovery {
    discovery-enabled = true
    reuse-known-nodes = true
    scan-interval = 2.minutes        # Reduced network overhead
    request-timeout = 3.seconds      # More tolerant of latency
    kademlia-timeout = 10.seconds    # More time for responses
    kademlia-bucket-size = 16
  }                                  # discv4-enabled and discv5-enabled: see "Discovery Protocols" above
  
  peer {
    min-outgoing-peers = 20
    max-outgoing-peers = 50
    max-incoming-peers = 30
    connect-retry-delay = 15.seconds  # Reduced connection churn
    connect-max-retries = 2           # Fail faster, try new peers
    wait-for-handshake-timeout = 10.seconds  # More tolerant of latency
    wait-for-tcp-ack-timeout = 15.seconds    # Prevent premature failures
    update-nodes-interval = 60.seconds       # Reduced reconnection attempts
    short-blacklist-duration = 3.minutes     # Faster retry for TooManyPeers
    long-blacklist-duration = 60.minutes     # Reasonable recovery time
  }
  
  known-nodes {
    persist-interval = 20.seconds
    max-persisted-nodes = 200
  }
}

fukuii.sync {
  peers-scan-interval = 5.seconds        # Reduced overhead
  blacklist-duration = 120.seconds       # Faster retry for transient issues
  critical-blacklist-duration = 60.minutes  # Still a penalty but allows recovery
  peer-response-timeout = 45.seconds     # More tolerant of peer load
}
```

## Monitoring Peer Health

### Check Current Peer Count

Using JSON-RPC:

```bash
curl -X POST --data '{"jsonrpc":"2.0","method":"net_peerCount","params":[],"id":1}' \
  http://localhost:8546
```

Expected response:
```json
{
  "jsonrpc":"2.0",
  "id":1,
  "result":"0x14"  # Hex number, e.g., 0x14 = 20 peers
}
```

### Get Detailed Peer Information

```bash
# Needs the `admin` namespace on this endpoint (see the note below)
curl -X POST --data '{"jsonrpc":"2.0","method":"admin_peers","params":[],"id":1}' \
  http://localhost:8546
```

Note: the `admin` namespace is off by default over HTTP and WebSocket (and on over IPC), so `admin_peers` answers
`-32601 Method not found` until you opt in: `fukuii.network.rpc.http.apis = "eth,net,web3,fukuii,admin"`. Enable it
only on a loopback endpoint, or grant it to one operator's client certificate with an identity rule on an mTLS
listener ([TLS Operations](tls-operations.md#identity-rules-grant-namespaces)). `net_peerCount` needs only `net`; the other `net_*` peer methods (`net_listPeers`,
`net_connectToPeer`, `net_nodeInfo`, ...) are served with `admin` too.

### Monitor Logs for Peer Activity

```bash
tail -f ~/.fukuii/etc/logs/fukuii.log | grep -i peer
```

Key log patterns:

**Good signs:**
```
INFO  [PeerManagerActor] - Connected to peer: Peer(...)
INFO  [PeerActor] - Successfully handshaked with peer
INFO  [PeerDiscoveryManager] - Discovered X peers
```

**Warning signs:**
```
WARN  [PeerManagerActor] - Disconnected from peer: reason=...
WARN  [PeerActor] - Handshake timeout with peer
ERROR [ServerActor] - Failed to bind to port 30303
```

### Check Discovery

For each protocol, the log says once that a bootstrap node answered (`Discovery enrolled: protocol=v5 ...`), and while the
node wants peers, what it has found (`Discovery status: protocol=v5 nodes=... live=... withEth=... lookups=...`).

If no bootstrap node answers over any protocol within a minute, there is one warning for each:

```
No bootstrap node answered within 60 seconds: protocol=v5 bootnodes=[...]. Check that UDP is not blocked.
```

If the other protocol did reach one, it depends on which. With an answer over discv5 and none over discv4 it is a
warning, as these `enode://` nodes should answer discv4. Both protocols use one UDP socket, so an answer over discv5
rules out blocked UDP, the router and another program on the port. It ends with `Over v5 one did, so UDP gets through.
Check this machine's clock or time service: discv4 packets expire, and a wrong clock gets them ignored. If the clock is
right, these nodes do not answer discv4 at the moment, and there is nothing to do while peers are found.` With an answer over discv4 and none over discv5 it is an INFO line that ends with
`Over v4 one did, so these may not speak it.` The
node goes on asking. Peers from the other protocol, static nodes and DNS lists do not depend on it.

A protocol that cannot start is a warning too:

| Line | Meaning |
|---|---|
| `discv4 cannot start; discovery goes on without it` (or `discv5`) | the other protocol runs alone; the cause follows |
| `Nodes that ask over discv5 are told of no others` | discv5 is off, and the part that only answers did not start |
| `Failed to start peer discovery; ...` | no discovery at all, for one because the UDP port is taken |

The same as metrics, each with the label `protocol` (`v4`, `v5`); the
[metrics reference](../operations/metrics-reference.md) has all of them:

| Metric | Look at it when |
|---|---|
| `app_network_discovery_bootnodes_answered` | it is 0 a minute after the start: there is nobody to ask |
| `app_network_discovery_nodes_live` | it stays low: UDP answers do not arrive |
| `app_network_discovery_nodes_eth` | it is 0 while `nodes_live` is not: the nodes are of other chains |
| `app_network_discovery_rejected_total` | by `reason`, why nodes were not used |
| `app_network_discovery_dropped_total` | by `reason`, discv5 packets that were dropped |
| `app_network_discovery_remembered` | by `store`, how much discovery holds in memory |

### Check Network Connectivity

Verify your node is reachable from the internet:

```bash
# Check if discovery port is open (requires external tool)
# From another machine or online port checker:
nc -zvu <your-public-ip> 30303

# Check if P2P port is open
nc -zv <your-public-ip> 30303
```

Online port checkers:
- https://canyouseeme.org/
- https://www.yougetsignal.com/tools/open-ports/

## Troubleshooting Connectivity

### Problem: Zero or Very Few Peers

**Symptoms:**
- `net_peerCount` returns 0 or very low number (< 5)
- Logs show `No peers available`
- Sync is not progressing

**Diagnostic Steps:**

1. **Verify network connectivity**
   ```bash
   ping 8.8.8.8
   curl -I https://www.google.com
   ```

2. **Check if discovery is enabled**
   
   Verify in your configuration or logs:
   ```bash
   grep "discovery-enabled" ~/.fukuii/etc/logs/fukuii.log
   ```

3. **Check ports are not blocked**
   ```bash
   # Check locally if ports are listening
   sudo netstat -tulpn | grep -E "30303|30303"
   ```
   
   Expected output:
   ```
   udp6       0      0 :::30303              :::*                  <pid>/java
   tcp6       0      0 :::30303               :::*                  <pid>/java
   ```

4. **Check firewall rules**
   ```bash
   # Ubuntu/Debian
   sudo ufw status
   
   # RHEL/CentOS
   sudo firewall-cmd --list-all
   ```

**Solutions:**

**A. Enable discovery if disabled**

Edit your configuration to ensure:
```hocon
fukuii.network.discovery.discovery-enabled = true
```

**B. Open firewall ports**

```bash
# Ubuntu/Debian with ufw
sudo ufw allow 30303/udp
sudo ufw allow 30303/tcp

# RHEL/CentOS with firewalld
sudo firewall-cmd --permanent --add-port=30303/udp
sudo firewall-cmd --permanent --add-port=30303/tcp
sudo firewall-cmd --reload
```

**C. Configure port forwarding**

If behind NAT/router:

1. Log in to your router admin interface
2. Forward port 30303 (UDP) to your node's internal IP
3. Forward port 30303 (TCP) to your node's internal IP
4. Or enable UPnP in Fukuii config:
   ```hocon
   fukuii.network.automatic-port-forwarding = true
   ```

**D. Configure external IP detection**

The address in the node's enode URL is controlled by `fukuii.network.server-address.external-ip-detection`:

- `upnp` (default) — asks the local gateway router for its WAN address, then falls back to a local
  network interface address. No traffic leaves the LAN.
- `full` — adds a STUN probe and an HTTPS probe ahead of the local-interface fallback. Use this behind
  carrier-grade NAT (CGNAT) or when UPnP is disabled on the gateway.
- `none` — no detection at all; you must set `advertised-address` yourself.

Every detected candidate is validated as a public IPv4 address before it is advertised. If detection
fails entirely (or the mode is `none`), the enode names loopback and Fukuii logs a warning. In containers or
enterprise deployments where outbound STUN/HTTPS probing is undesirable, set the address explicitly and
skip detection:

```hocon
fukuii.network.server-address.advertised-address = "203.0.113.10"
```

Discovery gives others a signed record of this node, the same over discv4 and discv5. Its address is the first of
these that is known:

1. `fukuii.network.discovery.host`, or else `advertised-address`; nothing else counts then. A name is looked up at the
   start. One that has no address is left out with a warning
2. a public address that was detected as above, or that the node listens on
3. the address and UDP port at which other nodes see this one
4. a private address that the node listens on
5. the private address of this host at which a node of the local network sees it, until a public node answers. If there
   are several, the first one stays

For the third, at least five networks (IPv4 /24, IPv6 /24) must agree, and three quarters of those that answered in the
last 30 minutes. Only nodes that this one asked before they contacted it count. At the start it asks all its bootstrap
nodes at once and then those they name. The address is known at most 15 seconds after five networks have answered, as
that is how often the record is renewed. Mordor has ten bootstrap nodes in ten networks, and about 19 public nodes: half
of the bootstrap nodes are enough. If fewer than five networks answer within 30 minutes, the record names no address.

Another address takes over once it has been ahead like that for 15 minutes. No address does if for as long at least five
networks answer and none of them sees the old one, as behind a router that shows each node another port. With discv4
alone, the node may notice a change of address only after about 12 hours, as that is how often it asks its nodes.

What the record holds without `discovery.host` and `advertised-address`:

| Between the node and the internet | Address | UDP port | TCP port |
|---|---|---|---|
| nothing (the node listens on a public address, or others see it) | public | own | own |
| 1:1 NAT | public | own | own |
| a router that forwards both ports, as they are | public | own | own |
| a router with UPnP | public | own | own |
| a router that maps the UDP port to another one, the same for all nodes | public | the mapped one | own |
| symmetric NAT: a router that shows each node another port | none | none | own |
| symmetric NAT, and the address is detected (`external-ip-detection`) | public | own | own |
| private network without public nodes | private | own | own |

The TCP port is always the one the node listens on, so a router must forward that same port number for others to
connect, also if it maps the UDP port. Behind symmetric NAT with a forwarded TCP port, set `discovery.host`, and forward
the UDP port too. The node does not name an address without a UDP port, because go-ethereum and core-geth then drop it
from their discv4 table, while they keep a node whose record names no address.

If the record names no address, the node still finds others and connects to them. Over discv4 they keep it at the address
where it answered them, and name it to others. Over discv5 they cannot name it to others. At the DEBUG or INFO level of
`com.chipprbots.ethereum.network.discovery.DiscoveryServiceBuilder$` the log says `New node record: ...` for each change.

**E. Manually add peers**

If discovery fails, list peers in `<datadir>/static-nodes.json` (dialled at every start and kept connected):

```json
[
  "enode://pubkey@ip:port",
  "enode://pubkey@ip:port"
]
```

or add one at runtime with `admin_addPeer` (needs the `admin` namespace). `bootstrap-nodes` is a key of the chain
configuration (`conf/base/chains/<network>-chain.conf`), not of `fukuii.network`.

Find bootstrap nodes from:
- Official ETC documentation
- Community resources
- Other node operators

**F. Reset known nodes**

If `knownNodes.json` is corrupted:

```bash
# Stop Fukuii
# Backup and remove known nodes
mv ~/.fukuii/etc/knownNodes.json ~/.fukuii/etc/knownNodes.json.bak
# Restart Fukuii
```

### Problem: Peers Connecting but Quickly Disconnecting

**Symptoms:**
- Peer count fluctuates rapidly
- Logs show many disconnect messages
- Synchronization is unstable

**Common Causes:**

1. **Network incompatibility** - Your node is on a different fork/network
2. **Clock skew** - System time is incorrect
3. **Resource exhaustion** - Node is overloaded
4. **Firewall issues** - Intermittent blocking

**Diagnostic Steps:**

1. **Check system time**
   ```bash
   date
   # Should be accurate to within a few seconds
   ```
   
   Sync time if needed:
   ```bash
   sudo ntpdate pool.ntp.org
   # Or
   sudo systemctl restart systemd-timesyncd
   ```

2. **Check for network mismatch**
   
   Verify you're running the correct network:
   ```bash
   # Check logs for network ID
   grep "network" ~/.fukuii/etc/logs/fukuii.log | head -5
   ```

3. **Monitor resource usage**
   ```bash
   # Check CPU, memory, disk I/O
   top
   iostat -x 1
   ```

**Solutions:**

**A. Fix system time**
```bash
# Install NTP
sudo apt-get install ntp  # Ubuntu/Debian
sudo systemctl enable ntp
sudo systemctl start ntp
```

**B. Verify network configuration**

Ensure you're running the correct network:
```bash
./bin/fukuii etc  # For ETC mainnet
```

**C. Increase timeouts (if network latency is high)**

In your configuration (values shown are examples of increased timeouts):
```hocon
fukuii.network.peer {
  wait-for-hello-timeout = 10.seconds     # increase from default 5s
  wait-for-status-timeout = 45.seconds    # increase from default 30s
  wait-for-handshake-timeout = 15.seconds # increase from default 10s
  wait-for-tcp-ack-timeout = 20.seconds   # increase from default 15s
}
```

### Problem: Only Outgoing Peers (No Incoming)

**Symptoms:**
- All peers are outgoing connections
- `max-incoming-peers` is never reached
- Node works but is not contributing to network health

**Cause**: Your node is not publicly accessible (behind NAT without port forwarding)

**Impact**: 
- Your node works fine for syncing
- Network health suffers if many nodes are not publicly accessible
- You don't help other nodes discover the network

**Solutions:**

See "Configure port forwarding" section above. This is optional for personal nodes but recommended for public infrastructure.

### Problem: High Peer Churn

**Symptoms:**
- Constant connect/disconnect in logs
- Peer count is unstable
- Frequent "blacklisted peer" messages

**Diagnostic Steps:**

```bash
# Check for blacklist activity in logs
grep -i blacklist ~/.fukuii/etc/logs/fukuii.log | tail -20
```

**Causes:**
- Incompatible peers (wrong network, old version)
- Misbehaving peers
- Network instability

**Solutions:**

This is usually normal behavior as Fukuii filters incompatible peers. However, if excessive:

1. **Update to latest version** - May have better peer filtering
2. **Adjust peer limits** - Temporarily increase max peers to compensate:
   ```hocon
   fukuii.network.peer.max-outgoing-peers = 60
   ```

## Advanced Configuration

### Optimizing for Initial Sync

For initial synchronization, maximize peers:

```hocon
fukuii.network.peer {
  min-outgoing-peers = 30
  max-outgoing-peers = 60
}
```

After sync completes, reduce to stable values.

### Optimizing for Bandwidth Conservation

For limited bandwidth scenarios:

```hocon
fukuii.network.peer {
  min-outgoing-peers = 10
  max-outgoing-peers = 15
  max-incoming-peers = 10
}
```

### Disabling Discovery (Static Peers Only)

For private networks or when you have a fixed set of peers:

```hocon
fukuii.network {
  discovery.discovery-enabled = false
  discovery.reuse-known-nodes = false
}
```

and list the peers in `<datadir>/static-nodes.json`:

```json
[
  "enode://pubkey1@ip1:port1",
  "enode://pubkey2@ip2:port2"
]
```

(`bootstrap-nodes` is a key of the chain configuration, `conf/base/chains/<network>-chain.conf`, not of
`fukuii.network`.)

**Warning**: Only use this if you have reliable static peers. Otherwise, your node may become isolated.

Disabling discovery only stops the node looking for peers: any node that knows the address can still connect. To
refuse every node that is not a member, use the allowlist below.

### Consortium Node Allowlist

On a private or consortium network, `fukuii.network.peer.node-allowlist` admits only listed node IDs (spec 030). It
is the P2P counterpart of mutual TLS: RLPx is not TLS, but its handshake already proves that the remote side holds the
private key of its node ID, so the node checks that ID against the list.

```hocon
fukuii.network.peer.node-allowlist {
  enabled = true                       # default false
  nodes = [                            # "enode://<128 hex>@host:port" (also dialled) or a bare 128-hex id (inbound only)
    "enode://<128 hex>@192.168.1.101:30303"
  ]
  file = "/etc/fukuii/allowlist.json"  # optional; JSON array in the static-nodes.json format; needed for admin_ edits
  reload-interval = 1 minute           # how often the file is checked for changes (SHA-256 of its content)
}
```

What it does when `enabled = true`:

- **Inbound**: right after the RLPx auth handshake, before the devp2p Hello, a node whose ID is not listed is
  disconnected. **Outbound**: every dial (static nodes, known nodes, `admin_addPeer`, `admin_addTrustedPeer`,
  `net_connectToPeer`) is checked first; those methods answer an error `node <id prefix>... is not on the node
  allowlist` for an unlisted node, and the peer manager logs `Not dialling <enode>: ...` at INFO.
- **Discovery is off**: discv4, discv5 and the EIP-1459 DNS tree walk do not run and no UDP port is bound, whatever
  `network.discovery.discovery-enabled` says (the node logs a WARN saying so). Persisted known nodes are still dialled
  if they are listed. Entries with an address (`enode://...@host:port`) are dial candidates.
- **Startup check**: every node in `<datadir>/static-nodes.json` and every `bootstrap-nodes` entry of the chain
  configuration must be on the list (in `nodes` or the file), or the node refuses to start:
  `Refusing to start: static node <id prefix> is not on fukuii.network.peer.node-allowlist`. This applies under the
  `enterprise` modifier too, although that modifier otherwise ignores bootstrap nodes. An entry that does not parse
  also refuses the start. The node's own ID on the list is ignored. IDs are case-insensitive.
- At start the node logs `P2P node allowlist on: <n> node(s), reload every <interval>; discovery is off` (INFO).
  A change to the list logs `Node allowlist changed (generation <g>): <n> node(s)`, and each peer dropped by a removal
  `ALLOWLIST_REMOVED: disconnecting <id>: it is no longer on the node allowlist`.

**Editing the list without a restart.** Two ways, both needing `file`:

1. Edit the file. It is re-read every `reload-interval` when its content changes; a version that does not parse is
   refused (counted in `app_p2p_allowlist_reload_failures_total`) and the last good list stays.
2. Call the `admin_` methods below. Each call is all-or-nothing: under one lock the node re-reads the file if it changed
   on disk, applies the change, writes the file atomically (temporary file, fsync, rename), then swaps the in-memory
   list. The file is never left half-written, and a failed write changes nothing.

| Method | Params | Result |
| --- | --- | --- |
| `admin_addNodesToAllowlist` | `[["enode://<128 hex>@<host>:<port>" or "<128 hex>", ...]]`, 1 to 256 entries | `true`; listed nodes with an address become dial candidates |
| `admin_removeNodesFromAllowlist` | the same | `true`; connected peers no longer listed are disconnected |
| `admin_getNodesAllowlist` | `[]` | `{ "enabled", "file", "nodes": [ { "id", "enode", "sources" } ] }`, sorted by id; `sources` among `config`, `file`, `static`, `bootnode` |

They are in the `admin` namespace, which no HTTP or WebSocket default includes. Call them over the IPC socket (its
default serves `admin`), or over HTTP/WS for a client certificate whose identity rule grants `admin`
([TLS Operations](tls-operations.md#identity-rules-grant-namespaces)). Without `admin` the caller gets `-32601`. Each
edit is logged at INFO with the caller's rule name or transport:
`Allowlist: added <n> node(s) [<id prefix>...] by <rule name | transport>`.

```bash
IPC=$HOME/.fukuii/<network>/fukuii.ipc      # network.rpc.ipc.enabled = true
echo '{"jsonrpc":"2.0","id":1,"method":"admin_addNodesToAllowlist","params":[["enode://<128 hex>@192.168.1.102:30303"]]}' \
  | socat - UNIX-CONNECT:$IPC
echo '{"jsonrpc":"2.0","id":2,"method":"admin_getNodesAllowlist","params":[]}' | socat - UNIX-CONNECT:$IPC | jq .
echo '{"jsonrpc":"2.0","id":3,"method":"admin_removeNodesFromAllowlist","params":[["<128 hex>"]]}' \
  | socat - UNIX-CONNECT:$IPC
```

Errors (`-32000` unless noted; the message names the first offending entry):

| Case | Message |
| --- | --- |
| Allowlist off | `node allowlist is disabled (fukuii.network.peer.node-allowlist.enabled = false)` |
| No `file` configured | `node allowlist has no file; runtime edits need fukuii.network.peer.node-allowlist.file` |
| Bad entry | `-32602` `invalid enode or node id: <entry>` |
| Empty, or more than 256 entries | `-32602` `expected 1 to 256 entries` |
| Duplicate in the request | `-32602` `duplicate entry: <id prefix>` |
| Add: already in the file | `already on the allowlist: <id prefix>` |
| Remove: not listed | `not on the allowlist: <id prefix>` |
| Remove: from `nodes`, static nodes or bootnodes | `<id prefix> comes from <source> and cannot be removed at runtime` (change that source and restart) |
| File edited by hand and no longer parses | `allowlist file <path> does not parse (<reason>); fix it before editing` |
| Write or rename failed | `could not write <path>: <reason>; nothing changed` |

**Metrics** (`fukuii.metrics.enabled = true`):

| Metric | Labels | Meaning |
| --- | --- | --- |
| `app_p2p_allowlist_rejections_total` | `direction` (`inbound`, `outbound`) | Connections and dials refused |
| `app_p2p_allowlist_size` | none | Listed node IDs |
| `app_p2p_allowlist_reload_failures_total` | none | File versions that did not parse |
| `app_p2p_allowlist_edits_total` | `op` (`add`, `remove`), `result` (`ok`, `refused`, `failed`) | `admin_` edits |

An inbound rejection is logged at DEBUG per connection; watch `app_p2p_allowlist_rejections_total` rather than the
log. A sustained inbound rate means a node outside the consortium keeps trying to connect.

### Custom Discovery Settings

For specialized network environments:

```hocon
fukuii.network.discovery {
  # Increase scan frequency for faster peer discovery (not recommended for production)
  scan-interval = 1.minute  # default: 2.minutes
  
  # Adjust Kademlia parameters
  kademlia-bucket-size = 20  # default: 16
  kademlia-alpha = 5  # default: 3 (higher = more aggressive discovery)
  
  # Adjust timeouts for high-latency networks
  request-timeout = 5.seconds  # default: 3.seconds
  kademlia-timeout = 15.seconds  # default: 10.seconds
}
```

### Setting External Address

If your node has a public IP that differs from its local IP:

```hocon
fukuii.network {
  discovery {
    host = "your.public.ip.address"
  }
  
  server-address {
    interface = "0.0.0.0"  # Listen on all interfaces
  }
}
```

### Running Without a Public Address

A node behind a router that forwards nothing needs no setting. It finds others over both protocols and connects to
them; others cannot connect to it. What its record says is in the table of
[section D](#problem-zero-or-very-few-peers). To let others connect, forward the TCP and the UDP port, or use UPnP.

On a private network without public nodes, the record names the private address, and nodes of that network find each
other. Give them at least one bootstrap node of their own.

### Running a discv5 Bootnode

`conf/bootnode.conf` ([boot node mode](operating-modes.md#starting-a-boot-node)) works for both protocols. For discv5:

1. Leave `fukuii.network.discovery.discv5-enabled` on, as it is by default, so that the node looks for others too. If
   discv5 is off, it names only the nodes that contacted it.
2. Set `discovery.host` to its public address, so that its record names it from the start.
3. Open the UDP port and keep the source address of the packets (next section).
4. Keep `<datadir>/node.key`: with another key it is another node.
5. Give others its [`enode://` URL](operating-modes.md#getting-boot-node-address) as a `bootstrap-nodes` entry. discv5
   takes it as well as `enr:`, and it stays valid when the record changes.

A node with `discv4-enabled = false` that knows only this bootnode then finds the others through it.

### Source NAT and UDP Proxies

Discovery tells peers apart by the source address of their packets. A router that replaces that address (source NAT),
or a UDP proxy such as Docker's userland proxy, makes every peer look like one on the local network. Then:

- the limit of nodes for each network does not apply, as nodes on the local network are exempt from it, so one network
  can fill the node table;
- all discv5 peers share the limits meant for one network;
- no discv5 peer is passed on to others, as its record names another address than the one its packets come from.

Forward the discovery port so that the source address is kept, or run the node on the host's network. This matters most
for a bootnode.

## Best Practices

### For Home/Personal Nodes

1. **Open ports if possible** - Helps network health
2. **Use default peer limits** - Balanced for typical home connections
3. **Enable discovery** - Automatic peer management
4. **Enable UPnP** - Simplifies NAT traversal

### For Production/Infrastructure Nodes

1. **Allocate sufficient bandwidth** - 1-10 Mbps minimum
2. **Open all ports** - Be a good network citizen
3. **Monitor peer count** - Alert if < 10 peers
4. **Use static IP** - Configure external address
5. **Increase peer limits** - Handle more connections if resources allow
6. **Regular monitoring** - Check peer health daily

### For Private/Test Networks

1. **Disable public discovery** - Use static peers only
2. **Configure bootstrap or static nodes** - Point to your network's nodes
3. **Consortium networks: turn on the [node allowlist](#consortium-node-allowlist)** - Refuse every node that is not a
   member
4. **Adjust timeout values** - May need tuning for test environments
5. **Document peer topology** - Maintain list of all network nodes

### General Recommendations

1. **Keep system time accurate** - Use NTP
2. **Monitor connection quality** - Watch for high latency peers
3. **Update regularly** - New versions may improve peer management
4. **Log peer activity** - Helps diagnose issues
5. **Backup known nodes** - Can speed up recovery after restarts

## Monitoring and Alerting

### Metrics to Monitor

Set up alerts for:

```bash
# Peer count below threshold
net_peerCount < 10

# No peers for extended period
net_peerCount == 0 for > 5 minutes

# Excessive peer churn
peer_disconnect_rate > 10 per minute
```

### Using Prometheus

If metrics are enabled, query peer metrics:

```bash
# Default port 13798 (fukuii.metrics.port), bound to localhost (fukuii.metrics.interface)
curl http://localhost:13798/metrics | grep -E "peer|p2p_allowlist"
```

Example Prometheus alert:
```yaml
- alert: LowPeerCount
  expr: ethereum_peer_count < 10
  for: 5m
  annotations:
    summary: "Fukuii node has low peer count"
    description: "Node {{ $labels.instance }} has only {{ $value }} peers"
```

## Related Runbooks

- [First Start](first-start.md) - Initial node setup including network configuration
- [Log Triage](log-triage.md) - Analyzing peer-related log messages
- [Known Issues](known-issues.md) - Common networking problems

## Further Reading

- [Node Discovery Protocol v4](https://github.com/ethereum/network-specs/blob/master/discovery/discv4/discv4.md)
- [Node Discovery Protocol v5](https://github.com/ethereum/network-specs/blob/master/discovery/discv5/discv5.md)
- [RLPx Transport Protocol](https://github.com/ethereum/network-specs/blob/master/transport/rlpx.md)
- [ETH Wire Protocol](https://github.com/ethereum/network-specs/blob/master/execution/eth.md)

---

**Document Version**: 1.1  
**Last Updated**: 2025-12-01  
**Maintainer**: Chippr Robotics LLC
