"""A Safe owner whose signature is leanSPHINCS, through EIP-1271 (B-992), on hegota-devnet-1.

B-981 found that Safe v1.4.1 keeps working when its owners move to leanSPHINCS, through approveHash or execTransaction
sent in a frame transaction; its EIP-1271 path (v=0) had no contract to call. This adds one: LeanSphincsOwner
(contracts/LeanSphincsOwner.sol), whose isValidSignature verifies a 160-bit leanSPHINCS signature in EVM code. EIP-8141's
protocol verifier cannot do it, since only a PROOF frame evaluates it.

  1. The verifier against py_lean_pq, before anything is deployed: eth_call with the runtime code as a state override,
     on the node under test. Valid signatures over several messages verify; a tampered message, a byte flipped in each
     part of the signature, another key and a wrong length do not, and none of them reverts.
  2. The owner contract deployed for a fresh leanSPHINCS key; both EIP-1271 forms answer their magic value.
  3. A 1-of-1 Safe owned by the contract, and a 2-of-2 Safe owned by an ECDSA key and the contract, each send ETH
     with a contract signature (v=0). A signature over another hash, one by another key, and one cut short are refused
     with GS024 on the node and the reference.

The Safe contracts are B-981's (safe.py, safe-1.4.1.json in the results directory). The artifact is contracts/LeanSphincsOwner.json,
built by contracts/build.py with a pinned solc; this script needs no compiler.
"""

import json
import sys
from pathlib import Path

import frames as F
import safe as S
from eth_abi import decode, encode
from eth_hash.auto import keccak

ARTIFACT = Path(__file__).resolve().parent / "contracts" / "LeanSphincsOwner.json"
PROBE = bytes.fromhex("1271" * 10)  # where the runtime code is placed for the eth_call checks
MAGIC, LEGACY_MAGIC = "1626ba7e", "20c13b0b"
W = S.W
PK, HASH, OPENING = 40, 20, 220  # bytes of a public key, a hash value, a FORS opening
LAYERS = [PK + 3760 + 904 * i for i in range(3)]  # after R and 17 openings; WOTS counter 4, 40 chains, then the path


def artifact():
    if not ARTIFACT.exists():
        sys.exit(f"{ARTIFACT} is missing: build it with contracts/build.py")
    a = json.loads(ARTIFACT.read_text())
    runtime = bytes.fromhex(a["runtime"][2:])
    if keccak(runtime).hex() != a["runtime_keccak"][2:]:
        sys.exit(f"{ARTIFACT}: runtime_keccak does not match its runtime code")
    return bytes.fromhex(a["bytecode"][2:]), runtime, a


class Owner:
    """A leanSPHINCS key as the contract knows it: by the hash of its public key, with the public key in each signature.
    Its 40-byte messages are a 32-byte hash and eight zero bytes, the contract's own rule."""

    def __init__(self, lean):
        self._lean, self.key = lean, keccak(lean.key)

    def prove(self, msg32):
        return self._lean.key + self._lean.prove(msg32 + bytes(8))


def reference(key, msg32, proof):
    """py_lean_pq's answer for the contract's verify()."""
    return keccak(proof[:PK]) == key and F.lean_ok(proof[:PK], msg32 + bytes(8), proof[PK:])


def contract_sig(owner, offset):
    """v=0: r is the owner contract, s the offset of its signature bytes in the dynamic part."""
    return owner.rjust(32, b"\0") + offset.to_bytes(32, "big") + b"\0"


def dynamic(proof):
    return len(proof).to_bytes(32, "big") + proof


def safe_1271(r):
    r.need(3)
    init, runtime, art = artifact()
    r.row(f"LeanSphincsOwner artifact: solc {art['compiler']}, {len(runtime):,} bytes", True, art["runtime_keccak"][:18])

    lean, other = check_verifier(r, runtime)
    deploy_and_use(r, init, runtime, art, lean, other)


