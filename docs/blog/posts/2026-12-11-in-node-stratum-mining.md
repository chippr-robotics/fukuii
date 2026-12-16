---
date:
  created: 2026-12-11
  updated: 2026-12-16
authors:
  - chippr
categories:
  - Specs
  - Releases
slug: in-node-stratum-mining
description: Since fukuii 0.15.0, Ethereum Classic miners can connect straight to a fukuii node over stratum, with no pool software in between. What stratum is, why the node is the right place for it, and how to try it today.
---

# Mine Ethereum Classic straight from your node: stratum is built into fukuii

If you mine Ethereum Classic (ETC) with your own hardware, you have needed two things: a node that follows the chain,
and a separate piece of software between that node and your miners. Since fukuii 0.15.0, the node can do that second
job itself. You point your miners at your node, and nothing else sits in between.

<!-- more -->

This post explains what stratum is, why moving it into the node helps, and how to try it today. The
[stratum runbook](../../runbooks/stratum.md) has the full operator detail.

## What stratum is

A mining rig does one thing: it tries billions of guesses per second, looking for one that seals the next block. To
do that it needs to know what to work on, and it needs somewhere to send a good answer.

Stratum is the language miners use for that conversation. The miner connects and logs in. The other side sends it a
job (the block being built right now). Whenever the chain moves on, it sends a fresh job. The miner sends back
"shares": answers that prove it is working, and, now and then, one good enough to become a real block.

Almost all ETC mining hardware speaks stratum. A full node does not, out of the box. So until now something had to
translate.

## How it worked before

Miners who wanted to mine against their own node, rather than a public pool, ran pool software next to it. That
software asked the node for new work on a timer, kept its own database, handed jobs to the miners, checked their shares,
and passed any block they found back to the node.

```mermaid
flowchart LR
    subgraph Before
        M1[Miners] --> P[Pool software] --> D[(Database)]
        P -- asks for work on a timer --> N1[Node]
    end
    subgraph "With fukuii 0.15.0"
        M2[Miners] --> N2[fukuii node]
    end
```

Each extra piece is one more thing to install, update and watch, one more place for work to arrive late, and one more
thing that can fail when it matters.

## Why the node is the right place for it

**Fresher work.** The node is the first to know when a new block arrives. With stratum inside it, the new job goes out
to every connected miner the moment the node has it, instead of waiting for the next time a separate program asks. A
miner working on an old block is wasting electricity, so speed here is money. In our release testing, new work reached
miners within 30 milliseconds in 99 of every 100 cases.

**Fewer moving parts.** No pool software, no database, nothing to keep in step with the node. One program to upgrade,
one log to read.

**Your reward goes straight to you.** Each miner logs in with its own ETC address. When it finds a block, that address
is written into the block, and the network pays the block reward to it directly. The node never holds your coins,
never holds a key, and has no payout step for you to trust.

**Checked before it counts.** The node checks every share a miner sends before counting it, and a block that meets the
network's target is added to the node's own chain at once, then shared with the network. Misbehaving connections are
slowed down, then cut off, then banned for a while, automatically.

**One place to watch it all.** fukuii's terminal dashboard has a Mining view (start the node with `--tui` and press
`0`). It shows connected miners, their hash rate, accepted and rejected shares, and the blocks they found. If you run
Grafana, the project ships a ready-made mining dashboard too.

## Tested on real hardware

Before 0.15.0 went out, the feature passed a release test on Mordor, ETC's test network. It ended with a lab mining rig
(an Etchash ASIC) mining against the node for 9.5 hours without stalling. That test found three problems along the way,
all fixed in the release.

## Who it is for today

Stratum works only on proof-of-work chains, so it is available on **Ethereum Classic and Mordor**. (Ethereum itself no
longer uses mining.) It is **off by default**: a node that does not turn it on behaves exactly as before.

It suits:

- **Solo miners** with one rig or a few, who want to mine against their own node instead of a public pool.
- **Farm operators** who already run a node and want to drop the pool stack beside it.
- **Anyone curious**, who can try it on Mordor first without real money at stake.

Be clear about what solo mining means. Every miner here mines for itself: you are paid only when your own hardware
finds a block, and then you get the whole reward. With a small amount of hash power that can take a long time.
A pool smooths that out by splitting rewards among many miners. fukuii does not do that part yet (see "What is next").

## Try it today

1. **Install fukuii 0.15.0** from the [release page](https://github.com/chippr-robotics/fukuii/releases/tag/v0.15.0) or
   the package for your system. The [quick start](../../getting-started/quickstart.md) covers each option.
2. **Let the node sync** to ETC, or to Mordor if you want to practise first.
3. **Turn stratum on** with a small configuration file, say `stratum.conf`. Replace `192.0.2.10` with your node
   machine's address on your network:

    ```hocon
    include classpath("conf/etc.conf")   # or conf/mordor.conf

    fukuii.mining.stratum {
      enabled = true
      # Most mining hardware cannot use an encrypted connection.
      # Allow plain connections only on a network you control.
      allow-plaintext-public = true
      listeners = [
        { interface = "192.0.2.10", port = 8008, dialects = ["ethproxy", "es1"] }
      ]
    }
    ```

4. **Start the node with that file**: `fukuii -Dconfig.file=/path/to/stratum.conf --tui`.
5. **Point your miner at the node.** In the miner's pool settings, use `stratum+tcp://192.0.2.10:8008` as the URL and
   your own ETC address as the user name (add `.rig1` to name the rig). The password is not used.
6. **Watch it work** in the Mining view (press `0`). Within a minute you should see the miner and its first accepted
   shares.

A few things to know:

- If the miner runs on the same machine as the node, `enabled = true` is all step 3 needs: by default the node
  listens on `127.0.0.1:8008`, which only that machine can reach.
- To accept miners across the internet, use an encrypted (TLS) listener instead of plain connections. The runbook
  explains how.
- Some ASICs will not work on Mordor until you raise their share difficulty, because Mordor is much easier to mine than
  ETC. The runbook covers that too.

## Where to go deeper

- [Stratum runbook](../../runbooks/stratum.md): every setting, sizing a farm, TLS, failover between two nodes,
  monitoring and troubleshooting.
- [Node configuration](../../runbooks/node-configuration.md#custom-configuration-files): how your own configuration
  file fits together with the defaults.
- [The Mining view](../../architecture/console-ui.md#mining-view-stratum) in the terminal dashboard.
- [OPS-006](../../adr/operations/OPS-006-stratum-in-node-rewards-out.md): why stratum lives in the node and payouts
  stay out of it.

## What is next

- **Pool payouts.** The node records what every miner does but pays nobody. A separate rewards service, which will
  split rewards among miners the way a pool does, is planned and not built yet. Keeping it outside the node means the
  node never has to hold a key that can spend money.
- **NiceHash.** The node speaks NiceHash's version of stratum (EthereumStratum/1.0.0), and our tests cover it, but we
  have not yet run it against a live NiceHash rental, so we do not call it supported.
- **Stratum V2**, the newer version of the protocol, is in our plans but not started.

Spec: [031 mining-pool-service](https://github.com/chippr-robotics/fukuii/blob/main/specs/031-mining-pool-service/spec.md)
