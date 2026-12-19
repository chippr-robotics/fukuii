# Running a wasp-devnet-0 miner

wasp-devnet-0 is a private proof-of-work devnet for Ethereum Classic's Wasp fork: ECIP-1132 (EIP-1153, 5656, 6780,
EIP-7702) with ECIP-1131's zero base fee (EIP-1559 with the base fee pinned to 0), as drafted in ECIPs PR #592. It
exists only on fukuii's `wasp-devnet-0` branch and the `chipprbots/fukuii:wasp-devnet-0` image
([Devnet branches](../development/devnet-branches.md)). It can be reset without notice. Nothing on ETC or Mordor
changes.

## The chain

| | |
|---|---|
| Chain id / network id | 61132 (`0xeecc`) / 61132 |
| Consensus | Ethash proof of work, Etchash epochs (ECIP-1099) from genesis |
| Genesis | 2026-12-19 00:00:00 UTC (timestamp 1797638400), difficulty 131072, gas limit 8,000,000 |
| Genesis hash | `0xa50b10e17b496243b4d9b8b8b2108e082e808ef926ce2a8ce8994fda10c48cc0` |
| Forks at genesis | every ETC fork from Homestead through Spiral (Atlantis, Agharta, Phoenix, Magneto, Mystique, Spiral) |
| **Wasp** | **block 300** |
| Stinger | not scheduled (fukuii refuses it until it matches the ECIPs PR #592 draft) |
| Fork id | `0x7ba3b4da` with next 300 before Wasp; `0x1c8c3132` with no next from block 300 |
| Block reward | ECIP-1017: 5 ETC, less 20% every 10,000 blocks (a devnet era; mainnet's is 5,000,000) |
| MESS | off |
| Prefunded | four dev accounts, 1,000,000 ETC each; the keys are held by the devnet operator, not in the repository |

The genesis in core-geth's JSON form, and how its fields map, is in
[`scripts/wasp-devnet-0/`](https://github.com/chippr-robotics/fukuii/tree/wasp-devnet-0/scripts/wasp-devnet-0). A
stock core-geth follows the chain only up to block 299: it has no Wasp.

## 1. Start a node

```bash
docker run -d --name wasp-miner --network host \
  -v wasp-data:/app/data \
  chipprbots/fukuii:wasp-devnet-0 \
  -Dfukuii.mining.mining-enabled=true \
  -Dfukuii.mining.coinbase=0xYOUR_ADDRESS \
  -Dfukuii.pow.ethash-dir=/app/data/ethash \
  -Dfukuii.network.rpc.http.apis=eth,net,web3,fukuii,admin,miner,txpool \
  wasp-devnet-0
```

- The last argument selects the network; the `-D` options before it are passed to the JVM. They load
  `conf/wasp-devnet-0.conf`: discovery off, short peer blacklists, and a gas-limit target of 8,000,000 so that the
  miner holds the genesis gas limit.
- Mining is off unless `mining-enabled=true` is given; leave it out for a follower. Set `coinbase` to an address you
  hold: the block rewards go there.
- The first mined block waits for the epoch-0 DAG (about 1 GB, generated once into `ethash-dir`). Keep `ethash-dir`
  on the data volume, or a new container builds it again.
- `--network host` puts the P2P port on 30303 and JSON-RPC on `127.0.0.1:8546` of the host. JSON-RPC stays on
  loopback: binding it elsewhere needs TLS or `allow-insecure-bind` (see [TLS Operations](tls-operations.md)).

Outside Docker, the same with a distribution or the jar: `fukuii -Dfukuii.mining.mining-enabled=true ... wasp-devnet-0`.

## 2. Peering

There are no bootnodes and no DNS tree. Wire the nodes to each other once both are up. On node A:

```bash
curl -s -H 'content-type: application/json' localhost:8546 \
  -d '{"jsonrpc":"2.0","id":1,"method":"admin_nodeInfo","params":[]}' | jq -r .result.enode
```

On node B, with A's enode (its host part set to an address B can reach):

```bash
curl -s -H 'content-type: application/json' localhost:8546 \
  -d '{"jsonrpc":"2.0","id":1,"method":"admin_addPeer","params":["enode://<A-node-id>@<A-ip>:30303"]}'
```

`admin_addPeer` lasts until the node restarts: run it again after a restart of either node.

Two nodes that do not peer usually disagree on the genesis or the fork id: compare `eth_getBlockByNumber("0x0")`'s
hash with the one above.

## 3. ASIC miners

The node's stratum server (`fukuii.mining.stratum`, [Stratum](stratum.md)) serves an ASIC directly; the devnet's
Etchash epoch 0 DAG fits any ETC miner. An ASIC raises the difficulty quickly; when it leaves, the difficulty falls
back only as ETC's difficulty rule allows (a few percent a block), so a CPU miner left alone may take a long time per
block for a while.

## 4. Check the Wasp transition

- `eth_chainId` returns `0xeecc`; `net_version` returns `61132`.
- Blocks 0 to 299 have no `baseFeePerGas`. From block 300 every block has `baseFeePerGas` `0x0`, and type 2 and type 4
  transactions are accepted. `BASEFEE` (0x48) stays an invalid opcode (ECIP-1132 defers EIP-3198).
- `eth_config` names Wasp (block 300) as `next` before it and as `current` from it. The fork id peers exchange moves
  from `0x7ba3b4da` (next 300) to `0x1c8c3132` at block 300; a peer on another genesis or schedule is refused at the
  handshake.
- The gas limit does not double at block 300 (ECIP-1131's elasticity is 1).

## When the devnet is reset

A reset is a new genesis and a new entry on the branch. Stop the node, remove its data volume, pull the new image and
start again.
