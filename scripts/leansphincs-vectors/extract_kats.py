#!/usr/bin/env python3
"""Extract leanSPHINCS known answers from ethereum/lean-sphincs at 27c690a4 into fukuii's vector files.

usage: python3 -I extract_kats.py <lean-sphincs checkout> <out dir>

Writes spec-lean.txt (formal/Tests/Spec.lean), spec-lean-keygen.txt (its key generation and signing parts) and
evm-t-sol.txt (evm/test/LeanSphincs.t.sol). Each verify line: `label expected pk msg sig`, expected 1 or 0 as the
source asserts it. Every verify line is also checked against evm/sphincs.py before it is written.
"""
import importlib.util
import os
import re
import sys

repo, out = sys.argv[1], sys.argv[2]
spec = importlib.util.spec_from_file_location("sphincs", os.path.join(repo, "evm", "sphincs.py"))
S = importlib.util.module_from_spec(spec)
spec.loader.exec_module(S)


def write(name, rows):
    with open(os.path.join(out, name), "w") as o:
        for label, exp, pk, m, sig in rows:
            ref = S.verify(pk, m, sig)
            assert ref == bool(exp), (name, label, exp, ref)
            o.write(f"{label} {exp} {pk.hex()} {m.hex()} {sig.hex()}\n")
    print(name, len(rows), "rows, sphincs.py agrees on all", file=sys.stderr)


# ── formal/Tests/Spec.lean ──
src = open(os.path.join(repo, "formal", "Tests", "Spec.lean")).read()
defs = {}
for m in re.finditer(r'def (\w+) : Bytes := hex \(?((?:\s*"[0-9a-f]*"\s*(?:\+\+)?)+)\)?', src):
    defs[m.group(1)] = bytes.fromhex("".join(re.findall(r'"([0-9a-f]*)"', m.group(2))))
sur = re.search(r"def surrogates : List Bytes := \[(.*?)\]", src, re.S).group(1)
defs["surrogates"] = b"".join(bytes.fromhex(h) for h in re.findall(r'hex "([0-9a-f]+)"', sur))
def guard_hex(pattern):
    return bytes.fromhex(re.search(pattern, src).group(1))
defs["wotsSecret_2_0_0_head"] = guard_hex(r'wotsSecrets P seed 2 0 0\)\)\.head\? = some \(hex "([0-9a-f]+)"\)')
defs["wotsPk_2_0_0"] = guard_hex(r'wotsPk P seed 2 0 0\) = hex "([0-9a-f]+)"')
defs["wotsPk_2_0_1023"] = guard_hex(r'wotsPk P seed 2 0 1023\) = hex "([0-9a-f]+)"')

seed = bytes((i + 0x80) & 0xFF for i in range(32))
message = bytes((i + 0xA0) & 0xFF for i in range(S.MSG_LEN))
N, K, A, V = S.N, S.K, S.A, S.V
sig, high = defs["signature"], defs["highSignature"]
layer1 = N + K * (A + 1) * N + (4 + V * N + 5 * N)
sum376 = high[:layer1] + defs["sum376Wots"] + high[layer1 + 4 + V * N:]
assert len(sig) == len(high) == len(sum376) == len(defs["rootBitSignature"]) == S.SIG
assert sum376 != high
flipped = sig[:-1] + bytes([sig[-1] ^ 1])
write("spec-lean.txt", [
    ("standard", 1, defs["publicKey"], message, sig),
    ("standard_reversed_message", 0, defs["publicKey"], message[::-1], sig),
    ("standard_last_bit_flipped", 0, defs["publicKey"], message, flipped),
    ("high_top_leaf", 1, defs["highPublicKey"], message, high),
    ("high_sum376_layer1", 0, defs["highPublicKey"], message, sum376),
    ("root_bit", 0, defs["rootBitPublicKey"], message, defs["rootBitSignature"]),
])
# The truncated and extended highSignature cases are lengths: the test makes them from high_top_leaf.
assert S.digest(high[:N], defs["highPublicKey"][:N], defs["highPublicKey"][N:], message)[0] == 0x3FFFFCDF
with open(os.path.join(out, "spec-lean-keygen.txt"), "w") as o:
    o.write(f"seed {seed.hex()}\nmessage {message.hex()}\n")
    for k in ["P", "prf", "root", "keptRoot", "surrogates", "wotsSecret_2_0_0_head", "wotsPk_2_0_0",
              "wotsPk_2_0_1023", "R0", "R", "publicKey"]:
        o.write(f"{k} {defs[k].hex()}\n")

# ── evm/test/LeanSphincs.t.sol ──
sol = open(os.path.join(repo, "evm", "test", "LeanSphincs.t.sol")).read()
rows = []
pat = re.compile(r'function (test_python_\w+)\(\) public[^{]*\{\s*(check\("[\w]+", |refused\(abi\.encodeCall\(v\.verify, \()'
                 r'(0x[0-9a-f]{64}), (0x[0-9a-f]{64}), (0x[0-9a-f]{64}), (0x[0-9a-f]{64}),\s*hex"([0-9a-f]+)"')
for m in pat.finditer(sol):
    name, kind, P, root, m0, m1, sigh = m.groups()
    P, root, m0, m1 = (bytes.fromhex(x[2:]) for x in (P, root, m0, m1))
    assert P[N:] == bytes(32 - N) and root[N:] == bytes(32 - N) and m1[S.MSG_LEN - 32:] == bytes(64 - S.MSG_LEN), name
    rows.append((name.removeprefix("test_python_"), 1 if kind.startswith("check") else 0,
                 P[:N] + root[:N], m0 + m1[:S.MSG_LEN - 32], bytes.fromhex(sigh)))
assert len(rows) == len(re.findall(r"function test_python_", sol)) == 37, len(rows)
write("evm-t-sol.txt", rows)
