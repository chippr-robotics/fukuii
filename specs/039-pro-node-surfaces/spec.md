# Feature Specification: Pro Node Surfaces — Web Mount, Token Gateway with a Method Allowlist, Opt-In Address Index

**Feature Branch**: `claude/vibrant-bell-204gu9` (spec only; code branches are named by the plan)

**Created**: 2026-12-22

**Status**: Draft (2026-12-22). Written from the owner brief and the owner's decisions of 2026-12-22; seven open questions remain before a plan.
**In flight**: `claude/vibrant-bell-204gu9`, backlog B-1111

**Input**: Owner brief "FairWins Pro: self-custody edition on your own fukuii node" (2026-12-18). Owner decisions,
2026-12-22: the two projects stay independent, with a signed build for a fukuii release; the first release uses
public sources only, with no Chippr-specific service; mini-apps are in Pro; the app is free and open. The app side is
fairwins-platform spec 124 (`fairwins:B-018`).

---

## Context: what the node does today

Surveyed at `origin/staging` (`e6045ec2f`) on 2026-12-22. File paths are under
`src/main/scala/com/chipprbots/ethereum/` unless they start with `src/` or `docs/`.

A person who runs fukuii at home gets block production or a synced chain, and little else. To use the node from a
wallet on a phone they would have to open the JSON-RPC port to the LAN. That port has no authentication without
mutual TLS, and it serves whole namespaces.

This spec adds three surfaces under one config block, `fukuii.pro`. Each is off by default. Together they let an app
in a browser or on a phone use the node safely. fukuii carries no application code: the app is a signed bundle of
static files that the node serves as opaque bytes.

| Surface | Today | Gap this spec closes |
| --- | --- | --- |
| Static files | Nothing in the node serves a file. Pekko HTTP's `getFromDirectory` is on the classpath and unused. | A node cannot serve an app. |
| RPC authentication | Engine API only: `consensus/engine/JwtAuthenticator` checks an HS256 JWT. HTTP and WS have mutual TLS identities (spec 030, `tls/IdentityRules`), which grant whole namespaces. | No bearer token a phone or browser can hold. |
| What a caller may call | By namespace: `rpc.apis`, dispatched by `jsonrpc/JsonRpcController.apisHandleFns`. A disabled namespace answers -32601. `jsonrpc/RoleMethodPolicy` holds method lists for roles. | No allowlist of named methods for one listener. |
| Subscriptions | `jsonrpc/SubscriptionManager`: `newHeads`, `logs`, `newPendingTransactions`, and `syncing`, which is accepted and never pushed. `eth_subscribe` is handled inside `JsonRpcWsServer`, not the controller. No cap on subscriptions or connections. The `newHeads` payload lacks newer header fields such as `baseFeePerGas`. | A token-bound, capped subscription surface. |
| Node certificate | The node only loads keystores (`tls/TlsMaterialLoader`). Certificates are made outside it by `tls/gen-cert.sh`. BouncyCastle `bcpkix` is on the classpath. | A home operator has no certificate, and no way to get one from the node. |
| Lifecycle from a device | `admin/AdminHttpServer` on 8560: drain, fence, unfence, stop. It refuses any request with an `Origin` header and has no authentication. There is no restart route. | A browser cannot call it, and must not. |
| Account history | `fukuii_getAccountTransactions` (`transactions/TransactionHistoryService`) reads every block body in a range, capped at 1,000 blocks. No token transfers, no created contracts. | No index by address. |
| Storage | `db/storage/Namespaces.scala`: single-byte column families; `e`, `o`, `x`, `y`, `z` are free. `RocksDbDataSource` creates missing families at start. | See *Security Considerations*: a new family is a one-way door for downgrades. |
| Reorg signal | `NewBlockImported(block, head, removed, madeCanonical)` on the event stream. `removed` is truncated at 1,000 blocks (`ConsensusImpl.OldBranchToldAtMost`). The atomic hooks are in `domain/BlockchainWriter` (`canonicalHeadUpdate`, `rewriteCanonicalIndex`, `staleLookupRemoval`). | An index fed only by the event stream is wrong after a deep reorg. |
| History range | `fukuii.history` and `eth_capabilities` already report the cutoff and the oldest block held. | Nothing to add; the index reads the same range. |
| Release artifacts | `.github/workflows/release.yml` ships a zip, a tgz, the assembly JAR and `SHA256SUMS.txt`. Only the container image is signed (keyless cosign). | The archives that would carry the app are not signed. |
| Ports | 8546 RPC, 8552 WS, 8551 Engine, 8560 admin, 13798 metrics, 8008 stratum, 30303 P2P. 8580 is unused. | A port for the new listener. |

