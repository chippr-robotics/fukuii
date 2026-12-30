# Post-quantum at the network layer: where EVM clients are, and fukuii's options

Research note, 2026-12-22. Backlog: B-1122. fukuii at `staging` c0ce0ae8b. A dated record: the code and the upstream
drafts it describes will move, and this page is not kept in step with them.

**Outcome (maintainer, 2026-12-22):** the Docker images run the latest LTS JDK (B-1132). See
[Decisions taken](#decisions-taken).

Marks: **[read]** = read in source or in the spec by the note's author. **[agent]** = reported by the herald agent as
read, and not re-checked. **[search]** = a web search summary only; the page itself was not opened (ethresear.ch and
the GitHub pages of other repositories could not be reached when the note was written).

## Summary

1. No execution-layer post-quantum network spec is adopted. There is a draft: a QUIC transport with post-quantum TLS,
   written to replace RLPx, in `ethereum/network-specs` PR #340.
2. The direction upstream is replacement of RLPx, with discovery following onto the same QUIC platform. Nobody is
   proposing to patch a KEM into the RLPx handshake.
3. The hard problem is identity, not encryption. A 300-byte ENR and a 1280-byte discovery packet cannot carry any
   standard post-quantum signature.
4. fukuii can do one useful thing alone: hybrid key exchange on its own TLS listeners. The JDK already supports it in
   25.0.5, and when this was written the Docker images ran a JDK that does not (26.0.2.1; corrected by B-1132).

## What a quantum computer touches in fukuii's network code

| Item | Where | Primitive | Risk |
|---|---|---|---|
| Node key, node ID | `nodebuilder/NodeBuilder.scala:104` | long-lived secp256k1, public in the enode and ENR | impersonation |
| RLPx auth/ack | `network/rlpx/AuthHandshaker.scala:85,156,206` | ECIES to the recipient's static key | recorded traffic |
| RLPx session keys | `AuthHandshaker.scala:246-263` | ephemeral ECDH, keccak256 | recorded traffic |
| RLPx frames | `network/rlpx/FrameCodec.scala:44-55` | AES-256-CTR, keccak MAC | none practical |
| discv4 packets | `scalanet-discovery/.../v4/Packet.scala:107-125` | cleartext, ECDSA-signed | impersonation |
| discv5 handshake | `.../v5/Session.scala:89,118,146` | ECDH, HKDF, ECDSA proof | both, little data |
| ENR, DNS tree root | `EthereumNodeRecord.scala:82,132`, `network/discovery/Eip1459.scala:91` | secp256k1 signature | forgery |
| TLS listeners (spec 030) | `tls/TlsContexts.scala:125-139` | JSSE defaults, no named groups set | recorded traffic unless hybrid |
| Engine API JWT | `consensus/engine/JwtAuthenticator.scala` | HS256, 32 random bytes | none practical |

All rows [agent]; the TLS row and the Docker base images [read]. The peer allowlist is checked against the
RLPx-authenticated key (`RLPxConnectionHandler.scala:606`), so it is exactly as strong as secp256k1.

## What it is worth to an attacker

Ranked, most to least:

1. **Recorded RPC and admin TLS.** It can carry `personal_*` passwords and keys. Cheapest to fix.
2. **Recorded RLPx on a private or consortium chain.** The chain data is the secret there.
3. **Impersonating a trusted peer on a private chain.** A static or allowlisted node's key is derived from its public
   ID, offline, ahead of time. The allowlist then admits the attacker.
4. **Eclipse on a public chain** through forged ENRs, DNS lists or node IDs. Block validation still holds, and by then
   every account key is broken, which is the larger problem.
5. **Decrypting public-chain RLPx.** Little: the data is public. What leaks is who first sent a transaction.

Node keys are public for years, so "the attacker needs the machine at attack time" is no comfort: the key is broken
beforehand.

## Upstream

- **`ethereum/devp2p` is now `ethereum/network-specs`.** On master, the RLPx, discv4, discv5, ENR and DNS specs have
  no post-quantum text [agent].
- **PR #340, `transport/quic.md`** (commit 2d81aca, 2026-12-08) [read]: QUIC with mutual TLS; `X25519MLKEM768` must be
  supported; the certificate's key is an ML-DSA-44 node key; ALPN `ethp2p/1`; ENR exchanged in the handshake. During
  transition the secp256k1 "v4" identity stays and the ENR carries a certificate hash (`qh`). Later the node ID becomes
  a hash of the ML-DSA key. The ENR format is "TBD".
- **P2P networking call, 2026-12-16** (`ethereum/pm` transcript, auto-transcribed) [agent]: the geth side calls the
  draft "very early" and says the execution layer's protocol has to be replaced; discovery should move to the same QUIC
  platform; "ENR signatures are no longer possible". No decision, fork or date.
- **network-specs issue #294, "Post-quantum ENR/discv5"**, and two ethresear.ch threads ("Identifying nodes with
  post-quantum keys", "Inventory of PQ P2P Migrations in the Consensus Layer") [search]. Not read. The inventory is
  reported to say the consensus layer also has no adopted profile, and that libp2p proposes a dedicated ML-DSA host key.
- **Other clients**, default branches, grep only [agent]: go-ethereum, reth, Besu, core-geth have nothing at this
  layer; Nethermind's matches are account-level; Erigon has one unrelated TODO. Branches and issues were not searched.
- **Ethereum Classic:** nothing found. PR #340 is Ethereum-driven.
- **Outside Ethereum** [search]: QuantumCoin ships a rewritten RLPx (X25519 + ML-KEM-768, Ed25519 + ML-DSA-44);
  XDC and CometBFT have open proposals for a default-off hybrid handshake. None is a devp2p standard.

## Constraints any design meets

| Limit | Source | Consequence |
|---|---|---|
| ENR 300 bytes | `discovery/enr.md` [read] | no standard PQ signature fits (ML-DSA-44 is 2,420 bytes) |
| Discovery packet 1280 bytes | `discv4.md`, `discv5-wire.md` [agent] | an ML-KEM-768 key (1,184) barely fits; a signature does not |
| DNS record 512 bytes | `dnsdisc.md` [agent] | a PQ tree root needs a new record layout |
| RLPx handshake 2048 bytes | geth `p2p/rlpx/rlpx.go`, `RLPxConnectionHandler.scala:584` [agent] | an ML-KEM-768 key or ciphertext fits; ML-DSA does not |

RLPx peers must ignore unknown `auth-vsn` values and extra list elements (EIP-8), so a hybrid KEM could ride as an
extra field that old peers skip. That is an inference: no such proposal was found.

## JDK and TLS

- CI builds on Temurin 25. OpenJDK 25.0.5 has the ML-KEM hybrid groups; 25 through 25.0.4 do not [agent].
- On Ubuntu's OpenJDK 25.0.5.1, `X25519MLKEM768` is first in the default group list and a TLS 1.3 handshake
  offering only that group succeeded. That was a plain JSSE test, not a fukuii listener [agent].
- The Docker images ran `eclipse-temurin:26.0.2.1` when this was written [read]: a grouped Dependabot update had
  moved them off the 25 LTS on 2026-12-17, and the 0.16.0 images shipped that way. OpenJDK 26.0.2.1 has no ML-KEM
  group; 27 does [agent, from source tags, not run]. So those images negotiate classical key exchange.
- Checked on the images themselves, 2026-12-22 [read]: the JVM in `eclipse-temurin:25.0.5.1_2` lists
  `X25519MLKEM768` first among its default TLS groups; the JVM in `eclipse-temurin:26.0.2.1_1` does not have it.
- JSSE has no ML-DSA signature scheme in 25.0.5 or 27 [agent]: certificates stay RSA or EC.

## Options

| | Option | Cost | Interop | Protects |
|---|---|---|---|---|
| A | Say accurately where things stand | very small | none | nothing; sets expectations |
| B | Hybrid TLS on fukuii's listeners: ship a JDK with ML-KEM, test that the group negotiates, document it | small | classical clients still connect | recorded RPC, admin, Engine, stratum traffic |
| C | Runbook for private networks: WireGuard with a pre-shared key under RLPx | docs only | works with any client | recorded peer traffic; peer access if the tunnel is mandatory |
| D | A pre-shared-key mode inside RLPx | medium, plus review | fukuii-only | recorded traffic and peer authentication |
| E | Hybrid ML-KEM in RLPx through EIP-8 extra fields | medium; needs upstream agreement | compatible, helps only between upgraded peers | recorded traffic |
| F | Implement PR #340 when it is stable | large | the planned standard | both |
| G | fukuii's own PQ ENR or discovery signatures | large | breaks the network | little |

## Recommendation

1. **A now.** The public explainer said "unchanged", which is true and incomplete. Add: Ethereum has a draft
   replacement transport and no adopted spec; nothing comparable exists for ETC. (Done on the website's post-quantum
   page, 2026-12-22.)
2. **B next.** It is the only item fukuii controls alone, and it covers the highest-ranked risk.
3. **C** as a runbook section for consortium operators.
4. **Watch F.** `static-nodes.json`, trusted peers and the allowlist are keyed by the 64-byte secp256k1 ID, which the
   draft eventually replaces. That is the part of fukuii's configuration surface a new identity scheme breaks.

Do not build D or G. Do not build E unless geth and Besu take it up; upstream is heading for replacement. Do not
build a QUIC transport against a draft whose ENR format is "TBD".

A network handshake is a coordination game: a hybrid mode protects a link only when both ends run it, so a client
with fukuii's share of peers gains almost nothing by moving first on RLPx, and gains fully by moving first on links
where it is both ends or the only server (B, C).

## Decisions taken

Maintainer, 2026-12-22:

- **The Docker images use the latest LTS JVM.** That is JDK 25: B-1132 returns the images to
  `eclipse-temurin:25.0.5.1_2` and keeps Dependabot from moving them to a non-LTS major again
  ([ADR INF-007](../adr/infrastructure/INF-007-jdk-25-baseline.md), decision 5). Whether a fukuii listener on that
  image negotiates `X25519MLKEM768` is still to be tested (B-1127).

Follow-ups from the recommendation: hybrid TLS on the listeners (B-1127), the WireGuard runbook (B-1123), watching
PR #340 and issue #294 (B-1124).

## Open questions

1. Hybrid TLS: available by default, or a setting that requires it.
2. Is there a consortium user for whom C is not enough? That is the only case for D.
3. ETC: follow PR #340 there too, or wait for what Besu and Nethermind ship on ETC.
4. Comment upstream on #340 or #294 about JVM implementability (the JDK is believed to have no public QUIC server
   API; unchecked). Someone has to read #294 first; it was not read for this note.

## Not reached

leanroadmap, strawmap, ethresear.ch, ethereum-magicians, GitHub issues and PR discussion of other repositories, and
client branches other than the default.
