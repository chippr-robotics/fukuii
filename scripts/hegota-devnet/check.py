#!/usr/bin/env python3
"""Validate a fukuii node against hegota-devnet-0 with real transactions. See README.md.

  check.py preflight            no funds: eth_config, codec, hashes and proofs of live frame transactions
  check.py frames               transfers, frame transactions, leanSPHINCS proofs, atomic batches, a sponsor
  check.py keys                 account upgrade, ECDSA revocation, post-quantum key rotation, redelegation, EIP-7702 route
  check.py stake [--count N]    32 ETH deposits (and --extra ETH on each); prints the validators
  check.py unstake ...          EIP-7002 partial withdrawal or exit, EIP-7251 consolidation
  check.py staking-status       the validators of this wallet on the consensus layer
  check.py safe                 Safe v1.4.1 multisig whose owners move to leanSPHINCS: what still signs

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
from eth_account import Account
from eth_hash.auto import keccak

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
    def __init__(self, args):
        self.node, self.ref = Rpc(args.node), Rpc(args.reference)
        self.args, self.rows = args, []
        self.chain = self.node.num("eth_chainId")
        if self.chain != 705632405:
            sys.exit(f"the node is on chain {self.chain}, not hegota-devnet-0 (705632405)")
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

    def nonce(self, a):
        return self.node.num("eth_getTransactionCount", hx(a), "latest")

    def balance(self, a):
        return self.node.num("eth_getBalance", hx(a), "latest")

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

    def need(self, ether):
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
    head = min(r.node.num("eth_blockNumber"), r.ref.num("eth_blockNumber")) - 2
    for h in (0, head // 2, head):
        x, y = (norm(c("eth_getBlockByNumber", hex(h), False)) for c in (r.node, r.ref))
        bad = [k for k in ("hash", "stateRoot", "receiptsRoot", "requestsHash", "blockAccessListHash") if x.get(k) != y.get(k)]
        r.row(f"block {h} equal", not bad, ", ".join(bad))
    seen = claims = 0
    bad = []
    for n in range(max(head - r.args.blocks, 0), head):
        for t in r.node("eth_getBlockByNumber", hex(n), True)["transactions"]:
            if t["type"] != "0x6":
                continue
            raw = bytes.fromhex(r.node("eth_getRawTransactionByHash", t["hash"])[2:])
            tx, seen = F.decode(raw), seen + 1
            if tx.raw() != raw or hx(tx.hash()) != t["hash"]:
                bad.append(t["hash"])
            for f in tx.frames:
                if f.mode == F.PROOF and f.target in (F.SECP, F.LEAN):
                    claims += 1
                    if not F.verify_claim(f, tx.sig_hash()):
                        bad.append("claim " + t["hash"])
    r.row(f"{seen} live frame txs re-encode and re-hash; {claims} claims verify outside fukuii", seen > 0 and not bad, str(bad[:3]) if bad else "")
    k = F.Secp(keccak(b"unfunded"))
    tail = transfer(k.address, 0, 0)
    r.refused("an absent sender needs state gas for its creation", r.frame(k.address, [k], [self_verify(), tail]).raw(), ("state gas",))
    create = F.Frame(F.VERIFY, F.BOTH, None, 25000, F.NEW_ACCOUNT_STATE)
    r.refused("a valid but unfunded frame tx is refused for its balance only", r.frame(k.address, [k], [create, tail]).raw(), ("fund", "balance"))


# --- frames ------------------------------------------------------------------------------------------------------------


def frames(r: Run):
    r.need(2)
    a, pays, sink = r.child("a"), r.child("sponsor"), r.child("sink").address
    lean = r.lean("a")
    r.included("EIP-1559 transfer", r.send(r.classic(r.funder, a.address, 10**17, gas=250000)))
    r.fund({pays.address: 10**17})
    W = 10**12

    tx = r.frame(a.address, [a], [self_verify(), transfer(sink, W)])
    h = r.send(tx.raw())
    r.row("the node's hash is EIP-8141's two-part hash", h == hx(tx.hash()), h)
    r.included("frame transfer, secp256k1 proof, default code", h, [1, 1, 1],
               check=lambda _: [(r.balance(sink) == W, "the sink did not receive the value")])

    tx = r.frame(a.address, [a, lean], [self_verify(), transfer(sink, W)])
    r.included("frame transfer carrying a leanSPHINCS proof as well", r.send(tx.raw()), [1, 1, 1, 1])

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

    spent = r.balance(a.address)
    tx = r.frame(a.address, [a, pays], [self_verify(F.EXECUTION), F.Frame(F.VERIFY, F.PAYMENT, pays.address, 25000), transfer(sink, 0, 0)])
    r.included("sponsored: another account pays", r.send(tx.raw()), [1, 1, 1, 1, 1], check=lambda x: [
        (x["payer"].lower() == hx(pays.address), f"payer {x['payer']}"), (r.balance(a.address) == spent, "the sender paid")])

    # Refusals. None is valid in a block, so a public devnet can only show the pool's answer.
    body = [self_verify(), transfer(sink, W, 0)]
    good = r.frame(a.address, [a, lean], body)

    def flip(t, i, at):
        f = t.frames[i]
        d = bytearray(f.data)
        d[at] ^= 1
        return replace(t, frames=t.frames[:i] + (replace(f, data=bytes(d)),) + t.frames[i + 1:])

    proof = ("proof", "claim", "signature", "verif")
    r.refused("refused: one bit flipped in the leanSPHINCS signature", flip(good, 1, 3000).raw(), proof)
    r.refused("refused: leanSPHINCS key is not the public key's hash", flip(good, 1, 0).raw(), proof)
    r.refused("refused: one bit flipped in the secp256k1 proof", flip(good, 0, 80).raw(), proof)
    r.refused("refused: body changed after signing", replace(good, frames=good.frames[:-1] + (replace(good.frames[-1], value=2 * W),)).raw(), proof)
    r.refused("refused: no proof of the sender", r.frame(a.address, [lean], body).raw(), ("approv", "verify", "prefix", "claim", "revert"))
    n = r.nonce(a.address)
    r.refused("refused: nonce already used", r.frame(a.address, [a], body, nonce=n - 1).raw(), ("nonce",))
    r.refused("refused: non-empty nonce_keys", r.frame(a.address, [a], body, nonce_keys=(b"\1",)).raw(), ("nonce", "key", "decode", "rlp", "invalid"))
    late = F.Frame(F.VERIFY, 0, F.EXPIRY, 30000, data=(int(time.time()) - 600).to_bytes(8, "big"))
    r.refused("refused: expiry deadline in the past", r.frame(a.address, [a], [late, *body]).raw(), ("expir", "deadline"))
    r.refused("refused: 100,000 verification gas exceeded", r.frame(a.address, [a], [self_verify(gas=98000), body[1]]).raw(), ("gas", "verify"))
    wrong = F.build(1, n, a.address, [a], body, r.base_fee())
    r.refused("refused: another chain's id", wrong.raw(), ("chain",))
    blob = r.frame(a.address, [a], body, blobs=(b"\1" + bytes(31),))
    try:
        r.send(blob.raw())
        r.row("blob-carrying frame tx", False, "admitted: fukuii refuses these by the owner's decision (B-901)")
    except Refused as e:
        r.row("blob-carrying frame tx", "XFAIL", f"known deviation (B-901), refused: {e}")
    r.row("no refused tx moved the nonce", r.nonce(a.address) == n, f"nonce {n}")


# --- accounts and keys -------------------------------------------------------------------------------------------------


def ecrecover(r, k, digest):
    p = k.prove(digest)
    data = digest + (27 + p[0]).to_bytes(32, "big") + p[1:]
    ours, theirs = (c("eth_call", {"to": ECRECOVER, "data": hx(data)}, "latest") for c in (r.node, r.ref))
    return ours, theirs


def deploy(r, name):
    """The wallet's code at a fresh address."""
    rc = r.included(name, r.send(r.classic(r.funder, data=F.initcode(F.WALLET))))
    addr = bytes.fromhex(rc["contractAddress"][2:])
    if r.code(addr) != hx(F.WALLET):
        sys.exit("the deployed wallet's code is not the assembled code")
    return addr


