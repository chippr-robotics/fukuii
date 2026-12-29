# Running an elysium-devnet-0 node

elysium-devnet-0 is a private proof-of-work devnet for Elysium, Ethereum Classic's draft fork for post-quantum
signatures: the three ML-DSA verification precompiles of EIP-8355 ([specification](../specifications/ELYSIUM-MLDSA.md)).
It exists only on fukuii's `elysium-devnet-0` branch and the `chipprbots/fukuii:elysium-devnet-0` image
([Devnet branches](../development/devnet-branches.md)). It can be reset without notice. Nothing on ETC or Mordor
changes.

## The chain

| | |
|---|---|
| Chain id / network id | 618355 (`0x96f73`) / 618355 |
| Consensus | Ethash proof of work, Etchash epochs (ECIP-1099) from genesis |
| Genesis | 2026-12-29 00:00:00 UTC (timestamp 1798502400), difficulty 131072, gas limit 8,000,000 |
| Genesis hash | `0x6fdb1571c64624b47778edb3e9c2906e60e87f9edf51620e035b04bbcbff3cc1` |
| Forks at genesis | every ETC fork from Homestead through Spiral (Atlantis, Agharta, Phoenix, Magneto, Mystique, Spiral) |
| **Elysium** | **block 300**: `VERIFY_MLDSA44` at `0x12`, `VERIFY_MLDSA65` at `0x13`, `VERIFY_MLDSA87` at `0x14` |
| Wasp, Stinger | not scheduled, so Elysium is the only rule change |
| Fork id | `0x7ff5ad22` with next 300 before Elysium; `0xed13aafa` with no next from block 300 |
| Block reward | ECIP-1017: 5 ETC, less 20% every 10,000 blocks (a devnet era; mainnet's is 5,000,000) |
| MESS | off |
| Prefunded | the four dev accounts of the first wasp-devnet-0, 1,000,000 ETC each; the devnet operator holds the keys, not the repository |

The genesis in core-geth's JSON form is in
[`scripts/elysium-devnet-0/`](https://github.com/chippr-robotics/fukuii/tree/elysium-devnet-0/scripts/elysium-devnet-0),
with what core-geth can and cannot follow.

## 1. Start a node

```bash
docker run -d --name elysium-miner --network host \
  -v elysium-data:/app/data \
  chipprbots/fukuii:elysium-devnet-0 \
  -Dfukuii.mining.mining-enabled=true \
  -Dfukuii.mining.coinbase=0xYOUR_ADDRESS \
  -Dfukuii.pow.ethash-dir=/app/data/ethash \
  -Dfukuii.network.rpc.http.apis=eth,net,web3,fukuii,admin,miner,txpool \
  elysium-devnet-0
```

- The last argument selects the network; the `-D` options before it are passed to the JVM. They load
  `conf/elysium-devnet-0.conf`: discovery off, short peer blacklists, and a gas-limit target of 8,000,000 so that the
  miner holds the genesis gas limit.
- Mining is off unless `mining-enabled=true` is given; leave it out for a follower. Set `coinbase` to an address you
  hold: the block rewards go there.
- The first mined block waits for the epoch-0 DAG (about 1 GB, generated once into `ethash-dir`). Keep `ethash-dir`
  on the data volume, or a new container builds it again.
- `--network host` puts the P2P port on 30303 and JSON-RPC on `127.0.0.1:8546` of the host. JSON-RPC stays on
  loopback: binding it elsewhere needs TLS or `allow-insecure-bind` (see [TLS Operations](tls-operations.md)).

Outside Docker, the same with a distribution or the jar: `fukuii -Dfukuii.mining.mining-enabled=true ... elysium-devnet-0`.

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

## 4. Check the Elysium transition

- `eth_chainId` returns `0x96f73`; `net_version` returns `618355`.
- `eth_config` names block 300 as `next` before it and as `current` from it, where `precompiles` gains
  `VERIFY_MLDSA44`, `VERIFY_MLDSA65` and `VERIFY_MLDSA87`. `admin_nodeInfo`'s `activeFork` reads `Elysium`.
- An `eth_call` to `0x12`, `0x13` or `0x14` with no data returns `0x` before block 300 (an empty account) and 32 zero
  bytes from it (a precompile that rejects the input):

```bash
curl -s -H 'content-type: application/json' localhost:8546 -d '{"jsonrpc":"2.0","id":1,"method":"eth_call",
  "params":[{"to":"0x0000000000000000000000000000000000000013"},"latest"]}'
```

- For a valid signature, send an input from `src/test/resources/elysium/edge-cases-65.json` marked `"valid": true` as
  `data`: the answer ends in `1`.

## When the devnet is reset

A reset is a new genesis and a new entry on the branch. Stop the node, remove its data volume, pull the new image and
start again.
