"""EIP-8141 frame transactions for hegota-devnet-0: codec, hashes, proofs, and a small test wallet.

Independent of fukuii on purpose: RLP from `rlp`, secp256k1 from `coincurve`, leanSPHINCS from leanVM (`py_lean_pq`,
the version EELS pins), so agreement with fukuii is evidence and not a round trip through one code base.
Pins: EIP-8141 @ 2a8d5a46, EIP-7851 @ 3e077bf4, EIP-8151 @ 78597b80.
"""

from dataclasses import dataclass, field, replace

import py_lean_pq as lpq
import rlp
from coincurve import PrivateKey, PublicKey
from eth_hash.auto import keccak

DEFAULT, VERIFY, SENDER, PROOF = 0, 1, 2, 3
PAYMENT, EXECUTION, BOTH, BATCH = 1, 2, 3, 4
SECP = bytes.fromhex("81a1").rjust(20, b"\0")
LEAN = bytes.fromhex("81a3").rjust(20, b"\0")
EXPIRY = bytes.fromhex("81413f0cF12e9b6a49B1D0439E081c577D57FfFf")
SET_DELEGATE = bytes.fromhex("ca5eb5e1")
SECP_GAS, LEAN_GAS = 3100, 23600  # verification plus the warm access charged at frame entry
# hegota-devnet-1 leanSPHINCS (lean-sphincs 27c690a4, ethereum/EIPs#12932): the claim's key is the 40-byte public key
# and its msg 40 bytes, unpadded; the proof is the signature alone. The claim layout around them (B-1008) is not here
# yet, so frame transactions with a leanSPHINCS proof cannot be built for devnet-1 until it is.
LEAN_PROOF = 6772
NEW_ACCOUNT_STATE = 120 * 1530
AUTH_STATE = 23 * 1530