def indicator(r, a, prefix, delegate):
    want = "0xef01" + prefix + delegate.hex()
    got, ref = r.code(a), r.ref("eth_getCode", hx(a), "latest")
    return [(got == want, f"code {got}, expected {want}"), (ref.lower() == want, f"reference code {ref}, expected {want}")]


def keys(r: Run):
    r.need(2)
    w1, w2 = deploy(r, "deploy the test wallet"), deploy(r, "deploy a second copy")
    u, v, sink = r.child("upgrade"), r.child("7702"), r.child("sink2").address
    k1, k2, k3 = r.lean("k1"), r.lean("k2"), r.lean("k3")
    r.fund({u.address: 10**17, v.address: 10**17, sink: 1})
    ping = F.Frame(F.SENDER, 0, sink, 30000, 0, 10**12)

    digest = keccak(b"hegota key check")
    addr = hx(u.address.rjust(32, b"\0"))
    got = ecrecover(r, u, digest)
    r.row("before: ecRecover returns the account", got == (addr, addr), f"node {got[0]} reference {got[1]}")

    def upgrade(setup, delegate=w1):
        return [self_verify(), F.Frame(F.SENDER, F.BATCH, None, 15000, F.AUTH_STATE, data=F.SET_DELEGATE + delegate),
                F.Frame(F.SENDER, 0, None, 60000, 200000, data=setup)]

    # A failed setup must leave the account as it was: ECDSA still on, no code.
    tx = r.frame(u.address, [u, k1], upgrade(b"\1" + k2.key))
    r.included("upgrade with a setup that fails: the delegation is undone", r.send(tx.raw()), [1, 1, 1, 1, 0], status="0x0",
               check=lambda _: [(r.code(u.address) == "0x", "the account kept a delegation")])
    r.included("after the failed upgrade the ECDSA key still sends", r.send(r.classic(u, sink, 1, gas=60000)))

    tx = r.frame(u.address, [u, k1], upgrade(b"\1" + k1.key))
    r.included("UPGRADE: set-delegate and leanSPHINCS key in one batch", r.send(tx.raw()), [1] * 5,
               check=lambda _: indicator(r, u.address, "01", w1))

    def ecdsa_is_off(who, label):
        n = r.nonce(who.address)
        r.refused(f"REVOKED ({label}): EIP-1559 tx signed by the old key", r.classic(who, sink, 1, gas=60000), ("3607", "code", "eoa", "disabled", "delegat"))
        r.refused(f"REVOKED ({label}): frame tx proven by the old key only", r.frame(who.address, [who], [self_verify(), ping]).raw(), ("approv", "verify", "prefix", "revert", "valid"))
        x = ecrecover(r, who, digest)
        r.row(f"REVOKED ({label}): ecRecover returns nothing (EIP-8151)", x == ("0x", "0x"), f"node {x[0]} reference {x[1]}")
        auth = Account.sign_authorization({"chainId": r.chain, "address": _checksum(w2), "nonce": n}, who.secret)
        code = r.code(who.address)
        r.included(f"REVOKED ({label}): an EIP-7702 authorization by the old key is skipped",
                   r.send(r.classic(r.funder, sink, 0, gas=400000, auths=[auth])),
                   check=lambda _: [(r.code(who.address) == code, "the authorization changed the code"), (r.nonce(who.address) == n, "the authorization moved the nonce")])

    ecdsa_is_off(u, "set-delegate")
    r.included("leanSPHINCS key alone controls the account", r.send(r.frame(u.address, [k1], [self_verify(), ping]).raw()), [1, 1, 1])

    tx = r.frame(u.address, [k1, k2], [self_verify(), F.Frame(F.SENDER, 0, None, 60000, 200000, data=b"\1" + k2.key)])
    r.included("ROTATE the leanSPHINCS key", r.send(tx.raw()), [1, 1, 1, 1], check=lambda _: [
        (r.node("eth_getStorageAt", hx(u.address), "0x0", "latest") == hx(k2.key), "slot 0 is not the new key")])
    r.refused("REVOKED: frame tx proven by the rotated-out leanSPHINCS key", r.frame(u.address, [k1], [self_verify(), ping]).raw(), ("approv", "verify", "prefix", "revert", "valid"))
    r.included("the new leanSPHINCS key works", r.send(r.frame(u.address, [k2], [self_verify(), ping]).raw()), [1, 1, 1])

    tx = r.frame(u.address, [k2], [self_verify(), F.Frame(F.SENDER, 0, None, 60000, data=b"\2" + w2)])
    r.included("REDELEGATE through SETSELFDELEGATE, ECDSA stays off", r.send(tx.raw()), [1, 1, 1], check=lambda _: indicator(r, u.address, "01", w2))
    r.included("the key survives the redelegation", r.send(r.frame(u.address, [k2], [self_verify(), ping]).raw()), [1, 1, 1])

    # The other way in: an EIP-7702 delegation first, ECDSA turned off later by the wallet.
    auth = Account.sign_authorization({"chainId": r.chain, "address": _checksum(w1), "nonce": r.nonce(v.address)}, v.secret)
    r.included("EIP-7702 delegation, ECDSA still on", r.send(r.classic(r.funder, sink, 0, gas=400000, auths=[auth])), check=lambda _: indicator(r, v.address, "00", w1))
    r.included("delegated: the ECDSA key sets the leanSPHINCS key", r.send(r.classic(v, v.address, data=b"\3" + k3.key, gas=400000)))
    r.included("delegated: the wallet turns ECDSA off (SETSELFDELEGATE)", r.send(r.classic(v, v.address, data=b"\2" + w1, gas=200000)), check=lambda _: indicator(r, v.address, "01", w1))
    ecdsa_is_off(v, "SETSELFDELEGATE")
    r.included("leanSPHINCS key controls the EIP-7702 account", r.send(r.frame(v.address, [k3], [self_verify(), ping]).raw()), [1, 1, 1])


