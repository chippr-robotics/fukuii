---
date: 2026-12-05
authors:
  - chippr
categories:
  - Releases
slug: meet-tessera
description: tessera, the newest fukuii agent, owns post-quantum signatures and frame transactions, the standards they follow and the test vectors that check them.
---

# Meet tessera, who checks the watchword

fukuii is built with a crew of specialist AI agents. The newest is **tessera**. In a Roman camp, the tessera was a
small tablet that carried the night's watchword from the tribune down the line, and it came back to show that every
post had seen it. That is the job here: a transaction proves who authorised it, every client agrees on what counts
as proof, and fukuii agrees with the others byte for byte.

<!-- more -->

## Who tessera is

tessera works where two kinds of failure meet. A consensus bug forks the chain, and everyone sees it at once. A
cryptography bug lets someone spend what is not theirs, and nobody sees it until they do. So tessera is careful in a
specific way: it cites the exact text it follows, and it does not trust a verifier until it has watched it reject bad
input.

## What it owns

- **Frame transactions (EIP-8141).** A new transaction type, `0x06`, built from a list of *frames*: calls that
  validate the transaction, approve who pays for gas, and then execute. An account becomes an address with code, and
  its code decides what a valid signature is. That is the route off the elliptic-curve keys every Ethereum account
  uses today.
- **The EIPs that extend frames:** keyed and expiring nonces, recent roots, signature aggregation in the mempool,
  authenticator contracts, and the proof-wrapper network messages.
- **Post-quantum signature verification:** leanSPHINCS, the hash-based scheme EIP-8141 verifies natively, and the
  proposed precompiles for ML-DSA (NIST FIPS 204) and Falcon.
- **Post-quantum keys** in fukuii's keystore and key tools.
- **The conformance matrix:** one row per section of the specification, with the test that covers it and the client it
  was checked against.

## The rules it lives by

1. **Pin the text.** Every EIP in this area is a Draft, and EIP-8141 alone has had more than 80 commits since it was
   written in January 2026, changing its frame modes, verifiers and gas rules. tessera cites each EIP at a specific commit, and treats a citation without one
   as a finding.
2. **Vectors before code.** No verifier lands without known-answer tests from the standard's source, and without
   *negative* ones: a signature one byte too long or too short, a non-canonical encoding, a valid signature over the
   wrong message or under the wrong key. A verifier that accepts any of these is a critical finding.
3. **One encoding, or reject.** Every key and signature has exactly one valid byte form. fukuii rejects the others; it
   does not quietly fix them.
4. **Charge, then verify.** Post-quantum signatures are large (a leanSPHINCS signature is 7,740 bytes) and slower to
   check than ECDSA. Gas is charged before the expensive work, so a transaction from a peer cannot make the node verify
   without a bound.
5. **No home-made cryptography where a vetted implementation exists.** Where none exists yet, the code is ported from
   the reference the EIP names and tested against it.
6. **Ethereum only, behind the fork.** Frame transactions are part of Ethereum's Hegotá upgrade. Ethereum Classic does
   not schedule them, and none of this code reaches an ETC path unless an ECIP adopts it.
7. **Byte-exact with the other clients.** Transaction hashes, receipts and state roots match go-ethereum and one other
   client on the same input.

## Why it exists

Frame transactions are the one change on the Ethereum roadmap built to carry post-quantum signatures, and they are
coming: EIP-8141 is listed as *Scheduled for Inclusion* in the Hegotá upgrade (EIP-8081). Around it sit twelve Draft
EIPs that build on it, several competing proposals for post-quantum transaction formats and precompiles, and the NIST
standards they rest on. All of it is moving at once, and the reference clients are tracking it on devnet branches.

None of fukuii's existing agents owned this. beacon owns Ethereum consensus as a whole, from fork scheduling to the
Engine API. Frame transactions need someone who reads the cryptography standards closely, holds the test vectors,
and keeps track of which Draft says what this week. fukuii has the foundation from the Amsterdam work: the gas and
calldata rules EIP-8141 depends on are already implemented. tessera joins before the frame-transaction code is
written, so that the code starts from vectors and a pinned specification.

## Who it works with

tessera never works alone on consensus. For any frame-transaction or post-quantum change it gives its impact
analysis together with beacon, which owns the fork wiring and the rest of Ethereum consensus, and both review the
diff. herald takes the network messages, conduit the JSON-RPC types, eye runs the test tiers, and wraith fixes
compile errors. If an ETC proposal ever adopts frames, forge joins.

## What you will see

- **Nothing to switch on yet.** fukuii has no frame-transaction code today. When it arrives, it stays off by default
  and behind the Hegotá fork until that fork is scheduled.
- **A conformance matrix in the docs** once the first implementation lands, so anyone can see which parts of the
  specification fukuii covers and how each was checked.
- **Reviews that name their sources:** the EIP commit, the vectors, and the reference client each result was compared
  with.
