# Validate fukuii on hegota-devnet-1

`check.py` sends real transactions to a fukuii node that follows hegota-devnet-1 and checks what the network does with
them (spec 033 T012, B-930; ported from devnet-0 in B-1277). It covers EIP-8141 frame transactions, leanSPHINCS proofs,
wallets and keyed accounts (EIP-7851, EIP-7702, EIP-8565), key revocation (EIP-7851, EIP-8151), post-quantum key
registration (EIP-8483), and staking and unstaking (EIP-6110, EIP-7002, EIP-7251).

The cases and their results are in `docs/testing/HEGOTA_DEVNET_1_TEST_PLAN.md`. devnet-0 has other formats: for it, use
these scripts as they were before B-1277.

## What a PASS means

- The transaction is sent to fukuii only. With no validators, the node builds no blocks, so inclusion shows that fukuii admitted
  the transaction and relayed it, and that another client built it into a block.
- fukuii's receipt and raw transaction equal the reference RPC's, field by field, and the state changed as expected.
- Transactions, hashes and signatures are made without fukuii's code: `rlp`, libsecp256k1, and leanVM
  (`py-lean-pq==0.25.0`, leanVM bindings-v0.25.0). `frames.py` and `pqreg.py` are written from the EIP texts, and
  `selfcheck` compares them with the published vectors.

What it cannot show:

- A refused transaction shows the pool's rule only. An invalid transaction never reaches a block on a public devnet, so
  block-level rejection is covered by the EEST corpus.
- The public RPC is a load balancer (`erpc`) over several clients, and an answer does not say whose it is.
- The public mempool carries one shape only: proof frames, an optional expiry frame, then one `VERIFY` frame of the
  sender that approves execution and payment. A sponsored transaction is valid in a block, but no node relays it. So
  that case checks fukuii's simulation, and that the transaction is not relayed.

## Setup

```bash
export HEGOTA_HOME=~/work/hegota
uv venv $HEGOTA_HOME/venv-hd1 --python 3.12
uv pip install --python $HEGOTA_HOME/venv-hd1/bin/python "py-lean-pq==0.25.0" eth-account eth-abi coincurve rlp "eth-hash[pycryptodome]" py_ecc
```

devnet-0 needs `py-lean-pq==0.23.0b3`, so keep its environment apart.

The wallet is a JSON file outside the repository, mode 0600: `{"key": "<32 bytes hex>", "seed": "<32 bytes hex>"}`.
`key` is the funder; every other account and validator key derives from `seed`. Fund it at
<https://faucet.hegota-devnet-1.ethpandaops.io>. `$HEGOTA_HOME` holds `secrets/funder.json` and `results/devnet-1/`.

Options go before the command. The defaults are devnet-1's:

| Option | Default |
|---|---|
| `--node` | `http://127.0.0.1:8671` |
| `--beacon` | `http://127.0.0.1:5072` |
| `--reference` | `https://rpc.hegota-devnet-1.ethpandaops.io/` |
| `--chain-id` | 702633016 |
| `--bogota` | 1798564140 (2026-12-29 17:09 UTC) |
| `--wallet`, `--out` | under `$HEGOTA_HOME` |

## Run

| Command | Needs | Time |
|---|---|---|
| `check.py selfcheck` | nothing: no node, no wallet | seconds |
| `check.py preflight --no-send` | the wallet file; reads only | 1 min |
| `check.py preflight` | the same; also sends two transactions that the pool must refuse | 1 min |
| `check.py frames` | 2 ETH held | 6 min |
| `check.py keys` | 2 ETH held | 12 min |
| `check.py pq` | 0.1 ETH held | 2 min |
| `check.py safe` | 3 ETH held | 5 min |
| `check.py safe-1271` | 3 ETH held | 4 min |
| `check.py stake --count 3 --extra 2` | 102.1 ETH, of which 102 are deposited | 2 min, then about an hour to activation |
| `check.py staking-status` | the wallet file and a beacon node, no ETH | seconds |
| `check.py unstake --partial 0 --eth 1` | active for 256 epochs | 27.3 h after activation; paid about 27.3 h later |
| `check.py unstake --consolidate 1 2` | active for 256 epochs | the same |
| `check.py unstake --exit 0` | active for 256 epochs | the same |

"Held" is what the script asks to see before it starts; it spends less. The times are estimates from devnet-0.

`frames`, `keys`, `pq` and `safe` stop before Bogota, and they stop while the node is more than 5 blocks
behind the reference; `preflight` does not check that. Each run except `selfcheck` writes `<command>-<run id>.json` to the output directory and exits 1 on a FAIL.

`pq` registers throwaway BLS keys, which the consensus layer ignores. `pq --validator N` registers validator N of this
wallet instead, once `stake` has deposited it.

`safe-1271` reads `contracts/LeanSphincsOwner.json`. `contracts/build.py` rebuilds it with a pinned solc, and
`contracts/mirror.py` checks the same algorithm in Python against `py_lean_pq`.

## Two warnings

- **An upgrade cannot be undone.** The default code's set-delegate and set-key, and `SETSELFDELEGATE`, turn an account's
  ECDSA key off for good. `keys` and `safe` do this to throwaway accounts only; never point it at the funder.
- The test wallet (`WALLET_ASM` in `frames.py`) and `LeanSphincsOwner` are for tests: they are not reviewed, and whoever
  holds the wallet's one key can redelegate the account.

A deposited validator misses its duties until a validator client runs its key, and loses a little balance for it.
