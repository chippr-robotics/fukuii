# wasp-devnet-0: genesis for other clients

`core-geth-genesis.json` is wasp-devnet-0's genesis in core-geth's (multi-geth) JSON form, for a core-geth node or
another client that reads that format. fukuii's own files are
`src/main/resources/conf/base/chains/wasp-devnet-0-chain.conf` and `wasp-devnet-0-genesis.json`; the runbook is
`docs/runbooks/wasp-devnet-0.md`.

Checked: core-geth v1.12.23 `geth init core-geth-genesis.json` writes block 0
`0xa50b10e17b496243b4d9b8b8b2108e082e808ef926ce2a8ce8994fda10c48cc0` (state root
`0xb660ac393254ce9018bd0fe3b64b880d34b6d68edf9a0cf71e8ad5bd6d615b97`), the hash fukuii's entry declares
(`genesis-hash`) and `WaspDevnet0ChainSpec` pins. The same spec checks that the header fields and the allocation of the
two files agree.

## The block

Header fields and the allocation are copied from fukuii's genesis unchanged. `number`, `gasUsed` and `parentHash` are
zero in both clients. fukuii's file also carries `ommersHash` (the empty-list hash), which core-geth computes itself.

## Field mapping (fukuii chain conf to core-geth `config`)

| fukuii | core-geth | Value |
|---|---|---|
| `chain-id` 0xeecc / `network-id` | `chainId` / `networkId` | 61132 / 61132 |
| `homestead-block-number` | `eip2FBlock`, `eip7FBlock` | 0 |
| `eip150-block-number` | `eip150Block` | 0 |
| `eip155-block-number` | `eip155Block` | 0 |
| `eip160-block-number` | `eip160Block` | 0 |
| `atlantis-block-number` (ECIP-1054) | `eip161FBlock`, `eip170FBlock`, `eip100FBlock`, `eip140FBlock`, `eip198FBlock`, `eip211FBlock`, `eip212FBlock`, `eip213FBlock`, `eip214FBlock`, `eip658FBlock` | 0 |
| `agharta-block-number` (ECIP-1056) | `eip145FBlock`, `eip1014FBlock`, `eip1052FBlock` | 0 |
| `phoenix-block-number` (ECIP-1088) | `eip152FBlock`, `eip1108FBlock`, `eip1344FBlock`, `eip1884FBlock`, `eip2028FBlock`, `eip2200FBlock` | 0 |
| `magneto-block-number` (ECIP-1103) | `eip2565FBlock`, `eip2718FBlock`, `eip2929FBlock`, `eip2930FBlock` | 0 |
| `mystique-block-number` (ECIP-1104) | `eip3529FBlock`, `eip3541FBlock` | 0 |
| `spiral-block-number` (ECIP-1109) | `eip3651FBlock`, `eip3855FBlock`, `eip3860FBlock`, `eip6049FBlock` | 0 |
| `ecip1099-block-number` | `ecip1099FBlock` | 0 |
| `difficulty-bomb-removal-block-number` | `disposalBlock` | 0 |
| `monetary-policy.era-duration` (ECIP-1017 from genesis) | `ecip1017FBlock` / `ecip1017EraRounds` | 0 / 10000 |
| `mess.enabled = false` | `ecbp1100FBlock` absent | off |
| `wasp-block-number` (ECIP-1132) | `eip1153FBlock`, `eip5656FBlock`, `eip6780FBlock`, `eip1559FBlock` | 300 |
| ETH-only forks at 10^18 (Byzantium, Constantinople, Petersburg, Istanbul, Muir Glacier, Berlin) | absent | |

The grouping follows core-geth's `params/config_mordor.go`.

## What core-geth cannot express

core-geth (v1.12.23, and white-b0x/core-geth `main` at 50f00770) has no Wasp. Its config has no key for:

- **EIP-7702** (type-4 transactions), which Wasp enables;
- **the pinned zero base fee** of ECIP-1131: with `eip1559FBlock` set, core-geth computes EIP-1559's base fee (1 gwei at
  the fork block, then the update rule) and burns it, where Wasp pins it to 0 and burns nothing;