### What the survey changed in the brief

1. **The node identity is a public key, not a certificate fingerprint.** A certificate carries the node's address.
   When the LAN address changes the certificate must be reissued, and its fingerprint changes. A pin on the public
   key survives that.
2. **A browser cannot pin anything, and a web app behind a certificate warning cannot be installed.** The device
   must trust the node's certificate. So the node issues its certificate from a small authority of its own that the
   operator installs once per device, or the operator supplies a certificate.
3. **There is no restart route.** Node tools offer drain, fence and unfence. Restart is not offered.
4. **The node does not broadcast for extension wallets.** Those wallets send through their own RPC. The gateway's
   `eth_sendRawTransaction` serves signers the app drives itself.
5. **A QR code and LAN discovery need libraries the node does not have.** Neither is on the classpath today.
6. **The app bundle holds two builds.** The app is built per network cohort, so the bundle carries a mainnet build
   and a testnet build, and the node serves the one that lists its chain.

## User Scenarios & Testing *(mandatory)*

### User Story 1 — A node with Pro off is the node of today (Priority: P1)

An operator upgrades and changes nothing. No new port opens, no new column family is created, and no request
takes a new path.

**Why this priority**: Every other story is opt-in. This one protects every node that never opts in.

**Independent Test**: Start a node from an existing datadir with the default config. Compare its listening sockets
and its column families with the release before.

**Acceptance Scenarios**:

1. **Given** the default config, **When** the node starts, **Then** it opens the same listeners as before and
   creates no new column family.
2. **Given** `fukuii.pro` with the gateway on and the index off, **When** the node starts, **Then** the datadir can
   still be opened by the previous release.

---

### User Story 2 — Pair a device and read the chain through a token (Priority: P1)

The operator turns the gateway on and restarts. The node shows a pairing code that works once and expires in a few
minutes. A device exchanges it for a session token. With the token it reads balances, estimates gas and sends a
signed transaction. Without it the gateway answers 401 and nothing else.

**Why this priority**: This is the smallest useful slice. An app is usable from here, with history unavailable.

**Independent Test**: Pair with the code, call `eth_getBalance` with the token and get a result, then call it
without the token and get 401.

**Acceptance Scenarios**:

1. **Given** a fresh pairing code, **When** a device presents it, **Then** the node issues a wallet-scope token,
   stores only its hash, and lists the device by the name it gave.
2. **Given** a code that was used, has expired, or has failed too many attempts, **When** a device presents it,
   **Then** the node refuses and the code stays dead.
3. **Given** a valid token, **When** the device calls an allowlisted method, **Then** the node answers as its
   JSON-RPC port would.
4. **Given** no token or an unknown token, **When** any request arrives, **Then** the answer is 401 with no body
   that describes the node.
5. **Given** a revoked token, **When** its device calls again, **Then** the answer is 401 at once, and its open
   WebSocket is closed.
6. **Given** the node is draining, **When** a request arrives, **Then** the gateway answers 503 as the JSON-RPC
   port does.

---

### User Story 3 — Nothing that changes the node is reachable (Priority: P1)

A device holds a valid token and calls `admin_`, `debug_`, `miner_` and `personal_` methods, the Engine API and
the lifecycle routes. Every call is refused. An operator who adds a forbidden method to the allowlist cannot start
the node.

**Why this priority**: The gateway sits on the LAN. A widened gateway is a remote control for the node.

**Independent Test**: With an operator-scope token, sweep every method the node registers in every namespace. Only
allowlisted methods answer.

**Acceptance Scenarios**:

1. **Given** any valid token, **When** it calls a method in a never-reachable namespace, **Then** the gateway
   refuses, whatever `rpc.apis` says.
2. **Given** a Pro allowlist that names a never-reachable method, **When** the node starts, **Then** it refuses to
   start and names the method and the key.
3. **Given** a wallet-scope token, **When** it calls an operator method, **Then** the gateway refuses.
4. **Given** a batch that mixes allowed and refused methods, **When** it arrives, **Then** each entry is judged on
   its own and no refused entry runs.

