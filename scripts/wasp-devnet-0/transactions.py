#!/usr/bin/env python3
"""Every kind of transaction wasp-devnet-0 accepts, and the ones it must refuse, against a live fukuii node.

The cases and their expected results are docs/testing/WASP_DEVNET_0_TEST_PLAN.md. Expected values come from the EIPs and
ECIPs, or are computed here; none is read from fukuii. Transactions go to --rpc only, and every mined one is compared
with the network's explorer, which another client feeds.

    python -I transactions.py --rpc http://127.0.0.1:18546 --preflight      # eth_call only: no key, no transaction
    python -I transactions.py --rpc http://127.0.0.1:18546 --out run.json   # needs an account with about 1 ETC

Needs eth_account 0.13 or later and rlp. Keys are read from --accounts, and never printed.
"""
import argparse, hashlib, json, re, sys, time, urllib.error, urllib.request
from pathlib import Path

import rlp
from eth_account import Account
from eth_keys import keys as eth_keys
from eth_utils import keccak, to_checksum_address

CHAIN_ID = 655271796
GENESIS = "0x4ae796ad25dfc961be00469749ee356b1433acdde5d13e6b0befa019514663e8"
WASP = 100
GWEI = 10**9
ZERO = "0x" + "00" * 20
EXPLORER = "https://explorer.wasp-devnet-0.classix.dev"
BN_P = 21888242871839275222246405745257275088696311157297823662689037894645226208583


class Refused(Exception):
    pass


def http(url, body=None, timeout=30):
    req = urllib.request.Request(url, body, {"content-type": "application/json", "user-agent": "wasp-devnet-0-check"})
    return json.loads(urllib.request.urlopen(req, timeout=timeout).read())


