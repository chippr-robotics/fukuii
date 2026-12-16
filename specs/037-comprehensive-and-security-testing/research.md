# Research: Comprehensive, Security and Protocol Testing (spec 037)

Phase 0 of the plan. Each entry: decision, rationale, alternatives. Facts were checked on 2026-12-16 from this
repository at staging `3b9658e44` and from Maven Central / GitHub.

## R1. Tier 2 on a schedule (User Story 1)

- **Decision**: no new job. Tier 3 (`testComprehensive`, the nightly `comprehensive` job) excludes no tag, so it runs
  every Tier 2 suite. The `tier3` row of `.github/nightly-suites.yml` says so.
- **Rationale**: a separate Tier 2 job would run the same suites twice on the same commit.
- **Alternatives**: a `testStandard` job beside Tier 3. Rejected: duplicate work, no extra verdict.

## R2. A suite red on two nights opens a backlog item (FR-002, B-948)

- **Decision**: the `verdict` job already computes `red_nights` per suite (`scripts/ci/nightly_verdict.py`). A new step
  runs `scripts/backlog/backlog.py` against the tracker with a fine-grained token, secret `FUKUII_TRACKER_TOKEN`
  (contents: write on `chippr-robotics/chippr-tf-modules` only). It adds, or updates, one item per suite, keyed by a
  stable reference `nightly-suite:<id>`. Without the secret, the step writes the would-be item to the summary and
  passes.
- **Rationale**: the backlog is the record (constitution VIII); the repository's issue bot was retired (B-937).
- **Alternatives**: GitHub issues (rejected: not the record); an agent session reading the verdict artifact
  (rejected: nothing guarantees it runs).
- **Blocked on**: the maintainer creating the token. No code merges before it exists, so nothing half-wired lands.

## R3. Gating publication on Tier 3 (B-944)

- **Decision**: add `comprehensive` to the `needs` of `images` and `publish` in `nightly.yml` once a nightly shows
  Tier 3 green, before the v0.16.0 tag. No tag or release without the maintainer's yes.

## R4. SAST tool for Scala (User Story 3, FR-006)

- **Decision**: Semgrep CE, pinned (`semgrep==1.189.0` in `scripts/ci/sast/requirements.txt`, hash-locked), run
  offline with the project's own rules only (`.semgrep/`), output SARIF to code scanning (category `semgrep-fukuii`).
- **Rationale**: CodeQL has no Scala extractor. Semgrep parsed 1,058 of 1,067 tracked main Scala files of every
  module (9 partial parses, measured locally with a probe rule), Scala 3 indentation syntax included.
- **Why no registry rules**: `p/scala` is fetched from semgrep.dev at run time, so its content changes between runs
  (edge case "a tool upgrade adds rules"), and the Semgrep Rules License restricts redistribution, so it cannot be
  vendored. Its Scala rules are mostly Play, Slick and web-framework rules that do not apply to a node. The project's
  rule set (R5) is where the value is.
- **Alternatives**: scapegoat alone (code-quality inspections, no taint, no custom rules: kept as a ratchet, R6);
  WartRemover (compile-time lints, not security); a CodeQL Java scan of bytecode (no Scala source mapping).

## R5. Project SAST rules (FR-007)

- **Decision**: one YAML file per risk class under `.semgrep/rules/`, each rule with a positive and a negative fixture
  under `.semgrep/tests/` run by `semgrep --test` in CI. First set:
  - `fukuii.alloc-from-untrusted-length`: `new Array[...](n)`, `Array.ofDim`, `ByteString`/`Array.fill(n)`
    allocations whose size flows from RLP decoding, a wire message field or an RPC parameter without a bound check.
  - `fukuii.bigint-from-untrusted`: `BigInt(...)` / `UInt256(...)` from RPC or wire input used in `pow`, shifts,
    `toInt`, or as a collection size or loop bound.
  - `fukuii.secret-in-log`: a value of a key, keystore, password, JWT secret or mnemonic type passed to a logger.
  - `fukuii.tls-trust-all`: an `X509TrustManager` that accepts all, `HostnameVerifier` returning true,
    `setEndpointIdentificationAlgorithm(null)`.
  - `fukuii.unbounded-collect`: `toList`/`toVector`/`Seq.fill` over a peer- or RPC-supplied count.
  Severity ERROR fails a PR on a new finding (R7); WARNING is reported only.
- **Rationale**: these are the classes in spec 037's inventory; each is a defect a hostile peer or RPC caller can
  reach.

## R6. scapegoat in the nightly (User Story 3, scenario 3)