---

### User Story 4 — Live updates over a WebSocket (Priority: P2)

The app subscribes to new heads, to sync state and to logs for the addresses it watches. It sees a new block and an
incoming transfer without polling.

**Independent Test**: Subscribe to `newHeads` with a token, import a block, and receive one notification.

**Acceptance Scenarios**:

1. **Given** a token, **When** the device subscribes to `newHeads`, `syncing` or address-filtered `logs`, **Then**
   it receives notifications, and `syncing` reports the start and the end of a sync.
2. **Given** a token, **When** it asks for `newPendingTransactions`, or for `logs` with no address, **Then** the
   gateway refuses.
3. **Given** a token at its subscription cap, **When** it subscribes again, **Then** the gateway refuses with a
   limit error and the existing subscriptions stay.
4. **Given** a WebSocket handshake, **When** the token is carried in the URL, **Then** the gateway refuses it.

---

### User Story 5 — The node serves the app (Priority: P2)

The operator turns the web mount on. The node serves the signed app bundle on the gateway's origin. The operator
can also point the node at a bundle they downloaded, to pin the version they run.

**Independent Test**: Open the node's address in a browser, load the app, and confirm every file matches the
bundle's manifest.

**Acceptance Scenarios**:

1. **Given** a release with a bundled app, **When** the web mount is on, **Then** the node serves the build that
   lists the node's chain, with the bundle's content security policy.
2. **Given** a bundle whose files do not match its manifest, **When** the node starts, **Then** it refuses to serve
   that bundle and says which file differs. The gateway still starts.
3. **Given** a bundle with no build for the node's chain, **When** the node starts, **Then** it serves no app, says
   so, and the gateway still starts.
4. **Given** a path outside the bundle, **When** it is requested, **Then** the node answers 404 and never reads
   outside the bundle directory.

---

### User Story 6 — A certificate a phone can trust (Priority: P2)

The operator binds the Pro listener to the LAN. The node refuses to start without TLS. On first start with TLS and
no certificate, the node makes one and shows what the operator needs to trust it and to pair.

**Independent Test**: Start with a LAN bind and no profile. The node creates its identity, serves TLS, and prints
the fingerprints. Restart: the same identity is used.

**Acceptance Scenarios**:

1. **Given** a non-loopback bind with TLS off, **When** the node starts, **Then** it refuses (the spec 030 rule).
2. **Given** TLS on and no certificate, **When** the node starts, **Then** it creates a key and a certificate for
   its addresses, stores the key readable by its owner only, and shows the fingerprints.
3. **Given** the node's address changes, **When** it restarts, **Then** it reissues the certificate with the same
   key, and a device that stored the key at pairing still recognises it.
4. **Given** the operator supplies a TLS profile, **When** the node starts, **Then** it uses that profile and
   creates nothing.

---

### User Story 7 — Operator scope and node tools (Priority: P2)

On the node, the operator raises one device to operator scope. That device can read peers, sync progress, disk use,
a metrics summary and recent log lines, and can drain, fence and unfence the node.

**Independent Test**: Grant operator scope in the TUI, call the status method, then drain. The node reports the
drain in its own log with the device's name.

**Acceptance Scenarios**:

1. **Given** a wallet-scope device, **When** the operator grants operator scope on the node, **Then** that device's
   token reaches the operator methods. No gateway request can grant it.
2. **Given** an operator token, **When** it asks to drain, **Then** the node drains as the admin listener would,
   and logs who asked.
3. **Given** the metrics port is closed, **When** the device asks for the metrics summary, **Then** it gets the
   summary from the node's own registry.

---

### User Story 8 — Account history without scanning blocks (Priority: P3)

The operator turns the address index on. Paired devices register the addresses they watch. The app pages through an
address's activity, newest first.

**Why this priority**: The app works without it, and it is the only slice that changes storage.

**Independent Test**: Index a chain with a known transfer, a token transfer and a contract creation for one
address. All three appear. Reorg the transfer out, and it disappears.

**Acceptance Scenarios**:

1. **Given** the index is on in watched mode, **When** a device registers an address, **Then** the node backfills
   it and reports progress.
2. **Given** a block leaves the canonical chain at any depth, **When** activity is read, **Then** no entry from
   that block is returned.
