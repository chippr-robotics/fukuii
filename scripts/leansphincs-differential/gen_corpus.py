#!/usr/bin/env python3
"""Generate the leanSPHINCS differential corpus from the EthLib reference (B-740, watchword rule 5).

The reference is ethereum/EthLib's own Lean code at the commit EIP-8141 pins for LEANSPHINCS_VERIFIER. This script copies
the leanSPHINCS modules and their transitive imports (no Mathlib) out of an EthLib checkout at that commit, builds them
with the pinned Lean toolchain beside the stdin/stdout driver in this directory (Main.lean, lakefile.lean), and asks the
driver for key generation, signing and verification on random inputs drawn from a fixed seed. fukuii's
LeanSphincsDifferentialSpec then replays every case through LeanSphincs.verify and must give the reference's answer.

Usage (exact command in SOURCE.md next to the corpus):

    python3 -I scripts/leansphincs-differential/gen_corpus.py \
        --ethlib <EthLib checkout at f0e41b61> --lean-bin <lean-4.36.0-linux/bin> \
        --work <empty scratch dir> \
        --out crypto/src/test/resources/leansphincs/differential-f0e41b61/corpus.txt

The output is byte-identical on every run: the inputs come from random.Random(SEED), and the reference is deterministic.
"""

import argparse
import os
import random
import re
import shutil
import subprocess
import sys

PIN = "f0e41b61ed6349f7ae35e8a4528c7da847bf27a8"
LEAN_TOOLCHAIN = "leanprover/lean4:v4.36.0"
SEED = 0x8141_0740
KEYS = 8
MESSAGES_PER_KEY = 2
GARBAGE = 2
SIG_SIZE = 7740
PK_SIZE = 32
MSG_SIZE = 32
# Signature regions (EthLib Serialization: forsOffset, bottomOffset, middleOffset, topOffset).
REGIONS = [("randomizer", 0, 16), ("fors", 16, 4240), ("bottom", 4240, 5396), ("middle", 5396, 6552),
           ("top", 6552, 7740)]
ROOTS = ["EthLib.Cryptography.Sphincs.KeyGen", "EthLib.Cryptography.Sphincs.Sign",
         "EthLib.Cryptography.Sphincs.Serialization", "EthLib.Base.Bytes"]
HERE = os.path.dirname(os.path.abspath(__file__))


def closure(ethlib):
    """Every EthLib module the roots import, transitively; fail on any import outside EthLib."""
    seen, stack = set(), list(ROOTS)
    while stack:
        mod = stack.pop()
        if mod in seen:
            continue
        seen.add(mod)
        path = os.path.join(ethlib, mod.replace(".", "/") + ".lean")
        with open(path, encoding="utf-8") as f:
            for line in f:
                m = re.match(r"^\s*(?:public\s+)?(?:meta\s+)?import\s+(?:all\s+)?([\w.]+)", line)
                if m:
                    if not m.group(1).startswith("EthLib."):
                        sys.exit(f"{mod} imports {m.group(1)}: not a pure-core module set")
                    stack.append(m.group(1))
    return sorted(seen)


def build(ethlib, lean_bin, work):
    head = subprocess.run(["git", "-C", ethlib, "rev-parse", "HEAD"], capture_output=True, text=True,
                          check=True).stdout.strip()
    if head != PIN:
        sys.exit(f"EthLib checkout is at {head}, not {PIN}")
    with open(os.path.join(ethlib, "lean-toolchain"), encoding="utf-8") as f:
        if f.read().strip() != LEAN_TOOLCHAIN:
            sys.exit("EthLib lean-toolchain moved")
    if os.listdir(work):
        sys.exit(f"{work} is not empty")
    for mod in closure(ethlib):
        rel = mod.replace(".", "/") + ".lean"
        os.makedirs(os.path.dirname(os.path.join(work, rel)), exist_ok=True)
        shutil.copyfile(os.path.join(ethlib, rel), os.path.join(work, rel))
    for name in ("Main.lean", "lakefile.lean"):
        shutil.copyfile(os.path.join(HERE, name), os.path.join(work, name))
    env = dict(os.environ, PATH=lean_bin + os.pathsep + os.environ["PATH"])
    subprocess.run(["lake", "build"], cwd=work, env=env, check=True, stdout=subprocess.DEVNULL)
    return os.path.join(work, ".lake", "build", "bin", "sphincsref")


class Reference:
    def __init__(self, exe):
        self.proc = subprocess.Popen([exe], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)

    def ask(self, *words):
        self.proc.stdin.write(" ".join(words) + "\n")
        self.proc.stdin.flush()
        answer = self.proc.stdout.readline().strip()
        if answer.startswith("error"):
            sys.exit(f"reference refused {words[0]}: {answer}")
        return answer


