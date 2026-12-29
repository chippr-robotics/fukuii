# wasp-devnet-0

`genesis.json` is a copy of
[`wasp-devnet-0/metadata/genesis.json`](https://github.com/etc-clients/devnets/blob/main/wasp-devnet-0/metadata/genesis.json)
of etc-clients/devnets (commit 01b8c64), in the
[Ethereum Classic genesis file format](https://github.com/etc-clients#ethereum-classic-genesis-file-format) every client
is given. fukuii does not read that format yet: its own files are
`src/main/resources/conf/base/chains/wasp-devnet-0-chain.conf` and `wasp-devnet-0-genesis.json`, and
`WaspDevnet0ChainSpec` checks that they describe the same block, chain ids, era length and fork blocks as this copy. When
the published file changes, copy it here again and follow the failures. The runbook is `docs/runbooks/wasp-devnet-0.md`.

## Field mapping

| Published key | fukuii chain conf |
|---|---|
| `chainId` / `networkId` | `chain-id` / `network-id` |
| `homesteadBlock` | `homestead-block-number` |
| `gasRepriceBlock` | `eip150-block-number` |
| `dieHardBlock` | `eip155-block-number`, `eip160-block-number`, `difficulty-bomb-pause-block-number` |
| `gothamBlock` | `difficulty-bomb-continue-block-number` (ECIP-1017 has no activation key) |
| `defuseDifficultyBombBlock` | `difficulty-bomb-removal-block-number` |
| `atlantisBlock`, `aghartaBlock`, `phoenixBlock`, `magnetoBlock`, `mystiqueBlock`, `spiralBlock` | `<fork>-block-number` |
| `thanosBlock` | `ecip1099-block-number` |
| `waspBlock` | `wasp-block-number` |
| `ecip1017EraRounds` | `monetary-policy.era-duration` |

## check.py: the Wasp transition against a live devnet

`check.py` runs the Wasp checks (ECIP-1132, ECIP-1131) against one or two fukuii nodes over JSON-RPC. It needs Python
with `eth_account` (0.13 or later, for type 4 transactions) and `rlp` installed: run it with that environment's
interpreter (for example `venv/bin/python -I check.py`; `-I` ignores the user site, so a user-installed `eth_account` is not
seen). The devnet has no prefunded account: put keys of your own in the accounts file and fund the first one with coin
mined on the devnet. It reads the keys from `--accounts` (default `~/.local/share/fukuii-wasp-devnet-0/dev-accounts.json`, a JSON list
of objects with a `privateKey`; only that field is used) inside the script and never prints a key. `--era-length` and
`--reward` (defaults 5,000,000 and 5 ETC) must match the chain's `monetary-policy`.

```bash
venv/bin/python -I check.py --rpc http://127.0.0.1:18546 --rpc2 http://127.0.0.1:18547 --miner-control --out run.json
```

- `--rpc` is the node under test, which must be able to mine (`fukuii.mining.mining-enabled=true`); `--rpc2` is an
  optional second node. `--miner-control` lets the script call `miner_start` on `--rpc` once a transaction needs a block, so
  the pre-Wasp part can run with the miner stopped until the script has its transactions ready.
- On a fresh devnet (head more than 60 blocks below the fork) it runs the pre-Wasp checks first (type 2 and type 4 refused,
  the new opcodes invalid, `SELFDESTRUCT` deleting), waits until the head is `--past` (20) blocks beyond block 100, and
  then runs the post-Wasp checks. On a devnet already past Wasp the pre-Wasp checks are reported SKIP, and everything that
  can be judged afterwards still is: every header is scanned (no `baseFeePerGas` before block 100, `0x0` from it, the gas
  limit not doubled), and each transaction is judged by the rules of the block that mined it.
- Checks: peering and a common head; `eth_config` current/next and `admin_nodeInfo.activeFork` asserted against the schedule at
  the observed head; the fork id values (`0x3e50e531` then `0x259dae6b`) are computed per EIP-2124 and reported as INFO (the
  nodes expose no fork id over RPC), while the evidence that the live value is right is that both peers stay connected and
  agree on a block at least 5 past block 100; a type 2 transaction (maxFee and tip 1 gwei) mining with the coinbase
  receiving reward plus the full fee (no burn) and the sender debited exactly gas times price plus value; an EIP-7702
  delegation of a throwaway account, a call through it and a transaction sent by the delegated account (the EIP-3607
  exemption); `TSTORE`/`TLOAD`, `MCOPY`, `BASEFEE` (still invalid) and `SELFDESTRUCT` (EIP-6780: a pre-existing contract
  only sweeps after Wasp, a contract destroyed in its creating transaction is deleted under both rules); ommers
  included, and whether one straddles block 100.
- Refusals before Wasp count only when the error is the fork gate's (`type N rejected` / `pool not yet in Wasp`); a pool that
  accepts the transaction gives a NOTE, not a PASS. The coinbase check uses the ECIP-1017 era reward and is NOTE if the
  coinbase also mined an uncle of the block.
- The exit status is 1 if a row FAILs; INFO, NOTE and SKIP rows are not failures.

## transactions.py: every kind of transaction, on the community network

`transactions.py` runs the cases of the
[test plan](https://github.com/chippr-robotics/fukuii/blob/staging/docs/testing/WASP_DEVNET_0_TEST_PLAN.md): each
transaction type and fee rule, what Wasp adds to the EVM, delegation, contract limits, the older opcodes and
precompiles, and what Wasp leaves out. It needs the same Python environment as `check.py`.

```bash
venv/bin/python -I transactions.py --rpc http://127.0.0.1:18546 --preflight      # eth_call only, sends nothing
venv/bin/python -I transactions.py --rpc http://127.0.0.1:18546 --out run.json   # needs an account with about 1 ETC
```

It sends to `--rpc` only and compares every mined transaction with the network's explorer. `--only types delegation` runs
those sections. The exit code is 1 if a case fails.