3. **Given** history below a cutoff is not held, **When** status is read, **Then** it reports the covered range.
   It never returns an empty list as if it were complete.
4. **Given** the index is off, **When** an index method is called, **Then** the node answers that the index is off.

### Edge Cases

- Two devices present the same pairing code at the same moment: one wins and the other is refused.
- The token file is unreadable, group-readable or a symlink: the node refuses to start the gateway and says why.
- A request names a `Host` the node does not answer to: it is refused (DNS rebinding).
- A page on another origin calls the gateway: refused unless the operator listed that origin.
- A slow WebSocket client falls behind: the node closes the connection and never drops notifications silently.
- The Pro port equals another listener's port: the node refuses to start.
- The operator turns the index off after it was on: the data stays until the operator drops it, and the node says
  how.
- A snap-synced or checkpoint-imported node holds bodies it never imported one by one: the index covers them
  through backfill, or reports them as outside its range.
- `eth_getLogs` asks for a range above the gateway's cap: refused with the cap named.
- The app bundle is absent from a JAR-only install: the web mount says no bundle is installed.

## Requirements *(mandatory)*

### Functional Requirements

**Off by default**

- **FR-001**: The web mount, the gateway and the address index MUST each be off by default, and each turned on by
  its own key under `fukuii.pro`. With all three off the node's listeners, storage and request handling MUST be
  unchanged.
- **FR-002**: The Pro listener MUST use its own port and MUST NOT share a port with any other listener. A clash
  MUST refuse the start.
- **FR-003**: The index's column families MUST be created only when the index is first turned on, never by an
  upgrade alone.

**Transport and identity**

- **FR-004**: A non-loopback Pro bind MUST require TLS, as spec 030 requires for the RPC ports.
- **FR-005**: With TLS on and no profile, the node MUST create and keep its own key and certificate, reissue the
  certificate when its addresses change, and keep the key across reissues.
- **FR-006**: The node MUST show the fingerprints an operator needs to trust the certificate and to pair, in the
  log and in the TUI.
- **FR-007**: The gateway MUST refuse a request whose `Host` is not one of the node's own names or addresses, and
  MUST refuse a cross-origin request unless the operator listed that origin.

**Pairing and tokens**

- **FR-008**: Pairing MUST use a secret that works once, expires within minutes, and dies after a small number of
  failed attempts. The operator MUST be able to start a pairing from the TUI and the CLI.
- **FR-009**: The pairing payload MUST carry the node's address and port, the chain ID, the pairing secret, and
  the node's public key fingerprint.
- **FR-010**: Every gateway request other than pairing MUST carry a valid token. The node MUST store only a hash of
  each token, with a name, a scope and the time it was last used, in a file only its owner can read.
- **FR-011**: A token MUST have one of two scopes. Wallet scope reaches chain reads, broadcast, subscriptions and
  the index. Operator scope also reaches the node-tool methods. Operator scope MUST be granted on the node only.
- **FR-012**: The operator MUST be able to list and revoke tokens from the TUI and the CLI. Revocation MUST take
  effect without a restart and MUST close that token's connections.
- **FR-013**: A token MUST NOT be accepted from a URL, on HTTP or on a WebSocket handshake, and MUST NOT appear in
  any log line.

**The allowlist**

- **FR-014**: The gateway MUST forward only methods named on its allowlist. The list is fixed in planning against
  what the app calls. It starts from: `eth_chainId`, `eth_blockNumber`, `eth_syncing`, `eth_capabilities`,
  `eth_getBalance`, `eth_getTransactionCount`, `eth_getCode`, `eth_call`, `eth_estimateGas`, `eth_gasPrice`,
  `eth_feeHistory`, `eth_maxPriorityFeePerGas`, `eth_getBlockByNumber`, `eth_getBlockByHash`,
  `eth_getTransactionByHash`, `eth_getTransactionReceipt`, `eth_getLogs` with a capped range,
  `eth_sendRawTransaction`, `net_version`, `web3_clientVersion`, and the index methods.
- **FR-015**: `admin_`, `debug_`, `miner_`, `personal_`, `trace_`, `txpool_`, `test_`, `testing_`, `qa_`, `mcp_`,
  `pool_`, the Engine API and the admin listener's routes MUST be refused with any token, whatever `rpc.apis` says.
  This list MUST be fixed in code, and the node MUST refuse to start if the allowlist names one.
