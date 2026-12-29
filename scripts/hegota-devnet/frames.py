"""EIP-8141 frame transactions for hegota-devnet-1: codec, hashes, proofs, and a small test wallet.

Independent of fukuii on purpose: RLP from `rlp`, secp256k1 from `coincurve`, leanSPHINCS from leanVM (`py_lean_pq`,
the version EELS pins), so agreement with fukuii is evidence and not a round trip through one code base.
Written from the EIP texts hegota-devnet-1 names: EIP-8141 @ 19ca3abf, EIP-7851, EIP-8151 and EIP-8565 @ 70b153fe.
One number is not the text's: FRAME_TX_INTRINSIC_COST (see INTRINSIC). `selfcheck.py` checks this file against vectors.
"""

from dataclasses import dataclass, replace
from hashlib import shake_256

import py_lean_pq as lpq
import rlp
from coincurve import PrivateKey, PublicKey
from eth_hash.auto import keccak

DEFAULT, VERIFY, SENDER, PROOF = 0, 1, 2, 3
PAYMENT, EXECUTION, BOTH, BATCH, ELIDED = 1, 2, 3, 4, 0x40
SECP = bytes.fromhex("81a1").rjust(20, b"\0")
LEAN = bytes.fromhex("81a3").rjust(20, b"\0")
EXPIRY = bytes.fromhex("81413f0cF12e9b6a49B1D0439E081c577D57FfFf")
VERIFIER_GAS = {SECP: 3000, LEAN: 23500}
ACCESS = 100  # a protocol verifier is warm in a proof frame; the frame pays this at entry
SECP_GAS, LEAN_GAS = VERIFIER_GAS[SECP] + ACCESS, VERIFIER_GAS[LEAN] + ACCESS
SECP_PROOF, LEAN_PROOF = 65, 6772
SECP256K1N = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141

# The default code: the first data byte of a SENDER frame to the sender names the operation.
SET_DELEGATE, SET_KEY, VOUCH = b"\0", b"\1", b"\2"
DEFAULT_ACCOUNT = bytes.fromhex("8141").rjust(20, b"\0")
KEY_SLOT = 0x4CF110AF0614B7ABFDF5BFD60516D2AF6541BC1D8BEA938B4179B8D8C495C500
FACTORY = bytes.fromhex("4e59b44847b379578588920cA78FbF26c0B4956C")  # EIP-7997 CREATE2 factory, in the genesis

# EIP-8141 @ 19ca3abf has 9,000. hegota-devnet-1 runs 12,000: its specification page says so, and EELS 370d8cba has it.
INTRINSIC = 12000
PER_FRAME, VALUE_COST = 475, 6000
FLOOR, PROOF_FLOOR = 64, 48
TX_MAX_GAS, TX_MAX_TOTAL_GAS = 16_777_216, 4_294_967_295
STATE_BYTE = 1530
NEW_ACCOUNT_STATE = 120 * STATE_BYTE
AUTH_STATE = 23 * STATE_BYTE
SLOT_STATE = 64 * STATE_BYTE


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

    def preimage(self) -> bytes:
        """What is signed: each proof is replaced by its length, and the frame marked."""
        return b"\x06" + rlp.encode(self._payload([elide(f).items() for f in self.frames]))

    def sig_hash(self) -> bytes:
        """The 40-byte signature hash. The 32-byte one is its first 32 bytes."""
        return shake_256(self.preimage()).digest(40)

    def hash(self) -> bytes:
        """The transaction hash: the 32-byte signature hash, so the proofs are not in it."""
        return self.sig_hash()[:32]

    def payload_hash(self) -> bytes:
        """What nodes announce and request by: the exact bytes, proofs included."""
        return keccak(self.raw())

    def gas(self):
        """(intrinsic, floor, max_gas), EIP-8141 "Gas Accounting"."""
        def tokens(b):
            return b.count(0) + 4 * (len(b) - b.count(0))
        intrinsic, floor = INTRINSIC + PER_FRAME * len(self.frames), INTRINSIC
        for f in self.frames:
            end = claim_length(f.data) if f.mode == PROOF else len(f.data)
            proof = len(f.data) - end
            intrinsic += 4 * (tokens(f.data[:end]) + 4 * proof)
            if f.value and f.target is not None and f.target != self.sender:
                intrinsic += VALUE_COST
            cheap = proof if f.mode == PROOF and f.target in VERIFIER_GAS else 0
            floor += FLOOR * (len(rlp.encode(f.items())) - cheap) + PROOF_FLOOR * cheap
        state = sum(f.state for f in self.frames)
        return intrinsic, floor, max(intrinsic + sum(f.execution for f in self.frames), floor) + state


