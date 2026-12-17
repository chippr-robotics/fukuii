---
date: 2026-12-16
authors:
  - chippr
categories:
  - Specs
slug: testing-and-security-pipeline
description: fukuii's pull-request checks were slow and its slow suites went unread. Now one nightly judges every slow suite and sends hostile input to running ETC and ETH nodes.
---

# How fukuii tests itself: faster pull requests, one nightly verdict, hostile input every night

A pull request into fukuii's staging branch used to wait 40 to 95 minutes for its checks. The slow suites ran weekly,
on the wrong branch, and failed for weeks unread. Nothing sent hostile input to a running node. The changes that
landed on staging on 16 December rebuild the pipeline: fast checks on every pull request, one nightly verdict over
everything slow, and probes that treat the node the way a stranger on the internet would.

<!-- more -->

## The problem

A node takes connections from anyone, often serves a public JSON-RPC, and trusts its consensus client. A defect there
can cost an operator funds or a sync, or split the network. Taking stock (spec 037), we found:

- **Slow pull requests.** Every check ran in one job, one after another: 40 to 95 minutes, and 52 for a change to
  documentation only.
- **A release per merge.** Each push to staging bumped the patch version and published a release.
- **Unread slow suites.** The nightly ran weekly and, as a scheduled run, built `main`, not staging. Its comprehensive
  suite (Tier 3) had failed every week since at least 8 November. Results were spread over seven workflows.
- **Invisible dependencies.** GitHub's dependency graph held no Java (Maven) package, so no advisory against Netty,
  Pekko, RocksDB or Bouncy Castle reached us.
- **No static analysis of Scala.** CodeQL read the repository's two Java files and none of the Scala.
- **A hand-written SBOM**, with an empty component list, and no image scan.
- **Conformance only.** Hive checks correct behaviour; nothing sent the node malformed input on purpose.

## What we built

```mermaid
flowchart LR
    S[Staging commit] --> B[Build: zip, JAR, SBOM and CBOM]
    T --> I[Images: build, scan, push]
    S --> T[Tier 3, ethereum/tests]
    S --> Q[scapegoat]
    B --> P[Probes: ETC and ETH, RPC and devp2p]
    B --> R[Nightly pre-release]
    I --> R
    T --> R
    T --> V[One verdict]
    Q --> V
    P --> V
    R --> V
```

### Pull requests: side by side, and only what a change needs

The main test tier (Tier 1) runs as four parallel shards beside one build job; the build refuses to load if a test
unit is in no shard. The long differential suites run only when a pull request touches the code they test, and a
documentation-only change passes without building. No test was removed. On the code pull requests merged on
16 December, the checks took about 13 to 25 minutes.

### A real nightly, and one verdict

A merge to staging no longer cuts a release; releases are started by hand. The nightly runs daily at 03:30 UTC on the
newest staging commit, and skips a night when staging has not moved. It publishes a pre-release,
`nightly-YYYYMMDD-<sha7>`, and the `nightly` and `nightly-YYYYMMDD` images. On the same commit it runs Tier 3, the
ethereum/tests corpora with the full differential suites, a code-quality count and the probes below.

A reviewed file, `.github/nightly-suites.yml`, lists every slow suite and every exclusion with its reason. A final job
writes one table for the night, naming the suites red two nights running. The two Tier 3 failures were in the tests,
not the node; both are fixed.

### Dependencies: seen, and reviewed on every pull request

Each push to staging and `main` submits every module's resolved dependencies to GitHub, so advisory alerts now cover
the node's Java libraries. A dependency review fails a pull request that adds a library with
a known high or critical advisory in runtime scope; an accepted advisory needs a reason and an expiry date. Dependabot
proposes weekly updates for the GitHub Actions and Docker base images. Secret scanning and push protection are on.

The first review also led to library upgrades on staging; the release notes of the next release list them.

### Static analysis written for a node

CodeQL cannot read Scala, so Scala pull requests now run Semgrep, pinned, hash-checked and offline, with only the
project's own rules. Each rule targets a mistake a hostile peer or RPC caller could reach:

- a size or count chosen by a peer or caller that reaches an allocation or a collection without a bound;
- a JSON integer narrowed to a smaller type without a range check;
- a key, password, mnemonic or JWT secret in a log line;
- TLS certificate or hostname checks switched off.

Each rule is tested against code it must flag and code it must not. On a pull request only new findings count, and a
deliberate exception must name its rule and a reason. The staging baseline is zero findings.

scapegoat, a Scala code-quality checker, runs nightly on the node and its bytes, crypto and RLP modules, counted
against a budget that may only go down.

### SBOM, image scan and a cryptography bill of materials