- **FR-016**: A namespace the node gains later MUST be refused by the gateway until it is put on the allowlist. A
  test MUST fail when a registered namespace is neither allowlisted nor on the never-reachable list.
- **FR-017**: The gateway MUST apply a rate limit for each token, and a cap on request size and batch length.

**Subscriptions**

- **FR-018**: The gateway MUST support `eth_subscribe` for `newHeads`, `syncing`, and `logs` with an address
  filter. `newPendingTransactions` and unfiltered `logs` MUST be refused.
- **FR-019**: `syncing` MUST push when a sync starts and when it ends.
- **FR-020**: The gateway MUST cap open subscriptions and open connections for each token. A client that cannot
  keep up MUST be disconnected, never silently skipped.
- **FR-021**: The gateway MUST pass the drain answer (503, or the -32000 frame on a WebSocket) through unchanged.

**The web mount**

- **FR-022**: The web mount MUST serve one bundle directory on the gateway's origin: bundled with the release, or
  set by path. It MUST NOT serve a file outside that directory.
- **FR-023**: At start the node MUST check every bundle file against the bundle's manifest, and MUST refuse to
  serve a bundle that does not match.
- **FR-024**: The node MUST serve the build that lists its chain, and the content security policy the bundle
  declares, extended only by hosts the user added.
- **FR-025**: The node MUST treat the bundle as opaque files. No fukuii code may depend on what the app does.

**The signed bundle in a release**

- **FR-026**: A fukuii release MUST pin the app bundle by version and SHA-256, MUST verify its signature against
  the publishing workflow's identity before packaging, and MUST fail the release when verification fails.
- **FR-027**: The release notes MUST name the bundled app's version and digest.

**Node tools**

- **FR-028**: Operator methods MUST cover: peers, sync progress, disk use, head lag, a metrics summary read from
  the node's own registry, and recent log lines.
- **FR-029**: Drain, fence and unfence MUST be reachable with an operator token, MUST run in process, and MUST log
  the device's name. The admin listener MUST NOT gain a browser-reachable route.

**The address index**

- **FR-030**: The index MUST record, for an address: transactions it sent, transactions sent to it, contracts it
  created, token transfers where it appears in an ERC-20 or ERC-721 `Transfer` event, withdrawals on chains that
  have them, and block rewards on chains that have them.
- **FR-031**: The index MUST agree with the canonical chain after a reorg of any depth.
- **FR-032**: The index MUST report its mode, the range it covers, its lag, and any backfill in progress. It MUST
  report a range it does not cover instead of returning an empty result.
- **FR-033**: The index MUST be served under its own namespace, registered like any other, and MUST implement the
  account history contract that fairwins-platform publishes. The contract's version MUST be reported in status.
- **FR-034**: In watched mode the index MUST cover only addresses that paired devices registered, with a cap on
  the number of addresses for each token.

### Key Entities

- **Pro listener**: one port that serves the gateway and, when on, the web mount.
- **Node identity**: the node's key for the Pro listener, the certificate issued for its addresses, and their
  fingerprints.
- **Pairing secret**: a one-time, short-lived secret the operator starts and a device redeems.
- **Session token**: a random secret held by a device. The node holds its hash, name, scope and last-used time.
- **Allowlist**: the named methods the gateway forwards, and the fixed list it never forwards.
- **App bundle**: a directory of static files with a manifest of file digests, builds by chain, a host list and a
  content security policy.
- **Address index**: entries by address pointing at a block and a transaction, with a cursor and a covered range.

## Security Considerations *(Principle VI)*

- **Someone else on the LAN.** They get the static app and a 401. A pairing secret is short-lived, single-use and
  attempt-limited, and is shown only on the node.
- **A stolen phone.** The operator revokes its token on the node. The node never held a key that can sign.
- **A token in the wrong place.** Tokens are never accepted from a URL and never logged. Only hashes are stored.
- **Cross-site calls and DNS rebinding.** The gateway has no cookie and no ambient credential. It checks `Host`
  and `Origin`.
- **The gateway widens by accident.** The never-reachable list is in code, the start check fails on a bad
  allowlist, and FR-016's test fails when a new namespace is not classified.
- **A device floods the node.** Limits for each token on rate, request size, batch length, subscriptions and
  connections. `eth_sendRawTransaction` goes through the pool's normal admission.
