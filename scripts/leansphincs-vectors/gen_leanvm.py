"""A leanVM-signed corpus for EIP-8141's LEANSPHINCS_VERIFIER, in the verifier's input form (hegota-devnet-1).

usage: python -I gen_leanvm.py <out file> [keys] [sigs per key]

Keys come from py_lean_pq.SphincsSecretKey.from_seed on seeds drawn from random.Random(0x81a36772); each signs random
40-byte messages `msg` directly: the verifier passes the 40-byte message unchanged (ethereum/EIPs#12932).

A case is a verifier input `0x28 || 0x28 || pk (40) || msg (40) || sig (6772)` (6,854 bytes), built from a base key,
message and signature, with at most one byte XORed at an offset of the input. `expected` is EIP-8141's
`leansphincs_verifier` at ethereum/EIPs#12932 with leanVM as `leansphincs_verify`:
  - a change in the two length bytes [0,2) fails `input[:2] == bytes([40, 40])`, so the answer is 0;
  - otherwise the answer is py_lean_pq.sphincs_verify(pk, msg, sig).
For a changed pk, leanVM's own answer must be 0 (asserted here).
"""

import random
import sys

import py_lean_pq as lpq

N, PK, SIG, MSG = 20, 40, 6772, 40
HEAD = bytes([PK, MSG])
PK_AT, MSG_AT, SIG_AT = 2, 2 + PK, 2 + PK + MSG
INPUT = SIG_AT + SIG
# Signature sections at lean-sphincs 27c690a4 (n = 20; FORS k = 17, a = 10; WOTS v = 40, counter 4; h = 5, 5, 20).
FORS_END = N + 17 * 11 * N
WOTS = 4 + 40 * N
SECTIONS = [("randomizer", 0, N), ("fors", N, FORS_END)]
_o = FORS_END
for _l, _h in enumerate((5, 5, 20)):
    SECTIONS += [
        (f"l{_l}_counter", _o, _o + 4),
        (f"l{_l}_chain", _o + 4, _o + WOTS),
        (f"l{_l}_path", _o + WOTS, _o + WOTS + _h * N),
    ]
    _o += WOTS + _h * N
assert _o == SIG, _o


def verify(pk: bytes, msg: bytes, sig: bytes) -> bool:
    try:
        lpq.sphincs_verify(pk, msg, sig)
    except lpq.LeanPqError:
        return False
    return True


def main() -> None:
    out = sys.argv[1]
    nkeys = int(sys.argv[2]) if len(sys.argv) > 2 else 4
    per = int(sys.argv[3]) if len(sys.argv) > 3 else 2
    rng = random.Random(0x81A36772)
    keys, msgs, sigs, cases = [], [], [], []
    for k in range(nkeys):
        seed = rng.randbytes(32)
        sk = lpq.SphincsSecretKey.from_seed(seed)
        keys.append((seed, sk.public_key))
        assert len(sk.public_key) == PK
        for _ in range(per):
            m = len(msgs)
            msgs.append(rng.randbytes(MSG))
            sig = sk.sign(msgs[m])
            assert len(sig) == SIG and verify(sk.public_key, msgs[m], sig)
            sigs.append((k, m, sig))

    def case(label, k, m, s, off=None, mask=None):
        pk, msg, sig = keys[k][1], msgs[m], sigs[s][2]
        if off is None:
            exp = verify(pk, msg, sig)
            tweak = "-"
        else:
            tweak = f"{off}/{mask}"
            if off < PK_AT:
                exp = False
            elif off < MSG_AT:
                b = bytearray(pk)
                b[off - PK_AT] ^= mask
                exp = verify(bytes(b), msg, sig)
                assert not exp, f"leanVM accepts a changed pk: {label} {s}"
            elif off < SIG_AT:
                b = bytearray(msg)
                b[off - MSG_AT] ^= mask
                exp = verify(pk, bytes(b), sig)
            else:
                b = bytearray(sig)
                b[off - SIG_AT] ^= mask
                exp = verify(pk, msg, bytes(b))
        cases.append(f"case {label} {k} {m} {s} {tweak} {int(exp)}")

    for s, (k, m, _) in enumerate(sigs):
        case("valid", k, m, s)
        for name, lo, hi in SECTIONS:
            case(f"sig_{name}", k, m, s, SIG_AT + rng.randrange(lo, hi), 1 << rng.randrange(8))
        case("msg_byte", k, m, s, MSG_AT + rng.randrange(32), 1 << rng.randrange(8))
        case("msg_tail", k, m, s, MSG_AT + 32 + rng.randrange(MSG - 32), 1 << rng.randrange(8))
        case("length_byte", k, m, s, rng.randrange(PK_AT), 1 << rng.randrange(8))
        case("pk_seed_byte", k, m, s, PK_AT + rng.randrange(N), 1 << rng.randrange(8))
        case("pk_root_byte", k, m, s, PK_AT + N + rng.randrange(N), 1 << rng.randrange(8))
        case("other_message", k, (m + 1) % len(msgs), s)
        case("wrong_key", (k + 1) % nkeys, m, s)

    with open(out, "w") as f:
        f.write(
            f"# leanSPHINCS verifier corpus: py-lean-pq {lpq.__version__} (leanVM, PROTOCOL_VERSION "
            f"{lpq.PROTOCOL_VERSION}), seed 0x81a36772, {nkeys} keys x {per} signatures\n"
        )
        for i, (seed, pk) in enumerate(keys):
            f.write(f"key {i} {seed.hex()} {pk.hex()}\n")
        for i, m in enumerate(msgs):
            f.write(f"msg {i} {m.hex()}\n")
        for i, (k, m, sig) in enumerate(sigs):
            f.write(f"sig {i} {k} {m} {sig.hex()}\n")
        for c in cases:
            f.write(c + "\n")
    acc = sum(c.endswith(" 1") for c in cases)
    print(f"{len(keys)} keys, {len(sigs)} signatures, {len(cases)} cases, {acc} accepted -> {out}")


if __name__ == "__main__":
    main()
