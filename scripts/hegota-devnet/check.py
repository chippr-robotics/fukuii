#!/usr/bin/env python3
"""Validate a fukuii node against hegota-devnet-1 with real transactions. See README.md.

  check.py selfcheck            offline, no wallet: this runner against the devnet-1 vectors
  check.py preflight            no funds: eth_config, and the codec, hashes, proofs and gas of live frame transactions
  check.py frames               transfers, frame transactions, leanSPHINCS proofs, atomic batches, SENDALL
  check.py keys                 wallets and keyed accounts: upgrade, ECDSA revocation, key rotation, vouching
  check.py pq                   EIP-8483: leanXMSS key registration for validators and builders
  check.py stake [--count N]    32 ETH deposits (and --extra ETH on each); prints the validators
  check.py unstake ...          EIP-7002 partial withdrawal or exit, EIP-7251 consolidation
  check.py staking-status       the validators of this wallet on the consensus layer
  check.py safe                 Safe v1.4.1 multisig whose owners move to leanSPHINCS: what still signs
  check.py safe-1271            a Safe owner contract that checks leanSPHINCS signatures through EIP-1271

Every transaction goes to the fukuii node only, so its inclusion shows that fukuii admitted it and relayed it: the node
under test builds no blocks while it has no validators. Each receipt is then compared with the reference RPC's, field by field.
"""

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request
from dataclasses import replace
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import frames as F
import rlp
from eth_account import Account
from eth_hash.auto import keccak

CHAIN = 702633016
BOGOTA = 1798564140  # 2026-12-29 17:09 UTC; frame transactions are invalid before it

ZERO32 = bytes(32)
ECRECOVER = "0x" + "0" * 39 + "1"


class Refused(Exception):
    pass


class Rpc:
    def __init__(self, url):
        self.url = url

    def batch(self, calls):
        q = [{"jsonrpc": "2.0", "id": i, "method": m, "params": list(p)} for i, (m, *p) in enumerate(calls)]
        req = urllib.request.Request(self.url, json.dumps(q).encode(),
                                     {"content-type": "application/json", "user-agent": "curl/8"})
        for attempt in range(4):
            try:
                out = json.load(urllib.request.urlopen(req, timeout=30))
                return sorted(out, key=lambda r: r["id"])
            except urllib.error.HTTPError as e:
                try:  # a proxy may answer a JSON-RPC error with an HTTP error status
                    out = json.loads(e.read())
                    return sorted(out if isinstance(out, list) else [out] * len(q), key=lambda x: x.get("id") or 0)
                except ValueError:
                    if attempt == 3:
                        raise e from None
                    time.sleep(2)
            except (OSError, ValueError):
                if attempt == 3:
                    raise
                time.sleep(2)

    def __call__(self, method, *params):
        r = self.batch([(method, *params)])[0]
        if r.get("error"):
            raise Refused(r["error"].get("message", str(r["error"])))
        return r["result"]

    def num(self, method, *params):
        return int(self(method, *params), 16)


def hx(b):
    return "0x" + b.hex()


def norm(x):
    """RPC values compared by meaning: case, and absent equal to null."""
    if isinstance(x, dict):
        return {k: norm(v) for k, v in x.items() if v is not None}
    if isinstance(x, list):
        return [norm(v) for v in x]
    return x.lower() if isinstance(x, str) else x


def diff(a, b, path=""):
    if isinstance(a, dict) and isinstance(b, dict):
        return [d for k in sorted(set(a) | set(b)) for d in diff(a.get(k), b.get(k), f"{path}.{k}")]
    if isinstance(a, list) and isinstance(b, list) and len(a) == len(b):
        return [d for i, (x, y) in enumerate(zip(a, b)) for d in diff(x, y, f"{path}[{i}]")]
    return [] if a == b else [f"{path}: node {a} reference {b}"]


