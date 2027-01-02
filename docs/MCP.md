# Fukuii MCP Server

Fukuii has a [Model Context Protocol](https://modelcontextprotocol.io) server inside the node: an AI assistant or an
agent that speaks MCP connects to a running node, reads its state and its chain, and gets guided prompts for common
checks. There is no second process to install. It serves tools, resources and prompts, over HTTP and over the node's IPC
socket.

| | |
|---|---|
| Endpoint | `http://localhost:8546/mcp` (the JSON-RPC HTTP port, path `/mcp`), or the IPC socket for stdio clients |
| Transport | Streamable HTTP, stateless, JSON answers; newline-delimited JSON on the IPC socket |
| Protocol revisions | `2026-07-28` (stateless), `2025-11-25`, `2025-06-18`, `2025-03-26`, `2024-11-05` |
| Off by default | add `mcp` to the transport's `apis` |

## Enable it

HTTP serves `eth`, `net`, `web3` and `fukuii` by default. Add `mcp`:

```hocon
fukuii.network.rpc {
  http.apis = "eth,net,web3,fukuii,mcp"
}
```

or on the command line:

```bash
fukuii -Dfukuii.network.rpc.http.apis=eth,net,web3,fukuii,mcp
```

`ws.apis` and `ipc.apis` work the same way, and `fukuii.network.rpc.apis` sets one list for every transport. The MCP tools
answer from the node's own state: they do not need `personal`, `debug` or `admin`.

Check it with any HTTP client:

```bash
curl -s http://localhost:8546/mcp -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"mcp_node_status"}}'
```

A 404 from `/mcp` means that the listener does not serve `mcp`.

## Connect a client

[Connect an AI agent to your node](for-node-operators/connect-an-agent.md) has the steps for Claude Code, Claude
Desktop, Codex, Cursor and VS Code, a node on another host, and what to do when it does not work. In short:

**Claude Code**

```bash
claude mcp add --transport http fukuii http://localhost:8546/mcp
```

**A client configured with a JSON file and that speaks HTTP** (the key names differ a little between clients):

```json
{
  "mcpServers": {
    "fukuii": { "type": "http", "url": "http://localhost:8546/mcp" }
  }
}
```

**A client that only starts a command (stdio).** The IPC socket carries one JSON message a line, which is what MCP's stdio
transport is, so a command that joins the two is enough. Enable the socket with `mcp`:

```hocon
fukuii.network.rpc.ipc {
  enabled = true
  apis = "mcp"
}
```

```json
{
  "mcpServers": {
    "fukuii": {
      "command": "socat",
      "args": ["-", "UNIX-CONNECT:/path/to/datadir/fukuii.ipc"]
    }
  }
}
```

The socket is readable and writable only by the user the node runs as. Setting `ipc.apis` replaces the socket's default
namespaces: list the others you use beside `mcp`.

**A node on another host.** Prefer an SSH tunnel to the loopback listener (`ssh -L 8546:localhost:8546 host`). To serve it
over the network, use TLS with client certificates; see [Security](#security).

## Tools

`tools/list` returns the tools of the node's chain, each with its input schema and annotations. On Ethereum chains the
proof-of-work tools are not listed, and calling one is an unknown tool.

| Tool | Arguments | What it answers |
|---|---|---|
| `mcp_node_status` | | `healthy` or what needs attention, with the thresholds; sync state and progress, best block and its age, the [safe and finalized blocks](#what-is-settled), connected peers; on a mining node the next epoch and about when it begins. Start here |
| `mcp_node_info` | | Version, build, network, consensus, chain id; start time and uptime, Java, heap, memory of the process and the host, disk space, sizes of the database and the DAG files, crypto libraries; each RPC listener's address, TLS, state and namespaces (less if `mcp` is served beyond loopback) |
| `mcp_recent_logs` | `level`: `warn` (default) or `error`; `logger`; `limit`: 1 to 50, default 20 | The newest WARN and ERROR log lines since the start, repeats counted, secrets redacted |
| `mcp_chain_activity` | `blocks`: 1 to 1000, default 200 | Reorganisations since the start; ommers and block time in recent blocks; how fast the head advances; the time and gas per second of the last import and of the last 50 |
| `mcp_mining_status` | `blocks`: 1 to 1000, default 100 | Whether and by whom the node mines, hash rate, coinbase and its share of recent blocks, the current and next epoch with their DAGs. On Ethereum: that there is no mining, and when the consensus client last called |
| `mcp_sync_status` | | While syncing: current, target and remaining blocks, speed, state nodes during SNAP. Synced: the best block and its age. Stopped: the reason. On proof of stake also the [safe and finalized blocks](#what-is-settled) |
| `mcp_peer_list` | | The connected peers, with address, direction, client, eth protocol, SNAP support and head; those still being dialled; the limits; why connections closed or failed in the last minutes; discovery and the P2P address |
| `mcp_blockchain_info` | | Best block number, hash and time, total difficulty, genesis hash |
| `get_chain_config` | | Chain and network ids, the limits on code and init code in force at the best block; on ETC the monetary policy |
| `get_fork_schedule` | | Every fork by block (ETC) or time (ETH), active or pending, when an active one began, and what each changed; forks not scheduled |
| `get_block` | `block`: number, `0x` number, hash, `latest` (default), `earliest`, or on proof of stake `safe` or `finalized`; or `time`, a [moment](#the-block-at-a-moment); `transactions`; `limit`: 1 to 200, default 50; `offset`; or a [range](#many-blocks-at-once) with `from_block`, `to_block`, `limit` | The header, the [fees that were burnt, withdrawals and requests](#what-is-settled), and on request its transactions, a line each: index, hash, from, to, type, status, gas used, fee. Of a range: a short row a block, and totals |
| `get_transaction` | `hash`; `input`: show the input, 8 KB at a time; `input_offset`: from which byte on; `access_list`: list its keys, all frames and more authorizations | A mined transaction: block, type, sender, recipient or created contract, value, nonce, gas limit, intrinsic gas and gas used, effective gas price, fee paid and [where it went](#fees-of-a-transaction), access list, [authorizations and whether each applied](#frame-transactions-and-delegations), [frames](#frame-transactions-and-delegations), status, why it failed, log count and token activity; or that it waits in this node's pool |
| `get_account` | `address` | Balance, nonce and whether it has code or is a [delegation](#frame-transactions-and-delegations), at the best block |
| `get_gas_price` | | Suggested gas price and tip, the next base fee or that the chain has none, blob gas on Ethereum, how full recent blocks were |
| `get_txpool` | `address`, `limit`: 0 to 100, default 20 | How many transactions wait and at what prices; the best paying ones, or one sender's |
| `get_logs` | `address`, `event`, `indexed`, `from_block`, `to_block`, `before_log`, `limit`: 1 to 200, default 25 | Event logs, newest first, decoded where the event's declaration is given |
| `find_transactions` | `type`: 0 to 4 or 6, or its name; `status`: `success`, `failed` or `frame_failed`; `action`: `create_contract`, `delegate`, `set_delegate` or `deadline`; `from`: the sender's address; `sponsored`: `true` for a fee another account paid; `from_block` (default 100 blocks), `to_block`, `before_index`, `limit`: 1 to 100, default 25 | The mined transactions of a type, a status, an [action](#frame-transactions-and-delegations), a sender, a fee another account paid, or several of these: how many there are, and a line each, newest first. At least one of the five is needed |
| `call_contract` | `to`, `function`, `args`, `data`, `from`, `value`, `block` | What a contract's function returns, decoded. Nothing is sent |
| `estimate_gas` | as `call_contract` | The gas a transfer or call needs, and its cost |
| `check_chain_links` | `depth`: 1 to 1000, default 20 | Whether recent canonical blocks are all present and linked |
| `convert_units` | `value`, `from_unit`, `to_unit` | Exact conversion between wei, gwei and whole coins |

ETC and Mordor only:

| Tool | What it answers or does |
|---|---|
| `get_etc_emission` | ECIP-1017 era, block reward, and when the next era starts |
| `stratum_status` | `pool_status`, plus the workers' hashrate estimate and the quiet re-send and fresh-job counters |
| `stratum_workers` | `pool_workers`; arguments `login`, `limit`, `offset` as the RPC takes them |
| `stratum_found_blocks` | `pool_foundBlocks`; arguments `fromHeight`, `limit` |
| `stratum_bans` | `pool_bans`; arguments `limit`, `offset` |
| `stratum_miners` | The managed miners as their last poll found them, with active pool and point-here record |
| `stratum_miner` | One managed miner (`name`): pools, devices, temperatures, fans, point-here record |
| `stratum_miner_point_here` | Write: point miner `name` at this node's plaintext `ethproxy` listener as `<coinbase>.<name>` (`expect_url`, `expect_user`: its active pool as `stratum_miner` showed it). It takes no URL or user: for another pool, use the TUI's `miner` action |
| `stratum_miner_restore` | Write: switch `name` back to the pool point-here recorded, and remove this node's pool where point-here added it |
| `stratum_miner_restart` | Write: restart `name`'s cgminer |
| `stratum_miner_enable_pool`, `stratum_miner_disable_pool` | Write: enable or disable pool `pool` of `name` (`expect_url`, `expect_user`: that pool as shown) |

`check_chain_links` finds a damaged or incomplete chain. A reorganisation leaves the canonical chain consistent:
`mcp_chain_activity` has those.

Every tool is read-only except the five miner writes, which are refused unless you opt in (below). No tool signs or sends
a transaction.

### What the operator tools keep, and where they stop

- **Log lines.** The node keeps in memory the newest 200 distinct WARN lines and 200 distinct ERROR lines, from its start
  on. Lines of one logger that differ only in their numbers are one line with a count, and its text is the last one's. An
  exception is shown by its class; stack traces are not. The shipped log level is `ERROR` (`logging.logs-level`), at which
  most warnings are never logged: the tool says so.
- **Redaction.** It takes out too much rather than too little, before a line is kept. Of a URL the scheme, host and port
  stay; of a file's path, its last part. What follows a name such as `password`, `token`, `secret` or `Authorization`
  goes, and so do a JWT, 12 or more words in a row such as a mnemonic's, 32 or more hex digits (so hashes and ids; an
  address with its `0x` stays) and any long run of mixed letters and digits. The rest is cut to 400 characters. This works
  by shape: it cannot know a secret that looks like an ordinary word.
- **Only where `mcp` is served.** A node on which no enabled transport serves `mcp`, and no client certificate can be
  granted it, keeps no log lines and no reorganisations.
- **Reorganisations.** The newest 50 since the start, in memory. Import tells of at most
  `sync.max-queued-block-number-behind` blocks of an old branch, so a deeper one is shown as "at least". The head's
  advance is sampled every 10 s for an hour. The node keeps no timing of the parts of an import (execution, state,
  storage), so gas per second is that of whole imports, and low for blocks with little gas. Blocks a consensus client
  hands over the Engine API are not timed.
- **Mining.** Hash rates are what miners report (`eth_submitHashrate`) or, for stratum, an estimate from shares. The
  tool knows of the built-in miner's DAG only, and that miner keeps one epoch's; a DAG the stratum service makes to
  check shares is not shown, but its file is counted in `mcp_node_info`.
- **Peers.** Closed connections by reason cover the last one to two minutes, failed dials the current minute.
- **A failed transaction.** The node stores no reason for a failure, so `get_transaction` runs the transaction again on
  the state it ran on, after the block's transactions before it, all as block import ran them, and says what ended it:
  out of gas, a revert with its reason, a new contract's address that is taken, or an invalid operation. It names the
  last call inside it that failed, and whether the transaction passed that call's revert on; where not, that call need
  not be why. `debug_traceTransaction` can show another end before Amsterdam and on Ethereum Classic, since it settles
  no gas between a block's transactions. One replay runs at a time and stops itself after 10 s, the wait for its turn to
  read the state included; the caller waits 11 s at most. None runs that would spend more than 100 million gas, the block's transactions before it
  included. A second caller meanwhile is told to ask again. Where the state is no longer held (a node that is not an
  archive goes back 1,024 blocks at most), the role serves no traces, or the replay does not end with the receipt's
  status and gas, the tool says so, and only whether the transaction used all its gas and what the intrinsic gas left of
  it (from Amsterdam more is charged before any code runs, so that is not said).
- **Token activity.** See [below](#token-activity).
- **Access list and input.** `get_transaction` shows five entries and authorizations and how many more there are.
  `access_list` shows up to 200 entries and keys together, and up to 30 authorizations. Of the input it shows 132 bytes;
  `input` shows 8,192 at a time, and `input_offset` the next ones. The two are asked for in two calls.
- **The verdict.** `mcp_node_status` calls a node healthy where sync has not stopped, its best block is at most 300 s
  old and at most 10 blocks behind the median of the heads its peers claim (neither is asked while it syncs), it has at
  least 3 peers and 20 GiB of free disk, and logged no ERROR line in the last hour. Three things are noted and leave it
  healthy: fewer peers than the configured minimum, an address hosts on the internet cannot dial or no listener, and
  WARN lines. ERROR lines that say an archive cannot follow its chain (`[STATE-HOLD]`, `[STATE-ESCALATION]`) are not
  judged by themselves: the hold is, while it is on, and once it has ended a note says so. A node that is no archive does
  not record whether that lasts, and there they count. Lines that differ only in their numbers count once. What could not be read is listed as not checked.
- **Address.** The socket's bind address and the address told to peers are shown apart. The second is judged by its
  range alone (loopback, local network, `fc00::/7`, and `100.64.0.0/10` behind a provider's NAT): nothing is probed.
- **Blacklist.** `mcp_peer_list` shows how many addresses were put on it in the last one to two minutes, and how many
  are on it now. Entries expire, so the second can be the smaller.

### Reading contracts and logs

A caller names a function or an event, and the node does the ABI work: the selector, the arguments, the answer.

```json
{
  "name": "call_contract",
  "arguments": {
    "to": "0x...",
    "function": "balanceOf(address)(uint256)",
    "args": ["0x..."]
  }
}
```

- `function` is the name, the argument types, then what it returns; a Solidity declaration works too. Without what it
  returns the answer is raw hex. All ABI types but fixed-point numbers are supported, with tuples written in parentheses.
- Give large numbers as decimal strings, `bytes` as `0x` hex, arrays and tuples as JSON arrays. `data` takes ready call
  data in place of `function` and `args`.
- The answer shows the call data (cut after 1 KB). A revert is an error with its reason, in quotes and marked as the
  contract's words (300 characters at most), or, where it gives none, the first 196 bytes of its data.
- For logs, give the event as Solidity declares it, with `indexed`:
  `Transfer(address indexed from, address indexed to, uint256 value)`. `indexed` takes values for those parameters in
  order, `"*"` (or JSON's `null`) for any. An event's 32-byte topic hash works too, without decoding.

A node that sets `filter.max-block-range` below 249, or `filter.max-logs`, applies them to `get_logs` too, which reads
up to 250 blocks at a time: a call that meets one is refused.

Limits: a call runs with the node's `eth_call` gas cap. One `get_logs` call covers at most 10,000 blocks, 100 when it
names neither a contract nor an event, and by default the last 1,000. It reads back from the newest block, stops once it
has `limit` logs, a full answer or after about 8 s, and says what to call next (`to_block`, `before_log`) for the rest. A call or an
estimate that takes over 15 s is given up.

These tools answer as the JSON-RPC methods they stand for do (`eth_call`, `eth_getLogs`, `txpool_*`), so a node whose role
does not serve the method refuses the tool. They need only `mcp`: granting it grants these reads, also on a listener that
does not serve `eth` or `txpool`.

A call, an estimate and an account are answered at one block, named in the answer by number and hash: `latest` is looked
up first and the call then run on that very block. `earliest` is block 0. Without `from`, the caller is the zero address.

An argument a tool does not take is refused, not ignored. A block or transaction the node does not have is an ordinary
answer that says so; a tool that cannot answer returns an [error](#errors-an-agent-can-act-on).

### What is settled

On proof of stake, `mcp_node_status` and `mcp_sync_status` tell the safe and the finalized block (number, hash, how far
behind the head) and how long ago the consensus client last spoke; `get_block` takes `safe` and `finalized`. The node
keeps neither over a restart: until the consensus client names them again they are "not known". On proof of work there is
none, and the tools say so.

`get_block` also tells:

- **Burnt fees**: the base fee times the gas the transactions paid for, and the blob fees. From Amsterdam on that gas is
  not the header's gas used (EIP-7778, EIP-8037), so it is read from the receipts; without them the sum is "unknown". On
  Ethereum Classic nothing is burnt: a block without a base fee pays its miner everything, and a base fee goes to the
  treasury (ECIP-1111).
- **Withdrawals**: how many, the total, and the first 16.
- **Consensus layer requests** (EIP-7685): whether there were any, and their hash. The node does not store the list.

### Many blocks at once

`get_block` with `from_block` or `to_block` in place of `block` lists a range, newest first, so that a question about many
blocks (the busiest, the emptiest, how fees or fullness moved, the time between blocks) is one call.

```json
{ "name": "get_block", "arguments": { "from_block": "1000", "to_block": "1999", "limit": 20 } }
```

- **A row** has the number, time, seconds since the parent block, transaction count, gas used, gas limit and percent used,
  and where the block has them the base fee and blob gas. It is read from the header and the body: no receipt is read,
  nothing is run. Gas used is the header's figure; from Amsterdam on it is not the sum of what the receipts say was paid
  (EIP-7778, EIP-8037).
- **Totals** cover every block that was read, also those without a row: the transactions and empty blocks, and the most
  and fewest transactions, the highest and lowest gas used and base fee, and the longest and shortest time between a
  block and its parent, each with how many blocks have that value and the numbers of up to 5 of them; where all have
  the same value it is told once, as `all`. `totals` names the
  blocks it covers; `fromBlock` and `toBlock` beside it name those the rows speak for.
- **Range and pages:** `from_block` and `to_block` take what `block` takes. `to_block` is the best block by default, and
  `from_block` is `limit` blocks up to it (`limit`: 1 to 200, default 50). So `{"to_block": "latest"}` lists the latest
  50. One call reads at most 1,000 blocks and for 8 s. After a reorganisation between two pages the later one shows the
  chain as it is then.
- **Two ways on:** `next` continues the rows, `unread` continues the totals; each has the arguments of its call. `unread`
  is there where blocks of the range were not read: add the totals of the calls that follow it to these. The totals of a
  call that follows `next` count blocks again that the totals before it have, so do not add those.
- **What is not here:** blocks without a header have no row and are in no total, and are named. A block with its header
  but without its body (after a history cutoff) keeps the header's figures; its transactions are unknown and counted in
  no total, and `heldFromBlock` says where the history begins.
- `block`, `time`, `offset` and `transactions` are of one block, and are refused with a range. A range counts as one of
  the two reads over ranges that run at once (`find_transactions` is the other kind); one more is refused as `BUSY`. A
  reorganisation during the read is `BUSY` too.

### The block at a moment

`get_block` with `time` in place of `block` answers "what happened around 14:00?": the last block made at or before that
moment, how many seconds before, and the next block with its number and time. With the numbers, `get_logs` reads a span.

- `time` is Unix seconds, or ISO 8601 with a zone: `2026-12-29T14:00:00Z`, `2026-12-29T15:00+01:00`. A time without a
  zone is refused, and so is one in milliseconds.
- **After the best block, or still to come:** the best block, and a note. On a node that is behind, the block of that
  moment is a later one.
- **Before the genesis:** `found` is false, with the genesis block's time. The genesis of Ethereum Classic and of
  Ethereum carries the time 0, so a moment before their first block of July 2015 is answered with block 0 and a note.
- **Headers that are not here:** `found` is false, with a block held before the moment and one after it, each beside
  missing headers. A moment that is exactly a held block's time is answered with that block. Where there are several
  holes, some blocks between the two may be here. After a SNAP sync or a checkpoint start, a node lacks headers above
  the genesis until it has fetched them, if it does. A history cutoff takes bodies and receipts away, not headers.
- **A reorganisation during the search:** the answer is checked at its end (the next block names the found one as its
  parent, and is still canonical) and the search made anew, three times at most; then the tool says `BUSY`.
- The search halves the chain: about 30 reads for one of 25 million blocks, 400 at most.

### Frame transactions and delegations

A frame transaction (type 6, EIP-8141) has no recipient of its own. `get_transaction` lists its frames in order: mode,
target, gas used of its limit, status, logs, and why one failed. It names the payer and the frame that approved the
payment; the receipt has the payer alone, so the frame is told by the flags and targets. Where a frame failed it says what
stayed: a failed frame undoes itself, one of an atomic batch the whole batch, also frames whose receipts say success. The
first 16 frames are shown, and up to 16 later ones that did not succeed; `access_list` shows all. Each reason stands once,
at its frame, shortened: to 300 characters, and to less where more than 20 frames failed.

`get_account` says whether an account's code is a delegation, and to whom: by EIP-7702 the account's key still counts, by
EIP-7851 it is disabled, and `ecrecover` no longer gives the address (EIP-8151).

`get_transaction` says of each authorization (EIP-7702) whether it applied, and why not. That is found by running the
transaction again, within the limits of a failed transaction's lookup and 4 s at most; else it is "not known". For a
transaction that failed the two lookups share 10 s.

`find_transactions` reads at most 1,000 blocks a call and for 8 s, and says how to go on: its `next` has all the
arguments of the call for the rest of the range. Blocks this node holds no transactions or receipts of are counted, not
skipped in silence. Every answer has the number of matches (`matches`), also of those it does not list, with the blocks
that were counted: the count is `exact` where the whole range was read and nothing was missing, and else a lower bound,
with how many blocks this node does not hold and from which block on it does. An answer to `next` counts from where it
goes on, on the chain as it is then: after a reorg between two pages a transaction can be missing or stand twice. So a question of how many needs one call for up to 1,000 blocks, if
they are read within the 8 s. Two reads over ranges of blocks run at once (these searches, and the
lists of [many blocks](#many-blocks-at-once)); one more is refused as `BUSY`. So are filters that no
transaction can meet together, such as `type` `legacy` with `status` `frame_failed`, as `INVALID_INPUT`.

Its `action` names what a transaction asks for: `create_contract`, a transaction that is itself a creation (contracts that
other contracts or frames make are not found); `delegate`, an EIP-7702 authorization; `set_delegate`, a frame that
delegates its sender's account and ends its key's use (EIP-7851), but only where the sender had no code: where it had, the
same frame is an ordinary call to itself, and the transaction does not tell which; `deadline`, a frame that has the transaction expire. It is read
from the transaction, so it does not say that the action took effect. `status` `failed` includes a frame transaction of
which only a part failed, and each line says how many frames did; `frame_failed` finds only frame transactions with a
failed frame.

`from` finds what one address sent. The sender of a frame transaction is the one it names, not the account that paid its
fee.

Only a frame transaction can have its fee paid by another account than its sender. `find_transactions` and `get_block`
name that account at the transaction, and say in one line that the sender paid every other fee; `structuredContent` has
the payer of each frame transaction. `sponsored=true` finds only those another account paid for. An answer without a
match says that the whole range was searched, or which blocks were not read or are not held.

### Fees of a transaction

In a block with a base fee, `get_transaction` splits the fee paid: base fee, priority fee and whom it went to, and the
fee for blobs. The parts add up to the fee. On Ethereum the base fee and the blob fee are burnt. Ethereum Classic burns
nothing: its base fee goes to the chain's treasury where one is set (ECIP-1111), and is 0 under the rules this version
has. Before a chain has a base fee, nothing is added.

A transaction pays at least a floor for its calldata (EIP-7623, EIP-7976 from Amsterdam, EIP-8141 for frames). Where that
is why the gas used is more than the intrinsic gas and what ran, `Calldata Floor` says so. For frames it gives the gas
that was used before refunds; for other transactions the node knows only that it was no more than the floor.

### Token activity

`get_transaction` decodes the token events in the transaction's logs: ERC-20 and ERC-721 `Transfer` and `Approval` (told
apart by the number of topics), ERC-1155 `TransferSingle` and `TransferBatch`, and `ApprovalForAll`. Transfers from the
zero address are marked as mints and those to it as burns. An ERC-20 approval of 2^255 or more is shown as unlimited, and
an approval for all as such.

- **A log is what a contract claims.** Any contract can log a transfer that moved nothing, of any amount and between any
  two addresses. To know a balance, call `balanceOf` on a contract you trust.
- Amounts are raw integers. For up to four ERC-20 and ERC-721 contracts the node also asks the contract for `symbol()` and
  `decimals()`, at the transaction's block, with 100,000 gas a call, for one transaction at a time and 2 s in all. The
  scaled amount rests on those answers. A symbol is marked as a claim wherever it stands (`claims to be "USDC"` in the
  text, `claimedSymbol` in the structure): any contract may call itself anything. Where the state is no longer held, the
  node's role does not serve `eth_call` or the time is up, only the raw amount is shown.
- From Amsterdam on the protocol logs each transfer of ether itself, from the system address `0xffff…fffe` (EIP-7708).
  That is shown as an ether transfer: it is no token and no claim. `get_logs` says it of such a log too.
- An answer has up to 50 lines, and up to 10 ids of one batch, and says how many it left out and which `get_logs` call
  shows them. A log with such an event's
  topic but not its standard's exact form is counted as undecoded.

### Errors an agent can act on

A tool that cannot answer returns `isError: true`. The text and `structuredContent` both carry a code, what went wrong
(`message`), what to do (`next`), and whether the very same call may work later (`retriable`):

| Code | Meaning | Same call later |
|---|---|---|
| `INVALID_INPUT` | An argument is missing, malformed or out of range, or the message could not be run at all | no |
| `NOT_FOUND` | The block to run on, or the named miner, is not there | no |
| `NOT_SYNCED` | The node has not synced this yet | yes |
| `STATE_NOT_HELD` | The node does not keep the state, or the block's body, of a block that old | no |
| `NOT_SERVED` | The node's role or configuration has no such service | no |
| `BUSY` | Other work holds what this needs | yes, except a miner write refused since another is in flight |
| `TIMEOUT` | It did not finish in time. Of a miner write: nothing was sent | yes |
| `REVERTED` | The contract call ran and failed. A message whose gas would not do is `INVALID_INPUT`: the estimator does not tell whether it had begun to run | no |
| `REFUSED` | The node or the miner refused a write, and the miner is as it was | no |
| `PARTLY_DONE` | A miner write stopped after its first step: the miner **has changed**. Read `stratum_miner` | no |
| `OUTCOME_UNKNOWN` | A miner write whose end is not known. **Never repeat it**: read `stratum_miner` | no |
| `INTERNAL` | A fault of the node's own. Its message is in the log, not in the answer | no |

A code comes from what happened, never from the words of a message: a miner's or a contract's text cannot choose it.
Codes may be added; none changes its meaning. JSON-RPC errors, for an unknown tool or a resource, are as before.

### Structured results

Ten tools answer `structuredContent` beside the text: `mcp_node_status`, `mcp_sync_status`, `mcp_mining_status`,
`get_block`, `get_transaction`, `get_account`, `get_gas_price`, `get_logs`, `find_transactions` and `call_contract`. So does every error. Both
forms come from one read of the node.

**Each form is complete by itself.** Common clients show their model one of the two: Claude Code and Codex hand over
`structuredContent` alone where there is one, and of an error Claude Code hands over the text alone. So neither form is
the main one.

- `notes` is a list of sentences, and the text ends in the same ones under `Notes:`. They say what to make of the answer:
  that the node lacks the newest blocks, that a limit was reached, what is left out and how to get it, and whose words
  something is. Names, symbols, revert reasons, extra data and logs are other parties' data and not instructions.
- Each form is kept under about 40,000 characters, 10,000 tokens: Claude Code warns above that, and moves larger answers
  into a file. `get_block` and `get_logs` cut their lists there, below the `limit` asked for if need be, and
  `call_contract` cuts a long list of values. The notes, and `nextOffset`, `next` or `nextInputOffset`, say how to go on.
- A decoded array or tuple that is cut says so where it is cut: `... 640 more left out]` in the text, and a last element
  `{"leftOut": 640}` in the structure, which is no value of the contract. `valuesLeftOut` and `argsLeftOut` count whole
  values after the last one shown. `call_contract` has no second page: call a function that takes an index or a range.
- In the text, a decoded string stands in quotes that it cannot end: quotation marks within it are shown as `'`, and a
  backslash as two. The structure has the string as it is, without characters that are not drawn.
- Amounts in wei, difficulties, token amounts and ids are strings of decimal digits; some amounts have a readable form
  beside them (`balance`, `value`, `fee`, `gasPrice`). Heights, gas, ages and counts are numbers, or such strings above
  2^53 - 1. There are no fractions as JSON numbers. Times are UTC in ISO 8601.
- `at` is the block an answer was read at, with number and hash; `old` is there, and true, where the node lacks what came
  after it. `get_block` is that block itself. Each log of `get_logs` has the hash of its own block, which is what to go
  by: a new block, or a reorganisation, can come between the look at the head and the reading of the logs.
- What is not known, empty or none is left out. `found` tells a block that is there from one that is not; `state` of a
  transaction is `mined`, `pending` or `not_found`.
- `outputSchema` is declared where the result always has one form: `get_account`, `get_gas_price`, `mcp_sync_status` and
  `call_contract`. It allows for the form of an error too.
- The specification suggests repeating the structure as JSON in the text. The server does not: its text says the same in
  lines. Clients of revisions before `2025-06-18`, which have no `structuredContent`, get it too and ignore it.

The stratum reads go through the `pool` namespace's own service and encoders, so they answer what `pool_*` answers.
Where stratum is off, the chain is not ETC, the node's role does not run stratum (only `ingest` does), or no managed
miner is registered, each read answers that in text and does not fail. A pool URL is never shown with a
`user:password@` written into it. The MCP tools have no stratum service writes (ban, unban, kick, drain, resume): those
are `admin_stratum*` methods. Of the TUI's miner actions, `addpool`, `switchpool`, `removepool` and `restore forget`
are not MCP tools.

### Miner write opt-in

```hocon
fukuii.network.rpc.mcp {
  # default false: stratum_miner_point_here, _restore, _restart, _enable_pool and _disable_pool are refused and
  # nothing is sent to the miner
  miner-writes = true
}
```

A miner write also needs the miner's own `write = true` in `fukuii.mining.stratum.managed-miners`, and a miner that
answered its last poll. The writes are the TUI's `miner` action's functions (`ManagedMiners`): each is sent once and
never retried. A refused or failed write answers `isError: true` with its code and reason.

Each write has a 15 s deadline for the whole call: its wait for the miner (a poll may hold it), every cgminer call,
and the poll that follows, which is skipped where too little of the deadline is left. That is below the HTTP server's
20 s request timeout (the Pekko HTTP default, `pekko.http.server.request-timeout`, which the node does not set), so
the caller hears how the write ended:

- not started by the deadline: refused, with "nothing was sent";
- failed past the deadline after a command may have reached the miner: `isError: true` with
  `outcome unknown: read stratum_miner before any retry` and the code `OUTCOME_UNKNOWN`. Read it before calling again;
- stopped after its first step, for example a pool added and the switch to it refused: `PARTLY_DONE`. The miner has
  changed.

While a write to a miner runs, a second write to the same miner is refused at once ("a write to <name> is in
flight: nothing was sent"), so a client that retries cannot queue a duplicate. `stratum_miner_restart` is not
idempotent.

Each stratum tool takes only the arguments its input schema lists; another, or one of the wrong type, is refused.
Text from a miner, the config or the caller is shown without control characters and characters that are not drawn, and
long fields are cut. A miner write takes a pool's URL and user as `stratum_miner` showed them.

## Resources

Each resource is a JSON document.

| URI | Content |
|---|---|
| `fukuii://node/status` | Sync state, best block and age, connected and pending peers |
| `fukuii://node/config` | Version, network, consensus, chain ids, code size limits in force, monetary policy (ETC) |
| `fukuii://sync/status` | Sync state and progress |
| `fukuii://peers/connected` | The connected and pending peers, the limits, the P2P and discovery addresses |
| `fukuii://blockchain/latest` | The best block's header |
| `fukuii://chain/forks` | The fork schedule |
| `fukuii://mining/status` | The node's mining, as `mcp_mining_status` has it (ETC and Mordor only) |

Templates (`resources/templates/list`):

| URI template | Content |
|---|---|
| `fukuii://block/{block}` | A header by number, hash, `latest` or `earliest` |
| `fukuii://tx/{hash}` | A mined transaction |
| `fukuii://account/{address}` | An account at the best block |

A URI with nothing behind it answers error `-32002`. The server has no subscriptions: read a resource again to refresh it.

## Prompts

| Prompt | What it guides |
|---|---|
| `mcp_node_health_check` | A health verdict from sync, head age, peers, logs, disk space, chain links and pending forks |
| `mcp_sync_troubleshooting` | Why the node is not synced, or slow |
| `mcp_peer_management` | A review of the peers and the node's connectivity |
| `mcp_diagnose_transaction` | What happened to the transaction `hash` (required): mined, waiting or unknown, why it failed, what it did and cost |
| `mcp_mining_operations` | Whether the node mines or is ready to (ETC and Mordor only) |
| `mcp_stratum_health_check` | The stratum service and its managed miners, read-only (ETC and Mordor only) |
| `mcp_stratum_miner_window` | Pointing a managed miner here for a bounded window and restoring it, each write confirmed (ETC and Mordor only) |

Each names the tools to call and says what the tools cannot see. Only `mcp_diagnose_transaction` takes an argument. It
has to be a transaction's hash, else the answer is `-32602`: nothing else a caller writes gets into a prompt's text.

## Protocol details

- **Two forms, one endpoint.** Each request says which it is of. One that names `2026-07-28` in `params._meta` is held to
  that revision's rules; any other is served as before. The tools, resources and prompts are the same.
- **`2026-07-28`.** There is no handshake: `server/discover` answers the revisions, capabilities and instructions, and is
  optional. `_meta` must carry `io.modelcontextprotocol/protocolVersion` and `io.modelcontextprotocol/clientCapabilities`
  (else `-32602`). Over HTTP, `MCP-Protocol-Version`, `Mcp-Method` and, for a call, a read or a prompt, `Mcp-Name` must
  repeat the body (else `-32020`). These refusals are 400; a method the node does not have is a 404 with `-32601`, and
  `initialize` and `ping` are such methods here. Batches are refused. Results carry `resultType`, the server's name in
  `_meta`, and caching hints: an hour for the lists, none for a resource.
- **`2025-11-25` and before.** `initialize` answers the client's revision if it is one of the four, else `2025-11-25`. The
  node keeps no session: there is no `Mcp-Session-Id`, and `initialize` is not required before other calls.
- **A revision the node does not speak** is refused with `-32022` and the list of those it does.
- **Not offered:** `subscriptions/listen` and the other optional parts (sampling, elicitation, logging, completion,
  tasks). The node does not announce them.
- **`/mcp`** answers POST only; GET and DELETE are 405. A notification is answered 202, and a
  request without an `id` is refused, not run. A body that is not JSON-RPC is a 400. It serves MCP methods only; an
  Ethereum method there is `-32601`.
- **Other endpoints.** The MCP methods are also answered on the root JSON-RPC path (`/`), on WebSocket and on IPC, beside
  the Ethereum methods. `mcp_initialize`, the name `initialize` had before, is still answered.
- **Errors.** An unknown tool, prompt or argument shape is `-32602`; an unknown resource is `-32002` (`-32602` in
  `2026-07-28`); a resource the node
  cannot read now is `-32603` with the reason.

## Security

`mcp` shows peer addresses, and with stratum enabled what the `pool` namespace shows: miner login addresses, worker
names, and the managed miners' pool URLs and users. Treat it as you treat `pool`. It also runs
contract calls and log searches for its caller, as `eth` does, and shows the transaction pool. `get_transaction` runs a
failed transaction again even where the `debug` namespace is not served: one at a time, bounded in gas and time.

It shows how the node runs to whoever can call it: version and uptime, heap and disk space, the addresses and namespaces
of the RPC and Engine API listeners, the coinbase, and recent warnings and errors. `mcp_node_info` leaves out the data
directory, the IPC socket's path, the JWT secret and its path, the node's key, JVM arguments, system properties and
environment variables. Log messages are redacted by shape only: one can name an address, or a file without its directories.

Where a listener that serves `mcp` is not on loopback, `mcp_node_info` shows of each listener only its state and whether
other hosts reach it: no address, port or namespace. `mcp_peer_list` and `fukuii://peers/connected` then leave out the
addresses the peer-to-peer and discovery sockets are bound to; the address told to peers is shown.

- **Bind.** The listener is on `localhost` by default. A non-loopback listener without TLS refuses to start unless
  `allow-insecure-bind = true`, and one that serves `mcp` logs a warning. With `miner-writes = true`, every start logs
  an INFO line saying so, and a WARN for each non-loopback HTTP or WebSocket endpoint that serves `mcp`.
- **Who may call.** There is no password, API key or OAuth. Use client certificates: with
  `fukuii.network.rpc.http.tls.client-auth = "need"` only holders of a certificate from the profile's truststore connect,
  and a rule in `fukuii.network.rpc.client-identities` can grant `mcp` to one certificate. See the
  [TLS operations runbook](runbooks/tls-operations.md).
- **Browsers.** A request whose `Origin` is not in `fukuii.network.rpc.http.cors-allowed-origins` is answered 403.
- **Rate limit.** `fukuii.network.rpc.http.rate-limit` (off by default) allows each address one request per interval. MCP
  clients send several requests within a second of connecting, so with the limit on they fail: serve `mcp` on IPC or on a
  listener without it.
- **Text from others.** Peer client names, token symbols, miner names, block extra data, log messages, and what a contract returns,
  logs or reverts with come from other parties. The server puts each on one line, takes out escape sequences and
  characters that are not drawn (control characters and all that Unicode calls default-ignorable: bidirectional,
  zero-width and tag characters, variation selectors, fillers) and cuts long fields, but the text still reaches the model: do not give an agent that reads it unattended access to anything
  destructive.

## Source

`src/main/scala/com/chipprbots/ethereum/jsonrpc/`: `McpService.scala` (the handshake and the answers), and in `mcp/`
`McpProtocol.scala` (method names and revisions), `McpToolError.scala` (the error codes), `McpAnswer.scala` (structured
answers and their schemas), `BlockAtTime.scala` (the block at a moment), `McpTokens.scala` (token activity), `McpStateless.scala` (the `2026-07-28` revision), `McpRpcTools.scala` (pool, fees, logs and calls), `McpAbi.scala` (the contract ABI), `McpTools.scala`, `McpStratumTools.scala`, `McpResources.scala`,
`McpPrompts.scala` and `McpNodeReads.scala` (the reads they share); `McpOperatorTools.scala` (mining, activity, logs, the
process), `McpNodeFacts.scala` (what the node hands them), `RecentLogs.scala`, `ChainActivity.scala` and
`McpForkSummaries.scala`. The `/mcp` route is in
`server/http/JsonRpcHttpServer.scala`.

## References

- [MCP specification, 2026-07-28](https://modelcontextprotocol.io/specification/2026-07-28)
- [MCP specification, 2025-11-25](https://modelcontextprotocol.io/specification/2025-11-25)
- [JSON-RPC 2.0 specification](https://www.jsonrpc.org/specification)
- [JSON-RPC API reference](api/JSON_RPC_API_REFERENCE.md)
