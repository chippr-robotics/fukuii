"""Offline checks of this runner: no node, no wallet, no funds.

Its codec, hashes, claims, proofs and gas formula must reproduce the hegota-devnet-1 vectors, and the test wallet's code is run
in a small interpreter. A difference is a finding about the runner, the vectors or the EIP text: read the case before
changing anything.
"""

import json
from dataclasses import replace
from pathlib import Path

import frames as F
import pqreg
import rlp
from eth_hash.auto import keccak

HERE = Path(__file__).resolve().parent
VECTORS = HERE.parents[1] / "src/test/resources/eip8141"


def unhex(s):
    return bytes.fromhex(s.removeprefix("0x"))


def hash_vectors(row):
    for v in json.loads((VECTORS / "hegota-devnet-v1.0.0/tx-hash-vectors.json").read_text()) + [
            json.loads((HERE / "vectors/mixed-signatures.json").read_text())]:
        raw = unhex(v["rawTransaction"])
        tx = F.decode(raw)
        h = tx.sig_hash()
        got = {"rawTransaction": tx.raw(), "signingPreimage": tx.preimage(), "sigHash": h[:32], "wideSigHash": h,
               "txHash": tx.hash(), "payloadHash": tx.payload_hash()}
        bad = [k for k, x in got.items() if k in v and x != unhex(v[k])]
        if v.get("validTransaction", True):  # the two invalid ones leave out what they have no value for
            bad += [f"no {k}" for k in got if k not in v]
        proofs = [f for f in tx.frames if f.mode == F.PROOF]
        for f, p in zip(proofs, v.get("proofs", [])):
            if F.elide(f).data != unhex(p["elidedData"]):
                bad.append("elidedData")
        if "resolvedClaims" in v and [F.resolve_claim(f.data, h) for f in proofs] != [unhex(c) for c in v["resolvedClaims"]]:
            bad.append("resolvedClaims")
        why = F.static_violation(tx)
        if (why is None) != v.get("validTransaction", True):
            bad.append(f"static rules: {why}")
        if v["name"] == "mixed-signatures" and not all(F.verify_claim(f, h) for f in proofs):
            bad.append("proofs")
        row(f"hash vector {v['name']}", not bad, ", ".join(bad))


def pool_vectors(row):
    """Whole transactions from the tests-hegota-devnet@v1.0.0 fixtures."""
    count, wrong = {}, []
    for line in (VECTORS / "fixtures-hegota-devnet-v1.0.0/frame-pool-vectors.txt").read_text().splitlines():
        if not line or line[0] == "#":
            continue
        label, source, raw = line.split()[0], " ".join(line.split()[1:-1]), unhex(line.split()[-1])
        try:
            tx = F.decode(raw)
            if tx.raw() != raw:
                wrong.append(f"{source}: re-encodes differently")
            why = F.static_violation(tx)
            ok = why is None and all(F.verify_claim(f, tx.sig_hash()) for f in tx.frames if f.mode == F.PROOF and f.target in F.VERIFIER_GAS)
            got = "static-violation" if why else "claims-hold" if ok else "claim-fails"
        except ValueError as e:
            got, why = "static-violation", f"decoding: {e}"
        count[label] = count.get(label, 0) + 1
        if got != label:
            wrong.append(f"{source}: {got} ({why}), expected {label}")
    row(f"fixture transactions judged as the fixtures do: {count}", bool(count) and not wrong, "; ".join(wrong[:5]) + (f" and {len(wrong) - 5} more" if len(wrong) > 5 else ""))


def gas_vectors(row):
    """The gas of the frame transactions in the EELS blocks the repository keeps, from their receipts."""
    seen, exact, wrong = 0, 0, []
    fixtures = json.loads((VECTORS.parent / "eest-regression/bogota-frame-pool.json").read_text())
    for name, test in fixtures.items():
        for block in test["blocks"]:
            before = 0
            for raw, receipt in zip(rlp.decode(unhex(block["rlp"]))[1], block.get("receipts", [])):
                total = int(receipt["cumulativeGasUsed"], 16)
                used, before = total - before, total
                if not isinstance(raw, bytes) or raw[0] != 6:
                    continue
                tx, frame_receipts = F.decode(raw), rlp.decode(unhex(receipt["rlp"])[1:])[2]
                execution, state = (sum(F.uint(f[1][i]) for f in frame_receipts) for i in (0, 1))
                least, most = F.gas_bounds(tx, execution, state)
                seen, exact = seen + 1, exact + (used == most)
                if not least <= used <= most:
                    wrong.append(f"{name.split('::')[-1]}: used {used}, computed {least} to {most}")
    row(f"the gas of {seen} frame transactions in EELS blocks", exact > 0 and not wrong, "; ".join(wrong) or f"{exact} exactly")