- **an elasticity multiplier of 1**: core-geth doubles the gas target at the fork block.

The four Wasp keys above are set to 300 so that core-geth's fork id should agree with fukuii's (genesis checksum
`0x7ba3b4da`, next 300: core-geth gathers every non-zero fork block, here only 300; derived, not measured, as v1.12.23
reports no fork id over RPC) and a stock core-geth can peer with and follow the devnet through block 299. **From block 300 a
stock core-geth rejects the devnet's blocks** (base fee 0 where it expects 1 gwei) and forks off. A client that
implements Wasp adds its own keys for those three rules; nothing in this file stands in for them. EIP-3198 (`BASEFEE`)
is deferred by ECIP-1132, so `eip3198FBlock` is absent.

go-ethereum itself cannot run this chain: it has no ECIP-1017, Etchash (ECIP-1099) or the ETC fork set.

## check.py: the Wasp transition against a live devnet

`check.py` runs the Wasp checks (ECIP-1132, ECIP-1131) against one or two fukuii nodes over JSON-RPC. It needs Python
with `eth_account` (0.13 or later, for type 4 transactions) and `rlp` installed: run it with that environment's
interpreter (for example `venv/bin/python -I check.py`; `-I` ignores the user site, so a user-installed `eth_account` is not
seen). It reads the dev keys from `--accounts` (default `~/.local/share/fukuii-wasp-devnet-0/dev-accounts.json`, a JSON list
of objects with a `privateKey`; only that field is used) inside the script and never prints a key. `--era-length` and
`--reward` (defaults 10,000 and 5 ETC) must match the chain's `monetary-policy`.

```bash
venv/bin/python -I check.py --rpc http://127.0.0.1:18546 --rpc2 http://127.0.0.1:18547 --miner-control --out run.json
```

- `--rpc` is the node under test, which must be able to mine (`fukuii.mining.mining-enabled=true`); `--rpc2` is an
  optional second node. `--miner-control` lets the script call `miner_start` on `--rpc` once a transaction needs a block, so
  the pre-Wasp part can run with the miner stopped until the script has its transactions ready.
- On a fresh devnet (head more than 60 blocks below the fork) it runs the pre-Wasp checks first (type 2 and type 4 refused,
  the new opcodes invalid, `SELFDESTRUCT` deleting), waits until the head is `--past` (20) blocks beyond block 300, and
  then runs the post-Wasp checks. On a devnet already past Wasp the pre-Wasp checks are reported SKIP, and everything that
  can be judged afterwards still is: every header is scanned (no `baseFeePerGas` before block 300, `0x0` from it, the gas
  limit not doubled), and each transaction is judged by the rules of the block that mined it.
- Checks: peering and a common head; `eth_config` current/next and `admin_nodeInfo.activeFork` asserted against the schedule at
  the observed head; the fork id values (`0x7ba3b4da` then `0x1c8c3132`) are computed per EIP-2124 and reported as INFO (the
  nodes expose no fork id over RPC), while the evidence that the live value is right is that both peers stay connected and
  agree on a block at least 5 past block 300; a type 2 transaction (maxFee and tip 1 gwei) mining with the coinbase
  receiving reward plus the full fee (no burn) and the sender debited exactly gas times price plus value; an EIP-7702
  delegation of a throwaway account, a call through it and a transaction sent by the delegated account (the EIP-3607
  exemption); `TSTORE`/`TLOAD`, `MCOPY`, `BASEFEE` (still invalid) and `SELFDESTRUCT` (EIP-6780: a pre-existing contract
  only sweeps after Wasp, a contract destroyed in its creating transaction is deleted under both rules); ommers
  included, and whether one straddles block 300.
- Refusals before Wasp count only when the error is the fork gate's (`type N rejected` / `pool not yet in Wasp`); a pool that
  accepts the transaction gives a NOTE, not a PASS. The coinbase check uses the ECIP-1017 era reward and is NOTE if the
  coinbase also mined an uncle of the block.
- The exit status is 1 if a row FAILs; INFO, NOTE and SKIP rows are not failures.
