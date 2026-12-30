# Fukuii Codebase Map

Quick-reference for navigating the Fukuii Ethereum execution client. Designed for LLM context windows — scan this file to locate any component without searching.

## Project Root

```
fukuii/
├── README.md                    # Project overview, quick commands, running the node
├── ARCHITECTURE.md              # THIS FILE — codebase navigation map
├── CHANGELOG.md                 # Release history
├── CONTRIBUTING.md              # Contribution guidelines
├── .claude/CLAUDE.md            # Claude Code project instructions (sync bugs, test tiers, boundaries)
├── build.sbt                    # SBT build definition (Scala 3.9.0, JDK 25)
├── version.sbt                  # Release line X.Y.0; the patch is counted from git
│
├── src/                         # The node's Scala sources (sbt project `node`)
├── modules/                     # Library modules, one sbt project each (see "Modules")
├── docs/                        # Documentation (ADRs, runbooks, reports, guides)
├── ops/                         # Deployment environments (Docker, configs, dashboards)
├── ets/                         # Ethereum Test Suite (retesteth integration)
├── docker/                      # 6 Dockerfile variants
└── scripts/                     # Python helper scripts
```

## Modules (`modules/`)

**Rule: code with no dependency on the node lives in its module.** A file belongs in the node
(`src/`) only if it imports something the node owns (domain types, config, actors, storage). A
file that compiles against a module's own dependencies alone moves to that module, so there is
one copy of it and other projects can reuse it.

| Directory | sbt project | Contents | Depends on |
|-----------|-------------|----------|------------|
| `modules/bytes/` | `bytes` | Hex, `ByteString` and byte utilities | — |
| `modules/crypto/` | `crypto` | ECDSA, ECIES, secp256r1, KZG, leanSPHINCS, zkSNARK primitives | `bytes` |
| `modules/rlp/` | `rlp` | RLP encoding and decoding | `bytes` |
| `modules/scalanet/` | `scalanet` | Low-level peer networking (TCP, UDP, peer groups) | — |
| `modules/scalanet-discovery/` | `scalanetDiscovery` | Discovery v4/v5 and Kademlia on top of scalanet | `scalanet` |

Every module uses the standard sbt layout: `src/main/scala`, `src/test/scala`,
`src/test/resources`, and `src/it/scala` where a module has integration tests. Module tests
need no node fixtures; a test that needs node test helpers stays in the node's `src/test`.

Code that sits *between* two modules, or between a module and the node, stays in the node until
a module depends on the other side. Example: `crypto/ECDSASignatureImplicits` holds the RLP
codec for signatures, and `crypto` does not depend on `rlp`.

The node itself is still the root project (`src/` at the repository root). Moving it to
`modules/node` is possible later; it touches the workflow path filters, packaging mappings and
many docs, so it is a separate change. The earlier proposal to fold the modules into the node
(`docs/development/VENDORED_MODULES_INTEGRATION_PLAN.md`) is retired.

## Source Code (`src/main/scala/com/chipprbots/ethereum/`)

### Sync Pipeline — The Critical Path

```
blockchain/sync/
├── SyncController.scala              # Top-level sync orchestrator (SNAP or regular sync, then regular sync)
├── PeersClient.scala                 # Peer request routing (ETH68/69/70, SNAP)
├── BlockchainHostActor.scala         # Serves blocks/state to remote peers
├── StorageRecoveryActor.scala        # Post-SNAP storage recovery (Bug 20)
│
├── snap/                             # SNAP sync (primary sync mode)
│   ├── SNAPSyncController.scala      # SNAP state machine (2700+ lines, phases: accounts → storage → healing)
│   ├── SyncProgressMonitor.scala     # Progress display (🪱→🧠) and Prometheus metrics
│   ├── SNAPRequestTracker.scala      # Request ID tracking, timeout management
│   ├── MerkleProofVerifier.scala     # Verify SNAP proof responses
│   ├── StorageTask.scala             # Storage task definition (account hash, range, continuation)
│   ├── ChainDownloader.scala         # Parallel header/body download during SNAP
│   └── actors/
│       ├── AccountRangeCoordinator.scala     # Account download orchestration
│       ├── StorageRangeCoordinator.scala     # Storage download, tries built as it goes
│       ├── ByteCodeCoordinator.scala         # Bytecode download orchestration
│       ├── TrieNodeHealingCoordinator.scala  # Post-download trie repair
│       ├── StorageRangeWorker.scala          # Individual storage request worker
│       └── Messages.scala                    # All coordinator message types
│
├── fast/                             # Branch resolution for regular sync (package name left from fast sync, removed)
│   ├── FastSyncBranchResolverActor.scala # Finds the common ancestor with a peer's chain
│   └── FastSyncBranchResolver.scala      # Recent-block and binary search helpers
│
└── regular/                          # Regular sync (block-by-block)
    ├── RegularSync.scala             # Block import orchestrator
    ├── BlockImporter.scala           # Block execution and import
    ├── BlockFetcher.scala            # Block download from peers
    └── StateNodeFetcher.scala        # On-demand state node fetching (GetTrieNodes)
```

