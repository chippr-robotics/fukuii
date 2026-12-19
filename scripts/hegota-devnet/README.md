# Validate fukuii on hegota-devnet-0

`check.py` sends real transactions to a fukuii node that follows hegota-devnet-0 and checks what the network does with
them (spec 033 T012, B-930). It covers EIP-8141 frame transactions, leanSPHINCS proofs, account upgrades (EIP-7851,
EIP-7702), key revocation (EIP-7851, EIP-8151), and staking and unstaking (EIP-6110, EIP-7002, EIP-7251).

## hegota-devnet-1 (B-1011)

On the `hegota-devnet-1` branch the leanSPHINCS scheme is the 160-bit one (lean-sphincs 27c690a4, ethereum/EIPs#12932):
`frames.py` signs and checks 40-byte messages under 40-byte public keys with `py-lean-pq==0.25.0`. The rest of the
devnet-1 frame format is not ported yet: variable-length claims (B-1008), the 40-byte signature hash and the dropped
`TXPARAM(0x08)` the test wallet reads (B-1009), and default-code delegation (B-1012). Until they land, `check.py frames`,
`upgrade` and `safe`, and `safe1271.py` with `contracts/` (B-992's LeanSphincsOwner is still the 144-bit scheme), do not
run against devnet-1. `preflight` and `staking` do not use leanSPHINCS. Use the `hegota-devnet-0` tooling for devnet-0.

## What a PASS means

- The transaction is sent to fukuii only. With no validators, the node builds no blocks, so inclusion shows that fukuii admitted
  the transaction and relayed it, and that another client built it into a block.
- fukuii's receipt and raw transaction equal the reference RPC's, field by field, and the state changed as expected.
- Transactions, hashes and signatures are made without fukuii's code: `rlp`, libsecp256k1, and leanVM
  (`py-lean-pq==0.25.0`, leanVM bindings-v0.25.0, the 160-bit scheme hegota-devnet-1 uses).

What it cannot show:

- A refused transaction shows the pool's rule only. An invalid transaction never reaches a block on a public devnet, so
  block-level rejection is covered by the EEST corpus.
- The public RPC answered as erigon on every call (2026-12-14); the other clients' RPCs need credentials. Agreement
  with the other clients comes from fukuii importing the blocks they build, with equal roots.
- fukuii refuses frame transactions that carry blobs (B-901). That case reports `XFAIL`, a known deviation.

## Setup

```bash
uv venv venv --python 3.12
uv pip install --python venv/bin/python "py-lean-pq==0.25.0" eth-account eth-abi coincurve rlp "eth-hash[pycryptodome]" py_ecc
```

The wallet is a JSON file outside the repository, mode 0600: `{"key": "<32 bytes hex>", "seed": "<32 bytes hex>"}`.
`key` is the funder; every other account and validator key derives from `seed`. Fund it at
<https://faucet.hegota-devnet-0.ethpandaops.io>. `$HEGOTA_HOME` (default `~/work/hegota`) holds `secrets/funder.json`
and `results/`; `--node`, `--beacon`, `--reference`, `--wallet` and `--out` override the defaults.

## Run

| Command | Needs | Time |
|---|---|---|
| `check.py preflight` | nothing | 1 min |
| `check.py frames` | 2 ETH | 5 min |
| `check.py keys` | 2 ETH | 10 min |
| `check.py stake --count 3 --extra 2` | 102.1 ETH | 2 min, then about an hour to activation |
| `check.py unstake --partial 0 --eth 1` | active for 256 epochs | 27.3 h after activation; paid about 27.3 h later |
| `check.py unstake --consolidate 1 2` | active for 256 epochs | the same |
| `check.py unstake --exit 0` | active for 256 epochs | the same |
| `check.py staking-status` | nothing | seconds |
| `check.py safe` | 3 ETH held; about 0.1 ETH spent the first time, less once the contracts are deployed | 3 min |
| `check.py safe-1271` | 3 ETH held; the owner contract and two Safes are deployed each run | 3 min |

Each run writes `results/<command>-<run id>.json` and exits 1 on a FAIL.

## Two warnings

- **An upgrade cannot be undone.** `set-delegate` and `SETSELFDELEGATE` turn an account's ECDSA key off for good. `keys`
  does this to throwaway accounts only; never point it at the funder.
- The test wallet (`WALLET_ASM` in `frames.py`) is for tests: it is not reviewed, and whoever holds its one key can
  redelegate the account.

A deposited validator misses its duties until a validator client runs its key, and loses a little balance for it.
