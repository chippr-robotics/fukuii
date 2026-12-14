"""A leanVM-signed corpus for EIP-8141's LEANSPHINCS_VERIFIER, in the verifier's input form.

usage: python -I gen_leanvm.py <out file> [keys] [sigs per key]

Keys come from py_lean_pq.SphincsSecretKey.from_seed on seeds drawn from random.Random(0x81a35746); each signs
random 32-byte messages `msg` as EELS's LeanSphincsKey.sign_message does, over `msg || 00000000`.

A case is a verifier input `keccak256(pk) || msg || pk || sig` (5,746 bytes), built from a base key, message and
signature, with at most one byte XORed at an offset of the input. `expected` is EIP-8141's `leansphincs_verifier` with
leanVM as `leansphincs_verify`:
  - a change in `key` [0,32) or in `pk` [64,100) breaks `key == keccak256(pk)`, which the verifier checks first, so
    the answer is 0 (keccak256 is not recomputed here: the base key is keccak256 of the base pk, and the test computes
    it with fukuii's kec256);
  - otherwise the answer is py_lean_pq.sphincs_verify(pk, msg || 00000000, sig).
For a changed pk, leanVM's own answer on (changed pk, msg || 0, sig) is also asked, and must be 0.
"""

import random
import sys

import py_lean_pq as lpq

PK, SIG, MSG = 36, 5646, 32
INPUT = 64 + PK + SIG
# Signature sections at lean-sphincs e03316d (n = 18; FORS k = 16, a = 10; WOTS v = 36, counter 4; h = 5, 5, 18).
N = 18
FORS_END = N + 16 * 11 * N
WOTS = 4 + 36 * N
SECTIONS = [("randomizer", 0, N), ("fors", N, FORS_END)]
_o = FORS_END
for _l, _h in enumerate((5, 5, 18)):
    SECTIONS += [
        (f"l{_l}_counter", _o, _o + 4),
        (f"l{_l}_chain", _o + 4, _o + WOTS),
        (f"l{_l}_path", _o + WOTS, _o + WOTS + _h * N),
    ]
    _o += WOTS + _h * N
assert _o == SIG, _o


def verify(pk: bytes, msg36: bytes, sig: bytes) -> bool:
    try:
        lpq.sphincs_verify(pk, msg36, sig)
    except lpq.LeanPqError:
        return False
    return True


def main() -> None:
    out = sys.argv[1]
    nkeys = int(sys.argv[2]) if len(sys.argv) > 2 else 8
    per = int(sys.argv[3]) if len(sys.argv) > 3 else 2
    rng = random.Random(0x81A35746)
    keys, msgs, sigs, cases = [], [], [], []
    for k in range(nkeys):
        seed = rng.randbytes(32)
        sk = lpq.SphincsSecretKey.from_seed(seed)
        keys.append((seed, sk.public_key))
        assert len(sk.public_key) == PK
        for _ in range(per):
            m = len(msgs)
            msgs.append(rng.randbytes(MSG))
            sig = sk.sign(msgs[m] + bytes(4))
            assert len(sig) == SIG
            sigs.append((k, m, sig))

    def case(label, k, m, s, off=None, mask=None):
        pk, msg, sig = keys[k][1], msgs[m], sigs[s][2]
        if off is None:
            exp = verify(pk, msg + bytes(4), sig)
            tweak = "-"
        else:
            tweak = f"{off}/{mask}"
            if off < 32:
                exp = False
            elif off < 64:
                b = bytearray(msg)
                b[off - 32] ^= mask
                exp = verify(pk, bytes(b) + bytes(4), sig)
            elif off < 100:
                b = bytearray(pk)
                b[off - 64] ^= mask
                assert not verify(bytes(b), msg + bytes(4), sig), f"leanVM accepts a changed pk: {label} {s}"
                exp = False
            else:
                b = bytearray(sig)
                b[off - 100] ^= mask
                exp = verify(pk, msg + bytes(4), bytes(b))
        cases.append(f"case {label} {k} {m} {s} {tweak} {int(exp)}")

    for s, (k, m, _) in enumerate(sigs):
        case("valid", k, m, s)
        for name, lo, hi in SECTIONS:
            case(f"sig_{name}", k, m, s, 100 + rng.randrange(lo, hi), 1 << rng.randrange(8))
        case("msg_byte", k, m, s, 32 + rng.randrange(MSG), 1 << rng.randrange(8))
        case("key_byte", k, m, s, rng.randrange(32), 1 << rng.randrange(8))
        case("pk_seed_byte", k, m, s, 64 + rng.randrange(N), 1 << rng.randrange(8))
        case("pk_root_byte", k, m, s, 64 + N + rng.randrange(N), 1 << rng.randrange(8))
        case("other_message", k, (m + 1) % len(msgs), s)
        # another key's pk with this signature: key = keccak256(that pk), so only the signature check can refuse it
        case("wrong_key", (k + 1) % nkeys, m, s)

    with open(out, "w") as f:
        f.write(
            f"# leanSPHINCS verifier corpus: py-lean-pq {lpq.__version__} (leanVM, PROTOCOL_VERSION "
            f"{lpq.PROTOCOL_VERSION}), seed 0x81a35746, {nkeys} keys x {per} signatures\n"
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
