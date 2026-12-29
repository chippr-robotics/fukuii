"""EIP-8483 post-quantum key registration on hegota-devnet-1: the two registration contracts and their leanXMSS verifier.

  1. Reads only: the code of all three contracts is the EIP's, on the node and the reference; the verifier accepts a
     leanXMSS proof made by py_lean_pq and refuses changed ones; the fee is 0.0005 ETH; calls the contracts must refuse
     revert.
  2. Three transactions: a validator registration, a validator consolidation and a builder registration. Each must log
     its record, put a request in the block, and leave the queue empty after the block.

The contracts do not check that a BLS key belongs to a validator. Without --validator the BLS keys are throwaway ones, so
the consensus layer ignores the requests and no validator is touched. With --validator N the registration is for
validator N of this wallet (staking.py), and the consensus layer records its key.

Written from EIP-8483 @ 113fd339, the text hegota-devnet-1 names.
"""

from hashlib import sha256

import py_lean_pq as lpq
import staking
from eth_abi import encode
from eth_hash.auto import keccak

VERIFIER = bytes.fromhex("0435CdB9d078c10dD7bf49838f916C1A260c8483")
VALIDATOR = bytes.fromhex("8874C93c00294137fc7f76089058d1cdf40A8483")
BUILDER = bytes.fromhex("B02e5E352e1aBbD14eBB6968110CAc90270b8483")
# keccak256 of the runtime code printed in the EIP
CODE = {VERIFIER: ("leanXMSS verifier", "34334d08c800f1af261fec61ad580792487f1113de46147bb9c4587a167972ac"),
        VALIDATOR: ("validator registration", "24e33823ffd7e6de6b25fcfb75d6d47636953f1ddb3a1b4cb4986cdb3589b05b"),
        BUILDER: ("builder registration", "dbdd2675b1729e4277b58dffda3a9f25bb836da5e583ab6a34f470802f2e8b26")}
FEE = 5 * 10**14
POP_DOMAIN = keccak(b"leanXMSS registration proof of possession v1")
REQUEST_TYPE = {VALIDATOR: 5, BUILDER: 6}
HEAD_SLOT, TAIL_SLOT = 2, 3


def pop_message(chain_id: int, bls_key: bytes, xmss_key: bytes) -> bytes:
    return keccak(POP_DOMAIN + chain_id.to_bytes(32, "big") + bls_key + xmss_key) + bytes(8)


def verify_call(key: bytes, msg: bytes, sig: bytes) -> bytes:
    return keccak(b"verify(bytes,bytes,bytes)")[:4] + encode(["bytes"] * 3, [key, msg, sig])


def xmss_ok(key: bytes, msg: bytes, sig: bytes) -> bool:
    try:
        lpq.xmss_verify(key, msg, sig)
    except (lpq.LeanPqError, ValueError):
        return False
    return True


class Xmss:
    """A leanXMSS key good for a few leaves around `leaf`. A real key covers all 2^32; the public key differs."""

    def __init__(self, seed: bytes, leaf: int):
        self._k, self.leaf = lpq.XmssSecretKey.from_seed_pruned(seed, leaf, leaf + 1), leaf
        self.key = self._k.public_key

    def possession(self, chain_id: int, bls_key: bytes) -> bytes:
        return self._k.sign(pop_message(chain_id, bls_key, self.key), self.leaf)


def hx(b):
    return "0x" + b.hex()


def flip(b, at):
    return b[:at] + bytes([b[at] ^ 1]) + b[at + 1:]


def calls(r, to, data=b"", value=0):
    """What eth_call answers on the node and the reference: the bytes returned, or None for an error."""
    out = []
    for c in (r.node, r.ref):
        try:
            q = {"from": hx(r.funder.address), "to": hx(to), "data": hx(data), "value": hex(value)}
            out.append(bytes.fromhex(c("eth_call", q, "latest")[2:]))
        except r.Refused as e:
            if not any(x in str(e).lower() for x in ("revert", "execution")):
                raise  # not the contract's answer: the RPC's
            out.append(None)
    return out