class Run:
    Refused = Refused

    def __init__(self, args):
        self.node, self.ref = Rpc(args.node), Rpc(args.reference)
        self.args, self.rows = args, []
        self.chain = self.node.num("eth_chainId")
        if self.chain != args.chain_id:
            sys.exit(f"the node is on chain {self.chain}, not {args.chain_id} (--chain-id)")
        self.id = args.run or time.strftime("%m%d%H%M%S", time.gmtime())
        w = json.loads(Path(args.wallet).read_text())
        self.seed, self.funder = bytes.fromhex(w["seed"]), F.Secp(bytes.fromhex(w["key"]))

    # --- results ---

    def row(self, name, ok, detail=""):
        self.rows.append({"case": name, "result": ok if isinstance(ok, str) else "PASS" if ok else "FAIL", "detail": detail})
        print(f"{self.rows[-1]['result']:5} {name}" + (f"  | {detail}" if detail else ""), flush=True)
        return ok

    def finish(self):
        out = Path(self.args.out)
        out.mkdir(parents=True, exist_ok=True)
        f = out / f"{self.args.command}-{self.id}.json"
        f.write_text(json.dumps({"run": self.id, "node": self.node("web3_clientVersion"),
                                 "reference": self.ref("web3_clientVersion"), "rows": self.rows}, indent=1))
        bad = [r for r in self.rows if r["result"] == "FAIL"]
        print(f"\n{len(self.rows) - len(bad)} of {len(self.rows)} without a failure; written to {f}")
        return 1 if bad else 0

    # --- chain ---

    def child(self, label):
        return F.Secp(keccak(self.seed + f"{self.id}/{label}".encode()))

    def lean(self, label):
        return F.Lean(keccak(self.seed + f"{self.id}/lean/{label}".encode()))

    def secret(self, label):
        return keccak(self.seed + f"{self.id}/{label}".encode())

    def nonce(self, a):
        return self.node.num("eth_getTransactionCount", hx(a), "latest")

    def balance(self, a):
        return self.node.num("eth_getBalance", hx(a), "latest")

    def both(self, method, *params):
        return tuple(norm(c(method, *params)) for c in (self.node, self.ref))

    def slot(self, a, n):
        """A storage word on the node and the reference."""
        return tuple(int(x, 16) for x in self.both("eth_getStorageAt", hx(a), hex(n), "latest"))

    def code(self, a):
        return self.node("eth_getCode", hx(a), "latest")

    def base_fee(self):
        return int(self.node("eth_getBlockByNumber", "latest", False)["baseFeePerGas"], 16)

    def send(self, raw):
        return self.node("eth_sendRawTransaction", hx(raw))

    def wait(self, h, seconds=240):
        end = time.time() + seconds
        while time.time() < end:
            r = self.node("eth_getTransactionReceipt", h)
            if r:
                return r
            time.sleep(2)
        return None

    def reference_agrees(self, h):
        """The reference's receipt and transaction for `h`, against the node's. Returns the differences. Clients add
        fields of their own, so the fields both report are compared, and the ones that matter must be there."""
        must = {"status", "type", "from", "gasUsed", "cumulativeGasUsed", "effectiveGasPrice", "blockHash", "logs", "logsBloom"}
        # The reference is load-balanced over several clients, and one may answer for a block it has just imported
        # with log indices counted per transaction; seconds later all agree. A difference is asked again before it counts.
        settle = 5
        for _ in range(30 + settle):
            theirs = [norm(self.ref(m, h)) for m in ("eth_getTransactionReceipt", "eth_getTransactionByHash")]
            if theirs[0] and theirs[1].get("blockHash"):
                ours = [norm(self.node(m, h)) for m in ("eth_getTransactionReceipt", "eth_getTransactionByHash")]
                for f in theirs[0].get("frameReceipts") or []:
                    # Some clients answer gasUsed: [execution, state]. execution-apis PR-907, go-ethereum and fukuii
                    # have three numbers. The values are compared, not the form.
                    if isinstance(f.get("gasUsed"), list):
                        e, st = (int(x, 16) for x in f["gasUsed"])
                        f |= {"gasUsed": hex(e + st), "executionGasUsed": hex(e), "stateGasUsed": hex(st)}
                for f in theirs[1].get("frames") or []:  # older names of the same two fields, in some clients
                    for old, new in (("gasLimit", "executionGas"), ("stateGasLimit", "stateGas")):
                        if old in f and new not in f:
                            f[new] = f.pop(old)
                if ours[0]["type"] == "0x6":
                    must |= {"payer", "frameReceipts"}
                bad = [f"{n} receipt lacks {sorted(must - set(x))}" for n, x in (("node", ours[0]), ("reference", theirs[0])) if must - set(x)]
                for name, a, b in zip(("receipt", "tx"), ours, theirs):
                    both = set(a) & set(b)
                    bad += diff({k: a[k] for k in both}, {k: b[k] for k in both}, name)
                if bad and all(".logIndex:" in m for m in bad) and self._block_receipts_agree(h, ours[0]):
                    bad = []
                if bad and settle:
                    settle -= 1
                    time.sleep(6)
                    continue
                return bad + (["the reference answered so for 30 s"] if bad else [])
            time.sleep(2)
        return ["the reference has no receipt"]

    def _block_receipts_agree(self, h, ours):
        """Whether the reference's own eth_getBlockReceipts gives `h`'s logs the node's block-wide indices.

        Erigon 3.10.0-dev behind the public RPC counts log indices per transaction in eth_getTransactionReceipt and in
        eth_getLogs by block hash, for as long as it is asked, while its eth_getBlockReceipts counts them across the
        block, as the node and the specification do (seen 2026-12-17, block 19,274). A logIndex difference therefore
        counts only if the reference's block receipts differ too."""
        rs = norm(self.ref("eth_getBlockReceipts", ours["blockHash"]) or [])
        theirs = next((r for r in rs if r.get("transactionHash") == ours["transactionHash"]), None)
        return bool(theirs) and [lg["logIndex"] for lg in theirs["logs"]] == [lg["logIndex"] for lg in ours["logs"]]

    def included(self, name, h, statuses=None, status="0x1", check=None):
        """`h` is mined with the expected statuses, and both clients report it alike."""
        r = self.wait(h)
        if not r:
            return self.row(name, False, f"{h} not mined in 240 s") and None
        got = [int(f["status"], 16) for f in r.get("frameReceipts") or []]
        bad = []
        if r["status"] != status:
            bad.append(f"status {r['status']}, expected {status}")
        if statuses is not None and got != statuses:
            bad.append(f"frame statuses {got}, expected {statuses}")
        bad += self.reference_agrees(h)
        if check:
            bad += [m for good, m in check(r) if not good]
        self.row(name, not bad, "; ".join(bad) or f"{h} block {int(r['blockNumber'], 16)} gas {int(r['gasUsed'], 16)}")
        return r

    def refused(self, name, raw, expect):
        """The node's pool refuses `raw`, for a reason that contains one of `expect`."""
        try:
            h = self.send(raw)
        except Refused as e:
            return self.row(name, any(x in str(e).lower() for x in expect), f"refused: {e}")
        return self.row(name, False, f"the node ADMITTED it as {h}")

    def classic(self, who, to=None, value=0, data=b"", gas=None, auths=None, nonce=None):
        """A signed EIP-1559 (or, with `auths`, EIP-7702) transaction."""
        base = self.base_fee()
        tx = {"chainId": self.chain, "nonce": self.nonce(who.address) if nonce is None else nonce, "value": value,
              "data": data, "maxFeePerGas": 2 * base + 10**9, "maxPriorityFeePerGas": 10**9}
        if to is not None:
            tx["to"] = _checksum(to)
        call = {"from": hx(who.address), "value": hex(value), "data": hx(data), **({"to": hx(to)} if to else {})}
        if auths is not None:
            tx["authorizationList"] = auths
        tx["gas"] = gas or self.node.num("eth_estimateGas", call) * 12 // 10
        return bytes(Account.sign_transaction(tx, who.secret).raw_transaction)

    def frame(self, sender, signers, body, **kw):
        kw.setdefault("nonce", self.nonce(sender))
        nonce = kw.pop("nonce")
        return F.build(self.chain, nonce, sender, signers, body, self.base_fee(), **kw)

    def fund(self, amounts):
        """Fund throwaway accounts from the funder: {address: wei}."""
        n, hs = self.nonce(self.funder.address), []
        for i, (a, v) in enumerate(amounts.items()):
            hs.append(self.send(self.classic(self.funder, a, v, gas=250000, nonce=n + i)))
        ok = all((self.wait(h) or {}).get("status") == "0x1" for h in hs)
        if not ok:
            sys.exit("funding the test accounts failed")

    def need(self, ether, frames=False):
        """Stop unless the node can carry the command: at the head, past Bogota for frame transactions, funds there."""
        head = self.node("eth_getBlockByNumber", "latest", False)
        behind = self.ref.num("eth_blockNumber") - int(head["number"], 16)
        if behind > 5:
            sys.exit(f"the node is {behind} blocks behind the reference; wait until it follows the head")
        if frames and int(head["timestamp"], 16) < self.args.bogota:
            sys.exit(f"Bogota is not active yet: head timestamp {int(head['timestamp'], 16)}, fork {self.args.bogota}")
        have = self.balance(self.funder.address) / 1e18
        if have < ether:
            sys.exit(f"the funder {hx(self.funder.address)} holds {have:.4f} ETH; this command needs {ether}")