### Storage Layer

```
db/
├── storage/
│   ├── MptStorage.scala              # Merkle Patricia Trie storage trait
│   ├── DeferredWriteMptStorage.scala  # Deferred batch writes (~200x speedup)
│   ├── FlatSlotStorage.scala         # Flat slot storage (nothing writes it since B-1252)
│   ├── StateStorage.scala            # Block-versioned MPT (pruning modes)
│   ├── AppStateStorage.scala         # Key-value metadata (sync state, best block, checkpoints)
│   ├── EvmCodeStorage.scala          # Bytecode storage by hash
│   ├── NodeStorage.scala             # Raw MPT node storage
│   ├── Namespaces.scala              # RocksDB column families (n=nodes, c=code, d=flat slots (empty), etc.)
│   └── TransactionalKeyValueStorage.scala  # Base trait for all key-value stores
├── dataSource/
│   ├── DataSource.scala              # Abstract data source interface
│   ├── RocksDbDataSource.scala       # RocksDB implementation
│   └── EphemDataSource.scala         # In-memory (tests)
├── components/
│   ├── Storages.scala                # Storage factory (creates all storage instances)
│   └── StoragesComponent.scala       # Storage trait (declares all storage fields)
└── cache/
    └── LruCache.scala                # LRU cache for MPT nodes
```

### Network Layer

```
network/
├── NetworkPeerManagerActor.scala     # Central peer management + SNAP message routing
├── Peer.scala                        # Peer identity and state
├── PeerId.scala                      # Peer identification
├── discovery/
│   ├── PeerDiscoveryManager.scala    # DHT + DNS peer discovery
│   └── DnsDiscovery.scala            # EIP-1459 DNS ENR tree resolution
├── handshaker/                       # ETH protocol handshake (version negotiation)
├── p2p/
│   └── messages/
│       ├── ETH.scala                 # ETH protocol messages (68/69/70)
│       └── SNAP.scala                # SNAP protocol messages (GetAccountRange, GetStorageRanges, etc.)
└── rlpx/                             # RLPx encrypted transport
```

### EVM & Consensus

```
ledger/
├── BlockExecution.scala              # Block transaction execution
├── BlockPreparator.scala             # Block preparation for mining
├── InMemoryWorldStateProxy.scala     # EVM world state (account balances, storage, code)
└── StxLedger.scala                   # Signed transaction processing

consensus/
├── ConsensusAdapter.scala            # Consensus algorithm abstraction
├── pow/                              # Proof of Work (Ethash/ETChash)
│   ├── PoWMining.scala               # Mining coordinator
│   └── blocks/PoWBlockGenerator.scala
├── eip1559/                          # EIP-1559 base fee (Olympia fork)
├── validators/                       # Block/header/body validators
└── mess/                             # Modified Exponential Subjective Scoring

vm/                                   # EVM implementation (opcodes, gas, memory)
```

### JSON-RPC API

```
jsonrpc/
├── server/
│   ├── http/JsonRpcHttpServer.scala  # Pekko HTTP server
│   └── controllers/                  # RPC method handlers (eth_, net_, personal_, debug_)
├── McpService.scala                  # Model Context Protocol server (tools, resources, prompts in mcp/)
└── client/                           # JSON-RPC client (for testing)
```

### Node Bootstrap

```
nodebuilder/
├── NodeBuilder.scala                 # Main node assembly (wires all components)
└── tooling/                          # CLI argument parsing

domain/
├── Blockchain.scala                  # Blockchain operations (store/retrieve blocks)
├── BlockchainReader.scala            # Read-only blockchain access
├── BlockchainWriter.scala            # Block storage writes
└── Account.scala                     # Account state (balance, nonce, storageRoot, codeHash)

mpt/
├── MerklePatriciaTrie.scala          # Immutable MPT implementation
├── MptNode.scala                     # MPT node types (Branch, Extension, Leaf, Hash)
└── MptVisitors/                      # Trie traversal visitors (state validation, recovery)
```

## Configuration (`src/main/resources/conf/`)

```
conf/
├── base/
│   ├── fukuii.conf                   # Core defaults (network, mining, pruning)
│   ├── sync.conf                     # Sync defaults (batch sizes, timeouts, response bytes)
│   ├── pekko.conf                    # Actor system config (dispatchers, mailboxes)
│   ├── db.conf                       # RocksDB tuning
│   └── logging.conf                  # Logback levels
├── etc.conf                          # ETC mainnet overrides
├── mordor.conf                       # Mordor testnet overrides
├── eth.conf                          # ETH mainnet overrides
└── sepolia.conf                      # Sepolia testnet overrides
```

