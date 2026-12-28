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
from pathlib import Path

import rlp
from eth_account import Account
from eth_utils import keccak, to_checksum_address

GENESIS = "0x4ae796ad25dfc961be00469749ee356b1433acdde5d13e6b0befa019514663e8"
CHAIN_ID = 655271796
DOC_FORK_IDS = (0x3E50E531, 0x259DAE6B)  # the runbook's values for --wasp-block 100; the checks derive theirs per EIP-2124
CALL_GAS = 200_000
GWEI = 10**9


class Refused(Exception):
    pass


class Rpc:
    def __init__(self, url):
        self.url = url

    def batch(self, calls, retry=True):
        q = [{"jsonrpc": "2.0", "id": i, "method": m, "params": list(p)} for i, (m, *p) in enumerate(calls)]
        req = urllib.request.Request(self.url, json.dumps(q).encode(), {"content-type": "application/json"})
        for attempt in range(4 if retry else 1):
            try:
                out = json.load(urllib.request.urlopen(req, timeout=60))
                return sorted(out, key=lambda r: r["id"])
            except urllib.error.HTTPError as e:
                try:
                    out = json.loads(e.read())
                    return sorted(out if isinstance(out, list) else [out] * len(q), key=lambda x: x.get("id") or 0)
                except ValueError:
                    if attempt == (3 if retry else 0):
                        raise e from None
                    time.sleep(2)
            except (OSError, ValueError):
                if attempt == (3 if retry else 0):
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
        accts = json.loads(Path(args.accounts).read_text())
        self.keys = [bytes.fromhex(x["privateKey"].removeprefix("0x")) for x in accts]  # only privateKey is read  # never printed
        self.addr = [Account.from_key(k).address for k in self.keys]
        self.run = time.strftime("%m%d%H%M%S", time.gmtime())
        self.beneficiary = to_checksum_address(keccak(f"wasp-check-beneficiary/{self.run}".encode())[12:])
        self.nonces = {}
        self.receipts = {}
        self.fork_ids = (fork_id(GENESIS, []), fork_id(GENESIS, [self.wasp]))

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
        """Send once. After a transport failure, look the hash up before sending again; "already known" is success."""
        raw, h = hx(signed.raw_transaction), hx(signed.hash)
        for attempt in range(3):
            try:
                r = self.n1.batch([("eth_sendRawTransaction", raw)], retry=False)[0]
            except OSError:
                time.sleep(2)
                if self.n1("eth_getTransactionByHash", h):
                    return h
                continue
            if r.get("error"):
                msg = r["error"].get("message", "")
                if attempt > 0 and ("already known" in msg or "known transaction" in msg or "nonce too low" in msg):
                    return h
                raise Refused(msg)
            return r["result"]
        raise TimeoutError(f"eth_sendRawTransaction {h}: no answer from {self.a.rpc}")

    @staticmethod
    def gate(e, t):
        """Is this refusal the Wasp fork gate for transaction type t, and not some other error?"""
        m = str(e)
        return f"type {t} rejected" in m or "not yet in Wasp" in m

    def receipt(self, h):
        if h not in self.receipts:
            self.receipts[h] = self.wait(h)
        return self.receipts[h]

    def era_reward(self, n):
        """ECIP-1017: the block reward at height n; era = (n-1)//era_length, each era 80% of the one before (integers)."""
        r = self.a.reward
        for _ in range(max(n - 1, 0) // self.a.era_length):
            r = r * 4 // 5
        return r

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
        b, a = self.fork_ids
        doc = " (the runbook's values)" if (b, a) == DOC_FORK_IDS else " (differ from the runbook's 0x3e50e531/0x259dae6b)"
        self.row("fork id values, computed (EIP-2124; the nodes expose none over RPC)", "INFO",
                 f"{b:#010x} with next {self.wasp}, then {a:#010x} with no next{doc}")
        for name, rpc in [("n1", self.n1)] + ([("n2", self.n2)] if self.n2 else []):
            cfg = rpc("eth_config")
            cur, nxt = int(cfg["current"]["activationBlock"], 16), cfg.get("next")
            nx = int(nxt["activationBlock"], 16) if nxt else None
            at = rpc.num("eth_blockNumber")
            fork = rpc("admin_nodeInfo").get("activeFork")
            if at < self.wasp:
                ok = nx == self.wasp and cur < self.wasp and fork != "Wasp"
            else:
                ok = cur == self.wasp and nx is None and fork == "Wasp"
            self.row(f"{name} schedule at head {at}: eth_config current/next and activeFork", ok,
                     f"current {cur}, next {nx}, activeFork {fork} (expected {'next ' + str(self.wasp) + ', not Wasp' if at < self.wasp else 'current ' + str(self.wasp) + ', no next, Wasp'})")
        if self.n2:
            margin = 5
            h = min(self.head(), self.n2.num("eth_blockNumber"))
            if h < self.wasp + margin:
                self.row("peers connected and agree past the Wasp block (fork id accepted)", "SKIP", f"head {h} below {self.wasp + margin}")
            else:
                n = h
                b1, b2 = self.block(n), self.block(n, self.n2)
                p1, p2 = len(self.n1("admin_peers")), len(self.n2("admin_peers"))
                self.row("peers connected and agree past the Wasp block (fork id accepted)", p1 >= 1 and p2 >= 1 and b1["hash"] == b2["hash"],
                         f"peers {p1}/{p2}, block {n} (>= {self.wasp + margin}) {b1['hash']} / {b2['hash']}")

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
        across = [(n, c) for n, c in ommers if n >= self.wasp]
        if across:
            self.row(f"blocks with uncles are accepted at or after block {self.wasp}", "PASS", f"{len(across)} such blocks, first {across[:6]}")
        else:
            self.row(f"blocks with uncles are accepted at or after block {self.wasp}", "NOTE", f"none yet (before it: {ommers[:6]}); needs two miners")
        if ommers:
            self.uncle_across(blocks)
        else:
            self.row("ommer across the boundary", "NOTE", "none in the chain; not exercised")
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
            self.nonces[self.addr[who]] = nonce  # the nonce was not used
            if pre:
                self.row("type 2 refused before Wasp by the fork gate", self.gate(e, 2), f"head {head}: {e}")
            else:
                self.row("type 2 (maxFee 1 gwei, tip 1 gwei) accepted after Wasp", False, f"refused: {e}")
            return
        self.mining(True)
        r = self.receipt(h)
        n = int(r["blockNumber"], 16)
        if pre:  # the pool took it while the head was before Wasp: it is only fine if it was mined at or after the fork
            self.row("type 2 refused before Wasp by the fork gate", "FAIL" if not self.rules_post(r) else "NOTE",
                     f"head {head}: pool accepted {h}, mined in block {n}" + ("" if self.rules_post(r) else " (BEFORE Wasp)") + "; not evidence of refusal")
            if not self.rules_post(r):
                return
        self.row("type 2 mines after Wasp", r["status"] == "0x1" and self.rules_post(r), f"tx {h} block {n}, effectiveGasPrice {int(r['effectiveGasPrice'], 16)}")
        blk = self.n1("eth_getBlockByNumber", hex(n), True)
        cb = blk["miner"]
        rcs = [self.receipt(t["hash"]) for t in blk["transactions"]]
        fees = sum(int(x["gasUsed"], 16) * int(x["effectiveGasPrice"], 16) for x in rcs)
        u = len(blk["uncles"])
        delta = self.balance(cb, n) - self.balance(cb, n - 1)
        era = self.era_reward(n)
        reward = era + u * (era // 32)  # nephew reward: 1/32 per uncle
        uncle_miners = [(self.n1("eth_getUncleByBlockNumberAndIndex", hex(n), hex(i)) or {}).get("miner", "").lower() for i in range(u)]
        eff = int(r["effectiveGasPrice"], 16)
        self.row("block has baseFeePerGas 0 and the tx pays gasPrice == tip", blk["baseFeePerGas"] == "0x0" and eff == GWEI, f"effectiveGasPrice {eff}")
        detail = f"block {n} coinbase {cb}: delta {delta} = reward {reward} (era reward {era}, {u} uncles) + fees {fees} ({len(blk['transactions'])} tx)"
        if cb.lower() in uncle_miners:
            self.row("coinbase gets the full fee (no burn)", "NOTE", "the coinbase also mined an uncle of this block; its reward cannot be separated. " + detail)
        else:
            self.row("coinbase gets the full fee (no burn)", delta == reward + fees, detail)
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
            assert self.receipt(h)["status"] == "0x1", f"deploy of {k} failed"
        rc = self.receipt(sdc[0])
        # call each one
        calls = {}
        for k in ["tstore", "mcopy", "basefee", "selfdestruct"]:
            calls[k] = self.send(self.legacy(who, dep[k][1], gas=CALL_GAS))
        res = {k: self.receipt(h) for k, h in calls.items()}
        sd_block = int(res["selfdestruct"]["blockNumber"], 16)
        for k, expect_val in [("tstore", 42), ("mcopy", 0xAAAA << 240)]:
            r = res[k]
            post = self.rules_post(r)
            stored = int(self.n1("eth_getStorageAt", dep[k][1], "0x0", "latest"), 16)
            if post:
                ok = r["status"] == "0x1" and stored == expect_val
                what = "works" if ok else "FAILED"
            else:
                ok = r["status"] == "0x0" and int(r["gasUsed"], 16) == CALL_GAS and stored == 0
                what = "invalid before Wasp" if ok else "WRONG before Wasp"
            self.row(f"{k.upper()} ({'EIP-1153' if k == 'tstore' else 'EIP-5656'}) {what} [tx in block {int(r['blockNumber'], 16)}]", ok,
                     f"call tx {r['transactionHash']} status {r['status']} gasUsed {int(r['gasUsed'], 16)} slot0 {stored:#x}")
        r = res["basefee"]
        self.row(f"BASEFEE (0x48) invalid [tx in block {int(r['blockNumber'], 16)}]", r["status"] == "0x0" and int(r["gasUsed"], 16) == CALL_GAS, f"tx {r['transactionHash']} status {r['status']} gasUsed {int(r['gasUsed'], 16)}")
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
            if before + 2 < self.wasp:
                return self.row("type 4 refused before Wasp by the fork gate", self.gate(e, 4), f"head {before}: {e}")
            return self.row("type 4 (EIP-7702) accepted after Wasp", False, f"refused: {e}")
        self.mining(True)
        r = self.receipt(th)
        bn = int(r["blockNumber"], 16)
        if not self.rules_post(r):
            return self.row("type 4 refused before Wasp by the fork gate", False, f"mined at block {bn}, BEFORE Wasp")
        else:
            if before + 2 < self.wasp:
                self.row("type 4 refused before Wasp by the fork gate", "NOTE", f"head {before}: pool accepted {th}, mined in block {bn} (after Wasp); not evidence of refusal")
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
    ap.add_argument("--accounts", default=str(Path.home() / ".local/share/fukuii-wasp-devnet-0/dev-accounts.json"), help="JSON list of {privateKey} (address optional)")
    ap.add_argument("--wasp-block", type=int, default=100)
    ap.add_argument("--miner-control", action="store_true", help="call miner_start on --rpc when a transaction needs a block")
    ap.add_argument("--past", type=int, default=20, help="mine this many blocks past the fork before the post-Wasp checks")
    ap.add_argument("--era-length", type=int, default=5_000_000, help="ECIP-1017 era length (monetary-policy.era-duration of the chain conf)")
    ap.add_argument("--reward", type=int, default=5 * 10**18, help="first-era block reward in wei (monetary-policy.first-era-block-reward)")
    ap.add_argument("--timeout", type=int, default=3600)
    ap.add_argument("--out", help="write the rows as JSON here")
    args = ap.parse_args()
    c = Check(args)
    try:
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
            if start < c.wasp + 5:  # not already reported at this head
                c.peering()
                c.fork_info()
            c.fee_flow()
            c.type4()
            c.opcodes()
        c.scan()
        bad = [r for r in c.rows if r["result"] == "FAIL"]
        print(f"\n{len(c.rows) - len(bad)} of {len(c.rows)} rows without a failure")
    finally:
        if args.out:
            Path(args.out).write_text(json.dumps({"run": c.run, "rows": c.rows}, indent=1))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
