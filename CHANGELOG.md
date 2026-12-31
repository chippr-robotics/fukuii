# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.0.1] - 2026-12-31

### Fixed
- **The node gives memory that it has freed back to the system (B-1291).** Memory freed by native code (RocksDB, the
  crypto libraries) stayed with glibc, so a node's size grew by hundreds of megabytes over its limits, and a container
  could be killed for it. The images, the Linux launcher and the `ops/` scripts now set
  `-XX:TrimNativeHeapInterval=300000`: every 5 minutes. If you start the jar yourself, add the option. The Docker guide's
  bootnode example and its compose file limit the container to 6 GB instead of 4.
- **The image's health check recognises a node that is started as `java -jar` (B-1294).** It looked for the main class in the
  command line only, so a container with `java` as its entrypoint was reported as "not running" while it ran.
- **A node that is catching up behind its consensus client keeps its state (B-1299).** After about 13 minutes of
  catching up, a node decided that it could not follow the chain, though it was importing the blocks it was behind by.
  An archive then said that it waits for its operator (`[STATE-HOLD]`) until it reached the head; any other node deleted
  its state and synced it again from the network. The same could happen at once after a day or more of catching up, and
  just as the node closed the gap. A node now keeps its state as long as its import brings it nearer to the consensus
  client's chain, and while it has no peers. One that has peers and still makes no progress for about 13 minutes syncs
  its state again, as before.
- The log line `import backpressure: ... pausing header fetch` is at DEBUG: it is normal while the import is behind.

## [1.0.0] - 2026-12-28

### Security
- **Private key files are their owner's alone, and a key file is checked before it is used (B-1126).**
  - **File permissions.** `node.key`, the keystore directory and every keystore file are created for their owner only
    (0600 and 0700, as go-ethereum does). They were written with the process's default permissions, so on a host with
    the usual umask every local user could read the node's private key and the encrypted account keys. At start the
    node also takes group and other access away from a `node.key` or keystore file that has it, and logs the change;
    it leaves a symbolic link's target alone and says so. A filesystem without POSIX permissions (Windows) gets one
    warning instead. These lines are logged at the default log level. A process that read the keystore through its
    group's permissions (a backup job under another user) loses that access: give it the files' owner instead.
  - **No half-written key.** A new key file is written and synced under a temporary name and then put in place, and a
    passphrase change replaces the file in one step. `personal_changePassphrase` used to truncate the only copy of
    the key and write it again. The replacement is a new file owned by the node's user, so a passphrase change fails
    on a key file that is itself a bind mount (mount the keystore directory instead).
  - **Keystore version.** A key file whose `version` is not 3 is refused. The field was read and never checked, so a
    file of another version was parsed as if it were version 3.
  - **Key and address must match.** Unlocking an account, and changing its passphrase, now fail when the file's key is
    not the key of the address the file names. Such a file used to unlock, and the node then signed for the named
    address with another account's key.
  - **Secrets off the command line.** `fukuii cli derive-address` and `encrypt-key` read the private key from
    `--key-file <path>`, and `encrypt-key` reads the passphrase from `--passphrase-file <path>`; `-` means standard
    input. An argument is visible in the shell history and, while the command runs, in the process list. An empty
    passphrase file is refused rather than read as "no passphrase", and a usage error no longer repeats the argument
    it could not place, which is often the key.

### Breaking
- **The unified state layout is the only layout: an existing node must sync again (spec 018 C8a, B-069).** SNAP, block
  execution and serving read and write one set of rows, keyed by trie position, on every network. There is no
  conversion and no fallback. This is a one-time requirement of 1.0.0: later releases will not ask for a resync.
  - **A data directory from 0.16.x or earlier is refused at start**, and nothing in it is changed. Move or delete its
    `rocksdb` directory and start again: the node syncs from the beginning (SNAP, a version 2 checkpoint archive, or
    block import). Keep the node key and the keystore; they are not in that directory.
  - **`fukuii.sync.snap-sync.storage-scheme` is removed.** A configuration that sets it, to any value, is refused at
    start with a message that names the key. Delete the line.
  - **`fukuii.state.path-live = false` is refused at start.** The key is shipped no more: `true` is ignored, with a
    warning. Do not set it.
  - **`fukuii.pruning.mode = "inmemory"` is refused at start**, with the keys above. Use `basic` (the default) or
    `archive`.
  - **A deep reorg on a proof-of-work chain makes a non-archive node sync its state again.** The node keeps the
    changeset records of the last `state.retention.without-finality` blocks (512 by default, about two hours of ETC).
    A reorg deeper than that cannot be followed in place: the node syncs its state again.

### Changed
- **`engine_getPayloadBodiesByRangeV1` and `V2` refuse more than 1,024 blocks** with `-38004 Too large request`, as
  go-ethereum does. They used to answer the first 1,024.
- **SNAP header download: several ranges in flight (B-522).** The chain downloader asked for one range of headers at a
  time, so the header download from genesis ran at one round trip per 1,024 headers and outlasted the state download
  on ETC mainnet (state ready at 133 min, headers at 206). It now keeps up to
  `sync.chain-download-header-window` ranges outstanding (default 8, within the existing request budgets),
  each asked of another peer. A response that arrives before the ranges below it is held in memory and stored when
  the cursor reaches it; headers are still checked and stored in order, each against its stored parent, with the same
  seal sampling and the same blame. The range right above the cursor is asked of a second peer when it has had no
  answer for 2 s. `chain-download-header-window = 1` restores one range at a time. The request budgets
  (`snap-sync.chain-download-max-concurrent-requests = 2` during state sync) are unchanged; once bodies and receipts are
  fetched too, headers take at most half the budget.
- **The Semgrep check reports on every pull request (spec 037 T024).** `sast.yml` had a `paths:` filter, so making
  `SAST (Semgrep)` required would have blocked every docs-only PR on a check that never starts. It now starts on every
  PR and skips its jobs when nothing they read changed; if that detection fails, the jobs run.
- **JSON-RPC batches have go-ethereum's limits.** On the public HTTP port a batch may have at most 1,000 requests
  (`network.rpc.http.batch-request-limit`) and 25 MB of answers (`network.rpc.http.batch-response-max-size`); on the
  Engine API port, 2,000 requests and 250 MB. A batch with more requests is answered with one error, `-32600 batch too
  large`; once its answers pass the size, the calls left are answered `-32003 response too large`. The Engine API now
  runs a batch's calls one after another, for at most 29 s. Set a limit to 0 on the public port to remove it.
- **Performance: the offline chain import executes on one EVM thread and computes senders and seals ahead (B-1092).**
  `fukuii <network> import` and `admin_importChain` (`ChainImporter.importChainFileStrict`) now run the whole file on
  one 16 MiB-stack EVM thread (B-1054), so a block's transactions no longer hop to an EVM thread one by one; the
  v0.16.0 profile had the import thread parked in that hop for 34% of its time. The import reads up to 256 blocks,
  32 MiB or 50,000 transactions of the file ahead of the block it imports, and has their senders (B-1050), and their
  Ethash seals where the node checks them (B-1049), computed on the verification pool meanwhile, as regular sync does.
  Blocks are still imported one at a time, in file order, under the same locks, with the same checks, results, error
  text and stored bytes; a file's undecodable block, gap or truncation is met at the same block as before, and
  whatever was computed ahead for a block that is not imported is released. No consensus change.
- **The offline chain import buffers its database writes (B-1128).** `fukuii <network> import` merges the writes of
  many blocks in memory and writes them as one atomic batch, at 256 MiB (at most -Xmx / 8) or after 5 minutes, instead
  of writing every block's state rows and pruning writes as it goes. What is stored is the same, byte for byte, and the
  database on disk is always at a point the import passed through: a crash costs the blocks since the last flush, and
  each flush logs the block that is now durable. A running node still writes every block as it is imported. Keys:
  `fukuii.db.write-back-buffer.enabled`, `max-bytes`, `max-age`; metrics `db.write_back.*`.
- **The unified state layout keeps the trie nodes it has verified in memory**. A read
  of a node this process already read from its row skips the RocksDB read, the keccak check and the decode. Stretches of
  random account lookups, such as ETH mainnet's 2016 EXTCODESIZE blocks, no longer read the account trie's top levels
  from RocksDB on every lookup. Every row that a block commit, head move or repair writes is evicted before the write,
  so the cache only answers with the row that is on disk. The audit, the recovery scans and repairs still read the rows
  directly. The size is `state-read-caches.path-node-cache-bytes`: 512 MiB by default, at most 12.5% of the heap unless
  set. 40% of it is kept for the top five levels of the account trie, decoded; deeper nodes are kept as their row's
  bytes. Its metrics are `db.state.node-cache.*`.
- **Faster account reads on the unified state layout**. The read path's maps hash
  their keys as arrays with a mixing hash instead of as byte sequences, a block's own trie nodes are decoded once, and
  the node cache keeps deeper nodes as their row's bytes, so it holds ETH mainnet's account trie to depth 6 through the
  2016 EXTCODESIZE blocks on a 4 GB heap. No stored byte and no state root changes.
- **The offline chain import leaves out undo records no reorganisation can reach (B-1145).** On the unified state layout
  `fukuii <network> import` reads its files' last block first and writes no changeset
  record for a block that will be below the retention floor when it ends. On state-heavy blocks those records were most
  of what the import wrote. A finished import leaves the same database as before.
  - An import that stops early leaves a head that cannot be moved back, and a node now refuses to start on it: run an
    interrupted import again, give one that stopped at a bad block a corrected or longer file, or sync again. `fukuii.state.import.accept-incomplete = true` starts the node anyway.
  - `fukuii.state.import.skip-changeset-records = false` writes every record, as before. `admin_importChain` and
    synced blocks always do. An archive leaves records out below the depth it keeps them for (B-1149).
- **The records behind a reorganisation have a new, smaller format, and the database has a format number (B-1145).** A
  block's record now holds what was there before the block and a checksum of what the block left; what the block left
  is itself written only when a reorganisation takes the block back.
  - A data directory with the unified state layout of a build before 1.0.0 (`state.layout = path-live-1`) is refused:
    1.0.0 needs one sync from the beginning.
  - A damaged record of what a block left costs the execution of blocks again, not a new sync of the state. With a
    consensus client, a branch with more than `fukuii.state.recovery.max-blocks` such blocks still needs one. On proof
    of work there is no such limit: the node executes every block of its old chain whose record cannot be used, as deep
    as the reorganisation went.
  - After a fork choice is answered INVALID, the head is the last one the consensus client was answered VALID for since
    the node started, if there is one, also when the node had gone part of the way up the invalid branch.
  - A fork choice back to a branch longer than `fukuii.state.recovery.max-blocks`, to a block the branch got since the
    node left it, is followed: the node goes back by its records and executes only the new blocks. It used to be refused
    as too long.
  - The database carries `db.format = 1`. A build refuses a database of a higher number. From 1.0.0 on, a release that
    changes a stored format reads the earlier ones and upgrades the database in place.
- **The EVM interpreter builds no new frame state for instructions that only change the stack (B-1164, spec 039).**
  Arithmetic, comparison, bitwise, PUSH, DUP, SWAP, POP, JUMPDEST and taken jumps now advance the program counter and
  gas in place; every other instruction and every halt is unchanged. No consensus rule changes: 5,959 recorded
  per-step and final-state digests across eleven ETC eras and four ETH forks are identical before and after. On hive's
  `loopMul_d2g0v0_Cancun` (544 Mgas in one transaction) a 4-core machine went from about 7 s a run (medians 6.6 to 7.7 s) to
  about 4.5 s (4.1 to 4.7 s); a call-heavy transaction is no faster.
- **Constant instruction costs are read from a table (B-1164, spec 039).** The 108 to 110 EVM instructions that only
  touch the stack and always cost the same (arithmetic, comparisons, PUSH, DUP, SWAP, POP, JUMPDEST and the
  environment reads) now take their cost as a 64-bit value from a table built once per fork configuration, instead
  of computing it as an arbitrary-precision number on every step. Costs with a variable part, and every out-of-gas
  outcome, run as before. No consensus rule changes: 6,070 recorded per-step and final-state digests across eleven
  ETC eras and four ETH forks are identical before and after. On hive's `loopMul_d2g0v0_Cancun` (544 Mgas in one
  transaction) a 4-core machine went from about 3.2 s a run (medians 3.2 to 3.4 s) to about 2.6 s (2.6 to 2.7 s);
  a call-heavy transaction is no faster.
- **An EVM frame's gas is a 64-bit integer (B-1164, spec 039).** Gas left in a frame was an arbitrary-precision
  number updated on every instruction; it is now a signed 64-bit field, while every cost is computed as before. No
  consensus rule changes: 6,012 recorded per-step and final-state digests across eleven ETC eras and four ETH forks
  are identical before and after, including calls made with 2^63 − 1 gas and halts that leave gas below zero.
  On hive's `loopMul_d2g0v0_Cancun` (544 Mgas in one transaction) a 4-core machine went from about 4.2 s a run
  (medians 4.2 to 4.4 s) to about 3.2 s (3.2 to 3.3 s); a call-heavy transaction is no faster.
- **An RPC call runs with at most 2^63−1 gas (B-1164, spec 039).** With `network.rpc.gas-cap = 0`, a `gas` argument (or,
  for `eth_estimateGas`, an overridden block gas limit) above 2^63−1 is now lowered to 2^63−1, where go-ethereum passes
  it through: the GAS opcode, traces, the gas × price balance check and error texts see the lower figure. Every other
  input, and any node with a gas cap set (the default is 50,000,000), is unaffected.
- **The EVM interpreter no longer tells tracers and debug logs of each instruction when none is set.** A call frame
  with no tracer, with the interpreter's TRACE log off and with no `DebugTrace` for its block runs a loop that only
  fetches, looks up and executes. Block import, mining and `eth_call` take it; `debug_trace*`, `trace_*` and
  `eth_createAccessList` are unchanged. No consensus rule changes. On hive's `loopMul_d2g0v0_Cancun` (544 Mgas in one
  transaction) a 4-core machine went from about 10.0 s to between 6.8 and 7.8 s a run (54 to about 70–80 Mgas/s).
- **A block the consensus client delivered is usually no longer executed a second time (B-1243).** A peer's copy of a
  block whose payload `engine_newPayload` has already executed waits for the fork choice instead of being executed again.
  A block that is one step behind the batch is also fetched again with that batch, not from 64 blocks back.
  - Known limit (B-1262): a copy that arrives while the fork choice is moving the head onto that block is still
    executed again beside it: 32 of 526 blocks on a Sepolia node. The result is the same; it costs CPU time.
- **Faster SNAP account download (B-1244, B-1245).** The trie nodes of an account chunk are written as one database batch
  instead of one write each, and a peer that has answered a request for contract code gets its next one at once instead
  of up to a second later.
- **The SNAP header download checks its proof-of-work seals on several threads, and builds Ethash caches ahead
  (B-1246).** Both ran on the download's own thread. The sampled seals of a response are now computed on the block
  verification pool (one thread fewer than the processors), as block import has done since 0.16.0. The light cache of
  the next epoch is built on a thread of its own while the headers of the current one are stored, at the cost of one
  more cache in memory: about 53 MiB at Mordor's head, 70 MiB at ETC's. The same seals are checked with the same
  outcome: the first header that fails is refused, for the same reason. Chains without proof of work are unchanged.
- **SNAP sync no longer stores contract storage twice (B-1252).** The storage download wrote every slot into the storage
  tries and again into a flat copy (column family `d`) that nothing in the node reads. The flat copy was 19% of all
  bytes written in a Sepolia sync and 25% on Hoodi. It is no longer written. The column family stays, empty on a new
  datadir, the database format does not change, and no resync is needed. Rows an earlier version left in a datadir stay
  until its state is cleared. With `deferred-merkleization = true`, which is not the default, the storage download now
  stores no slots at all: as before, healing or block execution fetches the storage tries.
- **Faster block execution: a transaction saves only the contract storage it changed (B-1257).** After every transaction
  the storage of each contract the block had touched so far was saved again, so the cost grew with the square of the
  block. On a Sepolia node following the head, the median block went from 2.24 s to 1.25 s and the 95th percentile from
  4.31 s to 1.98 s, together with B-1243. No state root, receipt or stored byte changes.
- **MCP tools, resources and prompts follow the node's chain (B-1258).** An Ethereum node no longer lists mining,
  stratum and ETC emission tools. `get_fork_schedule` replaces `get_etc_forks` and covers every chain, timestamp forks
  included; `check_chain_links` replaces `detect_reorg`, which could not detect a reorganization. `get_transaction`,
  `get_block` and `mcp_peer_list` say more, `get_etc_emission` uses the chain's own era length, the prompts name the
  tools to call, and `fukuii://chain/forks` is new. The JSON resources changed some fields: see `docs/MCP.md`.
- **SNAP sync is on by default on Ethereum mainnet, Sepolia, Hoodi and Platåberget (B-1264).** A fresh node there
  downloads a recent state and then follows the chain, as on Ethereum Classic and Mordor. Before, it executed every
  block from genesis unless `fukuii.sync.do-snap-sync = true` was set. A node that already holds the state of its
  chain goes on as before. **An archive node (`pruning.mode = "archive"`) now gets its history from the block its sync
  ends at, unless it sets `fukuii.sync.do-snap-sync = false`. Set that before the first start:** a first start with
  SNAP on clears the genesis state, even before a consensus client connects, and the data directory then has to be
  deleted to sync from genesis. Ephemery, Gorgoroth and custom chains keep their own default.

### Added
- **Ethereum mainnet schedules Amsterdam (Glamsterdam) (B-1089).** `eth-chain.conf` sets
  `amsterdam-timestamp = 1800974423` (2027-01-26 14:40:23 UTC, Gloas epoch 505600), the value in eth-clients/mainnet,
  consensus-specs and Besu 26.12.1. From that time a mainnet node runs the Amsterdam rules and advertises fork id
  `0xb58019c7` (next 0); before it, BPO2 heads advertise `0x07c9462e` with next `1800974423`. Blob parameters stay at
  BPO2's 14 / 21 / 11684671. A mainnet node must run this release before the activation time: 0.16.0 and older stop
  following the chain at the first Amsterdam block. On mainnet, `debug_*`
  and `trace_*` replays of pre-Prague blocks no longer drop transactions below EIP-7623's calldata floor.
- **ETH mainnet peer discovery over DNS (B-1100).** The `eth` chain now walks the Ethereum Foundation's signed node tree,
  `all.mainnet.ethdisco.net`, as Sepolia and Hoodi already did, and ships all four of go-ethereum's mainnet enode
  bootnodes instead of two.
- **Installers on every release: a `.deb` for Ubuntu and an `.msi` for Windows (B-1112).** Each GitHub release now
  carries `fukuii_<version>_all.deb` (`sudo apt install ./fukuii_<version>_all.deb`; the PPA's package, for Ubuntu
  24.04 and 22.04) and `fukuii-<version>-windows-x64.msi`, which installs fukuii with a Java 25 runtime of its own,
  puts `fukuii` on the PATH and adds a Start menu entry. The release workflow builds both and installs, runs and
  removes each before the release is published. The `.msi` is not code-signed yet.
- **An archive node answers for the state of every block again, at any depth (B-1149).** With
  `pruning.mode = "archive"` each block now also stores what every trie node it changed held before, by trie position
  and block number, in two new column families (`y`, `z`), and `eth_getBalance`, `eth_getStorageAt`, `eth_getCode`,
  `eth_getProof`, `eth_call`, traces, GraphQL and every other state read at an older block are answered from them. A
  read costs one seek for each trie node on its way, however far behind the head the block is, and every node is checked
  against its hash. `state.archive.view-reach` no longer bounds reads. At most `state.archive.max-history-reads`
  requests (64) read the history at once; one more is refused with -32005, to be asked again.
  - The history begins at the genesis, at the block a sync handed off at, or, on a data directory that was no archive,
    at its head on the first start as one. A state read of an earlier block is refused (-32000), and the message names
    the block the history begins at. Traces begin one block later, since a block is traced on its parent's state.
  - A read by block number whose block is replaced by a reorganisation meanwhile is answered with the block that took
    its place, and one made while the head is being moved is refused with -32005 and no longer as not held.
  - `eth_getProof` and `eth_getStorageValues` take at most 1,024 storage slots in one request, as in
    go-ethereum (-32602 and -38026 above it).
  - New metrics: `app_db_state_history_rows`, `_bytes`, `_seeks`, `_live`, `_faults` (by `kind`) and `_first`.
  - The storage of a destroyed contract is no longer deleted by an archive, and its block can be reorganised whatever
    the size of that storage.
  - **A data directory with a history is refused under `pruning.mode = "basic"`.** To give the history up for good, start
    once with `fukuii.state.archive.drop-history = true`. Storage rows of contracts destroyed meanwhile stay on disk.
  - Both families exist in every 1.0.0 database and stay empty under `basic`, which stores what it stored before.
  - **An archive keeps the changeset records of its last 65,536 blocks** (`state.archive.record-blocks`, 512 to 65,536),
    and no longer of every block; with a finalized block, those down to it and 16 further, at least 64. They bound how
    far back its head can be moved, and old states do not need them. An archive that has more
    drops them, at most 1,024 heights with each block, and the offline import writes none that would be dropped.
  - **A heavier proof-of-work branch of more than 512 blocks is followed by itself**, on an archive and on a `basic`
    node, where it leaves the chain within the node's records: its headers are checked first, seals included, and its
    blocks are fetched only if they outweigh the head. New setting `sync.max-deep-branch-bytes`, 128 MiB: the most that
    the branch and the node's own blocks above the fork may take. Above it an archive stops and waits, and a `basic`
    node syncs again, as both did at 512 blocks. 0 turns it off. The node imports nothing else from its peers while the
    blocks are fetched. An archive also stops at a heavier branch that takes more than 8,192 headers to outweigh its
    head; it reads up to 73,728 to know. New metrics: `app_regularsync_deepbranch_headers_gauge`, `_bytes_gauge`,
    `_blocks_missing_gauge`, `_fetches_total` and `_headerfetches_total` (by `ended`), and `_undecided_total`, to alert
    on: a branch that goes on past what this node weighs, and may be the heavier. Nothing stops for it.
  - **An archive that cannot follow its chain stops and waits for its operator.** Where a `basic` node clears its state
    and syncs again, it keeps its head, state and history, stops sealing and handing out work, and reports why at
    `[STATE-HOLD]` in the log, in `eth_syncing`, in the health and readiness endpoints and in
    `app_db_state_archive_held`; a consensus client is answered SYNCING, and `eth_syncing` on the Engine API port goes
    on answering a sync object. `eth_submitWork` answers false and stratum jobs are withdrawn. The hold outlasts a
    restart and ends by itself when the chain is followed again. Where the branch was refused for its size alone, the
    log gives the setting with which it is followed and the history kept. `state.archive.allow-clear`, set to the block hash the log names, permits one
    clear for that chain.
  - The admin health body of an `ingest` node has a new field, `syncStopped`; and `/readiness` and
    `/healthcheck` of the JSON-RPC port fail with the reason when the sync has stopped, where `syncStatus` said `SYNCED`.
    `/health` still answers 200: use that one for liveness, since a restart ends no stop.
  - A reorganisation deeper than about 1,056 blocks whose branch then failed could leave the head at the fork: the move
    back up to the old head was refused. It is made now.
- **The MCP server speaks the stateless 2026-07-28 revision (B-1259).** A client of that revision connects without a
  handshake: each request carries its revision and capabilities, `server/discover` says what the node speaks, and over
  HTTP the `Mcp-Method` and `Mcp-Name` headers are checked against the body. Clients of the earlier revisions are served
  as before, on the same `/mcp` endpoint and IPC socket.
- **MCP tools for contracts, logs, fees and the transaction pool (B-1260).** `call_contract` and `get_logs` take a
  Solidity signature and encode and decode for the caller; `estimate_gas`, `get_gas_price` and `get_txpool` complete
  them, and `get_transaction` also finds a transaction that waits in the pool. All are read-only, and are granted with
  the `mcp` namespace.
- **State healing shows which contracts it fetches storage nodes for.** Once a minute, while nodes are being healed, a
  `[HEAL-OWNERS]` log line lists the 20 contracts with the most healed storage nodes so far. A contract the download
  left behind stands out there.

### Deprecated
- **Secrets as `fukuii cli` arguments (B-1126).** A private key as the argument of `derive-address` or
  `encrypt-key`, a passphrase in `encrypt-key --passphrase`, and `generate-allocs --key` still work and now print a
  warning on standard error. Use `--key-file`, `--passphrase-file` and `generate-allocs --address`.

### Removed
- **SNAP sync no longer copies the state into a hash-keyed store, and has no hash-keyed mode (spec 018 C8a, B-069).**
  The publish at the end of a SNAP sync (`PathToHashExporter`) and `StorageScheme` are deleted. SNAP writes the trie
  rows by position on every network, and the hand-off to block import is one synced write with no copy.
- **The settings of the hash-keyed state store are gone (spec 018 C8b, B-070).** A configuration that still sets one
  starts, and the node names the key in one warning: `node-caching`, `inmemory-pruning-node-caching`,
  `db.state-node-reads`, `sync.snap-sync.storage-recovery-max-root-rolls` and `state.path-live = true`.
  - `state-read-caches.decoded-node-cache-bytes` is now `state-read-caches.prefetched-node-bytes`, which is what it
    still sized: the trie nodes the block access list's prefetch may load. A value under the old name
    is still used, with a warning; the new name wins if both are set.
  - The storage screen of the console no longer has a "Reference counts" row: nothing counts references any more.
  - The node writes these warnings after it has truncated its log file, and at the shipped log level: before, neither
    `fukuii.log` nor the console of a default installation showed them. `checkpoint export` gives them too.
- **The storage half of the post-SNAP recovery is gone, with its metric `recovery.storage.downloaded` (B-070).** It
  downloaded missing storage tries into the hash-keyed store, and refused to run on the unified state layout, the only
  one a node has. The recovery scan, the background audit and the checkpoint import now read and write the state by
  position only.

### Fixed
- **A block that fails on its gas because this node lacks a contract's code is retried, not called invalid (B-070).**
  Regular sync looks for the missing code in the state the block was executed on. Since the unified state layout it had
  looked in a store that no longer holds the state, so it never found any and took the block for invalid.
- Genesis files: a header quantity without a `0x` prefix (`timestamp`, `gasLimit`, `difficulty`, `baseFeePerGas`,
  `blobGasUsed`, `excessBlobGas`, `slotNumber`, `nonce`) is now read as decimal, as go-ethereum and core-geth read it.
  It was read as hex, which built a different genesis block with no error. A value that is neither `0x`-hex nor decimal
  digits, or is too wide for its field, is now refused. No bundled genesis changes. A custom genesis that wrote such a
  value as hex digits without `0x` gives a different genesis hash now: add the prefix.
- **A node driven by a consensus client no longer asks peers for blocks it has already executed (B-589).** Regular
  sync's fetcher was not told of blocks that came through the Engine API, so it kept requesting headers from where it
  had started. It now goes on from the head the consensus client names, once this node has executed it. The old
  requests are the likely cause (read from the code, not from a failing run) of the flaky Hive `engine` case "Request
  Blob Pooled Transactions": the simulator answers a request past its head with empty headers, which end the
  connection. Proof-of-work chains are unaffected.
- **Nightly pre-releases publish again when staging changes a workflow (B-1090).** The last nightly published was
  `nightly-20261218-8d63c1e`; the next five attempts, to 12-21, ended with GitHub refusing `GITHUB_TOKEN` the release,
  most likely because each commit's workflow files differed from `main`'s. The publish job now retries that refusal
  with the `CI_PAT` secret, and names the cause when it cannot.
- **A failed batched read is an error, not a missing key (B-1093).** RocksDB's `multiGetAsList` answers null, with no
  exception, for a key whose read failed (a corrupt block, an I/O error). Every such null is now read again on its own:
  a readable key answers with its value, a failed one raises the same error as a single read. An absent key in a batch
  costs one more point read.
- **A consensus-layer branch that peers did not serve at first is asked for again.** After a reorg to a branch no peer
  had yet, the node went back for it once and then answered `SYNCING` until the branch grew past the old head. It now
  goes back again once a minute.
- **The Ubuntu package starts on Java 25 when the machine's default Java is older (B-1112).** `/usr/bin/fukuii` took
  `JAVA_HOME`, then the `java` on the PATH, and stopped with `Unrecognized VM option` when that was an older Java. It
  now takes the first of `JAVA_HOME`, the `java` on the PATH and the JDKs under `/usr/lib/jvm` that is Java 25 or
  newer; `FUKUII_JAVA_HOME` names the Java to use instead.
- **`fukuii cli` prints its result (B-1126).** `generate-private-key`, `generate-key-pairs`, `derive-address`,
  `encrypt-key` and `generate-allocs` wrote their result through the logger as an INFO line. At the default
  `logging.logs-level` (ERROR) that printed nothing, so the documented `fukuii cli generate-key-pairs > node.key` left
  an empty file; at INFO the result came behind a timestamp. The result now goes to standard output as it is. A usage
  error goes to standard error and exits 2 (it was logged at WARN and exited 0); `--help` still exits 0.
- **The Docker images are back on the JDK 25 LTS (B-1132).** A grouped Dependabot update on 2026-12-17 moved every
  image from `eclipse-temurin:25.0.5.1_2` to `26.0.2.1_1`, so the 0.16.0 images run JDK 26: a non-LTS line that CI
  does not build or test on, against ADR INF-007. The images are pinned to `eclipse-temurin:25.0.5.1_2` again (the
  distroless runtime image never left `java25`).
  - Dependabot no longer proposes a major update of the JDK image; patch releases of the pinned line still arrive.
  - CI fails when any image fukuii builds names a JDK other than the LTS, or a workflow sets one up
    (`scripts/ci/check_image_jdk.sh`): the Dockerfiles, sbt's Docker base image and the Hive images.
  - The published `0.16.0`, `latest` and nightly images of 2026-12-18 and 2026-12-22 run JDK 26.0.2.1 until images
    are published from a build that includes this change.
- **A fork choice to a payload whose executed state was pushed out of memory is answered VALID again (B-1139).** On
  the unified state layout the node keeps the state of at most
  `state.overlay.max-forward-layers` (32) executed payloads that are not the head. A consensus client that sent more
  sibling payloads than that and then chose the first one was answered SYNCING, because that payload's state had been
  dropped. The node now executes such a head again before it answers, as go-ethereum does, when its state is no more
  than the recovery's layered bound of blocks away from a held state. The execution stays on the recovery's own
  thread, and the answer waits for it for up to 2 s. The node then moves the head and answers VALID. A block that
  fails is answered INVALID, with its parent as the latest valid block. A slower execution is answered SYNCING, as
  before, and the next fork choice finds the state. Two Hive `engine` cases now pass: "Multiple New Payloads
  Extending Canonical Chain, Set Head to First Payload Received" (Paris and Cancun). Proof-of-work chains and the hash
  layout are unaffected.
- **The chain import's "Durable to block" line holds after a power loss (B-1143).** The write-back buffer's periodic
  flushes were not fsynced, so a power cut could lose a flush that the log had called durable (the database stayed
  consistent, at the flush before). Every flush of the buffer is now fsynced: one per 256 MiB or 5 minutes.
- **A fork choice to a block already known to be invalid leaves the head where the consensus client put it (B-1147).**
  On the unified state layout the node may have gone part of the way up a branch before a block of it was found invalid.
  When that block was found by `engine_newPayload`, the next fork choice to it was answered INVALID and the head stayed
  on the valid part of the branch until another fork choice. It now goes back to the last head answered VALID, or at
  the next fork choice to that block when another fork choice is being applied or recovered for at that moment.
- **Transaction requests with frame transaction fields are refused (B-1150).** `frames`, `maxFee` and a non-empty
  `nonceKeys` (EIP-8141) were ignored, so `eth_sendTransaction` could sign and send an ordinary transaction in place of
  the one asked for. Every method that takes a transaction request now answers -32602.
- **Empty transaction input is refused by the decoder (B-1155).** Decoding a transaction from zero bytes read past the
  end of the input instead of raising an RLP decode error. `eth_sendRawTransaction` with `0x` and an empty Engine API
  payload transaction were already refused; the payload error now names the cause.
- **A data directory that 1.0.0 cannot use is refused without being changed (B-1156).** One of v0.16.0 or earlier, or
  of a later format, is now checked on a read-only open. Before, the refused start had already added the new column
  families, after which the older version could no longer open it.
  `state-fault-inject` checks the same way, and a database that cannot be read to be checked is not opened.
- Genesis files: an alloc storage key or value without `0x` is now read as hex, as go-ethereum and core-geth read it
  (it was read as decimal, which gave a different state root with no error). A custom genesis that relied on that now
  has another genesis block, and an existing datadir refuses it as a mismatch. A storage word must now be whole bytes,
  at most 32: pad an odd number of digits with a leading zero (`0x1` to `0x01`), which leaves the genesis unchanged. A
  `balance` or `nonce` that is negative or too wide (256 and 64 bits) is now refused instead of wrapping (`-1` became
  the largest value); both may now be JSON numbers. No bundled genesis changes.
- ETC and Mordor: a SNAP sync no longer hangs when its header download stops on a block that is not canonical. An uncle
  or the end of a short fork carries valid proof of work, so it could be stored as the tip; every honest peer's next
  header then failed to follow it, those peers were blacklisted, and the sync waited for headers for good. The node now
  compares the two chains and keeps the one with more proof of work, checking every seal that decides it, and no peer is
  blamed. It also checks its peers' chains before it moves the sync's pivot to a downloaded header that differs from it.
  (B-1166)
- **CI runs the sync test suites on pull requests (B-1169).** Tiers 1 and 2 exclude the `SyncTest` tag, so a sync
  regression could merge green. The new `Sync Tests (testSync)` job runs `sbt testSync` on every pull request into
  `staging` or `main`.
- **`engine_newPayload` refuses a gas limit above 2^63 − 1 (B-1174).** Block import through the header validator
  already did, and go-ethereum's engine does; the Engine API's own header checks had a minimum and the 1/1024 window
  but no maximum, so a payload one above a parent already at the maximum was executed. It is now INVALID with
  `invalid gasLimit: have …, max 9223372036854775807`. No public chain is near that limit.
- **`engine_newPayload` refuses extraData above 32 bytes (B-1175).** A payload whose `extraData` was longer than 32
  bytes and whose block hash matched was executed and answered `VALID`; block import over p2p already refused such a
  header. It is now answered `INVALID` with `latestValidHash` null and the error
  `EXTRA_DATA_TOO_BIG: invalid extradata length: <n>`, before the block hash is checked and whether or not the parent
  is known, as go-ethereum does. Nothing is recorded for the block hash the payload claims.
- **Block building: the gas-limit target is capped; `testing_*` checks extraData and the timestamp (B-1176, B-1193).**
  A gas-limit target above 2^63 - 1 (PayloadAttributesV4's `targetGasLimit`, or the testing namespace's) no longer
  steps a built block's gas limit past the protocol's maximum. `testing_commitBlockV1` refuses an `extraData` longer
  than 32 bytes with `-32000` before it builds: on the hash layout the block was stored and made the head. Both
  `testing_*` methods refuse a timestamp that is not after the parent's with `-32000`, and read the payload
  attributes as `engine_forkchoiceUpdated` does: a JSON number, leading zeros or a timestamp from 2^63 on is `-32602`.
- **A proposer that takes a late block off the chain gets its payload (B-1177).** `engine_forkchoiceUpdated` skipped
  every head that is an ancestor of the current one: it answered `VALID` with no `payloadId` and kept the head, so a
  validator whose consensus client re-orged out a late block missed its proposal. The head is now moved back to that
  block, and a payload is built on it when attributes are given, as the Engine API specification asks and go-ethereum
  does, also when it is the first fork choice after a restart. Still skipped: a block below the finalized one, and any
  ancestor while the head is one this node's own sync imported past the last fork choice. More than 32 blocks back, or
  further than the state's records lead, is answered `-38006` (`Too deep reorg`).
  - Known limits: the blob transactions of a block taken off the chain are not put back in the pool (go-ethereum's
    blob pool does), and a polled log filter (`eth_getFilterChanges`) is not told of the removed logs; `eth_subscribe`
    is.
- **`vmTrace` no longer shows negative gas at two halts (B-1179).** On Amsterdam, a CREATE or CREATE2 that cannot pay
  the new account's state gas, and an EIP-8141 APPROVE that halts for its state gas after expanding memory, ended
  the frame's gas below zero: `vmTrace` printed a negative `used` and a `cost` above the gas there was. Both halts
  end the frame at 0, as go-ethereum and the execution specs do. Gas used, receipts and state are unchanged: a
  halted frame has no gas left either way.
- **42 tests get their tags back (B-1181).** In 16 test files a test's tags had been written inside its name
  (`"… taggedAs (UnitTest, RPCTest) in …"`), so the test carried none. Tier 1 selects by exclusion and ran them all
  the same, but the commands that select by tag (`testRPC`, `testConsensus`, `testNetwork`, `testState`, `testMPT`)
  skipped them. The tags are tags again and the names read as they were meant to.
- **A halt in the pure context names its instruction once (B-1183).** The reason of an EIP-8141 pure-context halt
  read `instruction 0x0x30 in the pure context`, with the hex prefix twice. It reads `instruction 0x30 in the pure
  context`, in traces and in the error text of `eth_call`, `eth_estimateGas` and `eth_simulateV1`. What halts, and
  when, is unchanged.
- **A side branch that meets a missing state node fetches it (B-1184).** A trie node missing from the disk was fetched
  from peers only when a block on the head met it. Met while a side branch was executed, it was a fault of the node:
  nothing was fetched, the branch stayed blocked, and on proof of work a heavier branch blocked for 64 blocks led to a
  sync from scratch. The node is now fetched by its position and written there, and the branch is tried again. The
  escalation still starts when no peer serves the node.
- **The SNAP dashboards and the example alerts no longer watch two metrics nothing updates (B-1185).** The validation
  failure rate and the missing-node gauge gave way to `app_db_state_handoff_held_excluded_consecutive`, the hand-offs held
  back in a row because accounts were left out, with an alert from 3 on.
- **`engine_newPayloadV4` refuses a call that lacks a required field or parameter (B-1188).** A V4 call with
  `withdrawals`, `excessBlobGas` or `blobGasUsed` omitted, or with the versioned hashes, the beacon root or the
  execution requests absent or null, reached the payload checks: an omitted withdrawals list hashed as an empty one, a
  null beacon root became 32 zero bytes, and a null list of versioned hashes skipped the comparison with the payload's
  blob transactions. Each is now `-32602`, before the fork window, in go-ethereum's order. On V3, V4 and V5 the
  versioned hashes must be a list of 32-byte values, the beacon root 32 bytes and the execution requests a list of
  byte strings; a null or mistyped element is `-32602` where it was silently dropped.
- **`engine_newPayload` answers a blob versioned-hash mismatch with a null `latestValidHash` (B-1190).** When the
  hashes the consensus client expects differ from those of the payload's transactions, the Engine API requires
  `INVALID` with `latestValidHash` null (cancun.md, `engine_newPayloadV3`). The answer carried the parent's hash, or 32
  zero bytes for a parent the node did not know. The comparison now also runs before the block access list and the
  block hash are checked, as in go-ethereum, and the error names what differs:
  `INVALID_VERSIONED_HASHES: invalid number of versionedHashes: <n> blobHashes: <m>` or
  `INVALID_VERSIONED_HASHES: invalid versionedHash at <i>: <expected> blobHash: <actual>`.
- **`latestValidHash` of an INVALID payload names only a block this node validated (B-1196, B-1197, B-1191).** When a
  header rule failed on a parent that was stored and never executed, `engine_newPayload` named that parent as the
  latest valid block; it now answers `null`, and so do the payloads that stand on it and `engine_forkchoiceUpdated`.
  When the latest valid block is a proof-of-work block (the terminal block, or the genesis of Hoodi and Ephemery, whose
  difficulty is 1), the answer is 32 zero bytes, as execution-apis and go-ethereum have it; it was the block's hash.
  `engine_newPayload` also refuses a block that keeps its parent's gas limit at the block that activates the fee
  market, where the limit must move to twice the parent's: block import already refused it.
- **`engine_newPayload` reads the payload object strictly (B-1198, B-1189).** A payload object that does not match its
  structure is `-32602`, as the Engine API requires, and no longer `INVALID` or accepted: a required field absent or
  null (a missing quantity read as zero, a missing transaction list as empty), a hash that is not 32 bytes or a fee
  recipient that is not 20, DATA without `0x` or with an odd digit count, a QUANTITY with leading zeros, without
  digits, given as a JSON number or wider than its type (a timestamp from 2^63 on wrapped negative), and an array
  element of the wrong type (a null among the transactions or withdrawals was dropped). A `logsBloom` that is not 256
  bytes is `INVALID` with `latestValidHash` null (`invalid logsBloom length: <n>`), as in go-ethereum.
- **`eth_capabilities` reports where the node's state really begins (B-1200, spec 040).** `state` and `stateproofs`
  reported `oldestBlock: 0` on every archive node, also on one whose state history begins later (a node that synced
  first, or whose history was begun again), and `head - pruning.history` on a `basic` node even when its records did
  not lead that far back (after a sync). On the unified layout an archive now reports the block its state history
  begins at, and a `basic` node the later of `head - pruning.history` and the lowest block its records lead back to.
  A router no longer sends an archive node requests for blocks it refuses as before its history. The value is a
  bound: no block below it is served.
- **`engine_newPayloadV1`–`V3` check the call as go-ethereum does (B-1203, B-1192, B-1204).** `engine_newPayloadV3`
  answers `-38005` for a payload at or after Prague's timestamp (it was served), and checks the fields and parameters
  before the fork window, so a call lacking one is `-32602` whatever its timestamp. A payload field of a later
  structure than the method's is `-32602` and no longer dropped: either blob gas field on V1, `slotNumber` or
  `blockAccessList` on V1 to V3. An Engine API call with more parameters than its method takes is `-32602`
  (`too many arguments, want at most N`); the extra ones were ignored.
- **`engine_forkchoiceUpdated` reads the payload attributes strictly and judges them after the update (B-1206).**
  Attributes that are not the method's structure are `-38003`, answered after the forkchoice state is applied and only
  on a VALID head: a field missing, null or not of its type, a withdrawal that is not an object (it was dropped, so the
  block would have been built from another list), a timestamp from 2^63 on (it wrapped negative), attributes that are
  not an object (they were taken as absent). `-38005` for attributes of the wrong fork is answered the same way from V2
  on; it used to apply nothing. `targetGasLimit` on `engine_forkchoiceUpdatedV4` stays optional for now (B-1213).
- **`engine_forkchoiceUpdated` does not judge the payload attributes of a head it skipped (B-1208).** A head that is
  a VALID ancestor of the canonical head and is not moved back to is answered VALID with a null `payloadId`; for an
  ancestor of the finalized block the specification says so and go-ethereum does the same. With malformed
  attributes, or attributes of the wrong fork, the node answered `-38003` or `-38005` there, although the fork choice
  state had not been applied and no payload would have been built.
- **`testing_*` fits the payload attributes to the fork (B-1210).** Withdrawals before Shanghai are refused with
  `-32000` (they were put in the block and credited; on the hash layout `testing_commitBlockV1` committed it), so on
  a chain with no Shanghai (ETC, Mordor) the list must be left out. Absent withdrawals from Shanghai on are the empty
  list (the commit failed). An absent beacon root from Cancun on is refused with `-32000` (32 zero bytes were used).
  The first two are go-ethereum's miner's rules; the third is its insert's, so go-ethereum still returns such a
  block from a build, and this node does not.
- **`testing_*` holds an explicit transaction list to the block's blob limit and size cap (B-1211).** A list whose
  transactions are each within their own blob limit but together over the block's is refused with `-32000`
  ("max data blobs reached", go-ethereum's text), on build and on commit; the blobs are counted as import counts
  them, so an EIP-8141 frame transaction's count too. A block over EIP-7934's size cap is still built, as
  go-ethereum builds it, and `testing_commitBlockV1` refuses it with `-32000`. Only the pool's selection applied
  either, so on the hash layout such a block was committed, and on the unified layout the refusal was reported as
  this node's fault.
- **`testing_*` refuses a parameter past its last; a hash of the wrong length is no longer repeated in the error
  (B-1212).** `testing_buildBlockV1` with a fifth parameter and `testing_commitBlockV1` with a fourth are `-32602`
  ("too many arguments, want at most N"), where the extra one was ignored. Every method that takes a value of a
  fixed length (block and transaction hashes, among others) now answers `Invalid value, expected N bytes, got M`
  instead of quoting the caller's string whole.
- **`testing_commitBlockV1` answers an error when the fork choice refused the block (B-1214, B-1224).** The refusal,
  which comes after the block is stored, was only logged, and the method answered the block's hash as for a head
  that was set. It now answers `-32603` and says whether the block is the head: on the unified state layout the
  import has already made it the head, so the transaction pool and the `newHeads` / `logs` events move to it; on the
  hash layout the head has not moved, and neither do they. A commit on the hash layout also announced its block
  twice to `eth_subscribe` listeners, once from the fork choice and once from the method; it is announced once.
- **`engine_getPayloadBodiesByHash` and `ByRange` read their parameters strictly (B-1215).** By hash, an entry that
  was not a string was left out of the answer, which then no longer lined up with the hashes asked for; a hash of
  the wrong length was looked up, and hex that does not parse failed inside the handler. By range, a JSON number,
  hex without `0x` and leading zeros were taken. Each is now `-32602`.
- **`engine_forkchoiceUpdated` answers a zero head hash INVALID (B-1216).** A head of 32 zero bytes was an unknown
  head: SYNCING, with the zero hash recorded as the head the consensus client asked for and the sync told to fetch
  it. It is now INVALID with nothing changed, as go-ethereum answers it.
- **`eth_capabilities` reports the state disabled on a node that holds none (B-1217).** On the unified state layout
  with no state held (before the first block's state is in, while a sync is under way, after the state is cleared)
  `state` and `stateproofs` advertised a window all the same: from block 0 on an archive, `head − history`
  otherwise. They are now `{"disabled": true}`, so a router sends no state query to a node that cannot answer one.
- **A skipped fork choice no longer stays the head asked for (B-1218).** When `engine_forkchoiceUpdated` named a
  block that a commit had just made an ancestor of the head, the answer was VALID and the head stayed, but the
  ancestor was left as the head the node believed it was asked for, which block import and state recovery read.
  It goes back to the head last followed.
- **A side branch that meets missing contract code fetches it (B-1219).** Contract code missing from the disk was fetched
  from peers only when a block on the head met it. Met while a side branch was executed, it was a fault of the node:
  nothing was fetched, the branch stayed blocked, and on proof of work a heavier branch blocked for 64 blocks led to a
  sync from scratch. The code is now fetched by its hash, checked against it and stored, and the branch is tried again.
  The escalation still starts when no peer serves the code.
- **An invalid head is not left as the head asked for (B-1221).** When `engine_forkchoiceUpdated` had the head's
  chain executed again and a block of it failed a rule of consensus, the answer was INVALID, but the head stayed
  recorded as the one the consensus client asked for, which block import and state recovery read. It goes back to
  the head last followed, as for a head known invalid on arrival.
- **`eth_capabilities` reports no state on a hash-layout node whose head's state is not there (B-1222).** A node on
  the hash state layout was reported as holding all the state its pruning mode keeps, also while the state of its
  head block was not in the store, as during a sync that has set the head and not finished the state. `state` and
  `stateproofs` are then `{"disabled": true}`, as on the unified layout since B-1217.
- **`testing_commitBlockV1` takes its locks in the fork choice's order (B-1225).** The commit took the head's lock
  and the chain's, then asked the fork choice, which takes its own lock before either: with an
  `engine_forkchoiceUpdated` at the same moment the two could wait for each other without end (on the unified
  state layout, with a chain import queued between them). The commit now takes the fork choice's lock first. Only
  nodes that enable the `testing` namespace were exposed.
- **SNAP header download on Ethereum and Sepolia: one lying peer can no longer stall it** (B-1231). Post-merge headers
  carry no seal, so a peer could end a response in a header of its own; every honest peer's next headers were then
  refused and their peers blacklisted, and the download stayed there. The node now blames nobody for headers that do
  not follow its tip. It asks one peer of each network (/24, or /48 on IPv6) which header it holds, finds the last
  block most of them share in about 30 small requests to each at most, and downloads again from there. The pivot's
  hash from the consensus layer stays the only authority for finishing the sync. Where the download reached the pivot
  on another chain, it goes back to the block the peers agree on instead of to genesis, and waits for peers when too
  few can be asked. Header requests on these chains now go to all peers in turn. Known limits: with as many hostile
  networks as honest ones among the peers, the download can stay on the wrong headers until the pivot shows it, and
  then goes back to genesis.
- **SNAP storage download: the largest contracts are no longer left to healing at the end (B-1255).** The node stopped
  moving the pivot ahead of time once 80% of the contracts were done, so the state root the largest ones were being
  downloaded at grew too old for peers to serve. It now goes on to the end of the download, and empty replies for a
  contract whose root is proven wait for the next pivot instead of giving the contract up. On Sepolia, healing went
  from 78.4 million nodes to about 0.7 million.
- **MCP clients can connect to the node (B-1258).** The MCP server answered `mcp_initialize`, a method no client calls,
  and refused params sent as an object, which is how every MCP client sends them, so no client could connect. It now
  speaks the protocol (revisions 2024-11-05 to 2025-11-25) at `http://localhost:8546/mcp`, on the IPC socket for stdio
  clients, and on the JSON-RPC endpoints as before: `claude mcp add --transport http fukuii http://localhost:8546/mcp`.
  `mcp` is still off by default. A read that fails is an error with its reason, no longer "0 peers" or "Not syncing",
  and hashes carry `0x`.
- **A slow database write no longer holds up every reader of the database.** Each write held the database lock alone until
  RocksDB had taken it, so when the disk fell behind, sync, JSON-RPC, the Engine API and metrics all waited for that one
  write (up to 81 seconds in a Hoodi SNAP sync). Reads and other writes now go on beside it. While a block's state is being
  written, a request for a new view of the state still waits for that write.
- **SNAP storage download: a pivot move no longer strands large contracts.** The place a contract's download goes on
  from after a pivot move now counts the ranges still in the queue. Without them its lowest range could be answered but
  never used, and the storage phase was force-completed with the rest left to node-by-node healing. An account whose
  only work left is a chunk waiting for a range nobody will send is moved on, and a contract with a range skipped after
  five empty replies goes to healing whole. New `[STORAGE-ORDER]` log lines count each case.
- **SNAP storage download: a restart in the middle of a large contract cannot leave a hole behind.** When a contract is
  downloaded again over what an earlier run stored of it, the earlier storage trie nodes are now deleted together with
  the first write of the new ones. Before, a process killed part way could leave an earlier node above newer children,
  and healing would have taken it for complete if the contract went back to its earlier content.
- **SNAP storage download: a contract that lost a range is always handed to healing.** When the download moves such a
  contract on, it now records it for healing first, and the storage phase does not end while a downloaded chunk still
  waits for its turn. After a pivot move the node no longer asks again for ranges of contracts it already gave up on.
- **SNAP storage download: a contract whose storage changed is no longer given up on.** When replies stop matching a
  contract's storage root, the node asks for that one account at the current state root, checks the proof, and goes on
  from where it was with the new root. Before, after three such replies the whole contract was left to node-by-node
  healing. A contract is still left to healing when it is gone or empty, when its root is proven current and the replies
  keep failing, or when it changed five times with no progress in any of its ranges. New `[STORAGE-ROOT]` log lines and the
  counters `snapsync.storage.root.refresh` (by outcome) and `snapsync.storage.giveup` (by reason) show each case.
- **SNAP storage download: no more two-minute stall when every storage trie slot is taken.** When the next range in the
  queue needed a new slot and nothing was in flight, nothing was sent until the stall detection moved the pivot and
  dropped the open tries. The ranges of the contracts that hold the slots are now sent first.

## [0.16.0] - 2026-12-21

### Security
- **`debug_accountRange` and `debug_storageRangeAt` cap `maxResults` at 256 (B-958).** Both methods (the namespaces
  retesteth uses) took the caller's `maxResults` as given: `Int.MaxValue` overflowed to an empty answer, and a value
  past 32 bits wrapped. They now return at most 256 entries, as geth's `AccountRangeMaxResults` does, and the caller
  pages with `nextKey`; for `debug_accountRange`, 0 or less asks for 256. Found by the `fukuii.unbounded-collect`
  Semgrep rule (spec 037 S3); the staging SAST baseline is now 0 findings.
- **jline 3.30.13 → 3.30.17 (B-963).** Clears the four HIGH findings the image scan (spec 037 S9) reported in the
  distribution.
- **Request bodies nested past 512 levels are rejected (B-968).** The JSON-RPC (HTTP, WebSocket and IPC), Engine API,
  admin and GraphQL servers answer a body or frame nested deeper than 512 levels with a parse error (-32700, or 400 on
  the Engine API and GraphQL routes) before it is parsed; the connection stays open.
- **GraphQL bounds the size and shape of a query (B-972).** A query longer than 64 KiB, or a document with more than
  16 operations, 16 fragments, 64 directives or 1,000 fields, is answered with a 400 and an `errors` body before it
  is validated. A query past the depth limit and a `variables` value that is not an object are now 400 as well.
- **Hex quantities longer than 256 bits are rejected (B-973).** A block number, count or other quantity of more than 64
  hex digits is answered with -32602 invalid params before it is converted, on the JSON-RPC, Engine API and GraphQL
  endpoints.
- **The nightly restores caches and saves none (B-989).** The nightly runs in the default branch's cache scope but
  builds a staging commit. Its sbt, ethereum/tests and probe jobs now restore the sbt cache that CI saves on a push to
  main, and its image builds read the layer cache that `docker.yml` saves there. None of them writes a cache, so
  nothing the nightly builds can reach the cache a release build restores. The probe cells' Ethash DAG, read only by
  those cells, is the one cache it still saves.
- **The GraphQL nesting bound reads GraphQL, not JSON (B-991).** The 512-level bound on a query's nesting now skips
  `#` comments, strings and `"""` block strings as GraphQL defines them. A quote inside a comment no longer stops the
  count, and braces inside a comment no longer count toward it.

### Changed
- **CI on a staging PR runs its jobs side by side (B-937).** The single "Test and Build" job ran compile, checks,
  Tier 1, the full differentials and packaging one after another: 40-95 min on a staging PR, and 52 min on a
  docs-only one. Tier 1 now runs as four parallel shards (`project/tier1-shards.txt`, sbt
  `testEssentialShard-<shard>`; the build fails to load if a test unit is in no shard), beside one build-and-checks
  job; the spec 021 and B-870 full differentials run in their own jobs, and the spec 021 ones only when a PR touches
  their subjects (UInt256, `vm/Stack.scala`, `vm/Memory.scala`), not any file under `vm/`; the javac self-tests of the
  bytecode checks (~11 min) run only when `scripts/spec021/` changes; a docs-only PR passes without building; and
  `sbt dist` is left to the staging push and the release gate. "Test and Build (JDK 25, Scala 3.9.0)" is now an
  aggregator that fails when any of those jobs failed or was cancelled, so main's required check is unchanged.
- CI: the memory full differential (spec 021 S4) runs on PRs as four parallel slices of the same 10^6 sequences (`FUKUII_MEMDIFF_SHARD=i/n`), about 8 minutes of tests each instead of 30 in one job; the nightly still runs it whole (B-938).
- **A push to staging no longer cuts a release (B-942).** `auto-version.yml` bumped the patch version, tagged it and
  published a patch release on every merge to staging, which put a bot commit behind every merge. Releases, patch
  included, are now dispatched on staging (`.github/VERSIONING.md`); a push to main still tags and releases what it
  merged. The development build of staging is the nightly: `nightly.yml` now runs every night instead of weekly,
  builds staging (a scheduled run used to check out main), skips when staging has not moved, and publishes the
  pre-release `nightly-YYYYMMDD-<sha7>` with checksums and the `:nightly` and `:nightly-YYYYMMDD` images, and runs
  the comprehensive suite (Tier 3) on the same commit. A dispatched bump now defaults to `patch`, not `major`. `fast-distro.yml` is manual only and publishes nothing; the
  nightly's static statistics report is gone.
- **Nightly builds publish only when the comprehensive suite passes (B-944).** The nightly's images and pre-release
  wait for Tier 3 on the same commit; a night whose Tier 3 is red publishes nothing, and the previous nightly stays the
  newest.
- **The library modules live under `modules/` (B-995).** `bytes`, `crypto`, `rlp`, `scalanet` and
  `scalanet-discovery` moved from the repository root into `modules/<name>/`, each in the standard sbt layout
  (`src/main/scala`, `src/test/scala`, `src/it/scala`); scalanet's `ut/` folders became `src/test`. The sbt project
  ids are unchanged, so every alias and `<module> / <task>` command works as before. `Secp256r1` and `KzgCellProofs`,
  which had no node dependency, moved from the node into `modules/crypto`. The rule, "code with no node dependency
  lives in its module", is in `ARCHITECTURE.md`, and `docs/development/VENDORED_MODULES_INTEGRATION_PLAN.md`, which
  proposed the opposite, is marked retired.
- **ETC's forks after Spiral are now named Wasp and Stinger, and their config keys are renamed (B-1025).** Wasp
  (ECIP-1132) was "ETC Fork 1" and Stinger (ECIP-1133, ECIPs PR #592) was "ETC Fork 2". The chain-config keys
  `etc-fork-1-block-number`, `etc-fork-1-timestamp`, `etc-fork-2-block-number` and `etc-fork-2-timestamp` are now
  `wasp-block-number`, `wasp-timestamp`, `stinger-block-number` and `stinger-timestamp`. The old keys were never set
  by a shipped chain; they are not aliased. Where the chain registry validates a chain (a registry entry, whatever its source), an old
  `etc-fork-1-*` or `etc-fork-2-*` key is refused as an unknown field; where it does not (`registry.enabled = false`,
  the legacy `fromRawConfig` path), the key is ignored without a warning and the fork stays unscheduled.
  The refusal of `bastion-*`, `olympia-zero-*` and `frames-*` now names the new keys. The startup milestone log, the
  TUI fork timeline, `admin_nodeInfo`'s active fork name (`eth_config` carries no fork name) and the type 2 and type 4 transaction refusal messages say
  "Wasp" and "Stinger". `scripts/etc-private-net` takes `--wasp-block` and `--stinger-block` (an existing net directory
  must be re-initialised with `init.sh --force`). The schedule is read in the same way and stays unscheduled on ETC and
  Mordor: no fork logic, block or fork id changes.
- **Docs and specs say Wasp and Stinger where they described ETC "Fork 1" and "Fork 2" (B-1026).** The ECIP drafts
  and notes under spec 032, specs 024, 033, 034 and 036, the EVM compatibility table, the spec index and the devnet
  branch table use the names the code has used since #2415 (keys `wasp-*` and `stinger-*`). Spec 032's B-760 banners
  and the released notes keep the old wording as the record, with a note naming the new terms. Docs only. Neither
  fork is scheduled on ETC mainnet or Mordor.
- Batched state-node reads are off by default: `fukuii.db.state-node-reads.prune-batched-reads` and
  `upsert-batched-reads` now default to `false`, because without RocksDB async_io a `multiGet` reads one key after
  another and saved no import time on the B-1048 A/B. The own-write keccak skip stays on (B-1048).
- **Performance: regular sync checks Ethash seals ahead of the import, in parallel (B-1049).** When a batch is
  picked, the seals of its blocks and ommers are computed on a pool of cores − 1 threads (`block-verification-*`),
  while the import thread executes; the import thread takes each result at the point it checked that seal before,
  waits for one a worker is computing, or computes one no worker has started. Every seal is still checked, once, with
  the same result and error. The pool only reads light caches already held, so it never builds or evicts one. `kec512`
  now hashes on a per-thread digest instead of one locked digest, and `hashimoto` reuses one buffer across its 64
  accesses. No consensus change.
- **Performance: regular sync recovers transaction senders as block bodies arrive, once each (B-1050).** The fetcher
  hands each completed body response to the verification pool (`block-verification-*`, cores − 1 threads, shared with
  the B-1049 seal checks, which run first), so the senders of the ready queue are recovered while earlier blocks
  execute. Each transaction gets one memoised recovery, keyed by its hash and the chain id: the import joins a recovery
  in flight, runs one no worker has started, and recovers inline only what was never prewarmed. It no longer recomputes
  senders a background task was still recovering. Up to 200,000 prewarmed senders are held: look-ahead stops at the
  cap, the batch being imported drops the oldest, and an invalidation in the fetcher releases its blocks' senders.
  The recovery itself is unchanged; an unrecoverable signature still gives no sender.
- **CI runs only the necessary suites on staging and in the nightly (B-1053).** The Hive subsets, EEST Amsterdam and
  Hegotá and SNAP SyncTest run on promotion PRs into `main`, where they are required, and no longer on every PR into
  `staging` or staging push; the nightly no longer runs the hostile-input probe cells (run them locally with
  `scripts/probe/nightly_cell.sh`); the full Hive pass is no longer scheduled weekly and runs only when dispatched
  before a release.
- **Performance: secp256k1 public-key recovery runs on BouncyCastle's custom secp256k1 curve (B-1058).** Transaction
  sender recovery, ECRECOVER, EIP-7702 authorities and discovery signatures used the generic `SECNamedCurves` curve,
  whose field arithmetic is BigInteger multiplication and reduction; recovery now uses `CustomNamedCurves`
  (`SecP256K1Curve`: 32-bit-limb field with secp256k1's own reduction and square root), the same group with the same
  parameters, checked at class load. The algorithm, the inputs it refuses and the bytes it returns are unchanged,
  compared with both earlier implementations over about 121,000 cases. Signing, key generation and point decoding
  elsewhere keep the generic curve.
- **Performance: cheaper trie-node cache keys and `Address` equality (B-1059).** The decoded-node cache key computes
  its hash once and compares raw bytes; `Address` compares cached hashes and then bytes. `hashCode` is unchanged, so
  no hash-ordered iteration changes. No consensus change.
- **Performance: basic pruning writes a block's death row once, not once per transaction (B-1062).** A block
  executed on a staged state keeps its death row (`dr<number>`, the nodes it sent to zero references) in memory and
  writes it when the block's writes are committed, where each trie persist (once per transaction before Byzantium)
  used to read the whole row back, append its keys and write the whole row again: quadratic in the nodes a block
  kills, and part of the third of import CPU this method took on ETC's DoS-era blocks. The rows on disk are
  byte-identical, and pruning and rollback are unchanged. Archive and in-memory pruning, and the unified (Path)
  layout, do not use this row and are unaffected.
- **Performance: secp256k1 public-key recovery can run on bitcoin-core libsecp256k1, opt-in (B-1064).** Off by default
  until B-1069 picks the native binding: set `-Dfukuii.secp256k1.backend=native` (or `FUKUII_SECP256K1_BACKEND=native`)
  to turn it on; the default `jvm` never loads the library. With it on, transaction
  sender recovery, ECRECOVER, EIP-7702 authorities and discovery signatures call libsecp256k1 v0.5.1 through Besu's JNA
  binding (`org.hyperledger.besu:secp256k1` 2.2.0, Apache-2.0; libsecp256k1 is MIT) on Linux (glibc) and macOS, x86-64
  and aarch64, after a known-answer check at startup. Only inputs on which the library and the JVM code compute the
  same function go native (v 27 or 28, a 32-byte hash, 0 < r < n, 0 < s < n); every other input, Windows, musl, and a
  library that does not load or throws use the BouncyCastle path of B-1058, unchanged. The startup log names the backend.
  With `native`: a native call that throws switches the node to the JVM path for the rest of the process, with one WARN. fukuii sets
  `secp256k1.randomize=false` (unless set) so Besu's unused signing context does not read `/dev/random` at startup.
  Hosts with a `noexec` or read-only `java.io.tmpdir` fall back to the JVM; see known-issues Issue 17. None of this
  happens with the default `jvm`, which never loads the library.
- **`eth_subscribe logs` now includes the side blocks a reorganisation makes canonical** (B-1071). These are blocks the node had already stored on a side chain. When a reorganisation (or a failed one that is moved back) makes them canonical, their logs are now sent with `removed: false`, after the removed logs of the old branch and before the logs of the blocks the import executed, as core-geth does. `newHeads` is unchanged: it announces the executed blocks with the new head last, or the side block the head was left on when nothing was executed. Before, these side blocks' logs were never sent, so a later reorganisation could send `removed: true` for logs that had never been sent. As for the old branch, only the side blocks within the reorganisation's told bound (`max-queued-block-number-behind`) get their logs; core-geth has no such bound.
- **Performance: a prune reads its death row in batches (B-1073).** Under basic pruning, saving a block prunes the
  death row of the block `history` (64) below it, and that prune read each node on the row with its own RocksDB `get`,
  on the import thread: 23% of the import's time in `RocksDB.get` on ETC mainnet's DoS-era blocks. It now reads them
  1,024 at a time with one `multiGetAsList` each. Which nodes it deletes, keeps and reports is unchanged, and so is
  the database it leaves.
- **Performance: fewer reads and hashes per trie update on the import path (B-1074).** Under basic pruning, a
  reference-count update reads the stored records of all the nodes it touches in one batched RocksDB read (in chunks
  of 512) instead of one point read per node, and compares a stored node with the incoming one without copying it.
  A staged block's state storage (basic pruning and archive) remembers the node encodings it wrote, and a later read
  in the same block that returns exactly those bytes skips the keccak check: the bytes were hashed when they were
  written. Any other read is hashed as before, including nodes stored from peers. Batched node reads now use the
  configured checksum setting, as point reads do. What is written to the database, and in what order, is unchanged.
  No consensus change.
- **Storage: an archive node writes only the trie nodes each block's final state reaches (B-1080).** Block execution
  persists the state after every transaction, and archive pruning used to write every one of those intermediate tries
  straight to the database, where nothing ever reads them again. A block's trie nodes are now held in memory and
  committed in the block's own atomic write, and of them only the nodes its final state root reaches, account trie and
  storage tries; a block that fails writes none. State roots, receipts and every other consensus output are unchanged.
  A block that holds more than 256 MiB of nodes writes what it holds at that point, as before. New metrics:
  `db.archive.state.emitted.{nodes,bytes}`, `db.archive.state.written.{nodes,bytes}`, `db.archive.state.spills`,
  `db.archive.state.unfiltered`. No on-disk format change: existing archive datadirs keep working, and only new blocks
  write less; what earlier blocks wrote stays until a resync.

### Added
- **Fork activation banner (B-936, spec 036).** When the canonical head crosses a scheduled hard fork live (block
  timestamp within `fukuii.fork-banner.live-window`, 5 minutes by default), the node logs one verifiable banner at
  INFO: the network, the fork, the crossing block's number, hash and timestamp, and the EIP-2124 fork id before and
  after, with fukuii's ASCII art (80 columns, ASCII only); Glamsterdam carries its polar bear emblem and Hegotá its goat. In JSON log mode the facts are structured fields. Forks
  passed while syncing get one ordinary line, never a banner. The TUI opens a fork-event card over the dashboard
  for 30 s (pixel, block and text modes; Esc closes it), and the Chain view lists the forks crossed live. The log
  counts down at 1000/100/10 blocks or 1h/10m/1m. Settings: `fukuii.fork-banner { enabled, art, live-window,
  countdown, tui-event }`.
- **One nightly verdict (B-946, B-941; spec 037 User Story 1).** `ethereum-tests-nightly.yml` ran on its own schedule
  and, like the old weekly build, tested `main`; `nightly.yml` now calls it on the staging commit the night selected,
  beside Tier 3. A `verdict` job writes one table for the night from `.github/nightly-suites.yml`: each suite's result
  for that commit (Tier 3, the ethereum/tests and legacytests corpora with the full differentials, the builds and the
  pre-release), the PR gate and EEST runs on the same commit, the latest weekly hive-full pass, every exclusion with
  its reason, and the suites red two nights running. The run is red when a gating suite is.
- **Known-vulnerable dependencies are caught (B-947, spec 037 User Story 2).** GitHub's dependency graph held no Maven
  artifact, so Dependabot could not alert on any JVM dependency of the node. `dependency-check.yml` now submits the
  resolved sbt dependencies of every module on each push to staging and main, weekly, and on each pull request, and a
  `Dependency review` job fails a pull request that adds a dependency with a known high or critical advisory in runtime
  scope. An accepted advisory is listed in `.github/dependency-review-config.yml` with a reason and an expiry, which a
  check enforces. `.github/dependabot.yml` opens weekly updates of the GitHub Actions and Docker base images. The old
  job, which printed `sbt dependencyTree` and could not fail, is replaced.
- CI: `sast.yml` runs static analysis on Scala pull requests and staging pushes. It uses Semgrep, pinned and offline, with the project's own rules in `.semgrep/`, each checked against a fixture. A PR fails on a new ERROR finding, and findings already on staging never fail it. Results go to code scanning. The first rule, `fukuii.tls-trust-all`, catches TLS verification switched off (spec 037 S2, B-950).
- CI: five more project Semgrep rules (spec 037 S3, B-951). `fukuii.alloc-from-untrusted-length` and `fukuii.unbounded-collect` (a warning) catch a size or count a peer or RPC caller chose reaching an allocation or a collection without a clamp; `fukuii.bigint-from-untrusted` catches a JSON integer narrowed with `.toInt` / `.toLong` without a range check; `fukuii.secret-in-log` catches a key, password, mnemonic or JWT secret in a log call; `fukuii.nosemgrep-needs-reason` makes every suppression name its rule and say why.
- CI: the nightly runs scapegoat on bytes, crypto, rlp and the root and counts the findings by level against `.github/scapegoat-budget.txt`. More findings than the budget is red; fewer prints the lower budget to commit, so the count only goes down. Each module runs in its own sbt run, because Scala 3 scapegoat raises an Error-level finding as a compile error and `runScapegoat` stopped at the first module with one (spec 037 S4, B-952).
- **Probe nodes and the exposure probe (spec 037 S5, B-953).** `scripts/probe/` starts a throwaway node of each chain
  family from the assembly JAR: an ETC private PoW chain mined with real Ethash validation, and an ETH post-merge chain
  on Amsterdam driven by a minimal consensus client over the Engine API. The exposure probe calls every JSON-RPC
  namespace on HTTP, WebSocket and IPC, GraphQL and the Engine API, and checks every socket the node holds, against
  what the profile enables. Probe reports carry counts only; reproducers are encrypted to the maintainers' age keys or
  withheld. The RPC fuzzer, the devp2p probe and the nightly jobs build on it.
- **RPC fuzzers for the hostile-input probes (spec 037 S6, B-954).** `scripts/probe/rpc/` fuzzes a probe node's
  JSON-RPC (HTTP and WebSocket), GraphQL and Engine API with seeded, budgeted runs. The valid calls come from the pinned
  execution-apis OpenRPC document, fukuii's own method list and the GraphQL schema, followed by the mutations of
  research R9. The oracle checks the JSON-RPC 2.0 shape, result schemas, timeouts, liveness, heap growth and new ERROR
  lines. Reports hold counts only; reproducers are encrypted. The self-tests run in the `probe-selftest` job.
- **devp2p probe for the hostile-input probes (spec 037 S7, B-955).** The `Probe` sbt configuration
  (`src/probe/scala`) and `scripts/probe/devp2p_probe.py` send seeded malformed RLPx handshakes, frames, eth and snap
  messages and discv4/discv5 packets to a probe node, keep a well-behaved control peer connected throughout, and judge
  each case against the node's own decoders, its log, the blacklist, liveness, head and heap. Reports hold counts only;
  reproducers are encrypted.
- **Nightly hostile-input probes (spec 037 S8, B-956).** The nightly runs four 30-minute probe cells, {ETC, ETH} ×
  {JSON-RPC/GraphQL/Engine API, devp2p}, against a throwaway node built from the night's JAR, plus the exposure probe
  against a node on its shipped defaults. Each cell uploads counts and encrypted reproducers only; the nightly verdict
  shows the counts. The rows start non-gating. `scripts/probe/nightly_cell.sh` runs a cell locally.
- Release and nightly: the SBOM is generated from the build (`sbt makeBom`, sbt-sbom: CycloneDX JSON of the runtime classpath, with hashes and licences) and attached on every release tier and to the nightly pre-release; it replaces a hand-written file with an empty component list that only the full tier attached. Every published Docker image is scanned with Trivy before it is pushed or tagged (`scripts/ci/trivy_scan.sh`, Trivy pinned by image digest): the nightly does not push an image with a CRITICAL vulnerability that has a fix, and a release with one publishes its version tag but keeps `latest` on the previous image. The release image's HIGH and CRITICAL report is a release asset, `fukuii-image-scan-<version>.txt`, and every scan is in code scanning as `trivy-<image>` (spec 037 S9, B-957).
- **Testing and security methodology page (B-959).** The docs explain when each check runs, the test tiers, how the
  nightly verdict gates publication, the Semgrep, scapegoat and supply-chain checks, the hostile-input probes, and how
  findings stay private until fixed.
- Release and nightly: the published SBOM is also a cryptography bill of materials (CBOM). `security/cbom/crypto-assets.yaml` lists every cryptographic algorithm, protocol and key type fukuii uses, with its CycloneDX crypto properties (primitive, curve, mode, classical and NIST post-quantum security levels), the library that implements it and where the code uses it; `scripts/ci/cbom/render_cbom.py` renders it into the SBOM as `cryptographic-asset` components and validates the result against the CycloneDX schema. The SAST workflow's new `cbom` job fails a pull request whose code reaches a cryptographic API the registry does not name, or that drops one it still names (spec 037 S10, B-961; `docs/development/cbom.md`).
- **Probe reproducers are readable by the maintainers (B-986).** The nightly probes now encrypt their reproducers to
  the maintainer's age key in `.github/security/probe-recipients.txt`, instead of withholding them; the private key is
  held only in the maintainers' secret store.
- **Devnet branches build their own image (B-1021).** A push to a `<fork>-devnet-<n>` branch builds
  `chipprbots/fukuii:<branch>` (and the ghcr.io image), and PRs into a devnet branch get CI on staging's fast path.
  Devnets live on these branches, not in the release's chain lists: see docs/development/devnet-branches.md.
- **Spec 038 and a blog post for the devnet branch and image pattern (B-1029).** Each devnet has its own branch
  (`<fork>-devnet-<n>`) and image (`chipprbots/fukuii:<branch>`), and no devnet is a built-in network of a release.
- **TUI: estimated time to an ETC fork** (B-1044, spec 036 T018). The Forks panel and the Chain view add an estimate to a block-number fork's distance, from the mean block time of the blocks the TUI has seen: `323 away, ~1h 9m`. No estimate until 16 blocks have been seen.
- **Switches for the import-path read changes of B-1073 and B-1074 (B-1077).** `fukuii.db.state-node-reads` has one
  key per change: `prune-batched-reads` (a prune reads its death row in batches), `upsert-batched-reads` (a
  reference-count update reads its stored records in one batch) and `own-write-hash-skip` (a staged block reads its own
  trie writes back without a keccak). As released, the two batched reads default to false and the keccak skip to true
  (B-1048); false is the read before the change. No position
  changes what is written to the database. The batched update read and the own-write map no longer hash each 32-byte
  key byte by byte on every map operation (a key with a cached hash), and the staged buffer's batch read looks each
  key up once. No consensus change.

### Removed
- **Kamon and the Kanela agent are gone (B-967).** Kamon was left over from Mantis and recorded nothing the node
  exported: its Pekko instrumentation was never on the classpath, every exported metric is Micrometer's, and its only
  effect was a second Prometheus server on 9095 (B-964). The node no longer depends on `kamon-prometheus`, no longer
  starts with `-javaagent:kanela-agent`, and the distribution no longer ships `kanela-agent/`; the build drops
  `sbt-javaagent` and `sbt-kanela-runner` (the latter blocked sbt 2), and `conf/base/kamon.conf` (B-964) goes with
  them. A `kamon { }` or `kanela` block in an operator's config is ignored and may be deleted. The bundled Grafana
  dashboard loses its Akka system, Akka group and executor rows, which have been empty since the move to Pekko; the
  docs no longer describe actor metrics the node does not produce, nor a scrape job on 9095.
- **The hegota-devnet-0 network is no longer built in (B-1022).** Devnets live on their own branches with their own
  images, never in a shipped chain list. Removed: `fukuii hegota-devnet-0` (its conf, chain conf and genesis), the
  runbook, test plan, `scripts/hegota-devnet/` and the `Hive · hegota` workflow and gate (`EEST Hegota` stays). The
  EIP-8141, 7851, 8151 and 8483 implementation stays and is dormant: no shipped chain sets `bogota-timestamp`. The
  `hegota-devnet-0` branch keeps the removed files.

### Fixed
- **Struct logs name opcodes by the block's fork, and `eth_getStorageValues` rejects a request with no storage key
  (B-939).** The default (struct) tracer of `debug_traceCall`, `debug_traceTransaction` and `debug_traceBlock*` named a
  byte the block's fork does not define by the name a later fork gives it (`PUSH0` before Shanghai, `TLOAD` before
  Cancun, `BLOBHASH` on ETC); it is now `opcode 0x<byte> not defined`, and 0x44 is `PREVRANDAO` from Paris
  (`DIFFICULTY` before it, and always on ETC), as execution-apis #1067 and go-ethereum now require. The error text,
  `invalid opcode: <name>`, is unchanged. `eth_getStorageValues` answers `-32602 empty request` when every key list is
  empty (execution-apis #1056), not only for an empty object. Fixes the 12 Hive `rpc-compat` cases that failed from
  2026-12-15.
- **Tier 3 is green again on its two integration failures (B-945).** `OnDemandFetchByPositionSpec` read the in-memory
  anchor right after the best block reached 1, but the anchor is set only once the batch that wrote both has returned,
  so under load it still saw genesis; it now waits out the batch in flight. `AppLauncherIntegrationSpec` still expected
  `fukuii enterprise` to set the RPC interface, which B-401 stopped doing on purpose; it now asserts the property is
  unset and the configured interface is `localhost`, as the unit-level launcher spec does. Test-only.
- Security: upgrades the runtime dependencies the first dependency review (#2361) flagged with known advisories: netty 4.1.142 (SNI routing bypass, decoder denial of service), Bouncy Castle 1.87, snappy-java 1.1.10.12 (heap overflow on decompression), circe 0.14.17 with jawn 1.8.0 (JSON nesting and quadratic parsing), Jackson 2.23.1, httpclient5 5.7 with httpcore5 5.5.1, and Guava 33.8.0. Jetty 9.4, which jupnp pulled in for a transport fukuii never uses, is excluded (B-949).
- JSON-RPC: `admin_maxPeers`, `txpool_besuPendingTransactions` (limit) and `trace_filter` (`after`, `count`) refuse an integer outside the range they take with InvalidParams. They used to narrow it, so 2^32 + 5 became 5 and 2^31 a negative number (spec 037 S3, B-951).
- **The node's Kamon settings now take effect (B-964).** `metrics.conf` is included inside `fukuii { }`, so its
  `kamon` block landed under `fukuii.kamon`, where Kamon never reads it, and Kamon ran on its own defaults. With
  `fukuii.metrics.enabled = true`, that started Kamon's Prometheus reporter on `0.0.0.0:9095` beside the node's own
  metrics endpoint. The block moved to `conf/base/kamon.conf`, included at the top level of `application.conf` and
  `conf/app.conf`; the reporter stays off and `kanela.show-banner = false` applies. Operators who enabled metrics
  can close 9095 after upgrading.
- **The Engine API answers malformed requests as JSON-RPC errors with the request's id (B-974).**
  - `engine_getPayloadV1`–`V6` answer a payload id that is not `0x` and 16 hex digits (or a missing one) -32602 with
    the request's id, where they answered -32603 with `id: null`.
  - A body that is not JSON is answered -32700 with `id: null` in a 200, where it was a 400 with a body that was not
    JSON-RPC.
  - The engine port reads requests as the public JSON-RPC port does (B-1000): notifications are not answered, an empty
    batch gets one -32600, and a request that does not name version 2.0 is answered -32600.
  - A client's malformed request is logged at DEBUG, one line, where each was an ERROR with a stack trace.
- **Engine API accepts blocks at EIP-7934's size limit (B-984).** A request over 8 MB, such as `engine_newPayload` for
  a block near the 8 MiB RLP limit (about 16 MB of JSON), was answered 413 Content Too Large: Pekko HTTP's default
  body limits applied. The Engine API's own server now reads requests up to 128 MB, as go-ethereum does; its port
  still takes only JWT-authenticated requests.
- **engine_newPayload applies the per-block blob gas maximum (B-985).** Its header checks compare `blobGasUsed` with
  the fork's `MAX_BLOB_GAS_PER_BLOCK` from the chain's blob schedule, as block import does, and answer INVALID with
  `TYPE_3_TX_MAX_BLOB_GAS_ALLOWANCE_EXCEEDED` and the parent as latest valid hash.
- **engine_newPayload refuses a blob transaction in its network form (B-985).** A payload transaction must be the
  canonical encoding of the transaction it decodes to; a type-3 transaction carrying its sidecar (the EIP-4844 or
  EIP-7594 network wrapper) is answered INVALID with `TYPE_3_TX_WITH_FULL_BLOBS` and a null latest valid hash, before
  the block-hash check. `eth_sendRawTransaction` and the transaction pool still accept the network form.
- CI and the Docker image builds run sbt through `scripts/ci/sbt-retry.sh`: Tier 1, Tier 2, the integration gate,
  assembly and dist, EEST, the nightlies, the release build and the image builds' `sbt update` and build steps. A failed
  download (Maven Central rate limiting) is retried; a compile or test failure is not. The wrapper now also recognises
  sbt's `Missing <org>:<module>:<version>:<config>` failure, which is how a failed fetch of the Scala compiler bridge
  shows up (B-990).
- **Probe and dependency-review tooling fixes (B-991).**
  - The Engine API fuzzer counts a head that did not advance as a `hang`, so its report fails as its exit status does.
  - The discovery probe's zeroed-signature case recomputes the hash after zeroing.
  - The accepted-advisory check rejects an inline `allow-ghsas` list, which has no line for each entry's reason and
    expiry.
  - Spec 037's quickstart (Q6 to Q8) runs the probes with the arguments they take.
- **CI resolves dependencies from Google's Maven Central mirror first (B-993).** On GitHub Actions the build, the
  meta-build and the sbt launcher try `maven-central.storage-download.googleapis.com` before `repo1.maven.org`, so a
  rate-limited runner (HTTP 429) no longer fails a job; the mirror's cache directory is linked to repo1's, so the
  restored dependency cache still serves both. Developer builds resolve as before.
- **A transaction over the block's remaining gas is reported as such (B-994).** When a transaction also failed the
  fee, blob or balance check, fukuii reported that error first; it now checks the block's gas allowance first, as
  EELS `check_transaction` does, so the execution-spec tests' `GAS_ALLOWANCE_EXCEEDED` matches. The block was
  rejected either way: only the reason reported changes.
- The nightly devp2p probe cells run again. Since the probe build moved to `sbt-retry.sh` (B-982), the step read the
  classpath from the last line of sbt's output, which is a bare terminal escape, so every devp2p cell failed before
  probing. The step now takes the last line that starts with `/` after removing terminal escapes (B-996).
- **JSON-RPC over HTTP: three answers follow go-ethereum (B-997).**
  - `admin_removePeer` checks its enode URL as `admin_addPeer` does (scheme, node id, host, port); a URL that is not an
    enode is answered `false` and logged at WARN with its text bounded and stripped of control characters, no longer at
    ERROR. The other admin enode log lines carry the same bounded text.
  - A request body over the HTTP entity limit is answered 413 with the plain text `content length too large`; any other
    unreadable body is still answered 200 with the -32700 error and a null id.
  - A batch has a deadline, `network.rpc.http.batch-timeout` (default 19 s, under Pekko's 20 s `request-timeout`). When
    it passes, the call in flight is cancelled and it and every call not yet run are answered -32002 `request timed
    out` with their ids; answers already computed are kept, in order, and notifications are still not answered.
- **Malformed JSON-RPC params always get an answer (B-998).** A request whose params a method's decoder cannot parse
  now gets Invalid params (-32602) with the request's id, over HTTP and WebSocket alike. `txpool_contentFrom` checks
  its address argument.
- **Raw-transaction lookups and `rpc_modules` always carry `result` and `id` (B-999).** `eth_getRawTransactionByHash`,
  `eth_getRawTransactionByBlockHashAndIndex`, `eth_getRawTransactionByBlockNumberAndIndex` and
  `debug_getRawTransaction` answer `"0x"` for a transaction that is not found, as geth and core-geth do, instead of a
  response with no `result`. `rpc_modules` answers `id: null` to a request whose id is null.
- **JSON-RPC follows JSON-RPC 2.0 and go-ethereum on the request envelope (B-1000).** Over HTTP, WebSocket and IPC:
  - a notification (a request with no `id`) is run and not answered; `id: null` is a call, answered with `id: null`;
  - a request that does not name `"jsonrpc": "2.0"`, or names no method, is answered -32600 Invalid Request, and every
    answer carries `"jsonrpc": "2.0"`;
  - params that are neither an array nor null are answered -32602;
  - a body that is not JSON (a lone `{`, a trailing comma, an empty array element) is answered -32700 with `id: null`;
    over IPC the connection stays open.

  Over HTTP, an empty batch is answered with one -32600 error, and a batch of notifications only with an empty body.
  `debug_getRawBlock`, `debug_getRawHeader` and `debug_getRawReceipts` answer `block #N not found` (-32000) for a block
  that is not held, where they answered null.
- The nightly scapegoat job finds the reports of the bytes, crypto and rlp modules in their new place under `modules/`
  (B-1004).
- A peer that sends an RLPx frame or auth packet the node cannot read is dropped with a debug log, as geth does; it
  was logged at ERROR. A frame's type is read only after its MAC has matched (B-1005).
- The devp2p probe judges the node's heap by the same rule as the RPC fuzzer (1.5x the warm baseline, or 64 MB above
  it), so ordinary cache growth on a small probe-node heap is no longer reported as a leak (B-1027).
- **Engine API: newHeads and logs for a head newPayload indexed** (B-1043). On the hash state layout a forkchoiceUpdated to a head that extends the chain told `eth_subscribe newHeads` and `logs` nothing, because newPayload had already written the block into the number index. A fork choice now tells of every block above the old best block that it makes canonical, lowest first, with the head last (at most 8192 blocks, with a warning for the rest).
- **TUI: one mascot during a fork event** (B-1045, B-1047). The idle mascot beside the logs is hidden while the fork-event card is up, so a wide screen no longer shows it next to the card's own mascot and the fork's emblem.
- **A transaction with a deep chain of nested calls no longer stops the node.** The EVM runs each nested call as a
  nested JVM call, and a transaction may nest 1,024 of them. On the launcher's 1 MiB thread stacks, ETC mainnet block
  1,431,916 overflowed the stack of the import thread; Cats Effect then shut its runtimes down and the node stayed up
  with import and RPC stopped. The EVM now runs on threads made with a 16 MiB stack (`-Dfukuii.evm.thread-stack-size`,
  at least 8 MiB; a value it cannot use stops startup with a message), for block import, block building, the Engine API
  and every RPC that executes; the stack was sized from a measurement of the six kinds of frame 1,025 deep, about six
  times the largest. Gas, results and the depth limit are unchanged. If a fiber does meet a fatal error, the node now
  logs it at ERROR and exits with status 1, so that systemd or Docker restarts it.
- `eth_subscribe` `logs` now sends the logs of the blocks a reorganisation drops with `removed: true`, oldest dropped block first, before the logs of the new canonical blocks, as go-ethereum does; ETC regular sync and the Engine API fork choice (hash and unified state layouts) publish the dropped blocks (B-1060, B-1067).
- **Engine API: a block committed during a fork choice is no longer reported twice** (B-1061). On the unified state layout, a fork choice listed the blocks it would make canonical before it took the state lock. A block the p2p import committed in that gap was sent to `eth_subscribe newHeads` and `logs` by its importer and again by the fork choice. The fork choice now reports the blocks its move actually applied, so a fork choice to the block already held reports nothing.
- **Chain weights of blocks a head move re-applies** (B-1066). On the unified state layout, a fork choice or a state recovery worked out which block weights to recompute before it took the state lock. If another writer moved the head down in that gap, the move re-applied blocks that were not on that list, and those blocks kept their old weights. The weights are now also recomputed for every block the move actually applied.
- **`eth_subscribe logs`: removed logs when the head moves back** (B-1068). When the head moved back to an ancestor and no new block became canonical, `logs` subscribers were not sent the removed logs of the dropped blocks. This happens in a fork choice on the hash state layout, or when a failed reorganisation is moved back on the import path. They are now sent with `removed: true`, and `newHeads` announces the head the chain was left on, as go-ethereum's `SetCanonical` does. That head's own logs are not sent a second time.
- **`eth_subscribe`: blocks a state recovery puts on the chain** (B-1070). On the unified state layout, a recovery's adoption or catch-up after a fork choice put blocks on the chain without telling `newHeads` or `logs` subscribers. Its move back after an invalid block took blocks off the chain without telling them either. These blocks are now reported the same way as the fork choice's and the import's: each committed block as the new head, a head move's blocks with the head last, and the dropped blocks' logs as removed. Before, a later reorganisation could send `removed: true` logs for logs that were never sent.
- **The Launchpad PPA and Chocolatey workflows package a release with its own tag's packaging.** Followed
  automatically after the Release workflow, they checked out the default branch, which lags a release cut from staging
  before its promotion: 0.15.8's `debian/rules` came from a `main` that still copied `kanela-agent/`, which B-967 had
  removed from the tarball, and all three Ubuntu builds failed. A hand-dispatched run still uses the dispatched ref.

## [0.15.0] - 2026-12-15

### Security
- **The transaction pool verifies a blob sidecar delivered again for a pooled transaction (B-910).** It skips the
  check only when the bytes are the ones it already stores. Before, in one case, such a sidecar could be stored without
  verification, then served to peers and to the Engine API payload build.

### Breaking
- **The chain registry is on by default, and a bad chain stops the node at start (B-792, spec 024 slice 3).** Every
  chain loads through the registry, which `ConfigValidator` checks before a datadir, a port or an actor system exists:
  a refused entry or an unknown network exits 1 with every problem listed.
  - A file in `custom-chains-dir` that reuses a built-in key (`etc-chain.conf`, `sepolia-chain.conf`, ...) no longer
    overrides it: the node refuses to start with `[ChainKeyCollision]`. Rename the key, or start with
    `--chain-registry-allow-shadow` (development only).
  - A broken file in `custom-chains-dir` is refused even when another network is selected, instead of being skipped
    with an ERROR line; a `custom-chains-dir` that does not exist is refused too. Every custom entry must declare
    `consensus` (`ethash-pow` or `engine-api`) and `sync.do-snap-sync`; `fukuii chains validate <dir>` checks a
    directory without starting a node.
  - `fukuii.blockchains.registry.enabled = false` keeps the old loader for this release only.
- **`mining.protocol` and `sync.do-snap-sync` follow from the chain (B-794, spec 024 slice 4).** A profile that leaves
  them unset gets the chain's values: `pow` on an `ethash-pow` chain, `engine-api` on an Engine API chain, and the
  entry's own `sync.do-snap-sync`. The base configuration no longer sets either key, and the shipped ETH profiles no
  longer repeat them. A node started on an ETH chain by `-Dfukuii.blockchains.network=<chain>` alone now runs the
  Engine API header validator and regular sync, where it ran `pow` and SNAP before; `gorgoroth` started that way
  (without `conf/gorgoroth.conf`) now runs regular sync, its entry's value.
  - A `mining.protocol` the chain does not accept stops the node at start with `[ProfileConsensusMismatch]`, naming the
    file and line: `ethash-pow` accepts `pow`, `restricted-pow` and `mocked`; a merged Engine API chain accepts
    `engine-api` only; one that has not merged (no `terminal-total-difficulty`) also accepts `mocked` and `pow`.
  - A merged Engine API chain with `network.engine-api.enabled = false` stops with `[EngineApiNotConfigured]`, except
    under `export`/`import`/`checkpoint`.

### Changed
- **ETH no longer treats a contract creation onto an account that has storage but no nonce and no code as an address
  collision (B-723).** The rule is now EIP-684's alone (non-zero nonce or non-empty code) on every chain, as in
  go-ethereum master, which has dropped EIP-7610's storage condition; ETC never applied it. Reaching such an account
  takes a CREATE or CREATE2 address collision, so the change shows in test vectors, not in known chain history: the
  ethereum/legacytests vectors refilled for EIP-7610 are now known failures of the nightly legacy job, as go-ethereum
  skips the same test families.
- **EIP-8141 frame transactions follow the hegota-devnet-0 pin (B-744).** The type `0x06` payload is now
  `[chain_id, nonce_keys, nonce, sender, frames, fees, blob_versioned_hashes]` with `nonce_keys` empty, and the older
  six-item payload is refused. A `PROOF` frame's flags must be zero, the P-256 protocol verifier is gone, and the
  floor is 12,000 plus 64 gas per encoded frame byte. `eth_getTransactionByHash` returns `nonceKeys: []` for a frame
  transaction. The leanSPHINCS protocol verifier (`0x81a3`) now runs the scheme the pin names, ethereum/lean-sphincs
  at `e03316d`: its `key` is `keccak256(pk)`, its proof is the 36-byte public key followed by the 5,646-byte signature
  (a 5,746-byte input in all), the signed message is `msg` followed by four zero bytes, and it costs 21,200 gas (was
  13,200). Only chains with `bogota-timestamp` set are affected.
- **The execution-spec replay no longer takes any rejection for the expected one (B-762).** For a fixture that
  expects a transaction-level exception, the block must be refused before it is executed. A rejection on gas used or
  the state root, which is what a client missing the rule produces, is now a failure. This is how the two fixes above
  were found. Matching the exception name itself is B-848.
- **ETC bootnodes lead with core-geth's (B-790).** `etc-chain.conf`'s `bootstrap-nodes` was only a peer-table dump
  from March, mostly on ephemeral ports, written by the retired update script; it never held core-geth's
  `ClassicBootnodes`. Those three now come first, and the 30 old entries stay as extra fallback behind DNS discovery.
- **Unit tests load their chains through the registry (B-793).** The test configuration's `test` chain was a hybrid:
  proof-of-work with ETH timestamp forks and a blob schedule, which the registry refuses, so the unit tests ran on the
  legacy loader. The chain is now proof-of-work only, the Engine API specs add Shanghai–Osaka and the blob schedule
  in code (`testing.EngineTestChain`), and the test configuration no longer sets `registry.enabled = false`. This
  unblocks removing the legacy loader (B-801, 0.15.0).
- **`restricted-pow` needs `allowed-miners` (B-795).** A profile that sets `mining.protocol = "restricted-pow"` on a
  chain whose entry lists no `allowed-miners` is refused at start (`[RestrictedPowWithoutAllowedMiners]`, exit 1):
  with an empty list the restricted validator accepted every miner's block.
- **Stratum: the found-block count at startup says what it counts (B-819, spec 031).** The line "N found blocks
  followed" counted the found blocks not yet settled at `status-final-depth`, never the total, and now reads "N found
  blocks following (unsettled, not yet at the final depth)". The total is `app_stratum_blocks_found_total`.
- **Stratum: the quiet re-send check starts at a session's first login (B-831, spec 031).** It used to be started when
  a connection was accepted, so a connection that never logged in (a port scanner, a health probe) held a repeating
  timer until it closed. Nothing changes for a miner.
- **`pool_bans` is paged (B-832, spec 031).** It returned the whole ban table, unbounded. It now takes optional
  `[{ limit?, offset? }]`, decoded as `pool_workers` does (`limit` 1 to 1000, default 100; `offset` at least 0), and
  pages after sorting the bans soonest-to-end first; `[]` means the defaults. A caller that relied on the whole table
  now gets the first 100 bans and must page with `offset`.
- **Stratum share events are off until a consumer is configured (B-845, spec 031).** Every judged share wrote one
  event to `<datadir>/pool-events` (a farm's store could reach 10 GB or more within days) even where nothing read it.
  `fukuii.mining.stratum.events.shares` now defaults to `false`: `share.*` and `session.*` events are written only
  when it is on. `block.*` events are still written, so found-block tracking, the orphan alert and `pool_foundBlocks`
  work by default. A pool that credits shares from `pool_events` or `pool_subscribe` sets `events.shares = true`.
- **Hive full pass: exact-name waivers for the EIP-7610 vectors (B-857).** `_hive-sim.yml` now applies
  `gate_exclude` when no `gate_pattern` is set: a failure the waiver names is tolerated, and a waived test that passes
  fails the shard. `scripts/hive/aggregate-full.py` reads the `hive-full` waivers in `.github/gates.yml` and fails the
  pass when a waived test passes, a waiver matches no test that ran, or a waiver's match count differs from its
  declared `cases`. Ten waivers cover the 111 consensus legacy vectors that expect EIP-7610's storage condition, which
  fukuii no longer applies on ETH (B-723). The verdict logic moved to `scripts/ci/hive_tabulate.jq` and
  `scripts/ci/hive_gate_verdict.sh`, unchanged for every gate that sets neither input or both, with tests run by Gate
  Integrity.
  The owner kept the consume suites on `stable@v5.4.0` and had their 50 EIP-7610 vectors per suite waived the same
  way (ten more waivers, consume-rlp's measured, consume-engine's inferred), so a full pass can go green again.
- **The frame transaction pool re-checks its transactions at a new head off the pool's thread, and a verification job
  can run a validation prefix (B-858, first part).** Only where type 0x06 is active, which no shipped chain config
  activates. A peer's frame transaction whose prefix runs code is still refused at intake; this change builds what
  opening that needs. At each new head the pooled frame transactions are re-checked in one batch on a separate thread:
  one batch runs, the latest head's waits, and a finished batch is applied if its head is still on the chain. While a
  batch is out, a peer's frame transactions are parked (not counted) and judged once the batch is applied, a verdict is
  held until then, and a local submission waits for it (at most 16 of them, for at most 10 seconds) before it is
  answered. After a failed batch, or past those bounds, a local submission gets a retryable error ("frame transaction
  not decided now"). A state the node cannot read is the node's fault on both state schemes: no transaction is evicted
  for it and no peer is charged. A hole in one transaction's state leaves that transaction undecided, not the batch;
  after three heads in a row it is dropped, and not remembered, so it can be sent again. A transaction whose evaluation
  met such a hole is not fetched again until the next head. Without state no frame transaction is judged or pooled.
  Charges after a verdict: a claim that does not hold costs the measured time times `charge-factor`; a refusal for this
  node's signer cap costs the measured time; a refusal because the pool moved costs `charge-floor` (`charge-moved-pool`,
  default true); a refusal after the head changed is not charged, counted or remembered. New key under
  `fukuii.txPool.frame-evaluation`: `charge-moved-pool`; the revalidation runs on one thread, with no key. A WARN says
  when a batch finishes with a newer head already waiting. New `TxPoolMetrics` counters for revalidation batches
  (applied, coalesced, failed, dropped, undecided decisions, duration) and for peers' frame transactions parked,
  unparked, or left undelivered while a batch was out.
- **The pool refuses a transaction whose sender has code, on every chain (EIP-3607, B-859).** Block validation has
  refused such a transaction from genesis, so the pool held one it could never include: it relayed a peer's until it
  timed out, and kept a local one forever, blocking that sender's nonce. `eth_sendRawTransaction` now answers
  `sender not an eoa: address 0x…` (go-ethereum's text), and a peer's is left out without penalty to the peer. A
  sender whose code is an EIP-7702 delegation is admitted wherever EIP-7702 is active (ETH from Prague; on ETC from
  ETC Fork 1, which no shipped chain schedules). On ETC and Mordor this refuses nothing an honest sender can sign:
  there a key-holding address gets code only by an address collision. core-geth's pool does not apply the rule;
  Besu's and go-ethereum's do.
- **EXTCODEHASH reads the account's code hash (B-869).** EXTCODEHASH returns the account's stored code hash instead of
  hashing the code on each call, and code deployed earlier in the same transaction is hashed once; no behaviour change.
- **secp256k1 public-key recovery uses one combined multiplication instead of four (B-870),** with no behaviour change:
  every input recovers the same key, or none, as before.
- **Same-nonce transaction replacements follow the 10% price bump on both chain families (B-875, B-879, B-880).**
  - The pool now accepts a transaction from a peer that replaces a pooled one with the same sender and nonce, on ETC and
    ETH alike, when it raises both the fee cap and the tip cap by at least `txPool.price-bump` (10% by default; 100% on
    all three fees for a blob transaction). Before, every such replacement from a peer was dropped. Frame transactions
    are not covered yet.
  - On ETC and Mordor, a locally submitted replacement (`eth_sendRawTransaction`, `eth_sendTransaction`,
    `personal_sendTransaction`, GraphQL `sendRawTransaction`) now needs the same 10% bump on its gas price, or on both
    caps for a type-2 transaction; otherwise it is refused with `replacement transaction underpriced`. Before, any local
    transaction with the same nonce replaced the pooled one, even a cheaper one. A wallet that speeds up or cancels a
    transaction on ETC must raise the price by at least 10%.
  - On ETC a replacement, local or from a peer, must also be affordable together with the sender's later pending
    transactions; otherwise it is refused as insufficient funds, as on ETH.
  - After a reorganisation on ETC, a transaction taken back from the abandoned chain replaces a pooled one at its nonce
    only when it carries the bump, and on both families the pooled one now stays if the new head refuses the one taken
    back.
  - Two transactions at one sender and nonce in one peer message are judged against each other: the second replaces
    the first only with the bump.
  - A replacement in a full pool no longer pushes out another sender's transaction, and the pool evicts by size only
    once it holds `txPool.tx-pool-size` transactions (it used to evict a little earlier).
- **A frame transaction's receipt `status` is 1 only if every frame succeeded (B-877).** The derived `status` of an
  EIP-8141 (type `0x06`) receipt in `eth_getTransactionReceipt`, `eth_getBlockReceipts` and GraphQL was 1 for every
  included transaction; it is now 1 only if every frame's status is 1, and 0 when any frame failed or was skipped, as
  go-ethereum hegota-devnet-0 (`FrameTxStatus`) and execution-apis PR-907 derive it. `frameReceipts`, the receipt
  encoding, the receipts root and the wire are unchanged. Only chains with type `0x06` active are affected, which is
  none of the shipped ones.
- **The bound on a frame transaction's unpaid builds is a setting (B-878).** Where type 0x06 is active on an ETH
  chain, the pool evicts a frame transaction that payload builds on that many distinct parents found unpaid; that was
  a fixed 3 and is now `txPool.frame-unpaid-builds`, default 3. The same number bounds how many head revalidations in
  a row may leave one undecided. EIP-8141 says the bound SHOULD permit more than one attempt, so the node refuses to
  start below 2. The peer that delivered the transaction is not charged for the eviction. No shipped chain activates
  frame transactions, so nothing changes on ETC, Mordor, Sepolia or mainnet.
- **A peer's frame transaction refused for the pool's state at the moment its evaluation starts is no longer
  remembered (B-893).** After a new head, the pool's rules read a waiting frame transaction again when it starts. A
  refusal there is now remembered only where go-ethereum's fetcher keeps it (the frame capacity, an underpriced
  replacement). A payer's exposure, the paymaster cap, a delegated sender's in-flight limit, a pending frame
  transaction or another subpool's reservation is forgotten, so a later announcement is fetched again, and no other
  announcer is asked meanwhile. The type gate at a head before the fork is forgotten too. While type 0x06 is not active
  at the best block (a reorganisation onto a chain before the fork) no other announcer is asked for a frame
  transaction at all, whatever ended its evaluation: the announcer's delivery would meet the type gate, be counted
  against it and be remembered, leaving the transaction unfetchable once the chain is past the fork again.
  Dormant: type 0x06 is active on no shipped chain.
- **A payload build leaves out frame transactions that are already past their deadline at the block's timestamp
  (B-904).** A frame transaction (EIP-8141) with an expiry verifier frame stays in the pool until the head's timestamp
  passes its deadline, so one whose deadline lies between the head's timestamp and the next block's was selected,
  failed in the block, and cost the build a full re-execution, on every build on that head. The selection now reads
  the deadline and leaves such a transaction out, as the EIP allows without executing the verifier. Frame transactions
  are active on no shipped chain.
- **Frame transaction receipts read as `uint64` on the eth/69+ wire (B-906).** A type-0x06 receipt in a `Receipts`
  message (eth/69 to eth/72) now refuses an integer wider than 8 bytes (`cumulative_gas_used`, each frame's `status` and
  execution and state gas), as go-ethereum's network decoder does; the stored form keeps its `uint256` bound. Serving
  and decoding frame receipts already followed go-ethereum's `[6, gasUsed, payer, frames]`; new tests pin that: the
  hand-derived bytes, eth/69 and eth/70 round trips with the receipts root re-derived, each refusal rule, and (with
  `EEST_FIXTURES`) every `tests-hegota-devnet` frame-transaction block. Not verified against a live peer.
- **A hung frame-evaluation thread no longer stops frame evaluation (B-908).** On an ETH chain where type 0x06 is
  active, when the watchdog gives a peer's frame transaction up, the pool now replaces its own evaluator's executor
  (the old one shut down at once, the jobs it had not started moved to the new one), at most three times per pool
  incarnation; past that an ERROR says so. Before, at the default `parallelism` of 1, a thread that hung held every
  later job until restart. A thread stuck in native code or in a computation is not stopped by the interrupt and is
  left behind, so the bound caps those threads. A new ERROR says when the evaluator looks wedged (three give-ups in a
  row with every slot taken), and the pool's metrics count give-ups and replacements. No configuration changes; ETC is
  unchanged.
- **A peer's frame transaction refused for its payer's state at the moment is fetched again later (B-909).** A
  frame transaction a peer delivers that the pool refuses for its payer's exposure, the paymaster cap, a delegated
  sender's in-flight limit, a pending frame transaction of its sender or another subpool's reservation is no longer
  remembered for five minutes, at its delivery and at its verdict as at the re-stamp since B-893: another peer's
  later announcement of it is fetched, and it is pooled once the payer can cover it. go-ethereum's fetcher keeps none
  of these either. Flood control takes each such
  refusal as deferred, as it takes a full queue: it counts toward the delivering peer's throttle, and never
  toward its disconnect, because a relay cannot see this node's pool. Charges are as before, and the frame capacity
  and an underpriced replacement stay remembered, as does a transaction evicted for its payer at a new head.
  Dormant: type 0x06 is active on no shipped chain.
- **The Engine API's first payload build in forkchoiceUpdated, its empty-block fallback and the `testing_*` builds run
  on the blocking thread pool (B-916).** A build executes a block, about a second for a full block, and held a compute
  thread meanwhile. engine_getPayload's rebuild and engine_newPayload already ran there. Nothing else changes.
- **ETC Fork 1 follows the ECIPs PR #592 Fork 1 Meta draft (B-924).** `etc-fork-1-*` now enables EIP-1153, EIP-5656,
  EIP-6780, EIP-7702 and the zero-base-fee EIP-1559, and no longer EIP-3198 (`BASEFEE`), EIP-7939 (`CLZ`), EIP-2537,
  EIP-7951, EIP-7823 or EIP-7883, which the draft defers: 0x48 and 0x1e stay invalid, 0x0b-0x11 and 0x100 stay empty
  accounts, and MODEXP keeps its EIP-2565 pricing. Fork 1 is scheduled on no network.
- **`etc-fork-2-*` is refused at load (B-925).** fukuii's ETC Fork 2 is only EIP-7623 and EIP-7825, not the ECIPs
  PR #592 Fork 2 draft (EIP-8141's ETC profile, EIP-7851, 7976, 2780, 7708, 7778, 8037, 8038, 8246 and 7928's access
  tracking), so a chain scheduled with it would follow no other client. Setting `etc-fork-2-block-number` or
  `etc-fork-2-timestamp` now stops the node with an error naming the key; `null` is accepted. No shipped chain sets it.

### Added
- **Node Configurator on the docs site (B-756).** `docs.fukuii.com/tools/configurator/`, linked from the Node
  Configuration runbook, lists every setting in `conf/base` (generated from the shipped files by
  `scripts/docs/config-schema.sh`, checked for drift in the docs workflow) with its default and documentation, starts
  from nine examples (Mordor quick start, ETC full, archive and miner, Sepolia with a consensus client, ETH mainnet,
  RPC behind a proxy, low-resource host, consortium), checks the result against the node's start-up refusals, and
  exports a `.conf` that includes the network preset, with its start command for the release launcher or Docker. It
  replaces the configuration wizard and `fukuii-configurator.html`, whose output used keys the node does not read and a
  `--config` flag the launcher does not have.
- **EEST Hegota CI gate (B-761, spec 033 T002).** A new informational workflow, `eest-hegota.yml` (check `EEST Hegota`,
  gate `eest-hegota`), fetches the hegota-devnet-0 fixtures, `tests-hegota-devnet@v0.1.0`, pinned by the root hash of
  their release index. It replays the 3,963 Bogotá and Amsterdam→Bogotá blockchain tests through block import, and
  fails on any divergence or on fewer than 3,963 tests. It then puts the 9,527 Bogotá tests whose one block holds one
  frame transaction through the pool and the payload builder, and checks the release's exact counts: 113 built to
  the fixture's block hash and 9,414 refused by pool policy. The fixtures come from a devnet release and are re-pinned
  when a new one is cut.
- **Shared Ethash light-cache and full-DAG providers (B-770, spec 031 S1).** The proof-of-work seal check now takes its
  light cache from one process-wide `EthashCacheProvider` instead of a private cache in the validator; the pool's share
  verification (spec 031 S4) will share it. It holds two epochs as before and builds an epoch's cache once, outside the
  atomic update, so concurrent first callers no longer build the same 16–70 MiB cache twice. Its entries are keyed by
  epoch and seed, as core-geth keys them: a pre-ECIP-1099 and a post-ECIP-1099 epoch with the same number (ETC
  195–389, Mordor 42–83) no longer share an entry. A new `EthashDatasetProvider` holds the memory-mapped DAGs of the
  current and the next epoch around a boundary; nothing uses it yet. Golden Etchash vectors from Mordor and ETC
  mainnet headers on both sides of the ECIP-1099 activation and of an epoch boundary pin the seed, the light cache
  (against core-geth's `makecache`), the mix digest and the result.
- **Stratum JobManager, shipped dark (B-771, spec 031 S2).** A new JobManager builds the mining pool's block templates:
  one per (head, coinbase), pushed by each new head the importer publishes instead of polled, built again at
  `mining.recommit-interval` when the pool has new transactions, and kept in the pool's own job registry until core-geth's
  stale rule (the one `eth_submitWork` applies) lets them go. Every template is built by the node's proof-of-work block
  generator code, in an instance of its own, so a block sealed from one is the block import computes, and `eth_getWork`
  and `eth_submitWork` answer exactly as before: the stratum templates never reach the generator's prepared work or the
  pending block. A solo template is built per coinbase (the coinbase changes the executed state), at most 64 distinct
  coinbases a block. Nothing starts unless the hidden keys `fukuii.mining.stratum.internal.job-manager = true` or
  `fukuii.mining.stratum.internal.measure-coinbases = N` are set; the second serves N synthetic coinbases and logs the
  head-to-job latency and per-coinbase build time, with no miner. It refuses to start on an ETH-family chain or a
  protocol other than plain proof of work. New metrics, made only when it runs: `app_stratum_jobs_total{clean}`,
  `app_stratum_template_build_seconds{kind}` and `app_stratum_solo_coinbases{bound}`.
- **Native stratum server, EthProxy dialect (B-772, spec 031 S3).** ASIC and GPU miners can mine Ethereum Classic
  against fukuii directly, with no pool software between them. `fukuii.mining.stratum.enabled = true` (off by default)
  binds the listeners of `fukuii.mining.stratum.listeners` (default `127.0.0.1:8008`) and serves the EthProxy dialect:
  `eth_submitLogin` (`address`, `address.worker` or a `worker` field), `eth_getWork`, `eth_submitWork`,
  `eth_submitHashrate`, and a push of every new job (`{"id":0,…,"result":[sealHash, seedHash, target, height]}`). Each
  session mines solo: a block it finds pays its login address. Work is checked on its own threads
  (`verification.threads`, busy past `verification.queue`), and a block reaches import only after the same header check
  `eth_submitWork` makes. Enabling stratum on an ETH-family chain, or with a protocol other than pow, refuses the start.
  A listener off loopback needs TLS (`tls { enabled, profile }`, the node's TLS profiles, reloaded like the RPC
  listeners), or `allow-plaintext-public = true`, which logs a warning at every start (most ASIC firmware cannot speak
  TLS). Connections are bounded by `max-connections`, `max-connections-per-ip`, `idle-timeout`,
  `first-request-timeout` (a connection must log in within 10 s of its accept) and `max-line-bytes` (4 KiB); a
  connection is closed at `abuse.malformed-limit` protocol errors, or `abuse.invalid-share-limit` invalid submits in a
  row, and every socket has TCP keepalive on. S2's hidden `internal.job-manager` and `internal.max-coinbases` keys are replaced by `enabled` and
  `solo.max-coinbases` (a config that still sets them is warned of); the `internal.measure-*` keys work as before. New
  metrics: `app_stratum_listener_up{listener}`, `app_stratum_sessions{dialect,mode}`,
  `app_stratum_connections_total{outcome}` and `app_stratum_job_latency_seconds` (head to the job's push, SC-003).
- **Verified shares, one block per parent, per-session vardiff (B-773, spec 031 S4).** The stratum server recomputes
  every share's hashimoto against the job's own DAG (looked up by epoch and seed, shared with header validation)
  before it credits it, and hands at most one block per parent to import. Each session starts at
  `difficulty.initial-ethproxy` or `difficulty.initial-es1` and its vardiff aims at one share per
  `target-share-interval` (5 s), retargeting after `retarget-shares` (16) shares or `retarget-time` (60 s), by at most
  x2 or x0.5 a step, within `[difficulty.min, difficulty.max]` and never below the listener's `min-share-difficulty`.
- **EthereumStratum/1.0.0 (NiceHash) on the stratum port (B-774, spec 031 S5).** The stratum server now speaks
  NiceHash's dialect beside EthProxy, on the same port: the first message picks it (`mining.subscribe` naming
  `EthereumStratum/1.0.0`). The default listener lists both dialects. A session subscribes and gets an extranonce
  (`extranonce-bytes`, 2 or 3, unique among the node's live ES1 sessions and given back when the session ends),
  authorizes with `address.worker` (the password may carry `d=<n>` in NiceHash units, clamped to the operator's bounds,
  and `solo`), and is sent `mining.set_difficulty` before its first job and before any job whose difficulty changed,
  then `mining.notify`. `mining.set_difficulty` is rounded up so the target a miner derives is never easier than the
  one the node checks. A `mining.submit` carries `8 − extranonce` bytes of nonce (any other length is malformed); the
  full nonce is the extranonce then the miner's bytes. ES1 sends no mix digest, so the node recomputes it before any
  block goes to import. ES1 sessions share everything EthProxy sessions have: share verification
  (`app_stratum_shares_total{dialect="es1"}`), vardiff (`difficulty.initial-es1`), the abuse policy, worker statistics
  and the session gauge. A listener may set its own `min-share-difficulty`, so an ASIC that needs a hard floor and a
  miner that needs an easy one can share a node on two ports. `verification.sibling-rearm` (default 15 s, formerly a
  constant) makes the one-block-per-parent safety valve configurable.
- **Stratum abuse policy, solo for outside miners, worker statistics, ban RPC (B-775, spec 031 S6).** With
  `fukuii.mining.stratum.enabled = true` an abuse policy is always on: it scores each remote IP address across its
  connections (its invalid-share ratio of verified submits and stale-share ratio, each every
  `abuse.check-after-shares` submits and at most one strike a window, stale submits within 5 s of a new head not
  counted; malformed requests, never unknown methods; a session over `abuse.max-requests-per-second` (50, burst
  twice it) in 3 seconds in a row; bad logins,
  refusals at `max-connections-per-ip`, and sessions closed for invalid submits in a row), and each strike within
  `abuse.window` (10 min) goes one step further: throttle (share difficulty x`abuse.throttle.difficulty-factor`,
  verified submits capped at `abuse.throttle.submits-per-minute`, the rest answered busy), then disconnect, then a ban
  of `abuse.ban-duration` (30 min) that closes the address's connections and refuses new ones (`refused_ban`). An IPv6
  client is scored, banned and held to `max-connections-per-ip` by its /64. Every client behind one NAT or load
  balancer shares its address's throttle and ban (no proxy protocol is read). Busy
  answers throttle and never ban; logins are never banned automatically. `abuse.whitelist` (CIDR blocks, e.g. a farm
  LAN) is never banned automatically and its shares are still verified. One address may have at most
  `abuse.max-coinbases-per-ip` (8) login addresses at once (error 27), so it cannot take every solo slot of a head.
  Every table is bounded (`abuse.max-tracked`). New admin methods `admin_stratumBan [key, durationSeconds, reason?]`
  and `admin_stratumUnban [key]` (`ip:<address>` or `login:<0x address>`; `-32052` while stratum is off). Worker
  statistics per (login, worker), kept `stats-retention` (1 h) after the last session closes, with a 10-minute
  hashrate estimate. New metrics: `app_stratum_bans{kind}`, `app_stratum_abuse_actions_total{action}`,
  `app_stratum_shares_total{outcome="malformed"}`, and, opt-in with `metrics.per-login = true`,
  `app_stratum_login_share_difficulty_total{login}` and `app_stratum_login_shares_total{login,outcome}` for at most
  `metrics.max-logins` (200) logins, the rest as `login="other"`.
- **Pool event outbox and the `pool` JSON-RPC namespace (B-776, spec 031 S7).** The node records mining events
  (`block.*` always; `share.*` and `session.*` only with `fukuii.mining.stratum.events.shares = true`) in an ordered,
  durable store of its own at `<datadir>/pool-events`, never the chain DB, with `retention-count` and `retention-age`
  limits. The opt-in `pool` namespace serves it: `pool_status`, `pool_workers`, `pool_foundBlocks`, `pool_bans`,
  `pool_events` (catch-up from a sequence number) and `pool_subscribe` (live, over WebSocket). A found block's status is
  told again at depths 1, 7, 32, 64 and 128. Errors: -32050 gap, -32051 lagging, -32052 events unavailable.
- **Stratum in the TUI, and the operator's stratum controls (B-777, spec 031 S8).** On an ETC node, key `0` opens the
  Mining view (on an ETH-family chain `0` is no key and the view is not listed): the stratum listeners, the current
  job and its head-to-push latency, ten minutes of shares as a chart with the pool hashrate, the verification queue,
  the workers by hashrate (`Enter` opens a worker: its sessions, its last ten minutes, its found blocks), the found
  blocks, the abuse policy's bans and the event outbox, by tier. The Overview's mining panel gains a Stratum row. New
  alerts under the Mining health bar: a listener not bound (error); the job p99 over ten minutes above
  `fukuii.tui.alerts.stratum-job-latency-warn` (1s); stale and invalid shares above `stratum-bad-share-warn` (10 %, of
  100 or more); a `busy` refusal in the last minute; a found block orphaned (ten minutes); an event `gap` read or a
  subscriber closed `lagging`. New Ops actions, each a Disrupt with its preview and `y`: `stratum ban <ip|login>
  <length>`, `stratum unban`, `stratum kick <session>`, `stratum drain`, `stratum resume`. New admin methods
  `admin_stratumKick [sessionId]`, `admin_stratumDrain []` and `admin_stratumResume []` (`-32052` while stratum is off):
  a drained service refuses new connections (`refused_drain`) until a resume or a restart, the sessions open finishing;
  `pool_status` gains `draining`. New metrics: `app_stratum_found_block_status{status}` (found blocks not yet
  settled, by status), `app_stratum_verify_queue_capacity` and
  `app_stratum_connections_total{outcome="refused_drain"}`.
- **Managed miners in the Mining view (B-777, spec 031 FR-068).** An ETC node with stratum on can register miners
  that serve the cgminer API (TCP 4028, as Etchash ASIC firmware ships it) in `fukuii.mining.stratum.managed-miners`
  (`[{ name, address, port = 4028, api = "cgminer", write = false }]`, empty by default; a list on any other chain
  refuses the start). The node polls each one every 10 s on threads of its own. The Mining view gains, from M, a
  Miners panel: each miner's state, five-minute hash rate, shares, hardware errors, temperatures and fans (`n/r` where
  it reports none), and active pool, marked where it is this node's stratum. `miner <name>` opens its detail: pools,
  devices, uptime. For a miner registered with `write = true`, new Ops actions, each a Disrupt with its preview and
  `y` and each cgminer command sent once: `miner <name> addpool <url> <user> <pass>` (the password is shown and
  logged as `***`), `switchpool`, `enablepool`, `disablepool`, `removepool <n>`, `restart`; and `point-here`, which
  adds this node's stratum and switches to it, and `restore`, which switches back to the pool from before and removes
  this node's. New metrics: `app_stratum_managed_miner_up{miner}` and `app_stratum_managed_miner_hashrate{miner}` (H/s).
- **Golden configuration capture for every built-in chain (B-787, spec 024 GT-1).** A test renders each chain's
  `BlockchainConfig` to committed text (`src/test/resources/chainspec/golden/`), so the coming chain registry must
  reproduce all nine built-ins exactly and any change to a chain's parameters shows up as a reviewed one-line diff.
- **Chain registry loader, off by default (B-791, spec 024 slice 2).** With
  `fukuii.blockchains.registry.enabled = true`, every chain loads through the registry, which checks each entry for
  unknown, retired, missing and misplaced keys, its `consensus` and family, and a declared `genesis-hash`, and reports
  every problem at once instead of dropping a broken custom chain with a log line. A custom chain that reuses a
  built-in key is refused unless `registry.allow-shadow = true`. Every built-in entry now declares `consensus` and its
  default `sync.do-snap-sync`, and only ETC-family entries declare `mess {}`; no chain's parameters change.
- **`fukuii chains list|validate`, and any registry key as a launcher word (B-792, spec 024 slice 3).**
  `fukuii chains list [--json] [--verbose]` prints every chain the node would load, with its chain id, family,
  consensus, finality rule, SNAP default and source; `fukuii chains validate [<dir>] [--json]` reports every error of
  every entry (exit 0 valid, 1 refused, 2 usage). `fukuii <key>` starts any chain in the registry, so an operator's
  chain runs without a release: a key with no `conf/<key>.conf` profile runs on the default configuration.
  `fukuii --help` lists the registry's chains.
- **A datadir records its chain and fork schedule, and refuses a schedule it has synced past (B-797, spec 024 slice 5).**
  On its first start (or the first start of this release on an existing datadir) the node writes three AppState keys:
  the chain key, the genesis hash and the fork schedule. On every later start it compares the schedule the chain now
  asks for with the recorded one, by go-ethereum's `CheckCompatible` rule: an activation (block number, or timestamp
  against the head's header) that moved is refused when the recorded or the new value is at or below the head; one
  still ahead of both is accepted and the record rewritten. Where go-ethereum would rewind, fukuii refuses: the error
  names the fork, both values, the head and the block a rewind would need. Reward, nonce, code-size and DAO values
  are refused on any change once the head has passed the block they hold from. A datadir started for another chain
  key stops with `[DatadirChainKeyMismatch]`. The terminal total difficulty is recorded, not compared. The check runs
  before any start-up repair or listener, and is off under `testmode`.
  - An existing datadir is recorded from this start's schedule, with a warning: a schedule an older release synced it
    under is not checked.
  - The refusal exits 1 through the start-up refusal path, not 3 as the spec planned.
- **`fukuii chains validate --datadir <path>` checks a datadir against the selected chain without a node (B-798, spec 024
  T062).** It opens `<path>/rocksdb` read-only (RocksDB's read-only open: no `LOCK`, no `LOG`, nothing created, migrated
  or repaired, so it works while a node has the datadir open) and runs the datadir compatibility check a node start
  runs, on the chain `fukuii.blockchains.network` selects. It reports compatible, no record yet, or compatible with the
  record to be updated on the next start (nothing is written), or the refusal; `--json` adds a `datadir` object. Exit
  `3` when the datadir check refuses (incompatible, no database at the path, or unreadable); a registry with errors
  still exits `1` and the datadir is not opened.
- **Each release now attaches the chain registry schema (B-800, spec 024 T068)**: `fukuii-chainspec-schema-<version>.json`, the JSON Schema of a chain registry entry
  (`<key>-chain.conf`), for operator tooling.
- **`--chain` and `--role` (B-813, spec 023 S2).** `fukuii --chain <network>` is the positional network as a flag, and
  `--role <role>` sets the new `fukuii.role` (default `ingest`, the single-node profile: every existing launch is one).
  A datadir now records its role (`fleet.role`) beside its chain record at first start, or on the first start after the
  upgrade, and a process of another role refuses it (`[DatadirOwnedByOtherRole]`). A miner or stratum server on
  any role but `ingest` is refused at start. A bad `--chain` or `--role` exits 2. The startup log's capability line now
  reads `chain=<key> role=<role>`.
- **The start and the JSON-RPC methods are gated on the role (B-815, spec 023 S3).** The node's start is now a plan per
  role, and a JSON-RPC method the process's role does not serve answers `-32020` with `data: {role, method}`, before
  the namespace check: peers, the transaction pool, transaction submission, mining, `engine_*` and `testing_*` are
  `ingest`'s, and traces `archive`'s. `ingest`, the default, starts and answers exactly as before. `replica`, `archive`
  and `sim` are still refused at start: the followers until they follow the chain (spec 026, B-816), `sim` until spec
  018 Track R.
- **Admin listener with `GET /health` and `GET /ready` on every role (B-817, spec 023 S4).** A node now starts a small
  HTTP listener on `localhost:8560` (before P2P and the JSON-RPC servers; closed last when the process stops) that
  answers one health body on every role: head, finalized block, `sourceLag`, `ready`, `lifecycle`, and the exporter or
  follower fields of the role, `null` where not known. `ready` follows the role's rules: an ingest node needs a stored
  block that is still advancing, a peer (ETH family: the Engine API and a `forkchoiceUpdated`, or a peer) and a lag
  within `fukuii.admin.ready-lag-blocks` (64); a follower never depends on peers. The gauges `app_fleet_head_number`,
  `app_fleet_finalized_number`, `app_fleet_source_lag`, `app_fleet_ready`, `app_fleet_fenced` and
  `app_fleet_lifecycle_state` (tags `role`, `chain`) carry the same figures. The listener is plain HTTP with no
  authentication: it is one of the bind policy's listeners, so an `interface` that is not loopback refuses the start
  unless `fukuii.admin.allow-insecure-bind = true`. It serves no chain JSON-RPC (`POST /` answers 404), and the
  lifecycle paths come with B-823 and B-824. The port check now also covers the admin and the metrics ports. To turn it off,
  set `fukuii.admin.enabled = false`; to move it, set `fukuii.admin.port`. **Two nodes on one host (or one network
  namespace) now need distinct `fukuii.admin.port` values**, as they already needed distinct P2P and RPC ports; a
  port in use refuses the start. The JSON-RPC server's own `/health`,
  `/readiness`, `/healthcheck` and `/buildinfo` are unchanged. See `docs/api/admin-api.md`.
- **Drain and stop through the admin API (B-823, spec 023 S5a).** `POST /lifecycle/drain` on the admin listener
  (`localhost:8560`) turns readiness off and makes the JSON-RPC HTTP, WebSocket and IPC servers refuse new requests
  with `-32000 "node is draining"` (HTTP `503` on HTTP and GraphQL) while requests in flight finish; the legacy
  `/health`, `/readiness`, `/healthcheck` and `/buildinfo` keep answering. `POST /lifecycle/stop` answers `202`, then
  drains and runs the node's stop and exits, as SIGTERM does. Both take an optional `{"timeoutSeconds": n}`; a new key,
  `fukuii.admin.drain-timeout` (default `30.seconds`), bounds the wait. SIGTERM now drains first, for at most half of
  `shutdown-timeout` (7.5 s by default), so a request in flight at the signal is answered where it used to be cut. A drain
  does not pause block import yet (that comes with `fence`), and `fence`/`unfence` are not served yet. See
  `docs/api/admin-api.md`.
- **Fleet fencing: `POST /lifecycle/fence` and `/unfence` (B-824, spec 023 S5b).** On an `ingest` node, `fence`
  stops every chain write, durably: transactions and chain-writing RPC answer `-32021 ingest is fenced`, the miner and
  stratum stop where enabled, the Engine API listener closes where enabled, the sync pauses, the chain-insert lock is
  passed, and `fleet.fenced` is written to the datadir last. It is synchronous and fails closed: a step that fails
  answers `500 hook_failed` or `504 timeout` and leaves the node fenced without the marker, and a retry re-runs the
  steps. A node whose datadir carries the marker starts fenced (no sync, no Engine API listener, no miner); `unfence`
  removes it, binds the Engine API again and resumes; one that fails is rolled back to fully fenced, the marker
  written back. `/health` reports `"fenced": true`, `"lifecycle": "fenced"`; a drain of a fenced node now answers
  JSON-RPC with `503`, and a drain on `ingest` pauses the sync. Runbook: `docs/runbooks/fleet-fencing.md`.
- **Sync pause and resume (B-827, spec 023 S5b-1).** The sync controller takes `Pause` and `Resume`, the mechanism
  the admin API's `fence` and `unfence` will use (nothing sends them yet). A pause closes regular sync's import lock (an
  import, rewind or discard that asks for it is refused and runs nothing), stops every sync actor (a SNAP or heal sync is
  stopped as a crash would stop it, which spec 022 makes safe), the audit, the history prune and the chain-weight pass,
  and is answered only once they have terminated, their writes off the actor threads have returned and the holder of the
  import lock has ended. The wait is bounded (5 minutes): past it nothing is answered, and a later pause waits again.
  While paused, nothing the sync controller imports runs, `eth_syncing` still answers, and the state is never cleared. A
  resume starts the sync again from idle without the first start's one-shot overrides: `-Dfukuii.snap.clearDoneOnStart`
  and the checkpoint import apply once per process. `regularsync.mined.dropped.total` now carries a `reason` label
  (`import-under-way`, or `paused` for a mined block dropped while sync is paused).
- **Fence quiesce for mining and stratum (B-828, spec 023 S5b-2).** The mechanisms the admin API's `fence` and
  `unfence` will use on an ETC ingest (nothing raises the fence yet; with it down the node behaves as before). One
  fence signal, built once by the node, is read by: the import sink, which refuses a sealed block from any producer
  (built-in or mocked miner, `eth_submitWork`, stratum) with a WARN and `regularsync.mined.dropped.total{reason=fenced}`,
  and never keeps it; the PoW pending source, which builds and serves nothing (`eth_getWork` answers "no mining work
  available yet", the built-in miner finds no template, no recommit or notify push, `pending` answers none) and lets
  its kept block go; and `eth_submitWork` (refused before the work is looked up, so no solution is recorded as taken),
  `miner_start`, `qa_mineBlocks`, `admin_stratumDrain` and `admin_stratumResume`, which answer the new JSON-RPC error
  -32021 `ingest is fenced`. `MiningQuiesce` stops the built-in miner (recording whether it was told to mine) and then the
  stratum server, and after the unfence starts again only what ran; the stratum server can now be started again in the
  same process on the same JobManager (`restartStratumServer`).
- **Fence quiesce for the Engine API and state recovery (B-829, spec 023 S5b-3).** The mechanisms the admin API's
  `fence` and `unfence` will use on an ETH ingest (nothing raises the fence yet; with it down the node behaves as
  before). While the node is fenced every `engine_*` method that reads or moves the chain answers the JSON-RPC error
  -32021 `ingest is fenced`, never a payload status (`engine_exchangeCapabilities` and `engine_getClientVersionV1` are
  still answered), and the p2p import path hands no branch to the fork choice's recovery. `EngineApiListener` closes
  the Engine API listener gracefully and binds a new one around the same controller, so the fork choice, the service
  and the late bindings survive; the JWT secret is not read again, the TLS context is read again and its watch
  registered by name, a failed bind leaves nothing behind, and nothing binds once the shutdown has begun.
  `EngineApiService.clearPayloadBuildState` forgets every payload built. `StateRecovery` refuses new requests
  (`refuseNew`), drains (`drain`: the queued answered closed, the one under way ended after its block and awaited, a
  timeout raised) and takes requests again (`reopen`).
- **Stratum: `app_stratum_quiet_resends_total` counts the jobs sent again to quiet sessions (B-830, spec 031).** Each
  increment is a session that shared, then went quiet for `quiet-resend`, and was sent its latest job again (B-818).
- **Stratum event writer health is visible (B-837, spec 031).** When the outbox's writer thread dies, appends are refused
  and counted as dropped, shares keep being credited, and the consumer's feed stops with only one ERROR line logged.
  A new gauge `app_stratum_events_writer_up` (1 while it runs, 0 once it died or the outbox failed) now says so; alert on
  `app_stratum_events_writer_up == 0` for 1m. `pool_status`' `outbox.healthy` agrees with it, and the TUI Mining view
  shows "events: writer down" and raises an error alert.
- **Stratum: a listener's accept backlog is configurable (B-838, spec 031).** It was fixed at 100, which a farm
  reconnecting all at once after a restart can overflow. Each entry of `fukuii.mining.stratum.listeners` takes
  `backlog` (1 to 65535, default 1024). The kernel caps it at `net.core.somaxconn`, so raise that too for a larger one.
- **EIP-7851 code-controlled delegation at Bogotá (B-841).** From Bogotá, an ECDSA-disabled delegation
  `0xef0101 ‖ address` is a delegation indicator like EIP-7702's `0xef0100 ‖ address`: calls run the delegate's code
  and pay for its access. The key of an account holding one can neither send a transaction nor sign an EIP-7702
  authorization (the authorization is skipped). The new instruction `SETSELFDELEGATE` (provisionally `0xA7`) lets
  delegated wallet code record `0xef0101 ‖ delegate` for its own account, for 100 gas plus 9,000 when the indicator
  changes; the indicator is written when the transaction's top-level frame (or the frame transaction's frame, or the
  system call) ends successfully, and a revert discards it. An EIP-8141 frame transaction can give a sender without
  code the same delegation through the default code's set-delegate operation (selector `0xca5eb5e1`). Only chains
  with `bogota-timestamp` set are affected.
- **EIP-8151 account-code-restricted ecRecover at Bogotá (B-842).** From Bogotá, the `ecRecover` precompile (`0x01`)
  returns the recovered address only when that account's raw code is empty or exactly an EIP-7702 delegation
  indicator (`0xef0100 ‖ address`), or when the account vouches for the signature with a non-zero value in its own
  transient storage at `keccak256(keccak256("EIP-8151 vouch") ‖ hash ‖ v ‖ r ‖ s)`; otherwise it returns empty
  output, as for a failed recovery. A successful recovery costs the account access (3,000 cold, 100 warm) plus 100
  for the code read on top of the base 3,000, warms the account and records it in the block access list. A
  `STATICCALL` to `ecRecover` halts in an EIP-8141 proof frame's pure context. Only chains with `bogota-timestamp`
  set are affected; `ecRecover` on every earlier fork is unchanged.
- **EIP-8483 post-quantum registration requests at Bogotá (B-843).** After the EIP-8282 builder queues, a Bogotá
  block makes two more checked system calls, to the validator and builder PQ registration contracts, and their output
  becomes execution requests of type `0x05` and `0x06` in the requests hash and the Engine API. A missing contract or
  a failed call makes the block invalid. The addresses are the execution-specs devnet values by default and can be
  set per chain with `validator-pq-registration-request-predeploy-address` and
  `builder-pq-registration-request-predeploy-address`. `eth_config` lists both at Bogotá. Only chains with
  `bogota-timestamp` set are affected.
- **The pool refuses and evicts transactions from ECDSA-disabled senders (EIP-7851, B-844).** On chains where
  EIP-7851 is active (ETH from `bogota-timestamp`; dormant on every shipped chain), the pool refuses an
  ECDSA-authenticated transaction (types 0-4) whose sender's code is an `0xef0101` delegation, from
  `eth_sendRawTransaction` and from peers, with go-ethereum's `sender not an eoa` message. At each new head it evicts
  the pending transactions of a sender that the head has made ECDSA-disabled. ETC, Mordor, mainnet and Sepolia are
  unchanged (spec 033 T021).
- **Blob-less EIP-8141 frame transactions are gossiped (type 0x06, B-844).** From `bogota-timestamp` (ETH only;
  dormant on every shipped chain) the pool takes a peer's frame transaction through the admission local submission
  applies (static constraints, validation prefix, proof claims, then the sender's account), announces what it holds
  by hash with type byte `0x06` and its size, serves it in `PooledTransactions`, and fetches an announced type-6
  hash. A refusal never drops the peer and is counted under its rule; a refused or evicted frame transaction is
  neither announced, served nor fetched again for five minutes. A blob-carrying frame transaction is still refused
  (spec 033 T007 P4; the per-peer validation debt and the blob wrapper remain).
- **The pool takes EIP-8141 paymasters and deploy frames, and evicts in the EIP's order (B-844).** From
  `bogota-timestamp` (ETH only; dormant on every shipped chain) a frame transaction whose validation prefix pays
  through a `pay` frame, or deploys the sender's code in a `deploy` frame, is admitted from local submission or a
  reorganisation once its prefix passes the simulation: inside the deploy frame only, a creation of the sender and
  writes to the sender's storage are allowed, and the sender must end with code. Every payer's pending `max_fee` is
  reserved against its balance; a paymaster with code is used by one pending transaction at most; a sponsor without
  code is bound by the reservation alone. The reservation moves with a replacement that changes the payer, is
  released when the transaction leaves the pool (mined, replaced, evicted) and taken again by a reorganisation, also
  for a sender that has no account yet; a replacement the pool refuses leaves the transaction it would replace
  pooled. At a new head each payer keeps its highest-ranked transactions its balance covers; a full frame capacity
  (1,024 slots of 32 KiB) evicts the nearest expiry, then the lowest tip; and a transaction three consecutive payload
  builds find unpaid, on three parents, is evicted (a payload that includes it starts the count again). A peer's
  paymaster or deploy prefix is refused, without dropping the peer, until peers' code-running prefixes are opened
  (spec 033 T007 P6; B-858).
- **The pool takes EIP-8141 frame transactions from local submission (B-844, spec 033 T007 P3).** Where Bogotá is
  active (ETH from `bogota-timestamp`; dormant on every shipped chain), `eth_sendRawTransaction` admits a type-0x06
  transaction whose validation prefix the pool can evaluate without running code: proof frames to a protocol verifier,
  an optional expiry verifier frame at its canonical code, and the sender's `self_verify` by the default code, from a
  sender without code that pays for itself. The pool keeps one pending frame transaction per sender, replaced only with
  both `max_fee` and the tip raised 10%, needs a balance of `max_fee`, and drops one at a new head past its deadline or
  that spends its nonce or gives its sender code. It returns the transaction hash, and the payload builder includes
  it. Deploy frames, paymasters, contract verifiers, senders with code and blob-carrying frame transactions are refused
  with a message saying what the pool does not take yet. Frame transactions are not gossiped yet: the node neither
  announces, serves nor fetches them, and refuses one from a peer. The pool no longer prices a frame transaction's gas
  as a call's intrinsic gas, and holds its execution and state reservations against the block gas limit apart, as
  block validation does. ETC, Mordor, mainnet and Sepolia are unchanged.
  The payload builder selects a frame transaction only when its `max_fee` covers the block's base fee (and blob base
  fee), and prunes one after a failed build by its own two gas reservations, not its `max_gas`.
- **The pool simulates an EIP-8141 validation prefix that runs code (B-844).** From `bogota-timestamp` (ETH only;
  dormant on every shipped chain) a frame transaction from a sender with code, or with a proof frame to a contract
  verifier, is admitted from local submission or a reorganisation once its prefix runs, through the frame loop block
  import runs, under the mempool's trace rules: banned opcodes (`SETSELFDELEGATE` included), no state write, no
  storage read outside the sender, no call to an empty or delegated (`0xef0100`, `0xef0101`) account, and the
  required approvals. Its dependency set is recorded, and a pooled one is simulated again at a head that changes it.
  A peer's such transaction is refused, without dropping the peer, until peers' code-running prefixes are opened
  (spec 033 T007 P5; B-858).
- **The pool tracks the addresses a frame transaction's validation prefix recovers with ECRECOVER, and limits how many
  pending transactions depend on one (B-844).** From `bogota-timestamp` (ETH only; dormant on every shipped chain),
  under EIP-8151, each address a simulated prefix's ECRECOVER recovers (but `tx.sender`) is recorded with its code
  class: permitted (no code, or an EIP-7702 delegation) or rejected (any other code, an ECDSA-disabled `0xef0101`
  delegation included). At a new head the prefix is simulated again only when a recorded class changed, either way;
  before, a prefix that called ECRECOVER was simulated again at every head. Pending transactions per recovered address
  are capped in two shares: recoveries over the transaction's own signature hash (`txPool.frame-signers.sig-hash-share`,
  16) and a smaller share for any other digest (`other-digest-share`, 4), where a higher-ranked transaction may displace
  the lowest; a `pay` frame's recoveries are counted the same way, once per paymaster. A transaction over the limit is
  refused ("in-flight transaction limit reached for recovered signer"), without dropping a peer, and its count is
  released however it leaves the pool. The numbers are fukuii's policy, pending the maintainers' decision: EIP-8151
  gives none, and go-ethereum has no such limit. A peer's prefix that runs code is refused until B-858 lands (spec 033
  T007 P7).
- **Peers' frame transactions whose validation prefix runs code are accepted (B-858).** Where type 0x06 is active,
  a peer's frame transaction whose prefix runs contract code, deploys the sender or names a paymaster is now
  simulated off the pool's thread and pooled, then announced and served like any other; it was refused before.
  A transaction whose evaluation the chain head overtook is evaluated once more at the new head; if the head moves
  again it is refused with a retryable reason, and the peer is not charged.
  - Two new keys under `fukuii.txPool.frame-evaluation`, both fukuii policy, each disabled by 0:
    `peer-expiry-margin` (default 12 s) refuses a peer's frame transaction whose expiry deadline is less than that
    past the head's timestamp, with the new reason "frame transaction expires too soon" (not charged, not counted
    toward flood control); `expiry-charge-window` (default 96 s) charges the delivering peer its measured evaluation
    time, at least 40 ms, when a frame transaction it sent with that little time left expires in the pool unmined.
  - A prefix the simulation refuses charges the peer: ten times the measured time (at least 40 ms) for a rule the
    peer could have checked itself (a banned opcode, a forbidden write or read), the measured time once (at least
    40 ms) for a refusal that depends on chain state, which an honest peer one block behind can relay.
  - A peer whose transactions keep failing on this node's state reads at one head is charged 40 ms from the third.
  - Local submissions are unaffected by both keys and keep the EIP's expiry rule.
- **Fence answers `409 busy` during work it cannot pause (B-860, spec 023).** A `fence` asked while a checkpoint
  import, the combined recovery scan or the Path publish on a SNAP hand-off runs is refused before its first step,
  with nothing changed, and the answer names the work. Before, the fence waited for it at the sync pause and answered
  `504` at its bound.
- **A peer's EIP-8141 frame transactions are verified off the pool actor, with per-peer validation debt (B-871).**
  From `bogota-timestamp` (ETH only; dormant on every shipped chain), a peer's frame transaction first meets, on the
  pool actor and uncharged, every check that verifies no signature, in go-ethereum's order: the static rules, the
  sender's state, direct evaluation and the pool's own rules. It then waits in a bounded queue for its proof claims
  to be verified on the pool's own threads, one transaction of a sender per peer at a time. A claim that does not hold is the
  only refusal charged: the peer, by node id, pays `max(charge-floor, charge-factor x the measured time)`, and the
  node a share of it. go-ethereum charges claims nothing, and charges a flat 40 ms after a prefix simulation; fukuii's
  floor borrows that 40 ms. Once the claims hold, the pool decides at the head it then holds, uncharged. Above the
  ceiling a peer's frame transactions are neither fetched nor verified, and are left for other announcers until the
  debt decays. No peer is disconnected for debt. The numbers are configuration (`txPool.frame-evaluation`;
  go-ethereum's where it has the knob) and policy, pending the owner's decision. A peer's validation prefix that runs
  code is still refused (B-858). Spec 033 T007.
- **Peers that flood the txpool with transactions the node refuses are throttled, then disconnected (B-873).** Every
  transaction type, on both chain families, now follows Nethermind's `TxFloodController`. Per peer, in a 60 second
  window: past 10 refused transactions a second the peer is throttled (its Transactions and announcements are mostly
  dropped, 11 in 99 kept; answers to our own requests are still read); past 100 a second it is disconnected; one
  transaction malformed on every fork (a wrong chain id, a tip above the fee cap, a nonce of 2^64-1, an empty
  authorization list, a blob transaction without blobs) disconnects it at once. A blob transaction with the wrong number
  of proofs throttles the peer at once; the disconnect for a bad sidecar or cell proof is the earlier behaviour,
  unchanged. A frame transaction withheld for a peer's validation debt counts like any refusal. Faults of this node (a
  full verification queue, no state yet, no KZG library) never disconnect and the full queue only throttles. Trusted and
  maintained peers are exempt. Keys under `fukuii.txPool.flood-control` in `txpool.conf` (`enabled`, `window`,
  `throttle-per-second`, `disconnect-per-second`, `throttle-keep-percent`, `max-tracked-peers`, `exempt-trusted`,
  `observe-only`); `observe-only = true` counts and logs what would happen and acts on nothing. Defaults follow
  Nethermind. Metrics: flood throttled, disconnected, counted and deferred in `TxPoolMetrics`. A transaction refused for
  a reason that stays true (malformed, a signature that does not recover, an init code over its limit, a nonce below the
  account's) is remembered for a while, so the node does not fetch it again when it is announced again (B-884).
- **Transaction forwarding for non-ingest roles (B-885, spec 023 S6).** A `replica`, `archive` or `sim` process
  forwards `eth_sendRawTransaction` to its chain's ingest (`fukuii.tx-forward.endpoint`) and returns the ingest's
  answer unchanged, its errors included; it never sends a transaction to a peer. A per-process token bucket
  (`tx-forward.max-per-second`, default 50) answers `-32022 transaction forwarding rate cap exceeded` and sends
  nothing; with no endpoint the method answers `-32020`; an ingest that does not answer within `tx-forward.timeout`
  (default 5 s), cannot be reached or answers something that is not JSON-RPC gives `-32603`. `eth_sendTransaction` and
  `personal_sendTransaction` are not forwarded. New metrics: `app_txforward_requests_total{outcome}` and, on the ingest,
  `app_txpool_admission_duration_seconds{outcome}`. Only `ingest` starts in this release, so the forwarder is reached
  once followers do (spec 026).
- **Forwarding-loop guard (B-887, spec 023).** A transaction a non-ingest role forwards now carries
  `X-Fukuii-Forwarded: 1`; a `replica`, `archive` or `sim` process that receives one answers `-32020` rather than
  forward it again, and logs once that another process's `fukuii.tx-forward.endpoint` points at it. Two followers
  pointed at each other fail at once instead of looping until the timeout.
- **A peer's replacement of a pooled frame transaction is taken (B-889).** Where type 0x06 is active on an ETH chain,
  a peer's frame transaction at the sender and nonce of a pooled frame transaction now replaces it, as a local one
  does, instead of being dropped. It must raise both `max_fee` and the tip cap by `txPool.price-bump` (10%), which is
  checked before any claim is verified, so an underpriced one costs no verification. The original stays pooled and
  served until the replacement passes its evaluation, and a refused replacement leaves it as it was. The replaced
  transaction's payer reservation, paymaster count, signer uses and frame slot are credited to its replacement. The
  replaced transaction is neither served nor announced again. A peer's replacement of a transaction submitted through
  this node's RPC is said at INFO, and ages out as a peer's transaction. A frame transaction is no longer turned away
  at a nonce whose pooled transaction aged out or was removed unmined. No shipped chain activates type 0x06.
- **MCP tools, prompts and a skill for the stratum service and its managed miners (B-896, spec 031).** On an ETC node
  with stratum enabled, the MCP server has six read tools: `stratum_status`, which is `pool_status` plus the workers'
  hashrate estimate and the quiet re-send and fresh-job counters; `stratum_workers`, `stratum_found_blocks` and
  `stratum_bans`, which answer as their `pool_*` methods; and `stratum_miners` and `stratum_miner`, which show the
  managed cgminer miners as their last poll found them. Where stratum is off, the chain or role does not run it, or no
  miner is registered, they say so instead of failing. Five miner write tools, `stratum_miner_point_here`, `_restore`,
  `_restart`, `_enable_pool` and `_disable_pool`, run the functions the TUI's `miner` action runs. They are off unless
  the new `fukuii.network.rpc.mcp.miner-writes` is true (default false), and are annotated `destructiveHint`. A miner
  with `write = false` still refuses them, and each write names the pool the caller saw and sends nothing where the
  miner's pools differ. Point-here always adds this node's own listener as `<coinbase>.<name>`. Each write has a 15 s
  deadline and refuses a second write to the same miner while one runs. With `miner-writes = true` each start logs it,
  and warns where `mcp` is served on a non-loopback endpoint. `tools/list` now returns each tool's annotations. The new prompts are
  `mcp_stratum_health_check` and `mcp_stratum_miner_window`. The new skill `fukuii-stratum-operations` covers
  enabling and checking stratum, a bounded point-here window with restore, and quiet-miner triage. `mcp` now counts as
  a sensitive namespace: serving it on a non-loopback HTTP or WebSocket endpoint logs a warning at startup.
- **This node can take blob-carrying EIP-8141 frame transactions submitted to it (B-901, first slice).** The new setting
  `txPool.local-blob-frame-transactions` (default `false`) lets `eth_sendRawTransaction` pool a type `0x06` transaction
  with blob versioned hashes, sent in its EIP-7594 network form. Its sidecar is checked as a blob transaction's is:
  wrapper version 1, one blob, one commitment and 128 cell proofs per hash, at most six blobs, each commitment against
  its hash, then the KZG cell proofs; without a sidecar it is refused. The node can include it in the payloads it
  builds, with its blobs in the blobs bundle. Such a transaction stays on the node: it is not announced or served to
  peers, and it is not taken back into the pool after a reorganisation, so submit it again then. One from a peer is
  still refused. Only chains with `bogota-timestamp` set are affected, and with the setting off nothing changes.
- **Frame transactions are traced (B-921).** `debug_traceTransaction`, `debug_traceBlockByNumber`/`ByHash`,
  `trace_transaction`, `trace_block`, `trace_filter` and `trace_replayTransaction` now show the frames of an EIP-8141
  transaction, as execution-apis PR-909 describes them (unmerged, read 2026-12-13; go-ethereum does not implement it
  yet). `callTracer` returns one root call from the sender to the entry point `0x…aa`, with the transaction's gas
  limit, the receipt's gas used and an error when the receipt status is 0, over one call per frame in order: a verify
  or proof frame is a `STATICCALL`, a skipped frame says `frame skipped`, a frame that fails shows the error that ended
  it, a frame rolled back by an atomic batch shows no logs, and a frame's logs are its receipt's. The Parity trace has
  the same tree at trace address `[]` and `[i]`, `vmTrace` has one operation per frame that ran code, the opcode
  logger lists the steps of every frame at depth 1 with the receipt's gas used and `failed` when the receipt status is
  0, and `prestateTracer` includes the payer and every frame's target except a protocol verifier. A frame transaction
  that no longer replays has no trace: the method returns an error, a block trace puts the error in that
  transaction's entry, and the node logs it as an error. Before this, the callTracer showed a contract creation at an
  address that was never created, with no frames.
- **hegota-devnet-0 built in (B-929, spec 033 T009).** `fukuii hegota-devnet-0` runs ethPandaOps' devnet for the
  Hegotá upgrade (ETH only; chain id 705632405) with no files to fetch for the execution client: the chain entry, its
  genesis (hash `0x5007c225…a758`), Bogotá at 1797254880 (fork id `0x155f9ff5` before it, `0x055bc917` after) and the
  devnet's published bootnodes. The profile `conf/hegota-devnet-0.conf` is Platåberget's: Engine API on at
  `localhost:8551`, eth/70 and eth/71 on, eth/72 off (the devnet's clients disagree on type-6 transactions there),
  path storage scheme. Pair it with a Hegotá consensus client, such as `ethpandaops/lighthouse:hegota-devnet-0`, given
  the testnet directory `network-configs/devnet-0/metadata` from ethpandaops/hegota-devnets; the
  [runbook](https://docs.fukuii.com/runbooks/hegota-devnet-0/) shows the commands. The devnet is short-lived and can be
  reset or end without notice. A node that ran it from an operator entry under the same key must drop that entry
  (`custom-chains-dir`): an operator entry may not reuse a built-in key. ETC, Mordor, mainnet, Sepolia and Hoodi are
  unchanged.
- `scripts/hegota-devnet/check.py` validates a node on hegota-devnet-0 with real transactions: frame transactions,
  leanSPHINCS proofs, account upgrades, key revocation, and staking and unstaking (B-930).
  The test plan, `docs/testing/HEGOTA_DEVNET_0_TEST_PLAN.md`, lists the cases and their status.
- **Hive · hegota, an informational Hive run of the hegota-devnet-0 fixtures (spec 033 T006).** `hive-hegota.yml`
  runs the EELS consume-rlp and consume-engine simulators from the published `hegota-devnet-v0.1.0` images (pinned
  by digest) against `hive/fukuii`: tests/bogota/ on Bogota plus the Amsterdam->Bogota and Bogota blob-schedule
  scenario networks, 4,392 tests per simulator, on workflow_dispatch; a 54-test smoke on PRs that change
  it, `_hive-sim.yml` or the adapter. The hive adapter now maps `HIVE_BPO3_TIMESTAMP`
  and `HIVE_BPO3_BLOB_*`, which the simulators export for those scenario networks (gate `hive-hegota`).

### Removed
- **The Olympia EIP-2935 deployment runbook is no longer published (B-758).** Spec 032 superseded it: ETC does not
  carry EIP-2935, and Olympia Zero needs no deployment, so the page only invited a transaction no fork needs. The file
  stays in the repository for an ECIP that re-adds EIP-2935.
- **The multi-instance runtime is removed (B-812, spec 023 FR-006).** One fukuii process serves one chain: run
  `fukuii <chain>` once per chain, each with its own configuration file, datadir and ports. `fukuii runtime` now exits 2
  with a message saying so, and a configuration that still holds a `fukuii-runtime.instances` block is refused at
  start, so a reused multi-instance file is never half-read. `conf/multi-instance.conf` and the per-instance metrics
  registry (the "Bug 29" warning) are gone with it. A datadir a runtime instance used is a single-chain datadir already:
  point one process at it and it continues without a resync. `ops/barad-dur/multi-etc-mordor` now runs two services.

### Fixed
- **A payload's blobs bundle covers every blob it names, or the build fails (B-754).** The proposer's selection now
  takes a blob transaction, type 3 or a blob-carrying EIP-8141 frame transaction, only with a pooled sidecar its
  blobs bundle can be built from: one blob and one commitment per versioned hash, each commitment hashing to its hash,
  the proof count of the sidecar's version, the payload fork's per-transaction blob cap and c-kzg sizes. Proofs are
  not verified again. A transaction left out is logged at WARN. `buildBlobsBundle` used to log and drop a sidecar it
  could not decode or compute proofs for, and returned a payload whose bundle missed those blobs. It now fails the
  build. `testing_buildBlockV1` and `testing_commitBlockV1` check a caller's wrapped sidecar in full, KZG proofs
  included, and refuse a bad one with -32602. Nothing changes for valid type-3 transactions: the bundle's order, V1
  proofs, cell proofs and `blobGasUsed` stay the same. The pool still refuses blob-carrying frame transactions, as
  go-ethereum's hegota-devnet-0 pool does (B-901).
- **Custom configuration file docs (B-756).** The Node Configuration and First Start runbooks started a custom file
  with `--config` (no such flag) or `-Dconfig.file=… <network>` (the network argument loads `conf/<network>.conf` in
  place of the file), and began the file with `include "base.conf"` (no such file). They now use
  `-Dconfig.file=<file>` with no network argument and `include classpath("conf/<network>.conf")`.
- **Node Configuration runbook checked against `conf/base` (B-757).** Every key and default in it now matches the
  shipped files: it named keys the node does not read (`mining.num-threads`, `sync.max-concurrent-requests`,
  `blockchain.checkpoint-interval`, a chain-level `capabilities`), stale defaults (block cache 32 MiB for 512 MiB,
  headers per request 128 for 1024, interfaces `0.0.0.0` for `::`, peer timeouts), a file layout and load order that
  no longer exist (`base.conf`, `conf/chains/`), a `testnet-internal` network the launcher refuses, and environment
  variables nothing reads (`FUKUII_TESTMODE`). Its examples now start without a network argument, expose RPC with the
  `allow-insecure-bind` spec 030 requires, and tune with `rocksdb.memory-budget`; the chain table lists the ETH chains.
- **A transaction whose sender has deployed code is now invalid, on every chain (EIP-3607, B-762).** fukuii had no
  such check, so block import accepted these transactions; go-ethereum and core-geth have refused them, with no fork
  condition, since 2021. From EIP-7702's activation on the chain (Prague on ETH, ETC Fork 1 on ETC) a sender whose
  code is exactly a delegation designator (`0xef0100` and an address) is exempt. `eth_call`, `eth_estimateGas` and
  `eth_simulateV1` are unchanged. No block of a public chain is affected. On a private chain, a genesis that gives
  code to an account that also signs transactions will have those transactions refused.
- **ETH mainnet carried ETC's DAO fork hash (B-789).** `eth-chain.conf` named block 1,920,000 of ETC
  (`0x94365e…`) as the DAO fork header, so the handshake disconnected every ETH peer that served the real one
  (`0x4985f5…`) and kept the rest out of sync. The entry now carries ETH's hash. A datadir that v0.14.8 to v0.14.10
  recorded with the old hash has its record corrected on start instead of being refused. The entry also names the ETH
  deposit contract explicitly (B-790); it is the address the node already fell back to.
- **`conf/enterprise-template.conf` loads again (B-800, spec 024 slice 6a).** Its inline chain entry declared no
  `consensus`, `mess.enabled`, `sync.do-snap-sync` or `eip106-block-number`, so the chain registry (default since
  0.14.6) refused it at start, and the legacy loader could not read it either. The entry now declares all four
  (`ethash-pow`, MESS off, regular sync, EIP-106 never), and the profile no longer sets `mining.protocol`, which follows
  from the chain; uncomment `protocol = restricted-pow` for permissioned mining. `conf/gorgoroth.conf` no longer
  repeats the `mining.protocol` and `sync.do-snap-sync` its chain entry implies. A new test loads every shipped
  profile through the registry and its start-up checks.
- **Docs links to the devp2p specs work again (B-802).** `ethereum/devp2p` became `ethereum/network-specs` and its
  files moved (`caps/eth.md` to `execution/eth.md`, `rlpx.md` to `transport/rlpx.md`, and so on); the docs and source
  comments now point at the new paths. The Ephemery runbook drops a faucet that no longer answers.
- **Stratum: a miner that ignores its job after a found block is sent it again (B-818, spec 031).** An Etchash ASIC
  (cgminer, EthProxy) could stop hashing right after it found a block: it dropped the next head's job and idled until a
  later head, which on a chain it mines alone may take minutes. A session that has submitted shares, and then has
  submitted none and been sent no job for `fukuii.mining.stratum.quiet-resend` (15s; `0` turns it off), is now sent its
  latest job again, once per job; the miner takes it and goes on. A submit's answer is also written before any job that
  came while it was judged, as open-etc-pool and core-geth do (held at most 2 s).
- **The Engine API server stops gracefully (B-826).** Its stop unbound the listener and terminated its ActorSystem and
  IORuntime at once, so a handler in flight (an `engine_newPayload` executing a block) could be cut off, and a
  `servedPayloads` answer left incomplete kept a later `engine_getPayload` waiting; a stop that did not end in time was
  swallowed. The shutdown now answers the requests in flight (`ServerBinding.terminate`), awaits every handler still
  running, then tears the pools down, within `shutdown-timeout`; past it the pools are torn down all the same and the
  timeout is reported as the shutdown step's failure.
- **`pool_foundBlocks` no longer answers `[]` without a tracker (B-833, spec 031).** Where no found-block tracker
  exists (events off, the outbox not yet open, or the node stopping) the method answered an empty list, which a
  consumer reads as "no blocks found". It now answers `-32052` with the `data.reason` the events methods use
  (`events-disabled`, `starting`, `stopping`).
- **Stratum: a share's verification has a deadline (B-836, spec 031).** A verification thread that wedged, or a
  light-cache build that never ended, left the session waiting for its answer for ever: it read no request, kept being
  sent jobs (which kept it from idling out) and was never answered. A verification now has
  `fukuii.mining.stratum.verification.deadline` (30s; at least 1s and below `idle-timeout`); past it the session is
  answered busy (error 26), logs a WARN and counts `app_stratum_verification_timeouts_total`, and a result that
  arrives later is ignored.
- **`pool_workers` with a huge `offset` (B-840, spec 031).** `offset + limit` was added in 32-bit arithmetic, so an
  `offset` near 2147483647 wrapped to a negative bound; the page is now taken with `drop`/`take` and is empty.
- **A typed transaction for another chain is now invalid in a block (B-849).** Block import accepted a type 1 to 4
  transaction whose `chain_id` was not the chain's: the signature covers the carried id, so the sender recovered and
  the transaction ran. go-ethereum and core-geth refuse it when they recover the sender. The pool already refused
  it; now block import, the miner and the payload builder do too.
- **Frame transaction (type 0x06) JSON-RPC, closer to go-ethereum's hegota-devnet-0 branch (B-853).** The object no
  longer reports its `maxFee` budget as a per-gas `maxFeePerGas`; `eth_signTransaction` and `eth_fillTransaction`
  return `sender`, `frames`, `maxFee` and a null `maxFeePerGas`, which they lacked. The `newPendingTransactions`
  full-object subscription sends the same transaction object as `eth_getTransactionByHash`, with `type`, `chainId`
  and the fee fields, for every type.
- **Frame transactions keep their warm set and pending deletions across a precompile frame (B-854, B-851).** The
  EIP-8141 frame loop replaced the transaction's warm addresses, warm storage slots, pending deletions and created
  addresses with each frame's result. A precompile frame returns only what it added, so the frame after it started
  cold and paid cold access again, and earlier deletions were lost. The sets are now merged. Also, a transaction
  sent to a protocol verifier's address halts, and that halt now forfeits the EIP-8037 new-account state gas as
  execution gas, so the block's gas used is right. Only chains with `bogota-timestamp` set are affected.
- **Stratum: a miner that ignores its job even when it is sent again now gets a freshly built job (B-855, spec 031).**
  On the Mordor soak an Etchash ASIC (cgminer, EthProxy) ignored both the next head's job and the same job sent again
  (B-818), and idled for 18 minutes until a new head came. A session still quiet one more
  `fukuii.mining.stratum.quiet-resend` after the re-send is now sent a job for the same head with a later timestamp, so
  it has a new seal hash. ES1 miners get it with `clean_jobs` true, and a share for the earlier job still counts. This
  happens once per quiet episode, which ends at a share on the latest job or a new head. Work on an older job does not
  end it: on the soak the ASIC kept submitting the job of the block it had just found, which hid that it ignored the
  next one. The node rebuilds the head's templates at most
  once per `quiet-resend`, and `0` turns both steps off. `app_stratum_quiet_fresh_jobs_total` counts these jobs, and the
  log line `still quiet after the re-send; a freshly built job was sent` names the worker.
- **Regular sync no longer stalls one block behind on a peer that answers empty (B-856).** Headers were always asked
  of the peer of highest chain weight, and an empty answer was asked again of the same peer every retry interval. On
  Mordor, after the in-node miner sealed a block, such a peer held the node one block behind for 20 minutes and more
  while the peer that announced the next block was never asked, and the miner's job did not change. Headers are now
  asked of a peer that may hold the block, and a peer that answers empty or fails is passed over for that block until
  every peer has been asked; then all are asked again, at the same retry interval.
- **Fence waits for test-mode block imports (B-876, spec 023).** `test_importRawBlock` and `test_mineBlocks` take the
  chain-insert lock once per block and move the head outside it, so a fence could pass its barrier between two blocks
  and the import would write after the fence. Each whole import now runs inside a gate that the fence's barrier step
  drains first, within the same bound: an import admitted before the fence ends before the barrier, and none is
  admitted after.
- **A payload is no longer cut short when many pooled frame transactions fail at one head (B-891).** The engine
  payload build drops a transaction that fails at inclusion and executes again, up to eight times; from the ninth
  failure it kept only the transactions that ran before it. One block can make many pooled frame transactions
  (EIP-8141) valid at the head and invalid in the block built on it, by draining the sponsor they share or because
  their deadlines lie between the two timestamps, and nine of them ranked first then emptied the payload of every
  valid transaction behind them. When the retries are spent on a frame transaction, the build now leaves out the
  frame transactions it has not tried, with their senders' later transactions, and keeps every other transaction that
  still fits. Frame transactions are active on no shipped chain.
- **A watchdog for a peer's frame-transaction evaluation that never comes back (B-892).** The pool verifies a peer's
  EIP-8141 frame transaction off its own thread, `parallelism` (default 1) at a time, and released the slot only
  when the result came back. The evaluator completes its result on every way out, so a slot could leak if an
  `OutOfMemoryError` was thrown again inside its own handlers, and at parallelism 1 that stopped every peer's frame
  evaluation. Now a job under way for `txPool.frame-evaluation.job-timeout` (new, default 30 s, at least 1 s) is given
  up on the pool's fetch-timeout tick: its slot is released, its transaction is remembered as refused (so bytes that
  hang the evaluator are not fetched and run again for free) but neither charged nor counted by flood control, an
  ERROR names it, and a result that comes back later is ignored, so the slot is not released twice and a stale
  verdict pools nothing, even after a restart of the pool. The watchdog frees the slot, not a thread that hangs: jobs
  behind such a thread are given up in turn. Used only where type 0x06 is active (Bogota on an ETH chain), which no
  shipped chain config activates.
- **A transaction that left the pool unmined no longer blocks its nonce (B-895).** The pool keeps, per sender, the
  next nonce after the highest it holds, and dropped a peer's transaction below it unless it replaced a pooled one.
  That mark was lowered only when a block included the sender's transaction, so after a transaction aged out
  (`transaction-timeout`, 2 minutes), was pushed out by the pool's size or was removed, a peer's transaction at that
  nonce was dropped, and counted against the peer, until a block spent the nonce; the marks of such senders were
  also never released. The mark is now set again from what the pool holds of the sender whenever one of its
  transactions leaves. A transaction below the mark at a nonce the pool holds no transaction at is checked against
  the account's nonce at the head, as go-ethereum and core-geth do, and is not taken while the head's state cannot be
  read (then it is not counted against the peer). Every transaction type but type 0x06, on every chain; the drop
  came with B-875.
- **In-node stratum: pre-release review fixes (spec 031 R1, B-897).**
  - A found block is now always reported. A block was handed to import but missing from `block.found`,
    `pool_events` and `pool_foundBlocks` if its session ended while the block was verified. A disconnect, kick, ban,
    timeout or server stop could cause this. The event is still emitted after the share's `share.accepted` while
    the session is open. A block reported twice is recorded once.
  - Blank lines now count against `abuse.max-requests-per-second`, so a client flooding them is closed for a flood.
  - Only an accepted share turns on the quiet re-send (`quiet-resend`). Before, a stale submit from a login without
    hardware could trigger the re-send and the fresh-job requests, which rebuild every miner's job.
  - A stop during the listener bind (a fence during start) now unbinds the listeners, and completes only once they
    are unbound. An unfence right after it no longer fails with "address in use", and a stopped server never marks
    the pool as serving.
  - `session.closed` now reports `abuse`, not `error`, for a request line over `max-line-bytes`.
  - Text from managed miners is sanitized before it is logged.
  - A managed miner's `restart` succeeds only on cgminer's own reply or a dropped connection.
- **A blob transaction pushed out by the sidecar budget no longer leaves its sender's nonce mark behind (B-898).** The
  pool sets a sender's pending-nonce mark again whenever one of its transactions leaves unmined (B-895), but a blob
  transaction removed for the blob sidecar byte budget (`blob-sidecar-budget-bytes`), whether it was the oldest
  pushed out for room or one whose sidecar alone exceeded the budget, was not counted as leaving. Its sender kept the
  mark with nothing pooled under it, so while the head's state could not be read the sender's next transaction at
  that nonce was refused (`NonceBelowPending`), and a transaction above it was taken as if the sender had one
  pooled. Both removals now settle the mark. ETH only (blob transactions); with the head's state readable the
  account's nonce decided, as before. The eviction of a frame
  transaction (unpaid builds, the frame capacity, a payer's overflow, revalidation) and the EIP-7851 eviction of an
  ECDSA-disabled sender's transactions now settle the mark too, where they lifted it: a peer's transaction taken
  while the head's state could not be read skips the subpool reservation, so a sender can hold a legacy transaction
  beside a frame transaction, and a lifted mark let a second transaction at that legacy transaction's nonce into the
  pool beside it instead of judging it as its replacement. Frame transactions are dormant on every shipped chain.
- **A failed payload build keeps the empty block instead of handing out an id with nothing behind it (B-902).** When
  the build `engine_forkchoiceUpdated` starts failed (other than for state the unified layout no longer holds), the
  node logged it, answered VALID with a payload id, and stored nothing under it, so `engine_getPayload` answered
  "unknown payload" and the validator missed its slot. The block with no pool transaction is now built through the
  same builder and kept under the id, as go-ethereum's `buildPayload` starts every payload from its empty block, and a
  later `engine_getPayload` can still improve it from the pool. If that build fails too, no id is handed out:
  `forkchoiceUpdated` answers invalid payload attributes (-38003) with both reasons. A successful build is unchanged.
  Two `forkchoiceUpdated` calls that name the same payload at once now run one build and get the same answer; each
  used to build, and the later one replaced a payload that may already have been served.
  New metric: `engine_payload_build_fallback_total{outcome}`.
- **One pooled blob transaction whose blobs bundle cannot be built no longer empties every payload (B-903).** The
  Engine API build assembled the bundle after the block, so a fault in one transaction's sidecar failed the whole
  build. forkchoiceUpdated then kept the empty block, and every engine_getPayload rebuild failed the same way, until
  the transaction left the pool. The build now computes each selected transaction's share of the bundle before it
  executes the block. A transaction whose own sidecar explains the fault is left out with its sender's later
  transactions, logged at WARN, and the pool is told to drop it (`RemoveTransactions`). That covers a missing,
  undecodable or wrongly typed sidecar, and a blob or commitment c-kzg refuses as an argument. The rest of the payload
  is built as before. go-ethereum's miner likewise drops the sender when a transaction cannot be committed. A fault
  no transaction explains, such as c-kzg running without its trusted setup, still falls back to the empty block.
  `BlobsBundleFault` now names its culprit. The pool's admission verifies blob proofs, so only a pool bug could
  reach this. Blame is bounded: when two or more blob transactions are tried and none decodes, the node's decoder is
  at fault. Nothing is blamed and it is logged at ERROR. The payload is built from the other transactions with an
  empty bundle. A transaction the build told the pool to drop no longer makes the next engine_getPayload rebuild.
  ETH only.
- **The subpool reservation holds while the head's state cannot be read (B-907).** On an ETH chain, a peer's
  transaction from a sender the pool already holds was taken without any of the pool's rules when the head's state
  could not be read, so one sender could hold a blob transaction beside another type, or a legacy transaction beside
  an EIP-8141 frame transaction. The rules that read only the pool now apply on that path too: the subpool
  reservation (a blob and a non-blob transaction hold each other, a frame transaction holds its sender; a pooled
  nonce-gapped blob transaction holds the sender there until the state is read again) and, where set-code
  transactions are active, the authority rule. The rules that need the state (the overdraft, the delegation limit)
  still wait for it. go-ethereum's reservation reads no state either. A refusal only the missing state causes (a
  non-blob transaction held by blob transactions alone) is not counted against the delivering peer. ETC is unchanged.
- **An Osaka payload's blobs bundle serves each version-1 sidecar's own cell proofs (B-910).** The Engine API build
  computed EIP-7594 cell proofs for every blob it carried, at about 340 ms a blob. That came to 7.3 s for BPO2's 21
  blobs before any execution, at or past the consensus client's 8 s forkchoiceUpdated timeout. Every version-1 sidecar
  the build reads was verified against its commitments on the way in: by the pool's admission (local and peer), or by
  the `testing_*` namespace's check. So the bundle now carries those cell proofs as held, as go-ethereum's
  `BlockToExecutableData` does. A sidecar whose proof count is not 128 a blob is left out and blamed, as in B-903. A
  version-0 sidecar held from before Osaka still has its cell proofs computed. On a 4-core 2.1 GHz Xeon, a 9-blob
  forkchoiceUpdated build went from 3.1–3.8 s to under 0.1 s.
- **A flood-control test no longer depends on thread timing (B-912).** The test that a maintained peer named before
  the pool started is exempt from flood control sent its refusals before the peer-event bus had replayed the set to
  the pool, so on a loaded machine the pool counted them against the peer and disconnected it. The test now waits for
  the bus's replay before refusing, and for the pool to handle the refusals before it checks. Test only.
- **The VM allocation gate M15 (c) judges a pair of input sizes by its median round (B-914).** `MemoryAllocationSpec`
  kept each frame's least figure over all its rounds and differenced the two sizes. A change of the JVM's compiled
  state late in the last round then differenced them across two states, and the gate failed once in CI with no copy:
  1,101 bytes of gap against a limit of 1,024. Each of nine rounds now keeps its own figures and the median round
  decides, so one changed round is not seen and a per-CALL copy, which is in every round, still is. Test only.
- **testing_buildBlockV1 and testing_commitBlockV1 from the mempool leave out a blob transaction whose blobs bundle
  cannot be built (B-915).** One such pooled transaction made every call that builds from the pool answer -32603. The
  build now shares the Engine API build's handling (B-903): the transaction is left out with its sender's later
  transactions, the pool is told to drop it, and the block and bundle are built from the rest. Unlike go-ethereum's
  miner, the pool drops it even though testing_buildBlockV1 commits nothing, as the Engine API build does. This is the
  only leniency: a pooled transaction that fails execution still refuses the whole call with -32000, where go-ethereum
  skips its sender (B-918). A transaction list the caller hands in is still built exactly or refused, as go-ethereum
  does.
- **`callTracer` shows EIP-7708 transfer logs (B-921).** Since Amsterdam, a call or contract creation that moves value
  emits a transfer log, which the receipt kept but `callTracer` with `withLog` left out, so the trace's logs and their
  indexes did not match the receipt. The transfer log now appears in the call that moved the value, before that
  call's own logs.
- **Docker image builds no longer fetch the sbt launcher from Maven Central (B-927).** Every Dockerfile that builds
  fukuii now installs sbt from the GitHub release tarball of the version in `project/build.properties`, with retries
  and the apt repository as fallback, so a Maven Central 429 can no longer fail an image build with "shasum
  mismatch".
- **`eth_syncing` no longer reports a node at the head as syncing (B-931).** On chains that follow a consensus layer
  (ETH, Sepolia), `eth_syncing` and the console measured progress by the blocks regular sync imported itself. At the
  head the blocks arrive through the Engine API, so the current block stood still and the node said it was syncing for
  as long as it ran. The status now compares the node's stored head with the head the consensus layer names. The
  regular sync progress line and metrics follow the same numbers (B-261). ETC and Mordor are unchanged.

## [0.14.0] - 2026-12-09

### Security
- **Keys never committed (GHSA-2hxp-g38m-9mc2).** CI now refuses any tracked keystore or private key
  (`scripts/check-no-committed-keys.sh`). The sample TLS keystore once shipped under `tls/` (removed in 0.11.22) must
  be treated as **compromised**: anyone who used it should generate a new certificate with `tls/gen-cert.sh`, point
  the listener's TLS profile at the new keystore, and remove the old certificate from every client trust store that
  trusts it explicitly.
- **Beacon API on loopback in the ops templates.** The `ops/barad-dur` compose files publish the Lighthouse Beacon
  API on `127.0.0.1` only; the consensus client reaches fukuii over the compose network as before.
- **Consensus validation matches go-ethereum and core-geth on malformed transactions and payloads.** fukuii accepted
  encodings and transactions that geth and core-geth reject, so a crafted block could split a fukuii node from the
  network, and a crafted blob transaction could make a fukuii-backed validator miss proposals. Fixed: canonical RLP
  only (size and integer encodings, no trailing bytes); exact field widths for access lists, `to`, EIP-7702
  authorizations and blob hashes; an empty authorization list, an empty blob-hash list, a bad blob hash version and more
  than 6 blobs per transaction (from Osaka) are invalid; `engine_newPayload` answers INVALID for an undecodable
  transaction; blob transactions need their sidecar to enter the pool or a built payload. Advisories GHSA-mc9c-xh2h-84w3,
  GHSA-934q-p7v4-7crp, GHSA-xgrh-7vgh-5465 and GHSA-c5w7-4v2m-4v73. Upgrade every node.

### Changed
- **ETC and Mordor no longer advertise a placeholder next fork (#2215, spec 032, B-693).** Past Spiral, the fork id's
  `next` was the far-future Olympia placeholder 10^18; it is now none, as core-geth advertises. Fork hashes are
  unchanged, and peers still sending 10^18 (older fukuii) are accepted under EIP-2124.
- **ETH London has its own key, `london-block-number` (#2215, spec 032, B-694).** On network-type = eth chains
  (mainnet, Sepolia, Hoodi, Platåberget, Ephemery, hive) London used to be configured as `olympia-block-number`;
  the shipped confs and hive's `fukuii.sh` (`HIVE_FORK_LONDON`) now use `london-block-number`. A custom ETH chain conf
  that still sets `olympia-block-number` keeps working for one release, read as London with a deprecation warning;
  setting both keys to different blocks, or `london-block-number` on an ETC chain, refuses to start. A file in
  `custom-chains-dir` that fails to load now stops the node, with its path and the reason, when it is the selected
  network's file or shadows a built-in name (it used to be skipped: the built-in conf ran in its place, or the node
  later failed with "not configured"); other broken files are still skipped with an error. EIP-1559 (base
  fee, the header's `baseFeePerGas`, type-2 admission, the miner template and EIP-3529's refund cap) is now decided
  in one place for both chain families. On ETH a block that carries a transaction type before that type's fork is
  now invalid, as in go-ethereum (it was accepted): type 1 before Berlin, type 2 before London, type 4 before Prague
  (type 3 before Cancun was already refused). ETC consensus is unchanged. `eth_config` on an ETH chain whose head
  is before Shanghai answers `current: null`, as go-ethereum does, instead of a block-numbered entry with Olympia's
  precompiles; a head timestamp of 0 is read as it is (it was replaced by the wall clock, which answered the last
  scheduled fork as current on a genesis-at-0 chain). `admin_nodeInfo` and the start-up milestone line name the fork "London" on ETH chains instead of
  "Olympia".
- **The EVM asks its config which EIPs are on, one flag per EIP (#2215, spec 032, B-695).** Internal, no behaviour
  change on any chain. Opcodes and precompiles read per-EIP flags (EIP-2929, 2200, 1283, the KZG, BLS12-381 and
  P256VERIFY precompiles, EIP-7823 and 7883) set by the fork that carries each EIP, instead of re-deriving the ETC or
  ETH fork from the block number; Amsterdam's single switch is split into one flag per execution EIP (2780, 7708,
  7778, 7928, 7954, 7976, 7981, 8037, 8038, 8246; 7843 and 8024 are read off the opcode table). On ETC the config is
  composed Spiral (or Olympia) → Bastion → Olympia Zero → Frames from the block's own number and timestamp; the three
  overlays are empty until the slices that schedule them. A test compares every flag and the precompile set with
  what the previous code derived, on every shipped chain conf at every fork boundary.
- **`UInt256` is four `Long` limbs, not a `BigInt` (B-049, spec 021 S1).** Every EVM word was a `BigInt` wrapper,
  so each `ADD` or `MUL` allocated a `UInt256`, a `BigInt`, a `BigInteger` and its `int[]`. A word is now one
  48-byte object of four little-endian limbs, and the arithmetic runs on limb kernels written once in
  `UInt256Kernels`: `+`, `-`, `*`, `&` and `<<` allocate 48 bytes per result, and `div`, `mulmod` and `**` 272 (one
  fixed 26-limb scratch for Knuth's Algorithm D and the 512-bit `MULMOD`), where they took 178 to 590 bytes, and
  `**` 41,218. Results are byte-identical to the old type: a differential suite compares every member with the old
  `BigInt` implementation on 10^7 generated cases per operation, with 0 differences. Behaviour changes only off the
  EVM's paths: the `<<`, `>>` and `sshift` members now give EIP-145's result for a shift of 256 or more, as the
  `SHL`, `SHR` and `SAR` opcodes always did (they now share one guard), and the unused `/` is gone (`div` replaces
  it). No release is cut from a `staging` commit that has this change without spec 021 S2 (forge's S8 rule).
- **The EVM's hot paths stop converting words to `BigInt` (B-049, spec 021 S2).** S1 made `UInt256` four `Long`
  limbs; S2 removes the `BigInt` round trips that were left on the paths every block runs. Memory-expansion gas
  (`calcMemCost`) works on the words, in the same order, with the same out-of-gas sentinel; `wordsForBytes`,
  `JUMP`/`JUMPI`'s destination check, `CLZ`, `SAR`'s sign, `BLOBHASH`'s bound and `BALANCE` read the limbs;
  `SLOAD` and `SSTORE` convert their key and value once per call instead of up to eleven times; and `debug_trace*`
  structLog stacks and `trace_*` vmTrace pushes render each word's hex from its limbs. On small operands these paths
  now allocate nothing (a structLog stack word 328 bytes, from 2,985). Gas, state and trace output are unchanged:
  the opcode pins, the ETC `SSTORE` golden and every trace golden are byte-identical, and the new members match the
  expressions they replace on 10^7 generated cases each. `UInt256.toSign` is gone; `isNegative` replaces it.
- **The EVM stack becomes a word stack (B-049, spec 021 S3).** The interpreter's stack was an immutable list of
  `UInt256` objects, so every push, pop, DUP and SWAP built new cells and every arithmetic result was a new object.
  It is now one mutable array of 64-bit limbs per call frame, starting at 16 words and growing to the 1,024-word
  limit, and the arithmetic opcodes, PUSH, DUP, SWAP and EIP-8024's EXCHANGE work on its slots in place: on the
  stack they allocate nothing (ADD, MUL, DIV, MULMOD, EXP, SHL, DUP, SWAP and PUSH32 measured at 0 bytes per step,
  from 96 to 656). Gas functions only read the stack; every instruction checks before it changes it, so each error
  leaves the stack it always left; and the EIP-8037 state-gas shortfall restores the operands it consumed. Tracers
  see a snapshot of the stack from before each step. Gas, state and trace output are unchanged on ETC and ETH: the
  opcode pins, the ETC (config, block) matrix rows and every `debug_trace*` and `trace_*` golden are byte-identical,
  a new golden pins CREATE2's initcode-limit step, and each in-place kernel matches the `UInt256` operation it
  replaces on 10^7 generated cases.
- **EVM memory becomes a mutable per-frame buffer (B-049, spec 021 S4).** The interpreter's memory was immutable, so
  every MSTORE, MSTORE8, copy opcode and MCOPY copied the whole memory written so far: with 1 MiB written, one MSTORE
  allocated about 1 MiB. Memory is now one growable byte buffer per call frame, written in place: with 1 MiB written,
  MSTORE, MSTORE8 and MLOAD allocate about 160 bytes per step. MLOAD and MSTORE move the word straight between memory
  and the stack, MCOPY is an in-place memmove, and SHA3 still streams never-written memory instead of materialising
  it. Bytes leave the buffer as owned copies only where they are paid for or kept (LOG data, RETURN and REVERT data,
  CREATE initcode, a precompile's output); a CALL's input is passed as a read-only view, so a loop of CALLs does not
  copy its input on every call. The gas a CALL forwards is still fixed from the memory size before the step, and every
  failing path leaves memory as it was. Gas, state, receipts and trace output are unchanged on ETC and ETH: the memory
  differential against the old implementation, the path rows on every ETH fork and ETC era, and every `debug_trace*`
  and `trace_*` golden are byte-identical. A new CI check keeps tracers from reading the pre-step state's memory.
- **Readers of the same block behind the head share one permit (B-598).** Each request used to take a permit of its own, so eight concurrent traces of one block took eight permits against a cap of four, and the rest were refused with `-32005`. The permit is now taken once for each distinct block: the first reader of a block takes it, later readers of that block share it, and the last to finish gives it back. The cap counts distinct blocks and is `state.overlay.max-reads-behind-head` (default 4, at least 1). Nothing waits: a fifth distinct block is still refused at once, and the `-32005` text now says the client should retry shortly. At most `state.overlay.max-sharers-per-block-behind-head` (default 16, 1 to 64) requests share one block's permit, because each may hold an unkept index of its own while the disk moves; the memory worst case is the product of the two keys and 64 MiB.
- **The public Tracker page is retired and the backlog moves to a private repository (B-599).** The shared backlog is
  now `backlog.yaml` on the `tracker-fukuii` branch of the private `chippr-robotics/chippr-tf-modules`, shared with the
  organization's other projects, and `docs.fukuii.com/development/tracker/` is a short pointer page instead of a
  rendered burn-down. Contributors with access keep using `scripts/backlog/backlog.py`, now a copy vendored from
  tf-modules (`scripts/backlog/vendor.sh` refreshes or checks it). External contributors use GitHub issues. The
  agent eval suites left the repository the same way: `.claude/evals/` is removed, and the sprint-retro skill reads
  them from `FUKUII_EVALS_DIR`.
- **The built-in PoW miner seals the node's one template (B-626).** It built a block of its own on each round, beside
  the template `eth_getWork` serves and `pending` shows, with another coinbase and another timestamp. core-geth's worker
  hands the block it committed to its sealer, the same block its remote sealer gives as work. Now the built-in miner
  seals the pending source's template: built on a settled head, for the etherbase, again on each new head and at the
  recommit interval while a miner works on it, so internal and remote mining work on one template per head. A round that
  finds no template (the head is moving, the node is syncing) waits for a turn rather than asking again at once. As
  `eth_getWork` (B-648), the built-in miner no longer mines without an etherbase an operator chose (`mining.coinbase`
  or `miner_setEtherbase`; the shipped default counts as none): it logs why it waits, as core-geth's "Refusing to mine
  without etherbase". The sync gate (B-424) is unchanged.
- **The pending block is built again for new transactions at core-geth's recommit interval, while work is served
  (B-627).** `mining.recommit-interval` defaulted to `0s` (never) and, set, only aged a block out for the next reader,
  which rebuilt it with the clock's timestamp. Now the default is core-geth's 2 s, and an interval below 1 s is raised
  to 1 s as core-geth sanitizes it (0 no longer means off). As in core-geth's `newWorkLoop`, the block is built again on
  that interval only while work is served (`eth_getWork` was read within `miner-active-timeout`, the built-in miner is
  mining, or the node pushes its work to `mining.notify-urls`, B-672) and only if the pool took in transactions since
  the block was built, and it keeps the timestamp, and so the difficulty, of the first block built on that head. The
  work notifiers are told of each such block, once for a sealhash.
- **An Engine API node's pending block takes `mining.header-extra-data`, and its builds log apart (B-631).** The
  pending block's extra data is the node's `mining.header-extra-data`, geth's `miner.ExtraData`; it used to be a fixed
  `fukuii`, which is also the shipped default. Pending builds log as `Pending build on block …` and payload builds as
  `Proposer build on block …`. A pending build's per-build lines are logged at DEBUG, because a client that polls
  `pending` makes a build every 2 s. These are the pool selection, the transactions it leaves out, and a rebuild on a
  fresh state view. Its warnings stay at WARN. A pending build that cannot run even the empty block now logs a WARN
  saying there is no pending block, not the payload builder's ERROR. Payload extra data is unchanged, and payload
  builds keep their log tag and levels.
- **The build's memory is sized from measurements and given back when idle (B-632).** Compiling the root module's
  1,188 test sources is the build's one peak: about 5.3 GB of live heap, 5.8 GB in a `compile-all` JVM. sbt's 6 GB heap
  ran it at 90-95% occupancy, close to the OOM of B-297.
  - `.jvmopts`: `-Xmx8g`, with G1 named. A full, compacting GC after 60 s with no GC lets an idle sbt shell give the
    compile peak back: 7.6 GB of RSS fell to 2.4 GB, in a 0.3-0.5 s pause. The code cache and metaspace caps are 512m,
    two to four times the measured use (137 MB and 235 MB).
  - The forked test JVM gets `-Xmx3g` and G1. Before, the JVM took a quarter of the host's RAM, so the heap depended on
    the machine. Measured over most of Tier 1 and the SlowTest suites, it peaks at 1.46 GB. A job that needs more sets
    `FUKUII_TEST_HEAP`; the EEST corpus job sets 4g, the heap it had before.
  - `eest-amsterdam.yml` and `ethereum-tests-nightly.yml` no longer set `SBT_OPTS=-Xmx6g`. The sbt launcher applies
    `SBT_OPTS` after `.jvmopts`, so it overrode the build's heap, and it never reached the forked tests.
  - The peak grows by about 4.5 MB per root test source (991 files on 2026-11-16, 1,188 on 2026-12-02). A heap size
    does not bound it; splitting the root's test compilation does.
- **The root module's test sources compile in nine runs, not one (B-633).** Scala 3 keeps every file of a compiler run
  live until the backend, so compiling all 1,198 root test sources at once peaked at about 5.8 GB of sbt heap and grew
  about 4.5 MB per file (B-632). The root's `Test` now compiles the shared fixtures and helpers, and eight sbt projects
  (`rootTestsSnap`, `rootTestsBlockchain`, `rootTestsConsensus`, `rootTestsVm`, `rootTestsJsonrpc`,
  `rootTestsNetwork`, `rootTestsDb`, `rootTestsConsole`) compile the suites by package; the largest holds about 18% of
  the test code. No file moved: `project/TestUnits.scala` selects the files.
  - Commands keep their meaning. The root aggregates the units for `test`, `testOnly`, `testQuick`, `Test / compile`,
    scalafmt, scalafix and `clean`, so `compile-all`, `testOnly *Foo*`, the test tiers, `formatAll`, `formatCheck`,
    `pp` and the CI jobs cover every unit. Packaging, `run`, `Test / runMain`, `coverageReport` and IntegrationTest stay
    the root's alone.
  - Each unit's tests fork with the root's options, in the repository root, and write JUnit XML to
    `target/test-reports`.
    sbt runs at most two compilations and one test JVM at a time.
  - A suite that uses a definition in another unit's suite file fails to compile with "Not found": move the definition
    to a fixture file, or list the suite file in `TestUnits.sharedSuites`.
  - The sbt heap is back to `-Xmx6g` (`.jvmopts`): a clean `compile-all` with the split peaks at 3.7 GB after GC, where
    the single run needed 5.8 GB and 8g (B-632).
- **An ETH chain conf with forks out of order no longer loads (B-705).** On a `network-type = eth` chain, fukuii
  applies go-ethereum's `CheckConfigForkOrder` (params/config.go, v1.17.11) to the forks from London on: a conf that
  schedules `shanghai-timestamp` without `london-block-number`, or a later timestamp fork without
  `shanghai-timestamp`, or two timestamp forks out of fork order (shanghai, cancun, prague, osaka, bpo1, bpo2,
  amsterdam, bogota, bpo3..bpo5) is refused at start. Cancun onwards stay optional, as in go-ethereum, so
  `osaka-timestamp` without `prague-timestamp` still loads. Every shipped ETH conf and hive's fork shapes load as
  before.
- **The startup milestone line names the timestamp forks and ETC's forks after Spiral (B-716).** `Protocol schedule
  milestones` listed the block-number forks only. It now adds, after them, the ETH timestamp forks a chain schedules
  (Shanghai to BPO2, Amsterdam, Bogotá and BPO3..BPO5, as `Shanghai:time=1677557088`) and, on ETC, Bastion, Olympia
  Zero and Frames when scheduled, by block (`Bastion:25000000`) or by timestamp. The TUI's Chain view reads the same
  list of names (`MilestoneLog.namedMilestones`); what it shows for the shipped chains is unchanged.
- **An ETH chain conf with its block forks out of order no longer loads (B-720).** go-ethereum's
  `CheckConfigForkOrder` (params/config.go, v1.16.4), applied from London on since B-705, now covers the block forks
  before it, on `network-type = eth` chains only: Homestead, the DAO fork (optional), EIP-150, EIP-155, EIP-158
  (`eip161-block-number`), Byzantium, Constantinople, Petersburg, Istanbul, Muir Glacier (optional), Berlin, London,
  then Arrow Glacier, Gray Glacier and the merge netsplit (optional). A fork scheduled while an earlier non-optional one
  is not, or at a lower block than the fork before it, is refused at start; a block at or above 10^18 counts as not
  scheduled. Every shipped ETH conf, the Ephemery confs and hive's fork shapes (every fork up to the tested one set)
  load as before; ETC confs are not checked.
  - **Operators:** your own ETH-type conf (one in `custom-chains-dir`) that go-ethereum would refuse now refuses to
    start, and the error names the two forks. Fix it by scheduling the earlier forks (at 0 for a chain that starts at a
    later fork), or by setting the ones it does not use to `"1000000000000000000"` (10^18, "never"), or `dao = null`
    for the DAO fork.
  - `testmode.conf` no longer inherits mainnet's DAO fork (block 1,920,000, after its EIP-150 at 0): it sets
    `dao = null`.
- **ETC's forks after Spiral are now ETC Fork 1 and ETC Fork 2 (B-760; user decision 2026-12-08 on ECIPs discussion
  #593).** Scheduled on no shipped chain (ETC, Mordor and Gorgoroth set no key), so every shipped chain's blocks, state
  roots and fork id are unchanged.
  - **ETC Fork 1** (`etc-fork-1-block-number` or `etc-fork-1-timestamp`): the EVM set spec 032 called Bastion
    (EIP-1153, 5656, 6780, 2537 at 0x0b-0x11, 7823, 7883, 7939, 7951), the zero-base-fee fee market it called Olympia
    Zero (EIP-1559 with the base fee pinned to 0, EIP-3198) and EIP-7702. Transaction types 0, 1, 2 and 4 are valid
    from Fork 1. Type 3 is invalid at every ETC block, now also where an ETC chain conf declares a Cancun timestamp
    (block validation and the pool's type gate both refuse it on `network-type = etc`). EIP-7702 reuses the ETH implementation, gated on Fork 1's block or timestamp
    rather than ETH's Prague timestamp.
  - **ETC Fork 2** (`etc-fork-2-block-number` or `etc-fork-2-timestamp`): EIP-7623 (the calldata floor) and EIP-7825
    (the 2^24 per-transaction gas cap). It requires Fork 1, at or after it, and is active in a block only where Fork 1
    is. EIP-8141's ETC profile (type 6) is not implemented yet, so type 6 stays invalid on ETC.
  - **Config.** The keys `bastion-*`, `olympia-zero-*` and `frames-*` are retired: a chain conf that sets any of them
    (any value, `null` included, on either network type) refuses to start, and the error names the key that replaces
    it. The refusal of `olympia-block-number` and `london-block-number` on ETC now names `etc-fork-1-*`.
  - **`eth_config`, logs, TUI and `admin_nodeInfo`** name the forks "ETC Fork 1" and "ETC Fork 2". `eth_config` lists
    a row for Fork 2 too (Frames had none).
  - **`scripts/etc-private-net`.** `--bastion-block` and `--olympia-zero-block` are refused; use `--etc-fork-1-block`
    (and optionally `--etc-fork-2-block`). An existing net directory must be re-initialised with `init.sh --force`.
- **The full Hive pass runs weekly on staging, not on promotion PRs.** `hive-full.yml` (~58 jobs, ~150
  runner-hours) no longer runs on a `hive-full`-labelled pull request to main, where it starved the required
  engine and smoke jobs of runners for ~7.5 h on #2236. It runs on Saturdays at 08:00 UTC against `staging`, one
  pass at a time, and a red scheduled verdict opens an issue labelled `automated`; `workflow_dispatch` stays for a
  check before a release. `_hive-sim.yml` gains an optional `ref` input for the fukuii ref it builds.

### Added
- **Bastion and Olympia Zero gate their EIPs on ETC (#2215, spec 032 slice 4, B-696).** Scheduled on no shipped
  chain; every shipped chain conf runs as before. A chain conf that sets `bastion-{block-number,timestamp}` gets
  ECIP-1130's EVM set from that block: TLOAD/TSTORE (EIP-1153), MCOPY (5656), CLZ (7939), SELFDESTRUCT only in the
  creating transaction (6780), the BLS12-381 precompiles at 0x0b-0x11 (2537), P256VERIFY at 0x100 (7951) and the
  MODEXP changes (7823, 7883). One that sets `olympia-zero-{block-number,timestamp}` gets the EIP-1559 header and
  type-2 transactions with the base fee pinned to 0 (ECIPs PR #592): the header field is required and must be 0,
  BASEFEE returns 0, the gas limit has no elasticity at activation, and no base fee is burned or credited. Either may
  come first, or both at once. Olympia Zero is refused beside a reachable `olympia-block-number`.
  - EIP-2935 (the parent hash written to the history contract) and EIP-7935 (the 60 M gas target) are no longer
    switched on by Olympia: no ETC fork carries them. `eth_config`'s ETC Olympia entry no longer lists
    `historyStorage`.
  - ECIP-1100 MESS's second window no longer falls back to `olympia-block-number`; it opens only at
    `mess.ecbp1100-reactivate-block-number` (gorgoroth now declares it at 10^18, as etc and mordor do).
  - A Bastion + Olympia Zero devnet conf for testing: `src/test/resources/spec032/devnet`.
- **Dormant `bogota-timestamp` for Hegotá's execution-layer fork (B-697, spec 032 slice 7).** A chain config may set
  `bogota-timestamp` (genesis `bogotaTime`, go-ethereum `BogotaTime`); no shipped chain does. Bogotá enters the fork id
  after Amsterdam and before BPO3, in go-ethereum's order; inherits its blob parameters like Amsterdam (it has no
  `blob-schedule` entry of its own); runs Amsterdam's EVM rules until EIP-8141 lands; and is listed by `eth_config`,
  the console's fork timeline, the Ephemery genesis mapper and hive's `HIVE_BOGOTA_TIMESTAMP`. A config that sets it
  without `amsterdam-timestamp`, before Amsterdam or after BPO3 is refused at start. Engine API methods are unchanged.
- **ETC fork schedule by block number or timestamp (#2215, spec 032 slice 1, B-693).** A chain config may schedule the
  ETC forks Bastion, Olympia Zero and Frames with `<fork>-block-number` or `<fork>-timestamp` (`bastion`,
  `olympia-zero`, `frames`). The node refuses a schedule the fork id cannot express: both keys for one fork, Bastion
  and Olympia Zero of different kinds, Frames before or without both, or any of the keys on an ETH chain. A scheduled
  fork enters the EIP-2124/6122 fork id, and the Bastion and Olympia Zero rules activate on it when it is set. Frames is
  scheduled but not yet active. No shipped chain (ETC mainnet, Mordor) sets a key.
- **Mordor checkpoint pinned.** Mordor now pins the hash of block 17,488,374 (`checkpoint-expected-block-hash`), the first
  published Mordor format version 2 archive, checked against a core-geth node. A fresh Mordor node can import it with
  `fukuii.sync.checkpoint-sync-url = "https://storage.googleapis.com/fukuii-checkpoints/mordor/mordor-17488374.checkpoint"`
  (861 MB, SHA-256 `99b164c9b17a589fdfd764bd9179fc462d75f8756446e683ef6fdad303d0840f`) and no expected hash of its own.
- **History cutoff on a fresh datadir: `fukuii.history.chain` (B-552, spec 018 C9a PR3).** A new `history.conf` key
  says which block bodies and receipts a node keeps: `none` (the default on every chain, as go-ethereum's `all`), a
  named point of the chain file (`merge`, `prague` or `osaka` on ETH mainnet and Sepolia, `prague` or `osaka` on Hoodi,
  each go-ethereum's block and hash; go-ethereum's `postmerge`, `postprague`, `postosaka` and `all` are accepted), a
  custom `"<number>:<hash>"`, or `pivot` on a datadir with a recorded SNAP hand-off. The policy is checked before
  anything starts: a mode the chain has no point for, a malformed point, a datadir that keeps less than asked, a
  canonical block at the cutoff with another hash, and `pivot` with no pivot to take refuse the start with one line.
  With a cutoff the backfill still downloads and checks every header from genesis (the header at the cutoff against the
  configured hash), but asks for and stores no body or receipt below it; its cursors never go below it. JSON-RPC answers
  `4444 pruned history unavailable` for block contents below the cutoff, whether still stored or not (block, receipt,
  transaction-by-block, uncle and raw methods, `debug_traceBlock*`, `trace_block`, `eth_getLogs` and the other range
  methods from below it, `eth_feeHistory` with reward percentiles), answers headers at every height, `null` for a
  transaction or receipt by hash, resolves `earliest` to the cutoff, and reports `max(cutoff, earliest held)` in
  `eth_capabilities`; GraphQL does the same with `extensions.errorCode`, and `engine_getPayloadBodiesBy*` answer
  `null` there. Peers asking for bodies or receipts below the cutoff are answered as go-ethereum answers for pruned
  history. `engine_newPayload` for a block this node already has below the cutoff answers SYNCING or ACCEPTED without
  executing or storing it again. Nothing is deleted yet: a datadir that holds history below a new cutoff keeps the rows
  (answered 4444) until the prune lands. ETC and Mordor `spiral` points follow in the next C9a PR.
  - GraphQL errors now carry their `extensions` (`classification`, `errorCode`, `errorMessage`): sangria hands its
    user-facing errors to a handler GraphQLService did not set, so every error lost them.
  - GraphQL root `logs` refuses a range longer than 1,024 blocks with `-32602 exceed maximum block range 1024`
    (go-ethereum's wording for its range limit) instead of answering the first 1,024 blocks without a word.
- **History cutoff `pivot`, and `spiral` on ETC and Mordor (B-552, spec 018 C9a PR4).** `fukuii.history.chain =
  "pivot"` now works on a fresh datadir: the SNAP hand-off at pivot P records the cutoff P + 1, anchored on P's hash
  (P + 1 is not stored at the hand-off, and a proof-of-work reorg may replace it), in the same synced write that marks
  SNAP done, with the backfill cursors at P; a checkpoint import at C records C + 1 anchored on C the same way. The
  header download from genesis still runs, so the pivot's total difficulty stays exact; no body or receipt below the
  cutoff is fetched, except the five ommer-window bodies below the pivot, which are kept. After an escalation, a
  re-SNAP to P2 keeps the cutoff when every block from it to P2 is held on P2's chain (judged by parent hashes), with
  its anchor moved onto that chain; otherwise the cutoff rises to P2 + 1, written before the hand-off and acknowledged
  by the chain downloader that is alive (never written over a live one; a long walk runs off the SNAP actor's thread).
  The cutoff is never lowered. A heavier branch that forks below the anchor is followed: the anchor is this node's own
  record, not a configured point, so the header download no longer refuses it. `pivot` is refused only where a sync
  from genesis is certain (SNAP off and no checkpoint import) or on a datadir synced without a recorded pivot, or
  whose anchor block the chain it follows has left (refused as that); a node that falls back to a sync from genesis
  records nothing and runs as `none`, with one WARN. On a proof-of-stake chain `pivot` logs one WARN about the
  consensus client's block-serving window while its cutoff is inside it, naming Lighthouse's `--prune-payloads=false`,
  Prysm's `--save-full-execution-payloads` and the chain's named points. `spiral` resolves on ETC mainnet (19,250,000)
  and Mordor (9,957,000) to the hashes forge signed (T329); the number is read from `spiral-block-number`. `none`
  stays the default and writes nothing. The EG-12 run harness now runs every node with `fukuii.history.chain = none`
  and refuses any other value.
- **History prune, compaction and the transaction-index window (B-552, spec 018 C9a PR5).** With a history cutoff set
  (`fukuii.history.chain`, off by default), a background prune now deletes the block bodies, receipts and
  transaction-index rows below it, so a node can keep less. It is owned by the sync controller, runs beside regular sync
  on a node that full-synced as well as one that SNAP-synced, never while SNAP runs, and stops on an escalation and a
  re-SNAP. It deletes only below `min(cutoff, head - 90,000)`, in bounded batches that are atomic with their cursor and
  built under the lock the Engine API and the importer take for the canonical index; an index row is deleted only if it
  names the block being pruned. A kill at any point resumes from the cursor and ends where an uninterrupted run ends.
  The genesis body, headers, the number index, chain weights and block-access lists are never deleted. The space comes
  back through a compaction in 256 slices per namespace (`fukuii.history.prune.compaction-pause` apart), resumed from the
  slice recorded in AppState. `history.earliest` now carries the cutoff's hash once a prune has ended. A new setting,
  `fukuii.history.transactions` (default 0, which deletes nothing), keeps only the last W blocks in the transaction
  index: a lookup by hash below the window answers null, the backfill stores older bodies without index rows, and raising
  W or setting it back to 0 indexes the blocks again. `eth_capabilities` reports the window as go-ethereum does. A gap
  below the cutoff and 90,000 below the head is logged at WARN, not ERROR. Metrics `app_history_*`; operator guide in
  `docs/operations/history-expiry.md`.
- **`fukuii cli state-fault-inject`, the EG-5 fault-injection tool (B-600, spec 018 T257).** On a stopped node's
  unified state layout it deletes rows, corrupts bytes and moves nodes to a wrong position (counts and seed given,
  never the anchor, the AppState markers or block data), writes a JSON manifest of every change, and with `--verify`
  checks after the audit that each injected position holds a correct node and the whole state walks clean from the
  anchor. It refuses without `--i-understand-this-destroys-data`, on a mainnet datadir without `--allow-mainnet`, on a
  datadir with no path-live layout, and while another process holds the database. `--owe-audit` owes the audit one more
  pass (`AppStateStorage.oweAuditPass`), so a datadir whose audit has run clean is looked at again. The procedure is
  `specs/018-storage-engine-consolidation/baselines/eg5-procedure.md`.
- **CI warns before sbt's heap runs out (B-635).** The CI compile step logs the sbt JVM's GC, and
  `scripts/ci/sbt_heap_headroom.py` reads the log: when the heap left after a GC passes 85% of `-Xmx`, the job shows a
  warning, and the job summary always shows the number. It never fails the build. Compiling the root's test sources is
  the peak and grows with every test file (B-632); on B-632's logs the check reads 69% at the current 8g and 88% at 7g.
- **Hoodi schedules Amsterdam (Glamsterdam) (B-691).** `hoodi-chain.conf` sets `amsterdam-timestamp = 1797361944`
  (2026-12-15 19:12:24 UTC, Gloas epoch 143616), the value in eth-clients/hoodi `metadata/genesis.json`, go-ethereum
  v1.17.11 and Besu 26.11.3. From that time a Hoodi node runs the Amsterdam rules and advertises fork id
  `0x3ae0b2e6` (next 0); before it, BPO2 heads advertise `0x23aa1351` with next `1797361944`, as go-ethereum's
  `core/forkid` tests pin. Blob parameters stay at BPO2's 14 / 21 / 11684671. A Hoodi node must run this release
  before the activation time, or it stops following the chain at the first Amsterdam block.
- EIP-8141 frame transactions, first part (ETH Bogotá, pinned at EIPs PR-12714 @ 75fa26cc; dormant, no shipped chain
  declares `bogota-timestamp`): the type-0x06 transaction (codec, signature hash, identifying hash, static constraints,
  validity before execution), its receipt (consensus, eth/68 and eth/69 forms, storage), the claim-only protocol
  verifiers (secp256k1, P-256, leanSPHINCS) and leanSPHINCS verification at EthLib f0e41b61, the frame execution loop
  (proof frames and the pure context, per-frame execution and state gas pools, state-gas attribution, atomic batches,
  settlement, two-dimensional block accounting), APPROVE (0xaa) and TXPARAM..HASCLAIM (0xb0..0xb4), and the default
  account code. A message call to a verifier address halts from Bogotá. The pool still refuses type 0x06 on every
  chain; blob accounting in the header, RPC frame data and fixtures are still to come. Conformance matrix:
  `docs/specifications/FRAME-TRANSACTIONS.md`.
- **EIP-8141 frame transactions in JSON-RPC (B-733).** A type-0x06 transaction object (`eth_getTransactionByHash`, by
  block and index, full blocks, pending) now carries `from` (the sender), `maxFee`, `nonceKeys` (EIP-8250),
  `blobVersionedHashes` and the `frames` (`mode`, `flags`, `target`, `executionGas`, `stateGas`, `value`, `data`), and
  no `v`/`r`/`s`. Its receipt (`eth_getTransactionReceipt`, `eth_getBlockReceipts`) carries `payer` and
  `frameReceipts` (`status`, `gasUsed`, `executionGasUsed`, `stateGasUsed`, `logs`), and shows `blobGasUsed` and
  `blobGasPrice` when the transaction has blob versioned hashes. Field names follow execution-apis PR-907 (at
  8e187368); `maxFeePerGas` also carries the fee budget, the name go-ethereum's RPC input uses.
- **EIP-8141 frame transactions carry their blob sidecars on the wire and in `engine_getPayload` (B-741, B-752).** A
  frame transaction (type 0x06) with blob versioned hashes now travels in `PooledTransactions` in the EIP-7594
  network form, `0x06 || rlp([tx, 1, blobs, commitments, cell_proofs])`, as EIP-8141's Networking section requires.
  Its wrapper version must be the single byte 0x01, and each commitment must hash to the tx's versioned hash. That
  includes eth/72's blob-less form. A frame tx with no blob versioned hashes stays plain. Refused: one sent wrapped, one
  carrying blobs sent unwrapped, and the EIP-4844 four-item wrapper. As for a type-3 tx, a `Transactions` message that
  carries a blob-carrying frame tx is dropped, along with the peer that sent it. `eth_sendRawTransaction` and
  `testing_*` decode the same network form. The getPayload blobs bundle now includes a frame tx's blobs in block order,
  so the bundle lines up with the payload's versioned hashes. The proposer includes a blob-carrying frame tx only when
  it holds the tx's sidecar. Payloads and block bodies still decode only the plain form. Pool admission of type 6, and
  the blob-count, cell-proof and KZG checks of its sidecar, are spec 033 T088 (B-754).

### Removed
- **The Olympia bundle is retired on ETC (spec 032 slice 6, B-696).** Bastion (the EVM set) and Olympia Zero (the fee
  market, with the base fee pinned to 0) replace it; Frames is reserved and has no rules yet. No shipped chain had
  scheduled it, so every shipped chain's blocks, state roots and fork id are unchanged.
  - **Datadirs.** A datadir holding blocks from a chain where Olympia was active (a private net or devnet that
    scheduled `olympia-block-number`) must be reset: those blocks follow rules no fork now has, and the node does not
    re-validate them.
  - **Config.** An ETC chain conf that sets `olympia-block-number` refuses to start, and the error names `bastion-*`
    and `olympia-zero-*`. The exceptions are `"1000000000000000000"`, which loads with a warning, and a missing key.
    - On ETH-family chains the key is still read as London, for one more release, with a deprecation warning.
    - `olympia-gas-target` is no longer read.
    - The key is gone from the etc, mordor and gorgoroth confs and from `enterprise-template.conf`.
  - **Execution.** Olympia's EVM tables and gates are gone. EIP-7702, EIP-7623 and EIP-7825 are off on ETC until
    Frames, and type-4 transactions are refused naming Frames. The EIP-3529 refund arm is ETH London or ETC Mystique.
    ETC's fee market is Olympia Zero only. `min-tip` and `base-fee-floor` are not read on ETC (the ETC tip floor is
    1 wei and Zero pins the base fee to 0), though the etc and mordor confs keep them; `olympia-gas-limit-elasticity`
    is still read.
  - **`eth_config` on ETC.** It lists Bastion and Olympia Zero rows keyed on their activation, and no longer the
    Olympia row at 10^18. On ETC mainnet and Mordor, `next` and `last` are now null. Precompiles carry their EIP-7910
    names (`ECREC`, `BN254_ADD`, ...).
  - **Logs and TUI.** The startup milestones no longer list "Olympia:1000000000000000000". The TUI names Bastion,
    Olympia Zero and Frames as not scheduled where it named Olympia.
  - **`scripts/etc-private-net`.** `--olympia-block` is refused. Use `--bastion-block` and `--olympia-zero-block`
    instead.
    - An existing net directory must be re-initialised with `init.sh --force` (and its nodes started from fresh
      datadirs): `check.sh` and `load.sh` refuse a `net.env` without `ZERO_BLOCK`.
    - `init.sh` refuses a core-geth genesis declaring a non-zero `baseFeePerGas` with Olympia Zero at 0, and warns
      when it declares none.
    - `check.sh` now asserts a base fee of exactly 0 from Olympia Zero and a treasury balance that does not move, so a
      net that passed before can fail now.

### Fixed
- **ETC no longer accepts post-merge block headers or credits withdrawals (#2215, spec 032 slice 4, B-696).** From
  the Olympia block, an ETC chain accepted the 17-, 20- and 21-field ETH header shapes as well as Olympia's
  16-field one, and executed any withdrawals in the body, minting their amounts. core-geth rejects such blocks, so a
  miner could split the chain. No shipped chain was exposed (Olympia is unscheduled), but private nets with
  `olympia-block-number` set were. ETC now accepts only the 16-field fee-market header once the fee market is
  active (Olympia or Olympia Zero) and only the pre-London header before it; withdrawals are processed only from an
  ETH Shanghai timestamp.
- **A real Olympia block next to a timestamp-activated ETC fork is refused (B-700).** With `olympia-block-number` set
  to a real block, Bastion, Olympia Zero or Frames activated by timestamp would put a block fork after a timestamp
  fork, which breaks the fork id; the node now refuses to start on such a config (no shipped config is affected). The
  EIP-2124 peer checks are now tested against the ETC fork schedule: a peer still advertising Spiral with next 10^18,
  Bastion by block and by timestamp on both sides of it, and a block Bastion and Zero followed by a timestamp Frames.
- **The ETC pool, miner and transaction RPCs judge the next block by its own number and timestamp (#2215, spec 032,
  B-696).** An ETC fork from Bastion on may activate by block number or by timestamp, so every decision taken before
  a block exists now reads both coordinates of that block. The pool's admission rules (transaction type, ECIP-1122
  tip floor, init-code size, EIP-7825 cap) and `eth_sendTransaction` / `eth_signTransaction` /
  `eth_fillTransaction` read the pending block (head number + 1, head timestamp) on ETC: a fork's transactions are
  accepted from the head one block before a block-number fork, and the fee fields are filled with the fork block's
  base fee there instead of failing. ETH keeps go-ethereum's rule, the head's own fork. The miner picks the block
  timestamp before any fork gate and filters transactions against its template header's base fee;
  `prepareTransactions` no longer defaults to block 0 / timestamp 0. The ETC stateless pre-filter uses the config of
  every configured ETC fork, no longer Olympia's while Olympia is unscheduled (identical intrinsic gas on ETC, Mordor
  and Gorgoroth). `eth_simulateV1` narrows a simulated block's timestamp once, before its fork gates. No change on
  any shipped chain: nothing is scheduled at the next ETC or Mordor block.
- **A backfill no longer blacklists peers that have pruned old history (B-552, spec 018 C9a).** go-ethereum nodes run
  with `--history.chain=postmerge` answer empty for pre-merge bodies and receipts, honestly, and a node backfilling
  from genesis blacklisted each of them for the empty reply. The node now keeps each peer's advertised block range (from
  the eth/69+ Status and every BlockRangeUpdate) and asks an eth/69+ peer only for blocks inside it, each batch clipped
  at the peer's earliest block. An empty reply from an eth/68 peer (which advertises no range), or from a peer whose
  range moved since the request, puts the peer aside for those blocks for ten minutes instead of blacklisting it; only
  a peer that advertised the blocks, still does, and answered empty is blacklisted. A rate-limited WARN says so when no
  connected peer has some of the queued blocks. Regular sync's body fetchers do the same (`BodiesFetcher` passes over a
  peer that answered empty for those hashes; both it and `AncestorBodiesFetcher` ask only a peer that may hold the
  lowest block wanted). A Status with an earliest block above its latest block is refused as a breach of protocol, as
  go-ethereum does.
- **The node tells peers and RPC clients the history it holds, and no range answer comes back short (B-552, spec 018
  C9a PR1).** Every eth/69+ `Status` and every `BlockRangeUpdate` carried 0 as the earliest block, so a SNAP-synced
  node still backfilling claimed history it did not have. They now carry `min(latest, earliest held block)`: 0 on a
  node that holds every block (a full sync, ETC and Mordor from genesis), the SNAP pivot + 1 until the backfill below
  it ends (also with the chain download disabled), and the checkpoint block + 1 after a checkpoint import. The value is
  read at send time from a range the node keeps current; nothing new is sent when only it changes. A peer's eth/69+
  `Status` whose earliest block is above its latest is refused, as go-ethereum refuses it. `eth_getLogs`,
  `eth_getFilterLogs`, `eth_getFilterChanges`, `trace_filter` and GraphQL `logs` check their range up front and answer
  `-32000 block body not found` for one that reaches blocks not backfilled yet, whatever the filter; a block of the
  range whose header, body or receipts are missing is that error too, where these methods used to stop at the first
  block without receipts, skip a block without a body, or read missing receipts as no logs. A `blockHash` log filter and
  `trace_filter`'s ends are resolved by header. Single-block methods still answer null for a block not held, and
  `eth_feeHistory` its prefix. No new configuration: history expiry itself comes later.
- **The Docker images write the chain to the `/app/data` volume (#2144, B-586).** 0.13.0's images were built before
  this fix reached staging, so 0.13.1 is the first release with it. The images set `FUKUII_DATA_DIR`, which nothing
  read, so the chain landed in the container layer. The node now reads `FUKUII_DATADIR` (`datadir =
  ${?FUKUII_DATADIR}`), and every image sets it to `/app/data`. Distroless creates `/app/data` and `/app/conf` owned by
  `nonroot`. EXPOSE names 8546 (HTTP JSON-RPC), 8552 (WebSocket) and 30303 tcp/udp, and the healthcheck probes 8546.
  JSON-RPC stays on the container's loopback: `FUKUII_RPC_INTERFACE` (read by `rpc.http`/`ws.interface`) is unset in
  the images, and publishing RPC takes `FUKUII_RPC_INTERFACE=0.0.0.0` plus TLS or `allow-insecure-bind = true`
  (spec 030; `docs/deployment/docker.md#exposing-json-rpc`).
- **`checkpoint export` works on a path-layout proof-of-stake node (B-596).** With no `--block` the export takes the
  finalized block, which the head has left behind; it failed with `StateNotHeld` (and with `AboveFinalized` for
  `--block <head>`), because the exporter read that state outside a `ReadScope`. It now reads the state and walks it in
  one scope, so a block behind the state the disk holds exports, on a proof-of-work chain too, while its state can be
  rebuilt from the changeset records (within the configured hop ceiling and the reverse index's byte bound). Otherwise
  the export is refused before any file is opened, and says which limit it ran into and how far behind the block is.
  The export command, which runs with the node stopped, raises the reverse index's byte bound to a quarter of the heap
  (at most 2 GiB) and logs the bound and the size of the index it built; a node's own bound is unchanged. The state is checked before the total difficulty is summed from genesis, so a doomed export fails in
  seconds. The finality rule is unchanged: the command never defaults to the head on a proof-of-stake chain.
- **A state read at a block whose layer went away mid-request is found through the records, not refused (B-597).** During a catch-up the node's forward layers are evicted or passed by the disk. A reader that had seen a block held as a layer then asked for its view, was told "not held: the disk holds X" although the changeset records still led to it, and answered `-32000 missing trie node` for the head block of eight concurrent `debug_traceBlockByNumber` calls. `stateAt` and `scratchStateAt`, which `eth_call`, `eth_getBalance`, `eth_getProof`, the trace and debug methods, GraphQL and `eth_simulateV1` read through, now look again, up to three times, and take the records when the layer is gone. A refusal to ask again is never repeated, and a state that no layer and no record hold is refused as before. The reason of every refusal is now said at INFO, once a second for each kind of answer, so that the failures of a run can be told apart.
- **`NewBlock` announcements carry typed transactions the way geth and core-geth decode them (B-605).** The encoder put
  each type-1 and later transaction in the block's transaction list as the bare `type || list` bytes. geth and core-geth
  read a typed transaction inside an RLP list only as one RLP string holding `type || payload`, and refuse the bare
  form, so they could not decode a fukuii `NewBlock` for any block with such a transaction (ETC since Magneto, and ETH).
  The list now uses the same item framing as `BlockBodies`, `Transactions` and `PooledTransactions`; legacy transactions
  stay a plain list. The decoder still accepts the bare form for one release, so earlier fukuii peers keep
  interoperating.
- **A block a head move has just passed is read from the records, not refused as an executed block kept beside the disk (B-608).** A move of the head over executed blocks writes them in one batch. Readers wait out the batch and wake the moment it settles, while the move still has to drop the forward layers of the blocks it passed. A reader that asked for such a block in that stretch (the first `debug_traceBlockByNumber` of a new head, `eth_call`, `eth_getProof`, snap serving) took the stale layer for a block on a fork and was answered `-32000 missing trie node: the state of that block is not held`, and the same request succeeded seconds later. The reader's view now treats a block of the anchor's own chain as canonical whatever layer is still kept for it. A block on a fork is refused as before, and nothing written, and no order of writes, changes.
- **debug tracers match the new execution-apis conformance tests (B-609).** `debug_traceCall` applies the trace config's
  `stateOverrides` and `blockOverrides` before it traces (the same code as `eth_call`; a `withdrawals` or `beaconRoot`
  block override is now `-32602`, as go-ethereum answers, and a block number that names no block is `-32000 block #N not
  found`). The `callTracer` follows the CallFrame schema: `output` is omitted when empty, `to` is the created address
  of a CREATE (omitted when it failed), a CALLCODE and a DELEGATECALL are told apart and given their `from` and
  `value`, a SELFDESTRUCT is a frame, `tracerConfig.onlyTopCall` and `withLog` are honoured (a log has its `position`
  and receipt `index`; a failed frame's logs are dropped). The struct logger puts the `error` only on the step that
  halts its frame (not on a completed REVERT) with a `gasCost` of 0, logs no step for a frame with no code, logs the
  step an undefined opcode halts, omits empty `memory`, answers `returnData` when asked, and reports an empty
  `returnValue` after a failure other than a revert.
- **Tracers are told which opcode opened a frame and the address a CREATE makes (B-615).** The VM named a
  CALLCODE of no value DELEGATECALL, entered a DELEGATECALL from the forwarded `msg.sender` with value 0, and
  entered every CREATE and CREATE2 at address zero. It now passes go-ethereum's `captureBegin` arguments. The
  callTracer already corrected for these and reports the same frames. The prestateTracer showed the zero address's
  account after a CREATE inside a call (present on ETH mainnet), and in diff mode left out the contracts created
  inside a call; both now follow go-ethereum. In prestate output a CREATE inside a call now touches the address it
  makes (a refused CREATE included) instead of the zero address, and a DELEGATECALL's frame is entered from the
  calling contract's address. Trace output only; no execution result changes.
- **Reads of the state a few blocks behind the head are no longer refused with `-32005` while the head moves (B-616).** The cap of `state.overlay.max-reads-behind-head` (default 4 distinct blocks) was meant for deep reads, whose reverse index holds many blocks' changes. A trace of the head's block is executed on its parent's state, one block behind, and during a catch-up each of eight concurrent traces is of another head: five distinct blocks in flight against a cap of four, so one of 8,727 traces on v0.13.30 was refused (`behind_refused=1`). Reads of a block no more than `state.overlay.near-head-blocks` (default 8) behind the head are now counted apart, against `state.overlay.max-reads-near-head` (default 16 distinct blocks, the same sharers per block), so they neither take a deep read's permit nor are held up by deep reads. A flood of deep reads is capped as before. B-608 (#2189) did not change which permit these reads take, only that they now succeed and hold it for the whole trace. Reads only: nothing written, and no order of writes, changes. Both keys are optional (their defaults are in code); `near-head-blocks = 0` restores the single cap.
- **The legacy BlockchainTests spec refuses the stale `ets/tests/LegacyTests` copy (B-619).**
  `LegacyPreByzantiumBlockchainTestsSpec` fails fast when `FUKUII_LEGACY_TESTS_DIRS` points into the `ets/tests`
  submodule, whose 2021 copy predates the EIP-7610 refill of 10 CREATE/CREATE2 collision fixtures in
  ethereum/legacytests (PR #5) and so fails 21 vectors that fukuii executes correctly. Use an ethereum/legacytests
  checkout, as the nightly job does.
- **`fukuii <network> export|import` exits at once, with nothing network-facing (B-620).** Since 0.13.x the JVM exit
  hook ran the full node's stop after an offline export or import, once the tool had already closed the database: the
  exit took up to two minutes, and discovery logged a stream of errors on the closed RocksDB. The tool now has one exit
  of its own, from every path: it stops its actors, then closes the database. It no longer builds the discovery manager
  or the peer manager either (they were constructed, though never started), and a successful export logs its range and
  summary again (they were filtered out by the ERROR root level).
- **`eth_submitWork` checks the seal before it takes a block, and answers `false` for one that fails (B-621).** It
  answered `true` for any nonce and mix digest on work it had issued, and handed the block to import, which rejected it
  later without a word. A pool recorded a found block that was not, and every bogus submit took the import lock, during
  which a block really mined was dropped. The seal is now verified first, as core-geth's `remoteSealer.submitWork`
  does, and a failure is logged at WARN ("Invalid proof-of-work submitted"). Found by spec 031 Phase 0.
- **The block importer's warnings are logged again (B-622).** Since the Pekko Typed migration (0.8.0) its logger was
  named after an internal class that `logback.xml` files under `sync.regular` at ERROR, so every warning and info line
  of the importer was lost: "Failed to execute mined block", the dropped-mined-block warning of B-293, the
  orphan-blacklist warnings. The logger has its old name,
  `com.chipprbots.ethereum.blockchain.sync.regular.BlockImporter`, which `logback.xml` sets to INFO.
- **`eth_getWork`'s target is 32 bytes (B-623).** The boundary, 2^256 / difficulty, was sent as the shortest byte
  string, shorter than 32 bytes and 33 with a sign byte at a difficulty of 2 or less; the work posted to
  `mining.notify-urls` carried the same value. It is now left-padded to 32 bytes, as core-geth's `BytesToHash` gives it.
- **`pending` is the one block built on the head, the block `eth_getWork` serves, and never the head (B-624).**
  `eth_getWork` built a block on every call (a new timestamp and header hash each time), and
  `eth_getBlockByNumber("pending")` and the state methods at `pending` read whatever the block generator had built last:
  on the unified state layout always the head, on the hash layout the head until a build had happened. A pool that
  reads `pending` for its height and difficulty and mines on `eth_getWork` saw a block one behind its work. Now one
  block is built for each head and shared by `eth_getWork` and every reader of `pending`; it is built again when the
  head moves and, for new transactions, at `mining.recommit-interval` (core-geth's `--miner.recommit`, B-627); an ETC
  node builds it on each new head and keeps the last one until the next is made (B-652). A node with no pending block
  (the head is not settled, a build failed, or an ETC node has not built its first) answers `null` to the methods that
  return a block and `-32000 pending state is not available` to the ones that read state, as geth does, and no longer
  the head; a pending block is shown with a `null` hash, nonce and miner, by `eth_getHeaderByNumber` as by
  `eth_getBlockByNumber` (B-651). An Engine API (ETH) node builds its pending block as geth >= 1.14's `Miner.getPending`
  does: on demand on the head, by the Engine API's own payload builder, on scratch state, kept for 2 s or until the head
  moves; timestamp max(now, parent + 1), the configured etherbase or else the zero address as fee recipient, zero
  prevRandao, empty withdrawals from Shanghai, the parent's slot + 1 from Amsterdam. It serves no pending logs, as geth
  >= 1.14 serves none, and its `eth_getWork` answers that there is no work before building anything. On an ETC node
  `eth_getWork` gives the same work for the same head. `eth_feeHistory`, `trace_filter` and the health check name the
  head where they named `pending`.
- **A submit that fails no longer takes the work from the miner (B-625).** `eth_submitWork` removed the block it had
  prepared for a header hash on any submit, so after one bad share the miner's later valid solution for the same work
  answered `false`. The prepared block stays, as core-geth keeps `works[sealhash]` until the work goes stale.
- **An Engine API node's pending block makes no EIP-4788 beacon-root call, as geth's does not (B-628).** geth builds its
  pending block with no beacon root (`getPending` passes `beaconRoot: nil`), so it skips `ProcessBeaconBlockRoot`. From
  Cancun on, fukuii ran the call with the zero hash, so the pending state's beacon-roots contract held one more
  (timestamp, zero) pair than geth's, and the pending state root differed. From Amsterdam on, the pending block access
  list differed too. Now the pending block's execution leaves the call out, and still makes the EIP-2935 history call.
  Its header still carries the zero hash in `parentBeaconBlockRoot`, because fukuii's Cancun header cannot leave the
  field out. That block is never imported, and its hash is never served. Payloads, block import and every other
  builder are unchanged.
- **Before the merge, an Engine API node's pending block is an ethash block, as geth's is (B-629).** geth's beacon
  engine hands a block that is not after the merge (`IsPostMerge(number, time)`: terminal total difficulty 0, the merge
  netsplit block, or Shanghai) to ethash, which sets an ethash difficulty and pays the block reward. fukuii built a
  proof-of-stake-shaped pending block there. It now builds the pending block with the ethash difficulty, the base fee
  only from London on, no ommers, and the block reward paid to its fee recipient. On mainnet, Sepolia and Hoodi every
  pending block is after the merge by its timestamp, so nothing changes there. Payloads are unchanged.
- **IntegrationTest suites run with the test JVM options (B-634).** Each IntegrationTest suite runs in its own fork,
  and that fork was built from a bare `ForkOptions()`. It got none of `Test / javaOptions`: no JDK-8385993 C2
  workaround (`-XX:-ReduceAllocationMerges`), no Pekko shutdown flags, no `-Dfukuii.head-lock.order-check=fail`, and
  the JVM's default heap, a quarter of the host's RAM. The IntegrationTest configuration now takes `Test / javaOptions`
  and passes them to every suite's fork, so the fork's heap is `FUKUII_TEST_HEAP` (default 3g), as for the Test fork.
  The CI jobs that run IntegrationTest suites (`ci.yml`'s gating subset and the ethereum/tests nightly) set
  `FUKUII_TEST_HEAP=4g`, the heap they had before.
- **Stale work is refused at core-geth's boundary (B-636).** `eth_submitWork` took a solution while the head was no
  more than `mining.stale-threshold` blocks past it, two blocks more than core-geth, which takes one while its number +
  the threshold is above the latest work's (the head + 1). The age is now checked that way, after the seal, in
  core-geth's order.
- **Prepared work is kept for as long as a solution for it can be taken (B-637).** The block generator kept the last
  `mining.block-cache-size` (30) blocks it prepared, so with recommits of each head the work of a block still inside
  the stale window could be evicted before its solution came, and `eth_submitWork` answered `false`. core-geth prunes
  its `works` map by block number and not by count: now the work for a block is kept until the work being made is
  `mining.stale-threshold` blocks above it, and `block-cache-size` bounds only the generator's cache of the last blocks
  (B-661).
- **A solution sent again is imported and counted once (B-639).** A valid `eth_submitWork` sent twice for the same work
  answered `true` both times, sent the block to the importer twice and counted `pow_blocks_mined_total` twice. It still
  answers `true`, as core-geth's sealer does, and the block is imported once and counted once for a sealhash
  (core-geth's worker skips a result for a block it holds).
- **Readers of `pending` on a syncing node begin no build and wait for none (B-640).** A reader that found the pending
  block stale began a build, or joined one, and waited for it (up to 5 s) though the node was not going to build while
  it syncs. core-geth's `commitWork` returns before it builds while its downloader runs. Now the sync status is read
  first, and a reader on a node that is syncing is answered at once: `null`, or `-32000 pending state is not available`
  for the methods that read state.
- **A pending block build that failed is not begun again for each reader (B-644).** When the build of the pending
  block failed (the head was not settled, a pool did not answer in time, the execution raised), every reader that came
  next began the same build and failed the same way, each after its wait for the head to settle. A failure is now
  remembered for a second, for the head it was made on, and answered as it was to the readers that come meanwhile; a
  move of the head ends it. Building the block again for new transactions waits the same time after a failure.
- **`eth_feeHistory` ends at the pending block when asked for `pending` (B-645).** `pending` was read as the head. The
  history now ends at the pending block with its receipts, as core-geth's `resolveBlockRange` does: its gas used ratio,
  the reward percentiles of its transactions, its base fee, and the base fee of the block after it, worked out from its
  header. With no pending block built on the head the history ends at the head with one block fewer (core-geth's
  `blocks--`), so `eth_feeHistory(1, "pending")` answers oldest block 0 and no data then, as go-ethereum answers a block
  count of 0.
- **GraphQL `pending { account }` reads the pending block's state, and `pending { call, estimateGas }` answer as
  go-ethereum's do (B-646).** `balance`, `code` and `storage` of `pending { account(address) }` were read from the
  head's state, one block behind; they are now read from the pending block's, and are an error (`pending state is not
  available`) when the node has no pending block, as go-ethereum's resolvers answer. `pending { call }` with no pending
  block is the same error, and not a silent `null`. `pending { estimateGas }` estimates on the latest block, as
  go-ethereum's and core-geth's `Pending.EstimateGas` do, so it answers without a pending block and no longer answers a
  silent `0` for one. `transactionCount` (the pool's nonce) and `transactions` need no pending block and are unchanged.
- **`eth_getWork` gives no work to a node with no etherbase (B-648).** It served work, and a pending block that carried
  the shipped default coinbase `0x0011…99` no one owns, whether or not an operator had set an etherbase: a miner that
  found a block on it was paid to that address. core-geth refuses to mine without one ("Refusing to mine without
  etherbase"). Now `eth_getWork` answers `-32000 no mining work available yet` until an etherbase is chosen, by
  `mining.coinbase` or `miner_setEtherbase`, and logs "Refusing to give mining work without an etherbase" at WARN once a
  minute; the call asks no pool and builds nothing, and `eth_mining` stays false. The pending block's coinbase is
  the zero address until then (core-geth's snapshot has a coinbase only when it mines), and a block built for another
  etherbase is built again once `miner_setEtherbase` changes it. The rule holds whether or not the built-in miner runs:
  only an etherbase the operator set counts. `eth_coinbase` is unchanged.
- **`eth_getWork` gives no work while the node is syncing (B-649).** It built work on whatever head the node had,
  during a sync or before it began. core-geth's `commitWork` returns early while its downloader runs, and OpenEthereum
  answers `no_work`. Now `eth_getWork` answers `-32000 no mining work available yet` while the sync controller says the
  node is syncing (the status `eth_syncing` is made of, kept for a second), and the pending block of an ETC node is
  not built meanwhile (the last one built is let go, B-657, and `pending` answers `null`). A regular
  sync one block behind the best block known is following the head, not syncing, and a status that cannot be read, or a
  sync that stopped, counts as syncing, as for the built-in miner.
- **`pending` shows the transactions the pool takes in while no one mines (B-650).** With no miner at work the pending
  block was built once for a head and kept as it was, so `eth_getBlockByNumber("pending")` and the other readers of
  `pending` did not see a transaction until the next head. core-geth's worker applies each batch of new transactions
  to its pending block when it is not sealing. Now the pending block is built again for the new transactions, on the
  same head with the same timestamp, at most once in 500 ms, while no work is served (no miner reads `eth_getWork`, and
  the node has no notify URLs, B-672).
- **An ETC node builds its pending block on every new head, as core-geth's miner worker does (B-652, B-638).** The
  block was built when a reader asked and let go when the head moved, so a reader that came as the head moved was
  answered `null`, and a pool that polls `eth_getBlockByNumber("pending")` (open-etc-pool does, with no check for
  `null`) failed on it. Now a template is built when the node starts and on each head the importer announces, with no
  reader asking, and the last one is kept until the next is built: `pending`, `eth_getWork` and the pending logs answer
  none only before the first build. A reader that comes while the next is built waits up to a second for it and is
  otherwise given the last one. `mining.notify-urls` are told when a template is made, once for each, and no longer
  when `eth_getWork` is read (core-geth's `notifyWork`). A template is built again for new transactions as core-geth's
  worker does (B-627, B-650).
  An Engine API (ETH) node's pending block stays geth 1.14's, built on demand.
- **A log range that names `pending` is answered as the reference client of the node's family answers it (B-653).**
  `eth_getLogs`, `eth_newFilter`, `eth_getFilterLogs` and `eth_getFilterChanges` read `pending` as the head's block, so
  a range that started at `pending` returned the head's logs. A node whose pending source serves work (an ETC
  proof-of-work node) now answers as core-geth does: `pending`..`pending` is the logs of the pending block alone,
  `from`..`pending` is the blocks up to the head and then the pending block's logs, and `pending` as the start of any
  other range is `-32000 invalid block range params`, core-geth's plain error. `eth_newFilter` refuses such a range
  when the filter is created, and `eth_getFilterChanges` hands out each pending log once and no longer on every poll.
  A node whose source serves none (an Engine API node, go-ethereum >= 1.14) answers `-32602 pending logs are not
  supported` for `pending` at either end of the range, in all four methods (go-ethereum before 1.17 answered
  `-32000`). The choice is the pending source's and not the chain id's.
- **A block claimed by peers no heavier than the head no longer holds a proof-of-work node at "syncing" (B-655).**
  Regular sync's status took the highest block any peer named (NewBlockHashes, a BlockRangeUpdate, a header) as the
  network's head and never lowered it, so one peer that claimed a block it did not give held `eth_syncing`,
  `eth_getWork` (`no mining work available yet`) and the built-in miner at "syncing" for good. core-geth starts its
  downloader only toward the peer with the highest total difficulty, and only when that is above its own; with none
  above, it downloads nothing and mines. Now, on ETC and Mordor, a node below the block it was told of is syncing only
  while a peer it would sync from (fork accepted, not blacklisted) has more total difficulty than its head; with none,
  it says it is not syncing (not "caught up"), and a peer that comes with a heavier chain makes it syncing again. A peer
  whose weight is not known is judged by the block it claims, and a head whose stored weight is only an estimate is not
  compared, so such a node says it is syncing, as before. Known limit: an eth/69 peer's weight is estimated from the
  block it claims (eth/69 carries no total difficulty), so a false claim from an eth/69 peer still counts. Post-merge
  chains are unchanged.
- **A fresh proof-of-work node with nothing to sync from mines instead of waiting in SNAP for good (B-656).** A node
  started with SNAP on a private chain, or as one of the fresh nodes of a private net, found no peer to choose a pivot
  from, went dormant and kept saying it was syncing: the built-in miner never mined, `eth_getWork` gave no work, and a
  block mined meanwhile had no importer. core-geth starts no download when no peer has more total difficulty, and mines
  on its genesis. Now, when SNAP's wait for a peer ends (its tenth pivot attempt, about six minutes) on a proof-of-work
  chain, a node with no peer ahead of its head (by block or by total difficulty, snap-capable or not), whose head and
  its state it holds, and where SNAP holds nothing and nothing says the chain is further on (no pivot floor, branch
  requirement or bootstrap checkpoint) is handed over to regular sync on the chain it holds: it says it is not syncing,
  mines, gives work, and imports the blocks mined. A node with any peer ahead waits, dormant, as before. A node handed
  over follows a heavier chain that comes later by importing blocks, not by SNAP; to keep SNAP on a network whose peers
  are slow to come, set a bootstrap checkpoint.
- **A node that syncs lets go of its pending block (B-657).** The last pending block built stayed until the node was
  done syncing, and on the unified state layout it holds the view and layer of the state it was built on for that whole
  time. core-geth's snapshot is stale then anyway. Now the block is let go at the first build refused because the node
  is syncing, and `pending` answers `null` (`-32000 pending state is not available` for state) until the node is at
  the head and builds the next. This replaces B-649's "the last block stays".
- **hive mode imports the valid blocks after one that does not decode (B-658).** The lenient chain import (hive's
  consensus simulator, `import-chain-file`) stopped at a block whose RLP was complete but did not decode, such as a
  withdrawal amount wider than 64 bits, which the stricter decoding of 0.13.25 refuses. The valid blocks after it were
  never imported, and the chain ended on the wrong head (ethereum/tests `bc4895-withdrawals/withdrawalsAmountBounds`).
  Such a block now counts as failed, like one that does not validate, and the import goes on. A framing error (a
  truncated or corrupt file) still ends it, and `fukuii <network> import` still stops at the first bad block.
- **A pending read on a stale pending block answers "pending state is not available" (B-659).** The pending block
  keeps the view of the state its build was made on, and the disk moves away from a view: past
  `state.overlay.max-view-age-moves` the view says it is stale. A reader of `pending` (`eth_getBalance`,
  `eth_getStorageAt`, `eth_getCode`, `eth_call`, `eth_estimateGas`, `eth_createAccessList`) was then answered `-32005`
  ("state moved, ask again") after three tries on the same stale world. It now answers `-32000` "pending state is not
  available", as geth does, and the pending source lets that block go, so the next reader is given a block built on a
  fresh view, or none.
  The traces on `pending` (`debug_traceCall`, `debug_traceCallMany`, `trace_call`, `trace_callMany`), `eth_simulateV1`,
  `eth_getProof` and the GraphQL `pending { account }` and `pending { call }` fields answer it the same way.
- **The pending block of an ETC node is built on a blocking thread (B-660).** The build executes the block and reads the
  node's stores, and may wait on the state layers or the disk, but it ran on a thread of the compute pool that block
  import and every other effect of the node share. It runs on the blocking pool now, as the Engine API's pending build
  does.
- **The block generator no longer keeps the world of each block it built (B-661).** It kept the last
  `mining.block-cache-size` (30) blocks it prepared with their worlds, each over a layer of its own build, though only
  the blocks were ever read; the layers stayed reachable for as long as the blocks were kept. It keeps the blocks, and
  the world of the last one only weakly: the node's pending source holds the world of the block it serves, and nothing
  else does.
- **A call on `pending` writes nothing into the pending block's state (B-662).** `eth_call`, `eth_estimateGas`,
  `eth_createAccessList` and the trace calls ran on the pending block's own world, and each persisted the worlds it
  made into that world's storage: on the unified layout the layer of the kept pending block, which grew with every call
  until the block was replaced; on the hash layout the build's buffer, which is shared and not thread-safe, so two calls
  at once wrote into one map. Each call now runs on a world of its own over the pending block's state, and reads and
  answers the same.
- **A false BlockRangeUpdate from an eth/69 peer no longer holds a proof-of-work node at "syncing" (B-663).** eth/69
  carries no total difficulty, and the weight kept for an eth/69 peer is an estimate from the block it claims, so after
  B-655 one such peer that claimed a block it did not give still held `eth_syncing`, `eth_getWork` and the built-in
  miner at "syncing". Now, on ETC and Mordor, an eth/69 peer counts as ahead of the head by the weight this node stores
  for the block it claims (a block the node has), or else by the block it claims only while a download is under way:
  a full batch of headers that follow the fetcher's queue came in the last minute. core-geth's downloader ends a sync
  whose peer fails to deliver, and resumes mining. A download that delivers keeps the node syncing, as before; the
  peer manager's estimate still chooses whom to download from.
- **Fresh nodes of a private proof-of-work net on the unified state layout no longer start SNAP with nothing to sync
  from (B-664).** The snap-peer precondition (`pow-snap-peer-wait`, `min-snap-peers`) counted snap-capable peers only:
  fresh nodes of a private net, all at their genesis and all snap-capable, began SNAP, cleared their genesis state and
  waited, dormant, for good; none mined. Now a node that holds only its genesis state begins SNAP only when some peer
  on its chain, snap-capable or not, is ahead of its head by block or by total difficulty. With none, it waits out
  `pow-snap-peer-wait` and regular-syncs from its genesis, keeping the genesis state, and mines. The peers ahead are
  counted in the `[SNAP-PEERS]` lines.
- **An Engine API node's pending block reports geth's `size` (B-665).** geth builds its pending block with no beacon
  root, and its header encoder writes a nil `parentBeaconBlockRoot` as `0x80` when a later field follows (Prague
  `requestsHash`, the Amsterdam fields), or leaves it out when it is the last field (Cancun). fukuii's pending header
  carries the zero hash there, so its `size` in `eth_getBlockByNumber("pending")` was 32 bytes too large from Prague
  and 33 bytes at Cancun. The pending block's `size` is now computed as geth computes it, including the list prefixes
  of the shorter encoding. Blocks other than the pending block, and pending blocks without a beacon root, keep the size
  of their own encoding.
- **Engine API payloads carry `mining.header-extra-data`, as geth's carry `miner.ExtraData` (B-666).** Payloads built
  for `engine_forkchoiceUpdated` always had the extra data `fukuii`, whatever the node was configured with. They now
  take `mining.header-extra-data`, whose shipped default is `fukuii`, so a node on the default configuration builds
  byte-identical payloads. An empty setting gives empty extra data, as in geth. The value is cut to 32 bytes, the most
  a header may carry.
- **`eth_feeHistory` gives the base fee of the block after the newest one (B-667).** `baseFeePerGas` and
  `baseFeePerBlobGas` have one entry more than the blocks answered, the fees of the block after the newest; at `latest`
  there is no stored header for that block and the entry was 0. It is now worked out from the newest header as
  go-ethereum and core-geth do: the base fee from the EIP-1559 rule once that block is past the activation (Olympia on
  an ETC chain, so an ETC chain before it still answers 0), and the blob base fee from the excess blob gas that block
  would carry (the EIP-7918 rule from Osaka, read at the header's own time). A stored header of that block, where
  there is one, is used as before.
- **GraphQL `estimateGas` and `pending { transactionCount transactions }` answer an error where go-ethereum does, not a
  value (B-668).** `estimateGas` of a message that is refused (`pending { estimateGas }` and `block { estimateGas }`)
  answered a gas of 0, and `pending { transactionCount }` a count of 0 (`transactions` null) when the pool's answer was
  an error. Each is now an error of the field with go-ethereum's words (`intrinsic gas too low`, `missing trie node
  ...`), as `DoEstimateGas` and `GetPoolTransactions` return theirs.
- **GraphQL answers the error of a failed service where go-ethereum's resolver does, and no longer a value that hides
  it (B-670).** `call` with a message refused before its frame ran (a pre-check failure) answered `null` with no error;
  it is now an error of the field with the refusal's words, as `DoCall` returns it, and a call whose frame ran but whose
  gas estimate could not be made answers the frame's own gas, where it answered a `gasUsed` of 0. `gasPrice`,
  `maxPriorityFeePerGas` and `chainID` answered 0, and `syncing` answered `null` (not syncing), when their service
  failed; `transaction` answered `null` (not found). A `syncing` that failed because the sync has stopped is now an
  error, as for `eth_syncing`, and a transaction the node does not have is still `null`. A `sendRawTransaction` the pool
  refuses answers the pool's own error, its words and its code (-32000 for most refusals, -32602 for an initcode over
  EIP-3860's limit), where it answered "Invalid params" whatever had been refused.
- **A PoW block is built with a timestamp past its parent's (B-671).** The template `eth_getWork` serves, the pending
  block and the built-in miner's block took the clock's second, or the timestamp kept for a recommit, even where it was
  not past the parent's: a block mined in the second its parent was imported, or by a node whose clock is behind the
  network's, carried a timestamp block import refuses (`HeaderTimestampError`), here and at every peer, and the work on
  it was lost. Now every PoW build (plain and restricted generator) takes `max(timestamp, parent + 1)`, as core-geth's
  `prepareWork` does (`if parent.Time() >= timestamp { timestamp = parent.Time() + 1 }`), and the difficulty is
  computed from that timestamp. A clock past the parent's is used as it is. The test-mode generator is unchanged.
- **A node that pushes its work to `mining.notify-urls` serves it as one that is polled (B-672).** A miner that only
  listens to the notify URLs and never reads `eth_getWork` was taken as no miner at all, so its template was refreshed
  at the 500 ms rate of the readers of `pending`, and the refreshed blocks were not pushed to it. core-geth's
  `notifyWork` posts every new work to its `--miner.notify` endpoints, recommits included. Now a node with notify URLs
  and an etherbase counts as serving work: the template is built again for new transactions at
  `mining.recommit-interval`, and each such template is pushed, once for a sealhash. A node with URLs and no etherbase
  gives no work and pushes none.
- **GraphQL `blocks(from, to)` ends at the first height that has no block, as go-ethereum's does (B-673).** The range
  was walked to `to` and a height with no block was left out of the answer, so a hole in the chain showed as a list
  with a block missing and nothing said. go-ethereum's `Resolver.Blocks` takes the first height without a header to be
  the end of the chain and stops there; so does this now, and a block whose header is held and whose body is not is an
  error (`block body not found`), never a block left out. `from` is required, as in go-ethereum (`from block number
  must be specified`), where it used to be taken as 0. A range of more than 1024 blocks that exist is refused (`exceed
  maximum block range 1024`, as the root `logs` range is), where it used to be cut short at 1024 without a word.
- **GraphQL receipt fields of a mined transaction answer an error when its block's receipts are not held (B-674).**
  `status`, `gasUsed`, `cumulativeGasUsed`, `logs`, `rawReceipt`, `createdContract`, `blobGasUsed` and `blobGasPrice`
  of a transaction in a block answered `null` (or empty bytes for `rawReceipt`) when the block's receipts could not be
  read, which says the transaction has no receipt. go-ethereum's `Transaction.getReceipt` answers nil only for a
  transaction that is not mined and fails for one that is mined and has no receipts to read; so do these now
  (`failed to get receipts for block #N (0x...)`). A transaction that is not mined still answers `null`
  (`rawReceipt`: empty bytes), and `createdContract` now reads the receipts first as go-ethereum does, though it still
  works the address out from the sender and nonce.
- **`eth_simulateV1` on `pending` works on the unified state layout (B-675).** It ran on the pending block's world
  under an overlay that found nodes by hash alone, which is how the hash layout holds them. On the unified layout the
  nodes of the head's state that the pending build did not write are found by their position, and the simulation
  answered "State node doesn't exist" for any account the build had not touched. The overlay is now the one the other
  calls on `pending` run on (B-662), which reads by position as the pending world does, and writes only into the
  request's own map.
- **The built-in PoW miner mines on a chain whose genesis allocates nothing (B-677).** `holdsStateOf` looked for a
  stored node under the state root, and the empty trie has none, so the miner waited forever with "the state of the
  best block is not held". An empty state root is now held by every store, as core-geth reads it without a lookup.
- **No work is kept for a block that pays the zero address (B-678).** A node with no etherbase builds its pending block
  for the zero address, and the generator kept each refresh of it, as work (`eth_submitWork` finds a block by its
  header hash) and in its cache of recent blocks, though no work for it is ever given out (`eth_getWork` refuses without
  an etherbase) or taken (a solution for it is refused). At a refresh every 500 ms they filled the works and the cache
  with blocks no miner can use, and pushed out those one can. Now the generator keeps neither for such a block, and a
  solution for it finds no work and is answered `false`, as for any hash the node never prepared.
- **The works kept for `eth_submitWork` are no longer cut by count inside the stale window (B-679).** The prepared
  works, core-geth's `works` map, were pruned by block number as core-geth does, and also cut to the newest 512, which
  on a slow chain with 1 s recommits (74 builds a block over the 7-block window) dropped the work of the oldest blocks
  of the window while a solution for them could still be taken. The count bound is now on the works of one block
  number, 1201 (ten minutes of builds at the shortest 500 ms gap), and keeps the newest of them, so it takes the work
  of no other number, and only a head that has stood for more than ten minutes reaches it. A backstop bounds the whole,
  at 1201 plus 121 (a minute of builds) for each other block of the window, 2048 at the default `stale-threshold` of 7:
  where a chain's blocks have been far slower than a minute for the whole window it takes the oldest blocks' excess
  first, down to 121 works each, never the head's own, and logs a warning once when it begins to. core-geth makes one
  work for each recommit of a block (not under 1 s, none while no miner is served), so on a chain that keeps its pace
  the works held are a few dozen to a couple of hundred.
- **A pending block whose build ended on a head already left is not told to the work notifiers (B-680).** On the hash
  layout the head's generation never moves, so a build that ended after the head had moved was kept as a good one and
  announced to `mining.notify-urls` as new work, on a parent that was no longer the head. Now the head is looked at as
  the block is kept: a block not on it stays for the readers of `pending` until the build on the new head is made, and
  is told to no one.
- **The pending block keeps its head's timestamp through every rebuild (B-681).** A block built again after the pending
  block was let go (B-659) or the etherbase was changed took the clock's second, and so a difficulty other than the one
  the pools had been given for that head; only a recommit or a refresh kept the first block's timestamp. core-geth's
  `newWorkLoop` reads the clock when a head comes and every commit on it takes that timestamp. Now the first block
  built on a head fixes the timestamp of every later one on it, whatever the reason (the block let go, an etherbase
  change, new transactions, a recommit), a head that comes takes the clock's second again (a head returned to too), and
  a timestamp is still raised to one past its parent's (B-671).
- **A proof-of-work node at the head no longer says "syncing" for the import of each new network block (B-682).**
  A block a peer sent whole (NewBlock) on top of the head was told to regular sync before it was imported, and the
  announcing peer, heavier by that block, counted as a peer ahead: for that moment, at every block, the status was
  "syncing". The built-in miner paused its round at each network block and `eth_syncing` flickered to a syncing object
  (`eth_getWork` and the pending block already treated one block behind as following the head). core-geth imports such
  a block through its fetcher with no download, and weighs the announcing peer at the block's parent. Now a node one
  block below the best block it was told of, where every block sent whole at that height is built on its head, is
  following the head and says it is not syncing (not "caught up" until the block is imported), whatever the peers
  weigh. A block one above the head on another parent (a sibling branch), or known by its hash alone, is decided by
  the peers as before (B-655): a heavier peer makes the node syncing, as core-geth starts its downloader for it. The
  same holds on post-merge chains, where no NewBlock is sent and nothing changes in practice.
  The health check's `syncStatus` says STARTING only for a node with no block past genesis; a node following the
  head one block behind the announced block is SYNCED, as before (beacon review).
- **`eth_feeHistory` with no block to answer for is oldest block 0 and a null `gasUsedRatio`, as go-ethereum (B-683).**
  A block count of 0, a `pending` range that gives up its one block for want of a pending block
  (`eth_feeHistory(1, "pending")`), and a range whose first block cannot be fetched (a header-only block, with reward
  percentiles asked for) were answered with empty `baseFeePerGas`, `gasUsedRatio`, `baseFeePerBlobGas` and
  `blobGasUsedRatio` lists, and for the unfetchable block also an empty `reward` and that block's number as the oldest
  block. go-ethereum and core-geth answer `{"oldestBlock":"0x0","gasUsedRatio":null}`: the other fields are `omitempty`
  and left out, and `gasUsedRatio` is a nil slice, so `null`. All three cases are now that answer. An empty list of
  reward percentiles is no request for rewards (go-ethereum asks for them when `len(rewardPercentiles) != 0`): it was
  answered with a `reward` of one empty row per block, and now has no `reward`.
- **`eth_feeHistory` checks its reward percentiles, as go-ethereum and core-geth (B-684).** A percentile outside 0 to
  100, one not above the one before it, or more than 100 of them was answered as if it were valid. They are now
  `-32000 invalid reward percentile: 101.000000`, `-32000 invalid reward percentile: #0:50.000000 >= #1:50.000000` and,
  on an ETH chain only, `-32000 invalid reward percentile: over the query limit 100` (go-ethereum's limit; core-geth
  has none, so an ETC chain has none), the values printed as Go's `%f` does. The check comes after the block count (a
  count of 0 is still the empty answer) and before the range, as in `Oracle.FeeHistory`. An empty list of percentiles
  is no request for rewards.
- **`eth_feeHistory` refuses a reward percentile that is not a number, and a call without the third argument, with
  `-32602` (B-685).** `[25, "x", 75]` was read as `[25, 75]`: the entry that was not a number was dropped without a
  word. It is now `-32602 invalid argument 2: json: cannot unmarshal string into Go value of type float64` (`bool`,
  `object` and `array` likewise), as the RPC layer of go-ethereum and core-geth decodes a Go `[]float64`, and a third
  argument that is not a list is the same error for `[]float64`. All three arguments are required there, as they are
  Go function arguments that are not pointers (`rpc/json.go` `parseArgumentArray`): a call with two was answered, and
  is now `-32602 missing value for required argument 2` (and `... argument 1` or `0` for fewer, `too many arguments,
  want at most 3` for a fourth). A `null` third argument is no list of percentiles, as there.
- **`eth_feeHistory` ending above the head is an error, as go-ethereum and core-geth (B-686).** `eth_feeHistory(1,
  "0x<head+1>")` answered the head's history. It is now `-32000 request beyond head block: requested N, head M`
  (`errRequestBeyondHead`), and a block number above `MaxInt64` is `-32602 invalid argument 1: block number larger
  than int64`. A `safe` or `finalized` block that is not there (`safe block not found`, `finalized block not found`) or
  a hash that names none (`header for hash not found`) is an error too, no longer the head's history. `pending` is as
  before.
- **`eth_feeHistory` on an ETC chain has no blob fields, as core-geth (B-687).** core-geth's `feeHistoryResult` is
  `oldestBlock`, `reward`, `baseFeePerGas` and `gasUsedRatio`; fukuii also answered `baseFeePerBlobGas` and
  `blobGasUsedRatio`, zeros on ETC. They are now left out there. An ETH chain answers go-ethereum's `feeHistoryResult`,
  with them.
- **The pending block takes the clock's timestamp again when work serving begins (B-688).** A block built on a head
  keeps the timestamp of the head's first block (B-681), so after a long idle head the template a miner was first given
  carried a timestamp from long before, and a difficulty computed from it. core-geth's worker reads the clock when it
  starts (`startCh`, as for a new head) and commits a block at once. Now the same happens here when `miner_start` starts
  the built-in miner, when `miner_setEtherbase` gives a node with `mining.notify-urls` an etherbase and so makes it push
  its work, and when a miner reads `eth_getWork` where none was served for `miner-active-timeout` and the head's
  timestamp is a second old or more. The block kept is built again, with the clock's second raised to one past its
  parent's (B-671), and the notify URLs are told of it. Setting an etherbase on a node that served work already, or a
  miner that polls within its window, change nothing of the timestamp.
- **GraphQL `pending { transactionCount transactions }` list the lowest-nonce pool transaction of each sender, as
  hive's `35_graphql_pending` expects (B-689).** B-669 had cut the list to go-ethereum's executable run (per sender, the
  consecutive nonces from the account's nonce at the head), which leaves out a nonce-gapped transaction: for hive's
  `ethereum/graphql` test 35, a sender at nonce 34 with one pooled transaction at nonce 50, it answered a count of 0 and
  no transactions, and the gate failed. go-ethereum answers that 0 too and fails the test; this node answers the
  fixture's 1 by the user's decision. The pool's error is still an error of the field (B-668), and neither field reads
  the head's state.
- **The struct logger logs the step an undefined opcode halts, whatever its name in other forks (B-690, B-617).**
  A byte the fork's opcode table does not define but go-ethereum names, such as 0x49 (BLOBHASH) on ETC or 0x5c
  (TLOAD) at Spiral, halted its frame with no step in `debug_trace*`'s `structLogs`: the step was rebuilt only for an
  error reading "not defined". The VM now announces an undefined opcode to the tracer before it halts, as
  go-ethereum's interpreter does for its `opUndefined` table slot, so the step is logged at its pc and depth with
  go-ethereum's `op` name, a `gasCost` of 0, the stack and (when enabled) memory, on ETH and ETC. Storage slots
  and values stay `0x` and 64 hex digits, which is go-ethereum's JSON (`common.Hash.Hex()`). Trace output only; no
  execution result changes.
- **The local ENR `eth` fork id follows the chain head (B-701).** The entry was built once at start-up, so after a
  fork activated (a block fork, or an ETH timestamp fork) discovery kept advertising the old fork hash and `next`
  until restart, and peers that filter on it could drop the node. The head is now checked every 15 s and, when the
  fork id changed, the discv4 and discv5 ENRs are re-signed with sequence + 1, as go-ethereum does; an unchanged fork
  id leaves the sequence alone. Peers learn the new sequence from the enr-seq in our Pongs; fukuii also pings its
  bonded peers (at most 8 at once) so they pull the record sooner. `updateExternalAddress` no longer drops the `eth`
  entry, the discv5 ENR now carries one, and the discv4 sync Pong reports the live ENR sequence.
- **The proof-of-work miner picks ommers and its gas limit at the block's own (number, timestamp) (B-706).** Both go
  through block import's code: the ommers check, which judges each ommer at its own (number, timestamp), and the
  gas-limit rule's parent limit, now one function (`BlockchainConfig.gasLimitParentFor`), so a block built across a
  timestamp-activated ETC fork is one import accepts. No change on ETC and Mordor as shipped. On an ETH-family config
  mined by proof of work, the block at London now moves from the parent gas limit doubled, as go-ethereum's miner does;
  before, the miner built a London block that import refused.
- **The discovery ENR sequence starts from the wall clock (B-708).** The v4 ENR began at the monotonic clock (time
  since boot) and the v5 ENR at 1, so after a restart or reboot a node could publish a record at or below the sequence
  peers already held, and they ignored its new fork id. Both now start at the time in milliseconds since the epoch, as
  go-ethereum does for a node with no stored sequence; each ENR change still adds one.
- **A malformed fork timestamp key stops the node at start (B-709).** An ETH fork key such as `prague-timestamp`,
  `bogota-timestamp` or `bpo1-timestamp` set to something that is not a non-negative integer (`"abc"`, `-5`, `1.5`, a
  value above 2^63 − 1) was read as unscheduled, which dropped the fork from the node's rules and fork id while its
  peers kept it. The load now fails with a message naming the key. Absent or `null` still means unscheduled. The ETC
  fork keys (`bastion-*`, `olympia-zero-*`, `frames-*`) already failed this way and now share the parser.
- **An ETH header carrying a later fork's fields before that fork is refused (B-711).** Block import accepted a 17-,
  20- or 21-field header wherever London was active, so a pre-Shanghai ETH block could carry a withdrawals root, a
  pre-Cancun one blob gas fields and a parent beacon root, and a pre-Prague one any requests hash. Each is now refused
  with go-ethereum's error (v1.17.11): `invalid withdrawalsHash: have <root>, expected nil` and `invalid excessBlobGas:
  have <n>, expected nil` (consensus/beacon `verifyHeader`), and `invalid requests hash (remote: <hash> local: <hash>)`
  before Prague unless it is the hash of no requests (core/block_validator.go `ValidateState`). This applies on the
  proof-of-work and post-merge header validators alike. Withdrawals in the body without a header root were already
  refused (`ValidateBody` parity).
- **A transaction submitted to the node no longer leaves the pool unmined after two minutes (B-712).** The pool aged
  out every transaction `txPool.transaction-timeout` (2 minutes) after it was taken, at debug level, including one
  submitted with `eth_sendRawTransaction` and given a hash. A PoW node generating its first Ethash DAG mined no block
  in that time, so a transaction sent then was silently gone. Locally submitted transactions are now exempt, as
  go-ethereum exempts locals from its pool lifetime; peers' transactions still age out after the timeout, on the
  pool's own clock. A local transaction pushed out of a full pool is logged at WARN.
- **ETC block validation refuses a type-1 transaction before Magneto (B-718).** A block on ETC or Mordor that carried an
  EIP-2930 access-list transaction before Magneto (13,189,133 on ETC, 3,985,893 on Mordor) passed block validation; only
  the pool refused one. It is now invalid, as in core-geth, whose signer for the block's own number refuses the type
  (`ErrTxTypeNotSupported`). The gate reads the block's number, never the head's. ETH is unchanged (Berlin).
- **Test mode's eth_getBlockByNumber and eth_getBlockByHash answer again (B-719).** They returned a test-mode block
  object that the Scala 3 JSON encoder could not encode, so every block read in test mode (retesteth) failed. They now
  answer the standard block object, every header field of the block's fork and full transactions included, with
  `totalDifficulty` always present, which retesteth requires.
- **Blob transactions gossip between fukuii nodes on eth/72 (B-749, EIP-8070).** Two nodes that negotiated eth/72
  could not exchange blob transactions: the receiver refused a blob tx delivered with its blobs, as go-ethereum's
  does on eth/72, and refused one delivered without, because the node fetched no cells, while the sender always served
  the blobs. The node now implements the provider side of the sparse blobpool. To an eth/72 peer it announces a blob
  tx with an all-ones cell mask and at its blob-less size, serves it with the blobs field as the RLP empty list, and
  answers `GetCells` from the pool's sidecar. From an eth/72 peer it requests the data cells of a blob tx delivered
  without its blobs, verifies every cell against its KZG commitment and cell proof (a version-0 sidecar is checked
  against its blob proof once the blobs are rebuilt), and pools the whole tx, so payload building and
  `engine_getBlobs` are unchanged. A peer that sends invalid cells, or a malformed cell mask, is disconnected. The node
  keeps no partial sidecar: it takes blob txs only from announcers that hold every cell.
- Hive full pass: the weekly schedule now only dispatches the pass on `staging`, so it runs in staging's own context (its workflow files, scripts and cache scope) instead of checking staging out from a run on `main`. That pattern was flagged by CodeQL as `actions/cache-poisoning` on #2236. The `ref` input added to `_hive-sim.yml` is removed again.

## [0.13.0] - 2026-11-28

### Security
- **CVE-2026-114938 ("Java4Shell"): mitigated (B-418).** Crafted input to the x86-64 HotSpot Base64 decoder can corrupt
  memory (CVSS 8.1, unauthenticated, network). Affected: Java SE 21.0.13.0.3, 25.0.5.0.3 and the other October 2026
  updates; fixed in Temurin 25.0.5.1 / 21.0.13.1.
  - The Docker images and the sbt-native-packager image are pinned to `eclipse-temurin:25.0.5.1_2`.
  - The images' `JDK_JAVA_OPTIONS` and the `bin/fukuii` / `fukuii.bat` launchers add
    `-XX:DisableIntrinsic=_base64_decodeBlock`, which covers a deb, tarball or Chocolatey install still on an
    affected host JDK. Upgrade that JDK anyway; the flag goes once no supported JDK predates the fix.
  - The Engine API no longer decodes any part of a JWT before its HMAC checks out: the signature is compared as text
    with the encoding of the expected HMAC, and a token over 4096 characters is refused. A signature with non-zero
    unused trailing bits, which no consensus client sends, is now refused.
  - DNS discovery checks a tree root's `sig=` is exactly 87 characters, and an ENR at most 400, before decoding them.
### Breaking
- **A plaintext listener on a non-loopback interface refuses the start (spec 030 S6, B-359).** JSON-RPC HTTP and WS,
  the Engine API and metrics, when their `interface` is not loopback (`0.0.0.0`, `::`, a LAN address, or a name that
  resolves to one), need `tls.enabled = true`, or the new per-listener `allow-insecure-bind = true` to accept plaintext
  there deliberately; the refusal names both keys, and the opt-out logs a WARN line at every start. A name that does
  not resolve refuses the start too. With S5's loopback default for metrics, this is the 0.13.0 "Read before
  upgrading" item (`docs/releases/0.13.0.md`, `docs/runbooks/tls-operations.md#migration`). The repository's own
  deployments (hive's `fukuii.sh`, the `ops/` confs and compose files, `custom-config-example.conf`) set the opt-out
  explicitly. ADR OPS-005 records the posture.

### Changed
- **The operator's IP block reaches discovery and can be configured (B-288, B-286).** `network.peer.blocked-ips` (IP
  literals, empty by default) is read at start; an entry that is not an IP address refuses the start. A blocked
  address, configured or added with `admin_blockIP` or the TUI's peer block, now also loses discovery: its UDP packets
  are dropped before they are decoded, and no ping, FINDNODE or ENR request is sent to it. A block added at run time
  still lasts until the node restarts unless it is also in the config.
- **Per-peer routine events are DEBUG; one INFO line a minute sums them (B-415).** A mining node on Mordor wrote 12.5 GB
  of log in about ten hours, almost all of it INFO lines per peer or per discovered record: `FORKID_VALIDATION: Validation
  result` (once per handshake and per ENR or DNS record), `PEER_HANDSHAKE_SUCCESS`, `PEER_DISCONNECTED`,
  `HANDSHAKE_FAILURE`, `DISCONNECT_SENT`, `DISCONNECT_DEBUG`, `TCP_CLOSED`, `COMPRESSION_POLICY`, the
  `[Stopping Connection]` lines, `ETH69_BRU_RECEIVED`, `Blacklisting peer`, `WRONG_NETWORK`, `GENESIS_HEAD_EVICT`,
  `STALE_HANDSHAKE` and discv4's `Storing the ENR`. They are DEBUG now. The existing `Network [60s]` line gains
  `connected=N closed=N[reason=n,...] forkid-rejected=N blacklisted=N`, and warns when no peer connected and every
  handshake was rejected. A refusal by a maintained peer is a WARN. A grep for `PEER_HANDSHAKE_SUCCESS` needs
  `logging.logs-level = DEBUG` for `com.chipprbots.ethereum.network`; the `Network [60s]` line carries the counts.
- **`engine_newPayload` answers SYNCING, not ACCEPTED, for a payload it cannot execute that extends the chain being
  followed (B-005, B-271). ETH chains only.** A payload stored and not executed (its parent unknown or never executed,
  or its parent's state missing) was always ACCEPTED. It is now SYNCING when its parent is canonical, or is the head the
  consensus client last named in `engine_forkchoiceUpdated`, and ACCEPTED otherwise, a side branch's (execution-apis
  paris.md `engine_newPayloadV1` point 6; go-ethereum's `delayPayloadImport` answers SYNCING when the payload extends
  the sync under way). A hole in the state under a canonical parent (#1694) is now SYNCING. Consensus clients import on
  either answer as before; `app_engine_newpayload_syncing` now counts. Inside the node, why a fork choice was not
  followed is a typed value, not the start of a message (`LOCAL FAULT: ` and the others); nothing a client sees changes.
- **DNS discovery trees are walked again every 30 minutes (B-035).** fukuii walked each EIP-1459 tree once, at start,
  so a long-running node kept the nodes the tree listed that day. It now walks every tree again 30 minutes after the
  last walk ended, as go-ethereum re-checks its roots (`recheckInterval`), and adds the nodes it had not seen. Set
  `network.discovery.dns-recheck-interval` to change the interval.
- **`app_engine_newpayload_invalid` counts INVALID answers alone (B-193).** It also counted every `engine_newPayload`
  answered ACCEPTED, and any status it did not know. ACCEPTED has its own series, `app_engine_newpayload_accepted`
  (since 0.10.0). A dashboard panel on the invalid series drops by the number of ACCEPTED answers, and its history
  breaks at the upgrade: the three dashboards under `ops/grafana/Sepolia Consensus` plot it. Nothing a consensus client
  sees changes.
- **The Engine API is on by default for the chains that need a consensus client, with a persistent JWT secret (B-246).**
  - `conf/eth.conf`, `sepolia.conf`, `hoodi.conf`, `ephemery.conf` and `plataberget.conf` set
    `fukuii.network.engine-api.enabled = true`, so the Engine API listens on `localhost:8551` without an operator conf.
    ETC, Mordor and Gorgoroth are unchanged (off). The interface stays `localhost`.
  - With no `jwt-secret-path`, the secret is `<datadir>/jwt.hex`, as go-ethereum does it: loaded if present, otherwise
    created at the first start (32 random bytes as 64 hex characters, mode 0600, written to a temporary file and
    renamed). A file that is not 64 hex characters, or is readable by its group or by others, stops the start with a
    message saying how to fix it. The path is logged, never the secret. Before, an unset path gave a random in-memory
    secret that no consensus client could share. The consensus client takes `--execution-jwt <datadir>/jwt.hex`, or the
    configured path; use an absolute path to share the secret or to keep it where it is when the datadir moves. A
    configured path is never created: the file must exist and hold 64 hex characters (a group- or world-readable one
    draws a WARN). The consensus client must run as the same user as fukuii, as the default file is mode 0600.
  - With the Engine API on, a refused secret file or a port that cannot bind stops the node at once, with one ERROR
    line and exit code 1, before P2P starts. Before, a bind failure was only logged. Several instances on one host
    each need their own `network.engine-api.port` and datadir or `jwt-secret-path`; the ETC chains must opt in.
  - `fukuii ephemery` pins the path to `<root>/jwt.hex`, where `<root>` is the Ephemery root (your `fukuii.datadir`), when you set none, so the secret is the
    same across iterations and the Lighthouse companion keeps working after a reset.
- **`fukuii ephemery` needs no preparation step: the current Ephemery iteration is built in, and a node exits 75 at its
  reset (spec 028).**
  - The jar carries `ephemery-165`. At start, before the node's configuration loads, fukuii picks the newest current
    iteration (a cached one under `<datadir>/releases/ephemery-N`, or the bundled one) and runs it in its own datadir
    `<datadir>/ephemery-N`. Logs stay at `<datadir>/logs`. An operator's `custom-chains-dir` that holds
    `ephemery-chain.conf` is used as before, with no fetch and no exit.
  - At the iteration's reset the node logs a WARN and exits with code 75, for a supervisor to restart; set
    `fukuii.ephemery.exit-at-reset = false` to only warn.
  - **A restarted node refreshes itself.** When no iteration it holds is current, it fetches the one whose window
    contains now from `https://github.com/ephemery-testnet/ephemery-genesis` (https only, a host allow-list, size
    caps, a strict archive reader), validates it with the rules of `fukuii cli ephemery-fetch`, keeps it under
    `<datadir>/releases/ephemery-N` with the consensus client's `testnet/` directory, and runs it. Retries and waits
    share one budget, `fukuii.ephemery.refresh-timeout` (60 s). No network call is made while an iteration is current.
    A release not yet published exits 69 (a restart retries); a refused one, a republished one, a bad source or
    `fukuii.ephemery.refresh = false` after the reset exits 78. `fukuii.ephemery.source` takes an https mirror or a
    local directory (no network). See `docs/runbooks/ephemery.md`.
  - **`fukuii cli ephemery-fetch` downloads.** `--release ephemery-N` fetches a release; without `--out` it writes into
    the node's root (adding `testnet/` to an entry that is there), with `--out DIR` it writes the script's layout.
    `scripts/ephemery/fetch-genesis.sh` is now `exec fukuii cli ephemery-fetch` with `--out` defaulted: it needs no
    `curl` or `tar`, and its `testnet/` leaves out `parsedBeaconState.json` and `bootnode-keys/`.
  - **Behaviour change.** `conf/ephemery.conf` no longer sets a default `fukuii.blockchains.custom-chains-dir`
    (`~/.fukuii/ephemery-network/current/chains`). Someone who ran `fetch-genesis.sh` with its default `--out` and
    launched without `FUKUII_CONF_DIR` now runs the built-in iteration, which is the same one, in a new datadir
    (`~/.fukuii/ephemery/ephemery-165`); their old datadir is untouched. Launching with `FUKUII_CONF_DIR` is unchanged.
  - A network that is not configured now says which directory it looked in and whether it exists.
- **On proof-of-work chains (ETC, Mordor) the SNAP header download validates every header against its parent, and SNAP
  finalisation takes the pivot from that validated chain.**
  - **Header download.** Each header must pass the block-import header rules against its parent (extra data including
    the DAO rule, timestamp, difficulty, gas used and gas limit, number). The Ethash seal is checked on a sample, as
    go-ethereum and core-geth do: one header at a random position in every 100 of a response, the last header of every
    response, and every header in the 100 blocks up to the pivot. A response with a header that fails stores nothing;
    the peer that served it is blacklisted and the range is asked of another peer. The download continues from the
    hash of the last header it stored (new `AppStateStorage` key `BackfillBestHeaderHash`), and stores nothing above
    its target, whose hash it records (new key `BackfillTargetHash`). Headers a datadir stored before this release,
    during a SNAP sync still in progress, are downloaded again from genesis once, with the body and receipt cursors.
  - **Pivot.** The pivot's header hash is persisted with its number and state root (new key `SnapSyncPivotHash`).
    Finalisation waits for the header download to reach the pivot, then requires the pivot to be the downloaded chain's
    header at that number, with the persisted state root. A pivot that is not is replaced by the downloaded chain's
    header, and SNAP restarts and heals toward its state root. A pivot persisted without a hash (an older datadir) is
    checked by its state root.
  - **Pivot bootstrap.** The pivot header's header-only rules, Ethash seal included, are checked when it arrives; a
    header that fails is not stored, its peer is blacklisted and another peer is asked. When no eligible peer is
    left after such a header, the bootstrap stops, and the pivot is chosen again from the peers that remain.
  - **Blacklisting.** A peer that served a header failing these rules is blacklisted for 15 minutes (or the
    configured `sync.blacklist-duration`, if longer), in the node's shared sync blacklist as well as the download's
    own, and a static or trusted peer is not exempt. Other header-response errors keep the configured duration.
  - **Observability.** New counter `chain.header.rejected` (tags `reason`, `phase`); these logs carry the tag
    `[HEADER-CHECK]`. The header download warns, at most once a minute, when every connected peer is blacklisted.
  - **Config.** On proof-of-work chains the header hold is always on: `sync.snap-sync.chain-download-enabled` and
    `defer-chain-backfill-until-state-complete` are forced to `true`, and a config that sets either to `false` gets a
    warning at SNAP start. As a result, the body and receipt backfill after SNAP now runs on these chains even where
    the config turned `chain-download-enabled` off.
  - ETH and Sepolia: see the next entry.
- **On chains with a terminal total difficulty (ETH, Sepolia, and the chains that were proof of stake from genesis) the
  SNAP pivot is always the consensus layer's head or one of its ancestors, found by parent hash, and the SNAP header
  download is checked against the post-merge rules and anchored to that pivot.**
  - **Pivot refresh.** The new pivot is the header a pivot offset below the CL head, found by walking back from the
    head's hash: through the CL's blocks stored by hash when they are all there, else with one reverse
    `GetBlockHeaders` request of 192 headers from the head's hash. The run must start at the head and each header must
    be its predecessor's parent down to the pivot; the linked part, the pivot's ancestors in it included, is stored
    with the pivot (by hash only, apart from the pivot). A run that does not start at the head, or is longer than asked, is stored nowhere, its peer is blacklisted
    (as for a header that fails validation) and another peer is asked; a run that is short, or leaves the head's
    ancestry above the pivot (Besu answers all but the first header by its canonical number, so after a reorg an honest
    Besu peer serves one), is skipped without blame. A request is given `sync.peer-response-timeout` plus 5 s, so a
    peer that times out is not asked again. A failed fetch is retried from the newest CL head, not backtracked by block
    number, after 5 s doubling to 60 s while fetches keep failing. The pivot is at most 191 blocks below the CL head (a
    deeper `pivot-block-offset` is clamped, with a warning). The fallback for a pivot no peer serves stays at or below
    the CL head (the peers' best block may lead it by the serve-window margin only). The heal-at-a-newer-pivot recovery
    takes its pivot the same way.
  - **Pivot selection.** The CL head's stored header must have its fork's field layout and pass the post-merge
    header-only rules before it is committed. A pivot bootstrap target by block number persisted by an earlier run is
    not resumed. A pivot from the CL is not compared with the peers' advertised heights.
  - **`sync.engine-api-required = false` is ignored on these chains**: SNAP keeps waiting for the CL's
    `engine_forkchoiceUpdated` and never takes the peers' best block as its pivot; a warning is logged once
    `cl-wait-timeout` has passed.
  - **Header download.** A header with difficulty 0 must have a parent at or above the terminal total difficulty, its
    fork's field layout, and pass the import validator's post-merge rules against its parent; a header with difficulty
    above 0 must have a parent below the terminal total difficulty and not after a difficulty-0 parent, and must follow
    its parent's number. A response with a header that fails stores nothing and its peer is blacklisted, as on
    proof-of-work chains.
  - **Finalisation.** It waits for the header download to reach the pivot (the header hold is forced on, as on
    proof-of-work chains) and requires the downloaded header there to be the pinned pivot. When it is not, the pivot is
    kept: the downloaded headers above the highest header the two chains share are discarded and downloaded again
    (from genesis when none is within the pinned pivot's stored ancestry), and that header's number-index entry is put
    back in the same write; if the same pivot is missed again after such a rewind was applied, SNAP restarts and
    chooses a pivot from the CL. A pivot with no pinned hash, or whose pinned header is not stored, also restarts SNAP.
    The pinned hash of a pivot persisted after healing is the one the best-block record names, never the number index.
  - Where the hold comes before the Path-scheme publish, the publish now still runs when the hold ends.
- **Ops templates publish JSON-RPC on localhost only, keep the Engine API on the internal Docker network, and enable
  only the eth, web3, net and fukuii namespaces.** In every `ops/` compose stack (barad-dur ETC, Sepolia, ETH mainnet,
  multi-network, cirith-ungol, gorgoroth) the JSON-RPC HTTP and WebSocket ports, and the Kong Admin API, are published
  as `127.0.0.1:<port>`. The Sepolia and mainnet stacks no longer publish the Engine API (8561/8562); Lighthouse reaches
  it by service name on the compose network. The fukuii configs drop `personal`, `debug` and `qa` from
  `network.rpc.apis`; gorgoroth keeps `admin` for its static-peering workflow, and its `apis` setting, which sat under
  `server-address` and had no effect, now applies. Inside the containers the RPC and Engine API still bind `0.0.0.0`
  so Docker can forward to them. To reach RPC from another host, use an SSH tunnel or an authenticating TLS proxy.
  The `fukuii-cl-setup` and `fukuii-engine-api-setup` skills now say how to run a CL on another host.
- **The JSON-RPC WebSocket server accepts browser connections only from allowed origins (`ws.allowed-origins`, default
  localhost); clients that send no Origin header are unaffected.**
  The upgrade checks the `Origin` header against `fukuii.network.rpc.ws.allowed-origins` and answers 403, before the
  connection is accepted, when it is not listed. A client that sends no `Origin` header (a CLI, a library, a consensus
  client) is not a browser and is upgraded as before.
  - **Default.** The key is optional and is not in `network.conf`. When it is absent or empty, pages served from this
    machine are accepted: `localhost`, `127.0.0.1` and `[::1]`, on any port, over http or https. A browser dapp served
    from another origin needs that origin listed, for example `allowed-origins = ["https://app.example"]` (a list, or
    one comma-separated string); `allowed-origins = "*"` accepts every origin. A non-empty list replaces the default,
    so list `http://localhost` as well to keep it.
  - **Matching** follows go-ethereum's `--ws.origins`. An entry is `scheme://host[:port]` or `host[:port]`; a part it
    leaves out matches anything, so `https://app.example` accepts any port. Case is ignored and the port is compared as
    written. An entry that is not a valid origin, or has no host, is ignored with a warning.
- **JSON-RPC namespaces are chosen per transport, and HTTP and WebSocket serve only `eth`, `net`, `web3` and `fukuii` by
  default, as go-ethereum does (`network.rpc.http.apis`, `ws.apis`, `ipc.apis`). Breaking for operators who relied on the
  old default.**
  One list, `network.rpc.apis`, used to apply to every transport and defaulted to
  `eth,web3,net,personal,fukuii,debug,qa,admin`. Each transport now has its own key, and the shipped defaults are
  narrower on the two that face the network.
  - **Keys.** `fukuii.network.rpc.http.apis`, `fukuii.network.rpc.ws.apis` and `fukuii.network.rpc.ipc.apis`. Each falls
    back to `fukuii.network.rpc.apis`, which stays the shared key (it also sets the namespaces of the Engine API's
    `eth_`, `net_` and `web3_` pass-through). A value is a comma-separated string or a list; an unknown name stops the
    node at startup and names its key. None of the four keys is in `network.conf` any more, so a key an operator sets
    always wins over a default, and an `rpc.apis` that is set applies to all three transports as before.
  - **Defaults.** HTTP and WebSocket: `eth,net,web3,fukuii`. IPC: `eth,net,web3,fukuii,personal,debug,admin,miner,txpool,trace`,
    every production namespace, because file permissions protect the socket. `qa` (a dev-network tool), `test`,
    `testing` and `mcp` are not in the IPC default either. The `rpc` namespace (`rpc_modules`) is always on and now
    lists what the transport you call serves.
  - **Opting back in.** A node that needs `personal`, `debug`, `admin`, `miner`, `qa`, `txpool`, `trace` or `mcp` over
    HTTP or WebSocket must list it, for example `fukuii.network.rpc.http.apis = "eth,net,web3,fukuii,admin"` (or
    `ws.apis`). To keep the old behaviour on every transport, set
    `fukuii.network.rpc.apis = "eth,web3,net,personal,fukuii,debug,qa,admin,miner"` (or pass
    `-Dfukuii.network.rpc.apis=eth,web3,net,personal,fukuii,debug,qa,admin,miner`); `admin` and `miner` now carry what
    `net` and `eth` used to (below). A method outside its transport's list is answered with `-32601`, before any
    service is called. The GraphQL endpoint (`/graphql` on the HTTP port) is not governed by these keys;
    `fukuii.network.rpc.graphql.enabled` controls it.
  - **`net` keeps three methods.** The non-standard peer-management methods that carry a `net_` name
    (`net_nodeInfo`, `net_listPeers`, `net_connectToPeer`, `net_disconnectPeer`, `net_listBlacklistedPeers`,
    `net_addToBlacklist`, `net_removeFromBlacklist`) are served with the `admin` namespace, under the same names;
    `net` serves only `net_version`, `net_listening` and `net_peerCount`, as in go-ethereum. A caller that used one of
    them over HTTP or WebSocket needs `admin` in that transport's list.
  - **WebSocket subscriptions need `eth`.** `eth_subscribe` and `eth_unsubscribe` are answered with `-32601` on a
    WebSocket endpoint whose list has no `eth`; before, they were answered whatever the list said.
  - **The IPC socket.** The node sets the socket file to owner read/write only (0600) when it binds it, as go-ethereum
    does, and the node stops with an error if that fails on a POSIX file system. IPC serves more namespaces than HTTP and
    WebSocket by default, so the file permissions are what protect it.
  - **The `miner` namespace.** `miner_start`, `miner_stop`, `miner_getStatus` and `miner_setEtherbase` are in a new
    `miner` namespace, opt-in on HTTP and WebSocket (and in the IPC default), as in go-ethereum; they were in `eth`.
    `eth_setEtherbase` stays as a deprecated alias of `miner_setEtherbase`, served only where `miner` is enabled, and
    logs a deprecation warning once per node. `eth_mining`, `eth_hashrate`, `eth_coinbase`, `eth_getWork`, `eth_submitWork` and
    `eth_submitHashrate` stay in `eth`, so external miners and stratum proxies are not affected. To control mining over
    HTTP, list it: `fukuii.network.rpc.http.apis = "eth,net,web3,fukuii,miner"`. When `test` and `miner` are both
    enabled, `test` answers `miner_setEtherbase` (the retesteth harness uses it) whatever the order of the list; before,
    the namespace listed last won.
  - **Startup warning.** Enabling `personal`, `debug`, `admin`, `qa`, `miner`, `test` or `testing` on an HTTP or
    WebSocket endpoint that is not bound to a loopback address logs a warning that names the endpoint and the
    namespaces.
  - **Also fixed.** An `apis` value written as a list (`["eth","web3"]`) or as numbered keys
    (`-Dfukuii.network.rpc.apis.0=eth`), as `docs/MCP.md` showed, was not accepted; both are read now. The configurator
    wrote its `apis` and `websocket` settings where the node does not read them and never enabled WebSocket or IPC; it
    now writes `http`, `ws` and `ipc` blocks, each with `enabled` and its own `apis`, and marks the opt-in namespaces.
- **The `--tui` dashboard draws the worm-to-brain bars, in emoji or ASCII, at any size from 80×24 (spec 027 slice 1).**
  The progress bars are now the bars the logs already draw (`[====🪱....]🧠 52%`). Regular sync shows one Blocks worm;
  SNAP sync shows five worm rows (Overall, Accounts, Storage, Bytecode, Healing), each with its count and rate once, plus
  the contract count, the chain download and the time in the current phase. The account count and rate were drawn twice.
  - **Glyph sets.** `emoji`, or `ascii` (`~o` worm, `@@` brain) with the same column widths. The new
    `fukuii.tui.glyphs` (`conf/base/tui.conf`, default `auto`) draws ASCII when the locale is not UTF-8 or is unset
    (Windows hosts included); set `FUKUII_TUI_GLYPHS=emoji` to override (`emoji|ascii|auto`). An invalid `fukuii.tui.glyphs` stops the node with a named error;
    an invalid `FUKUII_TUI_GLYPHS` logs a warning and is ignored.
  - **Colour.** `NO_COLOR`, set to a non-empty value (no-color.org), draws without colour (bold and reverse video
    only), as does a terminal reporting fewer than 8 colours. A 256-colour terminal gets the 256-colour palette.
  - **Sizes.** Below 100 columns or 32 rows, and from 100×32, the dashboard has no logo; from 140×45 the logo sits in
    a column on the right. Before, it appeared above the body wherever it fit.
  - **Smaller fixes.** The startup wordmark spells FUKUII (the old one spelled FOOO). The footer reads
    `r Redraw  d Detach  q Quit`; the keys are unchanged. The idle SNAP phase no longer carries U+FE0F, which terminals
    drew wider than the TUI counted. A row cut at the right edge through a two-column glyph is padded back to the
    terminal's width instead of ending one column short.
- **The `--tui` dashboard moves, never waits on the node, and opens on a splash (spec 027 slice 2).**
  - **Motion, from a frame counter only.** A worm that is moving ripples behind itself, an `[ACTIVE]` row pulses, and a
    spinner turns beside "Starting node" and "Searching for peers". While anything moves the dashboard draws 4 frames a
    second, otherwise one. A frame equal to the last one is not written again, so an idle node at the head writes at
    most one frame a second.
  - **Stalls.** A Blocks worm whose block has not moved for 2 minutes stops rippling, shows `💤` (ASCII `z`) and turns
    yellow.
  - **Catching up.** The first time the node reaches the head, the worm crawls into the brain over 3 s and the header
    flashes; every later catch-up shows one quiet "✓ back at head" frame.
  - **Polling off the frame loop.** The peer manager and sync controller are asked together, on their own thread, with
    one 500 ms wait. A slow actor shows as `Unresponsive` on its own line while the rest keeps updating, and keys are
    handled when they arrive, at either pace.
  - **The splash is a view.** It shows the FUKUII logo whole, cropped to the creature, as the 12-line logo or as the
    wordmark, by terminal size, while the node starts, and any key skips it. It replaces the banner that held the
    terminal for 1 s with a sleep.
  - **Keys and settings.** `p` pauses and resumes the motion. New in `fukuii.tui`: `animation-interval-ms` (250),
    `status-poll-interval-ms` (1000), `reduced-motion` (false) and `splash-ms` (3000). `FUKUII_TUI_MOTION=reduced`
    (or `full`) and `FUKUII_TUI_NO_SPLASH` override them; under reduced motion only the worm moves, with progress.
- **The `--tui` dashboard has views, a layout that fits every size, and an alert row (spec 027 slice 3).**
  - **Views.** `1` Overview, `2` Sync, `3` Peers, `4` Chain; `Tab` cycles them; `?` or `h` opens Help over the view
    (the keys and the legend of the glyph set on screen), and any key but `q`, `r` and `d` closes it. `g` switches
    between the emoji and ASCII glyph sets without moving a column. Arrow, Home, Insert, Delete and function keys
    are ignored (their escape sequences used to be read as `d`, `h` and view keys). The header names the network, chain id, PoW or
    PoS, the uptime and the view; from 100×32 also the head and the peers, from 140×45 the version. The footer lists
    the keys.
  - **Alert row.** The row under the header, on every view, reads `✓ no alerts` or lists up to three conditions,
    errors first, with a count: no peer for more than 30 s, the peer manager or sync controller not answering (error),
    a stalled sync (2 minutes without a new block while blocks remain), a SNAP progress sample older than 90 s while
    SNAP runs, disk below 20G free on the datadir (below 5G an error), and fewer peers than a quarter of the maximum.
    It never moves. The peer count's own colour still turns yellow below half the maximum.
  - **Overview.** Peers and blocks (while SNAP runs, the pivot is the target), the endpoints, disk free, the JVM heap (and at 140×45 the GC share and the
    discovery table), the SNAP worm rows or the Blocks worm with its rate and ETA, the forks (the last active and the
    next, with its distance), and at 140×45 the longest-connected peers beside the logo.
  - **Sync view.** The worm rows on a 20-, 40- or 60-cell track by size; for SNAP, from 100×32, the recent and overall
    rates, the request, failure and timeout counters, the snap-capable peers and the phase timeline; for a regular
    sync, the session's imported blocks and the lag.
  - **Peers view.** Each handshaked peer's id, direction, address and how long it has been connected. Client, best
    block and score come with slice 4.
  - **Chain view.** Chain id, PoW or PoS and the fork timeline: on ETC by block number, from the fork names the
    startup log prints, with Olympia "not scheduled"; on ETH by timestamp, in activation order with the BPO forks and
    Amsterdam, against the head block's timestamp, each with its UTC time. Read for display only: no fork
    configuration changes.
  - **New readings, off the frame loop.** The status probe also reads disk free on the datadir, the JVM heap and GC
    time, the discovery counts, the best header's timestamp and SNAP's request counters (new read-only
    `SNAPSyncMetrics` accessors), each failure leaving only its own field empty.
- **The `--tui` dashboard has a log tail, the peers' clients and scores, the txpool and the import time (spec 027
  slice 4).**
  - **Logs view.** `5` or `l` opens the newest log lines, INFO and above, with their time, level and text; `-` goes a
    page back to older lines and `+` a page forward (they do nothing on the other views). A view scrolled back keeps
    its lines on screen as new ones arrive. The lines come from an appender of the TUI's own on the root logger,
    attached once the console appenders are suppressed and detached before they are restored, so the console and the
    log file see what they saw before. New in `fukuii.tui`: `log-ring-size` (1000, at most 10,000) and `log-level`
    (`INFO`; a logger's own level in `logback.xml` applies first). An invalid value stops the node with an error naming
    the key.
  - **Recent strips.** The Overview ends with the newest log lines (6 at 80×24, 10 from 100×32, the rest of the
    screen from 140×45); the Sync view with "Recent (sync)", the lines of the loggers under `blockchain.sync`.
  - **Peers view.** Each peer's client (name and version from its Hello) and best block, from the network peer
    manager, beside its direction and age; from 100×32 its address and score, from 140×45 the score's trend (`↑`, `↓`,
    `→` against the previous published scores, at the column's three decimals). Highest score first; a peer the
    scorer has no score for yet shows `—`, never 0. When the network peer manager does not answer, the title says
    so and the client and best block read `?`. The Overview's peers table at 140×45 lists the top 8 by score.
  - **Text from peers and logs is cleaned.** A client id and a log line are drawn without escape sequences, control
    characters, zero-width and direction-override characters, as one line of at most 512 characters, and in the
    ASCII glyph set as ASCII only, in the same columns. A peer can no longer write to the operator's terminal through
    its client id. A failure's reason on the alert row goes through the same cleaning.
  - **Txpool.** The pending transactions, and how many carry a blob (`1,204 (3 blob)`), on the Overview at every
    size and on the vitals row from 100×32. At 140×45 the GC share moves to the second row, beside the discovery
    table, so every cell fits down to 140 columns.
  - **Import time.** New gauges `regularsync.import.last.duration.seconds.gauge` and
    `regularsync.import.last.blocks.gauge`: how long the last block import's consensus call took (one block or a
    batch), and how many blocks it put on the chain, timed in regular sync's importer. The Sync view shows them for a
    regular sync (`Import   last 3 blocks in 61ms`).
  - **Motion.** A frame counts as moving when either of the next two ticks draws it differently: a worm near the start
    of its track drew two ticks alike, and the dashboard dropped to one frame a second for a beat.
- **The `--tui` dashboard has a consensus-layer panel on ETH and a mining panel on ETC, each with its alerts (spec 027
  slice 5).** Both only report: no Engine API response, status or timing, and no mining or DAG behaviour, changes.
  - **Consensus layer (ETH, Engine API on).** The Overview shows whether the consensus layer is calling (`waiting`,
    `connected`, `DISCONNECTED`), the age and status of its last `engine_forkchoiceUpdated` and `engine_newPayload`, the
    head, safe and finalized blocks (the safe and finalized numbers are looked up once and remembered), the JWT
    authentication failures when there are any, and the payload counts. The counts are labelled by what is counted:
    `app_engine_newpayload_invalid` has always counted an ACCEPTED payload with the INVALID ones, and keeps doing so, so
    the panel reads a new count of the ACCEPTED ones and shows VALID, ACCEPTED and INVALID apart (SYNCING only when
    something counts it; no caller does).
  - **Mining (ETC).** The Overview shows `Mining  off`, `Mining  off (internal) · external: 48.2 MH/s · getWork 1,204
    (20/min)` when external miners are asking the node for work (`mining-enabled` gates the internal CPU miner only), or
    mining on with the coinbase, hashrate, blocks mined and
    when the last was, stale shares, the `eth_getWork` count and its rate over the last minute, and the DAG with its
    ECIP-1099 epoch, its phase (preparing, loading from file, generating), its percent and a spinner. The hashrate is the
    last one submitted, so it does not fall when a miner goes quiet. Nothing of Olympia, a treasury or a base fee is on
    the panel.
  - **Alerts.** Error: no `engine_forkchoiceUpdated` for more than 60 s after one was heard. Warning: none yet 60 s
    after the node started, with the count of failed JWT checks when there are any (a secret that does not match
    leaves the consensus layer waiting for ever, and the panel says so on its first row); no `engine_newPayload` for more
    than 5 minutes while a peer, or the sync's target, is ahead of the node's head (a payload the node already held is
    answered without a record, so a node at its head is quiet, and one never recorded counts from when the consensus
    layer was first seen, so a late attach is not measured against the node's uptime);
    ETC mining on with a reported hashrate of 0 for more than 10 minutes, counted from when the DAG is loaded.
  - **New metrics.** `app_engine_newpayload_accepted`, `app_engine_auth_failures` (JWT checks answered 401, one number,
    no tag), `app_pow_dag_epoch` (`-1` before the first build), `app_pow_dag_phase`, `app_pow_dag_progress` and
    `app_pow_dag_loaded`. The 11 `app_engine_*` and 6 `app_pow_*` series that were there are unchanged. The mining
    metrics object is now initialised before the miner starts, when mining is enabled. With `--tui` on, an ETC node
    now exposes the `app_pow_*` series even with mining off, as the panel reads them on every poll.
- **SNAP sync on ETC and Mordor now ends with the exact pivot total difficulty (#1654).**
  `fukuii.sync.snap-sync.defer-chain-backfill-until-state-complete` is now `true` for every chain; before, only the
  Ethereum, Sepolia, Platåberget and Ephemery configs set it. With it off, ETC and Mordor finished SNAP before the
  header download reached the pivot, so the pivot's total difficulty was a peer interpolation (the block number with
  eth/69-only peers), and every block imported above it inherited the error. When the backfill later reached the
  pivot it wrote the exact value there, leaving a jump in the stored weights. Fork choice compares stored weights, so
  a fork branching at or below the pivot was weighed across that jump.
  - **What changes on ETC and Mordor.** SNAP finalisation waits until the header download reaches the pivot. Headers
    are stored from genesis with their parent's weight plus their difficulty, so the pivot's weight is exact. Bodies
    and receipts are fetched after the state is finalised instead of alongside it, as on the ETH chains, so they no
    longer compete with state writes for disk IO. Nothing changes on the ETH chains; their configs already set the key.
    A node whose SNAP config cannot be loaded now falls back to the same value.
  - **Cost in sync time.** This adds no download work: the headers were already fetched alongside state sync. Only
    the order changes, and regular sync now starts once both the state and the headers are in. Headers are fetched one
    1,024-header range at a time. At 0.5 to 1 s per range, ETC mainnet's ~25.7M headers (about 25,100 ranges) take
    roughly 3.5 to 7 h from the start of SNAP. Regular sync starts later only by the part of that still left when
    state sync finishes. This estimate is not measured yet; the fresh Mordor sync gate will measure it.
  - **Not covered.** Setting the key to `false`, or `chain-download-enabled = false`, still finishes with an estimate.
    The change applies from the next SNAP run, and it does not repair jumps that earlier syncs already wrote; that
    repair is planned for 0.12.0.
- **Scala 3.9.0 LTS at `-source:3.9` (spec 020, #1717). Breaking for projects that consume the published modules.** The
  build moves from Scala 3.3.8 (sbt 1.13.0 already shipped in 0.10.0). Node behaviour is unchanged. It was checked by importing
  the same fixed Mordor and Ephemery block ranges with the 0.10.0 build and with this one (every state and receipt root
  equal, import time inside the budget set for the move), and by the unit and ethereum/tests suites.
  - **Rebuild downstream projects.** `bytes`, `crypto`, `rlp`, `scalanet` and `scalanet-discovery` are compiled by
    Scala 3.9 and carry its TASTy; a project still on Scala 3.3 cannot consume them.
  - **Public `implicit class` wrappers in those modules are now `extension` methods with the same method names (#1714).** Call
    syntax (`bs.toHex`, `codec.xmap(f, g)`, `a + b`) and wildcard imports (`import X.*`) are unchanged. Code that imports
    or names a removed wrapper class itself (`import ByteStringUtils.ByteStringOps`, `ByteStringOps(bs)`) must import the
    extension method instead (`import ByteStringUtils.toHex`) or use the wildcard import. The removed classes are
    `ByteStringUtils.Padding`, `ByteStringUtils.ByteStringOps`, `RLPCodec.Ops`, `FiniteField.Ops.FiniteFieldOps`, and
    scalanet's `peergroup.implicits.{NextOps, PeerGroupOps, ChannelOps}` and `PeerGroup.ServerEvent.ServerOps`. The
    conversion wrappers (`ByteStringUtils.ByteString{Self,Array,Byte}Element`) are unchanged.
  - **for-comprehensions are elaborated differently from `-source:3.8` (SIP-62 "better fors").** A trailing
    `map(identity)` is dropped and value definitions are no longer tuple-wrapped. Comparing the 3.7 and 3.9 builds' bytecode,
    the only change is `map` removals on `Either`, `Option`, `Try`, `EitherT`, `IO`, `Resource` and scodec `Attempt`, where
    `fa.map(identity)` is `fa`; none on `List`, `Seq`, `Vector`, `Iterator`, `Array`, `Map`, `Future`, Pekko `Source` or
    fs2. Downstream code compiled at `-source:3.8` or later gets the same elaboration; it matters only for a type whose
    `map` has observable side effects.
  - **For contributors:** six more compiler warnings are build errors (`E028`, an implicit argument without `using`,
    alphanumeric infix, `_` as a type wildcard, `with` as a type operator, a type ascription after a pattern; `E205` is
    an error too, but cannot fire at `-source:3.9`), and `sbt formatCheck` (scalafix `--check` on `bytes`, `crypto`,
    `rlp` and the root, scalafmt on every module) now runs in CI's required "Test and Build" job (#1721). Scala 2
    wildcard imports are rejected everywhere; `return` is rejected in the four scalafixed modules (`scalanet` is not
    scalafix-checked). Run `sbt formatAll` before pushing: `scalafmtAll` alone covers the root project only.
- **RPC: `eth_call` now returns an error for a message whose frame fails, as go-ethereum does, on every chain.** A
  failure other than a revert (out of gas, an invalid opcode, a stack error, ...) used to come back as a successful
  `"0x"`. It is now JSON-RPC error -32000 with geth's message (`out of gas`, `invalid opcode: INVALID`). A revert is
  unchanged: error 3 with its data. Callers that read `"0x"` as success were told such a message would succeed. On
  Ephemery (Amsterdam), a 335 ETH beacon deposit "succeeded" from 47,880 gas, the calldata floor; on chain it needs
  260,654. The invalid-opcode message now names the opcode as geth does (`invalid opcode: PUSH0`, or `opcode 0xc not
  defined` for a byte with no name), in `eth_estimateGas` and the `eth_createAccessList` `error` field too. GraphQL `call`
  now reports a failed frame with `status` 0, the frame's output as `data` (so a revert reason reaches the client) and
  the gas it used. Before, an out-of-gas frame had `status` 1, and a revert had empty `data` and `gasUsed` 0.
- **SNAP healing completes on a live chain without walking the whole state trie (spec 022, #1671). Both chains.**
  Healing used to prove the state complete by walking every stored trie node: about 17 h and 787M nodes on Sepolia, and
  16-20 h on ETC mainnet. The Sepolia pivot moved about every 12 minutes, so the walk's result was thrown away and
  healing fell back to slow on-demand repair. A healed node now reaches disk only after its whole subtree is present,
  so a node on disk means its subtree is there, and healing is done when nothing is pending, held or excluded and the
  current root is present.
  - **What changed in the download and in healing.** Heal requests are keyed by trie position (Path) or by hash with
    parent edges (Hash), so a node needed at two positions is no longer lost, and two accounts with the same storage
    root both get their storage trie healed (#1682). A healed node waits in memory until its subtree is present (128 MiB
    by default, `fukuii.sync.snap-sync.healing.held-memory-limit`), then it and the ancestors it completes are written
    in one batch (#1684). Every give-up (an account skipped, abandoned at a storage force-complete, a root mismatch,
    unservable bytecode) is recorded durably, so an incomplete account never looks complete (#1685). Gaps at the
    account-to-storage edge are closed (#1690, #1691): an account with storage but no code now gets its storage
    fetched, and a storage reply with no slots no longer marks an account done when nothing was written; the account is
    recorded as excluded. The filter that de-duplicates code hashes was sized for 3M and, by calculation from Sepolia's
    logs, never queued about 17% of that chain's code hashes; it now holds 40M (about 206 MiB) and warns if a sync
    reaches that load.
  - **When the walk still runs.** A marker records that everything on disk was written under this rule, or covered by a
    clean walk (#1688); where it stands, healing completes with no walk and logs `[HEAL-COMPLETE] ... no full-trie gate
    walk` (#1695). The walk stays for a datadir an earlier jar wrote (a SNAP sync resumed on it pays one walk, once), a
    run that lost track, a fresh Path account phase over existing nodes, `pruning.mode = inmemory` and deferred
    merkleization.
  - **Measured.** Mordor (Hash), fresh datadir, public peers: hand-off 239 s after start with the root equal to the
    pivot's `stateRoot`, then 24 h following the head with no stuck sync and no ERROR lines (T062). Sepolia (Path),
    fresh datadir, public peers, NVMe host: storage done to hand-off 1 h 24 min 46 s, no gate walk, and the root
    matched block 12072545's `stateRoot` (T063, #1718). The 24 h head-follow was not run on Sepolia: the copy described
    under Known issues was still running when T063 was stopped.
  - **Upgrade.** The persisted healing frontier is retired: its column family is cleared once at the first start, and
    the disk it held is returned only when RocksDB compacts it (the size is not measured) (#1688). The `sync.conf` keys
    `healing-frontier-persistence`, `scoped-heal-verification`, `scoped-heal-max-paths` and `pruned-heal-verification`
    are gone, and a config that still sets them is ignored (#1700, #1701).
- **SNAP trie-node and bytecode replies are matched to their request by id, and a peer that does not echo the id now
  times out (#1693). Every SNAP sync.** `TrieNodes` and `ByteCodes` were taken from a peer whichever request they
  answered, so two requesters on one peer could cross. snap/1 requires the echo and fukuii's own server does it.
  geth-family, Besu and Nethermind are expected to comply; this was checked from the spec and from memory, not from
  their code, and Erigon and Reth are not verified.
- **RPC: a request's `type` field is ignored and the transaction type is inferred from the fields, as go-ethereum
  does (#1660, #1661). Every RPC path, both chains.** It covers `eth_call`, `eth_estimateGas`, `eth_createAccessList`,
  the `debug` and `trace` call methods, `eth_simulateV1`, `eth_sendTransaction`, `eth_signTransaction`,
  `eth_fillTransaction` and `personal_*`. This reverses the one deviation from geth that 0.10.0 documented (#1633):
  `gasPrice` with an access list and no `type` was rejected, and now builds a type 0x1 transaction. On ETC and Mordor,
  `"type":"0x2"` with no 1559 fields before Olympia now builds a legacy transaction instead of returning -32602. A
  type that is not active is still never signed or sent, because the activation check works from the fields present.
- **`eth_simulateV1` follows go-ethereum where a 159-case comparison with Erigon on Ephemery found differences (#1660,
  #1661).** Each item was settled against go-ethereum master's source. With `traceTransfers`, a contract creation's
  transfer log records the created address, not zero. `blockOverrides.blobBaseFee` reaches `BLOBBASEFEE`, in child
  frames too. `state` and `stateDiff` on one account, and moving a precompile onto an address already overridden in the
  same set, return -32000; malformed block and state override values return -32602 instead of being dropped silently,
  and so does an empty `blockStateCalls`. Per-call gas defaults to the block's remaining gas; asking for more returns
  -38015 `block gas limit reached`, then gas is clamped to the 50M budget. The default coinbase is the previous
  header's, not zero, and `blockOverrides.withdrawals` is applied from Shanghai on (credited before the request system
  calls, committed in the withdrawals root, returned in the body). Results change wherever the default coinbase, gas
  clamping or withdrawals matter. A second comparison, against geth v1.17.9, found more differences; they are listed
  under Known issues (#1727).
- **The sample TLS keystore is no longer shipped; generate a per-deployment server certificate with
  `tls/gen-cert.sh` (now a proper server certificate with SANs).** `tls/fukuiiCA.p12` and `tls/password` are gone.
  The script writes `tls/fukuii-rpc.p12`, a random `tls/fukuii-rpc.password` (both mode 600) and the PEM certificate
  `tls/fukuii-rpc.crt` for clients to trust; `--san` lists the names and addresses clients use (default
  `DNS:localhost,IP:127.0.0.1`), and the certificate is `CA:FALSE` with `serverAuth`. It needs `openssl`, no longer
  `pwgen` or `keytool`. HTTPS stays off by default (`certificate = null`); a config that points at the old files must
  point at the generated ones. The Gate Integrity check (C15) now rejects committed keystores, private keys and
  `.env` files.
- **CHANGELOG entries are fragments, assembled at release (B-144).** Nearly every open PR conflicted only in this
  file's `[Unreleased]` section, and without force-push each conflict cost a replacement PR. A PR now adds
  `changelog.d/<id>.<section>.md` (`<id>` the backlog id, PR number or a slug; `<section>` one of `security`,
  `breaking`, `changed`, `added`, `deprecated`, `removed`, `fixed`, `known-issues`) holding the bullet as it would
  appear here. `scripts/changelog/assemble.py` merges the fragments in heading order and natural id order and deletes
  them: at release prep `--version X.Y.Z` also turns `[Unreleased]` into the version section; `--check` validates the
  fragments (run by the non-required Changelog Fragments workflow) and `--dry-run` prints the diff. Entries already
  under `[Unreleased]` stay as they are.
- **Hive suites are required gates (B-550, B-551, B-557).** `.github/gates.yml` promotes `smoke-genesis`,
  `smoke-network`, `sync`, `engine` and `consume-rlp`, plus `EEST Amsterdam`, to `tier: required`. Each one cites as
  `evidence:` a green run on `main` that met its `min_tests`. `required_contexts` now lists the exact check-run names,
  such as `run / engine` and `Build Main Docker Image`; there is no check named `Docker Build`. Every required Hive
  and EEST workflow now runs on each PR and has a `changes` job (`_hive-changes.yml`, ported from main with #2145's
  `skipped` stand-in job in `_hive-sim.yml`) in place of a `paths:` filter. When a PR changes nothing the suite
  depends on, the job skips the suite and the required check still reports as passed. `hive-prague.yml` and
  `hive-osaka.yml` are deleted. Osaka ran zero tests and passed, because its fixtures held no Osaka test. Prague is
  covered by the `consume-engine` shards. The `main` ruleset must drop `Consume-engine Prague sweep` and
  `Consume-engine Osaka sweep` before 0.13.0 merges (`.github/BRANCH_PROTECTION.md`).
- **The hive client definition has one source (B-569).** `hive/fukuii/` is now identical to the fukuii
  definition proposed to ethereum/hive (`clients/fukuii/`). The Dockerfile takes `baseimage`/`tag` build
  args, `Dockerfile.git` builds from source, and `hive.yaml` declares the `eth1` role. A new nightly workflow,
  `hive-upstream-definition.yml`, fails when the two copies drift. It also smoke-tests hive's own copy
  against the candidate build, so a change the published definition would not survive is caught before it
  reaches `chipprbots/fukuii:latest`.

### Added
- **EIP-7892 BPO3, BPO4 and BPO5 (B-443).** An ETH-family chain conf may now declare `bpo3-timestamp` ..
  `bpo5-timestamp` with matching `blob-schedule.bpo3` .. `bpo5` entries (go-ethereum's `BPO3Time`..`BPO5Time`); they
  were refused before. Each one sets the blob target, max and base-fee update fraction from its timestamp, enters the
  EIP-2124/6122 fork id, and is listed by `eth_config` and the console. The loader keeps go-ethereum's fork order
  (cancun <= prague <= osaka <= bpo1 <= bpo2 <= amsterdam <= bpo3 <= bpo4 <= bpo5) and refuses `bpo6-timestamp`. On a
  chain without Amsterdam, BPO3/BPO4 payloads use the Osaka Engine API methods (newPayloadV4, forkchoiceUpdatedV3,
  getPayloadV5), as execution-specs' `BPO2ToBPO3AtTime15k` / `BPO3ToBPO4AtTime15k` fixtures do. No shipped network
  schedules BPO3, so mainnet, Sepolia, Hoodi and Platåberget are unchanged. Not yet mapped: Ephemery's `bpo3Time` and
  hive's `HIVE_BPO3_*` variables (both still refused or ignored).
- **TLS on the Engine API and the metrics endpoint; metrics binds loopback by default (spec 030 S5, B-358).**
  `network.engine-api.tls { enabled, profile }` serves the authrpc port over server TLS; JWT stays mandatory, the
  listener never asks for a client certificate, and a `client-auth` key there refuses the start. `metrics.tls { enabled,
  profile, client-auth }` serves `/metrics` over TLS with `none`, `want` or `need`, refused handshakes counted in
  `app_tls_handshake_failures_total{listener="metrics", …}`, and both reload with their profile. **`metrics.interface`
  is new and defaults to `localhost`: the endpoint bound every interface before.** A Prometheus server on another host
  needs `metrics.interface` set (to an address or `0.0.0.0`), preferably with TLS. The repository's container
  deployments (`ops/barad-dur`, `ops/cirith-ungol`) set `interface = "0.0.0.0"`; scripts that scrape `127.0.0.1` need
  nothing.
- **Runtime edits of the P2P node allowlist (spec 030 S10, B-363).** `admin_addNodesToAllowlist([enodes])`,
  `admin_removeNodesFromAllowlist([enodes])` and `admin_getNodesAllowlist()`, modelled on Besu's `perm_` node methods.
  Add and remove are all-or-nothing and need `node-allowlist.file`: the file is re-read if edited by hand, the edit
  written to a temporary file in the same directory, flushed and renamed over the file before the call answers, so a
  crash leaves the old list or the new one; the next reload sees no change. An entry listed only by config, a static
  node or a bootnode cannot be removed at runtime. The methods are in `admin`, which no HTTP or WS default serves:
  reach them over IPC, or where an `apis` key or an identity rule grants `admin`. Every edit is logged at INFO with
  the caller's identity rule (or transport) and counted in `app_p2p_allowlist_edits_total{op, result}`.
- **TLS material and identity rules reload without a restart (spec 030 S4, B-357).** Each TLS profile re-reads its
  keystore, truststore and password files when their content changes (`reload { enabled = true, interval =
  1.minute }`; a SHA-256 of the content, so a same-second edit and a Kubernetes `..data` symlink swap are both seen).
  A replacement that validates serves every new handshake, open connections keep theirs, and no session from before
  it is resumed, so a client whose CA was removed is refused at once. One that does not validate keeps the material in
  service, logs an ERROR and counts in `app_tls_reload_failures_total{profile}`; successes count in
  `app_tls_reloads_total{profile}`. `app_tls_certificate_expiry_seconds{profile, role}` follows the certificate in
  service, and a WARN is logged once a day within the profile's `expiry-warning` (14 days). Identity rules may live in
  `network.rpc.client-identities-file`, re-read on the listeners' reload interval: a change applies to new HTTP
  requests and new WebSockets, an open WebSocket keeps its identity, and setting the file and an inline list together
  refuses the start.
- **Client-certificate identities select the JSON-RPC namespaces (spec 030 S3, B-356).** On an HTTP or WS listener
  with `tls.client-auth = want` or `need`, `fukuii.network.rpc.client-identities = [ { name, match { san-dns,
  san-uri, subject-cn, sha256 }, apis } ]` maps a verified client certificate to the namespaces it is served. The
  first matching rule wins, and all of its match keys must hold (exact match). A rule's `apis` is a grant: it may name
  namespaces the listener's own `apis` does not, such as `admin` or `debug`. A caller with no certificate, or one no
  rule matches, is served the listener's own `apis`. `graphql` in a rule grants `POST /graphql`; a matched caller
  whose rule does not list it is answered as if GraphQL were off. A refused call answers `-32601`, as a disabled
  namespace does, and counts in `app_rpc_namespace_denials_total{identity_rule, namespace}` (a rule name, `anonymous`
  or `unmatched`). `rpc_modules` lists the caller's own set. On WebSocket the identity is fixed at the upgrade. The
  start-up line of each such listener lists every rule's grant. A rule that names `graphql` while GraphQL is off, or a
  rule list with no `want` or `need` listener enabled, refuses the start. The non-loopback warning still reads the
  listener's own `apis` only.
- **One outbound TLS factory (spec 030 S7, B-360).** `tls/OutboundTls` makes the TLS of the node's outbound HTTPS
  clients from a profile named in config, or `system` (the JDK's default trust, no client certificate): host names are
  always checked, a profile's truststore is its only trust, its keystore is presented when the server asks for a
  client certificate, and no redirect from https to http is followed. The faucet's `rpc-client` takes
  `faucet.rpc-client.tls-profile` (the deprecated `certificate` block still maps, removed in 0.13.0; both together
  refuse the start); the checkpoint download takes `sync.checkpoint-sync-tls-profile`; the Ephemery release fetch,
  which runs before the node's configuration is read, uses `system`. `scripts/check-outbound-tls.sh`, run in CI, fails
  on TLS made outside the factory where `scripts/outbound-tls-allowlist.txt` does not allow it.
- **Every outbound client on the factory (spec 030 S8, B-361).** The PoW work notifier takes
  `mining.notify-tls-profile`, the external-IP lookup's HTTPS step `network.server-address.external-ip-tls-profile`,
  and `download-bootstrap` `bootstrap-download.tls-profile` (default `system` for all three). `download-bootstrap` now
  fetches `https` URLs only. The dashboard's endpoint test presents the listener's own keystore to an HTTPS listener
  with `client-auth = "need"`, and verifies the listener's certificate on `tui.probe.tls-profile` when that is set.
  The legacy `security/` TLS code (`SSLContextBuilder`, `SSLContextFactory`, `SSLConfig`, `KeyStoreUtils`), which
  served the single HTTPS listener and the faucet client, is removed; the outbound-TLS allowlist holds no S8 line.
- **Mutual TLS on the JSON-RPC HTTP and WebSocket listeners (spec 030 S2, B-355).** `network.rpc.http.tls.client-auth`
  and the new `network.rpc.ws.tls { enabled, profile, client-auth }` take `none`, `want` or `need`. Under `want` and
  `need` the profile's `truststore` verifies every presented client certificate; `need` also refuses a client with
  none, during the handshake, before any HTTP is read. A refused handshake counts in
  `app_tls_handshake_failures_total{listener, reason}` (`no_client_cert`, `untrusted_client_cert`,
  `expired_client_cert`, `protocol`, `other`) and is logged at WARN at most once per remote address per minute, with
  the number suppressed. HTTP and WS on one port must take the same TLS setting, or the node refuses to start. A WSS
  listener that cannot bind stops the node. `tls/gen-cert.sh ca`, `server --ca` and `client --ca` issue a test CA (with
  a truststore) and the certificates it signs; the command-less form still writes a self-signed server certificate.
- **The `--tui` dashboard can act on the node (spec 029 slice 7, ADR OPS-004).** The Ops view (`9`) lists the
  actions; each can be typed at the `:` prompt from any view, and `a` acts on the selected peer, miner or action.
  - **What it can do.** Read: `config [filter]` (the effective configuration, secrets hidden), `tunables`, `deps`,
    `test-rpc`, `net`. Change: `loglevel <level> [logger]` and `loglevel reset`, `maxpeers <n>`, `peer trust`,
    `peer untrust`, `threshold <name> <value>`, `peer add <enode>`, `peer drop <id>`, `peer block <address>`,
    `peer unblock <address>`, `coinbase <address>` (ETC), `rpc stop|start <http|ws>`, `dbcheck`, `detect-ip`,
    `bundle` (a support bundle under `<datadir>/support/`), `mining stop` (ETC).
  - **How an action is confirmed** depends on what it can break: a reading runs at once; a setting that can be put
    back asks in a dialog with Cancel focused; an action that interrupts a peer or a caller asks for `y`; an action
    the process cannot undo asks for the word `stop`. Every dialog first shows what will change, read from the node,
    and an action that cannot be done says why and cannot be confirmed. Pasted text confirms nothing.
  - **Stopping the node from the TUI now takes the word.** `q` opens the dialog as before; `y` no longer stops the
    node: type `stop` and press `Enter`. `Ctrl-C` is unchanged.
  - **Nothing new is reachable from the network.** The actions call the node's own service functions in process: no
    RPC method is added and no namespace is enabled. Each attempt writes one INFO line from the logger
    `fukuii.tui.ops`. With `fukuii.tui.read-only = true` only the readings run.
  - **Not offered:** `mining start` is always refused (this client cannot start a miner that was off or was
    stopped), and compaction, snapshots, restarts and reloading configuration are listed in the Ops view with the
    reason for each.
- **The JSON-RPC HTTP and WebSocket servers can be stopped and started again in process (spec 029 slice 7).** Used
  by the dashboard's `rpc stop` and `rpc start`; nothing calls it over RPC. On stop, HTTP requests in flight finish
  and the WebSocket server closes its own connections and drops their subscriptions.
- **New metric `app_pow_miner_running` (spec 029 slice 7):** 1 while the built-in ETC miner is mining, 0 before it
  starts, after `miner_stop`, and after its coordinator has stopped for any reason. `eth_mining` also counts external
  miners and stays true for `miner-active-timeout` after a stop; this gauge does not. Mining itself is unchanged.
- **Hoodi is a built-in network (spec 028 slice 1).** `fukuii hoodi` starts the Hoodi testnet (chain id 560048)
  from the shipped `conf/hoodi.conf` and `conf/base/chains/hoodi-chain.conf`, with no setup. The genesis hash fukuii
  computes (`0xbbe312868b376a3001692a646dd2d7d1e4406380dfd86b98aa8a34d1557c971b`, state root `0xda87d7f5...7576`) and the
  five fork ids (`0xbef71d30` through `0x23aa1351`) are pinned by tests against go-ethereum and the public Hoodi RPCs.
  Peers come from four static `:30303` enodes and the Ethereum Foundation's DNS tree `all.hoodi.ethdisco.net`
  (added to the shipped trust anchors); the five EF NodeOps enodes that Hoodi lists with TCP port 0 are not listed,
  because fukuii would dial port 0. Hoodi has no Amsterdam fork scheduled. See `docs/runbooks/hoodi.md`.

- **Every peer the node deals with has a reliability score, exported to the metrics registry (spec 027 slice 4a).**
  `PeerScoringManager` (written long ago, never constructed) is now built once per node and fed from the peer events:
  a successful handshake (`PeerManagerActor`), a failed handshake and a protocol violation (`PeerActor`), a response
  with its round-trip time and a timeout (`PeersClient` for eth requests, `SNAPRequestTracker` for SNAP requests), and a
  blacklisting of a peer id. Nothing decides on a score: no dial, peer selection, blacklist or disconnect reads it; the
  scores are for the operator and the TUI's Peers view.
  - **Metrics.** Gauges `network_peers_scored_gauge`, `network_peers_score_average_gauge` and
    `network_peers_score_{high,medium,low}_gauge` (high 0.7 and above, medium 0.4 up to 0.7, low below 0.4). They count
    every peer the scorer tracks, connected or not, crawlers that failed a handshake included, so they are not the
    number of connected peers (compare `network_peers_incoming_handshaked_gauge` and
    `network_peers_outgoing_handshaked_gauge`). The per-peer scores are not metric series; they are read through
    `NetworkMetrics.peerScores`.
  - **Scoring changes that wiring needed.** A score is a function of the history and an injected clock (it read the wall
    clock). Events for one peer are applied atomically (the get-then-put lost updates under load). The score map is
    bounded at 4096 peers; entries never seen alive (a crawler's failed handshake) are evicted first, then the oldest
    `lastSeen`. A failed handshake, a timeout, a protocol violation and a blacklisting never raise a score: only a
    successful handshake and a response refresh `lastSeen`, a blacklisting counts against the compliance term, and
    timeouts no longer dilute the violation rate. The compliance term counts blacklistings as they are added: one
    request timeout is scored as a timeout and again when the owner blacklists the peer for it, a refresh of a standing
    blacklisting counts again, and the count never decays.
- **Background state audit after SNAP or checkpoint hand-off (spec 022, #1693). Both chains.** After hand-off a
  throttled walk (25% duty cycle) from the current head checks every node's hash, every account's code and every
  storage trie, fetches what is missing and logs each hole with its position. It does not block import, and it replaces
  the blocking recovery scan at start: a start with a recovery flag down goes straight to regular sync. A node that
  fails its hash check is deleted only after 3 failed passes at least 1 h apart; a node that passes it is never
  deleted. A node that never ran SNAP owes nothing; every other node, an upgraded one included, owes one full pass. On
  Mordor a clean pass over 5.54M nodes took 20 to 34 minutes; the length at Sepolia and mainnet sizes is not measured
  (T063 stopped before the audit ran). It is on by default, is switched off with
  `fukuii.sync.snap-sync.background-audit.enabled = false`, and never runs under `pruning.mode = inmemory`. Holes met on
  demand are counted by `state_ondemand_fetch_total` and `engine_state_hole_total{kind}` (#1695).
- **GraphQL `Block` gains `slotNumber` and `blockAccessListHash` (#1629, #1668).** They carry geth's names, types and
  nullability (`Long` and `Bytes32`, both nullable) and are null before Amsterdam, so always null on ETC. No other field
  changes, so a client that does not select them sees the same output.
- **ETH chains run on Windows: a blst backend for the EIP-2537 BLS12-381 precompiles (B-151).** eth_pairings
  (`org.hyperledger.besu:bls12-381`) ships no Windows build, so since B-135 a node on a chain with the precompiles
  (0x0b-0x11, ETH Prague onward and ETC Olympia) refused to start there. The precompiles now run on supranational blst
  through `tech.pegasys:jblst` 0.3.18 (Apache-2.0) wherever eth_pairings does not load; Linux and macOS keep
  eth_pairings. blst gives the same bytes as eth_pairings and Besu's gnark on all 3,636 inputs of the EIP-2537
  differential corpus, invalid-input rejections included. `fukuii.vm.bls12-381-backend` (`FUKUII_BLS12381_BACKEND`)
  forces `eth-pairings` or `blst`; `auto` is the default. A chain whose chosen library does not load still refuses to
  start (ADR VM-008).
- **ETC checkpoint archive published and pinned (B-379).** A fresh ETC node can start from block 25,808,558
  instead of syncing from genesis: set `fukuii.sync.checkpoint-sync-url =
  "https://storage.googleapis.com/fukuii-checkpoints/etc/etc-25808558.checkpoint"` (17.7 GB, SHA-256 `39a5dc64…fe95`)
  on an empty datadir. `etc-chain.conf` now pins the block hash (`0x7b3be997…9422`), so the node imports that
  archive without the operator supplying a hash and refuses any other. The archive is the spec 018 EG-12 export,
  verified on import (root equal, block 25,808,559 executed on it equals the network's).
- **Ephemery releases may schedule BPO3 to BPO5 (B-457).** The Ephemery release engine (`fukuii ephemery`,
  `fukuii cli ephemery-fetch`) refused a genesis declaring `bpo3Time`..`bpo5Time` or a `blobSchedule.bpo3`..`bpo5`
  entry ("cannot map"), so the node could not follow an iteration that schedules them. It now maps them to the chain
  configuration's `bpo3-timestamp`..`bpo5-timestamp` and `blob-schedule.bpo3`..`bpo5`, in go-ethereum's fork order
  (BPO3 after Amsterdam, each BPO after the previous one). Every generated `ephemery-chain.conf` now carries the three
  timestamp keys, `null` when the release does not declare them; a cached iteration written by an older fukuii still
  loads unchanged.

### Fixed
- **The P2P node allowlist's metrics were never exported (spec 030, B-400).** Its meters were created when the start-up
  check first read the allowlist, before the node configured its metrics, so `p2p_allowlist_rejections_total`,
  `p2p_allowlist_size`, `p2p_allowlist_reload_failures_total` and `p2p_allowlist_edits_total` went to a throwaway
  registry (found by a three-node run on dev-node). They are now looked up in the registry in use and registered once
  metrics are up. The refusals, logged at DEBUG one by one, are also summed at INFO each minute (FR-051):
  `P2P node allowlist refused <n> inbound and <m> outbound connection(s) since the last summary`.
- **JSON-RPC over IPC answered methods with parameters `-32602` and every call `id: null`.** json4s's reflective
  extract of the request left `params` and `id` empty on Scala 3; the IPC server now reads the fields itself. It also
  read requests 32 characters at a time and stopped at the first prefix that parsed, cutting long requests; it now
  reads each whole value, with or without a newline after it. Found running spec 030's quickstart
  (`admin_addNodesToAllowlist` over IPC).
- **`admin_blockIP` blocks the address (B-277).** It only added the address to a list that nothing read, so it blocked
  nothing. The node now refuses inbound connections from the address, never dials it (any path: discovery, snap
  redials, `admin_addPeer` and trusted peers, `net_connectToPeer`), and disconnects the peers connected from it when
  the call is made. `admin_unblockIP` of a blocked address also clears its automatic blacklist entry and dials the
  maintained peers at it again. The address must be an
  IP literal (a host name is refused; IPv6 is kept in its canonical form). **Not blocked:** discovery (UDP) packets to
  and from the address. The block lasts until the node restarts, and the `blocked-ips` setting is still not read.
- **A bad enode URL no longer reaches the peer manager, and `admin_maxPeers` refuses a negative limit.** `admin_addPeer`,
  `admin_addTrustedPeer` and `admin_removeTrustedPeer` read the node id from the URL inside the peer manager, so a URL
  without one threw there and restarted the actor. They now refuse, with `false`, anything that is not `enode://` with
  a 128-hex-digit node id, a host and a port in 1..65535 (a `?discport=` query is ignored). `admin_maxPeers` answers
  an invalid-params error for a negative limit; 0 and any larger number are accepted as before.
- **`pow_blocks_mined_total` counts the blocks fukuii's own Ethash miner seals (B-275).** It counted only blocks handed
  in by `eth_submitWork`, so a node mining with its internal miner showed 0 blocks mined in `/metrics` and on the
  `--tui` mining panel. Both paths now count a block when it is handed to the sync controller, before its import is
  known; on the internal path `pow_last_mining_duration_ms` is the nonce search's time (still 0 after `eth_submitWork`).
  The mocked miner (`MockedPow`, test mode) seals no PoW and is not counted. Metrics only: no block changes.
- **SNAP progress no longer goes backwards in the log, in the log's worm block or on the `--tui` Overall worm
  (B-044).** The accounts percentage fell and climbed because the account-count estimate left out a range whose
  response was still being inserted (it counted the rest of that range as done); the storage percentage swung because it
  divided the slot count, which rises with every response, by an estimate pushed only when a contract completes (51%
  against 1% of contracts done, then back down); and the Overall worm dropped to its stage floor when a percentage
  passed 100. The storage percentage is now the share of contracts done, and the percentage is held at its highest
  value within a phase, never past 100. A restart still starts from zero, and now logs what it dropped.
  - **Fixed here:** the log line, the Accounts and Storage rows of the log's worm block, and the `--tui` Overall worm.
  - **Not fixed here:** the `--tui` dashboard's own Accounts and Storage rows (`SnapRows`) still divide the raw count by
    the estimate, so its Storage row can still run ahead of the contracts done between estimate pushes. They follow the
    held percentage in spec 027 slice 3.
  - **Still can fall,** because their total is a running count of work found so far: the Bytecode row, and the Storage
    row while the account phase is still finding contracts.
- **A PoW block mined by fukuii is built on the state block import computes for it (B-167).** fukuii's PoW miner
  (internal, or `eth_getWork` / `eth_submitWork`) now runs import's steps before the first transaction
  (`BlockExecution.applyBlockPreamble`, moved there unchanged: the DAO fork block's drain, EIP-4788, EIP-2935), and pays
  the rewards on the header as it is sealed, with the gas the block used. On ETH configs it gives a block after London
  EIP-1559's base fee, with the gate and the function import's header validation uses (`BaseFeeCalculator`); before,
  such a block failed import's header rules. ETC and Mordor blocks are unchanged: the steps do nothing there, and the
  headers carry no base fee. ETH's real blocks come from the Engine API, which this does not touch.
- **A block whose parent this node lacks no longer gets the peer that sent it blacklisted (B-007, #1683).** Regular sync
  read such a block as a bad block, and blacklisted the peer for 60 s. The gap is the node's, not the peer's. T062 (Mordor,
  24 h) blacklisted 33 peers for `Block import error: UNKNOWN_PARENT: parent header not found` in a run with only five
  reorgs, and the peer count drifted from 13 to about 7. #1683 saw it right after SNAP hand-off (`Could not get weight for
  parent`), where the only peer was blacklisted and sync waited for it to expire. No block is imported that was not
  before: a block is still not imported until its parent is here.
  - **Why.** A block a peer announces (`NewBlock`) can hang from a block this node does not have: a competing tip on a
    reorging chain, or a fetcher whose head is ahead of the chain's after an announce the importer was too busy to take.
    Block import used to answer that `UnknownParent`, which the importer takes as no one's fault; ETCM-1058 (consensus
    replacing block import) turned it into a failed import, and the failed import blacklists the announcing peer. Right
    after hand-off the pivot floor made the same mistake for a fetched batch: it imported a batch without checking that
    it continues the chain, and failed on its first block.
  - **Now.** The block is an orphan (`UnknownParent` again), the fetcher goes back to its parent and fetches the branch,
    and no one is blamed. core-geth does the same: `eth/fetcher/block_fetcher.go` (`importBlocks`) logs `Unknown parent
    of propagated block` at debug and drops the block, and drops a peer only for a header that fails verification. At the
    pivot floor, a batch that does not continue the chain makes the fetcher fetch the blocks between the best block and
    the batch, instead of importing it and walking back one block at a time.
  - **Protection kept, bounded.** A peer that announces 5 blocks in a row whose parent never arrives, with none of its
    blocks imported or queued in between, is blacklisted for the usual period, that peer itself and not whoever the fetcher
    last recorded for the block's number. A block it announces that this node already has does not reset the count. A
    block that fails to import 3 times in a row still evicts its peer, and a block that is invalid is blacklisted at
    once, as before.
  - **To watch.** `regularsync.orphan.blocks.total{source,outcome}` counts them (`announce` or `batch`; `branch-fetch` or
    `blacklisted`). An orphan announce logs at INFO (`Orphan announce: ...`), and an orphan batch at WARN, no longer
    ERROR. If the pivot floor sends the fetcher back to the same block 3 times in a row, the fetched blocks above it do
    not continue from our best block, which is what a pivot that is not on the network's chain looks like: a WARN
    (`Pivot floor: ...`, again every 3 more) and `regularsync.pivot.floor.gap.repeats.total`. A re-sync is then needed.
- **A plain HTTP request to the JSON-RPC WebSocket port no longer registers a connection.** The server set up a
  connection with the subscription manager before it knew the request was a WebSocket upgrade, and for a request that
  was not one, nothing ever closed it. The connection is now set up only once the upgrade is accepted, and a request
  that is not an upgrade is answered with 400 as before.
- **The Engine API answers 401 to a malformed JWT instead of a server error, and accepts only HS256.**
  A token whose signature was not valid base64url made the authenticator throw, so the request got HTTP 500 and a
  stack trace in the log. Every malformed token now gets 401 with a short reason: wrong number of segments, a header,
  payload or signature that is not base64url, JSON that does not parse, an `iat` that is missing or out of range. A
  header whose `alg` is not `HS256` is rejected too, as go-ethereum does. A valid token is accepted as before.
- **A missing BLS12-381 or KZG native library no longer forks the node off the network (B-135).** The BLS12-381
  precompiles (0x0b-0x11) and the KZG point-evaluation precompile (0x0a) run on native libraries. When one was missing,
  the precompile counted it as an ordinary failure: the call consumed all its gas and returned nothing, where every
  other client returned the result. The node then computed a different state root from the network and logged nothing.
  Besu ships no Windows build of the BLS12-381 library, and the KZG trusted setup was loaded only when a Cancun
  timestamp was configured, so never for ETC Olympia.
  - **At startup** the node loads and probes each native library the configured forks need: BLS12-381 from ETH Prague,
    KZG from ETH Cancun, and both from ETC Olympia once it is scheduled. If one is missing, the node logs which library
    and exits with status 1. ETC and Mordor need neither while Olympia is unscheduled.
  - **At call time** a missing library halts the node with status 1, naming the library in the log, instead of
    failing the call. The halt happens where the library is found missing: a fatal error thrown inside Cats Effect, on
    the block import and RPC paths, left the JVM running with the import stuck. A thread that dies of any other
    `VirtualMachineError` is now also logged at ERROR. An input the library rejects still fails the call with the same
    gas as before, and with the libraries present every result is unchanged.
  - **Breaking on Windows for ETH mainnet and Sepolia:** these nodes now refuse to start there, because the BLS12-381
    library has no Windows build. Before, they ran and diverged on any block that calls a BLS12-381 precompile.
- **Stored total difficulty is repaired once, in the background, and kept exact (#1654). ETC/Mordor; ETH too.**
  Fork choice compares stored chain weights. Earlier releases left jumps in them: a SNAP pivot finished with a peer
  estimate, whose exact value the header backfill later wrote under every block that had inherited the estimate, and
  the restart calibration of 0.7.0 to 0.10.x, which rewrote the head. A fork branching below a jump was weighed
  across it. A new datadir marker, `chain.weight.invariant`, says every stored canonical weight is the genesis weight
  plus the difficulties up to its block, the value import writes.
  - **The one-time pass.** On a datadir without the marker (every datadir an older release made), regular sync starts
    a background pass with no lock held. It scans forward from genesis (heights, headers and weights, in batches of at
    most 256 that do not fill the block cache, paced at a 50% duty cycle), saving its place every 10,000 blocks so a
    restart resumes. It waits wherever the header backfill has not stored a header yet, and a reorg below its place
    sends it back to the highest place still canonical. Every weight that differs is then rewritten bottom-up in
    chunks of 10,000, paced like the scan and still with no lock (a block's exact weight depends only on its
    ancestry); a run that breaks under it (the chain moved) goes back to the scan. Blocks imported meanwhile, which
    inherit the not-yet-repaired head (tens a second during a consensus client's catch-up), are rewritten the same way
    while 1,000 or more remain. Only the last step takes the import lock and then the chain insert lock exclusively:
    it checks the blocks imported since, and every block mapped above the best block (an Engine API payload not yet
    promoted), then writes those and the marker in one batch. That hold covers fewer than 1,000 blocks, so Engine API
    `newPayload` calls are not held past a consensus client's timeout. Only one pass runs at a time.
    Logs are tagged `[CW-RECONCILE]`, with a progress line every 1,000,000 blocks and a summary. Gauges:
    `chainweight.reconcile.block.gauge`, `.differing.blocks.gauge`, `.repaired.blocks.gauge` and `.state.gauge`. More
    than 10,000 distinct differences stops the pass with an ERROR and leaves the marker off; nothing is lost.
  - **Operator note: duration.** ETC mainnet has about 25.7M blocks, read as roughly 77M batched point reads at a 50%
    duty cycle. That is about 0.5 to 3 h on an SSD and more on a spinning disk; this estimate is not yet measured.
    The pass runs once per datadir, and import goes on throughout.
  - **The marker.** It is set by the write that follows a new datadir's genesis and by the pass. A SNAP hand-off sets
    it only if the marker stood when that SNAP began (or the datadir held nothing above genesis) and the pivot's weight
    is exact (`REAL_DB_TD` or `DERIVED_FROM_PARENT`). A re-SNAP over a datadir an older release wrote leaves it to the
    pass. It is taken away by a SNAP start, a checkpoint import, an accepted seed and any calibration write. While it
    stands, the timed TD calibration writes nothing, and a peer's higher TD no longer gets it disconnected. Before, a
    chain that was PoS from genesis (Ephemery, Hoodi), whose TD never clears the plausibility floor, got a peer
    estimate written over its head at every restart, and evicted eth/68 peers on every reconnect.
  - **The peer manager no longer stops on a chain whose TD is 0.** On a chain that was PoS from genesis with a terminal
    TD of 0 (Platåberget), an eth/68 peer with a higher TD made the peer-info actor divide by our TD of 0, and it
    stopped for good. Our TD is 0 there after the repair too.
  - **`-Dfukuii.seed-chain-weights` seeds a base, not a head.** A seed is accepted only for a canonical block whose
    parent has no plausible weight, such as a SNAP pivot whose headers below are not in yet. Only that block's weight
    is written at start-up; the pass then re-derives every block above it in the background, each its parent's weight
    plus its own difficulty, without setting the marker. A seed over a parent with a plausible weight is refused
    with a WARN: it would leave a jump, and the calibration reverted it 30 s later anyway. On a chain that was PoS
    from genesis every seed is refused, because the pass derives the weights. A seed is trusted, not proven, so the
    pass checks it from genesis once the headers are in. To get the value, ask a client that still reports total
    difficulty (core-geth; go-ethereum dropped it in 1.14.11); after the merge every Sepolia block's TD is
    17000018015853232. The recipe is in `ChainWeightSeed`.
  - **Known gap.** A side payload stored only by hash while the pass repairs, and later made canonical by a
    forkchoiceUpdated reorg, keeps the weight its parent had then. On a PoS chain this affects only the TD it
    advertises.
- **`--tui` after Ctrl-C, and without `--tui` (B-045).** After Ctrl-C, JLine's shutdown hook closed the terminal and
  the TUI logged `Error rendering TUI: Terminal has been closed` at ERROR on every frame until the node stopped it. Now
  the first frame or key read that finds the terminal closed restores the screen through the process output, logs one
  WARN, and ends the frame loop. A key read that fails for any other reason is logged at ERROR, with the terminal and
  console logging given back, where before it was swallowed on every frame. A node started without `--tui` no longer
  creates a TUI instance at shutdown.
- **`--tui` no longer says "no target yet" during SNAP sync (B-044).** While SNAP runs the sync controller reports no
  block target, and the dashboard read that as "Syncing (no target yet)" for the whole run; with a SNAP sample in hand
  it now reads "Syncing (SNAP)".
- **Quitting `--tui` restores the terminal.** After `Q`, the shell was left in the alternate screen with the cursor
  hidden, and the shutdown logs were drawn over it. The restore was left to a JVM shutdown hook, and shutdown hooks run
  concurrently, in no order: JLine's own hook closed the terminal first (it restores the terminal mode but not the
  screen), so the reset could not be written (`Error shutting down TUI (reset screen): Terminal has been closed`). `Q`
  now restores the terminal before it exits. On Ctrl-C or SIGTERM, JLine's hook can still close the terminal before any
  restore step or between two of them. From that step on nothing else goes through the terminal, and a screen not yet
  reset gets the reset sequence (leave the alternate screen, show the cursor, reset attributes) straight on the process
  output. The race is logged once at WARN; any other failure is still an ERROR.
- **EIP-1459 DNS trees are verified, as the spec requires.** The node used whatever TXT records a tree's name returned:
  it did not check the root's signature, that an entry matched the hash it was fetched under, or an ENR's own signature.
  It now checks what go-ethereum's `p2p/dnsdisc` checks (`tree.go`, `client.go`):
  - **Root.** `sig` in `enrtree-root:v1 e=… l=… seq=… sig=…` is a 65-byte secp256k1 signature over keccak256 of the record
    without it, and must verify against the key in the tree's `enrtree://<key>@<domain>` URL. A root that does not parse
    or verify rejects the whole tree: one WARN, no nodes from it, and nothing under it is fetched.
  - **Entries.** A branch, ENR or link entry must hash to the label it was fetched under (keccak256, first 16 bytes,
    base32). One that does not is dropped with its subtree and counted in the walk's WARN as failed verification.
  - **ENRs.** Each ENR's own EIP-778 `v4` signature is checked. An ENR with a bad signature, another identity scheme or
    none is dropped. An ENR in the `l=` subtree or a link in the `e=` subtree is dropped too.
  - **Links are followed.** Link entries in a tree's `l=` subtree lead to further trees, each verified against the key in
    its link. The walk goes at most 3 links from the tree asked for and covers at most 16 trees, each once, under the same
    deadline, concurrency and 500-record cap. The shipped trees link to nothing today.
  - **Keys.** An entry of `dns-discovery-domains` is an `enrtree://<key>@<domain>` URL, or one of the five shipped
    domains, whose keys are in code as go-ethereum's are (`params/bootnodes.go:72`; core-geth `params/bootnodes_classic.go:28`):
    the Ethereum Classic key for the `all.classic.*` and `all.mordor.*` trees, the Ethereum Foundation's for
    `all.sepolia.ethdisco.net`. **A bare domain with no key is no longer walked** (one WARN naming it and the form to use).
    Custom chain configs that list one must switch to the URL form.
  - **Log.** A clean walk logs `verified` with the root's `seq`; a WARN carries the count that failed verification.
  - **Measured** against the live trees, with no verification failures: `all.classic.etcdisco.net` 350 enodes (382 queries),
    `all.sepolia.ethdisco.net` 301 (330), `all.mordor.etcdisco.net` and `all.mordor.blockd.info` 14 each (18).
    The tests include a snapshot of the real Mordor tree: its root signature, its 17 entry hashes and its 14 ENR signatures.
- **EIP-1459 DNS discovery dropped one entry from every long record, and each drop cost 15 s.** JNDI returns a TXT
  record that is stored as several strings (EIP-1459 splits any entry over 255 bytes; a 13-child branch, the shape on
  ETC and Mordor, is 365) with the strings joined by a space, and the space fell inside a child hash. The walk asked for a
  name that does not exist, the resolver never answered, and the query waited out its 15 s timeout (5 s, then 10 s)
  before the child was dropped. Branch, ENR and link entries have no whitespace in their grammar, so it is now removed;
  the root, which has spaces between its fields, is left alone. go-ethereum's resolver concatenates the strings with
  nothing between them.
  - **Measured** against the live trees, repairing the space: ETC mainnet has 378 queries and 29 records carrying the
    space (7.7%), Sepolia 335 and 38, Mordor 16 and 1, and no repaired query took over a second. Those are the "about 8%
    of queries lost, 15 s each" of the 5 min 34 s serial walk seen on one runner (29 x 15 s is 7 min 15 s on today's ETC
    tree); the resolver was not lossy. `all.mordor.etcdisco.net` went from 13 enodes in 15.4 s with 1 of 17 queries lost
    to 14 enodes in 0.6 s with none lost; `all.mordor.blockd.info` from 15.5 s to 0.7 s.
- **EIP-1459 DNS discovery no longer holds up start-up (H9).** The DNS trees were walked on `main` while the config
  loaded, one query at a time, and the Engine API, JSON-RPC, metrics and the TUI did not start until the walk returned.
  On WSL2 `fukuii mordor --tui` drew its first frame at 2 s and then sat frozen (no keys, no refresh) for 32 s.
  Config load now keeps only the domain names. `PeerDiscoveryManager` walks the trees after `Start`, off `main` and off
  the actor, on the discovery runtime's blocking pool, with sibling branches queried in parallel, and adds each peer to
  discovery as its ENR arrives. The static and bootstrap nodes are used from the first request.
  - **Measured**, `fukuii mordor --tui`, one WSL2 host, throwaway datadir, seconds after the first log line:
    "Metrics started" 33.4 to 2.1, "Starting TUI updater" 34.6 to 2.9. The two Mordor trees now walk in parallel in the
    background, 15.5 s each.
  - **Bounded.** Each tree has a deadline (`network.discovery.dns-tree-deadline`, default 120 s) and at most
    `dns-concurrency` (default 8) queries in flight. A tree that fails, loses queries or times out logs one WARN with the
    resolved, lost and query counts and the elapsed time. It never delays start-up and never throws; the peers found
    before the deadline are kept. Both are optional keys under `network.discovery`; they are not listed in the shipped
    `network.conf`, so the defaults apply unless an operator sets them.
  - **Same code path on every chain**, ETC, Mordor and Sepolia. Nothing about which records are accepted changes: root,
    branch and ENR parsing and the fork-ID filter are as before. The filter now runs after genesis is loaded rather than
    at config load. With `use-bootstrap-nodes=false` (enterprise mode) no DNS is walked, as before. The walk runs once
    per `Start`; nothing re-walks a tree, as before.
- **Pruning no longer deletes a trie node it cannot prove dead (#1692). Operator note for ETC and Mordor.** A node's
  reference count is the number of positions that emitted it. SNAP healing and resume, the checkpoint importer and an old
  fast sync skip a node that is already there, so a subtree two contracts share was counted once. The first block to
  rewrite a slot of one of them sent the nodes on its path to zero, and pruning deleted them 64 blocks later while the
  other contract still read them (`MissingNodeException`; import fetched the node back). Block import counts every
  position, so only datadirs those writers filled were exposed.
  - **Basic pruning now deletes no trie node unless the datadir's counts are proven exact, on every chain.** One stamp
    proves it. This version writes it with a datadir's genesis, when the genesis counts every position (at most one
    account with storage, as the shipped genesis file is), and nothing writes it again. It is taken away for good, before
    the first write that could count a node short: any Hash-scheme SNAP start (ETC, Mordor), even one that hands off
    without writing; a checkpoint import, on any scheme; and the publish of a Path-scheme hand-off (ETH, Sepolia) that is
    not clean, that is a lazy hand-off with a hole in the path store. **A datadir synced by SNAP or a checkpoint keeps
    every trie node until spec 018's resync, and so does one created by an older version, ETH and Sepolia included (a
    Path datadir that SNAPped before 0.10.16 counted a shared storage trie once), and one that handed off lazily.** A
    fresh datadir that hands off cleanly on the Path scheme, or is synced from genesis by block import, prunes as
    before. A kept datadir still prunes its death rows, snapshot rows, reference-count rows and undo records, so only
    the dead state of each block stays. The size of it is `db.pruning.retained.nodes` and `db.pruning.retained.bytes`
    (counters of nodes and their RLP bytes; each stored entry adds its 32-byte key and a few bytes of wrapper).
  - **`pruning.mode = "inmemory"` is rejected at start**, with a message naming `basic` and `archive`, and so is any
    unknown mode. No shipped configuration sets it.
  - **One background audit pass per datadir** runs on the first start of this version (an operator with the audit
    enabled sees `[HEAL-AUDIT] One more full audit pass is owed`). It looks for nodes already deleted and fetches them
    back; it runs off the critical path, at a 25% duty cycle, and takes roughly one to three days on ETC mainnet.
  - Import's on-demand fetch of a missing state node no longer sets the node's count back to one.
- **SNAP finalisation labels the pivot total difficulty by what it is, and uses the boosted request budget while it
  waits for the headers (#1654). Both chains.**
  - **Label and value.** `SNAP finalize pivot TD ... source=REAL_DB_TD` now means the stored weight is the
    pivot's parent's weight plus the pivot's difficulty, with a plausible parent. Before, any stored weight above
    1,000 times the genesis TD was kept and labelled `REAL_DB_TD`, including the peer estimate written when the pivot
    was chosen. A pivot whose parent's weight is exact but whose own is not now gets the exact value
    (`DERIVED_FROM_PARENT`). An estimate over a parent with no weight is kept as before, now labelled
    `PIVOT_SELECTION_ESTIMATE`.
  - **Request budget.** While finalisation holds for the header download, every peer is free. The downloader now gets
    `chain-download-boosted-concurrent-requests` (16), which nothing read before, and a 200 ms dispatch interval instead
    of 2 s; a downloader the hold's stall watchdog restarts gets it too. Header ranges still go one at a time, so the
    extra slots only re-send a slow range to another peer sooner. At hand-off the budget drops to
    `chain-backfill-concurrent-requests`.
- **`eth_simulateV1` no longer builds blocks without limit (#1727). Both chains.** A block-number override far past the
  base block was narrowed to 32 bits before the 256-block check, so a gap of 2^32 + 1 counted as one block and the node
  then built 2^32 of them: the RPC thread never returned and block import stalled until a restart. The gap is now
  compared as a big integer, as go-ethereum does, and a request that reaches more than 256 blocks past the base
  returns -38026 `too many blocks` before any block is built. The call limits are go-ethereum's too: -38026 for more
  than 5,000 calls in a block (`too many calls in block: 5001 > 5000`) or 10,000 in a request. Quantities in
  `blockOverrides` and `stateOverrides` are bounded like go-ethereum's `hexutil` types and return -32602 beyond that:
  256 bits for `number`, `difficulty`, `baseFeePerGas`, `blobBaseFee`, `balance` and a storage key or value, 64 bits for
  `time`, `gasLimit`, `nonce` and a withdrawal's `index`, `validatorIndex` and `amount`. An `Error(string)` revert
  whose length word is wider than 32 bits no longer reads as a shorter string.
- **`eth_simulateV1` reports a failed call and a legacy transaction as go-ethereum does (#1727). Both chains.** A
  legacy transaction in a block returned with `returnFullTransactions` no longer carries `yParity`; only the typed
  transactions do. A call that fails with a VM error other than a revert returns `returnData` `0x`: a creation that
  returned code and then failed its deposit (a first byte of `0xef`, for one) used to return that code. The error text
  is go-ethereum's where fukuii printed a placeholder: an invalid opcode is named (`invalid opcode: INVALID`, not
  `invalid opcode: 0xfffffffe`), a jump to a non-`JUMPDEST` says `invalid jump destination`, a write in a static call
  `write protection`, and so on. Stack-underflow counts and precompile failure reasons
  followed (B-133, below).
- **VM and precompile errors read as go-ethereum v1.17.9's (#1727, B-133). Both chains.** `eth_call`, `eth_estimateGas`,
  `eth_createAccessList` and `eth_simulateV1` print go-ethereum's texts, on ETC too (where core-geth words a few BN254
  errors differently). Gas, state roots and receipts do not change. Tracers print the error's name, so two names
  change there: a failed code deposit reads `MaxCodeSizeExceeded` or `CodeStoreOutOfGas` (it read `OutOfGas`), and a
  call that cannot pay for a precompile input that always fails reads `OutOfGas` (it read `PreCompiledContractFail`).
  - **Stack:** `stack underflow (1 <=> 2)` and `stack limit reached 1024 (1023)` carry go-ethereum's counts.
  - **Contract creation:** `invalid code: must not begin with 0xef`, `max code size exceeded` and `contract creation
    code storage out of gas`, checked in go-ethereum's order (from Amsterdam the size before the deposit). On ETC
    before Homestead, where a creation that cannot pay its code deposit succeeds without code, `eth_call`,
    `eth_createAccessList` and the estimator's ceiling report -32000 `contract creation code storage out of gas`, as
    go-ethereum does; GraphQL reports the call as failed.
  - **Precompiles:** a failure states its reason (`invalid input length`, `invalid fp.Element encoding`, `point is not
    on curve`, `g1 point is not on correct subgroup`, `invalid final flag`, `mismatched versioned hash`, and so on),
    and `MODEXP` above the EIP-7823 limit (from Osaka; on ETC from Olympia) says `one or more of base/exponent/modulus
    length exceeded 1024 bytes`.
    Inputs that always fail are priced as go-ethereum prices them, so the error is the one it reports: `MODEXP` above
    the limit and `BLAKE2F` with a bad final flag are `out of gas` when the call cannot pay their price, and an empty
    BLS12-381 MSM is `invalid input length`. Such a call consumes all its gas either way.
  - **`eth_call`:** an error raised before execution reads `err: <reason> (supplied gas N)`.
- **`eth_simulateV1` reads `blockOverrides` and `stateOverrides` as go-ethereum v1.17.9 does (#1727, B-128). Both
  chains.** It now decodes them with the decoder `eth_call` and `eth_estimateGas` already used for their overrides, so
  the three RPCs share one set of rules, and every decode error is -32602.
  - **Malformed values are refused.** A quantity needs `0x` and has no leading zero (`""` is zero, as `hexutil` reads
    it). `prevRandao`, `beaconRoot` and every `state` / `stateDiff` slot key and value are exactly 32 bytes; a
    `feeRecipient`, a `movePrecompileToAddress`, a withdrawal's `address` and a state override's key are exactly 20.
    `"prevRandao":"0x00"`, a one-byte storage slot and a quantity without `0x` were accepted before; a request that sent
    such values must now send go-ethereum's. A `blockOverrides`, `stateOverrides` or account override that is not an
    object is refused (`json: cannot unmarshal number into Go value of type override.BlockOverrides`); before, the
    simulation ignored a `blockOverrides` or `stateOverrides` of another type and ran without it.
  - **Keys match case-insensitively**, as go-ethereum's `checkOverrideKeys` matches them: `Number`, `GASLIMIT`,
    `StateDiff`, and a block state call's `BlockOverrides`, `stateOverrides` and `Calls`. Two keys that name one field
    are -32602 (`keys "Number" and "number" in block override name the same field`), as an unknown key still is.
    `eth_call` and `eth_estimateGas` match the same way, and still refuse an unknown key, which go-ethereum ignores.
  - **`beaconRoot` is accepted.** From Cancun on it is the simulated block's `parentBeaconBlockRoot`: the response
    carries it, the EIP-4788 system call stores it and the block hash commits to it. It was refused as an unknown key. In
    `eth_call` and `eth_estimateGas` it, and `withdrawals`, stay -32000 `not supported for this RPC method`, now only
    once they have decoded; a malformed one is -32602.
  - **Withdrawals** decode as go-ethereum's `Withdrawal` does: no field is required (one left out is zero), field names
    match case-insensitively, other keys are ignored and the quantities are `hexutil.Uint64`. A `null` entry is still
    refused. A `null` account override is an override that changes nothing, as in go-ethereum; `eth_call` refused it.
- **State overrides that touch a precompile act as in go-ethereum v1.17.9, in `eth_call`, `eth_estimateGas`,
  `eth_createAccessList` and `eth_simulateV1` (#1727, B-129). Both chains.** The four RPCs share one implementation of
  state overrides, and it judged precompiles by a fixed list of addresses that no block's fork matched.
  - **An entry at a precompile's address deletes the precompile** (`eth_call`, `eth_estimateGas`, `eth_simulateV1`).
    Any entry does: a `balance`, `nonce`, `code`, `state` or `stateDiff` override, an empty one and a `null` one. The
    call then reaches whatever the account holds (the overridden `code`, or nothing), where it used to reach the
    precompile; `code` at a precompile's address never ran.
  - **The precompiles an override can name or move are the block's own** (the same three). `0x0a` (KZG point
    evaluation, from Cancun) was refused with `is not a precompile`. BLS12-381 (from Prague) and P256VERIFY (from Osaka;
    on ETC from Olympia) were accepted at blocks that do not have them, and now are refused. The set is the one the EVM
    runs the block with, after the block overrides (`number`, `time`) are applied.
  - **Two moves to one target: the one from the higher source address wins, and both sources are deleted.** Before, both
    moves were dropped and both sources kept answering. Entries are taken in address order, as geth takes them.
  - **The `is not a precompile` text** names the account in EIP-55 mixed case (`0x…0A`), as geth prints it.
  - **`eth_createAccessList` applies its state overrides with no precompiles, as geth does** (`Apply(db, nil)`,
    `api.go:1366`). Every `movePrecompileToAddress` there is `account … is not a precompile`, a precompile the block has
    included, and no entry deletes a precompile. It used to move and delete precompiles as `eth_call` does. The other
    overrides apply as before.
- **`eth_simulateV1` reports `maxUsedGas` as go-ethereum does: the peak gas before the refund, raised to the calldata
  floor from Prague (#1727, B-130). Both chains.** `maxUsedGas` was a copy of `gasUsed`, which is the gas after the
  refund, so a call that earned a refund (one that clears a storage slot, for example) reported the same figure twice.
  It is now the gas the call had used before the refund, which is above `gasUsed` by the refund when no floor applies.
  From Prague (EIP-7623; on ETC from Olympia, ECIP-1121) it is also never below the calldata floor, which is how
  go-ethereum's `settleGas` computes it. `gasUsed`, the receipts, the block's `gasUsed` and the state root of a
  simulated block do not change, and neither does block import: the new `TxResult.maxUsedGas` is read only by this
  RPC, and `TxResultBlockImportPinSpec` pins the gas, receipts and state roots of block execution on ETH and ETC.
- **`eth_simulateV1` refuses a simulated Amsterdam block whose request contract has no code, and runs the block's
  system calls on its precompiles, as go-ethereum v1.17.9 does (#1727, B-131). ETH only: no ETC chain schedules
  Amsterdam.** A state override that cleared the code of the EIP-7002 withdrawal queue, the EIP-7251 consolidation
  queue or either EIP-8282 builder queue was skipped: the block was built without that request call. It now ends the
  whole simulation with -32000 and go-ethereum's text, `failed to process withdrawal queue: empty system contract: no
  code at 0x00000961Ef480Eb55e80D19ad83579A64c007002`; the queues are checked in the order withdrawal, consolidation,
  builder deposit, builder exit (`withdrawal queue`, `consolidation queue`, `builder deposit queue`, `builder exit
  queue`), and the address is in EIP-55 form. The EIP-4788 and EIP-2935 calls and the request calls also run with the
  block's precompile moves and deletions (`movePrecompileToAddress`, an entry at a precompile's address), as its
  transactions do. Before, a contract those calls reached found every precompile where it had been, and a precompile
  moved onto a request contract's address was not the one called. Block import is unchanged: it still refuses a block
  with an empty request contract before any call (`SYSTEM_CONTRACT_EMPTY`), and `RequestSystemCallsBlockImportPinSpec`
  pins the requests, requests hash, receipts and state root of Prague, Osaka and Amsterdam blocks on ETH, and of an
  Olympia block on ETC, as recorded before the change.
- **`eth_simulateV1` pays a simulated block the miner reward block import pays it (#1727, B-132). Both chains.** On
  ETC a simulated block was paid the first era's 5 ETC at any height, not ECIP-1017's era reward (4 ETC from block
  5,000,001 on ETC and 2,000,001 on Mordor, and 20% less each era after). A simulated block now takes its difficulty as
  go-ethereum's `makeHeaders` gives it: the previous block's, or zero after the merge (geth's `IsPostMerge`, which no
  ETC chain ever reaches). A block with a difficulty is paid the miner reward by the code block import pays it with
  (`BlockRewards.payMinerAndOmmers`): the era reward on ETC; on ETH before the merge, the Frontier, Byzantium or
  Constantinople reward. On ETH, a simulated block after London and before the merge now keeps its parent's difficulty,
  takes a `difficulty` override, and is paid 2 ETH, as in go-ethereum, where it had zero difficulty and no reward.
  Blocks before London and after the merge are unchanged. core-geth has no `eth_simulateV1`, so on ETC the reference is
  block import: `EthSimulateEtcRewardSpec` checks a simulated block's state root against `BlockPreparator`'s for the
  same header and transactions, on Mordor and on ETH after London. Block import is unchanged: `BlockRewardImportPinSpec`
  pins the balances and the state root of blocks with two ommers in several ETC and Mordor eras and on ETH before and
  after the merge, as recorded before the change.
- **`scripts/ephemery/fetch-genesis.sh` no longer refuses an iteration with Amsterdam at genesis.** It called that
  unverified, which kept fukuii off the live network from `ephemery-165` on, though the genesis loader handles it. Checked
  against the published genesis hash and a live sync to the head.
- **The copy of the Path trie into the hash-keyed store after SNAP no longer runs out of heap (#1724). Path-scheme ETH
  chains; it also closes the same growth on ETC.** On Sepolia (T063, #1718) a 4 GiB heap was exhausted 17 minutes after
  a clean hand-off: live heap rose from 146 MiB to 4,020 MiB in about 15 minutes, with one reorg-undo map entry (#1471)
  per published node. A second out-of-memory would have followed about 13 minutes later: the copy wrote a snapshot row
  per node, and the prune at the 64th save after hand-off built every one of those keys in memory. The copy now uses a
  bulk-load store that keeps no undo entries and writes no snapshot rows, and a prune of more than 10,000 rows runs in
  bounded writes that an interruption resumes. The Hash-scheme SNAP download and the checkpoint import pushed whole
  syncs through one instance of the same store, so the growth was there too. With the fix the live set was 49 MiB after
  a full GC and the heap stayed under 600 MiB after collections for the whole run, about 10.5 h (#1718). A datadir that
  died mid-copy restarts safely on this build: `SnapSyncDone` is written only after the copy, so the restart heals on
  the same pivot and copies again from the start. Nodes the crashed copy had written stay unprunable, which wastes space
  but is not a correctness issue.
- **A restart no longer overwrites an exact stored head weight with a peer estimate (#1654, #1723). ETC/Mordor; ETH
  calibration writes stop too.** Since 0.7.0, the calibration 30 s after regular sync starts, and the TD-PROXY-GAP
  handshake trigger, replaced the head's stored total difficulty with `peerTD x ourBest / peerMax` even when the stored
  value was exact. Fork choice compares stored weights, so each rewrite left a jump: on ETC, right after a restart, a
  node could reject a heavier chain or stick on a lighter branch, and STATUS and `admin_nodeInfo` carried the wrong
  value. The head is now classified first. An exact head (its parent's weight is plausible and head = parent +
  difficulty) is left alone; a head that does not follow from a plausible parent becomes parent + difficulty; otherwise
  the old estimates run, now logged as `PEER_INTERPOLATED_ESTIMATE` or `PEER_STATUS_ESTIMATE`. A peer is no longer
  evicted over a total-difficulty gap while the head is exact. The old anchor floor (1e13 per block) was never met on
  Mordor, at about 9e6 per block, so its local-chain anchor never applied; it is replaced by the plausibility floor
  used for the parent's weight (genesis + 131072 per block). After the merge a normally synced head is exact, so on
  Sepolia and mainnet the writes stop too; chains whose total difficulty never clears that floor (Ephemery,
  Platåberget, Hoodi) are not classified exact and keep the old estimate writes. Jumps that earlier releases already
  wrote are not repaired; that is planned for 0.12.0. This closes the 0.10.0 known issue "Total difficulty rewritten
  on restart".
- **A stored trie node whose bytes do not decode is treated as missing, is fetched again, and blames no peer (#1709).
  Both chains.** Import took the decode failure for a bad block from the peer. On Mordor, with the top miner's account
  leaf corrupted, it blacklisted between 183 and 2,200 honest peers depending on the kind of corruption, evicted up to
  401 blocks and stayed stuck, and a leaf corrupted to the empty node made `eth_getBalance` return 0x0 for a funded
  account. The node is now deleted, after a keccak re-check so a good node is never deleted, and fetched, with one
  `[STATE-CORRUPT]` ERROR and no strike, eviction or fork-detect. Re-run on Mordor, each case was caught in 14-53 s and
  repaired by one on-demand fetch or, after three exhausted fetches (about 10 min), by a re-SNAP of about 6.5 min, and
  the balance and `stateRoot` then equalled the public RPC's. Behaviour changes: an RPC read of a corrupt node answers
  "node not found" (before, a silent 0x0 or an internal error); `engine_newPayload` over a corrupt parent-state node
  answers ACCEPTED, not INVALID; a corrupt node that fetching cannot repair escalates to a re-SNAP after about 10
  minutes, which is cheap on Mordor and costly on Sepolia or mainnet. A corrupt node that import never touches can still
  stall the heal phase of a re-SNAP; that predates this change and is planned for 0.12.0. Only bytes that fail to
  decode, or a bare value that fails its hash, are caught when read: a node that parses but holds the wrong content is
  read as it is, so a block over it can still be answered INVALID. The background audit, which checks every node's
  hash, is what finds those.
- **A missing node or contract under `engine_newPayload` or import is repaired without stopping regular sync, and it
  takes longer to trigger a re-SNAP (#1694, #1697). Both chains.** #1694 reported that nothing repairs a hole met under
  `engine_newPayload`. Measured on Ephemery, import does: `newPayload` stores the block by hash and answers ACCEPTED,
  and import then fetches the node (storage holes at the head, 12.8 s and 24.5 s). What was wrong: on a SNAP-synced node
  the first missing contract went straight to a bulk recovery scan that reads the whole state with regular sync stopped
  (98 ms there, estimated at hours on Sepolia). Each miss is now fetched with `GetByteCodes` first (23.9 s, against
  about 60 s with a scan), and the scan is asked for only after 8 distinct misses in a process, once. A storage hole met
  while writing has no position; import used to ask for the storage root, and the peer's honest answer got it
  blacklisted. It now locates the position by walking what is present (up to 4,096 reads) and asks no peer where it
  finds none. Only exhausted fetches count towards a re-SNAP: before, each 30 s retry of the blocked import counted too,
  so a hole no peer served for about 150 s cost a re-SNAP after 2.5 to 3 minutes. It now takes three exhausted fetches
  with no block imported between them (at least about 17 minutes), or about 10 minutes for a storage hole that cannot be
  located. This applies to ETC as well. A hole in a large storage trie, such as a token's or an exchange's, is mostly
  not located within 4,096 reads and so goes to the re-SNAP.
- **SNAP storage sync recovers from a genuine stall that follows an early force-complete (#1708). Every SNAP sync, since
  0.7.0.** A storage force-complete during the account phase latched its guard for good, so a later genuine stall could
  never force-complete and SNAP hung instead of recovering. The guard now re-arms when the account phase ends; what the
  earlier force-complete recorded stays in the excluded set.
- **Storage recovery can no longer be marked done while an account still lacks proven storage (#1712). Every SNAP
  sync; introduced after 0.10.0 by spec 022 slice 3 (#1685).** The excluded set was read in two scans, and the healing
  coordinator promoting an entry from dormant to active between them hid it, so `storageRecoveryDone` could be set with
  an entry left and the next start skipped the recovery scan for that account. The window was about 60 microseconds and
  needed a hand-off while healing was promoting, for example after a re-peg. Both scans and every write to the set now
  hold one lock. An entry inserted between finalisation's read and its flags commit is still not seen; that is planned
  for 0.12.0.
- **The SNAP controller no longer hangs after going dormant, and no longer crashes on a second capability check (#1515,
  #1516, #1662). Every SNAP sync.** Three paths (state-validation retries exhausted, pivot repeatedly unservable,
  account-stall limit) entered dormant mode but discarded the dormant behaviour they got back, so the controller stayed
  in `syncing`, dropped the wake-up and SNAP hung for good. A capability check while the account coordinator was already
  running spawned a second one under the same name, which threw `InvalidActorNameException` and crashed the controller.
- **A restart in the middle of SNAP resumes SNAP when `do-snap-sync = false`, and storage recovery uses the node's
  storage scheme (#1434, #1595, #1666).** With `do-snap-sync = false`, a node holding an unfinished SNAP sync (accounts
  complete, or the best block still the SNAP pivot) went to regular sync on a half-built trie after a restart. It now
  resumes SNAP and logs a WARN; a finished, checkpoint-imported or regular-synced node never re-enters SNAP. ETC and
  Mordor ship with `do-snap-sync = true`, so their default path is unchanged. The pivot's header, chain weight and best
  block are also written in one batch, so a crash cannot leave a best block without its header. Storage recovery had
  spawned its coordinator with the Hash scheme and no progress store; on Path-scheme ETH nodes recovered storage was
  written hash-keyed, where the Path reader may not find it. It now uses the node's scheme.
- **Three storage-integrity fixes (#1607, #1549, #1581, #1667). No state root or trie content changes.**
  `ReadOnlyNodeStorage`, the scratch buffer behind `eth_call`, `eth_estimateGas`, `eth_simulateV1`, replay, snap serving
  and the checkpoint exporter, applied removals to content-addressed nodes, so an earlier root in the same buffer could
  lose a node it still referenced; it now ignores removals (block import does not use it). `flushTrieNodeWrites`
  cleared its buffer before the write succeeded; it now commits and then clears, and a failed write keeps the buffer
  and throws. With `pruning.mode = inmemory`, SNAP finalization and checkpoint import could record `snapSyncDone` while
  the ingested state lived only in the node cache; both now force the state to disk before the flags are written.
  Archive and basic pruning, the ETC default, were not affected.
- **A peer disconnect is reported at once, not 15 s late (#1527, #1669). Both chains.** `PeerActor` ignored
  `RlpxTerminated` once disconnected and waited out the 15 s `disconnectPoisonPillTimeout` even when its RLPx
  connection was already dead, which delayed `PeerTerminated` and `PeerDisconnected`. It now stops when its own
  connection ends. This covers a remote that closes TCP; against a silent remote the timer still governs. Maintained
  peers redial about 15 s sooner after a local disconnect.
- **SNAP downloads and other peer-driven paths no longer slow down as decoded lists grow (#1672, #1673, #1675, #1678).**
  RLP lists decoded into an immutable `Queue`, where reading item i costs O(i), so every indexed walk over a decoded
  list was quadratic, and peers choose several of those lengths. In a Mordor SNAP sync against one local core-geth,
  0.10.3 fetched 903k accounts (34% of the keyspace) in 23 minutes at about 640/s and falling, with fukuii at 350% CPU
  in `Queue.apply`; with the fix it fetched all 2.72M in 8 minutes at about 5,400/s and about 80% CPU, and the whole
  SNAP sync took 25.6 minutes. Serving `GetTrieNodes` was quadratic in the peer's path list too, a way to amplify our
  CPU use. RLP lists now decode as `Vector`s, with the same accepted inputs, values and re-encoded bytes and an
  unchanged `fukuii-rlp` public API, and the transaction pool, receipt accumulation, the ledger's persist step, receipt
  presence checks and healing's attempt counting were made linear. Measured before the change: the `PooledTransactions`
  size check took 155 ms for 4,096 transactions and 2.7 s for 16,384, on the pool actor; the ledger's change set took
  128 ms for 5,000 dirty entries and 2 s for 20,000, per persist. Two limits are new, both go-ethereum's: at most 256
  hashes per `GetPooledTransactions`, and at most 4,096 tracked announced hashes per peer.
- **The transaction sender cache is keyed by chain id as well as hash (#1629, #1668).** A legacy EIP-155 transaction
  whose `v` names another chain recovers a garbage sender, or none, under a mismatched config, and that result was then
  served to callers on the right config. On a single-chain node the new key is a relabelling, so nothing changes there.
- **The TUI's first frame is no longer overprinted by a JDK warning (B-125).** On JDK 24 and newer, the first
  `sun.misc.Unsafe` call made by a Scala 3 lazy val printed a four-line warning on stderr across the TUI. The
  launchers now pass `--sun-misc-unsafe-memory-access=allow`: `bin/fukuii` and `ops/start.sh`/`ops/entrypoint.sh`
  only after checking the `java` they run accepts it (JDK 22 and older refuse it), the Docker images through
  `JDK_JAVA_OPTIONS` (JDK 25), the Chocolatey wrapper when it has picked a Java 25, and forked test JVMs when sbt
  runs on JDK 24+. If you start fukuii with your own `java` command on JDK 24+, add the flag to silence the warning.
- **KZG 0x0a follows the Cancun timestamp, and a halt restores the TUI (B-155).** The point-evaluation precompile is
  enabled from the fork config, not from whether the header carries blob fields, so an `eth_call` with a time override
  into Cancun has 0x0a as go-ethereum does (B-159), and one back before Cancun does not. A halt for a missing precompile backend under `--tui` now restores
  the terminal before it prints its message.
- **`fukuii cli` commands no longer write to a node's log file (B-241).** Every `fukuii cli` subcommand now logs to the
  console only, as `cli ephemery-fetch` already did (spec 028): before, the others appended to the default network's
  log (for example `~/.fukuii/etc/logs/fukuii.log`), and `cli ephemery-fetch` wrote its "Loading network
  configuration" line there. The launcher still creates that log file, empty, if it is missing.
- **Node start no longer prints logback's configuration status (B-264).** Any warning while logback reads
  `logback.xml` makes it print its whole status, and the shipped file raised several, so every start (and every
  `fukuii` command) began with about 150 status lines. The console's `<if>` was nested in its `<appender>` and used
  the deprecated `condition` attribute; it is now a top-level `<if>` with a `<condition>` element. The log file's
  rolling window asked for 50 archives, more than logback allows, so logback cut it to 21: it now asks for 21. With
  `logging.json-output = true`, an `<includeMdcKeyNames>` block that the JSON encoder does not accept raised an error
  and was ignored; it is removed, so the JSON lines still carry every MDC key. Measured with
  `bin/fukuii cli --help`: 150 status lines before and none after (151 and none with JSON output). Logging is otherwise
  unchanged: plain text by default, JSON with `logging.json-output = true`, the same log file and rotation.
- **The shipped compose files and systemd units give the node time to close its database (B-444).** A stop runs bounded
  steps that can take up to about 119 s, then closes RocksDB, which has no bound. Docker's default of 10 s, and
  systemd's 90 s, could SIGKILL the node in the middle of that close. Every fukuii service in `docker/*/` and `ops/`
  compose files now has `stop_grace_period: 180s`, the systemd units in the runbooks set `TimeoutStopSec=180`, and the
  runbooks' `docker stop` commands pass `-t 180`. If you run fukuii under your own compose file or unit, set the same.
- **EIP-1898 `requireCanonical` is honoured (B-484).** `{"blockHash": ..., "requireCanonical": true}` was parsed and
  then dropped, so a state read named a stored side block and answered from its state (since B-210). It now answers
  `-32000 hash is not currently canonical` for a block that is not the canonical one of its height, as geth and
  core-geth do (`HeaderByNumberOrHash`, `StateAndHeaderByNumberOrHash`). A `requireCanonical` that is not a boolean is
  `-32602`.
- **A hash that names no block answers geth's error (B-485).** A state read by block hash of an unknown block answered
  `-32602 Block not found for hash`; it now answers `-32000 header for hash not found`, as geth does and as the
  by-number read has answered `-32000 header not found` since B-210.
- **"safe" and "finalized" state reads work on a PoS chain (B-489).** Only `eth_getBlockByNumber` and `eth_getProof`
  were given the consensus client's fork choice, so `eth_getBalance`, `eth_getCode`, `eth_getStorageAt`,
  `eth_getTransactionCount`, `eth_call`, `eth_estimateGas`, `eth_simulateV1`, `trace_*` and `debug_trace*` answered
  `-32602 safe block not available` at those tags even with the fork choice set. Every service that names a block now
  gets the fork choice.
- **SNAP resume no longer holds the bytecode coordinator while it checks the carried code hashes (B-543).** A resumed
  run replays the carried code-hash file with `skipPresent`, and `ByteCodeCoordinator` looked every hash up in the
  bytecode store one `get` at a time on its own thread (about 300 per second), so its queue, progress answers and
  completion check waited behind the replay. The lookups now run on the blocking dispatcher in batched `multiGet`
  calls of 1,024 hashes, and the answer comes back as a message. Batches are still applied in arrival order, the phase
  does not end while one is waiting, and a force-complete looks up what is unanswered before it abandons anything. No
  hash is skipped that was not skipped before, and a failed lookup fetches the batch again.
- **The SNAP heap watchdog's max-pause escape can fire when work was lost in transit (B-546).** The intake gate
  wrote off in-transit work that no consumer had acknowledged for two minutes only when no heap pressure was
  reported, so under pressure a reservation lost to a stopped coordinator kept the queues reading non-empty and the
  watchdog never saw them idle. The write-off now runs first, under pressure too.
- **A SNAP accounts-complete recovery checks the saved pivot's staleness once a snap peer has a height (B-547).**
  Right after a restart `networkBest` is 0, so the recovery skipped its drift check and resumed bytecodes and storage
  on a pivot that could be far past `max-pivot-staleness-blocks`. It now re-checks every 30 s until a snap peer is
  polled, and a pivot past the bound restarts SNAP sync, whose recovery then takes its stale-pivot branch (heal at a
  newer pivot when every download phase is complete, otherwise a fresh start). A pivot within the bound is kept.
- **ETC Olympia has no KZG point-evaluation precompile (B-548, #1444).** ECIP-1121 defers EIP-4844, so 0x0a is no
  longer in the Olympia precompile set or its EIP-2929 pre-warmed list, matching Besu's ETC Olympia registry and
  core-geth. An Olympia node no longer requires the c-kzg native library. Olympia is not scheduled on ETC, Mordor or
  Gorgoroth (`olympia-block-number = 10^18`), so no shipped chain changes. Cross-client vectors pin 0x0a's
  cold access and empty-account CALL on Olympia, and EIP-7623's floor applied after the refund.
- **Tier 1 no longer fails on a slow runner's wall clock, and gets back its TUI minutes (B-555).** The TUI render
  benchmark's medians (`TuiRenderBenchmarkSpec`, under 3 ms) ran in `testEssential` because its alias did not exclude
  `BenchmarkTest`, and slow CI runners failed them (3.09, 6.16 and 3.92 ms) with no change to the code. `testEssential`
  now excludes the tag, as ADR TEST-002 has it; `testComprehensive`, `sbt pp` and `testOnly *TuiRender*` still run the
  timed cases, and an untimed case (every timed frame renders all 48 rows; the idle frame does not move) stays in
  Tier 1. The test terminal behind `TuiGraphicsSpec` decoded its whole output on every write to look for the
  terminal questions; since the pixel art grew to 3.2 MB (#2143) that made the suite take 105 s locally and 328 s on
  a CI runner, and Tier 1 reached 22.7 of its 25 minutes. It now searches only the bytes it has not looked at.
- **Other clients could not snap-sync storage from fukuii (B-566).** A `StorageRanges` reply that covered several
  contracts carried a Merkle proof for the first contract, then went on with more. A client checks the proof against
  the last slot-set (go-ethereum `sync.go`, and fukuii's own client), so go-ethereum and nethermind rejected the reply
  ("invalid proof, want hash …, got …") and dropped fukuii; in hive's snapsync suite they stayed at head 0. fukuii now
  follows go-ethereum's server: a proof only for a partial range (non-zero origin, or capped by the byte budget, the
  deadline or the limit), from the origin to the last slot returned, and the proved contract ends the reply. An
  account whose storage cannot be read ends the reply too, instead of reading as "no storage".
- **The scalafmt autofix job no longer pushes code that does not compile (B-576).** On PR #2160 it pushed a commit in
  which scalafmt 3.8.3 had joined a lambda's one-line `try ... catch case ...` body with the next argument, which does
  not parse; a local `sbt scalafmtAll` writes the same bytes, so it is a scalafmt bug, not a CI difference. The job
  now formats in two passes, then re-checks every module and runs `compile-all` on the result, and pushes nothing if
  either fails. The changed files are touched before each re-run, since sbt-scalafmt's cache skips a file it has just
  written and would pass the broken one.

### Known issues
- **`eth_simulateV1`: expect some differences from go-ethereum (#1727, planned for 0.12.0). Both chains.** The
  unbounded block-gap loop that stalled the node, the malformed override values it accepted, the precompile override
  cases it got wrong, its `maxUsedGas` and its VM and precompile error texts are fixed (see Fixed). A comparison
  of 815 cases with geth v1.17.9 on Ephemery found this difference:
  - a simulated block before Amsterdam (Prague, Osaka) runs none of the request system calls, which go-ethereum runs
    for every Prague block: its `requestsHash` stays the empty-requests hash, the queues are not dequeued in its
    state, and an overridden-away request contract is not an error there.

  The difference listed does not touch block import or mining.
- **Path-scheme ETH chains copy the whole state into a second store after a SNAP sync, and the node does not follow
  the chain until the copy ends (removal planned in spec 018).** This applies only when SNAP sync is switched on
  (`fukuii.sync.do-snap-sync = true`); the shipped Sepolia, mainnet, Ephemery and Platåberget configs sync by
  importing blocks and never reach it. After SNAP completes on a chain that uses the Path storage scheme, fukuii copies
  the whole state into a second, hash-keyed store before it can execute blocks. It logs `[PATH-PUBLISH] account=...
  storage=...` while it runs and `[PATH-PUBLISH] done` at the end; until then the node executes no block, the consensus
  client sees it as syncing, and a validator should not rely on it. Measured on Sepolia (T063, #1718), on an NVMe host:
  the account trie (215M nodes) took 79 min; the storage tries ran at a rate that fell from about 36k to 9k nodes/s as
  the store grew, and the run was stopped at roughly 40-50% of the copy after 9.3 h (the total is an estimate). A full
  copy is expected to take days on Sepolia; mainnet, about 3-4 times larger, has not been run and should be expected to
  take weeks. After the copy the node still executes every block since the SNAP pivot. **Do not restart the node
  during the copy**: a restart begins the copy again from the start (the SNAP download is kept; a restart long after
  the hand-off may first heal the state forward to a newer pivot), and every node copied before the restart keeps one
  extra reference that is never pruned. That costs disk space only; state reads, block execution and proofs are
  unaffected, and only a fresh sync into an empty datadir removes it. The Sepolia hand-off also left 30 accounts
  excluded, for on-demand fetches and the background audit to repair: a block that touches one waits on a fetch, and
  one that cannot be fetched ends in a re-SNAP, which on a Path chain means the copy again. ETC and Mordor use the Hash
  scheme and need no copy. 0.11.0 ships no workaround.
- **Plan disk for Sepolia, and for a full-history node generally: backfill has no limit and nothing stops at a full disk
  (#1483).** A SNAP sync of Sepolia needs, by estimate, about 310-340 GiB once the post-SNAP copy above has finished
  (extrapolated from T063, whose datadir was 255 GiB with roughly half of the copy done). It then backfills the whole
  block history into the same datadir, roughly another 500-900 GB (estimated from a sample of the chain at block 12.04M,
  with receipts the least certain part). Mainnet needs far more. There is no history expiry yet, and a separate path for
  history is not available. Check free space before you start a sync, and watch it during backfill. To skip backfill, set
  `fukuii.sync.snap-sync.chain-download-enabled = false`: the node then follows the head and holds no block history from
  before the point it synced to.
- **Running an older build on a datadir this one has synced.** An older binary neither reads nor clears the healing
  invariant marker, so what it writes is not covered by it, and a later upgrade cannot tell. After going back up, start
  once with `-Dfukuii.snap.clearDoneOnStart=true`, which removes the marker and runs healing again. An older build
  also finds the healing-frontier column family emptied by this release's one-time cleanup, so an older build
  restarted in the middle of healing pays a full verification walk.

## [0.10.0] - 2026-10-20

### Changed
- **JDK 25 is the baseline, and the JVM must run with the C2 `ReduceAllocationMerges` workaround (#1642, #1643).
  Breaking for hand-written launchers.** HotSpot C2 on JDK 23 and later miscompiles `ReduceAllocationMerges`
  (JDK-8385993, fixed in JDK 28; JDK-8393049 reports silently wrong field values), a consensus-divergence risk for a
  node. Every JVM fukuii runs in now carries `-XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges`: sbt
  (`.jvmopts`), forked test JVMs, `bin/fukuii` (`application.ini`), and every Docker image (`JDK_JAVA_OPTIONS`). The
  node, the multi-instance runtime and the checkpoint exporter **refuse to start (exit status 78)** on JDK 23+
  without the flag, unless you set `-Dfukuii.allow-c2-reduce-allocation-merges=true` or
  `FUKUII_ALLOW_C2_REDUCE_ALLOCATION_MERGES=true` (the node then starts and logs the same message as an ERROR). A
  hand-written `java -jar` line or systemd unit must add the two flags. Existing containers are protected only after
  you pull the rebuilt images. The Debian package now depends on JDK 25. See docs/runbooks/known-issues.md Issue 16
  and ADR INF-007 (supersedes INF-001's JDK 21 minimum).
- **Blob parameters are per chain (EIP-7840 `blobSchedule`, EIP-7892 BPO forks, #1637).** The blob target, max and
  base-fee update fraction of each fork now come from the chain config's `blob-schedule` instead of constants fixed to
  the mainnet/Sepolia schedule. Every consumer reads it: excess blob gas and blob base fee, the per-block blob limit in
  header validation and block building, `BLOBBASEFEE`, `eth_blobBaseFee`, `eth_feeHistory`'s blob fields,
  `eth_config.blobSchedule`, receipts' `blobGasPrice`, GraphQL, and the `maxFeePerBlobGas` the node fills in for a transaction it signs. mainnet, Sepolia, Platåberget and hive keep exactly today's values
  (go-ethereum's default Cancun 3/6/3338477, Prague 6/9/5007716, BPO1 10/15/8346193, BPO2 14/21/11684671); ETC chains
  have no blob forks and are unchanged. Ephemery now follows its own schedule (BPO1 8/12/6676955, BPO2 10/15/8346193):
  before, its blocks at or above the blob target failed import with `INCORRECT_EXCESS_BLOB_GAS` and blocks with more
  blobs than it allows were accepted. `scripts/ephemery/fetch-genesis.sh` maps genesis.json `config.blobSchedule`
  instead of warning, and hive's adapter maps `HIVE_{CANCUN,PRAGUE,BPO1,BPO2}_BLOB_*`.

  **Breaking for custom ETH-family chain configs:** a chain config that declares `cancun-`, `prague-`, `bpo1-` or
  `bpo2-timestamp` must declare a `blob-schedule` entry for each, or the node refuses to load it (as it does a schedule
  with max < target, a zero target or update fraction, out-of-order blob-fork timestamps, `bpo3-timestamp` or later,
  or an `osaka`/`amsterdam` entry that differs from the one it inherits). An Ephemery chain config generated before
  this change has no `blob-schedule`: re-run `fetch-genesis.sh`. See docs/runbooks/custom-networks.md.
- **Debian package: the launcher now reads `/etc/fukuii/application.ini`.** Deb installs never applied it before, so
  the JVM ran with its own defaults (a heap of about a quarter of RAM, no OOM exit). After upgrading, a deb install
  runs with the shipped defaults: `-Xmx3g -Xms1g`, `MaxDirectMemorySize=512M`, G1, exit and heap dump
  (`/var/lib/fukuii/heapdump.hprof`) on OutOfMemoryError. **Large mainnet nodes should raise `-J-Xmx` in
  `/etc/fukuii/application.ini`** (a conffile; edits survive upgrades), and make `/var/lib/fukuii` writable by the user
  running the node.
- **Transaction submission over RPC follows go-ethereum's rules (#1629 S0b).** `eth_sendRawTransaction`,
  `eth_sendTransaction`, `personal_sendTransaction` and GraphQL `sendRawTransaction`:
  - refuse legacy transactions that are not replay-protected (no EIP-155 chain id) with "only replay-protected
    (EIP-155) transactions allowed over RPC", on every chain, ETC included (core-geth does the same). Opt back in with
    `fukuii.network.rpc.allow-unprotected-txs = true` (go-ethereum `--rpc.allow-unprotected-txs`);
  - refuse a transaction whose fee (gas * fee cap) exceeds `fukuii.network.rpc.tx-fee-cap` (default 1 ether, 0 = no
    cap; go-ethereum `--rpc.txfeecap`) with "tx fee (X ether) exceeds the configured cap (Y ether)".
    `eth_signTransaction` and `personal_signTransaction` check the cap too; `eth_fillTransaction` does not;
  - on ETH-family chains, apply the pool's rules against what it holds: "already known" for a transaction already
    pooled, "replacement transaction underpriced" unless a replacement raises both fee caps by `txPool.price-bump`
    (default 10%; `txPool.blob-price-bump`, default 100%, for blob transactions, as go-ethereum's blobpool), "insufficient funds" when the sender's pending transactions together overdraw its balance, and
    EIP-7702's one-in-flight-transaction limit for delegated senders. Peers' transactions meet the overdraft and
    delegation rules too. ETC's pool is unchanged;
  - on ETH-family chains, keep a sender's transactions to one of go-ethereum's subpools, blob or every other type:
    a blob transaction from a sender with a pooled non-blob transaction, or a non-blob one from a sender with a pooled
    blob transaction, is refused with "address already reserved" (-32000; go-ethereum `txpool.ErrAlreadyReserved`),
    a same-nonce one included, until the sender's transactions of the other kind leave the pool. Peers' transactions
    meet the rule too. Replacement within the same kind still follows the price-bump rules. ETC is unchanged;
  - check blob sidecars as go-ethereum's pool does: from Osaka a version-1 (cell proof) sidecar is required (a
    version-0 one sent to `eth_sendRawTransaction` is converted, as go-ethereum does), before Osaka a version-0 one; versioned hashes must match the commitments, at most 6 blobs, and the KZG proofs must
    verify.
- **`eth_getTransactionCount(addr, "pending")` answers the pool's next nonce, as go-ethereum and core-geth do**
  (`GetPoolNonce`): the account's nonce at the head advanced over its pooled transactions with consecutive nonces; a
  nonce-gapped (queued) transaction does not count. Before, it did not read the pool.
  GraphQL `pending { account { transactionCount } }` answers the same, and `eth_sendTransaction` /
  `personal_sendTransaction` fill the same nonce (they took one past the sender's highest pooled nonce, a gapped one
  included). All chains, ETC included.
- **Announced transactions are fetched from one peer at a time.** The pool requested an announced transaction from
  every peer that announced it, and when the peer it got it from was dropped for serving a bad copy, it asked nobody
  else. As in go-ethereum's tx fetcher, a hash is now requested from one announcer; the others are kept as
  alternates and asked in turn when the request goes unanswered for `txPool.announcement-fetch-timeout` (default
  5 s, go-ethereum's `txFetchTimeout`), when the requesting peer disconnects, or at once when it is dropped for a
  delivery that contradicts its announcement. Each delivery is checked against its sender's own announcement. Fixes
  hive devp2p `TestBlobTxWithoutSidecar` / `TestBlobTxWithMismatchedSidecar`, which go-ethereum #35869 rewrote to
  have three peers announce the same blob transaction.
- **Behaviour changes to check before upgrading (#1640, #1639).** A fresh ETC, Mordor or Gorgoroth node now answers
  `eth_gasPrice` / `eth_maxPriorityFeePerGas` with 1 gwei (was 1 wei). `eth_pendingTransactions` now returns full
  objects only for executable (not nonce-gapped) pool transactions sent from keystore accounts, as geth does.
- **Internal.** The SNAP controller is split into modules (spec 016, #1401, no behaviour change intended); sbt is
  1.13.0 (#1631); Scala 3 import syntax is enforced by a scalafix rule and a CI grep (#1632).

### Added
- **Portable chain files: export and import in go-ethereum's format (#1651).** `fukuii <network> export <file>
  [first [last]]` and `fukuii <network> import <file>` run offline against a stopped node's datadir, and
  `admin_exportChain` / `admin_importChain` use the same code. The file is geth's format (consensus-encoded blocks
  back to back, gzipped when the name ends in `.gz`), so files move between fukuii and geth in either direction.
  Import executes and validates every block and adopts each one as it is imported; a block that fails stops the
  import with the chain left at the last good block. Before, `admin_exportChain` wrote a 4-byte length before every
  block, which no other client reads; the importer still accepts those files with a warning. Checked on Ephemery:
  a 12,520-block file written by Erigon imports, and re-exports byte-identical, with hashes, state roots and receipt
  roots matching the live chain. See docs/runbooks/backup-restore.md, "Portable Chain Snapshots".
- **`eth_getHeaderByNumber` and `eth_getHeaderByHash` (#1616).** New RPCs returning the `eth_getBlockByNumber` header
  object without size, transactions, uncles, withdrawals and totalDifficulty; by-number resolves the same tags,
  not found returns `null`.
- **Typed transactions on every RPC interface (#1629, slices S0-S5).** Legacy, EIP-2930, EIP-1559, EIP-4844 and
  EIP-7702 transactions are handled with geth's rules, error strings and defaults on JSON-RPC and GraphQL:
  - S1 (#1633): one shared `TxArgs` model with strict, geth-style JSON decoding (`-32602` with geth's hexutil text).
    Type inference follows geth's `ToTransaction`; one deliberate deviation: `gasPrice` together with an access list
    or blob fields and no explicit `type` is rejected instead of silently building a legacy transaction.
  - S0 (#1634): admission rules are #1641's (see the transaction submission entry above). Delta: pending typed
    transactions report the fee cap as `gasPrice`; on ETC and Mordor, peer transactions of a type not active at the
    head (0x2/0x4 before Olympia) are no longer pooled or gossiped.
  - S2 (#1635): `eth_sendTransaction` and `personal_sendTransaction` build all five types; new
    `eth_signTransaction`, `personal_signTransaction` (`{raw, tx}`) and `eth_fillTransaction`. Defaults follow geth's
    `setDefaults`; gas is estimated rather than fixed at 90000; blob sidecars are built and checked with KZG.
  - S3 (#1636): `eth_call`, `eth_estimateGas`, `eth_createAccessList`, `debug_traceCall(Many)`,
    `trace_call(Many)` and GraphQL call/estimateGas share one message builder and accept state and block overrides.
    `eth_createAccessList` now iterates the access-list tracer to a fixed point. RPC gas cap
    `fukuii.network.rpc.gas-cap` (default 50M, as geth).
  - S4 (#1638): `eth_simulateV1` calls use the strict decoder and geth's type selection and validation error codes.
  - S5 (#1639): the GraphQL `Transaction` matches geth's schema (`yParity`, effective-price fields, blob fields);
    `eth_pendingTransactions` returns executable pool transactions from keystore accounts, as geth does.
- **Gas price oracle (#1640).** `eth_gasPrice`, `eth_maxPriorityFeePerGas`, GraphQL and the tip default of
  send/sign/fill use a port of geth's `eth/gasprice` oracle, replacing the fixed `minTip` (1 wei on ETH, so locally
  sent mainnet transactions could sit unincluded). Config under `fukuii.network.rpc.gpo` with geth's defaults
  (`blocks` 20, `percentile` 60, `max-price` 500 gwei, `ignore-price` 2 wei, `max-header-history` and
  `max-block-history` 1024, the last two now read by `eth_feeHistory`). Start price: 1 mwei on ETH-family chains,
  1 gwei on ETC, Mordor and Gorgoroth (core-geth); override with `gpo-default-price` in the chain config or
  `fukuii.network.rpc.gpo.default-price`. A fresh ETC node now answers 1 gwei instead of 1 wei.
- **Ephemery testnet support (#1628).** `fukuii ephemery` is a known network.
  `scripts/ephemery/fetch-genesis.sh` downloads the current `ephemery-N` genesis and generates the chain config,
  genesis (timestamp re-encoded to hex, `mixhash` renamed `mixHash`), a Lighthouse `testnet/` directory and a
  `current` symlink; it fails on genesis features fukuii cannot represent. See docs/runbooks/ephemery.md.
- **Ephemery load generator (#1649, tooling).** `scripts/ephemery/load-gen.py` sends typed (0x0-0x4, including
  blob and EIP-7702) transactions through fukuii's own RPC plus `eth_fillTransaction`, `eth_estimateGas`,
  `eth_createAccessList` and `eth_call` probes, for import differentials. Nothing in the build depends on it.

### Fixed
- **SNAP pivot block stored without its body (#1652). Every chain.** SNAP finalization stored the pivot block with
  an empty body to record its number, overwriting the body `newPayload` had stored; backfill never refetched it. On
  Ephemery the pivot served `withdrawals: null` under a non-empty `withdrawalsRoot`, over RPC and to peers. An ETC
  pivot with transactions or ommers was affected the same way. Finalization now writes only the header and number
  mapping; a body that does not match its header is refetched; a Shanghai genesis is stored with its empty
  withdrawals list (matching geth's genesis RLP); a one-time startup repair removes a bad pivot body and rewrites a
  bad genesis body; and a block whose header commits to withdrawals but whose body has none is rejected, as geth does.
- **Checkpoint archives carried an estimated total difficulty (#1653). ETC/Mordor.** A node that SNAP-synced stores
  a peer-interpolated total difficulty for its pivot, and `checkpoint export` copied it into the archive (on Mordor,
  off by 114,098,267). A node that imported such an archive kept the error in the total difficulty it advertises to
  peers and reports over RPC. Fork choice was not affected. The exporter now sums block difficulties from genesis and
  refuses (writing nothing) when a header below the export block is missing or the chain does not reach this
  network's genesis; `--allow-estimated-td` exports the stored value with a warning.
- **Tx pool memory leak (OOM).** A node that was not synced kept taking transactions from peers. During SNAP sync
  the pool rejected every one (no state to check them against), but the EIP-4844 blob sidecars that came with them
  (130-830 KB each) were stored before admission and never removed. A Sepolia node held 2.6 GB of them and was
  OOM-killed every ~10 hours. Two changes. (1) As in go-ethereum (`AcceptTxs`), a node ignores
  `NewPooledTransactionHashes`, `Transactions` and `PooledTransactions` from peers until it is synced: an Engine API
  forkchoiceUpdated has set the head, regular sync has reached the best block peers announced, or block production
  is enabled. It also ignores them while SNAP sync or state recovery runs. Transactions submitted over JSON-RPC are
  not affected. This applies to ETC too: an ETC node stops taking peer transactions while it catches up. (2) The pool
  keeps a blob sidecar only while its transaction is pooled, drops it on every removal path, and caps the total at
  `txPool.blob-sidecar-budget` (default 256 MiB); past the cap the oldest blob transactions are evicted.
- **TUI (`--tui`).** The terminal UI froze after its first frame: key input used JLine's `peek(0)`, which waits
  forever, so the update loop blocked until a key was pressed. It also never showed real data, because the status
  queries were never wired in, so peers, blocks and sync status sat at their defaults. It now polls the peer manager,
  the sync controller (the same queries `net_peerCount` and `eth_syncing` answer), the best block and SNAP progress.
  Further fixes: `D` no longer shuts down the node; `Q` exits through the normal shutdown hook instead of
  interrupting its own shutdown; frames fit the terminal exactly (no scrolling or wrapping, footer pinned);
  non-TTY/`dumb` terminals fall back to plain logging; the terminal mode and screen are restored on exit;
  configuration errors are printed before the TUI suppresses console logging; sync speed/ETA is measured from
  the first block observed rather than from genesis.
- **discv4 saturated the CPU and starved block import and the Engine API (#1648).** On an Ephemery node (4 cores)
  fukuii sat at about 286% CPU with 3 peers, Lighthouse's engine upcheck timed out and Engine requests queued for
  over a minute (`JWT expired`); thread dumps showed discv4 ECDSA signing and recovery. Causes: an unbounded full
  Kademlia lookup per peer request, 2-3 signature recoveries per datagram, and discovery sharing
  `IORuntime.global` with block import. Now: discovery runs on its own pool (`network.discovery.compute-threads`,
  default 1, threads `discovery-compute-N`); one lookup runs at a time, feeding a bounded queue, with the pause
  doubling from 2 s to 64 s while lookups find nothing new; each packet is type-checked before any crypto and
  recovered keys are cached (4096 entries); inbound requests are limited to 10/s per IP (burst 30, shared across source ports) and 100/s
  overall (burst 200); these inbound limits are new behaviour on the public discovery UDP port and are fixed in code
  (`DiscoveryNetwork.InboundRequestLimits.default`), not configurable. Measured on Ephemery: about 286% to about 15% CPU.
- **`eth_simulateV1` override keys are strict (#1616).** An unknown key in `blockOverrides` or a `stateOverrides` entry
  returns `-32602`; the `difficulty` block override works pre-merge and returns `-32602` after.
- **`eth_feeHistory` returned 0 for every reward percentile (#1605).** It now computes them as geth does: transactions
  sorted by effective tip, first whose cumulative gas reaches `gasUsed * p / 100`.
- **Amsterdam rpc-compat vectors (#1606).** `eth_getBlockByNumber` emits `blockAccessListHash` and `slotNumber` for
  Amsterdam headers; `testing_buildBlockV1` / `testing_commitBlockV1` handle PayloadAttributesV4 and the block access
  list; `eth_simulateV1` builds Amsterdam block identity (slot number, EIP-7928 access list, header `gasUsed` =
  max(execution, state)). Engine API block building and block import are unchanged.
- **PoW rewind abandoned the canonical prefix (#1592, #1594). ETC/Mordor.** A branch-resolution rewind re-presented
  the node's own canonical blocks, which took the reorg path and had their state abandoned; under basic pruning
  live nodes were deleted 64 blocks later and a later import failed with `MissingAccountNodeException`. The importer
  now drops the already-canonical prefix (as core-geth does) and `settleHead` never abandons a block it just
  re-executed with the same hash.
- **SNAP resume checkpoint lost completed ranges (#1597, #1599).** Ranges finished before a restart dropped out of
  later checkpoints (16 cursors became 15), so the resume was rejected and the record and its task files destroyed.
  Completed ranges are now kept, a recoverable keyset is filled (WARN lists the filled ranges), and a layout mismatch
  holds the record instead of deleting it.
- **Accounts-complete recovery paths were not persisted (#1603, #1604).** The controller asked the coordinator for
  the storage and codeHashes task-file paths and handled the replies off the actor thread (Pekko Typed threw
  `UnsupportedOperationException`); the codeHashes path was never saved, so a restart during the storage phase with
  bytecode incomplete restarted SNAP from the accounts phase. The coordinator now tells the controller both paths
  on completion.

### Known issues
- **ETC/Mordor checkpoint archives from SNAP-synced nodes.** With the default ETC config, header backfill below the
  SNAP pivot runs after state sync, so `checkpoint export` refuses until it has reached genesis. Do not publish
  archives made with `--allow-estimated-td` from a SNAP-synced node, or archives made before 0.10.0.
- **Total difficulty rewritten on restart (#1654, ETC/Mordor, since 0.7.0).** A calibration 30 s after regular sync
  starts overwrites the head's stored total difficulty with an estimate, leaving a step in the stored values that can
  bias fork choice between branches forking below that block. Fix in progress.
- **`sbt formatCheck` fails (#1656).** Scalafix violations accumulated because CI does not run scalafix; tooling only,
  no effect on the node.

## [0.9.0] - 2026-10-05

The Glamsterdam release. Sepolia activates Amsterdam at timestamp 1791294816 (2026-10-06 13:53:36 UTC);
every Sepolia node must run 0.9.0 before then. Tracking issue: #1415 (spec: `specs/009-amsterdam-fork-support`,
#1409). ETC, Mordor and Gorgoroth do not activate any of it. See
[docs/releases/0.9.0.md](docs/releases/0.9.0.md) and
[docs/specifications/GLAMSTERDAM.md](docs/specifications/GLAMSTERDAM.md).

### Added
- **Networks.** Platåberget, the public Glamsterdam testnet (`glamsterdam-devnet-8`, chain id 7091047534), as
  a launcher network: `fukuii plataberget` (#1417). It ships the devnet-8 genesis (hash `0xee33ef92…2b31`),
  the 20 devnet-8 EL bootnodes and every fork through Osaka, BPO1 and BPO2 at genesis, with
  `amsterdam-timestamp = 1787212224` (2026-08-20). Sepolia gets `amsterdam-timestamp = 1791294816`; its fork
  id announces it as the next fork (`0x268956b6`, next `1791294816`), as go-ethereum does.
- **Amsterdam (Glamsterdam) execution rules**, all gated on the Amsterdam timestamp and unreachable on any ETC
  chain. EIP-2780, 8037, 8038, 7778, 7954 and 7708 first shipped in 0.8.5 (#1408); 0.9.0 completes them against
  the execution-specs corpus and adds the rest:
  - EIP-2780 resource-based intrinsic gas, with authorization processing and dispatch as execution-specs
    `create_evm` (#1423)
  - EIP-7778 block gas without refunds; EIP-7954 contract size limit 64 KiB (initcode 128 KiB); EIP-7708 ETH
    transfer logs
  - EIP-8037 state-creation gas: per-dimension block capacity (#1420); header `gasUsed` is the maximum of the
    execution and state dimensions, receipts sum both; state-gas reservoir kept across precompile calls
    (#1437); CALL's new-account charge before sizing the child's gas, and system calls (EIP-4788, EIP-2935) with
    their own reservoir (#1440)
  - EIP-8038 state-access gas, with the EXTCODESIZE / EXTCODECOPY code-read surcharge (#1440)
  - EIP-7976 calldata floor and EIP-7981 access-list cost, with the floor as a validity rule (#1421)
  - EIP-8246: SELFDESTRUCT no longer burns (#1422)
  - EIP-7843 `SLOTNUM` opcode (`0x4b`) and EIP-8024 `DUPN` / `SWAPN` / `EXCHANGE` (`0xe6`-`0xe8`) (#1424)
  - EIP-7928 block-level access lists: codec and header accessors (#1418); access recording through the VM,
    per-index diff, validation against the header hash on import, and a `blockHash -> BAL RLP` store (#1426)
  - EIP-8282 builder execution requests, with `eth_config` reporting the builder deposit and exit contracts
    (#1430)
  - EIP-7997 needs no client code (networks provide the factory contract); EIP-7688, 7732, 8045 and 8061 are
    consensus-layer changes
- **Engine API** (#1425, #1427, #1428):
  - `engine_newPayloadV5` with `ExecutionPayloadV4` (`blockAccessList`, `slotNumber`); a missing list is
    `-32602`, an undecodable one is `INVALID`
  - `engine_forkchoiceUpdatedV4` with `PayloadAttributesV4` (`slotNumber`, optional `targetGasLimit`) and
    `custodyColumns` (validated, otherwise ignored)
  - `engine_getPayloadV6`
  - `engine_getPayloadBodiesByHashV2` and `engine_getPayloadBodiesByRangeV2`, adding the stored access list
    (`null` before Amsterdam or when pruned)
  - `engine_newPayloadV4`, `engine_getPayloadV5` and `engine_forkchoiceUpdatedV3` refuse Amsterdam timestamps
    with `-38005`; `engine_exchangeCapabilities` advertises the new methods
  - `engine_getBlobsV3` / `V4` are not implemented (#1431)
- **Amsterdam payload builder** (#1427): `forkchoiceUpdatedV4` -> `getPayloadV6` -> `newPayloadV5` produces a block
  an independent node accepts as VALID. It builds the 23-field header, the slot number and the access list,
  and steers the gas limit toward `targetGasLimit`.
- **eth/71** block access list serving (EIP-8159, #1428): `GetBlockAccessLists` is answered from the stored
  lists within a 2 MiB / 1,024-entry limit. Opt-in via `fukuii.network.protocols.eth71` (default `false`).
  fukuii does not fetch lists from peers.
- **Conformance:** the execution-specs `tests@v21.0.0` blockchain-test replay (`EestBlockchainReplay`,
  `scripts/eest/fetch_fixtures.py`) and the CI job `EEST Amsterdam` (#1419): 26,503 / 26,503 Amsterdam tests
  through block import, and the payload builder rebuilds the corpus's 27,352 blocks with identical hashes.
- `docs/specifications/GLAMSTERDAM.md` (EIP set, schedule, implementation status, Platåberget test guide) and
  the 0.9.0 release notes.
- **Block access list prefetch and fetch.** On an Amsterdam block whose access list hashes to the header's
  `blockAccessListHash`, a bounded pool reads the listed accounts, storage slots and contract code from the
  parent state in parallel with execution (`state-read-caches.bal-prefetch-*`, #1467). Regular-sync catch-up
  fetches the lists from an eth/71 peer (`GetBlockAccessLists`); a list that does not match its header hash is
  dropped and the peer blacklisted (#1468). A peer list is only a prefetch hint: block validity is decided by the
  list fukuii computes itself. ETC never supplies a list and does not prefetch.
- **SNAP sync option** `fukuii.sync.snap-sync.defer-chain-backfill-until-state-complete`: body and receipt backfill
  waits until state is finalised while headers keep downloading. `true` on Ethereum, Sepolia and Platåberget,
  `false` elsewhere (#1466).
- **Read-cache controls** (`state-read-caches`): `jumpdest-block-memo-bytes` (#1460, #1463) and strongly held
  explicit cache sizes (#1476, see Changed). `[IMPORT-TIMING]` reports where a block's import time went; it logs
  at DEBUG unless `import-timing-log = true`.
- Diagnostics: a Disconnect received instead of Hello is logged with its reason, as are `TCP_CLOSED` and
  `DISCONNECT_SENT` for handshaked peers (#1479).

### Changed
- The fork id carries the head's timestamp in eth/68, 69 and 70+ `Status`, the ENR and DNS filters (#1429), so
  peers at a timestamp fork agree on it.
- Engine API payloads on every ETH-family fork steer the gas limit toward the node's gas ceiling
  (`mining.gas-limit-target`, default 60,000,000), as go-ethereum does; an Amsterdam payload without
  `targetGasLimit` does the same.
- The txpool pre-filter for peer and re-org transactions admits under the fork active at the chain head: EIP-2780's
  intrinsic cost and the EIP-7976 / EIP-7981 floor at Amsterdam, EIP-7623's floor before. `eth_sendRawTransaction`
  does not use it (#1430).
- `eth_estimateGas` starts its search at the least valid gas limit, `max(intrinsic, calldata floor)` (#1430).
- `eth_simulateV1` builds the 23-field Amsterdam header at Amsterdam timestamps (#1430).
- `debug_*` and `trace_*` replays of an Amsterdam block re-execute it as block import did (#1430).
- The docs link check builds the site at its served `/fukuii/` path.
- **eth/70 and eth/71 are advertised on Ethereum, Sepolia and Platåberget** (`network.protocols { eth70 = true,
  eth71 = true }` in their configs, #1475). Peers that offer only eth/68-69 negotiate down. ETC, Mordor and
  Gorgoroth are unchanged; eth/72 and snap/2 stay off.
- **`state-read-caches` explicit sizes (#1476).** A byte-size key that is set is used as given and held with strong
  references, so the collector cannot empty it. Each explicit cache is clamped to 50% of the max heap; explicit
  caches totalling more than 60% are scaled down proportionally with a WARN; the recommended total is 35% or less.
  A key left unset keeps its default, capped at a fraction of the heap and held softly, as before. The shipped
  `state-read-caches.conf` leaves the byte-size keys unset. Each cache's effective size and reference type is
  logged at INFO at startup.
- Block execution analyses each contract's JUMPDESTs once per block and caches decoded trie nodes and contract
  code by hash (#1460, #1463); code reads no longer fill RocksDB's block cache (#1467); JUMPDEST sizing is
  O(words) and `Address.hashCode` is computed once (#1477). State roots, gas and iteration order are unchanged.
- Contract code that is missing is no longer executed as empty: the read throws, the node fetches the code over
  SNAP `GetByteCodes`, and a node that was SNAP-synced recovers all missing code in one bulk scan (#1456, #1459).
- SNAP sync fetches bytecode of healed accounts before it finalises (#1456). State-node fetches rotate across
  snap peers at once instead of waiting 5 s per bad reply; an empty reply no longer blacklists the peer (#1470).
  Snap-serving peers are kept through a local stall (#1479).

### Fixed
- **Engine API blobs bundle dropped EIP-7594 sidecars.** The payload builder read only the version-0 blob sidecar
  wrapper; a pooled blob transaction carrying a version-1 (cell proof) wrapper, from a peer or from
  `eth_sendRawTransaction`, went into the payload without its blobs in `blobsBundle`, so the bundle no longer matched
  the payload's versioned hashes and a consensus client would reject it. Both wrappers are now read.
- Sepolia's EIP-6110 deposits are read from the chain's own deposit contract; it was wrong for Sepolia since
  Prague (#1416).
- A genesis that activates Amsterdam builds the 23-field header, and hive's genesis `slotNumber` is passed
  through.
- A successful precompile CALL keeps the caller's transient storage (Cancun and later); P256VERIFY returns empty
  output on failure and takes exactly 160 bytes (Osaka); EIP-7934's block size cap is checked on
  `engine_newPayload` from Osaka (#1439).
- A transaction whose gas is below its EIP-7623 floor is invalid from Prague (#1438).
- Post-merge regular sync imports the head's extension after a rewind, and fork recovery no longer swallows the
  import's `ImportDone` and wedges regular sync (every chain, ETC included); deferred batches are dropped when
  the failed import already rewound the fetcher (#1432).
- The Platåberget configs no longer set the removed `do-fast-sync` key.
- **A failed CREATE / CREATE2 keeps its memory expansion** (devnet-8 block 319453 state root, #1461).
- **Import atomicity and reference counts (basic pruning, the default; every chain).** Each block's state, block,
  receipts and best-block pointer are committed in one batch, a failed block leaves nothing behind, and the
  validated prefix of a failed batch is adopted rather than re-applied (#1465, which supersedes the closed #1464).
  Block execution and commit are serialised per block hash, so Engine API `newPayload` and the
  regular-sync importer cannot commit one block twice, and the commit is idempotent (#1481). Applying a block
  twice skewed reference counts and could prune a live node 64 blocks later ("Missing account trie node").
- **Reorg reference counts.** Each block records its own reference-count delta, which is undone when the block
  stops being canonical: on a reorg (#1471), on an Engine API forkchoice move, side payload or rejected payload
  (#1473), and on a SYNC-FORK rewind (#1474). Blocks committed before 0.9.0 have no record; undoing them is a
  no-op. The additions to the database are new keys only. Basic pruning no longer prunes past the canonical head
  (#1458).
- A decoded-node cache insert that raced a prune's delete-then-evict is dropped (#1469).
- Engine API: an already-executed side payload answers VALID without re-execution (#1478). A consensus client
  that timed out and re-sent a slow payload previously caused repeated executions.
- **SNAP sync:**
  - parallel storage sub-ranges are applied in order and a restarted storage coordinator recovers quickly
    (#1449); healing continues while the consensus client's head is not advancing (#1450); recovery task files
    stay in the datadir and a phase is not completed without them (#1453)
  - Path-scheme: healing presence is checked by path (#1454); the trie is published to hash-keyed storage so block
    import can read it (#1455); every location that shares a node hash is healed (#1480)
  - healing is not declared clean on a dirty or superseded verification pass (#1472)
  - body and receipt backfill is deferred until state is finalised on ETH-family networks (#1466)
  - an unservable pivot is replaced by a newer one (#1478)
  - the best block's header is no longer rewritten at startup after SNAP (#1457)

### Known issues
- On a deliberately underpowered host (4 cores, 16 GB, DRAM-less SATA SSD with dm-crypt), heavy devnet blocks of
  about 190M gas import in about 8-10 s warm, longer than the roughly 6.5 s slot. A consensus client can briefly
  mark the execution client offline.
- Memory: an 8 GB heap with large explicit `state-read-caches` sizes reached 11.5 GB resident on that host. Keep
  explicit cache sizes at 35% of the heap or less and leave room for RocksDB and the page cache.
- SNAP healing of a large or high-churn state can fall back to the lazy state fetch handoff instead of converging.
  Follow-up work is tracked.
- Sparse blobpool, `engine_getBlobsV3` / `V4` and negotiating a snap version are not implemented (#1431); none is
  needed to follow the chain.

## [0.8.12] - 2026-09-28

### Fixed
- SNAP sync finishes after state healing re-pegs its pivot (#1448)

## [0.8.11] - 2026-09-28

### Fixed
- A handshaked peer no longer reconnects itself when its connection drops (#1447)

## [0.8.10] - 2026-09-28

### Fixed
- `eth_simulateV1`'s per-call overrides are isolated from block import and other RPC calls (#1446)

## [0.8.9] - 2026-09-27

### Changed
- **Olympia is deferred on every chain** until a confirmed test block number exists. Gorgoroth
  (`gorgoroth-chain.conf`, was 15,800,850) and the private-network template
  (`enterprise-template.conf`, was 0) now set `olympia-block-number` to the unscheduled sentinel
  `1000000000000000000`, as ETC mainnet and Mordor already do. Everything keyed to that block stays
  off with it, including the EIP-1559 base fee and ECIP-1111 treasury credit, the Olympia opcodes and
  precompiles, EIP-7702, the Olympia gas-limit rules and the MESS reactivation window. ETC mainnet,
  Mordor and the ETH-family chains are unchanged (on ETH-family configs `olympia-block-number` is the
  London block).
  - **Gorgoroth operators:** move every fukuii node to this build at the same time. A node left on
    an older build activates Olympia at 15,800,850 and splits from the rest there. If your chain
    already ran past 15,800,850 on an Olympia-active build, reset the datadir: this build rejects
    those blocks, because their headers carry a base fee. The Gorgoroth fork ID no longer announces
    15,800,850 as the next fork.
  - **Private networks from the template:** new copies leave Olympia unscheduled, so genesis has no
    base fee field. A network already running from an earlier copy keeps what that copy sets;
    changing `olympia-block-number` on a live chain is a hard fork.

## [0.8.8] - 2026-09-27

### Removed
- **Fast sync.** It could not finish on current networks (eth/67 and later peers do not serve
  `GetNodeData`), no other client supports it, and SNAP sync replaces it. A node now picks SNAP sync
  when `fukuii.sync.do-snap-sync` is true and regular sync otherwise. When SNAP cannot proceed (no
  snap-capable peers, repeated critical failures, no peers at all), it goes dormant and retries on a
  fresh pivot after a back-off of 3 minutes doubling to 20. Before, it handed the node to fast sync.
  - JSON-RPC: `fukuii_resetFastSync` and `fukuii_restartFastSync` (and `fukuii-cli reset-fast-sync`).
  - Metrics (exported as `app_fastsync_*`): the gauges `fastsync.block.pivotBlock.number.gauge`,
    `fastsync.block.bestFullBlock.number.gauge`, `fastsync.block.bestHeader.number.gauge`,
    `fastsync.state.totalNodes.gauge`, `fastsync.state.downloadedNodes.gauge` and
    `fastsync.totaltime.minutes.gauge`, and the timers `fastsync.block.downloadBlockHeaders.timer`,
    `fastsync.block.downloadBlockBodies.timer`, `fastsync.block.downloadBlockReceipts.timer` and
    `fastsync.state.downloadState.timer`. Dashboard panels built on them go empty.
    `app_network_peers_blacklisted_fastSyncGroup_counter_total` stays: the SNAP chain downloader and
    the branch resolver still count there.
  - Configuration keys under `fukuii.sync`, now ignored with a startup warning (not an error):
    `do-fast-sync`, `fast-sync-restart-cooloff`, `max-snap-fast-cycle-transitions`,
    `start-retry-interval`, `sync-switch-delay`, `critical-blacklist-duration`,
    `persist-state-snapshot-interval`, `max-concurrent-requests`, `nodes-per-request`,
    `min-peers-to-choose-pivot-block`, `peers-to-choose-pivot-block-margin`, `pivot-block-offset`
    (the top-level one; `snap-sync.pivot-block-offset` is unaffected),
    `pivot-block-max-total-selection-attempts`, `pivot-block-reschedule-interval`,
    `max-pivot-block-age`, `max-pivot-block-failures-count`, `max-target-difference`,
    `maximum-target-update-failures`, `fastsync-block-chain-only-peers-pool`, `fastsync-throttle`,
    `fast-sync-block-validation-k`, `fast-sync-block-validation-n`, `fast-sync-block-validation-x`,
    `fast-sync-max-batch-retries`, `state-sync-bloom-filter-size`, `state-sync-persist-batch-size`.
  - The `-Dfukuii.reset-fast-sync-done` system property (now only logs a warning).
  - **Upgrading:** nothing has to be done first.
    - A node stopped part-way through fast sync starts SNAP sync, with the pivot kept above the
      block fast sync had reached (its best block has no state behind it). The floor is stored as
      the `SnapSyncMinPivotBlock` app-state key, so it survives restarts, and is cleared when SNAP
      completes. With `do-snap-sync = false` the node starts regular sync and logs an error:
      regular sync fetches the missing state node by node and, if peers cannot serve it, re-syncs
      with SNAP from a newer pivot, even with `do-snap-sync` off.
    - A node where fast sync finished earlier continues with regular sync, even with
      `do-snap-sync` on, unless SNAP has progress there (its saved pivot is the node's best block,
      or its accounts are complete): then SNAP resumes. Regular sync does not need fast sync's trie
      to be complete: it fetches missing state from peers node by node and, if that fails,
      re-syncs with SNAP from a newer pivot.
    - If your configuration set `do-fast-sync = false` to sync from genesis (an archive node, for
      example), set `do-snap-sync = false`; otherwise the node uses SNAP sync.
    - Fast sync's progress record (column family `f`, key `fast-sync-state`) is deleted at the
      first start, once the node has checked whether fast sync left it stranded. The
      `FastSyncCooldownUntilMillis` and `SnapFastCycleCount` app-state keys stay on disk, unread.
      `FastSyncDone` is still read: with SNAP on, it sends a node where SNAP has no progress to
      regular sync.

## [0.8.7] - 2026-09-27

### Fixed
- RLP decoding caps nesting depth (#1442)

## [0.8.6] - 2026-09-27

### Fixed
- MODEXP reads a truncated length word right-padded, as EIP-198 and other clients do (consensus fix, #1441)

## [0.8.5] - 2026-09-26

### Changed
- Olympia-era gas now follows EIP-2537 (G1/G2 MSM discount tables) and EIP-7702 (authorization
  refunds, authority warming, delegation access cost). No ETC-family chain activates Olympia (see 0.8.9), so ETC mainnet, Mordor and Gorgoroth are unaffected.
- Hive compliance work (#1407, #1408): Engine API payload building and error codes, eth/69+ receipts, opt-in eth/70-72 and snap/2, and the first Amsterdam rules (EIP-2780, 8037, 8038, 7778, 7954, 7708).

## [0.8.4] - 2026-09-23

### Added
- Configurable external IP detection strategy via `network.server-address.external-ip-detection`
  (`none` | `upnp` | `full`, default `upnp`); every detected candidate is now validated as a public
  IPv4 address before being advertised to peers

## [0.8.2 and earlier] - not previously versioned

### Added
- Production release checklist in ETC-HANDOFF.md
- Shared test helper library for Gorgoroth test scripts (`ops/gorgoroth/test-scripts/lib/test-helpers.sh`)
- Static nodes configuration support via `static-nodes.json` file in datadir
  - Nodes can now load peer configuration from `<datadir>/static-nodes.json`
  - **Public mode**: Static nodes are merged with bootstrap nodes from chain config for better sync experience
  - **Enterprise mode**: Uses ONLY static nodes, ignores bootstrap nodes to prevent unintentional public network connections
  - Enables dynamic peer management for private/test networks without config file changes
  - Fully integrated with existing peer discovery system
  - Controlled via `public` and `enterprise` command-line modifiers
- Release automation with one-click releases
- Automated CHANGELOG generation from commit history
- SBOM (Software Bill of Materials) generation in CycloneDX format
- Assembly JAR attachment to GitHub releases
- Release Drafter for auto-generated release notes
- EIP-3651 implementation: Warm COINBASE address at transaction start (see VM-003)
  - Added `eip3651Enabled` configuration flag to `EvmConfig`
  - Added helper method to check EIP-3651 activation status
  - COINBASE address is now marked as warm when EIP-3651 is enabled, reducing gas costs by 2500 for first access
  - Comprehensive test suite with 11 tests covering gas cost changes and edge cases


### Changed
- Renamed GHCR image path from `chordodes_fukuii` to `fukuii` across all CI/CD, docs, and scripts
- Modernized CI apt-key pattern to use `signed-by` keyring (replaces deprecated `apt-key add`)
- Renamed `logback-node2-sync-trace.xml` → `logback-sync-trace.xml` (not node-specific)
- Deduplicated `CONTRIBUTING.md` — root and `docs/` copies now redirect to canonical `docs/development/contributing.md`
- Fixed confused rebrand text in contributing docs (was "Fukuii to Fukuii", now "Mantis to Fukuii")
- Enhanced release workflow to include all artifacts
- Updated documentation for release process
- Modified `ProgramState` initialization to conditionally include COINBASE in warm addresses set

### Fixed
- **Critical**: Fixed ETH68 peer connection failures due to incorrect message decoder order
  - Network protocol messages (Hello, Disconnect, Ping, Pong) are now decoded before capability-specific messages
  - Resolves issue where peers would disconnect immediately after handshake with "Cannot decode Disconnect" error
  - Fixes "Unknown eth/68 message type: 1" debug messages
  - Node can now maintain stable peer connections and sync properly with ETH68-capable peers
- **Critical**: Fixed SNAP sync OOM from unbounded in-memory trie and contract account buffers (Bug 18)
  - `DeferredWriteMptStorage` now flushes periodically (~32K accounts per batch) instead of once at finalization
  - `contractAccounts`/`contractStorageAccounts` ArrayBuffers replaced with file-backed storage (~45M entries on ETC)
  - Added disk persistence for account range progress with crash recovery
- **Critical**: Fixed RPC starvation under SNAP sync — all RPCs timeout when sync workers saturate default dispatcher (Bug 6)
- **High**: Fixed SNAP fallback resilience — two separate code paths to fast sync fallback (Bug 2)
  - Consecutive pivot refresh counter no longer resets in `restartSnapSync()`
  - Bootstrap retry now uses exponential backoff (2s → 60s cap) instead of fixed 2s
  - 5-minute timeout triggers fallback to fast sync when no peers are found
  - Fixed stale retry code in `Some(header)` match case that prevented SNAP start from local pivot
- **High**: Fixed block body download stall — peer switching + exponential backoff for body fetches (Bug 8)
- **Medium**: Fixed FastSync best block hash tracking during sync (Bug 3)
- **Medium**: Fixed `net_listPeers` timeout with 30+ peers — added peer status cache (Bug 9)
- **Medium**: Fixed `MissingNodeException` in `eth_call`/`eth_estimateGas`/`eth_getCode` during sync (Bug 7)
- **Medium**: Fixed `personal_sendTransaction` `MissingNodeException` during sync (Bug 10)
- **Low**: Fixed JSON-RPC null id coercion and malformed request error format (Bug 4)
- Fixed actor name collision on sync restart — generation counter for unique names (Bug 5)
- Added `ResilientRollingFileAppender` to recreate log file if deleted while running (Bug 19)
- SNAP capability check — verify snap/1 peers before starting account sync (Bug 11)
- SNAP stagnation watchdog — track `accountsDownloaded` as liveness signal (Bug 12)
- SNAP partial range resume — preserve progress across pivot refreshes (Bug 13)
- SNAP dynamic concurrency — cap workers to snap peer count (Bug 14)
- SNAP in-place pivot refresh — update state root without stop/restart (Bug 15)
- SNAP stale peer accumulation — deduplicate peers by remote address on reconnection (Bug 16)
- SNAP false stateless marking after pivot refresh — added stale-root guard (Bug 17)

## [0.1.0] - Initial Version

### Added
- Initial Fukuii Ethereum Client codebase (forked from Mantis)
- Rebranded from Fukuii to Fukuii throughout codebase
- Updated package names from io.iohk to com.chipprbots
- GitHub Actions CI/CD pipeline
- Docker container support with signed images
- Comprehensive documentation

---

**Note:** This CHANGELOG is maintained by hand and cut when a release is prepared. See the
[Releases page](https://github.com/chippr-robotics/fukuii/releases) for published artifacts.