def _checksum(a):
    h = keccak(a.hex().encode()).hex()
    return "0x" + "".join(c.upper() if int(h[i], 16) > 7 else c for i, c in enumerate(a.hex()))


def transfer(to, value, state=F.NEW_ACCOUNT_STATE):
    return F.Frame(F.SENDER, 0, to, 30000, state, value)


def self_verify(flags=F.BOTH, gas=25000):
    return F.Frame(F.VERIFY, flags, None, gas)


# --- preflight ---------------------------------------------------------------------------------------------------------


def preflight(r: Run):
    a, b = norm(r.node("eth_config")), norm(r.ref("eth_config"))
    r.row("eth_config equals the reference's", a == b, "; ".join(diff(a, b))[:400])
    r.row("eth_syncing is false", r.node("eth_syncing") is False)
    head = min(r.node.num("eth_blockNumber"), r.ref.num("eth_blockNumber")) - 2
    for h in (0, head // 2, head):
        x, y = (norm(c("eth_getBlockByNumber", hex(h), False)) for c in (r.node, r.ref))
        bad = [k for k in ("hash", "stateRoot", "receiptsRoot", "requestsHash", "blockAccessListHash") if x.get(k) != y.get(k)]
        r.row(f"block {h} equal", not bad, ", ".join(bad))
    active = int(r.node("eth_getBlockByNumber", hex(head), False)["timestamp"], 16) >= r.args.bogota
    seen = claims = exact = 0
    bad, gas = [], []
    for n in range(max(head - r.args.blocks, 0), head):
        for t in r.node("eth_getBlockByNumber", hex(n), True)["transactions"]:
            if t["type"] != "0x6":
                continue
            raw = bytes.fromhex(r.node("eth_getRawTransactionByHash", t["hash"])[2:])
            tx, seen = F.decode(raw), seen + 1
            if tx.raw() != raw or hx(tx.hash()) != t["hash"] or F.static_violation(tx):
                bad.append(t["hash"])
            for f in tx.frames:
                if f.mode == F.PROOF and f.target in F.VERIFIER_GAS:
                    claims += 1
                    if not F.verify_claim(f, tx.sig_hash()):
                        bad.append("claim " + t["hash"])
            rc = r.node("eth_getTransactionReceipt", t["hash"])
            e, st = (sum(int(f[k], 16) for f in rc["frameReceipts"]) for k in ("executionGasUsed", "stateGasUsed"))
            used, (least, most) = int(rc["gasUsed"], 16), F.gas_bounds(tx, e, st)
            exact += used == most
            if not least <= used <= most:
                gas.append(f"{t['hash']} used {used}, at most {most}")
    if active:
        r.row(f"{seen} live frame txs re-encode and re-hash; {claims} claims verify outside fukuii", seen > 0 and not bad, str(bad[:3]) if bad else "")
        r.row(f"their gas follows EIP-8141 with an intrinsic base of {F.INTRINSIC:,}", exact > 0 and not gas, "; ".join(gas[:3]) or f"{exact} of {seen} exactly, the rest within a storage refund")
    else:
        r.row("live frame transactions", "INFO", "Bogota is not active yet, so there are none")
    if r.args.no_send or not active:
        return r.row("two transactions the pool must refuse", "INFO", "not sent")
    k = F.Secp(keccak(b"unfunded"))
    tail = transfer(k.address, 0, 0)
    r.refused("an absent sender needs state gas for its creation", r.frame(k.address, [k], [self_verify(), tail]).raw(), ("state gas",))
    create = F.Frame(F.VERIFY, F.BOTH, None, 25000, F.NEW_ACCOUNT_STATE)
    r.refused("a valid but unfunded frame tx is refused for its balance only", r.frame(k.address, [k], [create, tail]).raw(), ("fund", "balance"))


# --- frames ------------------------------------------------------------------------------------------------------------


class PaddedLean(F.Lean):
    """hegota-devnet-0's rule: a 32-byte msg, padded with zeros for the scheme. devnet-1's verifier refuses it."""
    msg_len = 32

    def prove(self, msg):
        return super().prove(msg + bytes(8))


class WrongKeyLean(F.Lean):
    """A claim that names another key than the one that signs, so that only the leanSPHINCS check can refuse it."""

    def __init__(self, seed):
        super().__init__(seed)
        self.key = self.key[:-1] + bytes([self.key[-1] ^ 1])


def sendall(r: Run, W):
    """EIP-4758: 0xff sends the balance and halts, and deletes nothing, even a contract made in the same transaction."""
    child_init = bytes.fromhex("6133ff5f526002601ef3")  # deploys CALLER SENDALL
    init = b"\x69" + child_init + bytes.fromhex("5f52600a601634f05f5f5f5f5f855af100")  # CREATE it with the value, call it
    rc = r.included("SENDALL in the transaction that made the contract", r.send(r.classic(r.funder, value=W, data=init)))
    if not rc:
        return None
    maker = bytes.fromhex(rc["contractAddress"][2:])
    child = keccak(rlp.encode([maker, b"\1"]))[12:]
    code, left, got = r.both("eth_getCode", hx(child), "latest"), r.balance(child), r.balance(maker)
    r.row("  the contract is still there and its ETH went to the caller", code == ("0x33ff",) * 2 and (left, got) == (0, W), f"code {code} balances {left}, {got}")
    return child


def frames(r: Run):
    r.need(2, frames=True)
    a, pays, sink = r.child("a"), r.child("sponsor"), r.child("sink").address
    lean = r.lean("a")
    r.included("EIP-1559 transfer", r.send(r.classic(r.funder, a.address, 10**17, gas=250000)))
    r.fund({pays.address: 10**17})
    W = 10**12

    tx = r.frame(a.address, [a], [self_verify(), transfer(sink, W)])
    h = r.send(tx.raw())
    r.row("the node's hash is the 32-byte signature hash", h == hx(tx.hash()), h)
    r.included("frame transfer, secp256k1 proof, default code", h, [1, 1, 1],
               check=lambda _: [(r.balance(sink) == W, "the sink did not receive the value")])

    tx = r.frame(a.address, [a, lean], [self_verify(), transfer(sink, W)])
    r.included("frame transfer carrying a leanSPHINCS proof as well", r.send(tx.raw()), [1, 1, 1, 1])

    tx = r.frame(a.address, [a, (lean, bytes(range(1, 41)))], [self_verify(), transfer(sink, W)])
    r.included("the same, the leanSPHINCS proof over a message of its own", r.send(tx.raw()), [1, 1, 1, 1])

    deadline = (int(time.time()) + 600).to_bytes(8, "big")
    tx = r.frame(a.address, [a], [F.Frame(F.VERIFY, 0, F.EXPIRY, 30000, data=deadline), self_verify(), transfer(sink, W)])
    r.included("expiry verifier frame, deadline ahead", r.send(tx.raw()), [1, 1, 1, 1])

    before = r.balance(sink)
    batch = [F.Frame(F.SENDER, F.BATCH, sink, 30000, 0, W), F.Frame(F.SENDER, 0, sink, 30000, 0, W)]
    r.included("atomic batch, both succeed", r.send(r.frame(a.address, [a], [self_verify(), *batch]).raw()), [1, 1, 1, 1],
               check=lambda _: [(r.balance(sink) == before + 2 * W, "the batch moved the wrong amount")])
    before = r.balance(sink)
    failing = [batch[0], F.Frame(F.SENDER, F.BATCH, sink, 30000, 0, 10**24), F.Frame(F.SENDER, 0, sink, 30000, 0, W)]
    r.included("atomic batch, the second fails: rolled back, the third skipped",
               r.send(r.frame(a.address, [a], [self_verify(), *failing]).raw()), [1, 1, 1, 0, 2], status="0x0",
               check=lambda _: [(r.balance(sink) == before, "a rolled-back transfer persisted")])

    child = sendall(r, W)
    if child:
        tx = r.frame(a.address, [a], [self_verify(), F.Frame(F.SENDER, 0, child, 60000, 0, W)])
        r.included("SENDALL in a frame transaction", r.send(tx.raw()), [1, 1, 1], check=lambda _: [
            (r.both("eth_getCode", hx(child), "latest") == ("0x33ff",) * 2, "the contract's code is gone"), (r.balance(child) == 0, "it kept the ETH")])

    # Refusals. None is valid in a block, so a public devnet can only show the pool's answer.
    body = [self_verify(), transfer(sink, W, 0)]
    good = r.frame(a.address, [a, lean], body)

    def flip(t, i, at):
        f = t.frames[i]
        d = bytearray(f.data)
        d[at] ^= 1
        return replace(t, frames=t.frames[:i] + (replace(f, data=bytes(d)),) + t.frames[i + 1:])

    proof = ("proof", "claim", "signature", "verif")
    # Each names the frame whose check must refuse it: a proof frame's position is the claim's position.
    r.refused("refused: one bit flipped in the leanSPHINCS signature", flip(good, 1, 82 + 2900).raw(), ("proof frame 1",))
    r.refused("refused: a leanSPHINCS claim that names another key", r.frame(a.address, [a, WrongKeyLean(r.secret("lean/a"))], body).raw(), ("proof frame 1",))
    r.refused("refused: one bit flipped in the secp256k1 proof", flip(good, 0, 66 + 14).raw(), ("proof frame 0",))
    r.refused("refused: body changed after signing", replace(good, frames=good.frames[:-1] + (replace(good.frames[-1], value=2 * W),)).raw(), proof)
    r.refused("refused: a leanSPHINCS claim over the 32-byte signature hash", r.frame(a.address, [a, PaddedLean(r.secret("lean/a"))], body).raw(), proof)
    first = good.frames[0]
    r.refused("refused: a proof frame with the elided flag", replace(good, frames=(replace(first, flags=F.ELIDED),) + good.frames[1:]).raw(), ("flag",))
    r.refused("refused: a claim whose key is zero", replace(good, frames=(replace(first, data=first.data[:2] + bytes(32) + first.data[34:]),) + good.frames[1:]).raw(), ("key",))
    r.refused("refused: a claim whose key is 31 bytes long", replace(good, frames=(replace(first, data=b"\x1f" + first.data[1:]),) + good.frames[1:]).raw(), ("key", "claim"))
    r.refused("refused: a max_fee of 2^128", replace(good, max_fee=2**128).raw(), ("fee",))
    r.refused("refused: no proof of the sender", r.frame(a.address, [lean], body).raw(), ("approv", "verify", "prefix", "claim", "revert"))
    n = r.nonce(a.address)
    r.refused("refused: nonce already used", r.frame(a.address, [a], body, nonce=n - 1).raw(), ("nonce",))
    r.refused("refused: non-empty nonce_keys", r.frame(a.address, [a], body, nonce_keys=(b"\1",)).raw(), ("nonce keys", "nonce_keys", "nonce key"))
    late = F.Frame(F.VERIFY, 0, F.EXPIRY, 30000, data=(int(time.time()) - 600).to_bytes(8, "big"))
    r.refused("refused: expiry deadline in the past", r.frame(a.address, [a], [late, *body]).raw(), ("expir", "deadline"))
    r.refused("refused: 100,000 verification gas exceeded", r.frame(a.address, [a], [self_verify(gas=98000), body[1]]).raw(), ("gas", "verify"))
    wrong = F.build(1, n, a.address, [a], body, r.base_fee())
    r.refused("refused: another chain's id", wrong.raw(), ("chain",))
    r.refused("refused: a blob-carrying frame tx without its sidecar", r.frame(a.address, [a], body, blobs=(b"\1" + bytes(31),)).raw(), ("blob", "sidecar"))
    r.row("no refused tx moved the nonce", r.nonce(a.address) == n, f"nonce {n}")
    # The refused variants with other proofs have this transaction's hash; refusing them must not refuse it.
    r.included("the good transaction after its refused twins with the same hash", r.send(good.raw()), [1, 1, 1, 1])

    sponsored(r, pays, sink)


def sponsored(r: Run, pays, sink):
    """A separate payer is valid in a block but not in the public mempool: "Nodes MAY accept other transactions locally
    [...] but MUST NOT propagate them". So the node may keep it, and the reference must not see it. The sender is used
    for nothing else: a pending frame transaction holds its account's one place in the pool."""
    b = r.child("sponsored")
    r.fund({b.address: 10**15})
    tx = r.frame(b.address, [b, pays], [self_verify(F.EXECUTION), F.Frame(F.VERIFY, F.PAYMENT, pays.address, 25000), transfer(sink, 0, 0)])
    try:
        sim = r.node("eth_simulateFrameTransaction", hx(tx.raw()))
        ok = sim.get("valid") is True and sim.get("payer", "").lower() == hx(pays.address) and sim.get("executionStatus") == "success"
        r.row("sponsored: the node's simulation has the sponsor pay", ok, json.dumps({k: v for k, v in sim.items() if k != "frames"}))
    except Refused as e:
        r.row("sponsored: the node's simulation has the sponsor pay", False, str(e))
    try:
        h = r.send(tx.raw())
    except Refused as e:
        return r.row("sponsored: refused by the node, which the EIP allows", "INFO", str(e))
    time.sleep(36)
    seen = r.ref("eth_getTransactionByHash", h)
    mined = r.node("eth_getTransactionReceipt", h)
    if mined:
        return r.row("sponsored: mined", "INFO", f"{h} payer {mined.get('payer')}: expected only if the node under test proposes blocks")
    held = r.node("eth_getTransactionByHash", h)
    r.row("sponsored: kept by the node", bool(held), h)
    r.row("sponsored: not relayed in three slots", seen is None, h + (" is known to the reference" if seen else ""))


# --- accounts and keys -------------------------------------------------------------------------------------------------


def ecrecover(r, k, digest):
    p = k.prove(digest)
    data = digest + (27 + p[0]).to_bytes(32, "big") + p[1:]
    ours, theirs = (c("eth_call", {"to": ECRECOVER, "data": hx(data)}, "latest") for c in (r.node, r.ref))
    return ours, theirs


def deploy(r, name, runtime=F.WALLET):
    """`runtime` at a fresh address; the test wallet if not said otherwise."""
    rc = r.included(name, r.send(r.classic(r.funder, data=F.initcode(runtime))))
    if not rc or not rc.get("contractAddress"):
        sys.exit(f"{name} failed")
    addr = bytes.fromhex(rc["contractAddress"][2:])
    if r.code(addr) != hx(runtime):
        sys.exit("the deployed code is not the code sent")
    return addr


def indicator(r, a, prefix, delegate):
    want = "0xef01" + prefix + delegate.hex()
    got, ref = r.code(a), r.ref("eth_getCode", hx(a), "latest")
    return [(got == want, f"code {got}, expected {want}"), (ref.lower() == want, f"reference code {ref}, expected {want}")]


def setup(data):
    """A call of the sender's own wallet that stores a 40-byte key in two slots."""
    return F.Frame(F.SENDER, 0, None, 100000, 2 * F.SLOT_STATE, data=data)


def set_key(key):
    """The default code's set-key operation: two key slots, and the indicator if the account has no code yet."""
    return F.Frame(F.SENDER, 0, None, 100000, F.AUTH_STATE + 2 * F.SLOT_STATE, data=F.SET_KEY + F.LEAN + key)


def upgrade(delegate, data):
    """Delegate to a wallet and set the wallet up, or neither."""
    return [self_verify(), F.Frame(F.SENDER, F.BATCH, None, 30000, F.AUTH_STATE, data=F.SET_DELEGATE + delegate), setup(data)]


def has_key(r, a, base, words):
    """The key's words lie in `a`'s storage from slot `base` on, on both clients."""
    got = [r.slot(a, base + i) for i in range(len(words))]
    return [(got == [(F.uint(w),) * 2 for w in words], f"stored key {[[hex(x) for x in g] for g in got]}")]


def wallet_words(key):
    return [key[:32], key[32:].ljust(32, b"\0")]


# ecRecover on calldata[0:128]; SSTORE(calldata[128:160], the address it returned + 1), so 1 means it returned nothing.
RECOVER = bytes.fromhex("60805f5f376020608060805f60015afa50608051600101608035" + "5500")


def keys(r: Run):
    r.need(2, frames=True)
    w1, w2 = deploy(r, "deploy the test wallet"), deploy(r, "deploy a second copy")
    u, v, sink = r.child("upgrade"), r.child("7702"), r.child("sink2").address
    keyed = r.child("keyed")
    k1, k2, k3, k4, k5, k6 = (r.lean(f"k{i}") for i in range(1, 7))
    born_init = F.keyed_initcode(F.LEAN, k6.key)
    born = F.create2(ZERO32, born_init)
    r.fund({u.address: 10**17, v.address: 10**17, keyed.address: 10**17, born: 10**17, sink: 1})
    ping = F.Frame(F.SENDER, 0, sink, 30000, 0, 10**12)
    digest = keccak(b"hegota key check")
    not_approved = ("prefix fails", "does not approve")

    def recovers(who, name):
        addr = hx(who.address.rjust(32, b"\0"))
        got = ecrecover(r, who, digest)
        r.row(name, got == (addr, addr), f"node {got[0]} reference {got[1]}")

    def ecdsa_is_off(who, label):
        n = r.nonce(who.address)
        r.refused(f"REVOKED ({label}): EIP-1559 tx signed by the old key", r.classic(who, sink, 1, gas=60000), ("3607", "code", "eoa", "disabled", "delegat"))
        r.refused(f"REVOKED ({label}): frame tx proven by the old key only", r.frame(who.address, [who], [self_verify(), ping]).raw(), not_approved)
        x = ecrecover(r, who, digest)
        r.row(f"REVOKED ({label}): ecRecover returns nothing (EIP-8151)", x == ("0x", "0x"), f"node {x[0]} reference {x[1]}")
        auth = Account.sign_authorization({"chainId": r.chain, "address": _checksum(w2), "nonce": n}, who.secret)
        code = r.code(who.address)
        r.included(f"REVOKED ({label}): an EIP-7702 authorization by the old key is skipped",
                   r.send(r.classic(r.funder, sink, 0, gas=400000, auths=[auth])),
                   check=lambda _: [(r.code(who.address) == code, "the authorization changed the code"), (r.nonce(who.address) == n, "the authorization moved the nonce")])

    # 1. Keyed accounts: the default code with a leanSPHINCS key in storage, no wallet.
    a = keyed.address
    recovers(keyed, "before set-key: ecRecover returns the account")
    r.included("set-key to a key that did not sign reverts", r.send(r.frame(a, [keyed], [self_verify(), set_key(k4.key)]).raw()), [1, 1, 0], status="0x0",
               check=lambda _: [(r.code(a) == "0x", "the account has code")])
    r.included("after it the ECDSA key still sends", r.send(r.classic(keyed, sink, 1, gas=60000)))
    r.included("SET-KEY: the account becomes a keyed account", r.send(r.frame(a, [keyed, k4], [self_verify(), set_key(k4.key)]).raw()), [1] * 4,
               check=lambda _: indicator(r, a, "01", F.DEFAULT_ACCOUNT) + has_key(r, a, F.KEY_SLOT, F.key_words(F.LEAN, k4.key)))
    ecdsa_is_off(keyed, "set-key")
    r.included("keyed: its leanSPHINCS key alone sends", r.send(r.frame(a, [k4], [self_verify(), ping]).raw()), [1, 1, 1])
    r.included("keyed: ROTATE the key", r.send(r.frame(a, [k4, k5], [self_verify(), set_key(k5.key)]).raw()), [1] * 4,
               check=lambda _: indicator(r, a, "01", F.DEFAULT_ACCOUNT) + has_key(r, a, F.KEY_SLOT, F.key_words(F.LEAN, k5.key)))
    r.refused("keyed: REVOKED: frame tx proven by the rotated-out key", r.frame(a, [k4], [self_verify(), ping]).raw(), not_approved)
    r.included("keyed: the new key sends", r.send(r.frame(a, [k5], [self_verify(), ping]).raw()), [1, 1, 1])

    # EIP-8565: the account vouches for one signature of its revoked ECDSA key, for later frames of this transaction.
    probe = deploy(r, "deploy the ecRecover probe", RECOVER)
    p = keyed.prove(digest)
    words = digest + (27 + p[0]).to_bytes(32, "big") + p[1:]

    def vouch(value):
        return F.Frame(F.SENDER, 0, None, 30000, data=F.VOUCH + keccak(words) + value.to_bytes(32, "big"))

    def recover(slot):
        return F.Frame(F.SENDER, 0, probe, 60000, F.SLOT_STATE, data=words + slot.to_bytes(32, "big"))
    r.included("keyed: VOUCH makes ecRecover accept one signature, until cleared",
               r.send(r.frame(a, [k5], [self_verify(), recover(1), vouch(1), recover(2), vouch(0), recover(3)]).raw()), [1] * 7,
               check=lambda _: [((got := [r.slot(probe, i) for i in (1, 2, 3)]) == [(1, 1), (F.uint(a) + 1,) * 2, (1, 1)], f"before, during, after: {got}")])
    r.row("the vouch ends with its transaction", ecrecover(r, keyed, digest) == ("0x", "0x"))

    r.included("keyed: MOVE to a wallet with set-delegate", r.send(r.frame(a, [k5], upgrade(w1, b"\1" + k5.key)).raw()), [1] * 4,
               check=lambda _: indicator(r, a, "01", w1) + has_key(r, a, 0, wallet_words(k5.key)))
    r.included("the key now sends through the wallet", r.send(r.frame(a, [k5], [self_verify(), ping]).raw()), [1, 1, 1])

    # An account made with a post-quantum key: its address comes from the key, and no ECDSA key ever existed.
    r.included("BORN KEYED: SETSELFDELEGATE in init code, through the CREATE2 factory", r.send(r.classic(r.funder, F.FACTORY, data=ZERO32 + born_init)),
               check=lambda _: indicator(r, born, "01", F.DEFAULT_ACCOUNT) + has_key(r, born, F.KEY_SLOT, F.key_words(F.LEAN, k6.key)))
    r.included("born keyed: it sends from the ETH it held before", r.send(r.frame(born, [k6], [self_verify(), ping]).raw()), [1, 1, 1])

    # 2. A wallet contract. A failed setup must leave the account as it was: ECDSA still on, no code.
    recovers(u, "before the upgrade: ecRecover returns the account")
    r.included("upgrade with a setup that fails: the delegation is undone", r.send(r.frame(u.address, [u, k1], upgrade(w1, b"\1" + k2.key)).raw()), [1, 1, 1, 1, 0], status="0x0",
               check=lambda _: [(r.code(u.address) == "0x", "the account kept a delegation")])
    r.included("after the failed upgrade the ECDSA key still sends", r.send(r.classic(u, sink, 1, gas=60000)))
    r.included("UPGRADE: set-delegate and leanSPHINCS key in one batch", r.send(r.frame(u.address, [u, k1], upgrade(w1, b"\1" + k1.key)).raw()), [1] * 5,
               check=lambda _: indicator(r, u.address, "01", w1) + has_key(r, u.address, 0, wallet_words(k1.key)))
    ecdsa_is_off(u, "set-delegate")
    r.included("leanSPHINCS key alone controls the account", r.send(r.frame(u.address, [k1], [self_verify(), ping]).raw()), [1, 1, 1])
    r.included("ROTATE the leanSPHINCS key", r.send(r.frame(u.address, [k1, k2], [self_verify(), setup(b"\1" + k2.key)]).raw()), [1, 1, 1, 1],
               check=lambda _: has_key(r, u.address, 0, wallet_words(k2.key)))
    r.refused("REVOKED: frame tx proven by the rotated-out leanSPHINCS key", r.frame(u.address, [k1], [self_verify(), ping]).raw(), not_approved)
    r.included("the new leanSPHINCS key works", r.send(r.frame(u.address, [k2], [self_verify(), ping]).raw()), [1, 1, 1])
    tx = r.frame(u.address, [k2], [self_verify(), F.Frame(F.SENDER, 0, None, 60000, data=b"\2" + w2)])
    r.included("REDELEGATE through SETSELFDELEGATE, ECDSA stays off", r.send(tx.raw()), [1, 1, 1], check=lambda _: indicator(r, u.address, "01", w2))
    r.included("the key survives the redelegation", r.send(r.frame(u.address, [k2], [self_verify(), ping]).raw()), [1, 1, 1])

    # 3. The other way in: an EIP-7702 delegation first, ECDSA turned off later by the wallet.
    auth = Account.sign_authorization({"chainId": r.chain, "address": _checksum(w1), "nonce": r.nonce(v.address)}, v.secret)
    r.included("EIP-7702 delegation, ECDSA still on", r.send(r.classic(r.funder, sink, 0, gas=400000, auths=[auth])), check=lambda _: indicator(r, v.address, "00", w1))
    r.included("delegated: the ECDSA key sets the leanSPHINCS key", r.send(r.classic(v, v.address, data=b"\3" + k3.key, gas=500000)),
               check=lambda _: has_key(r, v.address, 0, wallet_words(k3.key)))
    r.included("delegated: the wallet turns ECDSA off (SETSELFDELEGATE)", r.send(r.classic(v, v.address, data=b"\2" + w1, gas=200000)), check=lambda _: indicator(r, v.address, "01", w1))
    ecdsa_is_off(v, "SETSELFDELEGATE")
    r.included("leanSPHINCS key controls the EIP-7702 account", r.send(r.frame(v.address, [k3], [self_verify(), ping]).raw()), [1, 1, 1])


def selfcheck():
    import selfcheck as S
    results = []

    def row(name, ok, detail=""):
        results.append(ok)
        print(f"{'PASS' if ok else 'FAIL':5} {name}" + (f"  | {detail}" if detail else ""), flush=True)
    S.run(row)
    print(f"\n{sum(results)} of {len(results)} without a failure")
    return 0 if all(results) else 1


def main():
    home = os.environ.get("HEGOTA_HOME", str(Path.home() / "work/hegota"))
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--node", default="http://127.0.0.1:8671", help="the fukuii node under test")
    p.add_argument("--beacon", default="http://127.0.0.1:5072", help="its consensus client")
    p.add_argument("--reference", default="https://rpc.hegota-devnet-1.ethpandaops.io/")
    p.add_argument("--wallet", default=f"{home}/secrets/funder.json", help='0600 JSON file: {"key": hex, "seed": hex}')
    p.add_argument("--out", default=f"{home}/results/devnet-1")
    p.add_argument("--chain-id", type=int, default=CHAIN)
    p.add_argument("--bogota", type=int, default=BOGOTA, help="the fork's timestamp")
    p.add_argument("--run", help="a run id; the same id gives the same test accounts")
    sub = p.add_subparsers(dest="command", required=True)
    sub.add_parser("selfcheck")
    pre = sub.add_parser("preflight")
    pre.add_argument("--blocks", type=int, default=20)
    pre.add_argument("--no-send", action="store_true", help="read only: leave out the two transactions the pool must refuse")
    sub.add_parser("frames")
    sub.add_parser("keys")
    import pqreg
    import safe
    import safe1271
    import staking
    pqreg.add_commands(sub)
    staking.add_commands(sub)
    safe.add_commands(sub)
    safe1271.add_commands(sub)
    args = p.parse_args()
    if args.command == "selfcheck":
        return selfcheck()
    r = Run(args)
    {"preflight": preflight, "frames": frames, "keys": keys, **pqreg.COMMANDS, **staking.COMMANDS, **safe.COMMANDS, **safe1271.COMMANDS}[args.command](r)
    return r.finish()


if __name__ == "__main__":
    sys.exit(main())
