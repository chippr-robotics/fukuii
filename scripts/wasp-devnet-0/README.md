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
