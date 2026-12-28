# Running a wasp-devnet-0 node

wasp-devnet-0 is the Ethereum Classic community's proof-of-work devnet for the Wasp fork: ECIP-1132 (EIP-1153, 5656,
6780, EIP-7702) with ECIP-1131's zero base fee (EIP-1559 with the base fee pinned to 0), as drafted in ECIPs PR #592.
Its parameters are published at
[etc-clients/devnets](https://github.com/etc-clients/devnets/tree/main/wasp-devnet-0); that page is authoritative. In
fukuii it exists only on the `wasp-devnet-0` branch and the `chipprbots/fukuii:wasp-devnet-0` image
([Devnet branches](../development/devnet-branches.md)). It can be reset without notice. Nothing on ETC or Mordor
changes.

Until 2026-12-28 this branch and image held a private fukuii chain of the same name (chain id 61132, Wasp at block 300).
A data directory of that chain does not carry over: see [When the devnet is reset](#when-the-devnet-is-reset).

## The chain

| | |
|---|---|
| Chain id / network id | 655271796 (`0x270ea774`) / 655271796 |
| Consensus | Ethash proof of work, Etchash epochs (ECIP-1099) from genesis |
| Genesis | 2026-12-19 00:00:00 UTC (timestamp 1797638400), difficulty 16,777,216, gas limit 8,000,000 |
| Genesis hash | `0x4ae796ad25dfc961be00469749ee356b1433acdde5d13e6b0befa019514663e8` |
| Forks at genesis | every ETC fork from Homestead through Spiral |
| **Wasp** | **block 100** |
| Stinger | not scheduled (fukuii refuses it until it matches the ECIPs PR #592 draft) |
| Fork id | `0x3e50e531` with next 100 before Wasp; `0x259dae6b` with no next from block 100 |
| Block reward | ECIP-1017: 5 ETC, less 20% every 5,000,000 blocks, as on mainnet |
| MESS | off |
| Prefunded | none: the miners receive the block rewards |
| Explorer, fork monitor | <https://explorer.wasp-devnet-0.classix.dev>, <https://forkmon.wasp-devnet-0.classix.dev> |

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
  `conf/wasp-devnet-0.conf`: discovery on, short peer blacklists, and a gas-limit target of 8,000,000 so that the
  miner holds the genesis gas limit.
- Mining is off unless `mining-enabled=true` is given; leave it out for a follower. Set `coinbase` to an address you
  hold: the block rewards go there.
- The first mined block waits for the epoch-0 DAG (about 1 GB, generated once into `ethash-dir`). Keep `ethash-dir`
  on the data volume, or a new container builds it again.
- `--network host` puts the P2P port on 30303 and JSON-RPC on `127.0.0.1:8546` of the host. JSON-RPC stays on
  loopback: binding it elsewhere needs TLS or `allow-insecure-bind` (see [TLS Operations](tls-operations.md)).

Outside Docker, the same with a distribution or the jar: `fukuii -Dfukuii.mining.mining-enabled=true ... wasp-devnet-0`.

## 2. Peering

The chain entry carries the four bootnodes that etc-clients/devnets lists; there is no DNS tree. If they change, take the
new list from `wasp-devnet-0/metadata/enodes.txt` there. To add a peer by hand, until the next restart:

```bash
curl -s -H 'content-type: application/json' localhost:8546 \
  -d '{"jsonrpc":"2.0","id":1,"method":"admin_addPeer","params":["enode://<node-id>@<ip>:30303"]}'
```

Two nodes that do not peer usually disagree on the genesis or the fork id: compare `eth_getBlockByNumber("0x0")`'s
hash with the one above.

## 3. ASIC miners

The node's stratum server (`fukuii.mining.stratum`, [Stratum](stratum.md)) serves an ASIC directly; the devnet's
Etchash epoch 0 DAG fits any ETC miner. An ASIC raises the difficulty quickly; when it leaves, the difficulty falls
back only as ETC's difficulty rule allows (a few percent a block), so a CPU miner left alone may take a long time per
block for a while.

## 4. Check the Wasp transition

- `eth_chainId` returns `0x270ea774`; `net_version` returns `655271796`.
- Blocks 0 to 99 have no `baseFeePerGas`. From block 100 every block has `baseFeePerGas` `0x0`, and type 2 and type 4
  transactions are accepted. `BASEFEE` (0x48) stays an invalid opcode (ECIP-1132 defers EIP-3198).
- `eth_config` names Wasp (block 100) as `next` before it and as `current` from it. The fork id peers exchange moves
  from `0x3e50e531` (next 100) to `0x259dae6b` at block 100; a peer on another genesis or schedule is refused at the
  handshake.
- The gas limit does not double at block 100 (ECIP-1131's elasticity is 1).

## When the devnet is reset

A reset is a new genesis and a new entry on the branch. Stop the node, remove its data volume, pull the new image and
start again.