def reads(r):
    """The checks that send nothing. Returns the three calls the transactions carry."""
    leaf = int.from_bytes(keccak(r.id.encode())[:4], "big") & ~1  # any leaf is allowed
    vk, bk = Xmss(r.secret("xmss-validator"), leaf), Xmss(r.secret("xmss-builder"), 0)
    bls = [staking.bls.SkToPk(staking.bls.KeyGen(r.secret(f"bls-{i}"))) for i in range(3)]
    if r.args.validator is not None:
        bls[0] = staking.bls.SkToPk(staking.secret(r.seed, r.args.validator))

    for a, (name, want) in CODE.items():
        got = [keccak(bytes.fromhex(c("eth_getCode", hx(a), "latest")[2:])).hex() for c in (r.node, r.ref)]
        r.row(f"{name} contract: the code is the EIP's", got == [want, want], f"{hx(a)} {got[0][:16]} {got[1][:16]}")

    proof = vk.possession(r.chain, bls[0])
    msg = pop_message(r.chain, bls[0], vk.key)
    one, zero = (n.to_bytes(32, "big") for n in (1, 0))
    r.row(f"verifier: a proof by py_lean_pq verifies (leaf {leaf})", calls(r, VERIFIER, verify_call(vk.key, msg, proof)) == [one, one])
    bad = {"key": (flip(vk.key, 5), msg, proof), "message": (vk.key, flip(msg, 0), proof), "leaf index": (vk.key, msg, flip(proof, 3)),
           "R": (vk.key, msg, flip(proof, 10)), "chain value": (vk.key, msg, flip(proof, 700)), "sibling": (vk.key, msg, flip(proof, 2000)),
           "length": (vk.key, msg, proof[:-1])}
    for part, args in bad.items():
        got = calls(r, VERIFIER, verify_call(*args))
        r.row(f"verifier: a changed {part} is refused, as py_lean_pq refuses it", got == [zero, zero] and not xmss_ok(*args), str([g and g.hex()[-2:] for g in got]) if got != [zero, zero] else "")

    pq_data = vk.key + r.secret("vrf") + bytes(8)
    threshold = (2048).to_bytes(2, "little")
    registration = bls[0] + pq_data + threshold + proof
    consolidation = bls[1] + bytes(32) + bls[2]
    builder = bls[2] + bk.key + bk.possession(r.chain, bls[2])
    for a, data in ((VALIDATOR, registration), (BUILDER, builder)):
        name = CODE[a][0]
        r.row(f"{name}: the fee is 0.0005 ETH", calls(r, a) == [FEE.to_bytes(32, "big")] * 2)
        r.row(f"{name}: a valid call succeeds (eth_call)", calls(r, a, data, FEE) == [b"", b""])
        refusals = {"one wei under the fee": (data, FEE - 1), "one byte short": (data[:-1], FEE), "a proof with a changed byte": (flip(data, len(data) - 1), FEE),
                    "a proof for another BLS key": (flip(data, 0), FEE), "a fee query that carries value": (b"", 1)}
        if a == VALIDATOR:
            refusals["a registration whose key starts with 32 zero bytes"] = (data[:48] + bytes(32) + data[80:], FEE)
            refusals["a consolidation without its 32 zero bytes"] = (flip(consolidation, 50), FEE)
        else:
            refusals["a consolidation"] = (consolidation, FEE)
        for what, (d, value) in refusals.items():
            r.row(f"{name}: refused: {what}", calls(r, a, d, value) == [None, None])

    return registration, consolidation, builder


def pq(r):
    r.need(0.1, frames=True)  # before Bogota nothing takes requests out of the queue
    registration, consolidation, builder = reads(r)

    def request(name, to, data, record):
        record = r.funder.address + record

        def checks(x):
            logs = [lg for lg in x["logs"] if lg["address"].lower() == hx(to) and not lg["topics"]]
            block = r.node("eth_getBlockByNumber", x["blockNumber"], False)
            alone = "0x" + sha256(sha256(bytes([REQUEST_TYPE[to]]) + record).digest()).hexdigest()
            note.append("the block's only request" if block["requestsHash"] == alone else "the block has other requests too")
            queue = [int(c("eth_getStorageAt", hx(to), hex(s), x["blockNumber"]), 16) for c in (r.node, r.ref) for s in (HEAD_SLOT, TAIL_SLOT)]
            return [([lg["data"] for lg in logs] == [hx(record)], f"the log is not the record: {[lg['data'][:60] for lg in logs]}"),
                    (queue == [0] * 4, f"queue head and tail after the block: {queue}"), *staking.has_request(r, x)]
        note = []
        r.included(name, r.send(r.classic(r.funder, to, FEE, data)), check=checks)
        r.row(f"  requestsHash of {name}", "INFO", note[0] if note else "not mined")

    who = "a throwaway BLS key" if r.args.validator is None else f"validator {r.args.validator}"
    request(f"validator registration for {who}", VALIDATOR, registration, registration[:130])
    request("validator consolidation between throwaway BLS keys", VALIDATOR, consolidation, consolidation + bytes(2))
    request("builder registration for a throwaway BLS key", BUILDER, builder, builder[:88])


def add_commands(sub):
    p = sub.add_parser("pq")
    p.add_argument("--validator", type=int, metavar="N", help="register validator N of this wallet instead of a throwaway BLS key")


COMMANDS = {"pq": pq}
