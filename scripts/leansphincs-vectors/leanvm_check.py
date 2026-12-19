"""leanVM (py-lean-pq) against the committed leanSPHINCS vectors of a lean-sphincs pin (27c690a4 since hegota-devnet-1).

usage: python -I leanvm_check.py <crypto vector dir>
Prints one line per disagreement and a summary per file. Exit 1 on any disagreement.
"""

import sys
import time
from pathlib import Path

import py_lean_pq as lpq


def verify(pk: bytes, msg: bytes, sig: bytes) -> bool:
    try:
        lpq.sphincs_verify(pk, msg, sig)
    except lpq.LeanPqError:
        return False
    return True


def main() -> int:
    d = Path(sys.argv[1])
    bad = 0
    print("py-lean-pq", lpq.__version__, "PROTOCOL_VERSION", lpq.PROTOCOL_VERSION)

    # spec-lean.txt, evm-t-sol.txt: label expected pk msg sig
    for name in ("spec-lean.txt", "evm-t-sol.txt"):
        n = agree = 0
        for line in (d / name).read_text().splitlines():
            if not line or line.startswith("#"):
                continue
            label, exp, pk, msg, sig = line.split()[:5]
            got = verify(bytes.fromhex(pk), bytes.fromhex(msg), bytes.fromhex(sig))
            n += 1
            if got == (exp == "1"):
                agree += 1
            else:
                bad += 1
                print(f"DISAGREE {name} {label}: expected {exp}, leanVM {int(got)}")
        print(f"{name}: {agree}/{n} agree")

    # fixtures: label verdict expected pk msg sig source (only the devnet-0 pin had a fixture release)
    name = "fixtures-hegota-devnet-v0.1.0.txt"
    n = agree = 0
    for line in ((d / name).read_text().splitlines() if (d / name).exists() else []):
        if not line or line.startswith("#"):
            continue
        label, verdict, exp, pk, msg, sig = line.split()[:6]
        got = verify(bytes.fromhex(pk), bytes.fromhex(msg), bytes.fromhex(sig))
        n += 1
        if got == (exp == "1"):
            agree += 1
        else:
            bad += 1
            print(f"DISAGREE {name} {label} ({verdict}): expected {exp}, leanVM {int(got)}")
    if n:
        print(f"{name}: {agree}/{n} agree")

    # differential.txt: rebuild each case as LeanSphincsDifferentialSpec does
    rows = [l.split() for l in (d / "differential.txt").read_text().splitlines() if l and not l.startswith("#")]
    keys = [(bytes.fromhex(r[2]), bytes.fromhex(r[3])) for r in rows if r[0] == "key"]
    msgs = [bytes.fromhex(r[2]) for r in rows if r[0] == "msg"]
    sigs = [(int(r[2]), int(r[3]), bytes.fromhex(r[4])) for r in rows if r[0] == "sig"]
    garbage = [bytes.fromhex(r[2]) for r in rows if r[0] == "garbage"]

    def derive(spec, base):
        parts = spec.split("/")
        out = bytearray(base(int(parts[0])))
        if len(parts) == 3:
            out[int(parts[1])] ^= int(parts[2])
        return bytes(out)

    n = agree = 0
    for r in rows:
        if r[0] != "case":
            continue
        label, pks, ms, ss, exp = r[1:6]
        sig = garbage[int(ss[1:])] if ss.startswith("g") else derive(ss, lambda i: sigs[i][2])
        got = verify(derive(pks, lambda i: keys[i][1]), derive(ms, lambda i: msgs[i]), sig)
        n += 1
        if got == (exp == "1"):
            agree += 1
        else:
            bad += 1
            print(f"DISAGREE differential case {n - 1} {label}: expected {exp}, leanVM {int(got)}")
    print(f"differential.txt: {agree}/{n} agree")

    # Key generation and signing: leanVM from_seed and sign against Spec.lean's and sphincs.py's keys and signatures.
    kg = dict(l.split()[:2] for l in (d / "spec-lean-keygen.txt").read_text().splitlines() if l and not l.startswith("#"))
    t = time.time()
    sk = lpq.SphincsSecretKey.from_seed(bytes.fromhex(kg["seed"]))
    print(f"from_seed: {time.time() - t:.1f} s")
    pk_ok = sk.public_key.hex() == kg["publicKey"]
    print(f"Spec.lean publicKey from seed: {'match' if pk_ok else 'DIFFER ' + sk.public_key.hex()}")
    std = [l.split() for l in (d / "spec-lean.txt").read_text().splitlines() if l.startswith("standard ")][0]
    sig = sk.sign(bytes.fromhex(kg["message"]))
    sig_ok = sig.hex() == std[4]
    print(f"Spec.lean signature (standard): {'match' if sig_ok else 'DIFFER'}")
    kp = sum(lpq.SphincsSecretKey.from_seed(seed).public_key == pk for seed, pk in keys)
    print(f"differential keys from seed: {kp}/{len(keys)} match sphincs.py")
    sks = [lpq.SphincsSecretKey.from_seed(seed) for seed, _ in keys]
    sp = sum(sks[k].sign(msgs[m]) == s for k, m, s in sigs)
    print(f"differential signatures: {sp}/{len(sigs)} match sphincs.py")
    if not (pk_ok and sig_ok and kp == len(keys) and sp == len(sigs)):
        print("NOTE: keygen/sign differ (not a verify disagreement)")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
