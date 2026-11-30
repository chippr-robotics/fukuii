# C9a T329: the ETC and Mordor `spiral` history points

**Procedure:** tasks.md T329, forge's procedure of 2026-11-30 (plan.md "C9", "The ETC named points"). **Evidence:**
dev-node collected sources A and B on 2026-11-30 between 03:32 and 03:38 UTC; forge re-checked both points against a
public endpoint on 2026-11-30 at 03:42 UTC (see "forge's re-check"). **Consumers:** T302 writes each hash into the chain
file's `history-cutoffs` block, with the number read from `spiral-block-number` (F-W1); T294 pins number and hash. These
are the only documents in spec 018 that carry an ETC history-point hash.

A point named here is a permanent promise: a datadir pruned to it cannot go back lower, and ETC has no era1 archive.

## Heights

| Chain | Chain id | Fork | fukuii conf | core-geth (`white-b0x/core-geth` master `4720ac33`) |
| --- | --- | --- | --- | --- |
| ETC mainnet | 61 | Spiral | `etc-chain.conf:129` `spiral-block-number = "19250000"` | `params/config_classic.go:102` `EIP3855FBlock: big.NewInt(19_250_000)` |
| Mordor | 63 | Spiral | `mordor-chain.conf:135` `spiral-block-number = "9957000"` | `params/config_mordor.go:86` `EIP3855FBlock: big.NewInt(9_957_000)` |

On both chains the Spiral set (EIP-3651, 3855, 3860, 6049) shares the one block, so "first block kept" is Spiral's first
block.

## Mordor (chain id 63), `spiral`, block 9,957,000

- **number**: 9,957,000 (`0x97ee88`)
- **hash**: `0x159fd662290149137adfc05f6080ba0939e3814c9ee5dbe1eab8761ab4145724`
- **parentHash of n+1** (block 9,957,001): equal to the hash above, on every source.
- **parentHash of n** (block 9,956,999's hash, from forge's re-check only):
  `0x6bd5e9bafe79d2578fee977d59f3c08b36784d8830bd19a147e5d6e19606d540`

| Source | Host | Client and version | Sync mode | Head at query | Query time (UTC) | hash(n) | parentHash(n+1) | keccak(raw header n) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| A | dev-node, `127.0.0.1:8661` | fukuii/v0.12.197-baf68c03 | SNAP plus header chain from genesis, path-live (the EG-9 Mordor gate datadir) | 17,488,374 | 2026-11-30T03:37:05Z | = | = | = hash |
| B | dev-node, `127.0.0.1:8599` | CoreGeth/v1.12.23-stable-96b2afc2 | full sync from public peers (14 peers) | 17,494,180 | 2026-11-30T03:32:04Z | = | = | = hash |

- **Depth**: head − n ≥ 7,530,000 on both sources (rule: ≥ 90,000). Met.
- **Number**: equals `spiral-block-number` and core-geth's `EIP3855FBlock`. Met.
- **keccak**: on both sources, `debug_getRawHeader(9957000)` was hashed outside fukuii (pure-Python Keccak-256, self-tested
  on the empty and `0x00` inputs) and equals the hash byte for byte.
- **Two independent sources agree.** Neither source is a public stand-in. B synced from public peers, not from A.

## ETC mainnet (chain id 61), `spiral`, block 19,250,000

- **number**: 19,250,000 (`0x125bb50`)
- **hash**: `0xf302cfb92fd618dac5c69ba85acc945e55d1df63ad60b02d58e217af2b909a68`
- **parentHash of n+1** (block 19,250,001): equal to the hash above, on every source.
- **parentHash of n** (block 19,249,999's hash, from forge's re-check only):
  `0x2965257c557c9654cd43ddbb96a2ad1e715dc9322631fcdeb8a24598f919c44f`