def flip(data, off, mask):
    out = bytearray(data)
    out[off] ^= mask
    return bytes(out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--ethlib", required=True)
    ap.add_argument("--lean-bin", required=True)
    ap.add_argument("--work", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    ref = Reference(build(os.path.abspath(args.ethlib), os.path.abspath(args.lean_bin), os.path.abspath(args.work)))
    rng = random.Random(SEED)

    def rand(n):
        return bytes(rng.getrandbits(8) for _ in range(n))

    def mask():
        return rng.randrange(1, 256)

    keys, msgs, sigs = [], [], []  # sigs[s] = (key index, message index, signature)
    for k in range(KEYS):
        seed = rand(32)
        pk = bytes.fromhex(ref.ask("keygen", seed.hex()))
        keys.append((seed, pk))
        for _ in range(MESSAGES_PER_KEY):
            m = rand(MSG_SIZE)
            msgs.append(m)
            sig = bytes.fromhex(ref.ask("sign", seed.hex(), m.hex()))
            assert len(sig) == SIG_SIZE
            sigs.append((k, len(msgs) - 1, sig))
    garbage = [rand(SIG_SIZE) for _ in range(GARBAGE)]

    cases = []  # (label, pk spec, msg spec, sig spec, pk, msg, sig)

    def add(label, pk_spec, msg_spec, sig_spec, pk, msg, sig):
        cases.append((label, pk_spec, msg_spec, sig_spec, pk, msg, sig))

    for s, (k, m, sig) in enumerate(sigs):
        pk, msg = keys[k][1], msgs[m]
        add("valid", f"{k}", f"{m}", f"{s}", pk, msg, sig)
        for _ in range(2):
            off, x = rng.randrange(SIG_SIZE), mask()
            add("sig_byte", f"{k}", f"{m}", f"{s}/{off}/{x}", pk, msg, flip(sig, off, x))
        for region, lo, hi in REGIONS:
            off, x = rng.randrange(lo, hi), mask()
            add(f"sig_{region}", f"{k}", f"{m}", f"{s}/{off}/{x}", pk, msg, flip(sig, off, x))
        for _ in range(2):
            off, x = rng.randrange(MSG_SIZE), mask()
            add("msg_byte", f"{k}", f"{m}/{off}/{x}", f"{s}", pk, flip(msg, off, x), sig)
        other = (m + 1) if m % 2 == 0 else (m - 1)  # the key's other message
        add("other_message", f"{k}", f"{other}", f"{s}", pk, msgs[other], sig)
        wrong = (k + 1 + rng.randrange(KEYS - 1)) % KEYS
        add("wrong_key", f"{wrong}", f"{m}", f"{s}", keys[wrong][1], msg, sig)
        for lo, hi in ((0, 16), (16, 32)):  # PK.seed, then PK.root
            off, x = rng.randrange(lo, hi), mask()
            add("pk_byte", f"{k}/{off}/{x}", f"{m}", f"{s}", flip(pk, off, x), msg, sig)
    for g in range(GARBAGE):
        k, m = rng.randrange(KEYS), rng.randrange(len(msgs))
        add("garbage", f"{k}", f"{m}", f"g{g}", keys[k][1], msgs[m], garbage[g])

    lines = [
        "# leanSPHINCS differential corpus: answers of the EthLib reference (ethereum/EthLib",
        f"# {PIN}, Lean {LEAN_TOOLCHAIN}) on random inputs. Generated by",
        "# scripts/leansphincs-differential/gen_corpus.py (command and provenance in SOURCE.md). Do not edit; regenerate.",
        f"# rng seed {SEED:#x}; {KEYS} keys, {MESSAGES_PER_KEY} messages each, {GARBAGE} garbage signatures.",
        "#",
        "# key <i> <seed> <public key>               reference key_gen",
        "# msg <j> <message>",
        "# sig <s> <key i> <msg j> <signature>        reference sign(seed_i, msg_j)",
        "# garbage <g> <7740 random bytes>",
        "# case <label> <pk> <msg> <sig> <1|0>        reference verify; <pk>/<msg> is an index or index/offset/xormask,",
        "#                                             <sig> is s, s/offset/xormask or g<g>",
    ]
    lines += [f"key {i} {seed.hex()} {pk.hex()}" for i, (seed, pk) in enumerate(keys)]
    lines += [f"msg {j} {m.hex()}" for j, m in enumerate(msgs)]
    lines += [f"sig {s} {k} {m} {sig.hex()}" for s, (k, m, sig) in enumerate(sigs)]
    lines += [f"garbage {g} {b.hex()}" for g, b in enumerate(garbage)]
    for label, pk_spec, msg_spec, sig_spec, pk, msg, sig in cases:
        lines.append(f"case {label} {pk_spec} {msg_spec} {sig_spec} {ref.ask('verify', pk.hex(), msg.hex(), sig.hex())}")
    with open(args.out, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    accepted = sum(1 for line in lines if line.startswith("case ") and line.endswith(" 1"))
    print(f"{len(cases)} cases, {accepted} accepted by the reference -> {args.out}")


if __name__ == "__main__":
    main()
