# OPS-006: Stratum in the Node, Rewards out of the Node

**Status**: Accepted

**Date**: December 2026

**Deciders**: Chippr Robotics LLC Engineering Team

## Context

Spec 031 lets miners connect to a fukuii node directly, with no pool software between them. Two things were wanted
that pull in opposite directions:

- Miners' work should reach a node with the least delay and the least moving parts. A new head has to become a job on
  every session within a second (SC-003), the block template depends on the coinbase (solo mining needs one per
  address), and a share that meets the network target has to reach block import without a trip through another
  process.
- A pool that pays miners holds money. It needs a ledger, maturity tracking, payout schemes that change with the
  operator's business, and a signing key. A node that signs payouts, or whose consensus-adjacent process shares a
  crash domain and a release cadence with a ledger, widens the blast radius of every defect on either side.

Nothing in the node today pushes heads to mining (`PoWMiningCoordinator` and `eth_getWork` both poll). The reward
rules (`BlockRewardCalculator`) exist in the node and must not be copied.

## Decision

### The stratum server lives in the node

`fukuii.mining.stratum` (off by default; ETC and Mordor PoW only) runs inside the node process:

- the `JobManager` subscribes to the head topic and builds templates through the generator `eth_getWork` uses, so a
  job is built by the code import checks it with (proposer-import parity);
- shares are verified on a dedicated thread budget, and a verified block goes to import in the same process;
- the abuse policy, per-worker statistics and the TLS listener (spec 030) are the node's own.

A stratum proxy in front of the node would add a hop to every job and a second copy of the template. Phase 0 of the
spec measured the polling path a proxy needs (P0-5 in `specs/031-mining-pool-service/phase0-report.md`): 50
`eth_getWork` calls per second cost the node 2.9 ms of CPU per call, p99 5.5 ms, with the shared template.

### The node writes facts; it does not pay

The node never holds a payout key and never computes who is owed what. It records what happened (a session opened, a
share accepted or rejected, a block found, a found block's status) in a durable, ordered event outbox at
`<datadir>/pool-events`, apart from the chain database, and serves it as the `pool` JSON-RPC namespace (`pool_events`
for replay from a position, `pool_subscribe` for a live stream). The contract is versioned (`events-v1`), carries the
chain id and node id, and depends on no broker: a broker, if wanted, is a bridge on the consumer's side.

### Rewards are a separate process

The rewards service (R2, `fukuii rewards`; planned, not yet built) will be the same distribution with its own config,
datadir and ledger store. It consumes the event contract and standard RPC, uses the shared reward calculator rather than a copy, and is the only
place a signer lives. It can be stopped, upgraded or rebuilt without touching the node, and several stratum nodes can
feed one service.

## Consequences

- A node that mines for itself or for rented hash power needs nothing but the stratum block. A pool operator runs a
  second process and gives it a signer; the node has no key to lose.
- The node's blast radius is bounded: the verification pool is separate from import and sync, the outbox is a separate
  RocksDB instance, and an event consumer that is down costs the node only retention (the oldest events are dropped
  after `retention-count` or `retention-age`, and a consumer that asks for one gets `-32050 gap`).
- The events are the interface. Changing them is a version change, not a refactor, and the node cannot know whether a
  consumer is there.
- A public stratum port is new attack surface for a node. It is off by default, refuses a plaintext non-loopback bind
  unless `allow-plaintext-public` is set, is limited by the abuse policy, and the `pool` namespace is sensitive.
- Operators see the service through one set of metrics, the Mining view of the terminal dashboard and the
  `fukuii-stratum` Grafana dashboard, described in [the stratum runbook](../../runbooks/stratum.md).

## Alternatives considered

- **A separate stratum proxy process.** Rejected: the head-to-job latency target, and a second template builder that
  would drift from import's.
- **Payouts in the node.** Rejected: custody inside the consensus-adjacent process.
- **A message broker in the node.** Rejected: a dependency every operator would carry whether or not a consumer
  exists.
- **A separate repository for rewards.** Rejected: it would copy the reward rules or depend on fukuii as a library,
  which has no published artifact.

## References

- Spec 031: `specs/031-mining-pool-service/` (`plan.md` Constitution Check VII, `research.md` R-01, R-03, R-11, R-17)
- [Stratum runbook](../../runbooks/stratum.md)
- [OPS-005: Zero-Trust Listeners](OPS-005-zero-trust-listeners.md)
