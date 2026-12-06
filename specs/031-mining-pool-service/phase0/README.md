# Phase 0 kit (B-606)

What fukuii-fc used for spec 031 Phase 0, so the remaining cases can be run elsewhere from the same start. The report is
`../phase0-report.md`; its "Hand-over" section says what is left and how to run it.

| File | What it is |
|---|---|
| `p0dev-chain.conf`, `p0dev-genesis.json` | Private ETC-rules chain `p0dev`: every fork through Spiral at 0, ECIP-1099 at 0, Olympia off, chain ID `0x7937`, network 31031, genesis difficulty `0x4000000` (a few seconds a block for a ~20 MH/s GPU), no alloc. |
| `p0dev.conf` | Node config for it: built-in miner off, coinbase `0x0310…0310` (an etherbase must be set, B-648), RPC `eth,net,web3,fukuii,admin` on loopback port 8546, discovery off, regular sync. |
| `p0mine-chain.conf`, `p0mine-genesis.json`, `p0mine.conf` | The same chain at genesis difficulty `0x20000`, with the built-in CPU miner on and the `miner` namespace: blocks in seconds once the epoch-0 DAG (1 GB, ~6 min on CPU, cached in `~/.ethash`) is built. |
| `open-etc-pool-config.json` | etclabscore/open-etc-pool at `5cdbe2c`: proxy and stratum on loopback (`:8888`, `:8008`), upstream `http://127.0.0.1:8546`, share difficulty 20,000,000, API/unlocker/payouts off, Redis `127.0.0.1:6379`. `network: "mordor"` is right for the dev chain while it stays below block 30,000 (epoch 0 is the same seed and DAG under either epoch length). |
| `getwork_load.py` | P0-5: `python3 -I getwork_load.py http://localhost:8546 50 600 <node pid>` — 50 `eth_getWork`/s for 600 s; latency percentiles and node CPU per call. |
| `submit_checks.py` | P0-4: waits for a block the miner sealed, then submits its nonce with a wrong mix digest (expects `false`), its real nonce and mix (expects `true` once: a duplicate), and a random nonce (expects `false`). Needs a miner producing blocks (the built-in one on `p0mine`, or an external one). |

Replace `/path/to/p0` in the node configs with a directory of yours: the node's datadir and the chain files' directory
live under it. Start a node with `./bin/fukuii -Dconfig.file=<dist>/conf/<p0dev|p0mine>.conf` (put the `.conf` in the
distribution's `conf/` so its `include "app.conf"` resolves). Build open-etc-pool from source
(`go build -buildvcs=false`, Go 1.24, `--network host` if in a container); its published image is not public. Run Redis
on loopback with no persistence (`redis-server --bind 127.0.0.1 --save "" --appendonly no`).
