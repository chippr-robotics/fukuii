---
date: 2026-12-14
authors:
  - chippr
categories:
  - Specs
slug: testing-hegota-devnet-0
description: fukuii follows hegota-devnet-0, the first Hegotá devnet, from genesis. This is the plan to test frame transactions, post-quantum keys, key revocation and staking on it.
---

# fukuii is on hegota-devnet-0: how we test it

hegota-devnet-0, the first devnet for Ethereum's Hegotá upgrade, started today. A fukuii node has executed it from
genesis, across the Bogotá fork, to the head. Following a chain shows that a client agrees with blocks other clients
made. It does not show that your own transaction gets in, or that a key you retired stays retired. This post is the plan
for testing that.

<!-- more -->

## Where we are

![The fukuii console on hegota-devnet-0: the peer radar and the list of connected clients](../images/hegota-devnet-0-peers.svg)

The node runs fukuii v0.14.82, with the fix below, and Lighthouse. The console shows it at the head with its peers:
Geth, Besu, Erigon, Reth, ethrex and Nimbus nodes, with Nethermind connected at other times. It has refused no block, and at each check, once
a minute, its block hash, state root and receipts root were the same as the devnet's public RPC. The longer run, 24
hours at the head, has started.

It has already found a bug. At the head, where blocks arrive from the consensus client, `eth_syncing` still reported the
node as syncing, from a block number that had stopped moving. The chain itself was right; the answer about it was not.
The node on the devnet runs the [fix](https://github.com/chippr-robotics/fukuii/pull/2345), and the case now passes.

The chain is a good test on its own. In a sample of one block in five after the fork, 95% of the transactions were
frame transactions (EIP-8141), many of them carrying leanSPHINCS post-quantum proofs.

## The problem

Hegotá changes what an account is. Today an Ethereum account is an elliptic-curve key. With three proposals on this
devnet, that key becomes optional:

- **EIP-8141, frame transactions.** A transaction is a list of *frames*. Some prove a claim, such as "this key signed
  this", one approves the fee, the rest act. The account's code decides which proof is enough.
- **EIP-7851, ECDSA off.** An account can hand control to wallet code and turn its original key off, for good.
- **EIP-8151.** `ecRecover`, the precompile contracts use to check signatures, stops vouching for a key that was
  turned off.

The happy path is the easy half. A client that applies two of the three leaves a retired key that still works
somewhere, and the owner finds out when someone uses it.

## The plan

Each step needs the one before it.

1. **Frame transactions.** A transfer, a leanSPHINCS proof, a transaction with a deadline, an atomic batch that succeeds,
   one that fails and must roll back, and one where another account pays the fee.
2. **Bad frame transactions.** The same transactions with one bit changed in a signature, a changed body, a used nonce, a
   passed deadline. fukuii must refuse each one, for the right reason.
3. **Upgrade an account.** An ordinary account moves to a wallet controlled by a leanSPHINCS key, in one transaction. If
   the wallet's setup fails, the account must be exactly as it was.
4. **Revoke keys.** We then try the old key everywhere it could still work: an ordinary transaction, a frame transaction,
   an EIP-7702 authorization, and a signature given to `ecRecover`. We also rotate the leanSPHINCS key, and check that
   the one rotated out is refused.
5. **Stake and unstake.** Deposits, a partial withdrawal, a consolidation and a full exit, all through the execution layer.
   The protocol makes this one slow: a validator has to be active for about 27 hours before it can leave, and its
   funds take about 27 hours more.

## How we avoid fooling ourselves

- **The test tools are not fukuii.** The script builds and signs transactions with separate libraries, with leanVM for
  leanSPHINCS. Before sending anything, we used them to re-encode and re-hash 5,310 live frame transactions: all of them
  came out identical.
- **fukuii gets every transaction, and had no validators when these tests ran.** If one was mined, fukuii accepted and
  relayed it, and another client included it. Our three validators will let fukuii propose blocks once they activate.
- **Every receipt is compared** with another client's, down to the gas of each frame.

The plan also says what it cannot show. An invalid transaction never reaches a block on a public devnet, so these tests show
that the pool refuses it. Rejecting a bad *block* is the job of the execution-spec-tests fixtures. And fukuii's pool
does not yet accept frame transactions that carry blobs.

## What this changes for you

Nothing to switch on. Bogotá is not scheduled on any chain fukuii ships, and Ethereum Classic is not part of this
devnet. If you work on another client, the script is a plain Python program that talks JSON-RPC, so you can point it at
your own node.

Steps 1 to 4 have had their first run, and every case gave the expected result: the transactions were mined, and the
retired keys were refused in every place we tried them. Three validator deposits are in the beacon chain's queue; the
unstaking tests wait for them to activate. The plan has the status of each case, and we will publish what the rest
finds, including what breaks.

Test plan: [hegota-devnet-0 test plan](../../testing/HEGOTA_DEVNET_0_TEST_PLAN.md) · Spec:
[033 hegota-devnet-0 participation](https://github.com/chippr-robotics/fukuii/blob/main/specs/033-bogota-devnet-3/spec.md)