def gas_bounds(tx: FrameTx, execution: int, state: int):
    """The least and the most gas `tx` may be charged when its frames used this much. Between them lies the storage
    refund, which no receipt shows: at most a fifth of the gas used, and never below the floor."""
    intrinsic, floor, _ = tx.gas()
    used = intrinsic + execution
    return max((used + state) - (used + state) // 5 - state, floor) + state, max(used, floor) + state


# --- claims -----------------------------------------------------------------------------------------------------------


def claim_length(data: bytes) -> int:
    """The length of `k || m || key || msg` at the start of `data`."""
    if len(data) < 2:
        raise ValueError("no claim lengths")
    k, m = data[:2]
    if not (32 <= k <= 64 and 32 <= m <= 64):
        raise ValueError(f"claim lengths {k}, {m}")
    if len(data) < 2 + k + m:
        raise ValueError("claim cut short")
    if not any(data[2:2 + k]):
        raise ValueError("zero key")
    return 2 + k + m


def claim(key: bytes, msg: bytes) -> bytes:
    return bytes([len(key), len(msg)]) + key + msg


def resolve_claim(data: bytes, sig_hash: bytes) -> bytes:
    """The claim with a zero msg of 32 or 40 bytes replaced by the signature hash of that length."""
    end, start, m = claim_length(data), 2 + data[0], data[1]
    if m in (32, 40) and data[start:end] == bytes(m):
        return data[:start] + sig_hash[:m]
    return data[:end]


def elide(f: Frame) -> Frame:
    if f.mode != PROOF or f.flags & ELIDED:
        return f
    end = claim_length(f.data)
    return replace(f, flags=f.flags | ELIDED, data=f.data[:end] + (len(f.data) - end).to_bytes(4, "big"))


def static_violation(tx: FrameTx) -> str | None:
    """The first of EIP-8141's "Constraints" and expiry verifier frame rules that `tx` breaks. The decoder has checked
    the shape of the payload."""
    if tx.chain_id >= 2**256 or tx.nonce_keys or tx.nonce >= 2**64 - 1 or len(tx.sender) != 20:
        return "outer field"
    if tx.max_fee >= 2**128 or tx.tip >= 2**128:
        return "fee field"
    if not 1 <= len(tx.frames) <= 64:
        return "frame count"
    if any(len(h) != 32 or h[0] != 1 for h in tx.blobs):
        return "blob versioned hash"
    for i, f in enumerate(tx.frames):
        before = tx.frames[i - 1] if i else None
        if f.mode not in (DEFAULT, VERIFY, SENDER, PROOF):
            return f"frame {i}: mode"
        if f.target is not None and len(f.target) != 20:
            return f"frame {i}: target"
        if f.value >= 2**256 or (f.value and f.mode != SENDER):
            return f"frame {i}: value"
        if f.mode == PROOF:
            if before and before.mode != PROOF:
                return f"frame {i}: proof frame after another frame"
            if f.flags or f.state:
                return f"frame {i}: proof frame flags or state gas"
            try:
                claim_length(f.data)
            except ValueError as e:
                return f"frame {i}: {e}"
        elif f.flags & ~(BOTH | BATCH):
            return f"frame {i}: reserved flags"
        if f.flags & EXECUTION and f.target not in (None, tx.sender):
            return f"frame {i}: execution approval for another account"
        if f.flags & BATCH and (f.mode == VERIFY or i + 1 == len(tx.frames) or tx.frames[i + 1].mode == VERIFY):
            return f"frame {i}: atomic batch"
        if (f.flags & BATCH or (before and before.flags & BATCH)) and f.flags & BOTH:
            return f"frame {i}: approval inside a batch"
        if f.mode == VERIFY and f.target == EXPIRY and (f.flags or f.state or len(f.data) != 8):
            return f"frame {i}: expiry verifier frame"
    if sum(f.mode == VERIFY and f.target == EXPIRY for f in tx.frames) > 1:
        return "two expiry verifier frames"
    intrinsic, floor, max_gas = tx.gas()
    if max(intrinsic + sum(f.execution for f in tx.frames), floor) > TX_MAX_GAS or max_gas > TX_MAX_TOTAL_GAS:
        return "gas limit"
    return None


def decode(raw: bytes) -> FrameTx:
    if raw[:1] != b"\x06":
        raise ValueError("not a frame transaction")
    c, keys, n, sender, frames, fees, blobs = rlp.decode(raw[1:])
    fs = tuple(Frame(num(m), num(fl), t or None, num(l[0]), num(l[1]), num(v), d) for m, fl, t, l, v, d in frames)
    return FrameTx(num(c), num(n), sender, fs, num(fees[0]), num(fees[1]), tuple(blobs), tuple(keys))


# --- keys ------------------------------------------------------------------------------------------------------------


class Secp:
    verifier, gas, proof_len, msg_len = SECP, SECP_GAS, SECP_PROOF, 32

    def __init__(self, secret: bytes):
        self.secret, self._k = secret, PrivateKey(secret)
        self.address = keccak(self._k.public_key.format(False)[1:])[12:]
        self.key = self.address.rjust(32, b"\0")

    def prove(self, msg: bytes) -> bytes:
        s = self._k.sign_recoverable(msg, hasher=None)  # r || s || v, low-s
        return s[64:] + s[:64]


class Lean:
    verifier, gas, proof_len, msg_len = LEAN, LEAN_GAS, LEAN_PROOF, 40

    def __init__(self, seed: bytes):
        self._k = lpq.SphincsSecretKey.from_seed(seed)
        self.key = self._k.public_key  # 40 bytes, PK.seed || PK.root

    def prove(self, msg: bytes) -> bytes:
        return self._k.sign(msg)


def lean_ok(key: bytes, msg: bytes, proof: bytes) -> bool:
    try:
        lpq.sphincs_verify(key, msg, proof)  # returns None, raises on a bad signature or a wrong length
    except (lpq.LeanPqError, ValueError):
        return False
    return True


def verifier_accepts(verifier: bytes, data: bytes) -> bool:
    """A protocol verifier's answer for its input: the resolved claim, then the proof."""
    if verifier == SECP:
        if len(data) != 131 or data[:2] != b"\x20\x20":
            return False
        key, msg, v, r, s = data[2:34], data[34:66], data[66], data[67:99], data[99:]
        if v > 1 or not 0 < uint(r) < SECP256K1N or not 0 < uint(s) <= SECP256K1N // 2:
            return False
        try:
            pub = PublicKey.from_signature_and_message(r + s + bytes([v]), msg, hasher=None)
        except Exception:  # coincurve raises a bare Exception when nothing is recovered
            return False
        return keccak(pub.format(False)[1:])[12:].rjust(32, b"\0") == key
    if verifier == LEAN:
        return len(data) == 6854 and data[:2] == b"\x28\x28" and lean_ok(data[2:42], data[42:82], data[82:])
    raise ValueError("not a protocol verifier")


def uint(b: bytes) -> int:
    return int.from_bytes(b, "big")


def verify_claim(f: Frame, sig_hash: bytes) -> bool:
    """Whether a proof frame to a protocol verifier holds, its gas included."""
    if f.execution < ACCESS + VERIFIER_GAS[f.target]:
        return False
    return verifier_accepts(f.target, resolve_claim(f.data, sig_hash) + f.data[claim_length(f.data):])


def build(chain_id, nonce, sender, signers, body, base_fee, tip=10**9, **extra) -> FrameTx:
    """One proof frame per signer, then `body`. A signer signs this transaction's signature hash, of the length its
    verifier takes; `(signer, msg)` makes it sign `msg` instead. The fee budget is twice the base fee plus the tip.
    Proofs go in last, since the signature hash commits to their lengths only."""
    signers = [s if isinstance(s, tuple) else (s, None) for s in signers]
    proofs = tuple(Frame(PROOF, 0, s.verifier, s.gas, data=claim(s.key, m or bytes(s.msg_len)) + bytes(s.proof_len))
                   for s, m in signers)
    tx = FrameTx(chain_id, nonce, sender, proofs + tuple(body), 1, tip, **extra)
    tx = replace(tx, max_fee=tx.gas()[2] * (2 * base_fee + tip))  # the gas does not depend on the fee fields
    h = tx.sig_hash()
    done = tuple(replace(f, data=f.data[:-s.proof_len] + s.prove(m or h[:s.msg_len]))
                 for f, (s, m) in zip(proofs, signers))
    tx = replace(tx, frames=done + tuple(body))
    assert tx.sig_hash() == h
    return tx


# --- keyed accounts ---------------------------------------------------------------------------------------------------


def key_words(verifier: bytes, key: bytes) -> list:
    """A keyed account's key as it lies in storage from KEY_SLOT on."""
    b = verifier + bytes([len(key)]) + key
    b += bytes(-len(b) % 32)
    return [b[i:i + 32] for i in range(0, len(b), 32)]


def keyed_initcode(verifier: bytes, key: bytes) -> bytes:
    """Init code of an account born with `key` and no ECDSA key: it stores the key and delegates to the default code."""
    out = b""
    for i, w in enumerate(key_words(verifier, key)):
        out += b"\x7f" + w + b"\x7f" + (KEY_SLOT + i).to_bytes(32, "big") + b"\x55"
    return out + b"\x73" + DEFAULT_ACCOUNT + b"\xa7"


def create2(salt: bytes, init: bytes) -> bytes:
    return keccak(b"\xff" + FACTORY + salt + keccak(init))[12:]


# --- the test wallet --------------------------------------------------------------------------------------------------

_OPS = dict(EQ=0x14, ISZERO=0x15, SHL=0x1B, SHR=0x1C, ADDRESS=0x30, CALLER=0x33, CALLDATALOAD=0x35, CALLDATASIZE=0x36,
            DUP1=0x80, MSTORE=0x52, SLOAD=0x54, SSTORE=0x55, JUMP=0x56, JUMPI=0x57, JUMPDEST=0x5B, PUSH0=0x5F, STOP=0,
            REVERT=0xFD, SETSELFDELEGATE=0xA7, APPROVE=0xAA, TXPARAM=0xB0, FRAMEPARAM=0xB3, HASCLAIM=0xB4)

# Slots 0 and 1 hold the 40-byte leanSPHINCS public key, slot 1 its last 8 bytes, left-aligned.
#   ENTRY_POINT calls:  approve what the frame's flags allow, if that key signed this transaction.
#   empty calldata:     accept ETH.
#   the account itself: 01 || key   set or rotate the key; the NEW key must also have signed this transaction
#                       02 || addr  SETSELFDELEGATE(addr)
#                       03 || key   first key only, without a proof (for an EIP-7702 account, outside a frame tx)
# HASCLAIM(0x81a3, 0, 82) reads the claim `28 28 || key || 40 zero bytes` from memory; the zero msg stands for the
# signature hash. The three stores go front to back,
# each starting where the bytes of the one before that matter end.
WALLET_ASM = """
CALLER #aa EQ @auth JUMPI
CALLDATASIZE ISZERO @ok JUMPI
CALLER ADDRESS EQ ISZERO @no JUMPI
PUSH0 CALLDATALOAD #f8 SHR
DUP1 #01 EQ @rotate JUMPI
DUP1 #02 EQ @delegate JUMPI
#03 EQ ISZERO @no JUMPI
PUSH0 SLOAD @no JUMPI
#01 CALLDATALOAD ISZERO @no JUMPI
@store JUMP
:rotate
#2828 #f0 SHL PUSH0 MSTORE
#01 CALLDATALOAD #02 MSTORE
#21 CALLDATALOAD #22 MSTORE
#52 PUSH0 #81a3 HASCLAIM ISZERO @no JUMPI
:store
#01 CALLDATALOAD PUSH0 SSTORE
#21 CALLDATALOAD #01 SSTORE STOP
:delegate
#01 CALLDATALOAD #60 SHR SETSELFDELEGATE
:auth
PUSH0 SLOAD ISZERO @no JUMPI
#2828 #f0 SHL PUSH0 MSTORE
PUSH0 SLOAD #02 MSTORE
#01 SLOAD #22 MSTORE
#52 PUSH0 #81a3 HASCLAIM ISZERO @no JUMPI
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