def check_verifier(r, runtime):
    """The verifier, against the reference implementation, before anything is deployed. Reads only."""
    override = {S.hx(PROBE): {"code": S.hx(runtime)}}

    def verify(key, msg32, proof):
        data = S.call("verify(bytes32,bytes32,bytes)", ["bytes32", "bytes32", "bytes"], [key, msg32, proof])
        out = r.node("eth_call", {"to": S.hx(PROBE), "data": S.hx(data)}, "latest", override)
        return decode(["bool"], bytes.fromhex(out[2:]))[0]

    lean = Owner(r.lean("1271-owner"))
    other = Owner(r.lean("1271-other"))
    msgs = [keccak(f"{r.id}/msg/{i}".encode()) for i in range(4)]
    for i, m in enumerate(msgs):
        p = lean.prove(m)
        r.row(f"verifier: a valid signature verifies (message {i + 1} of {len(msgs)})", verify(lean.key, m, p) and reference(lean.key, m, p))
    m = msgs[0]
    p = lean.prove(m)
    gas = r.node.num("eth_estimateGas", {"to": S.hx(PROBE), "data": S.hx(S.call("verify(bytes32,bytes32,bytes)", ["bytes32", "bytes32", "bytes"], [lean.key, m, p]))}, "latest", override)
    r.row("verifier: gas for one verification (eth_estimateGas, calldata included)", "INFO", f"{gas:,}")

    def flipped(at):
        q = bytearray(p)
        q[at] ^= 0x01
        return bytes(q)

    # pk P, pk root, R, a FORS leaf, a FORS path node, each layer's counter, a WOTS chain value and an auth path node
    parts = {"public key P": 0, "public key root": HASH, "R": PK + 3, "FORS leaf": PK + HASH + 5,
             "FORS path": PK + 2 * HASH + 7, "last FORS path": PK + HASH + 17 * OPENING - 1,
             "layer 0 counter": LAYERS[0] + 1, "layer 0 WOTS chain": LAYERS[0] + 4 + HASH * 9,
             "layer 1 auth path": LAYERS[1] + 804 + 2, "layer 2 WOTS chain": LAYERS[2] + 804 - 1,
             "layer 2 auth path": len(p) - 1}
    for name, at in parts.items():
        q = flipped(at)
        got = verify(lean.key, m, q)
        ref = reference(lean.key, m, q)
        r.row(f"verifier: a byte flipped in the {name} is refused, as py_lean_pq refuses it", got is False and ref is False)
    r.row("verifier: a signature over another message is refused", verify(lean.key, msgs[1], p) is False)
    r.row("verifier: another key's valid signature is refused", verify(lean.key, m, other.prove(m)) is False)
    r.row("verifier: the right signature under the wrong key hash is refused", verify(other.key, m, p) is False)
    r.row("verifier: one byte short is refused, without a revert", verify(lean.key, m, p[:-1]) is False)
    r.row("verifier: one byte long is refused, without a revert", verify(lean.key, m, p + b"\0") is False)

    if any(row["result"] == "FAIL" for row in r.rows):
        r.finish()
        sys.exit("the verifier disagrees with py_lean_pq: nothing is deployed")
    return lean, other