- **Decision**: a nightly job runs `sbt runScapegoat` (bytes, crypto, rlp, root), publishes the XML/HTML reports as an
  artifact, counts findings by level, and compares with `.github/scapegoat-budget.txt`. More than the budget fails the
  suite, and the budget only goes down (warning-ratchet pattern). It is a suite row in `nightly-suites.yml`.
- **Alternatives**: scapegoat on PRs (rejected: it adds a full compile with the plugin to every PR).

## R7. New findings only, on PRs (FR-006, edge case "tool upgrade")

- **Decision**: on a PR, `semgrep scan --baseline-commit <merge-base>` reports only findings the PR introduces; the job
  fails on a new ERROR finding. On a staging push and in the nightly, the full scan is uploaded as SARIF, so code
  scanning holds the baseline. A Semgrep version bump is its own PR; the findings it adds are visible there and do not
  fail unrelated PRs, because those compare with their own merge base.
- **Not required at first**: the check reports for two weeks before it joins the required set (FR-013 forbids
  `continue-on-error`; being outside the required set is the advisory state).
- **Baseline (T016, 2026-12-16)**: the first full scan on staging (a81831f5c, the six rules of S3, 1,074 Scala files)
  found 3, all `fukuii.unbounded-collect` (WARNING), all in `TestService`'s `debug_accountRange` and
  `debug_storageRangeAt`, which took a caller's `maxResults` (B-958). B-958 caps it at geth's 256, so the baseline is
  0 findings on every rule. Run time: the full scan job took 78 s on staging; the PR job (baseline mode) took 48 to
  50 s on three runs, inside the 5-minute budget.

## R8. Dev nodes for probing (User Story 4)

- **Decision**: two node profiles, started from the assembly JAR the nightly already builds:
  - **ETC family**: a private PoW chain on the ETC fork ladder, mining on (`mining.protocol = pow`, a genesis
    with minimal difficulty so blocks come every few seconds on a runner), discovery on, devp2p on.
  - **ETH family**: a post-merge dev chain (terminal total difficulty 0 at genesis) with the Engine API on and a JWT
    secret. The probe driver itself acts as a minimal consensus client (forkchoiceUpdated with payload attributes →
    getPayload → newPayload → forkchoiceUpdated), so the chain advances and the Engine API is exercised on its happy
    path as well.
  Both enable every RPC namespace on HTTP and WebSocket, bound to 127.0.0.1, and GraphQL. Configs live under
  `scripts/probe/conf/`, not in the shipped `conf/`, so no operator can start them by mistake.
- **Rationale**: the spec's edge cases: probes start after the chain produced its first blocks; both families; Engine
  API ETH-only.
- **Alternatives**: Hive clients (heavier, and Hive already covers conformance); `testmode.conf` (retesteth mode, an
  ETH-armed chain with `test_*` methods, not a realistic node).

## R9. JSON-RPC, WebSocket, GraphQL and Engine API fuzzer (FR-008)

- **Decision**: a Python harness, `scripts/probe/rpc/` (stdlib plus `jsonschema` and `websockets`, hash-pinned),
  driven by:
  - the execution-apis OpenRPC document (`refs-openrpc.json` from the pinned release `v1.0.0-beta.7`), plus fukuii's
    own namespaces (`debug_`, `admin_`, `txpool_`, `fukuii_`, `qa_`, `checkpointing_`) from a method list the probe
    reads from the node (`rpc_modules`) and a local schema file for the ones execution-apis does not cover;
  - `src/main/resources/graphql/schema.graphql` for GraphQL;
  - the Engine API methods of the pinned execution-apis release, with a valid JWT, on the ETH node only.
  Generation: valid-by-schema calls, then mutations of each (boundary integers, 2^256 and negative quantities, hex
  without prefix, odd-length hex, huge arrays and strings, deep nesting, wrong types, null, unknown fields, duplicate
  ids, batches up to and past the configured limit, unicode), and for GraphQL depth, alias and range bombs. Every run
  takes `--seed` and `--budget-seconds` and logs both.
- **Oracle**: the process is alive and answers `web3_clientVersion` within 2 s after every 100 calls; every response is
  JSON-RPC 2.0 shaped; a `result` validates against its schema when one exists; an `error` carries an integer `code`;
  no response takes longer than the configured timeout; JVM heap after a forced GC (`debug_` metrics or the Prometheus
  endpoint) stays within 1.5× the warm baseline; no unexpected exception class in the node log (a stack trace with
  `ERROR` level).
- **Alternatives**: Schemathesis (OpenAPI only, not OpenRPC); `rpc-fuzzer` style generic JSON fuzzers (no schema
  oracle); a Scala harness (the generator and oracle are schema plumbing, which Python does in a few hundred lines).

### First S6 results (T043, counts only)

