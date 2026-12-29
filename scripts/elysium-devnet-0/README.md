# elysium-devnet-0: genesis for core-geth

`core-geth-genesis.json` is elysium-devnet-0's genesis in core-geth's (multi-geth) JSON form. fukuii's own files are
`src/main/resources/conf/base/chains/elysium-devnet-0-chain.conf` and `elysium-devnet-0-genesis.json`; the runbook is
`docs/runbooks/elysium-devnet-0.md`.

Checked: core-geth PR #708 at `a7156e7`, `geth init core-geth-genesis.json`, writes block 0
`0x6fdb1571c64624b47778edb3e9c2906e60e87f9edf51620e035b04bbcbff3cc1` (state root
`0xb660ac393254ce9018bd0fe3b64b880d34b6d68edf9a0cf71e8ad5bd6d615b97`), the hash fukuii's entry declares
(`genesis-hash`) and `ElysiumDevnet0ChainSpec` pins. The same spec checks that the header fields and the allocation of
the two files agree.

## Field mapping (fukuii chain conf to core-geth `config`)

| fukuii | core-geth | Value |
|---|---|---|
| `chain-id` 0x96f73 / `network-id` | `chainId` / `networkId` | 618355 / 618355 |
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
| `elysium-block-number` | `mldsaPrecompileBlock` (PR #708 only) | 300 |
| ETH-only forks at 10^18 (Byzantium, Constantinople, Petersburg, Istanbul, Muir Glacier, Berlin) | absent | |

The grouping follows core-geth's `params/config_mordor.go`.

## What core-geth can follow

- **A released core-geth** has no ML-DSA precompile and does not know `mldsaPrecompileBlock`, so its fork id lacks block
  300: it cannot peer with a node at block 300 or later.
- **core-geth with PR #708** (at `a7156e7`) has the same fork id. It follows the chain past block 300 until a transaction
  calls or accesses one of the three precompiles, then forks off: it charges `250000 + 12` per word for ML-DSA-65 where EIP-8355
  has `9000 + 6`, and it has neither ML-DSA-44 nor ML-DSA-87.

go-ethereum itself cannot run this chain: it has no ECIP-1017, Etchash (ECIP-1099) or the ETC fork set.