## Deployment Environments (`ops/`)

```
ops/
├── barad-dur/                        # Production: dual-node + Kong gateway + monitoring
│   ├── docker-compose.yml            # Primary (ETC) + Secondary (Mordor) + Kong + Prometheus + Grafana
│   ├── fukuii-conf-1/                # Primary node config (ETC mainnet)
│   ├── fukuii-conf-2/                # Secondary node config (Mordor testnet)
│   ├── eth/                          # ETH mainnet EL (Fukuii) + CL (Lighthouse) via Engine API
│   │   ├── docker-compose.yml        # fukuii-eth + lighthouse-eth services
│   │   └── fukuii-conf/              # ETH mainnet node config
│   ├── sepolia/                      # Sepolia EL (Fukuii) + CL (Lighthouse) via Engine API
│   │   ├── docker-compose.yml        # fukuii-sepolia + lighthouse services
│   │   └── fukuii-conf/              # Sepolia node config
│   ├── grafana/dashboards/           # Olympia Sync, Dark Lands Network, SNAP Sync, Main
│   └── prometheus/                   # Scrape configs for ETC, Mordor, and Sepolia nodes
│
├── cirith-ungol/                     # Testing: single Fukuii + Core-Geth on real network
│   ├── docker-compose.yml
│   └── conf/                         # Network-specific configs
│
├── gorgoroth/                        # Private test network: multi-client (Fukuii + Geth + Besu)
│   ├── docker-compose-*.yml          # 3-node, 6-node, mixed-client variants
│   ├── conf/                         # Private network genesis and configs
│   └── test-scripts/                 # Integration tests (consensus, mining, sync, Olympia opcodes)
│
└── tools/                            # CLI tools (deprecated, see OPS-003 ADR — use /fukuii skill)
    ├── fukuii-cli.sh                 # Unified CLI (59KB, covers all environments)
    ├── build-all-images.sh           # Multi-client Docker image builder
    ├── validate-build.sh             # CI/CD build validation
    └── check-docker.sh               # Docker prerequisite checks
```

## Documentation (`docs/`)

```
docs/
├── adr/                              # Architecture Decision Records
│   ├── consensus/                    # CON-001..004 (Ethash, checkpoints, block validation, MESS)
│   ├── infrastructure/               # INF-001..003 (Scala 3, RocksDB, CI/CD)
│   ├── operations/                   # OPS-001..003 (TUI, logging, Claude Code skills)
│   ├── protocols/                    # PROTO-001..003 (snap/1, ETH68, discovery)
│   ├── testing/                      # TEST-001..002 (Ethereum tests, SNAP testing)
│   └── vm/                           # VM-001 (EVM refactoring)
│
├── architecture/                     # System design overview, component diagrams
├── runbooks/                         # Operational procedures (22 guides)
├── troubleshooting/                  # Common issues and solutions (12 guides)
├── reports/                          # Technical reports, field reports, handoff docs
├── analysis/                         # Protocol analysis, investigation reports
├── deployment/                       # Docker, Kong, test network deployment
├── testing/                          # Test strategy, frameworks, ETC test matrix
├── development/                      # Contributing, CI/CD, repository structure
├── api/                              # JSON-RPC API reference
├── guides/                           # MESS configuration, targeted how-tos
├── specifications/                   # Technical specifications
└── examples/                         # Custom chain config template
```

## Test Structure (`src/test/`, `src/it/`)

```
src/test/                             # Unit tests (2,314 tests, ~9 min)
├── scala/com/chipprbots/ethereum/
│   ├── blockchain/sync/              # Sync controller, regular sync, SNAP coordinator tests
│   ├── ledger/                       # Block execution, world state tests
│   ├── db/storage/                   # Storage layer tests
│   ├── network/                      # P2P protocol tests
│   ├── consensus/                    # Ethash, validator tests
│   └── testing/                      # Test helpers (TestMptStorage, PeerTestHelpers, etc.)

src/it/                               # Integration tests (~30 min)
├── scala/com/chipprbots/ethereum/
│   ├── blockchain/sync/snap/         # SNAP sync integration
│   ├── ethtest/                      # Ethereum reference tests
│   └── txExecTest/                   # Transaction execution tests
```

## Key Patterns

- **Actor system**: Apache Pekko 1.1.2 — all sync coordination uses actors
- **Dispatchers**: `sync-dispatcher` for sync actors, `default-dispatcher` for HTTP/RPC
- **Storage**: RocksDB with namespace-based column families, `TransactionalKeyValueStorage` base trait
- **Sync pipeline**: SNAP (or regular sync from genesis when `do-snap-sync` is off), then regular sync at the tip. SNAP does not fall back to another mode: it goes dormant and retries on a fresh pivot
- **Storage download**: slots go straight into per-account streaming tries; no flat copy is kept
- **Bootstrap checkpoints**: Config-based trusted block references for instant pivot selection
