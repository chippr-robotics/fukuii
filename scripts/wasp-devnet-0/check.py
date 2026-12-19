#!/usr/bin/env python3
"""Check a fukuii node (or two) against wasp-devnet-0 across the Wasp fork. See README.md.

  check.py --rpc http://127.0.0.1:18546 --rpc2 http://127.0.0.1:18547 --accounts dev-accounts.json

Run it as `python3 -I check.py ...` with a Python that has eth_account (>= 0.13, for type 4 transactions).

The script is re-runnable against a live devnet. Whatever the head is, it:
  * scans every header from 0 to the head (no baseFeePerGas before Wasp, baseFeePerGas 0 from it, gas limit not doubled);
  * checks eth_config, admin_nodeInfo's activeFork and the fork id values (computed, EIP-2124) against the head;
  * sends its transactions (opcode contracts, a type 2 transaction, a type 4 transaction) and judges each one by the
    rules of the block it was mined in: before Wasp the opcodes are invalid and type 2/4 are refused, after it they work;
  * reports uncles included across the boundary.
Checks that need the chain to be before Wasp (refusal of type 2/4, the pre-Wasp behaviour of the opcodes) run only when
the head is far enough below the fork block; otherwise they are reported SKIP. Start the miner after launching the
script (or let --miner-control start it) for a full run from a fresh devnet.

The dev keys are read from the --accounts file inside this script and never printed. Every address printed is public.
"""

import argparse
import json
import sys
import time
import urllib.error
import urllib.request
import zlib

import rlp
from eth_account import Account
from eth_utils import keccak, to_checksum_address

GENESIS = "0xa50b10e17b496243b4d9b8b8b2108e082e808ef926ce2a8ce8994fda10c48cc0"
CHAIN_ID = 0xEECC
FORK_ID_BEFORE, FORK_ID_AFTER = 0x7BA3B4DA, 0x1C8C3132
GWEI = 10**9
REWARD0 = 5 * 10**18  # ECIP-1017 era 0; the devnet's era is 10,000 blocks


class Refused(Exception):
    pass


class Rpc:
    def __init__(self, url):
        self.url = url

    def batch(self, calls):
        q = [{"jsonrpc": "2.0", "id": i, "method": m, "params": list(p)} for i, (m, *p) in enumerate(calls)]
        req = urllib.request.Request(self.url, json.dumps(q).encode(), {"content-type": "application/json"})
        for attempt in range(4):
            try:
                out = json.load(urllib.request.urlopen(req, timeout=60))
                return sorted(out, key=lambda r: r["id"])
            except urllib.error.HTTPError as e:
                try:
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


def unhex(s):
    return bytes.fromhex(s[2:])


def create_address(sender, nonce):
    return to_checksum_address(keccak(rlp.encode([unhex(sender.lower()), nonce]))[12:])


def fork_id(genesis, blocks):
    crc = zlib.crc32(unhex(genesis))
    for b in blocks:
        crc = zlib.crc32(b.to_bytes(8, "big"), crc)
    return crc


# --- tiny EVM programs. Each is runtime code; init(runtime) returns initcode that deploys it. ---


def init(runtime, selfdestruct_to=None):
    if selfdestruct_to is not None:  # initcode that selfdestructs: created and destroyed in one transaction
        return bytes([0x73]) + unhex(selfdestruct_to.lower()) + bytes([0xFF])
    n = len(runtime)
    # PUSH1 n DUP1 PUSH1 0x0c PUSH1 0 CODECOPY PUSH1 0 RETURN, then the runtime
    return bytes([0x60, n, 0x80, 0x60, 0x0B, 0x60, 0x00, 0x39, 0x60, 0x00, 0xF3]) + runtime


TSTORE_RT = bytes.fromhex("602a60005d" "60005c600055" "60005c600052" "60206000f3")  # tstore(0,42); sstore(0,tload(0)); return it
MCOPY_RT = bytes.fromhex("60aa600053" "600160006001" "5e" "600051600055" "60206000f3")  # mem[1]=mem[0]=aa via MCOPY; sstore(0,mload(0))
BASEFEE_RT = bytes.fromhex("48600055" "00")  # BASEFEE: invalid before and after Wasp (EIP-3198 is deferred)
DELEGATE_RT = bytes.fromhex("6077600055" "30600052" "60206000f3")  # sstore(0,0x77); return address(this)