def main():
    home = os.environ.get("HEGOTA_HOME", str(Path.home() / "work/hegota"))
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--node", default="http://127.0.0.1:8671", help="the fukuii node under test")
    p.add_argument("--beacon", default="http://127.0.0.1:5072", help="its consensus client")
    p.add_argument("--reference", default="https://rpc.hegota-devnet-0.ethpandaops.io/")
    p.add_argument("--wallet", default=f"{home}/secrets/funder.json", help='0600 JSON file: {"key": hex, "seed": hex}')
    p.add_argument("--out", default=f"{home}/results")
    p.add_argument("--run", help="a run id; the same id gives the same test accounts")
    sub = p.add_subparsers(dest="command", required=True)
    sub.add_parser("preflight").add_argument("--blocks", type=int, default=20)
    sub.add_parser("frames")
    sub.add_parser("keys")
    import safe
    import safe1271
    import staking
    staking.add_commands(sub)
    safe.add_commands(sub)
    safe1271.add_commands(sub)
    args = p.parse_args()
    r = Run(args)
    {"preflight": preflight, "frames": frames, "keys": keys, **staking.COMMANDS, **safe.COMMANDS, **safe1271.COMMANDS}[args.command](r)
    return r.finish()


if __name__ == "__main__":
    sys.exit(main())