Seed 43 on a throwaway node per profile (S5), at commit `4354c3e54`; RPC 300 s over HTTP and WebSocket, GraphQL
120 s, Engine API 180 s (eth only). Every run: node alive before and after, head advancing.

| Profile | Probe | Cases | Failures | Heap after GC (warm, end) |
|---|---|---|---|---|
| eth | RPC | 17,978 | 707 `error_shape`, 61 `schema`, 11 `hang`, 20 `log_error` | 42 MB, 70 MB |
| eth | GraphQL | 12,840 | none | |
| eth | Engine API | 16,100 | 1,601 `error_shape`, 46,638 `log_error` | |
| etc | RPC | 20,008 | 768 `error_shape`, 89 `schema`, 10 `hang`, 21 `log_error` | 67 MB, 89 MB |
| etc | GraphQL | 12,841 | none | |

A `log_error` counts ERROR lines in the node's log, so one request can add many (a batch of up to 10,000 calls, for
one). The log oracle only matched the node's line format from `ae923b63c` on; runs before it counted none. Findings
are triaged privately (R12).

## R10. devp2p, RLPx, eth, snap and discovery probe (FR-009)

- **Decision**: a Scala harness in a new sbt configuration `Probe` (`src/probe/scala`, like `RpcTest`), built on
  fukuii's own RLPx code (`AuthHandshaker`, `FrameCodec`, `MessageCodec`) and the vendored scalanet discovery codec,
  run with `sbt "Probe / runMain com.chipprbots.ethereum.probe.DevP2PProbe --target ... --seed ... --budget ..."`.
  Cases, each a named, seeded generator:
  - handshake: truncated auth, wrong ECIES MAC, wrong version, oversized auth body, slow-loris (one byte per second);
  - framing: bad frame MAC, header size larger than the frame, zero-length frame, frame over the max size, Snappy
    bomb (small compressed, huge declared length), Snappy with a declared length that does not match;
  - messages after a good Hello/Status: each `eth/68`–`eth/71` and `snap/1` message with truncated RLP, RLP lists
    nested past the limit, counts far above the protocol limits (`GetBlockHeaders` with `maxHeaders` = 2^63,
    `GetByteCodes` with 10^6 hashes), wrong request ids, responses never requested;
  - discovery: discv4 packets with a bad signature, an expired timestamp, an oversized `Neighbours`, an ENR with a
    huge sequence number; discv5 truncated packets.
- **Oracle**: for each case, the node disconnects the probe with the expected reason or ignores the message, scores
  or blacklists the probe peer where the protocol says it should (read from `admin_peers` / blacklist RPC), keeps a
  control peer (a second, well-behaved probe connection) connected, and keeps its head advancing; the liveness and
  heap checks of R9 apply.
- **Rationale**: using the node's own codec gives byte-exact framing with no second RLPx implementation to maintain;
  the mutations are applied to the bytes after encoding, so a codec bug is not hidden by the codec.
- **Alternatives**: go-ethereum's `devp2p` tool (conformance tests, not mutation; already run by Hive `devp2p`); a
  Python RLPx (a second crypto stack to maintain).

### First S7 results (T051, counts only)

Seed 7, 5 minutes per profile, one control peer kept for the whole run, `scripts/probe/devp2p_probe.py`, at staging
`621d38c85`:

- etc: 752 cases in 2 rounds (eth-snap 578, handshake 60, discovery 84, framing 30). Failures: 15 `log_error`, and 3
  outcome mismatches that were expectation errors in the probe, fixed before the eth run. Node alive, head advancing,
  heap after GC 91 MB, then 95 MB.
- eth: 743 cases in 2 rounds (eth-snap 569, handshake 60, discovery 84, framing 30). Failures: 15 `log_error`. Node
  alive, head advancing, heap after GC 39 MB, then 41 MB.

No crash, hang or blacklist failure, and no heap growth past the 1.5x rule. Findings are triaged privately (R12).

## R11. Exposure probe (User Story 4, scenario 4)

- **Decision**: `scripts/probe/exposure.py` takes the node's configured `apis` per transport (read from the config the
  probe started it with) and calls one cheap method of every known namespace on HTTP, WebSocket and IPC, plus
  `POST /graphql` and the Engine API port without a JWT. It reports each namespace that answers without
  authentication and fails when one answers that the configuration did not enable, or when the Engine API answers
  without a valid JWT.
- **Runs against**: both probe profiles, and a third profile that is the shipped default configuration for each
  family (`etc.conf`, `sepolia.conf`), which must expose only the default namespaces on 127.0.0.1.

## R12. Where fuzz findings go (FR-010, constitution VI and VIII)