def be(n: int) -> bytes:
    return n.to_bytes((n.bit_length() + 7) // 8, "big")


def num(b: bytes) -> int:
    if b[:1] == b"\0":
        raise ValueError("leading zero in an integer")
    return int.from_bytes(b, "big")


@dataclass(frozen=True)
class Frame:
    mode: int
    flags: int
    target: bytes | None
    execution: int
    state: int = 0
    value: int = 0
    data: bytes = b""

    def items(self, data=None):
        return [be(self.mode), be(self.flags), self.target or b"", [be(self.execution), be(self.state)],
                be(self.value), self.data if data is None else data]


@dataclass(frozen=True)
class FrameTx:
    chain_id: int
    nonce: int
    sender: bytes
    frames: tuple
    max_fee: int = 0
    tip: int = 0
    blobs: tuple = ()
    nonce_keys: tuple = ()

    def _payload(self, frames):
        return [be(self.chain_id), list(self.nonce_keys), be(self.nonce), self.sender, frames,
                [be(self.max_fee), be(self.tip)], list(self.blobs)]

    def raw(self) -> bytes:
        return b"\x06" + rlp.encode(self._payload([f.items() for f in self.frames]))

    def sig_hash(self) -> bytes:
        fs = [f.items([f.data[:64], be(len(f.data) - 64)]) if f.mode == PROOF else f.items() for f in self.frames]
        return keccak(b"\x06" + rlp.encode(self._payload(fs)))

    def hash(self) -> bytes:
        witness = keccak(b"".join(keccak(f.data[64:]) for f in self.frames if f.mode == PROOF))
        return keccak(b"\x06" + rlp.encode([self.sig_hash(), witness]))

    def gas(self):
        """(intrinsic, floor, max_gas), EIP-8141 "Gas Accounting"."""
        def tokens(b):
            return b.count(0) + 4 * (len(b) - b.count(0))
        intrinsic = 12000 + 475 * len(self.frames)
        for f in self.frames:
            intrinsic += 4 * (tokens(f.data[:64]) + 4 * len(f.data[64:]) if f.mode == PROOF else tokens(f.data))
            if f.value and f.target is not None and f.target != self.sender:
                intrinsic += 6000
        state = sum(f.state for f in self.frames)
        floor = 12000 + 64 * sum(len(rlp.encode(f.items())) for f in self.frames)
        return intrinsic, floor, max(intrinsic + sum(f.execution for f in self.frames), floor) + state


def decode(raw: bytes) -> FrameTx:
    assert raw[0] == 6
    c, keys, n, sender, frames, fees, blobs = rlp.decode(raw[1:])
    fs = tuple(Frame(num(m), num(fl), t or None, num(l[0]), num(l[1]), num(v), d) for m, fl, t, l, v, d in frames)
    return FrameTx(num(c), num(n), sender, fs, num(fees[0]), num(fees[1]), tuple(blobs), tuple(keys))


# --- keys ------------------------------------------------------------------------------------------------------------


class Secp:
    verifier, gas, proof_len = SECP, SECP_GAS, 65

    def __init__(self, secret: bytes):
        self.secret, self._k = secret, PrivateKey(secret)
        self.address = keccak(self._k.public_key.format(False)[1:])[12:]
        self.key = self.address.rjust(32, b"\0")

    def prove(self, msg: bytes) -> bytes:
        s = self._k.sign_recoverable(msg, hasher=None)  # r || s || v, low-s
        return s[64:] + s[:64]


class Lean:
    verifier, gas, proof_len = LEAN, LEAN_GAS, LEAN_PROOF

    def __init__(self, seed: bytes):
        self._k = lpq.SphincsSecretKey.from_seed(seed)
        self.pk = self._k.public_key
        self.key = self.pk  # 40 bytes: the key is the public key itself, no hash

    def prove(self, msg: bytes) -> bytes:
        return self._k.sign(msg)  # msg: the 40-byte signature hash, signed as it is


def verify_claim(f: Frame, sig_hash: bytes) -> bool:
    """A protocol verifier's answer for a proof frame."""
    key, msg, proof = f.data[:32], f.data[32:64], f.data[64:]
    msg = sig_hash if msg == bytes(32) else msg
    if f.target == SECP:
        if len(proof) != 65 or proof[0] > 1:
            return False
        pub = PublicKey.from_signature_and_message(proof[1:] + proof[:1], msg, hasher=None)
        return keccak(pub.format(False)[1:])[12:].rjust(32, b"\0") == key
    if f.target == LEAN:
        if len(proof) != LEAN_PROOF:
            return False
        try:
            lpq.sphincs_verify(key, msg, proof)  # returns None, raises on a bad signature or a wrong length
        except (lpq.LeanPqError, ValueError):  # ValueError: a key or msg that is not 40 bytes
            return False
        return True
    raise ValueError("not a protocol verifier")


def build(chain_id, nonce, sender, signers, body, base_fee, tip=10**9, **extra) -> FrameTx:
    """One proof frame per signer, then `body`; the fee budget is twice the base fee plus the tip; proofs go in last,
    since the signature hash commits to their lengths only."""
    proofs = tuple(Frame(PROOF, 0, s.verifier, s.gas, data=s.key + bytes(32 + s.proof_len)) for s in signers)
    tx = FrameTx(chain_id, nonce, sender, proofs + tuple(body), 1, tip, **extra)
    max_gas = tx.gas()[2]
    tx = replace(tx, max_fee=max_gas * (2 * base_fee + tip))
    h = tx.sig_hash()
    done = tuple(replace(f, data=f.data[:64] + s.prove(h)) for f, s in zip(proofs, signers))
    tx = replace(tx, frames=done + tuple(body))
    assert tx.sig_hash() == h
    return tx


# --- the test wallet ---------------------------------------------------------------------------------------------------

_OPS = dict(EQ=0x14, ISZERO=0x15, SHR=0x1C, ADDRESS=0x30, CALLER=0x33, CALLDATALOAD=0x35, CALLDATASIZE=0x36, DUP1=0x80,
            SLOAD=0x54, SSTORE=0x55, JUMPI=0x57, JUMPDEST=0x5B, PUSH0=0x5F, STOP=0, REVERT=0xFD, POP=0x50,
            SETSELFDELEGATE=0xA7, APPROVE=0xAA, TXPARAM=0xB0, FRAMEPARAM=0xB3, HASCLAIM=0xB4)

# Slot 0 holds keccak256(leanSPHINCS public key).
#   ENTRY_POINT calls:  approve what the frame's flags allow, if slot 0's key signed this transaction.
#   empty calldata:     accept ETH.
#   the account itself: 01 || key   set or rotate the key; the NEW key must also have signed this transaction
#                       02 || addr  SETSELFDELEGATE(addr)
#                       03 || key   first key only, without a proof (for an EIP-7702 account, outside a frame tx)
WALLET_ASM = """
CALLER #aa EQ @auth JUMPI
CALLDATASIZE ISZERO @ok JUMPI
CALLER ADDRESS EQ ISZERO @no JUMPI
PUSH0 CALLDATALOAD #f8 SHR
DUP1 #01 EQ @rotate JUMPI
DUP1 #02 EQ @delegate JUMPI
#03 EQ ISZERO @no JUMPI
PUSH0 SLOAD @no JUMPI
#01 CALLDATALOAD DUP1 ISZERO @no JUMPI
PUSH0 SSTORE STOP
:rotate
#08 TXPARAM #01 CALLDATALOAD #81a3 HASCLAIM ISZERO @no JUMPI
#01 CALLDATALOAD PUSH0 SSTORE STOP
:delegate
#01 CALLDATALOAD #60 SHR SETSELFDELEGATE
:auth
#08 TXPARAM PUSH0 SLOAD DUP1 ISZERO @no JUMPI
#81a3 HASCLAIM ISZERO @no JUMPI
#06 #0a TXPARAM FRAMEPARAM PUSH0 PUSH0 APPROVE
:ok
STOP
:no
PUSH0 PUSH0 REVERT
"""


def assemble(src: str) -> bytes:
    out, labels, fix = bytearray(), {}, []
    for t in src.split():
        if t[0] == ":":
            labels[t[1:]] = len(out)
            out.append(0x5B)
        elif t[0] == "@":
            fix.append((len(out) + 1, t[1:]))
            out += b"\x60\0"
        elif t[0] == "#":
            v = bytes.fromhex(t[1:])
            out += bytes([0x5F + len(v)]) + v
        else:
            out.append(_OPS[t])
    for at, name in fix:
        out[at] = labels[name]
    assert len(out) < 256
    return bytes(out)


WALLET = assemble(WALLET_ASM)


def initcode(runtime: bytes) -> bytes:
    return bytes([0x60, len(runtime), 0x80, 0x60, 9, 0x5F, 0x39, 0x5F, 0xF3]) + runtime