def lean_vectors(row):
    d = VECTORS / "lean-sphincs-27c690a4"
    lines = [x.split() for x in (d / "eip-mixed-signatures.txt").read_text().splitlines() if x and x[0] != "#"]
    row("the EIP's leanSPHINCS verifier input", all(F.verifier_accepts(F.LEAN, unhex(x[2])) == (x[1] == "1") for x in lines), f"{len(lines)} input")
    parts, n, wrong = {"key": [], "msg": [], "sig": []}, 0, []
    for x in (d / "leanvm-verifier.txt").read_text().splitlines():
        x = x.split()
        if not x or x[0] == "#":
            continue
        if x[0] in parts:  # key <n> <seed> <key>, msg <n> <msg>, sig <n> <key> <msg> <sig>
            parts[x[0]].append(unhex(x[-1]))
        elif x[0] == "case":  # case <name> <key> <msg> <sig> <offset>/<xor> or - <accepted>
            data = bytearray(b"\x28\x28" + parts["key"][int(x[2])] + parts["msg"][int(x[3])] + parts["sig"][int(x[4])])
            if x[5] != "-":
                at, xor = x[5].split("/")
                data[int(at)] ^= int(xor)
            n += 1
            if F.verifier_accepts(F.LEAN, bytes(data)) != (x[6] == "1"):
                wrong.append(" ".join(x))
    row(f"{n} leanVM verifier cases", n > 0 and not wrong, "; ".join(wrong[:5]))


def xmss_vectors(row):
    d = json.loads((HERE / "vectors/leanxmss-pop-chain-1.json").read_text())
    ok = []
    for p in d["proofs"]:
        bls, key, sig = (unhex(p[k]) for k in ("blsPubkey", "xmssPubkey", "signature"))
        ok.append(pqreg.xmss_ok(key, pqreg.pop_message(1, bls, key), sig) and not pqreg.xmss_ok(key, pqreg.pop_message(2, bls, key), sig))
    row(f"{len(ok)} EIP-8483 proofs of possession hold for chain 1 and not for chain 2", bool(ok) and all(ok))
    k = pqreg.Xmss(keccak(b"selfcheck"), 0xA5C37E18)
    sig = k.possession(702633016, bytes(48))
    row("a proof of possession made here verifies", len(sig) == 2264 and pqreg.xmss_ok(k.key, pqreg.pop_message(702633016, bytes(48), k.key), sig))


def round_trip(row):
    a, l = F.Secp(keccak(b"a")), F.Lean(keccak(b"l"))
    body = [F.Frame(F.VERIFY, F.BOTH, None, 25000), F.Frame(F.SENDER, 0, bytes(19) + b"\7", 30000, F.NEW_ACCOUNT_STATE, 5)]
    tx = F.build(1, 0, a.address, [a, l, (l, bytes(range(1, 41)))], body, 7)
    held = [F.verify_claim(f, tx.sig_hash()) for f in tx.frames if f.mode == F.PROOF]
    row("a transaction built here is well formed and its claims hold", F.decode(tx.raw()) == tx and F.static_violation(tx) is None and held == [True] * 3)
    other = replace(tx, nonce=1)
    held = [F.verify_claim(f, other.sig_hash()) for f in other.frames if f.mode == F.PROOF]
    row("its proofs do not hold for another nonce, except the one over a fixed message", held == [False, False, True])


# --- the test wallet ---------------------------------------------------------------------------------------------------


def run_wallet(calldata=b"", caller=F.FACTORY, storage=None, claims=(), scope=0, me=bytes(19) + b"\x99"):
    """What F.WALLET does: ("approve", scope), ("delegate", address), "stop" or "revert", and its storage. Only the
    instructions the wallet uses exist; anything else fails the check. `claims`: resolved (verifier, claim) pairs, with
    the signature hash written as 40 bytes 0x55."""
    code, pc, st, mem = F.WALLET, 0, [], bytearray(512)
    store = dict(storage or {})
    while True:
        op = code[pc]
        pc += 1
        if op == 0x5F or 0x60 <= op <= 0x7F:
            st.append(F.uint(code[pc:pc + op - 0x5F]))
            pc += op - 0x5F
        elif op == 0x00:
            return "stop", store
        elif op == 0x5B:
            pass
        elif op in (0x14, 0x1B, 0x1C):
            x, y = st.pop(), st.pop()
            st.append({0x14: lambda: int(x == y), 0x1B: lambda: (y << x) % 2**256, 0x1C: lambda: y >> x}[op]())
        elif op == 0x15:
            st.append(int(st.pop() == 0))
        elif op in (0x30, 0x33):
            st.append(F.uint(me if op == 0x30 else caller))
        elif op == 0x35:
            at = st.pop()
            st.append(F.uint(calldata[at:at + 32].ljust(32, b"\0")))
        elif op == 0x36:
            st.append(len(calldata))
        elif op == 0x80:
            st.append(st[-1])
        elif op == 0x52:
            at, v = st.pop(), st.pop()
            mem[at:at + 32] = v.to_bytes(32, "big")
        elif op == 0x54:
            st.append(store.get(st.pop(), 0))
        elif op == 0x55:
            at, v = st.pop(), st.pop()
            store[at] = v
        elif op in (0x56, 0x57):
            to = st.pop()
            if op == 0x56 or st.pop():
                assert code[to] == 0x5B, f"jump to {to}, not a JUMPDEST"
                pc = to
        elif op == 0xA7:
            return ("delegate", st.pop().to_bytes(20, "big")), store
        elif op == 0xAA:
            offset, length, asked = st.pop(), st.pop(), st.pop()
            assert offset == length == 0
            return ("approve", asked), store
        elif op == 0xB0:
            assert st.pop() == 0x0A
            st.append(77)
        elif op == 0xB3:
            assert (st.pop(), st.pop()) == (77, 6)
            st.append(scope)
        elif op == 0xB4:
            verifier, at, n = st.pop(), st.pop(), st.pop()
            st.append(int((verifier.to_bytes(20, "big"), F.resolve_claim(bytes(mem[at:at + n]), b"\x55" * 40)) in claims))
        elif op == 0xFD:
            return "revert", dict(storage or {})
        else:
            raise AssertionError(f"opcode {op:#x} is not in the interpreter")