- **Decision**: the public record of a nightly probe run is counts only: requests sent, cases run, failures by
  oracle (crash, hang, schema, heap, disconnect), node health before and after. Reproducers are not uploaded in
  clear text: a public repository's Actions artifacts can be downloaded by any signed-in GitHub user. The job encrypts
  the reproducer bundle with `age` to the recipients listed in `.github/security/probe-recipients.txt` (public keys
  the maintainer adds) and uploads only the ciphertext; with no recipient listed it uploads nothing but the counts.
  A finding is triaged privately (a GitHub security advisory draft, or a neutral backlog placeholder per
  constitution VIII), fixed through the owning specialist, and its reproducer becomes a deterministic Tier 1 test in
  the fix PR.
- **Alternatives**: plain artifacts (rejected: disclosure); no reproducers at all (rejected: findings would be
  unreproducible across nights with a different seed; the seed alone reproduces only if the node state matches).

## R13. Fuzz budget and placement (SC-005)

- **Decision**: a `probe` job in `nightly.yml`, matrix {etc, eth} × {rpc, devp2p}, 30 minutes of probing each plus
  start-up, on the selected commit's assembly JAR from the `distro` job. Each matrix cell is a suite row
  (`probe-rpc-etc`, …), non-gating for its first two weeks, then gating.
- **Rationale**: four 45-minute jobs in parallel stay inside the nightly's window and GitHub-hosted runner limits;
  longer budgets move to the private gate node (spec assumption).

## R14. SBOM from the build (FR-012)

- **Decision**: `com.github.sbt:sbt-sbom` 0.7.0 (CycloneDX; the maintained successor of `io.github.siculo:sbt-bom`),
  `makeBom` on the root's `Runtime` configuration, run in `release.yml` in place of the hand-written `sbom.json`, and in
  the nightly so every pre-release carries one. The SBOM lists the same artifacts as the dependency submission
  (B-947), since both read the resolved runtime classpath.
- **Alternatives**: Syft over the assembly JAR (works on any artifact but infers coordinates from JAR manifests;
  shaded or relocated classes are missed).

## R15. Image vulnerability scan (FR-012, User Story 5 scenario 3)

- **Decision**: Trivy (`aquasecurity/trivy-action`, pinned by SHA) scans each image the nightly and `release.yml`
  build, before it is tagged, with `--ignore-unfixed --severity CRITICAL` as the failing threshold and the full report
  (HIGH and above) uploaded as SARIF (category `trivy-<image>`) and attached to the release. In the nightly the scan is
  part of the `images` job, so a failing image is not pushed; in `release.yml` a failing scan keeps `latest` off the
  image.
- **Alternatives**: Grype (equivalent; Trivy also scans the JAR inside the image for Java advisories, which overlaps
  usefully with B-947); Docker Scout (needs a Docker account).

## R16. Secret scanning and push protection (FR-011)

- **Decision**: the maintainer's to enable (Settings → Code security). No code. The plan only checks the result:
  quickstart Q9 pushes a dummy token from a throwaway branch after it is on.

## R17. CBOM (FR-014, User Story 5 scenario 4)

- **Decision**: a curated registry in the repository (`security/cbom/crypto-assets.yaml`): one entry per algorithm,
  protocol and key/material type (secp256k1 ECDSA and recovery, Keccak-256, SHA-256, RIPEMD-160, the BLAKE2b F
  function, BN254 and BLS12-381 precompiles, KZG, P-256, ECIES with AES-128-CTR and HMAC-SHA256 for RLPx, the keystore's
  KDFs and cipher, JWT HS256 for the Engine API, the TLS profiles, Ethash, the post-quantum verifiers), each with its
  CycloneDX `cryptoProperties`, the SBOM component (BouncyCastle, jblst, ckzg, the JCA) that implements it, and the code
  that uses it. A script renders it as `cryptographic-asset` components and `dependencies` into the S9 SBOM, so one
  CycloneDX 1.6 document carries both. A drift check (a Semgrep rule set over the main sources plus an import scan for
  the crypto libraries) fails CI when code reaches a cryptographic API or library no entry names.
- **Rationale**: the existing CBOM generators (IBM's sonar-cryptography and CBOMkit) analyse Java and Python source, not
  Scala, and an inferred inventory would miss the consensus primitives fukuii implements itself. A curated registry
  with a drift check stays exact and reviewable, and the quantum security levels in it are the input the
  post-quantum migration (spec 032, watchword) needs.
- **Alternatives**: CBOMkit over the assembly JAR's bytecode (rejected for now: no Scala support, and library-internal
  uses would flood the inventory; revisit if it gains JVM bytecode analysis); a separate CBOM file (rejected: CycloneDX
  1.6 puts cryptographic assets in the same BOM, linked to the components that provide them).
