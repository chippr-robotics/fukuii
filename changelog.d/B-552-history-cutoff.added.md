- **History cutoff on a fresh datadir: `fukuii.history.chain` (B-552, spec 018 C9a PR3).** A new `history.conf` key
  says which block bodies and receipts a node keeps: `none` (the default on every chain, as go-ethereum's `all`), a
  named point of the chain file (`merge`, `prague` or `osaka` on ETH mainnet and Sepolia, `prague` or `osaka` on Hoodi,
  each go-ethereum's block and hash; go-ethereum's `postmerge`, `postprague`, `postosaka` and `all` are accepted), a
  custom `"<number>:<hash>"`, or `pivot` on a datadir with a recorded SNAP hand-off. The policy is checked before
  anything starts: a mode the chain has no point for, a malformed point, a datadir that keeps less than asked, a
  canonical block at the cutoff with another hash, and `pivot` with no pivot to take refuse the start with one line.
  With a cutoff the backfill still downloads and checks every header from genesis (the header at the cutoff against the
  configured hash), but asks for and stores no body or receipt below it; its cursors never go below it. JSON-RPC answers
  `4444 pruned history unavailable` for block contents below the cutoff, whether still stored or not (block, receipt,
  transaction-by-block, uncle and raw methods, `debug_traceBlock*`, `trace_block`, `eth_getLogs` and the other range
  methods from below it, `eth_feeHistory` with reward percentiles), answers headers at every height, `null` for a
  transaction or receipt by hash, resolves `earliest` to the cutoff, and reports `max(cutoff, earliest held)` in
  `eth_capabilities`; GraphQL does the same with `extensions.errorCode`, and `engine_getPayloadBodiesBy*` answer
  `null` there. Peers asking for bodies or receipts below the cutoff are answered as go-ethereum answers for pruned
  history. `engine_newPayload` for a block this node already has below the cutoff answers SYNCING or ACCEPTED without
  executing or storing it again. Nothing is deleted yet: a datadir that holds history below a new cutoff keeps the rows
  (answered 4444) until the prune lands. ETC and Mordor `spiral` points follow in the next C9a PR.
  - GraphQL errors now carry their `extensions` (`classification`, `errorCode`, `errorMessage`): sangria hands its
    user-facing errors to a handler GraphQLService did not set, so every error lost them.
  - GraphQL root `logs` refuses a range longer than 1,024 blocks with `-32602 exceed maximum block range 1024`
    (go-ethereum's wording for its range limit) instead of answering the first 1,024 blocks without a word.