def wallet(row):
    entry, me = bytes(19) + b"\xaa", bytes(19) + b"\x99"
    k1, k2 = bytes(range(1, 41)), bytes(range(101, 141))
    held = {0: F.uint(k1[:32]), 1: F.uint(k1[32:].ljust(32, b"\0"))}
    new = {0: F.uint(k2[:32]), 1: F.uint(k2[32:].ljust(32, b"\0"))}
    signed = lambda k: (F.LEAN, F.claim(k, b"\x55" * 40))
    cases = {
        "approves the frame's scope for its key's claim": (dict(caller=entry, storage=held, claims=[signed(k1)], scope=3), ("approve", 3), held),
        "another key's claim": (dict(caller=entry, storage=held, claims=[signed(k2)], scope=3), "revert", held),
        "its key's claim over another message": (dict(caller=entry, storage=held, claims=[(F.LEAN, F.claim(k1, k2))], scope=3), "revert", held),
        "its key's claim under another verifier": (dict(caller=entry, storage=held, claims=[(F.SECP, signed(k1)[1])], scope=3), "revert", held),
        "no key set": (dict(caller=entry, scope=3), "revert", {}),
        "accepts ETH": (dict(storage=held), "stop", held),
        "sets a first key that signed": (dict(calldata=b"\1" + k2, caller=me, claims=[signed(k2)]), "stop", new),
        "rotates to a key that signed": (dict(calldata=b"\1" + k2, caller=me, storage=held, claims=[signed(k1), signed(k2)]), "stop", new),
        "a new key that did not sign": (dict(calldata=b"\1" + k2, caller=me, storage=held, claims=[signed(k1)]), "revert", held),
        "a key set by another account": (dict(calldata=b"\1" + k2, storage=held, claims=[signed(k2)]), "revert", held),
        "sets a first key without a proof": (dict(calldata=b"\3" + k2, caller=me), "stop", new),
        "only a first key without a proof": (dict(calldata=b"\3" + k2, caller=me, storage=held), "revert", held),
        "redelegates": (dict(calldata=b"\2" + F.FACTORY, caller=me, storage=held), ("delegate", F.FACTORY), held),
        "a redelegation by another account": (dict(calldata=b"\2" + F.FACTORY, storage=held), "revert", held),
        "an unknown operation": (dict(calldata=b"\4", caller=me, storage=held), "revert", held),
    }
    wrong = [f"{name}: {got}" for name, (kw, want, after) in cases.items() if (got := run_wallet(**kw)) != (want, after)]
    row(f"the test wallet's code: {len(cases)} cases in an interpreter", not wrong, "; ".join(wrong))


def addresses(row):
    """CREATE2 and the keyed account's storage layout."""
    words = F.key_words(F.LEAN, bytes(range(1, 41)))
    ok = len(words) == 2 and b"".join(words) == F.LEAN + b"\x28" + bytes(range(1, 41)) + bytes(3)
    row("a 40-byte key takes two storage words, a 44-byte one three", ok and len(F.key_words(F.LEAN, bytes([1]) * 44)) == 3)
    # EIP-1014, example 5
    got = keccak(b"\xff" + unhex("00000000000000000000000000000000deadbeef") + (0xCAFEBABE).to_bytes(32, "big") + keccak(unhex("deadbeef")))[12:]
    row("KEY_SLOT is the ERC-7201 slot of eip8141.key", F.KEY_SLOT == F.uint(keccak((F.uint(keccak(b"eip8141.key")) - 1).to_bytes(32, "big"))) & ~0xFF)
    row("CREATE2 formula against EIP-1014's example", got == unhex("60f3f640a8508fc6a86d45df051962668e1e8ac7"))


def run(row):
    for part in (hash_vectors, pool_vectors, gas_vectors, lean_vectors, xmss_vectors, round_trip, wallet, addresses):
        part(row)
