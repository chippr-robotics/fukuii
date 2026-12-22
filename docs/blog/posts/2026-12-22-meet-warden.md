---
date: 2026-12-22
authors:
  - chippr
categories:
  - Releases
slug: meet-warden
description: warden, the newest fukuii agent, owns the transaction pool on Ethereum and Ethereum Classic, from what gets in to what is given back when it leaves.
---

# Welcome aboard, warden, keeper of the pool

fukuii is built with a crew of specialist AI agents. The newest is **warden**. A warden keeps the gate: who comes in, how
long they stay, and what they left at the desk, so that it can be handed back when they go. The gate here is the
transaction pool, where transactions wait for a block.

<!-- more -->

## Who warden is

warden counts. The pool is where strangers' data meets the node's memory and CPU. So warden asks two questions of every
transaction: what did we take when it arrived, and who gives it back when it leaves?

## What it owns

- **Admission:** which transactions the pool takes, from JSON-RPC and from peers, and why it refuses the rest.
- **Replacement, eviction and ageing:** the price bump a replacement must pay, and what goes first when the pool is full.
- **Blob sidecars** (ETH): the large data that travels with a blob transaction, and the memory budget it lives in.
- **Peer flood control,** and what the pool does when the chain's head moves.
- **The queue for frame transactions** (EIP-8141). That code is dormant: no shipped chain activates the type.

It covers both chain families, and the rules differ: ETC takes fewer of go-ethereum's pool rules.

## The rules it lives by

1. **Everything taken is given back, on every way out.** A transaction can be mined, replaced, aged out, evicted or
   removed. Before the pool holds something new for it, warden lists every exit.
2. **A limit on everything a peer can grow.** Every map, queue and retry has a bound and a deadline.
3. **Verify what you will serve or build with.** A check is skipped only for the very bytes already checked.
4. **Cheapest check first.** Signatures, proofs and simulations run only after every cheaper check that could refuse
   the transaction.
5. **Say why it was refused, and remember only what stays true.** "Malformed" is permanent. "The pool is full" is not.
6. **No state is not permission.** If the node cannot read the state a rule needs, the transaction does not slip through.
7. **Local and peer transactions differ on purpose.** One you submit to your own node does not age out, and if it
   leaves the pool unmined, the log says so.

## Why it exists

The pool has been one of the busiest parts of the code: 71 of the 125 commits to its directory since October 2025
landed this December (merges excluded). beacon reviewed its Ethereum rules, herald its network messages, watchword its frame
transactions. Nobody owned the pool's own state, and one mistake kept coming back: something was taken at the gate and
not released on every way out.

- **Sidecars that never left.** During SNAP sync the pool rejected every peer transaction, because it had no state to
  check them against. The blob sidecars that came with them were stored first and never removed. A Sepolia node held
  2.6 GB of them and ran out of memory about every 10 hours. Since 0.10.0 a sidecar is kept only while its transaction
  is pooled, under a 256 MiB default budget, and a node ignores peers' transactions until it is synced (#1522).
- **A nonce that stayed blocked.** The pool keeps a mark for each sender: the next nonce after the highest it holds. The
  mark came down only when a block included the sender's transaction. If one aged out or was evicted instead, a peer's
  transaction at that nonce was dropped until a block spent the nonce. This arrived during the 0.14.x patch series and
  was fixed before 0.15.0 (B-895).
- **A slot that might not come back.** Peers' frame transactions are evaluated one at a time by default, and a slot was
  freed only when its result returned. In rare failures, such as running out of memory at the wrong moment, it would
  not, and all peer evaluation would stop. A job now has a 30-second limit (B-892). This is the dormant code above:
  no shipped chain runs it.

A fourth episode is behind rule 3. In one case, a blob sidecar delivered again for a transaction already in the pool
could be stored unverified, then served to peers and to the payload build. That was
[GHSA-h8p4-7v37-4vc7](https://github.com/chippr-robotics/fukuii/security/advisories/GHSA-h8p4-7v37-4vc7), on ETH, first
fixed in 0.14.80 and included in 0.15.0.

All four were fixed before warden arrived.

## Who it works with

warden decides pool policy, not what a valid block is. When a rule applies to both, forge joins for ETC and beacon for
ETH. watchword says what EIP-8141 means, herald carries the messages, and conduit answers the RPC calls.

The same change named owners for other areas:

- **conduit** takes the [in-node stratum server](2026-12-11-in-node-stratum-mining.md) and the admin listener.
- **beacon** and **forge** take the chain registry, each for its own chain family.
- **prism** reviews node wiring and the fork notices.
- **marshal** takes the harness for the nightly hostile-input probes.

## What you will see

- **Nothing to configure.** warden's arrival changes no default and no pool rule.
- **Pool changes reviewed exit by exit,** with the reference client named: go-ethereum for ETH, core-geth for ETC.
- **One owner for pool reports.** If a transaction is stuck, lost or wrongly refused, open an issue with its hash, the
  chain and the fukuii version.

warden has not changed the pool yet. Welcome aboard.