| Source | Host | Client and version | Sync mode | Head at query | Query time (UTC) | hash(n) | parentHash(n+1) | keccak(raw header n) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| A | dev-node, `127.0.0.1:8662` | fukuii/v0.12.175-c2ae9d55 | SNAP plus header chain from genesis, path-live (EG-12's mainnet datadir, public peers) | 25,808,558 | 2026-11-30T03:37:46Z | = | = | = hash |
| B, **the public stand-in** (the one allowed) | `https://etc.etcdesktop.com` | CoreGeth/hebeblock/v1.12.20-stable-c2fb4412 | public JSON-RPC endpoint (operator's sync mode unknown) | 25,832,634 | 2026-11-30T03:37:46Z | = | = | not served (`debug_getRawHeader` unavailable); see forge's re-check |

- **Depth**: head − n ≥ 6,550,000 on both sources (rule: ≥ 90,000). Met.
- **Number**: equals `spiral-block-number` and core-geth's `EIP3855FBlock`. Met.
- **keccak**: on source A, `debug_getRawHeader(19250000)` was hashed outside fukuii and equals the hash byte for byte
  (the procedure requires it on source A). Source B does not serve raw headers; forge's re-check below recomputes it from
  B's header fields.
- **Two independent sources agree.** Source B is the one public stand-in the procedure allows (step 3); source A is
  fukuii on its own datadir, synced from public peers.

## forge's re-check (2026-11-30)

Independent of dev-node: a script in forge's scratch space fetched blocks n, n+1 and `latest` over JSON-RPC, re-encoded
header n as the 15-field pre-London RLP list (no `baseFeePerGas` or later field is present on either chain at Spiral),
and hashed it with a pure-Python Keccak-256 self-tested against the empty-ommers hash (`keccak(0xc0)`) and the empty trie
root (`keccak(0x80)`).

| Chain | Endpoint | Client | Time (UTC) | hash(n) | keccak(re-encoded header n) | parentHash(n+1) | Head number and hash |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Mordor | `https://rpc.mordor.etccooperative.org` | CoreGeth/v1.12.23-stable-96b2afc2 | 2026-11-30T03:42:53Z | = | = | = | 17,494,231 `0x71cee69aa2293cbd98a41b52fb776966b30cde71f9934b1e57ccd196f76f45f6` |
| ETC | `https://etc.etcdesktop.com` (source B) | CoreGeth/hebeblock/v1.12.20-stable-c2fb4412 | 2026-11-30T03:42:56Z | = | = | = | 25,832,650 `0x2b98db5f74e2c0d553c2c05804ba6761863d3132cde49179f7a606c6648788b1` |

On Mordor this is a third source that agrees. On ETC it is the same host as source B, so it is not a third source; it
closes B's keccak gap by recomputing the hash from B's own header fields.

## Signature

**Signed by forge, 2026-11-30.** Both points: two independent sources agree on number, hash and n+1's parentHash, at depth
far beyond 90,000, at the height both fukuii and core-geth assign to Spiral; the hash is the keccak of the header on
source A, and forge's re-encoding reproduces it on a public endpoint.

Caveats, none of which bears on the hash:

1. **Head hashes.** The procedure (step 5) asks for each source's head number *and hash*; dev-node recorded the numbers
   only. The heads differ by height (A trails B by 5,806 blocks on Mordor and 24,076 on ETC), so "A's head agrees with
   B" is read as "A is on B's chain", which agreement at n and n+1 with millions of blocks on top shows. forge recorded the
   public endpoints' head hashes above. Record A's head hash next time.
2. **The ETC stand-in is a public core-geth RPC endpoint, not a Blockscout explorer** (step 3 names Blockscout as the
   example). It is a stronger stand-in than an explorer, since it serves the header fields that let forge recompute the
   hash, but its operator, sync mode and peers are not known.
3. **Source A versions** are older than staging (v0.12.197 and v0.12.175). The header chain they serve was checked by
   PoW and parent links at import; the keccak recomputation does not depend on the fukuii version.
