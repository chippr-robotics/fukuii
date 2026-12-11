# ADR-INF-010: The Chain Registry — A Chain Is Data

**Status**: Accepted (slices 1–3 of spec 024; slices 4–6 amend this record as they land)

**Date**: 2026-12-10

**Deciders**: Chippr Robotics LLC Engineering Team (spec 024; user decisions D-3 and D-4, 2026-12-10)

## Context

Before spec 024 a chain fukuii could run was code as well as data:
- `App.knownNetworks` was a hard-coded list of launcher words;
- `utils/Config.scala` loaded `*-chain.conf` files and skipped a broken one with an ERROR line;
- an operator file with a built-in's name silently replaced the built-in;
- a bad chain file was found only when the node read it, after the datadir and the ports existed.

So adding a network whose consensus fukuii already implements took a release, and a typo could start a node on the
wrong chain.

## Decision

1. **One registry, three sources.** `chainspec/ChainRegistry` assembles every chain from:
   - the built-ins mounted by `conf/base/blockchains.conf`;
   - the managed directory, `fukuii.blockchains.managed-chains-dir`, which fukuii writes itself (Ephemery, D-4);
   - the operator directory, `fukuii.blockchains.custom-chains-dir`.

   Each entry is validated by `ChainSpecValidator`, and every error is collected rather than only the first. The schema
   is `specs/024-chain-registry/contracts/chainspec.schema.json`, and `ChainSpecSchemaSyncSpec` keeps it in step with
   the code.
2. **A key is defined once.** An operator entry that reuses a built-in key is refused (`ChainKeyCollision`) unless
   `--chain-registry-allow-shadow` (`registry.allow-shadow = true`) is given, which is for development. A managed key
   never shadows.
3. **Every entry declares its consensus** (`ethash-pow` or `engine-api`) and `sync.do-snap-sync`. The consensus fixes
   the family and the finality rule. ETH-family keys on an `ethash-pow` chain are refused, and so are ETC-only keys on
   an `engine-api` chain. A declared `genesis-hash` must match the genesis the entry builds.
4. **Fail fast.** `ConfigValidator.validate` loads the registry first, on the raw configuration, at the top of
   `Fukuii.start` and `CheckpointCli.main`. A refused entry, or a selected network the registry does not hold, exits 1
   before a datadir, a port or an actor system exists.
5. **Any registry key is a launcher word** (`App.isChainKeyCandidate`), and `App.knownNetworks` is gone. A key with no
   `conf/<key>.conf` profile runs on the default configuration with `fukuii.blockchains.network = <key>`.
6. **`fukuii chains list|validate`** prints the registry as the node would load it, without starting a node. Exit
   codes: 0 valid, 1 refused, 2 usage.
7. **Consensus-neutral by construction (GT-1).** The registry produces each `BlockchainConfig` through the unchanged
   `BlockchainConfig.fromRawConfig`. `GoldenBlockchainConfigSpec` pins every built-in's rendered config, field by
   field, against fixtures captured before the loader existed.
8. **D-3: no storage-scheme derivation.** Spec 018 made the path scheme live on every network, so the registry neither
   derives nor reports `storage-scheme`, and `chains list` has no such column.
9. **The registry is the default from slice 3.** `fukuii.blockchains.registry.enabled = false` keeps the legacy loader
   for one release; then it is removed (B-801, 0.15.0). The unit tests load through the registry too: their `test`
   chain is proof-of-work only, and the Engine API specs add the ETH timestamp forks in code (B-793).

## Consequences

- An operator adds a chain by writing `<dir>/<key>-chain.conf` and its genesis. No release is needed when the consensus
  type exists.
- A file that used to override a built-in now stops the node at start, with the fix in the message. This is the
  breaking change of slice 3.
- An Ephemery release cached before the registry fails its re-check and is fetched and rendered again.
- Since slice 4 (DC-5), `mining.protocol` and `sync.do-snap-sync` follow from the chain when a profile leaves them
  unset, and a protocol the chain does not accept stops the node at start (`[ProfileConsensusMismatch]`), as does a
  merged Engine API chain with the Engine API off (`[EngineApiNotConfigured]`). A `fukuii runtime` instance derives
  from its own chain. Hive's pre-merge runs keep `mocked` on the `hive` entry: an Engine API chain with no terminal
  total difficulty also accepts `mocked` and `pow`.
- Pending in this ADR's scope:
  - slice 5: a datadir compatibility record (DC-6) that refuses to open a datadir for another chain or an incompatible
    fork schedule.

## References

- `specs/024-chain-registry/` (spec, plan with the 2026-12-10 amendment, tasks, contracts)
- `src/main/scala/com/chipprbots/ethereum/chainspec/`
- Spec 028 (Ephemery), spec 032 (ETC timestamp forks), spec 018 (unified state layout)