The software bill of materials (SBOM) is now generated from the build: a CycloneDX file of every library the
distribution ships, with hashes and licences, on every release and nightly. Each container image is scanned with
Trivy, pinned by digest, before it is pushed. The nightly does not push an image with a critical vulnerability that has
a fix. A release in that state still publishes its version tag, but `latest` stays on the previous image.

The same file is a cryptography bill of materials (CBOM): 40 entries, 26 algorithms, 9 protocols and 5 key or material
types, each with its primitive, curve or parameter set, its classical and NIST post-quantum security levels, and the
library that implements it. A post-quantum migration starts from that inventory: it shows which assets a quantum
computer would break (every elliptic-curve and pairing asset, from secp256k1 signatures to BLS12-381 and KZG) and which
only lose margin (hashes, AES). We expect CBOMs to matter across the industry soon. The list is curated, because the
generators we found do not read Scala, and a check fails any pull request whose code reaches a cryptographic API the
list does not name.

### Hostile input against a running node

Each night, four 30-minute probe jobs run against a throwaway node built from that night's JAR, two per chain family:

- **ETC**: a private proof-of-work chain with every ETC fork through Spiral active from block 0, mined with real Ethash
  validation.
- **ETH**: a private post-merge chain with every fork through Amsterdam active from genesis, driven by a minimal
  consensus client over the Engine API. It is a test chain; Amsterdam is not scheduled on Ethereum mainnet.

What they send:

- **JSON-RPC, WebSocket, GraphQL and the Engine API.** Valid calls come from the pinned execution-apis OpenRPC document
  (`v1.0.0-beta.7`), fukuii's own methods and the GraphQL schema, then are mutated: oversized numbers, malformed hex,
  wrong types, huge and deeply nested values, batches. The Engine API, ETH only, also gets bad tokens. The node must
  answer in the JSON-RPC 2.0 shape, stay alive, keep its heap within 1.5 times a warm baseline, and log no new errors.
- **devp2p.** The probe builds packets with the node's own codecs and corrupts the bytes after encoding, so a codec bug
  cannot hide itself: the RLPx handshake and framing, `eth` and `snap` messages, discv4 and discv5 packets. A
  well-behaved control peer must stay connected throughout.
- **Exposure.** One harmless call per namespace on HTTP, WebSocket and IPC, GraphQL, and the Engine API with no token,
  a foreign one and an expired one, while reading every socket the process holds. A second run starts the node on its
  shipped ETC and Sepolia defaults and checks that nothing but the peering port, 30303, listens beyond localhost
  (with UPnP off for that run).

Every run is seeded: the same seed on the same commit sends the same bytes. The public result of a night is counts
only, in the nightly's summary on GitHub Actions. Anyone signed in to GitHub can download a public repository's
workflow artifacts, so reproducers are encrypted with `age` to public keys the maintainers list, or withheld and
replayed from the seed when no key is listed. A finding is triaged privately, fixed, and disclosed after the fix is
released, and its reproducer becomes a unit test in the fix.

## What changes for you

Everything above is on staging and in the nightly. No tagged release carries it yet: v0.15.7 was cut just before.

- **Releases and nightlies.** A merge to staging no longer produces a release. `:nightly` now follows staging daily
  instead of `main` weekly. It is a development build, not a release.
- **Check what you run.** Each release and nightly carries `fukuii-sbom-<version>.json`. To list its cryptographic
  assets and their post-quantum levels:

    ```bash
    jq -r '.components[] | select(.type == "cryptographic-asset")
           | [.name, .cryptoProperties.assetType,
              (.cryptoProperties.algorithmProperties.nistQuantumSecurityLevel // "-")] | @tsv' \
       fukuii-sbom-<version>.json
    ```

- **Image scans.** Full releases attach `fukuii-image-scan-<version>.txt`, Trivy's high and critical report.
- **Upgraded libraries** reach operators with the next release.

## What is next

- **A nightly now publishes only when Tier 3 passes** (B-944). The gate went in once the first nightly of staging
  showed Tier 3 green; a red Tier 3 leaves the previous nightly in place.
- The Semgrep check, scapegoat and the probe jobs report without blocking for their first two weeks, then gate.
- A suite red two nights running will open a backlog item on its own, once the token it needs exists.

How the tiers, the nightly and probe findings are handled is on the
[testing and security methodology](../../testing/TESTING_AND_SECURITY_METHODOLOGY.md) page. CI details are in
[CI/CD](../../development/ci-cd.md), the CBOM format in [Cryptography bill of materials](../../development/cbom.md).

Spec: [037 comprehensive, security and protocol testing](https://github.com/chippr-robotics/fukuii/blob/main/specs/037-comprehensive-and-security-testing/spec.md)