def deploy_and_use(r, init, runtime, art, lean, other):
    # The owner contract.
    data = init + encode(["bytes32"], [lean.key])
    rc = r.included(f"deploy LeanSphincsOwner ({len(runtime):,} bytes of code)", r.send(r.classic(r.funder, data=data)))
    if not rc or rc["status"] != "0x1":
        sys.exit("deploying LeanSphincsOwner failed")
    owner = bytes.fromhex(rc["contractAddress"][2:])
    expected = bytearray(runtime)
    for start, length in art["immutable_offsets"]:  # keyHash, written by the constructor
        expected[start:start + length] = lean.key
    r.row("LeanSphincsOwner: runtime code equals the artifact's, with keyHash filled in", r.code(owner) == S.hx(bytes(expected)), S.hx(owner))
    r.row("LeanSphincsOwner: deployment gas", "INFO", f"{int(rc['gasUsed'], 16):,}")
    h = keccak(f"{r.id}/1271".encode())
    for form, types, arg, magic in (("isValidSignature(bytes32,bytes)", ["bytes32", "bytes"], h, MAGIC),
                                    ("isValidSignature(bytes,bytes)", ["bytes", "bytes"], b"pre-image " + h, LEGACY_MAGIC)):
        signed = h if magic == MAGIC else keccak(arg)
        out = r.node("eth_call", {"to": S.hx(owner), "data": S.hx(S.call(form, types, [arg, lean.prove(signed)]))}, "latest")
        r.row(f"{form} answers 0x{magic} for the owner's signature", out[2:10] == magic, out[:10])
        out = r.node("eth_call", {"to": S.hx(owner), "data": S.hx(S.call(form, types, [arg, other.prove(signed)]))}, "latest")
        r.row(f"{form} answers no magic value for another key", len(out) == 66 and out[2:10] != magic, out)

    # Safes with the contract as an owner.
    k = S.contracts(r, S.artifacts())
    e1 = r.child("1271-ecdsa")
    sink = r.child("1271-sink").address
    r.fund({e1.address: 10**16})

    def new_safe(owners, threshold, label):
        setup = S.call("setup(address[],uint256,address,bytes,address,address,uint256,address)",
                       ["address[]", "uint256", "address", "bytes", "address", "address", "uint256", "address"],
                       [owners, threshold, bytes(20), b"", k["CompatibilityFallbackHandler"], bytes(20), 0, bytes(20)])
        create = S.call("createProxyWithNonce(address,bytes,uint256)", ["address", "bytes", "uint256"],
                        [k["Safe"], setup, int.from_bytes(keccak(f"{r.id}/{label}".encode()), "big")])
        rc = r.included(f"create a {label} Safe", r.send(r.classic(r.funder, k["SafeProxyFactory"], data=create)))
        if not rc or rc["status"] != "0x1":
            sys.exit(f"creating the {label} Safe failed")
        topic = S.hx(keccak(b"ProxyCreation(address,address)"))
        s = bytes.fromhex(next(lg["topics"][1] for lg in rc["logs"] if lg["topics"][0] == topic)[-40:])
        got = decode(["address[]"], bytes.fromhex(r.node("eth_call", {"to": S.hx(s), "data": S.hx(S.sel("getOwners()"))}, "latest")[2:]))[0]
        r.row(f"the {label} Safe has its owners", sorted(bytes.fromhex(a[2:]) for a in got) == sorted(owners), S.hx(s))
        r.included(f"the {label} Safe receives ETH", r.send(r.classic(r.funder, s, 10**16)))
        return s

    def execute(name, s, tx, sigs, tail):
        before = r.balance(sink)
        topic = S.hx(keccak(b"ExecutionSuccess(bytes32,uint256)"))
        rc = r.included(name, r.send(r.classic(r.funder, s, data=tx.exec_data(sigs, tail))), check=lambda x: [
            (any(lg["topics"][0] == topic for lg in x["logs"]), "no ExecutionSuccess"),
            (r.balance(sink) - before == W, f"the sink got {r.balance(sink) - before}")])
        if rc:
            r.row(f"{name}: gas used", "INFO", f"{int(rc['gasUsed'], 16):,}")

    def refused(name, s, tx, sigs, tail):
        got = S.eth_call_both(r, r.funder.address, s, tx.exec_data(sigs, tail))
        r.row(f"{name} is refused with GS024 on both", got == ["GS024", "GS024"], f"node {got[0]} reference {got[1]}")

    s1 = new_safe([owner], 1, "1-of-1 (leanSPHINCS owner contract)")
    tx = S.SafeTx(r, s1, sink, W)
    one = {owner: contract_sig(owner, 65)}
    refused("1-of-1: a signature over another hash", s1, tx, one, dynamic(lean.prove(keccak(tx.hash))))
    refused("1-of-1: another key's signature", s1, tx, one, dynamic(other.prove(tx.hash)))
    refused("1-of-1: a signature one byte short", s1, tx, one, dynamic(lean.prove(tx.hash)[:-1]))
    execute("1-of-1: the owner contract's leanSPHINCS signature executes", s1, tx, one, dynamic(lean.prove(tx.hash)))

    s2 = new_safe([e1.address, owner], 2, "2-of-2 (ECDSA + leanSPHINCS owner contract)")
    tx = S.SafeTx(r, s2, sink, W)
    two = {e1.address: S.ecdsa(e1, tx.hash), owner: contract_sig(owner, 130)}
    refused("2-of-2: ECDSA + another key's signature", s2, tx, two, dynamic(other.prove(tx.hash)))
    execute("2-of-2: ECDSA + the owner contract's leanSPHINCS signature executes", s2, tx, two, dynamic(lean.prove(tx.hash)))
    r.row("leanSPHINCS is stateless: the hypertree leaf comes from the message digest", "INFO",
          "the owner contract keeps no counter; one key signs every approval")


def add_commands(sub):
    sub.add_parser("safe-1271")


COMMANDS = {"safe-1271": safe_1271}
