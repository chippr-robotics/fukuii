# Contract: configuration

## Node (R1): `fukuii.mining.stratum`

The block goes in `conf/base/mining.conf`. It is parsed by a new `StratumConfig` that follows the `MiningConfig`
pattern. `ConfigValidator` checks port clashes (`checkPortClash`) and the bounds below.

```hocon
fukuii.mining.stratum {
  enabled = false                    # FR-013: off by default; true on a non-PoW chain fails startup
  listeners = [
    { interface = "127.0.0.1", port = 8008, dialects = ["ethproxy", "es1"],
      tls { enabled = false, profile = "default", client-auth = "none" } }
    # B-838: a listener may set its own backlog (accept queue), 1 to 65535, default 1024; the kernel caps it at
    # net.core.somaxconn, so a larger value takes effect only where that is raised too
    # S5: a listener may set its own min-share-difficulty, for its sessions only (0 to difficulty.max), e.g.
    # { interface = "127.0.0.1", port = 8009, dialects = ["es1"], min-share-difficulty = 0 }
  ]
  allow-plaintext-public = false     # R-14: required for a non-loopback bind without TLS
  max-connections = 10000
  max-connections-per-ip = 64
  idle-timeout = 120s
  first-request-timeout = 10s        # a connection must log in this long after its accept (TLS handshake included); at most idle-timeout
  quiet-resend = 15s                 # B-818/B-855: a session with an accepted share, quiet this long, is sent its job again, then a fresh one; 0 = off, else 1s to below idle-timeout
  max-line-bytes = 4096

  min-share-difficulty = 0           # S3: share difficulty floor, 0 = none; a listener's own replaces it (S5)
  extranonce-bytes = 2               # es1: 2 or 3; unique among live ES1 sessions (65536 or 16777216 at once);
                                     # with an es1 listener, max-connections must not exceed 2^(8·extranonce-bytes)

  difficulty {                       # expected hashes per share (R-08/R-10)
    initial-ethproxy = 4000000000
    initial-es1      = 8589934592    # 2 NiceHash units
    min = 100000000
    max = 1000000000000000
    target-share-interval = 5s
    retarget-shares = 16
    retarget-time = 60s
  }

  verification {
    mode = "light"                   # "light" | "full-dag" (R-04); "full" is read as "full-dag"; metric label full_dag
    threads = 2                      # dedicated budget; never the import/sync pools
    queue = 4096                     # overflow → error 26 busy
    deadline = 30s                   # B-836: one share's verification; past it the session is answered busy (26). 1s to below idle-timeout
    sibling-rearm = 15s              # S5 (S4's constant made a key): 1s to 10m; see the one-block-per-parent rule
    dag-dir = null                   # full-dag only: where the pool's DAG files are kept; null = <datadir>/pool-dag; never the miner's ethash-dir
    dag-lookahead = 1000             # full-dag only: blocks before an epoch boundary at which the next DAG is generated (0 to 30000)
    dag-retry-backoff = 1m           # full-dag only: wait before a failed DAG is generated again, doubled per failure up to x32 (1s to 1h)
  }

  solo {
    max-coinbases = 64               # per head (R-03)
  }
  pool-coinbase = null               # set only when an R2 rewards service runs; enables mode=pool sessions

  abuse {                            # R-15; on whenever stratum is (S6)
    invalid-ratio = 0.3
    stale-ratio = 0.5                # S6: stale share of all submits; invalid-ratio is of verified submits only
    check-after-shares = 30
    max-requests-per-second = 50     # S6: per session, burst 2x; 3 s over (less 1 per quiet s) closes and strikes
    malformed-limit = 5
    invalid-share-limit = 10         # S3: invalid submits in a row that close a session
    busy-limit = 200                 # S6: busy answers that throttle (never strike)
    authorize-failure-limit = 10     # S6: bad logins (24) that strike an address
    connection-refusal-limit = 100   # S6: refusals at max-connections-per-ip that strike an address
    max-coinbases-per-ip = 8         # S6: distinct logins at once from one address; one more is error 27
    window = 10m                     # S6: the counting window; how long a strike or a throttle lasts
    ban-duration = 30m
    throttle { difficulty-factor = 4, submits-per-minute = 60 }   # S6; the cap is per session, not per address
    whitelist = []                   # CIDRs, e.g. a farm LAN: never banned automatically, still verified
    max-tracked = 100000             # S6: addresses scored and bans held at once
  }

  stats-retention = 1h
  metrics { per-login = false, max-logins = 200 }   # observability.md: opt-in per-login series

  events {
    enabled = true                   # the outbox (FR-022); no consumer is required
    retention-count = 50000000
    retention-age = 7d               # FR-026: ≥ 2× the largest PPLNS window + maturity at expected share rates
    include-remote-addr = false      # FR-027 (R-22)
    status-final-depth = 128
    shares = false                   # B-845: share.* and session.* events; on once a payout consumer reads them
    subscription-buffer = 4096       # events a pool_subscribe stream holds for a slow live reader; past it -32051 lagging (16 to 1000000)
  }

  # FR-068: miners polled over the cgminer API for the TUI's Mining view; ETC only; at most 64. Each entry:
  # { name, address, port = 4028, api = "cgminer", write = false }; name 1-32 of [A-Za-z0-9_-], unique;
  # address an IP literal (no host names); write = true allows the Ops actions (addpool, switchpool, enablepool,
  # disablepool, removepool, restart, point-here, restore)
  managed-miners = []
}
```

