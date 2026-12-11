# Contract: Stratum wire protocol (R1)

Transport: TCP, optionally TLS (research R-14). The framing is one JSON object per line (`\n`), with a maximum line
length of 4 KiB. One port serves both dialects; the first message selects the dialect (R-07). Every response echoes
the request `id`. Server notifications have `"id": null`. All hex values are lowercase, and no `0x` prefix is used
unless stated.

## Common errors

Errors are returned as `"error": [code, "message", null]` (ES1) or `"error": {"code": c, "message": m}` (EthProxy).

| Code | Meaning | Session effect |
|---|---|---|
| 20 | Other / internal; an unknown method (never malformed, S6: miners probe) | none; a session sending 100 unknown methods between shares is closed, scored as one malformed request |
| 21 | Job not found / stale | counted stale |
| 22 | Duplicate share | counted, abuse score |
| 23 | Low difficulty share | counted invalid, abuse score |
| 24 | Unauthorized (method before authorize / bad login / a banned login, S6: message `Login banned`, the operator's reason is logged only) | close after 3 |
| 25 | Not subscribed | close after 3 |
| 26 | Busy (verification queue full; a throttled session's submit past its per-minute cap, S6) | throttle (R-04); the throttle's own busy answers do not count toward `busy-limit` |
| 27 | Solo coinbase limit reached, or `abuse.max-coinbases-per-ip` logins from one address (S6) | refuse authorize (R-03) |
| -1 | Malformed request; a line past the session's token bucket (`abuse.max-requests-per-second`, burst twice it; S6: message `Too many requests`, id null, unread) | malformed: abuse score, close past the limit; over the rate in 3 s, less one a quiet second: close and an abuse strike |

## EthProxy dialect

The core-geth getwork shape over a persistent socket.

| Request | Params | Result |
|---|---|---|
| `eth_submitLogin` | `[address, password?]` (`address.worker` or a `worker` field accepted) | `true` |
| `eth_getWork` | `[]` | `[sealHash, seedHash, shareTarget, height]`, each `0x`-hex (the 4th is the core-geth `blockNumber`) |
| `eth_submitWork` | `[nonce, sealHash, mixDigest]` (`0x`-hex, 8/32/32 bytes) | `true` / error |
| `eth_submitHashrate` | `[rate, id]` | `true` (stored as the miner-reported rate; never used for accounting) |

Server push: on a new job, the server sends `{"id":0,"jsonrpc":"2.0","result":[sealHash, seedHash, shareTarget, height]}`
(the de-facto EthProxy push form).

Unlike ES1, `shareTarget` is the session's share target, not the network target. The node recomputes the mix digest
and rejects a mismatch as `invalid`.

## EthereumStratum/1.0.0 dialect (NiceHash)

Reference: NiceHash `EthereumStratum_NiceHash_v1.0.0.txt`.

1. `mining.subscribe ["<agent>", "EthereumStratum/1.0.0"]` →
   `[["mining.notify", "<16-byte hex>", "EthereumStratum/1.0.0"], "<extranonce hex>"]`.
   An unknown protocol version gets error 20 and the connection is closed.
2. `mining.extranonce.subscribe []` → `true`. This enables `mining.set_extranonce`.
3. `mining.authorize ["<address>.<worker>", "<password>"]` → `true`.
   - The password may carry options `d=<difficulty>` and `solo`; other text is ignored.
   - A bad address gets error 24; the solo cap gets error 27.
4. Server: `mining.set_difficulty [D]` before the first job and before any job whose difficulty changed.
   - `D` = diff1Target / shareTarget as a double.
   - diff1Target = `0x00000000ffff` followed by 52 zero hex digits (R-08).
5. Server: `mining.notify ["<jobId>", "<seedHash>", "<headerHash>", <clean>]`. `headerHash` is the seal hash.
6. `mining.submit ["<address>.<worker>", "<jobId>", "<minernonce hex>"]` → `true` / error.
   - The miner nonce is exactly `8 − len(extranonce)` bytes.
   - The full nonce is `extranonce ‖ minernonce`, with the extranonce high-order.
7. Server: `mining.set_extranonce ["<hex>"]`. This applies to the next jobs, and only to sessions that subscribed in
   step 2.

## Guarantees

- A new head reaches every authorized session as a `clean` job within 1 s, p99 (SC-003).
- A new difficulty applies only to jobs issued after it.
- A share is judged against the job and target it was issued with, never against the current ones.
- A share meeting the network target is fully verified before block submission (R-05). It is also counted as an
  ordinary accepted share.