def rpc(url, method, *params):
    r = http(url, json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": list(params)}).encode())
    if r.get("error"):
        raise Refused(r["error"].get("message", str(r["error"])))
    return r["result"]


def w(n):
    return n.to_bytes(32, "big")


def unhex(s):
    return bytes.fromhex(s.removeprefix("0x"))


# --- EVM programs -------------------------------------------------------------------------------------------------

OPS = dict(STOP=0, ADD=1, MUL=2, SUB=3, NOT=0x19, SHL=0x1B, SHR=0x1C, SAR=0x1D, CLZ=0x1E, KECCAK=0x20, ADDRESS=0x30,
           BALANCE=0x31, CODECOPY=0x39, EXTCODESIZE=0x3B, RDSIZE=0x3D, RDCOPY=0x3E, EXTCODEHASH=0x3F, BLOCKHASH=0x40,
           COINBASE=0x41, NUMBER=0x43, DIFFICULTY=0x44, GASLIMIT=0x45, CHAINID=0x46, SELFBALANCE=0x47, BASEFEE=0x48,
           BLOBHASH=0x49, BLOBBASEFEE=0x4A, POP=0x50, MLOAD=0x51, MSTORE=0x52, MSTORE8=0x53, SLOAD=0x54, SSTORE=0x55,
           GAS=0x5A, TLOAD=0x5C, TSTORE=0x5D, MCOPY=0x5E, PUSH0=0x5F, DUP1=0x80, SWAP1=0x90, LOG0=0xA0, CALL=0xF1,
           CALLCODE=0xF2, RETURN=0xF3, DELEGATECALL=0xF4, CREATE2=0xF5, STATICCALL=0xFA, REVERT=0xFD, INVALID=0xFE,
           SELFDESTRUCT=0xFF, CREATE=0xF0, ORIGIN=0x32)


def asm(*items):
    """Names are opcodes, an int is pushed with the shortest PUSH1.., bytes are pushed whole."""
    out = b""
    for x in items:
        if isinstance(x, str):
            out += bytes([OPS[x]])
        else:
            b = x if isinstance(x, bytes) else x.to_bytes(max(1, (x.bit_length() + 7) // 8), "big")
            out += bytes([0x5F + len(b)]) + b
    return out


# The word on the stack becomes the created contract's code, after a zero byte, so the result can be read from the state.
RESULT = asm(1, "MSTORE", 0, 0, "MSTORE8", 33, 0, "RETURN")


def deploy(runtime, before=b""):
    """Initcode that runs `before` and then returns `runtime`."""
    head = before + bytes([0x61]) + len(runtime).to_bytes(2, "big") + bytes([0x80, 0x61])
    tail = bytes([0x60, 0, 0x39, 0x60, 0, 0xF3])
    off = len(head) + 2 + len(tail)
    return head + off.to_bytes(2, "big") + tail + runtime


def precompile(addr, data):
    """keccak256 of what the precompile returns, or 0 if the call fails."""
    def code(off):
        return (bytes([0x61]) + len(data).to_bytes(2, "big") + bytes([0x61]) + off.to_bytes(2, "big") + asm(0, "CODECOPY")
                + asm(0, 0) + bytes([0x61]) + len(data).to_bytes(2, "big") + asm(0, addr, "GAS", "STATICCALL")
                + asm("RDSIZE", 0, 0, "RDCOPY", "RDSIZE", 0, "KECCAK", "MUL") + RESULT)
    return code(len(code(0))) + data


def g1(x, y):
    return w(x) + w(y)


G2 = b"".join(bytes.fromhex(x) for x in (
    "198e9393920d483a7260bfb731fb5d25f1aa493335a9e71297e485b7aef312c2",
    "1800deef121f1e76426a00665e5c4479674322d4f75edadd46debd5cd992f6ed",
    "090689d0585ff075ec9e99ad690c3395bc4b313370b38ef355acdadcd122975b",
    "12c85ea5db8c6deb4aab71808dcb408fe3d1e7690c43d37b4ce6cc0166fa7daa"))
TWO_G = g1(0x030644E72E131A029B85045B68181585D97816A916871CA8D3C208C16D87CFD3,
           0x15ED738C0E0A7C92E7845F96B2AE9C0A68A6A449E3538FC7FF3EBF7A5A18A2C4)


def precompile_cases():
    k = eth_keys.PrivateKey(keccak(b"wasp-devnet-0 ecrecover vector"))
    digest = keccak(b"wasp-devnet-0")
    s = k.sign_msg_hash(digest)
    iv = [0x6A09E667F3BCC908 ^ 0x01010040, 0xBB67AE8584CAA73B, 0x3C6EF372FE94F82B, 0xA54FF53A5F1D36F1,
          0x510E527FADE682D1, 0x9B05688C2B3E6C1F, 0x1F83D9ABFB41BD6B, 0x5BE0CD19137E2179]
    blake = (12).to_bytes(4, "big") + b"".join(x.to_bytes(8, "little") for x in iv) + b"abc".ljust(128, b"\0") \
        + (3).to_bytes(8, "little") + bytes(8) + b"\1"
    pair = g1(1, 2) + G2 + g1(1, BN_P - 2) + G2
    ripemd_empty = bytes(12) + bytes.fromhex("9c1185a5c5e9fc54612808977ee8f548b2258d31")
    ok = lambda out: int.from_bytes(keccak(out), "big")
    return [
        ("P1", "ECRECOVER", 1, digest + w(27 + s.v) + w(s.r) + w(s.s), ok(bytes(12) + k.public_key.to_canonical_address())),
        ("P2", "SHA-256", 2, b"wasp", ok(hashlib.sha256(b"wasp").digest())),
        ("P3", "RIPEMD-160", 3, b"", ok(ripemd_empty)),
        ("P4", "identity", 4, b"wasp", ok(b"wasp")),
        ("P5", "MODEXP (EIP-198)", 5, w(1) + w(1) + w(1) + bytes([3, 5, 7]), ok(b"\5")),
        ("P6", "BN254 add (EIP-196)", 6, g1(1, 2) + g1(1, 2), ok(TWO_G)),
        ("P7", "BN254 mul (EIP-196)", 7, g1(1, 2) + w(2), ok(TWO_G)),
        ("P8", "BN254 pairing, two pairs that cancel (EIP-197)", 8, pair, ok(w(1))),
        ("P9", "BN254 add of a point off the curve fails", 6, g1(1, 1) + g1(1, 2), 0),
        ("P10", "BLAKE2 F (EIP-152)", 9, blake, ok(hashlib.blake2b(b"abc").digest())),
    ]


def word_cases(funded):
    """(id, name, instructions that leave one word, expected word or a function of (block, sender, nonce), value sent)."""
    empty = int.from_bytes(keccak(b""), "big")
    child = lambda b, a, n: int.from_bytes(keccak(b"\xff" + create(a, n) + w(1) + keccak(b""))[12:], "big")
    absent = keccak(b"wasp-devnet-0 absent account")[12:]
    m = bytes(range(1, 33))
    cases = [
        ("O1", "SHL, SHR, SAR (EIP-145)", asm(w(2**256 - 256), 4, "SAR", 8, "SHL", 248, "SHR"), 0xFF, 0),
        ("O2", "CHAINID (EIP-1344)", asm("CHAINID"), CHAIN_ID, 0),
        ("O3", "SELFBALANCE (EIP-1884)", asm("SELFBALANCE"), 5, 5),
        ("O4", "EXTCODEHASH of an absent account is 0 (EIP-1052)", asm(absent, "EXTCODEHASH"), 0, 0),
        ("O5", "EXTCODEHASH of an account without code (EIP-1052)", asm(unhex(funded), "EXTCODEHASH"), empty, 0),
        ("O6", "RETURNDATASIZE, STATICCALL (EIP-211, EIP-214)", asm(0, 0, 5, 0, 4, "GAS", "STATICCALL", "POP", "RDSIZE"), 5, 0),
        ("O7", "CREATE2 address (EIP-1014)", asm(1, 0, 0, 0, "CREATE2"), child, 0),
        ("O8", "PUSH0 (EIP-3855)", asm("PUSH0", "NOT"), 2**256 - 1, 0),
        ("O9", "COINBASE is warm (EIP-3651)", asm("GAS", "COINBASE", "BALANCE", "POP", "GAS", "SWAP1", "SUB"), 106, 0),
        ("O10", "a cold account costs 2,600 (EIP-2929)", asm("GAS", absent, "BALANCE", "POP", "GAS", "SWAP1", "SUB"), 2607, 0),
        ("O11", "a cold slot costs 2,100 (EIP-2929)", asm("GAS", "PUSH0", "SLOAD", "POP", "GAS", "SWAP1", "SUB"), 2106, 0),
        ("O12", "DIFFICULTY is the block's difficulty, not a random value", asm("DIFFICULTY"), lambda b, a, n: int(b["difficulty"], 16), 0),
        ("O13", "COINBASE, NUMBER, GASLIMIT", asm("GASLIMIT", "NUMBER", 64, "SHL", "ADD", "COINBASE", 96, "SHL", "ADD"),
         lambda b, a, n: (int(b["miner"], 16) << 96) + (int(b["number"], 16) << 64) + int(b["gasLimit"], 16), 0),
        ("W1", "TSTORE then TLOAD (EIP-1153)", asm(42, 7, "TSTORE", 7, "TLOAD"), 42, 0),
        ("W2", "TLOAD of a slot never written (EIP-1153)", asm(7, "TLOAD"), 0, 0),
        ("W3", "TSTORE and TLOAD cost 100 each (EIP-1153)", asm("GAS", 1, 1, "TSTORE", 1, "TLOAD", "POP", "GAS", "SWAP1", "SUB"), 213, 0),
        ("W4", "MCOPY, overlapping (EIP-5656)", asm(m, 0, "MSTORE", 31, 0, 1, "MCOPY", 0, "MLOAD"), int.from_bytes(m[:1] + m[:31], "big"), 0),
        ("W5", "MCOPY expands memory (EIP-5656)", asm(m, 0, "MSTORE", 32, 0, 64, "MCOPY", 64, "MLOAD"), int.from_bytes(m, "big"), 0),
    ]
    # Not on ETC: an address of a later precompile is an ordinary, empty account: the call succeeds, returns nothing, and
    # the account is cold.
    for a, what in [(0x0A, "KZG, EIP-4844"), (0x0B, "BLS12-381, EIP-2537"), (0x11, "BLS12-381, EIP-2537"), (0x100, "P256VERIFY, EIP-7951")]:
        cases.append((f"N{len([c for c in cases if c[0][0] == 'N']) + 1}", f"no precompile at {a:#x} ({what})",
                      asm("GAS", 0, 0, 0, 0, a, 0, "STATICCALL", "POP", "GAS", "SWAP1", "SUB", "RDSIZE", 128, "SHL", "ADD"), 2600 + 6 * 3 + 4, 0))
    cases.append(("N5", "MODEXP keeps EIP-2565's price, 200 at least (EIP-7883 is not active)",
                  asm("GAS", 0, 0, 0, 0, 5, 50000, "STATICCALL", "POP", "GAS", "SWAP1", "SUB"), 100 + 200 + 6 * 3 + 4, 0))
    return cases


INVALID = [("N6", "BASEFEE (EIP-3198)", asm("BASEFEE")), ("N7", "BLOBHASH (EIP-4844)", asm(0, "BLOBHASH")),
           ("N8", "BLOBBASEFEE (EIP-7516)", asm("BLOBBASEFEE")), ("N9", "CLZ (EIP-7939)", asm(1, "CLZ"))]


def create(sender, nonce):
    return keccak(rlp.encode([unhex(sender), nonce]))[12:]


# --- the run ------------------------------------------------------------------------------------------------------


class Run:
    def __init__(self, a):
        self.a, self.rows, self.txs = a, [], []
        self.tag = time.strftime("%Y%m%d%H%M%S", time.gmtime())

    def n(self, method, *p):
        return rpc(self.a.rpc, method, *p)

    def num(self, method, *p):
        return int(self.n(method, *p), 16)

    def row(self, id, name, ok, detail=""):
        res = ok if isinstance(ok, str) else "PASS" if ok else "FAIL"
        self.rows.append(dict(id=id, case=name, result=res, detail=detail))
        print(f"{res:5} {id:4} {name}" + (f"  | {detail}" if detail else ""), flush=True)

    # - sending

    def sign(self, key=None, **t):
        key = key or self.key
        who = Account.from_key(key).address
        if "nonce" not in t:
            t["nonce"] = self.nonce
            if who == self.me:
                self.nonce += 1
        t.setdefault("chainId", CHAIN_ID)
        t.setdefault("gas", 100_000)
        t.setdefault("value", 0)
        t.setdefault("data", b"")
        if t.get("type") in (2, 4):
            t.setdefault("maxFeePerGas", 2 * GWEI)
            t.setdefault("maxPriorityFeePerGas", 2 * GWEI)
        else:
            t.setdefault("gasPrice", 2 * GWEI)
        return Account.sign_transaction(t, key)

    def send(self, **t):
        return self.raw(self.sign(**t).raw_transaction)

    def raw(self, raw):
        h = self.n("eth_sendRawTransaction", "0x" + bytes(raw).hex())
        self.txs.append(h)
        return h

    def wait(self, h, seconds=900):
        end = time.time() + seconds
        while time.time() < end:
            r = self.n("eth_getTransactionReceipt", h)
            if r and r.get("blockNumber"):
                return r
            time.sleep(2)
        raise TimeoutError(f"{h} not mined in {seconds} s")

    def mined(self, id, name, r, gas=None, status=1, extra=True, note=""):
        used = int(r["gasUsed"], 16)
        ok = int(r["status"], 16) == status and (gas is None or used == gas) and extra
        want = f", expected {gas}" if gas is not None and used != gas else ""
        self.row(id, name, bool(ok), f"block {int(r['blockNumber'], 16)}, status {int(r['status'], 16)}, gas {used}{want}{note}  {r['transactionHash']}")

    def refused(self, id, name, why, make):
        """Refused, and for the reason the case is about: `why` is a pattern the error message has to match."""
        before = self.nonce
        try:
            s = make()
            raw = s if isinstance(s, bytes) else bytes(s.raw_transaction)
            h = self.n("eth_sendRawTransaction", "0x" + raw.hex())
            self.row(id, name, False, f"accepted: {h}")
        except Refused as e:
            self.nonce = before
            self.row(id, name, bool(re.search(why, str(e), re.I)), str(e)[:160])

    def code(self, a):
        return self.n("eth_getCode", a if isinstance(a, str) else "0x" + a.hex(), "latest")

    # - sections

    def network(self):
        b0 = self.n("eth_getBlockByNumber", "0x0", False)
        self.row("A1", "genesis and chain id", b0["hash"] == GENESIS and self.num("eth_chainId") == CHAIN_ID, b0["hash"])
        self.row("A2", "peers", self.num("net_peerCount") > 0, f"{self.num('net_peerCount')}")
        h = self.num("eth_blockNumber")
        get = lambda n: self.n("eth_getBlockByNumber", hex(n), False)
        a, b, c = get(WASP - 1), get(WASP), get(h)
        g0, g1_ = int(a["gasLimit"], 16), int(b["gasLimit"], 16)
        self.row("A3", "block 99 has no base fee, 100 and the head have 0, and the gas limit does not double at 100",
                 a.get("baseFeePerGas") is None and b["baseFeePerGas"] == "0x0" == c["baseFeePerGas"] and abs(g1_ - g0) < g0 // 1024, f"gas limit {g0} -> {g1_}, head {h}")
        self.explorer_block("A4", "same block as the explorer, 10 below the head", h - 10)
        f = self.n("eth_feeHistory", "0x14", "latest", [])
        self.row("A5", "eth_feeHistory: base fee 0 for 20 blocks and the next", len(f["baseFeePerGas"]) == 21 and all(int(x, 16) == 0 for x in f["baseFeePerGas"]))
        cur = self.n("eth_config")["current"]
        self.row("A6", "eth_config: Wasp is current", int(cur["activationBlock"], 16) == WASP if "activationBlock" in cur else "NOTE", json.dumps(cur)[:160])

    def explorer_block(self, id, name, n):
        mine = self.n("eth_getBlockByNumber", hex(n), False)["hash"]
        for _ in range(6):
            try:
                theirs = http(f"{EXPLORER}/api/v2/blocks/{n}")["hash"]
                return self.row(id, name, mine == theirs, f"block {n} {mine}" + ("" if mine == theirs else f" / {theirs}"))
            except (urllib.error.URLError, KeyError, TimeoutError):
                time.sleep(5)
        self.row(id, name, "NOTE", "the explorer did not answer")

    def preflight(self):
        """The one-word programs through eth_call: a contract creation's result is the code it would leave."""
        for id, name, code, want, value in self.words():
            if callable(want):
                continue
            tx = {"from": self.me, "data": "0x" + code.hex(), "value": hex(value), "gas": hex(1_000_000)}
            try:
                got = self.n("eth_call", tx, "latest")
                self.row(id, name + " [eth_call]", unhex(got) == b"\0" + w(want), "" if unhex(got) == b"\0" + w(want) else f"{got}, expected {want:#x}")
            except Refused as e:
                self.row(id, name + " [eth_call]", "NOTE" if value else False, str(e)[:160])
        for id, name, code in INVALID:
            try:
                got = self.n("eth_call", {"from": self.me, "data": "0x" + (code + RESULT).hex(), "gas": hex(100_000)}, "latest")
                self.row(id, name + " is an invalid opcode [eth_call]", False, got)
            except Refused as e:
                self.row(id, name + " is an invalid opcode [eth_call]", bool(re.search("invalid ?op", str(e), re.I)), str(e)[:120])

    def words(self):
        cs = [(i, n, c + RESULT, x, v) for i, n, c, x, v in word_cases(self.me)]
        return cs + [(i, n, precompile(a, d), x, 0) for i, n, a, d, x in precompile_cases()]

    def programs(self):
        sent = []
        for id, name, code, want, value in self.words():
            nonce = self.nonce
            sent.append((id, name, want, nonce, self.send(data=code, value=value, gas=1_000_000)))
        for id, name, want, nonce, h in sent:
            r = self.wait(h)
            if callable(want):
                want = want(self.n("eth_getBlockByNumber", r["blockNumber"], False), self.me, nonce)
            if id == "O9" and int(self.n("eth_getBlockByNumber", r["blockNumber"], False)["miner"], 16) == int(self.me, 16):
                self.row(id, name, "NOTE", "our own block: the sender is the miner, and is warm anyway; run it again")
                continue
            got = self.code(create(self.me, nonce))
            self.mined(id, name, r, extra=unhex(got) == b"\0" + w(want), note="" if unhex(got) == b"\0" + w(want) else f", left {got}, expected {want:#x}")
        bad = [(id, name, self.send(data=code + RESULT, gas=100_000)) for id, name, code in INVALID]
        for id, name, h in bad:
            self.mined(id, name + " is an invalid opcode: all gas is used", self.wait(h), gas=100_000, status=0)

    def types(self):
        to = to_checksum_address(keccak(f"wasp to {self.tag}".encode())[12:])
        slots = [w(1), w(2)]
        al = [{"address": to, "storageKeys": ["0x" + s.hex() for s in slots]}]
        h = {}
        h["T1"] = self.send(to=to, value=1, gas=21_000)
        h["T2"] = self.send(type=1, accessList=al, to=to, value=1)
        h["T3"] = self.send(type=2, to=to, value=1, gas=21_000, maxFeePerGas=3 * GWEI, maxPriorityFeePerGas=GWEI)
        h["T4"] = self.send(type=2, accessList=al, to=to, value=1)
        h["T5"] = self.send(to=to, data=b"\1" * 1000)
        h["T6"] = self.send(to=to, data=bytes(1000))
        h["T7"] = self.send(to=to, value=1, gas=2**24 + 1)
        r = {k: self.wait(x) for k, x in h.items()}
        self.mined("T1", "type 0 transfer (EIP-155)", r["T1"], 21_000)
        self.mined("T2", "type 1 with an access list: 2,400 an address, 1,900 a slot (EIP-2930)", r["T2"], 21_000 + 2400 + 2 * 1900)
        eff = int(r["T3"]["effectiveGasPrice"], 16)
        self.mined("T3", "type 2: the price is min(maxFee, tip) (ECIP-1131 rule 3)", r["T3"], 21_000, extra=eff == GWEI, note=f", price {eff}")
        self.mined("T4", "type 2 with an access list", r["T4"], 21_000 + 2400 + 2 * 1900)
        self.mined("T5", "1,000 non-zero calldata bytes cost 16 each: no floor price (EIP-7623 is not active)", r["T5"], 37_000)
        self.mined("T6", "1,000 zero calldata bytes cost 4 each", r["T6"], 25_000)
        self.mined("T7", "gas limit above 2^24 (EIP-7825 is not active)", r["T7"], 21_000)
        self.row("T8", "the recipient has all five values", self.num("eth_getBalance", to, "latest") == 5)
        self.fees(r["T3"])

    def fees(self, r):
        n = int(r["blockNumber"], 16)
        b = self.n("eth_getBlockByNumber", hex(n), True)
        us = b["uncles"]
        um = [self.n("eth_getUncleByBlockNumberAndIndex", hex(n), hex(i))["miner"].lower() for i in range(len(us))]
        rc = [self.n("eth_getTransactionReceipt", t["hash"]) for t in b["transactions"]]
        fees = sum(int(x["gasUsed"], 16) * int(x["effectiveGasPrice"], 16) for x in rc)
        own = sum(int(x["gasUsed"], 16) * int(x["effectiveGasPrice"], 16) for x in rc if x["from"].lower() == b["miner"].lower())
        spent = sum(int(t["value"], 16) for t in b["transactions"] if t["from"].lower() == b["miner"].lower())
        got = self.num("eth_getBalance", b["miner"], hex(n)) - self.num("eth_getBalance", b["miner"], hex(n - 1))
        want = 5 * 10**18 + len(us) * (5 * 10**18 // 32) + fees - own - spent
        simple = b["miner"].lower() not in um and all((t["to"] or "").lower() != b["miner"].lower() for t in b["transactions"])
        self.row("T9", "the miner gets 5 ETC and every fee: nothing is burned", got == want if simple else "NOTE", f"block {n}, miner {b['miner']}, {len(rc)} transactions, balance {got:+d}, expected {want:+d}")

    def refusals(self):
        to = self.me
        s = lambda **t: self.sign(to=to, **t)
        self.refused("R1", "type 2, tip above maxFee", "priority|tip", lambda: s(type=2, maxFeePerGas=GWEI, maxPriorityFeePerGas=2 * GWEI))
        self.refused("R2", "another chain's id (Mordor, 63)", "chain ?id|signer|signature", lambda: s(chainId=63))
        self.refused("R3", "a nonce already used", "nonce", lambda: s(nonce=0))
        self.refused("R4", "gas below the intrinsic cost", "intrinsic|gas", lambda: s(gas=20_999))
        self.refused("R5", "gas above the block's limit", "gas ?limit|block", lambda: s(gas=60_000_000))
        self.refused("R6", "more value than the balance", "insufficient|balance|funds", lambda: s(value=10**27, gas=21_000))
        blob = [CHAIN_ID, self.nonce, 2 * GWEI, 2 * GWEI, 21_000, unhex(to), 0, b"", [], 1, [b"\1" + bytes(31)]]
        self.refused("R7", "type 3, a blob transaction (EIP-4844 is not on ETC)", "blob|type", lambda: self.typed(3, blob))
        # EIP-8141: [chain id, nonce keys, nonce, sender, frames, [max fee, tip], blobs], one plain frame, no proof
        frame = [2, 0, unhex(to), [30_000, 0], 0, b""]
        frame_tx = b"\x06" + rlp.encode([CHAIN_ID, [], self.nonce, unhex(self.me), [frame], [2 * GWEI, 2 * GWEI], []])
        self.refused("R8", "type 6, a frame transaction (Stinger is not active)", "frame|type", lambda: frame_tx)
        self.refused("R9", "type 4 with an empty authorization list (EIP-7702)", "authorization", lambda: self.typed(4, [CHAIN_ID, self.nonce, 2 * GWEI, 2 * GWEI, 100_000, unhex(to), 0, b"", [], []]))
        auth = [CHAIN_ID, bytes(20), 0, 0, 1, 1]
        # A node may fail to decode this one, so its message need not name the reason. The control does: the same
        # transaction with a recipient is mined (its authorization has no valid signature and is skipped).
        body = lambda recipient: [CHAIN_ID, self.nonce, 2 * GWEI, 2 * GWEI, 100_000, recipient, 0, b"", [], [auth]]
        self.refused("R10", "type 4 that creates a contract (EIP-7702)", "authorization|creat|contract|valid request", lambda: self.typed(4, body(b"")))
        raw = self.typed(4, body(unhex(to)))
        self.nonce += 1
        self.mined("R10c", "control: the same transaction with a recipient is mined", self.wait(self.raw(raw)), 46_000)
        self.refused("R11", "initcode of 49,153 bytes (EIP-3860)", "init ?code|size", lambda: self.sign(data=bytes(49_153), gas=2_000_000))

    def typed(self, t, fields):
        sig = eth_keys.PrivateKey(self.key).sign_msg_hash(keccak(bytes([t]) + rlp.encode(fields)))
        return bytes([t]) + rlp.encode(fields + [sig.v, sig.r, sig.s])

    def contracts(self):
        n = {}

        def dep(k, code, **t):
            n[k] = (create(self.me, self.nonce), self.send(data=code, **{"gas": 1_000_000, **t}))

        dep("C1", bytes(49_152))  # STOP: an empty contract
        dep("C2", deploy(bytes(24_576)), gas=6_000_000)
        dep("C3", deploy(bytes(24_577)), gas=6_000_000)
        dep("C4", deploy(b"\xef\x00"), gas=100_000)
        dep("C5", asm(0, 0, "REVERT"), gas=100_000)
        dep("slot", deploy(asm("PUSH0", "PUSH0", "SSTORE", "STOP"), asm(1, 0, "SSTORE")))
        dep("logs", deploy(asm(3, 2, 1, 32, 0) + bytes([0xA3]) + asm("STOP")))
        # transient storage: slot 0 of storage gets what TLOAD sees at the start of a transaction, then TSTORE writes
        dep("trans", deploy(asm(9, "TLOAD", 1, "ADD", 0, "SSTORE", 77, 9, "TSTORE", "STOP")))
        dep("tstore", deploy(asm(1, 1, "TSTORE", "STOP")))
        heir = keccak(f"wasp heir {self.tag}".encode())[12:]
        dep("sd", deploy(asm(heir, "SELFDESTRUCT")), value=1000)
        dep("sdnew", asm(heir, "SELFDESTRUCT"), value=777)
        r = {k: self.wait(h) for k, (_, h) in n.items()}
        at = {k: a for k, (a, _) in n.items()}
        self.mined("C1", "initcode of 49,152 bytes, 2 gas a word (EIP-3860)", r["C1"], 53_000 + 4 * 49_152 + 2 * 1536)
        self.mined("C2", "code of 24,576 bytes (EIP-170)", r["C2"], extra=len(unhex(self.code(at["C2"]))) == 24_576)
        self.mined("C3", "code of 24,577 bytes fails and uses all gas (EIP-170)", r["C3"], 6_000_000, 0, self.code(at["C3"]) == "0x")
        self.mined("C4", "code that starts with 0xEF fails and uses all gas (EIP-3541)", r["C4"], 100_000, 0, self.code(at["C4"]) == "0x")
        self.mined("C5", "a creation that reverts keeps the rest of its gas (EIP-140)", r["C5"], None, 0, int(r["C5"]["gasUsed"], 16) < 60_000)
        bal = lambda a: self.num("eth_getBalance", "0x" + a.hex(), "latest")
        self.mined("W6", "SELFDESTRUCT in the creating transaction deletes the contract (EIP-6780)", r["sdnew"], extra=self.num("eth_getTransactionCount", "0x" + at["sdnew"].hex(), "latest") == 0 and bal(at["sdnew"]) == 0)  # a contract that stayed has nonce 1
        call = lambda k, **t: self.send(to=to_checksum_address(at[k]), **t)
        h = {"slot": call("slot"), "logs": call("logs"), "trans": call("trans"), "trans2": call("trans"), "sd": call("sd")}
        st = asm(0, 0, 0, 0, at["tstore"], 50_000, "STATICCALL") + RESULT
        stat = create(self.me, self.nonce)
        h["static"] = self.send(data=st, gas=300_000)
        r = {k: self.wait(x) for k, x in h.items()}
        self.mined("C6", "clearing a slot refunds 4,800 (EIP-3529)", r["slot"], 21_000 + 4 + 5000 - 4800)
        lg = r["logs"]["logs"]
        self.mined("C7", "LOG3: three topics, 32 bytes, in the receipt and the bloom", r["logs"], extra=len(lg) == 1 and [int(t, 16) for t in lg[0]["topics"]] == [1, 2, 3]
                   and unhex(lg[0]["data"]) == bytes(32) and int(r["logs"]["logsBloom"], 16) != 0)
        q = self.n("eth_getLogs", {"address": "0x" + at["logs"].hex(), "fromBlock": r["logs"]["blockNumber"], "toBlock": r["logs"]["blockNumber"]})
        self.row("C8", "eth_getLogs finds it", len(q) == 1 and q[0]["transactionHash"] == h["logs"])
        seen = int(self.n("eth_getStorageAt", "0x" + at["trans"].hex(), "0x0", "latest"), 16)
        self.mined("W7", "transient storage is empty again in the next transaction (EIP-1153)", r["trans2"], extra=seen == 1)
        self.mined("W8", "TSTORE inside STATICCALL fails (EIP-1153)", r["static"], extra=unhex(self.code(stat)) == bytes(33))
        self.mined("W9", "SELFDESTRUCT of an older contract moves the balance and keeps the code (EIP-6780)", r["sd"], extra=len(self.code(at["sd"])) > 2 and bal(at["sd"]) == 0 and bal(heir) == 1777)

    def delegation(self):
        n0 = self.nonce
        runtime = asm(0x77, 0, "SSTORE", "ADDRESS", 0, "MSTORE", 32, 0, "RETURN")
        target, other = create(self.me, n0), create(self.me, n0 + 1)
        kids = [Account.from_key(keccak(self.key + f"{self.tag}/{i}".encode())) for i in range(8)]  # throwaway, derived
        hs = [self.send(data=deploy(runtime), gas=200_000), self.send(data=deploy(asm(0, 0, "REVERT")), gas=200_000)]
        hs += [self.send(to=k.address, value=10**16, gas=21_000) for k in kids]
        [self.wait(h) for h in hs]
        auth = lambda k, a, nonce=0, chain=CHAIN_ID: k.sign_authorization({"chainId": chain, "address": to_checksum_address(a), "nonce": nonce})
        t4 = lambda to, auths, **t: self.send(type=4, to=to, authorizationList=auths, gas=300_000, **t)
        mark = lambda a: "0xef0100" + a.hex()
        k = kids
        h = {
            "D1": t4(self.me, [auth(k[0], target)]),
            "D2": t4(self.me, [auth(k[1], target, chain=0)]),
            "D3": t4(self.me, [auth(k[2], target, chain=63)]),
            "D4": t4(self.me, [auth(k[3], target, nonce=5)]),
            "D5": t4(self.me, [auth(k[4], other), auth(k[4], target, nonce=1)]),
            "D6": t4(k[5].address, [auth(k[5], other)]),
            "D7": self.raw(self.sign(key=k[6].key, nonce=0, type=4, to=k[6].address, authorizationList=[auth(k[6], target, nonce=1)], gas=300_000).raw_transaction),
            "D8": t4(self.me, [auth(k[7], bytes(19) + b"\4")]),
        }
        r = {x: self.wait(y) for x, y in h.items()}
        state = lambda i: (self.code(k[i].address), self.num("eth_getTransactionCount", k[i].address, "latest"))
        used = 21_000 + 25_000  # the authority exists: 12,500 back, but never more than a fifth of the gas used
        self.mined("D1", "type 4 sets the delegation (EIP-7702)", r["D1"], used - min(12_500, used // 5), extra=state(0) == (mark(target), 1))
        self.mined("D2", "an authorization for chain id 0 counts", r["D2"], extra=state(1) == (mark(target), 1))
        self.mined("D3", "one for another chain is skipped; the transaction is mined", r["D3"], extra=state(2) == ("0x", 0))
        self.mined("D4", "one with a wrong nonce is skipped", r["D4"], extra=state(3) == ("0x", 0))
        self.mined("D5", "two for one account: the last one stays", r["D5"], extra=state(4) == (mark(target), 2))
        self.mined("D6", "the call reverts; the delegation stays", r["D6"], status=0, extra=state(5) == (mark(other), 1))
        self.mined("D7", "an account delegates itself, and pays", r["D7"], extra=state(6) == (mark(target), 2))
        slot = lambda a: int(self.n("eth_getStorageAt", a if isinstance(a, str) else "0x" + a.hex(), "0x0", "latest"), 16)
        n1 = self.nonce
        probe = asm(unhex(k[0].address), "EXTCODESIZE", unhex(k[0].address), "EXTCODEHASH", 8, "SHL", "ADD") + RESULT
        h = {
            "D9": self.send(to=k[0].address),
            "D10": self.send(data=probe, gas=300_000),
            "D11": self.raw(self.sign(key=k[0].key, nonce=1, to=self.me, value=5, gas=60_000).raw_transaction),
            "D12": t4(self.me, [auth(k[1], bytes(20), nonce=1)]),
            "D13": t4(self.me, [auth(k[3], unhex(k[0].address))]),
            "D8b": self.send(to=k[7].address, data=b"\1"),
        }
        r2 = {x: self.wait(y) for x, y in h.items()}
        self.mined("D8", "delegated to a precompile: a call runs no code", r2["D8b"], 21_016, extra=state(7)[0] == mark(bytes(19) + b"\4"))
        ret = self.n("eth_call", {"from": self.me, "to": k[0].address}, "latest")
        self.mined("D9", "a call runs the target's code on the account's own storage", r2["D9"], extra=slot(k[0].address) == 0x77 and slot(target) == 0 and unhex(ret)[12:] == unhex(k[0].address))
        want = ((int.from_bytes(keccak(unhex(mark(target))), "big") << 8) + 23) % 2**256
        self.mined("D10", "EXTCODESIZE and EXTCODEHASH see the 23-byte designator", r2["D10"], extra=unhex(self.code(create(self.me, n1 + 1))) == b"\0" + w(want))
        self.mined("D11", "a delegated account still sends (EIP-3607's exception)", r2["D11"])
        self.mined("D12", "delegating to address 0 clears it", r2["D12"], extra=state(1) == ("0x", 2))
        r3 = self.wait(self.send(to=k[3].address, gas=100_000))
        self.mined("D13", "a delegation to a delegated account is not followed twice: the call fails", r3, 100_000, 0, extra=state(3)[0] == mark(unhex(k[0].address)))

    def pool(self):
        """Pool behaviour: a gap waits, a better price replaces, and what the node keeps to itself is noted."""
        n = self.nonce
        late = self.raw(self.sign(nonce=n + 1, to=self.me, gas=21_000).raw_transaction)
        time.sleep(30)
        held = self.n("eth_getTransactionReceipt", late) is None
        first = self.raw(self.sign(nonce=n, to=self.me, gas=21_000).raw_transaction)
        self.nonce = n + 2
        a, b = self.wait(first), self.wait(late)
        self.row("M1", "a transaction with a nonce gap waits for the one before it", held and a["status"] == b["status"] == "0x1", late)
        s1, s2 = self.sign(nonce=self.nonce, to=self.me, gas=21_000), self.sign(nonce=self.nonce, to=self.me, gas=21_000, gasPrice=4 * GWEI)
        self.nonce += 1
        h1, h2 = self.raw(s1.raw_transaction), None
        try:
            h2 = self.raw(s2.raw_transaction)
        except Refused as e:
            raced = self.n("eth_getTransactionReceipt", h1) is not None
            self.row("M2", "a higher price replaces a pending transaction", "NOTE" if raced else False, f"the first was already mined: {raced}; {e}")
        if h2:
            r = self.wait(h2, 300)
            self.txs.remove(h1)
            self.row("M2", "a higher price replaces a pending transaction", r["status"] == "0x1" and self.n("eth_getTransactionReceipt", h1) is None, h2)

        def note(id, name, make):
            before = self.nonce
            try:
                h = self.raw(make())
                self.row(id, name, "NOTE", f"accepted; mined in block {int(self.wait(h)['blockNumber'], 16)}  {h}")
            except (Refused, TimeoutError) as e:
                if isinstance(e, Refused):
                    self.nonce = before
                self.row(id, name, "NOTE", f"{e}"[:160])
        f = [self.nonce, 2 * GWEI, 21_000, unhex(self.me), 0, b""]
        sig = eth_keys.PrivateKey(self.key).sign_msg_hash(keccak(rlp.encode(f)))

        def unprotected():
            self.nonce += 1
            return rlp.encode(f + [27 + sig.v, sig.r, sig.s])
        note("M3", "type 0 without a chain id (valid in a block; node policy)", unprotected)
        note("M4", "gas price 0 (valid in a block; miner policy)", lambda: self.sign(to=self.me, gas=21_000, gasPrice=0).raw_transaction)

    def compare(self):
        """Every mined transaction against the explorer: block, status, gas, type."""
        bad, missing, blocks = [], [], {}
        for h in self.txs:
            r = self.n("eth_getTransactionReceipt", h)
            if not r:
                missing.append(h)
                continue
            blocks.setdefault(int(r["blockNumber"], 16), r["blockHash"])
            x = None
            for _ in range(12):
                try:
                    x = http(f"{EXPLORER}/api/v2/transactions/{h}")
                    if x.get("block_number") and x.get("gas_used"):
                        break
                except (urllib.error.URLError, TimeoutError):
                    pass
                time.sleep(5)
            if not x or not x.get("block_number"):
                missing.append(h)
            elif (x["block_number"], int(x["gas_used"]), x["status"] == "ok", x["type"]) != (int(r["blockNumber"], 16), int(r["gasUsed"], 16), r["status"] == "0x1", int(r["type"], 16)):
                bad.append(h)
        self.row("X1", "the explorer has every transaction with the same block, status, gas and type", not bad and not missing, f"{len(self.txs)} sent, differing {bad[:3]}, missing {missing[:3]}")
        while self.num("eth_blockNumber") < max(blocks) + 12:
            time.sleep(5)
        wrong = []
        for n, bh in blocks.items():
            if self.n("eth_getBlockByNumber", hex(n), False)["hash"] != http(f"{EXPLORER}/api/v2/blocks/{n}")["hash"]:
                wrong.append(n)
        self.row("X2", "12 blocks later, every block that holds one is the explorer's block", not wrong, f"{len(blocks)} blocks, {min(blocks)} to {max(blocks)}, differing {wrong}")
        miners = {}
        for n in blocks:
            m = self.n("eth_getBlockByNumber", hex(n), False)["miner"].lower()
            miners[m] = miners.get(m, 0) + 1
        self.row("X3", "transactions were mined by others' nodes and by ours", "PASS" if len(miners) > 1 and self.me.lower() in miners else "NOTE", json.dumps(miners))

    def main(self):
        a = self.a
        if a.preflight:
            self.me = to_checksum_address(a.sender)
            self.network()
            self.preflight()
        else:
            self.key = unhex(json.loads(Path(a.accounts).read_text())[a.account]["privateKey"])
            self.me = Account.from_key(self.key).address
            self.nonce = self.num("eth_getTransactionCount", self.me, "pending")
            print(f"sender {self.me}, balance {self.num('eth_getBalance', self.me, 'latest') / 1e18:.4f} ETC, nonce {self.nonce}", flush=True)
            for s in a.only or ["network", "types", "refusals", "programs", "contracts", "delegation", "pool", "compare"]:
                try:
                    getattr(self, s)()
                except Exception as e:  # one section's failure must not hide the others; it is a FAIL
                    self.row("-", f"{s} stopped", False, f"{type(e).__name__}: {e}"[:300])
        n = {k: sum(r["result"] == k for r in self.rows) for k in ("PASS", "FAIL", "NOTE")}
        print(n)
        if a.out:
            Path(a.out).write_text(json.dumps(dict(run=self.tag, sender=self.me, summary=n, rows=self.rows, transactions=self.txs), indent=1))
        return 1 if n["FAIL"] else 0


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--rpc", default="http://127.0.0.1:18546")
    ap.add_argument("--accounts", default=str(Path.home() / ".local/share/fukuii-wasp-devnet-0/dev-accounts.json"), help="JSON list of {privateKey}")
    ap.add_argument("--account", type=int, default=0, help="which of them sends")
    ap.add_argument("--preflight", action="store_true", help="eth_call only")
    ap.add_argument("--sender", default="0xc91f40F8465Be7a5A19B57444e4567d5597146B4", help="the address the preflight calls from")
    ap.add_argument("--only", nargs="+", help="run these sections only: network types refusals programs contracts delegation pool compare")
    ap.add_argument("--out", help="write the results as JSON here")
    sys.exit(Run(ap.parse_args()).main())


if __name__ == "__main__":
    main()