The `pool` namespace is enabled through the existing `fukuii.network.rpc.{http,ws,ipc}.apis` lists.

**Abuse policy collateral (S6).** The policy scores and bans an IP address, and an IPv6 address by its /64 (connection
counts too). Every client behind one NAT, or in one /64, shares the throttle and the ban that one of them earns. A TCP
load balancer in front of the node makes every client one address: no proxy protocol is read, so the policy throttles
and bans them all together, and whitelisting the balancer turns automatic bans off for all of them. The throttle's
`submits-per-minute` and `max-requests-per-second` are caps per session, not per address. A whitelisted address is still
held to `max-connections-per-ip`, an IPv6 one by its /64.

**Honest farms (S6).** The invalid and stale ratios strike an address once a `window`, so a farm behind one address
hit by a job lag or a reorg is throttled, never banned, by them. An address still throttled and over a ratio at every
judgement for half a window after that strike is struck again, so persistent abuse still escalates. A stale submit
within 5 s of a new head is not counted. The grace is judged per session (from its own head job); the ratios are counted
per address, over all its sessions. An unknown method (error 20) is never counted as malformed: miners probe for methods on each connect. Where a
job's nonce cap and the throttle both refuse a submit, the busy answer is the nonce cap's and counts toward
`busy-limit`; the throttle's own busy answers never do.

**Worker statistics are unauthenticated.** A login is an address anyone may type, and a worker name is the client's, so
the per-login statistics (`pool_workers`, the opt-in per-login metrics) count whatever any client submits under that
login. They describe the traffic, not the owner of the address.

## Rewards service (R2): `conf/rewards.conf`, run as `fukuii rewards`

```hocon
rewards {
  datadir = ${user.home}"/.fukuii/rewards"
  nodes = [ { name = "stratum-1", rpc = "https://node-1:8546", ws = "wss://node-1:8546", tls-profile = "rewards-client" } ]
  chain = "etc"                      # "etc" | "mordor"
  scheme = "pplns"                   # "pplns" | "pps" | "fpps" | "prop"
  pplns-window-n = 2
  fee = 0.01
  fee-address = "0x…"
  maturity-depth = 120               # Mordor default 32 (R-22)
  reserve-floor-wei = "0"            # PPS/FPPS refuse to accrue below this (FR-036)
  payout {
    threshold-wei = "500000000000000000"
    interval = 1h
    max-in-flight = 16
    signer { type = "local-keystore", address = "0x…", keystore-dir = "…" }   # | { type = "remote", url = …, tls-profile = … }
  }
}
```
