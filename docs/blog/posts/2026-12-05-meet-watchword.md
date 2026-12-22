---
date: 2026-12-05
authors:
  - chippr
categories:
  - Releases
slug: meet-watchword
description: watchword, the newest fukuii agent, owns post-quantum signatures and frame transactions on both Ethereum and Ethereum Classic, the standards they follow and the test vectors that check them.
---

# Meet watchword, who checks the proof

fukuii is built with a crew of specialist AI agents. The newest is **watchword**. In a Roman camp, the night's watchword
went from the tribune down the line on a small tablet, and the tablet came back to show that every post had seen it.
That is the job here: a transaction proves who authorised it, every client agrees on what counts as proof, and fukuii
agrees with the others byte for byte.

<!-- more -->

!!! note "Update, 2026-12-22: the numbers and the devnet named here have moved"
    This post is from 2026-12-05, before any frame-transaction code was written. Three things it says have changed.

    - **The signature is smaller.** Rule 4 gives a leanSPHINCS signature as 7,740 bytes, which was the EIP's figure
      then. At the revision fukuii pins today (EIP-8141 at `2a8d5a46`, lean-sphincs at `e03316d`) it is 5,646 bytes
      under a 36-byte public key, and the built-in verifier costs 21,200 gas. hegota-devnet-1 moves the scheme again,
      to 6,772 bytes. Read any figure for this scheme together with the revision it belongs to.
    - **The first target was hegota-devnet-0.** `bogota-devnet-3` was never launched; ethPandaOps folded it into
      hegota-devnet-0, and a fukuii node followed that network from genesis to the head. See
      [Testing hegota-devnet-0](2026-12-14-testing-hegota-devnet-0.md). Each devnet now has its own branch and image:
      [One branch and one image per devnet](2026-12-18-devnet-branches-and-images.md).
    - **The code and the matrix exist.** Frame transactions, leanSPHINCS verification and ECDSA retirement are in the
      client, dormant: no shipped chain sets `bogota-timestamp`. The conformance matrix is
      [Frame transactions](../../specifications/FRAME-TRANSACTIONS.md).

    What has not changed: fukuii verifies post-quantum signatures and does not sign with them, ML-DSA and Falcon are
    not implemented, and neither fork has a date.

## Who watchword is

watchword works where two kinds of failure meet. A consensus bug forks the chain, and everyone sees it at once. A
cryptography bug lets someone spend what is not theirs, and nobody sees it until they do. So watchword is careful in a
specific way: it cites the exact text it follows, and it does not trust a verifier until it has watched it reject bad
input.

## What it owns

- **Frame transactions (EIP-8141).** A new transaction type, `0x06`, built from a list of *frames*: calls that
  validate the transaction, approve who pays for gas, and then execute. An account becomes an address with code, and
  its code decides what a valid signature is. That is the route off the elliptic-curve keys every account uses today.
- **Post-quantum signature verification:** leanSPHINCS, the hash-based scheme EIP-8141 verifies natively, and the
  proposed precompiles for ML-DSA (NIST FIPS 204) and Falcon.
- **Retiring ECDSA, account by account:** the proposals that let an owner move an existing address to a
  post-quantum key.
- **The EIPs that extend frames**, and post-quantum keys in fukuii's key tools.
- **The conformance matrix:** one row per section of the specification, with the test that covers it and the clients
  it was checked against.

## Two chains, one implementation

Frame transactions are coming to both networks fukuii runs. On Ethereum, EIP-8141 is *Scheduled for Inclusion* in
the Hegotá upgrade (Bogotá on the execution layer). On Ethereum Classic, a draft ECIP, "Frame Transactions and a
Post-Quantum Account Path" (ECIPs PR #592), proposes a Frames fork that carries EIP-8141 in the version Ethereum
activates, with an ETC profile: no blobs, a base fee of zero, and ECDSA retirement that each account opts into, never
a network-wide switch-off.

fukuii's plan, spec 032, writes EIP-8141 once and reaches it from either chain's fork. The groundwork is merged: an
ETC fork can now activate at a block number or a timestamp, the Amsterdam rules EIP-8141 depends on can be switched
on one at a time for ETC, and Ethereum's `bogota-timestamp` exists, unset on every shipped chain. The frame
transaction itself is the next slice. watchword joins before that code is written.

## The rules it lives by

1. **Pin the target.** Every EIP in this area is a Draft. EIP-8141 alone has had more than 80 commits since it was
   written in January 2026. watchword works against one EIP commit, the test fixtures built from it, and the devnet that
   runs it, all three together. The first target is `bogota-devnet-3`.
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
6. **One implementation, behind each chain's fork.** The ETC profile is the only place the chains differ, and every
   difference cites the ECIP.
7. **Byte-exact with the other clients.** Transaction hashes, receipts and state roots match the test fixtures and
   two other clients on the same input. A mismatch is never settled against one client alone.

## Who it works with

watchword does not touch consensus alone. On Ethereum it reviews with beacon, which owns the fork wiring and the rest of
Ethereum consensus. On Ethereum Classic it reviews with forge, which owns the Frames activation, the block header and
proof of work. herald takes the network messages, conduit the JSON-RPC types, marshal the CI gates that run the
fixtures and Hive, eye the test tiers, and wraith the compile errors.

## What you will see

- **Nothing to switch on yet.** No shipped chain configuration activates Bogotá or the ETC Frames fork, and neither
  fork has a date. The frame-transaction code will be dormant until one does.
- **A conformance matrix in the docs** once the first frame-transaction code lands, so anyone can see which parts of
  the specification fukuii covers and how each was checked.
- **A Bogotá devnet next to the other clients.** Following `bogota-devnet` for a day with every block's hash and state
  root matching is the bar fukuii's plan sets before it calls frame transactions compatible.

Spec: [032 ETC fork activation, Bastion, Olympia Zero and the Frames / Hegotá path](https://github.com/chippr-robotics/fukuii/blob/main/specs/032-etc-fork-activation-bastion-zero-frames/spec.md)