def selfdestruct_rt(beneficiary):
    return bytes([0x73]) + unhex(beneficiary.lower()) + bytes([0xFF])


class Check:
    def __init__(self, args):
        self.a = args
        self.n1 = Rpc(args.rpc)
        self.n2 = Rpc(args.rpc2) if args.rpc2 else None
        self.rows = []
        self.wasp = args.wasp_block
        accts = json.loads(open(args.accounts).read())
        self.keys = [bytes.fromhex(x["privateKey"].removeprefix("0x")) for x in accts]  # never printed
        self.addr = [Account.from_key(k).address for k in self.keys]
        self.run = time.strftime("%m%d%H%M%S", time.gmtime())
        self.beneficiary = to_checksum_address(keccak(f"wasp-check-beneficiary/{self.run}".encode())[12:])
        self.nonces = {}

    # --- reporting ---

    def row(self, name, ok, detail=""):
        res = ok if isinstance(ok, str) else "PASS" if ok else "FAIL"
        self.rows.append({"check": name, "result": res, "detail": detail})
        print(f"{res:5} {name}" + (f"  | {detail}" if detail else ""), flush=True)
        return res == "PASS"

    # --- chain helpers ---

    def head(self):
        return self.n1.num("eth_blockNumber")

    def block(self, n, rpc=None):
        return (rpc or self.n1)("eth_getBlockByNumber", n if isinstance(n, str) else hex(n), False)

    def balance(self, a, n="latest"):
        return self.n1.num("eth_getBalance", a, n if isinstance(n, str) else hex(n))

    def code(self, a):
        return self.n1("eth_getCode", a, "latest")

    def mining(self, on):
        if not self.a.miner_control:
            return
        try:
            self.n1("miner_start" if on else "miner_stop")
        except Refused as e:
            print(f"      (miner control refused: {e})")

    def next_nonce(self, who):
        a = self.addr[who]
        n = max(self.nonces.get(a, 0), self.n1.num("eth_getTransactionCount", a, "pending"))
        self.nonces[a] = n + 1
        return n

    def send(self, signed):
        return self.n1("eth_sendRawTransaction", hx(signed.raw_transaction))

    def legacy(self, who, to, data=b"", value=0, gas=300_000, gas_price=2 * GWEI, nonce=None):
        tx = {"chainId": CHAIN_ID, "nonce": self.next_nonce(who) if nonce is None else nonce, "gas": gas,
              "gasPrice": gas_price, "value": value, "data": data}
        if to:
            tx["to"] = to
        return Account.sign_transaction(tx, self.keys[who])

    def wait(self, h, seconds=600):
        end = time.time() + seconds
        while time.time() < end:
            r = self.n1("eth_getTransactionReceipt", h)
            if r:
                return r
            time.sleep(1.5)
        raise TimeoutError(f"no receipt for {h} in {seconds}s (is a miner running?)")

    def rules_post(self, receipt):
        return int(receipt["blockNumber"], 16) >= self.wasp

    # --- 1. peering and heads ---

    def peering(self):
        if not self.n2:
            return self.row("peering", "SKIP", "no --rpc2")
        p1, p2 = self.n1("admin_peers"), self.n2("admin_peers")
        self.row("both nodes have a peer", len(p1) >= 1 and len(p2) >= 1, f"n1 sees {len(p1)}, n2 sees {len(p2)}")
        for _ in range(60):
            h1, h2 = self.head(), self.n2.num("eth_blockNumber")
            if abs(h1 - h2) <= 1:
                break
            time.sleep(2)
        n = min(h1, h2)
        b1, b2 = self.block(n), self.block(n, self.n2)
        self.row("same block at the common height", b1["hash"] == b2["hash"], f"block {n} {b1['hash']} (heads {h1}/{h2})")
        g = self.block(0)["hash"]
        self.row("genesis hash and chain id", g == GENESIS and self.n1.num("eth_chainId") == CHAIN_ID,
                 f"{g}, chain {self.n1.num('eth_chainId')}, net {self.n1('net_version')}")

    # --- 2. fork id and eth_config ---

    def fork_info(self):
        self.row("fork id values (EIP-2124, computed from the genesis and block 300)",
                 fork_id(GENESIS, []) == FORK_ID_BEFORE and fork_id(GENESIS, [self.wasp]) == FORK_ID_AFTER,
                 f"{fork_id(GENESIS, []):#010x} next {self.wasp}, then {fork_id(GENESIS, [self.wasp]):#010x} with no next")
        h = self.head()
        for name, rpc in [("n1", self.n1)] + ([("n2", self.n2)] if self.n2 else []):
            cfg = rpc("eth_config")
            cur, nxt = int(cfg["current"]["activationBlock"], 16), cfg.get("next")
            nx = int(nxt["activationBlock"], 16) if nxt else None
            at = rpc.num("eth_blockNumber")
            fork = rpc("admin_nodeInfo").get("activeFork")
            if at < self.wasp:
                ok = nx == self.wasp and cur < self.wasp
            else:
                ok = cur == self.wasp and nx is None
            self.row(f"{name} eth_config at head {at}", ok, f"current {cur}, next {nx}, activeFork {fork}")
        if self.n2:
            self.row("fork id accepted by the peer across the boundary (peers connected)",
                     len(self.n1("admin_peers")) >= 1, f"head {h}; a fork id mismatch refuses the handshake")

    # --- 3. headers, base fee, gas limit, uncles ---

    def scan(self):
        h = self.head()
        blocks = []
        for lo in range(0, h + 1, 200):
            rs = self.n1.batch([("eth_getBlockByNumber", hex(n), False) for n in range(lo, min(h, lo + 199) + 1)])
            blocks += [r["result"] for r in rs]
        bad_pre = [int(b["number"], 16) for b in blocks if int(b["number"], 16) < self.wasp and b.get("baseFeePerGas") is not None]
        post = [b for b in blocks if int(b["number"], 16) >= self.wasp]
        bad_post = [int(b["number"], 16) for b in post if b.get("baseFeePerGas") != "0x0"]
        self.row(f"no baseFeePerGas in blocks 0..{min(h, self.wasp - 1)}", not bad_pre, f"violations {bad_pre[:5]}" if bad_pre else f"{min(h + 1, self.wasp)} blocks")
        if post:
            self.row(f"baseFeePerGas == 0x0 on every block {self.wasp}..{h}", not bad_post,
                     f"violations {bad_post[:5]}" if bad_post else f"{len(post)} blocks")
            if h >= self.wasp:
                g0, g1 = int(blocks[self.wasp - 1]["gasLimit"], 16), int(blocks[self.wasp]["gasLimit"], 16)
                self.row("gas limit not doubled at the fork (elasticity 1)", abs(g1 - g0) <= g0 // 1024 + 1, f"{g0} -> {g1}")
        else:
            self.row("post-Wasp headers", "SKIP", "head below the fork block")
        ommers = [(int(b["number"], 16), len(b["uncles"])) for b in blocks if b["uncles"]]
        if ommers:
            across = [(n, c) for n, c in ommers if n >= self.wasp]
            self.row("ommers included", "PASS" if ommers else "NOTE",
                     f"blocks with uncles {ommers[:12]}; at or after {self.wasp}: {across[:8]}")
            self.uncle_across(blocks)
        else:
            self.row("ommer across the boundary", "NOTE", "none in the chain (one miner, no competing blocks); not exercised")
        return blocks

    def uncle_across(self, blocks):
        hit = []
        for b in blocks:
            n = int(b["number"], 16)
            for i in range(len(b["uncles"])):
                u = self.n1("eth_getUncleByBlockNumberAndIndex", hex(n), hex(i))
                if u:
                    hit.append((n, int(u["number"], 16)))
        cross = [(n, un) for n, un in hit if n >= self.wasp and un < self.wasp]
        self.row("an ommer from before Wasp included at or after Wasp", "PASS" if cross else "NOTE",
                 f"(including block, uncle number): {cross[:6]}" if cross else f"none straddles the boundary; uncles near it (including block, uncle number): {[x for x in hit if x[1] >= self.wasp - 8][:8]}")

    # --- 4. coinbase and fees ---

    def fee_flow(self):
        who = 0
        nonce = self.next_nonce(who)
        tx = {"chainId": CHAIN_ID, "nonce": nonce, "gas": 21_000, "to": self.beneficiary, "value": 1,
              "maxFeePerGas": GWEI, "maxPriorityFeePerGas": GWEI, "type": 2}
        s = Account.sign_transaction(tx, self.keys[who])
        head = self.head()
        pre = head + 2 < self.wasp
        try:
            h = self.send(s)
        except Refused as e:
            h = None
            if pre:
                self.row("type 2 refused before Wasp", True, f"head {head}: {e}")
            else:
                self.row("type 2 (maxFee 1 gwei, tip 1 gwei) accepted after Wasp", False, f"refused: {e}")
            if pre:
                self.nonces[self.addr[who]] = nonce  # the nonce was not used
            return
        if pre:  # accepted by the pool while the chain is before Wasp: it must never be mined before the fork
            self.mining(True)
            r = self.wait(h)
            self.row("type 2 refused before Wasp", self.rules_post(r), f"head {head}: pool accepted {h}, mined in block {int(r['blockNumber'], 16)}")
            return
        self.mining(True)
        r = self.wait(h)
        n = int(r["blockNumber"], 16)
        self.row("type 2 mines after Wasp", r["status"] == "0x1" and self.rules_post(r), f"tx {h} block {n}, effectiveGasPrice {int(r['effectiveGasPrice'], 16)}")
        blk = self.n1("eth_getBlockByNumber", hex(n), True)
        cb = blk["miner"]
        fees = sum(int(self.n1("eth_getTransactionReceipt", t["hash"])["gasUsed"], 16) * int(self.n1("eth_getTransactionReceipt", t["hash"])["effectiveGasPrice"], 16) for t in blk["transactions"])
        u = len(blk["uncles"])
        delta = self.balance(cb, n) - self.balance(cb, n - 1)
        reward = REWARD0 * (32 + u) // 32 if n < 10_000 else None
        exp = (reward + fees) if reward is not None else None
        eff = int(r["effectiveGasPrice"], 16)
        self.row("block has baseFeePerGas 0 and the tx pays gasPrice == tip", blk["baseFeePerGas"] == "0x0" and eff == GWEI, f"effectiveGasPrice {eff}")
        self.row("coinbase gets the full fee (no burn)", exp is not None and delta == exp,
                 f"block {n} coinbase {cb}: delta {delta} = reward {reward} + fees {fees} ({len(blk['transactions'])} tx, {u} uncles)")
        debit_ok = self.balance(self.addr[who], n - 1) - self.balance(self.addr[who], n) == int(r["gasUsed"], 16) * eff + 1
        self.row("sender debited exactly gas*price + value", debit_ok, f"gasUsed {int(r['gasUsed'], 16)}")

    # --- 5. opcodes ---

    def opcodes(self):
        who = 0
        base = self.balance(self.beneficiary)
        # deploy
        progs = {"tstore": TSTORE_RT, "mcopy": MCOPY_RT, "basefee": BASEFEE_RT, "selfdestruct": selfdestruct_rt(self.beneficiary)}
        dep = {}
        for k, rt in progs.items():
            nonce = self.next_nonce(who)
            value = 1000 if k == "selfdestruct" else 0
            s = self.legacy(who, None, init(rt), value=value, nonce=nonce)
            dep[k] = (self.send(s), create_address(self.addr[who], nonce))
        nonce = self.next_nonce(who)  # created and destroyed in one transaction
        s = self.legacy(who, None, init(b"", selfdestruct_to=self.beneficiary), value=777, nonce=nonce)
        sdc = (self.send(s), create_address(self.addr[who], nonce))
        self.mining(True)
        for k, (h, _) in dep.items():
            assert self.wait(h)["status"] == "0x1", f"deploy of {k} failed"
        rc = self.wait(sdc[0])
        # call each one
        calls = {}
        for k in ["tstore", "mcopy", "basefee", "selfdestruct"]:
            calls[k] = self.send(self.legacy(who, dep[k][1], gas=200_000))
        res = {k: self.wait(h) for k, h in calls.items()}
        sd_block = int(res["selfdestruct"]["blockNumber"], 16)
        for k, expect_val in [("tstore", 42), ("mcopy", 0xAAAA << 240)]:
            r = res[k]
            post = self.rules_post(r)
            stored = int(self.n1("eth_getStorageAt", dep[k][1], "0x0", "latest"), 16)
            if post:
                ok = r["status"] == "0x1" and stored == expect_val
                what = "works" if ok else "FAILED"
            else:
                ok = r["status"] == "0x0" and stored == 0
                what = "invalid before Wasp" if ok else "WRONG before Wasp"
            self.row(f"{k.upper()} ({'EIP-1153' if k == 'tstore' else 'EIP-5656'}) {what} [tx in block {int(r['blockNumber'], 16)}]", ok,
                     f"call tx {r['transactionHash']} status {r['status']} gasUsed {int(r['gasUsed'], 16)} slot0 {stored:#x}")
        r = res["basefee"]
        self.row(f"BASEFEE (0x48) invalid [tx in block {int(r['blockNumber'], 16)}]", r["status"] == "0x0" and int(r["gasUsed"], 16) == 200_000, f"tx {r['transactionHash']} status {r['status']} gasUsed {int(r['gasUsed'], 16)}")
        # selfdestruct of a pre-existing contract (EIP-6780)
        r = res["selfdestruct"]
        code, bal = self.code(dep["selfdestruct"][1]), self.balance(dep["selfdestruct"][1])
        post = self.rules_post(r)
        if post:
            ok = r["status"] == "0x1" and code != "0x" and bal == 0
            what = "only sweeps (code stays)"
        else:
            ok = r["status"] == "0x1" and code == "0x" and bal == 0
            what = "deletes the contract"
        self.row(f"SELFDESTRUCT of a pre-existing contract {what} [tx in block {sd_block}]", ok,
                 f"tx {r['transactionHash']} contract {dep['selfdestruct'][1]} code {'present' if code != '0x' else 'gone'} balance {bal}")
        # created and destroyed in the same transaction: deleted under both rules
        ok = rc["status"] == "0x1" and self.code(sdc[1]) == "0x" and self.balance(sdc[1]) == 0
        self.row(f"SELFDESTRUCT in the creating transaction deletes the contract [tx in block {int(rc['blockNumber'], 16)}]", ok,
                 f"tx {sdc[0]} would-be address {sdc[1]} code {'gone' if self.code(sdc[1]) == '0x' else 'present'}")
        got = self.balance(self.beneficiary) - base
        self.row("beneficiary received both sweeps (1000 + 777 wei)", got == 1777, f"{self.beneficiary} gained {got}")

    # --- 6. EIP-7702 ---

    def type4(self):
        who = 0
        # a target contract, deployed with a legacy tx
        nonce = self.next_nonce(who)
        h = self.send(self.legacy(who, None, init(DELEGATE_RT), nonce=nonce))
        target = create_address(self.addr[who], nonce)
        # a throwaway child, funded by a dev account
        child = Account.create(f"wasp-check/{self.run}")
        self.mining(True)
        pre = self.head() + 3 < self.wasp
        fund = self.send(self.legacy(who, child.address, value=10**17, gas=21_000))
        self.wait(h)
        self.wait(fund)
        auth = child.sign_authorization({"chainId": CHAIN_ID, "address": target, "nonce": 0})
        tx = {"chainId": CHAIN_ID, "nonce": self.next_nonce(who), "gas": 150_000, "to": child.address, "value": 0,
              "data": b"", "maxFeePerGas": GWEI, "maxPriorityFeePerGas": GWEI, "type": 4, "authorizationList": [auth]}
        s = Account.sign_transaction(tx, self.keys[who])
        before = self.head()
        try:
            th = self.send(s)
        except Refused as e:
            self.nonces[self.addr[who]] -= 1
            if before < self.wasp:
                return self.row("type 4 refused before Wasp", True, f"head {before}: {e}")
            return self.row("type 4 (EIP-7702) accepted after Wasp", False, f"refused: {e}")
        r = self.wait(th)
        bn = int(r["blockNumber"], 16)
        if not self.rules_post(r):
            self.row("type 4 refused before Wasp", False, f"mined at block {bn}")
        else:
            self.row("type 4 mines after Wasp", r["status"] == "0x1", f"tx {th} block {bn} status {r['status']}")
        want = "0xef0100" + target[2:].lower()
        got = self.code(child.address)
        self.row("delegated account holds the 0xef0100 || target designator", got == want and int(self.n1("eth_getTransactionCount", child.address, "latest"), 16) == 1,
                 f"child {child.address} code {got} nonce {self.n1.num('eth_getTransactionCount', child.address, 'latest')}")
        # call through the delegation
        c = self.send(self.legacy(who, child.address, gas=100_000))
        rc = self.wait(c)
        slot = int(self.n1("eth_getStorageAt", child.address, "0x0", "latest"), 16)
        tslot = int(self.n1("eth_getStorageAt", target, "0x0", "latest"), 16)
        ret = self.n1("eth_call", {"to": child.address, "data": "0x"}, "latest")
        self.row("call through the delegation runs the target's code in the child's context",
                 rc["status"] == "0x1" and slot == 0x77 and tslot == 0 and unhex(ret)[-20:] == unhex(child.address.lower()),
                 f"tx {c} child slot0 {slot:#x}, target slot0 {tslot:#x}, address(this) returned {ret[-40:]}")
        # EIP-3607 exemption: the delegated account sends a transaction
        stx = Account.sign_transaction({"chainId": CHAIN_ID, "nonce": 1, "gas": 21_000, "gasPrice": 2 * GWEI,
                                        "to": self.beneficiary, "value": 5}, child.key)
        try:
            sh = self.send(stx)
            r = self.wait(sh)
            self.row("delegated sender accepted (EIP-3607 exemption for 0xef0100 code)", r["status"] == "0x1", f"tx {sh} block {int(r['blockNumber'], 16)}")
        except Refused as e:
            self.row("delegated sender accepted (EIP-3607 exemption for 0xef0100 code)", False, f"refused: {e}")

    # --- wait for the fork ---

    def wait_past(self, n):
        self.mining(True)
        end = time.time() + self.a.timeout
        last = -1
        while time.time() < end:
            h = self.head()
            if h >= n:
                return True
            if h != last and h % 25 == 0:
                print(f"      head {h}, waiting for {n}", flush=True)
                last = h
            time.sleep(3)
        return False


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--rpc", default="http://127.0.0.1:18546", help="node under test (JSON-RPC)")
    ap.add_argument("--rpc2", help="second node (optional)")
    ap.add_argument("--accounts", default="/home/dontpanic/.local/share/fukuii-wasp-devnet-0/dev-accounts.json")
    ap.add_argument("--wasp-block", type=int, default=300)
    ap.add_argument("--miner-control", action="store_true", help="call miner_start on --rpc when a transaction needs a block")
    ap.add_argument("--past", type=int, default=20, help="mine this many blocks past the fork before the post-Wasp checks")
    ap.add_argument("--timeout", type=int, default=3600)
    ap.add_argument("--out", help="write the rows as JSON here")
    args = ap.parse_args()
    c = Check(args)
    print(f"devnet {args.rpc} head {c.head()} client {c.n1('web3_clientVersion')}; run {c.run}; beneficiary {c.beneficiary}")
    c.peering()
    c.fork_info()
    start = c.head()
    if start + 60 < c.wasp:
        c.fee_flow()  # before Wasp: type 2 refused
        c.type4()  # before Wasp: type 4 refused
        c.opcodes()  # before Wasp: opcodes invalid
    else:
        c.row("pre-Wasp checks (type 2/4 refused, opcodes invalid)", "SKIP", f"head {start} is too close to or past block {c.wasp}")
    if not c.wait_past(c.wasp + args.past):
        c.row("chain crosses the Wasp block", False, f"head {c.head()} after {args.timeout}s")
    else:
        c.row("chain crosses the Wasp block", True, f"head {c.head()}; block {c.wasp - 1} {c.block(c.wasp - 1)['hash']}, block {c.wasp} {c.block(c.wasp)['hash']}")
        c.peering()
        c.fork_info()
        c.fee_flow()
        c.type4()
        c.opcodes()
    c.scan()
    bad = [r for r in c.rows if r["result"] == "FAIL"]
    print(f"\n{len(c.rows) - len(bad)} of {len(c.rows)} rows without a failure")
    if args.out:
        open(args.out, "w").write(json.dumps({"run": c.run, "rows": c.rows}, indent=1))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
