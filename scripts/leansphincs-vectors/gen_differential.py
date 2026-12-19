#!/usr/bin/env python3
"""Generate the leanSPHINCS differential corpus from lean-sphincs `evm/sphincs.py` (watchword rule 5).

The reference is ethereum/lean-sphincs at 27c690a43fef4df2077002ab50bbbd0fd5c79f49, `evm/sphincs.py`, the pure-Python
port of `formal/Scheme/Spec.lean` (EIP-8141 with ethereum/EIPs#12932, hegota-devnet-1, names Spec.lean at that commit
for LEANSPHINCS_VERIFIER; leanVM bindings-v0.25.0 implements the same scheme). It is loaded
unmodified from the path given; keys, signatures and every verify answer come from its own `keygen`, `sign` and
`verify` (pure-Python Keccak, so a run takes about ten minutes).

usage: python3 -I gen_differential.py <lean-sphincs>/evm/sphincs.py <out corpus.txt>

Deterministic: inputs come from random.Random(SEED), and the reference is deterministic.
"""
import importlib.util
import multiprocessing
import random
import sys

SEED = 0x8141_6772
KEYS = 4
MESSAGES_PER_KEY = 2
GARBAGE = 2


def load(path):
    spec = importlib.util.spec_from_file_location("sphincs", path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


S = None


def init(path):
    global S
    S = load(path)


def make_key(seed):
    pk, sk = S.keygen(seed, S.STANDARD)
    return pk, sk


def sign_job(args):
    seed, msgs = args
    pk, sk = make_key(seed)
    sigs = [S.sign(sk, m) for m in msgs]
    assert all(s is not None for s in sigs), "the reference signer returned None"
    return pk, sigs


def verify_job(args):
    pk, m, sig = args
    return S.verify(pk, m, sig)


def regions(S):
    """Named byte ranges of a signature, in Spec.lean's layout."""
    N, K, A, V = S.N, S.K, S.A, S.V
    out = [("randomizer", 0, N)]
    out.append(("fors_secret", N, 2 * N))  # tree 0's secret
    out.append(("fors_path", 2 * N, N + (A + 1) * N))  # tree 0's path
    out.append(("fors_last_tree", N + (K - 1) * (A + 1) * N, N + K * (A + 1) * N))
    at = N + K * (A + 1) * N
    for layer, h in enumerate(S.LAYERS):
        out.append((f"l{layer}_counter", at, at + 4))
        out.append((f"l{layer}_chain", at + 4, at + 4 + S.V * N))
        out.append((f"l{layer}_path", at + 4 + V * N, at + 4 + V * N + h * N))
        at += 4 + V * N + h * N
    assert at == S.SIG
    return out


def main():
    ref_path, out = sys.argv[1], sys.argv[2]
    init(ref_path)
    rnd = random.Random(SEED)
    seeds = [rnd.randbytes(32) for _ in range(KEYS)]
    msgs = [[rnd.randbytes(S.MSG_LEN) for _ in range(MESSAGES_PER_KEY)] for _ in range(KEYS)]
    with multiprocessing.Pool(2, initializer=init, initargs=(ref_path,)) as pool:
        signed = pool.map(sign_job, list(zip(seeds, msgs)))
        keys = [pk for pk, _ in signed]
        sigs = []  # (key, msg index, bytes)
        for k, (_, ss) in enumerate(signed):
            for j, sig in enumerate(ss):
                sigs.append((k, k * MESSAGES_PER_KEY + j, sig))
        flat_msgs = [m for ms in msgs for m in ms]
        garbage = [rnd.randbytes(S.SIG) for _ in range(GARBAGE)]

        def flip(n, lo, hi):
            off = rnd.randrange(lo, hi)
            return f"{n}/{off}/{1 << rnd.randrange(8)}"

        cases = []  # label, pk spec, msg spec, sig spec
        for s, (k, m, _) in enumerate(sigs):
            cases.append(("valid", f"{k}", f"{m}", f"{s}"))
            for _ in range(2):
                cases.append(("sig_byte", f"{k}", f"{m}", flip(s, 0, S.SIG)))
            for name, lo, hi in regions(S):
                cases.append((f"sig_{name}", f"{k}", f"{m}", flip(s, lo, hi)))
            cases.append(("msg_byte", f"{k}", flip(m, 0, 32), f"{s}"))
            # the last 8 bytes: what the 40-byte signature hash adds to its 32-byte prefix
            cases.append(("msg_tail", f"{k}", flip(m, 32, S.MSG_LEN), f"{s}"))
            other_m = k * MESSAGES_PER_KEY + (1 - (m % MESSAGES_PER_KEY))
            cases.append(("other_message", f"{k}", f"{other_m}", f"{s}"))
            cases.append(("wrong_key", f"{(k + 1) % KEYS}", f"{m}", f"{s}"))
            cases.append(("pk_seed_byte", flip(k, 0, S.N), f"{m}", f"{s}"))
            cases.append(("pk_root_byte", flip(k, S.N, 2 * S.N), f"{m}", f"{s}"))
        for g in range(GARBAGE):
            cases.append(("garbage", "0", "0", f"g{g}"))

        def derive(spec, base):
            parts = spec.split("/")
            b = bytearray(base[int(parts[0])])
            if len(parts) == 3:
                b[int(parts[1])] ^= int(parts[2])
            return bytes(b)

        def sig_of(spec):
            return garbage[int(spec[1:])] if spec.startswith("g") else derive(spec, [x[2] for x in sigs])

        inputs = [(derive(p, keys), derive(m, flat_msgs), sig_of(s)) for _, p, m, s in cases]
        answers = pool.map(verify_job, inputs)

    with open(out, "w") as o:
        o.write(f"# leanSPHINCS differential corpus: lean-sphincs 27c690a4 evm/sphincs.py, seed {SEED:#x}\n")
        for k, (seed, pk) in enumerate(zip(seeds, keys)):
            o.write(f"key {k} {seed.hex()} {pk.hex()}\n")
        for i, m in enumerate(flat_msgs):
            o.write(f"msg {i} {m.hex()}\n")
        for i, (k, m, sig) in enumerate(sigs):
            o.write(f"sig {i} {k} {m} {sig.hex()}\n")
        for i, g in enumerate(garbage):
            o.write(f"garbage {i} {g.hex()}\n")
        for (label, p, m, s), ok in zip(cases, answers):
            o.write(f"case {label} {p} {m} {s} {int(ok)}\n")
    print("cases", len(cases), "accepted", sum(answers), file=sys.stderr)


if __name__ == "__main__":
    main()