- **A certificate authority on the node.** If devices trust an authority whose key sits in the node's datadir, a
  node compromise can forge any site for those devices. The authority MUST be limited by name constraints to the
  node's own names and addresses, or the node MUST use a single certificate with no authority. This is open
  question 3.
- **Log lines.** Recent log lines can name peers and addresses. They are operator scope only.
- **A column family is a one-way door.** RocksDB opens every family it finds. A datadir that gained the index
  families cannot be opened by an older release. FR-003 keeps the door closed until the operator opens it, and the
  node MUST offer a way to drop the index before a downgrade.
- **The bundle.** It is verified at release time by signature and at every start by digest. A bundle set by path
  is the operator's choice, and the documentation gives the command to verify it.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: With `fukuii.pro` off, the node's sockets and column families are identical to the previous release.
- **SC-002**: A sweep of every method in every registered namespace, with an operator token, reaches only
  allowlisted methods.
- **SC-003**: A device pairs and reads a balance in under one minute once the pairing code is on screen.
- **SC-004**: After a revocation, the next request from that device is refused within one second.
- **SC-005**: After a reorg deeper than 1,000 blocks in a test chain, the index returns no entry from a removed
  block.
- **SC-006**: A release whose pinned bundle has one changed byte fails before any artifact is published.
- **SC-007**: A page of 50 history entries for an indexed address returns in under 200 ms on the reference machine.

## Delivery

One slice is one PR and one backlog item. The plan fixes the detail.

| Slice | What lands | Reviewers |
| --- | --- | --- |
| S1 | `fukuii.pro` config and validation; the listener, off by default; token store; pairing from the CLI; the allowlist, the never-reachable list and the start check; limits; drain pass-through | conduit, prism |
| S2 | WebSocket subscriptions on the gateway: token binding, caps, `syncing` pushes, address-filtered logs | conduit, flow |
| S3 | Node identity: key and certificate creation, reissue, fingerprints; TUI screens for pairing and devices | conduit, prism |
| S4 | The web mount: bundle check, build by chain, policy header. The release pin, verification and packaging | conduit, marshal |
| S5 | Operator scope and the node-tool methods; in-process drain, fence and unfence | conduit, vault |
| S6 | The address index: storage, reorg handling, backfill, the namespace | vault, forge and beacon for what a block contains |
| S7 | Operator documentation, a setup guide, a skill, and the hardening tests | prism, eye |

S1 is usable on its own. S6 needs the account history contract from fairwins-platform spec 124 first.

## Assumptions

- The app is FairWins Pro (fairwins-platform spec 124). Any app that speaks the gateway protocol would work.
- The gateway protocol is owned here and carries a version. The account history contract is owned by
  fairwins-platform and carries a version. Those two documents are the only coupling between the projects.
- No consensus rule, wire format or existing storage schema changes.
- The signature on the bundle is a keyless signature from public signing infrastructure. Verifying it needs no
  Chippr key and no Chippr service.
- Remote access is through the operator's own VPN.

## Out of Scope

- Exposing the node to the internet: no port forwarding, relay or tunnel.
- Holding or using keys in the node: no keystore unlock, no `personal_` signing.
- LAN discovery (mDNS) in the first release. Typing the address is the expected path.
- A restart route.
- A full block explorer. Explorer-style search is a later question.
- A bundler for passkey accounts.
- Any application logic.

## Open Questions

1. **The port.** 8580 is proposed and is unused today.
2. **The index namespace.** `index_` as written, or an Otterscan-compatible `ots_` set so existing explorers work.
3. **The trust anchor.** A name-constrained authority on the node (one install per device, survives an address
   change), a single self-signed certificate (no authority key to steal, a new install after each address change),
   or only an operator-supplied certificate.
4. **The index default.** Watched addresses only, with full as an option, is the lean.
5. **The pairing QR code.** Showing a QR code in a terminal needs a new dependency (for example ZXing core) or a
   small encoder of our own. Without it, pairing is the typed code only.
6. **Stop from a device.** Drain, fence and unfence are in. Stop is left out, because a stopped node cannot be
   started from the same device.
7. **Signing fukuii's own archives.** The zip, tgz and JAR carry only `SHA256SUMS.txt` today. Signing them would
   let a home user verify the node and the app in one step.
