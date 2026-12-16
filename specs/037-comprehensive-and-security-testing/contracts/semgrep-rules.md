# Contract: project Semgrep rules (FR-007, research R5)

Every rule lives in `.semgrep/rules/<class>.yml` and has a fixture `.semgrep/tests/<class>.scala`. The fixture marks
each line the rule must match with `// ruleid: <id>` and each near-miss it must not match with `// ok: <id>`.
`semgrep --test .semgrep/` runs in CI before the scan, so a rule that matches nothing, or matches everything, fails the
job.

| Rule id | Severity | Risk class | Owner | Matches (sketch) |
|---------|----------|------------|-------|------------------|
| `fukuii.alloc-from-untrusted-length` | ERROR | Memory exhaustion from peer or RPC input | herald, conduit | An allocation (`new Array[T](n)`, `Array.ofDim`, `Array.fill(n)`, `ByteBuffer.allocate(n)`, `ByteString.fromArray(new Array(n))`) whose size comes from a decoded RLP item, a message field or an RPC parameter, with no `require`/`if`/`min` bound between them. |
| `fukuii.bigint-from-untrusted` | ERROR | CPU or memory exhaustion, overflow | conduit, forge, beacon | `BigInt`/`UInt256` from RPC or wire input reaching `.pow`, `<<`, `.toInt` / `.toLong` without a range check, or used as a collection size or loop bound. |
| `fukuii.unbounded-collect` | WARNING | Memory exhaustion | herald, conduit | `.toList` / `.toVector` / `Seq.fill` / `Iterator.take(n)` where `n` or the source size is peer- or RPC-supplied. |
| `fukuii.secret-in-log` | ERROR | Secret disclosure | prism | A logger call (`log.*`, `logger.*`, `Logger.*`) given a value typed or named as a private key, keystore, password, passphrase, mnemonic or JWT secret, or an interpolation of one. |
| `fukuii.tls-trust-all` | ERROR | TLS bypass | prism, herald | An `X509TrustManager` whose `checkServerTrusted` / `checkClientTrusted` is empty, a `HostnameVerifier` that returns `true`, `setEndpointIdentificationAlgorithm(null)`, or `InsecureTrustManagerFactory`. |
| `fukuii.nosemgrep-needs-reason` | ERROR | Suppression hygiene | prism | A `// nosemgrep` that names no rule, or names one without a reason. A bare one suppresses this rule too, so `run_semgrep.sh` runs it a second time with `--disable-nosem`. |

Rules use Semgrep's taint mode where a source is identifiable, in this order:
- `rlp.decode`, `RLPList` element access, `MessageDecoder` results and message case-class fields from the
  `network/p2p/messages` packages;
- JSON-RPC parameters extracted in `jsonrpc/` codecs.

They fall back to pattern rules where taint cannot see across the codec boundary.

As built (S3): Semgrep's Scala taint mode is intraprocedural and does not follow a `JInt(n)` pattern binding, a
for-comprehension generator or a lambda parameter, and it keeps a `${...}` block of an interpolated string opaque. So
`alloc-from-untrusted-length` and `unbounded-collect` are taint rules whose sources are wire and request fields by name
(`maxHeaders`, `skip`, `responseBytes`, `limit`, `blockCount`, ...); `bigint-from-untrusted` and `secret-in-log` are
pattern rules, with `pattern-regex` for the one-line case, lambda and interpolation forms. Each rule's header comment
says what it does not see.

## Severity and CI behaviour

- On a PR, only findings new against the PR's merge base count (`--baseline-commit`). A new `ERROR` finding fails the
  `SAST (Semgrep)` check; a `WARNING` finding is annotated on the diff.
- On a staging push, the full result goes to code scanning as SARIF, category `semgrep-fukuii`.
- A finding judged a false positive is suppressed in the source with `// nosemgrep: <id> <reason>`. The reason is
  required, and the rule `fukuii.nosemgrep-needs-reason` enforces it.
