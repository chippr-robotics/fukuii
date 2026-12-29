"""Safe multisig on hegota-devnet-1 when its owners move to leanSPHINCS (EIP-8141 frames, EIP-7851, EIP-8151).

Safe has no post-quantum signature type. This finds out which of its owner paths still work once an owner's account
is controlled by a leanSPHINCS key and its ECDSA key is revoked:
  - an ECDSA signature (v 27/28) by the revoked key: Safe recovers it with ecRecover, which EIP-8151 empties;
  - approveHash from a frame transaction proven by the leanSPHINCS key, then a v=1 signature naming the owner;
  - the owner sending execTransaction itself in a frame transaction (v=1, msg.sender is the owner);
  - an ECDSA signature the owner vouches for (EIP-8565) in the same frame transaction: ecRecover accepts it there;
  - EIP-1271 (v=0): the test wallet does not implement it, so this is shown, not expected to work.
A stock Safe cannot itself send a frame transaction: it has no APPROVE. That is out of scope.

The contracts are Safe v1.4.1, unmodified, from the npm package pinned below (sha256 checked, read without running
anything in it). Safe's own factory, which the canonical addresses come from, is not on this chain, so they go to
ordinary CREATE addresses; their runtime code is the canonical deployments' code. Addresses are kept in safe-1.4.1.json
in the results directory and reused while their code matches.
"""

import io
import json
import sys
import tarfile
import urllib.request
from hashlib import sha256
from pathlib import Path

import frames as F
from eth_abi import decode, encode
from eth_hash.auto import keccak

PACKAGE = "https://registry.npmjs.org/@safe-global/safe-contracts/-/safe-contracts-1.4.1-build.0.tgz"
PACKAGE_SHA256 = "ad3a55db975210e411a324d0138d7c8cd31ada995cedb5eee646e9e720493016"
ARTIFACTS = {"Safe": "Safe.sol/Safe", "SafeProxyFactory": "proxies/SafeProxyFactory.sol/SafeProxyFactory",
             "CompatibilityFallbackHandler": "handler/CompatibilityFallbackHandler.sol/CompatibilityFallbackHandler",
             "MultiSendCallOnly": "libraries/MultiSendCallOnly.sol/MultiSendCallOnly"}
# keccak256 of the runtime code at Safe's canonical v1.4.1 addresses, read from Ethereum mainnet and Sepolia on 2026-12-29.
CANONICAL = {"Safe": "0x1fe2df852ba3299d6534ef416eefa406e56ced995bca886ab7a553e6d0c5e1c4",
             "SafeProxyFactory": "0x50c3cdc4074750a7a974204a716c999edd37482f907608d960b2b025ee0b3317",
             "CompatibilityFallbackHandler": "0x7c6007a5d711cea8dfd5d91f5940ec29c7f200fe511eb1fc1397b367af3c42f9",
             "MultiSendCallOnly": "0xecd5bd14a08c5d2122379900b2f272bdf107a7e92423c10dd5fe3254386c9939"}
W = 10**12


def sel(sig):
    return keccak(sig.encode())[:4]


def call(sig, types, values):
    return sel(sig) + encode(types, values)


def hx(b):
    return "0x" + b.hex()


def artifacts():
    raw = urllib.request.urlopen(urllib.request.Request(PACKAGE, headers={"user-agent": "curl/8"}), timeout=60).read()
    if sha256(raw).hexdigest() != PACKAGE_SHA256:
        sys.exit(f"{PACKAGE} does not have the pinned sha256")
    out = {}
    with tarfile.open(fileobj=io.BytesIO(raw), mode="r:gz") as t:
        for name, path in ARTIFACTS.items():
            j = json.load(t.extractfile(f"package/build/artifacts/contracts/{path}.json"))
            out[name] = (bytes.fromhex(j["bytecode"][2:]), bytes.fromhex(j["deployedBytecode"][2:]))
    return out


def contracts(r, art):
    """The four contracts at addresses whose code equals the artifacts', deployed if needed."""
    book = Path(r.args.out) / "safe-1.4.1.json"
    known = json.loads(book.read_text()) if book.exists() else {}
    out = {}
    for name, (init, runtime) in art.items():
        a = known.get(name)
        if a and r.code(bytes.fromhex(a[2:])) == hx(runtime):
            r.row(f"{name} already deployed", True, a)
        else:
            rc = r.included(f"deploy {name} ({len(runtime):,} bytes of code)", r.send(r.classic(r.funder, data=init)))
            if not rc or rc["status"] != "0x1":
                sys.exit(f"deploying {name} failed")
            a = rc["contractAddress"]
            r.row(f"{name}: runtime code equals the canonical deployment's", r.code(bytes.fromhex(a[2:])) == hx(runtime), a)
        out[name] = bytes.fromhex(a[2:])
        r.row(f"{name}: its code hash is that of Safe's canonical v1.4.1 deployment", hx(keccak(bytes.fromhex(r.code(out[name])[2:]))) == CANONICAL[name], a)
    Path(r.args.out).mkdir(parents=True, exist_ok=True)
    book.write_text(json.dumps({k: hx(v) for k, v in out.items()}, indent=1))
    return out


class SafeTx:
    def __init__(self, r, safe, to, value=0, data=b"", operation=0, safe_gas=0, base_gas=0, gas_price=0):
        self.r, self.safe = r, safe
        self.fields = [to, value, data, operation, safe_gas, base_gas, gas_price, bytes(20), bytes(20)]
        nonce = int(r.node("eth_call", {"to": hx(safe), "data": hx(sel("nonce()"))}, "latest"), 16)
        q = {"to": hx(safe), "data": hx(call("getTransactionHash(address,uint256,bytes,uint8,uint256,uint256,uint256,address,address,uint256)",
                                              ["address", "uint256", "bytes", "uint8", "uint256", "uint256", "uint256", "address", "address", "uint256"],
                                              [*self.fields, nonce]))}
        self.hash = bytes.fromhex(r.node("eth_call", q, "latest")[2:])

    def exec_data(self, sigs, tail=b""):
        """`sigs`: {owner address: 65-byte signature}; Safe wants them sorted by owner. `tail`: the dynamic part."""
        packed = b"".join(sigs[o] for o in sorted(sigs)) + tail
        return call("execTransaction(address,uint256,bytes,uint8,uint256,uint256,uint256,address,address,bytes)",
                    ["address", "uint256", "bytes", "uint8", "uint256", "uint256", "uint256", "address", "address", "bytes"],
                    [*self.fields, packed])


def ecdsa(key, h):
    p = key.prove(h)  # v || r || s, v in {0, 1}
    return p[1:] + bytes([27 + p[0]])


def approved(owner):
    """v=1: approved on chain with approveHash, or msg.sender is the owner."""
    return owner.rjust(32, b"\0") + bytes(32) + b"\1"


def eth_call_both(r, frm, to, data):
    """The revert reason (or 'ok') on the node and the reference."""
    out = []
    for c in (r.node, r.ref):
        try:
            c("eth_call", {"from": hx(frm), "to": hx(to), "data": hx(data)}, "latest")
            out.append("ok")
        except Exception as e:  # Refused: the message carries the revert reason
            m = str(e)
            out.append(next((g for g in ("GS026", "GS025", "GS024", "GS020", "GS013") if g in m), m[:80]))
    return out


def safe(r):
    import check as C
    r.need(3, frames=True)
    art = artifacts()
    r.row("Safe v1.4.1 artifacts: pinned package, sha256 checked", True, PACKAGE_SHA256[:16])
    k = contracts(r, art)

    e1, e2, e3 = (r.child(f"safe-owner-{i}") for i in (1, 2, 3))
    l1, l2 = r.lean("safe-owner-1"), r.lean("safe-owner-2")
    sink = r.child("safe-sink").address
    r.fund({e1.address: 5 * 10**16, e2.address: 5 * 10**16, e3.address: 10**16})

    owners = [e1.address, e2.address, e3.address]
    setup = call("setup(address[],uint256,address,bytes,address,address,uint256,address)",
                 ["address[]", "uint256", "address", "bytes", "address", "address", "uint256", "address"],
                 [owners, 2, bytes(20), b"", k["CompatibilityFallbackHandler"], bytes(20), 0, bytes(20)])
    create = call("createProxyWithNonce(address,bytes,uint256)", ["address", "bytes", "uint256"],
                  [k["Safe"], setup, int.from_bytes(keccak(r.id.encode()), "big")])
    rc = r.included("create a 2-of-3 Safe through the proxy factory", r.send(r.classic(r.funder, k["SafeProxyFactory"], data=create)))
    if not rc or rc["status"] != "0x1":
        sys.exit("creating the Safe failed")
    topic = hx(keccak(b"ProxyCreation(address,address)"))
    s = bytes.fromhex(next(lg["topics"][1] for lg in rc["logs"] if lg["topics"][0] == topic)[-40:])
    got = decode(["address[]"], bytes.fromhex(r.node("eth_call", {"to": hx(s), "data": hx(sel("getOwners()"))}, "latest")[2:]))[0]
    r.row("the Safe has the three owners", sorted(bytes.fromhex(a[2:]) for a in got) == sorted(owners), hx(s))
    r.included("the Safe receives ETH", r.send(r.classic(r.funder, s, 10**16)), check=lambda _: [(r.balance(s) == 10**16, "balance")])

    def execute(name, tx, sigs, by=None, statuses=None, expect=None):
        before = r.balance(sink)
        data = tx.exec_data(sigs)
        if by is None:
            h = r.send(r.classic(r.funder, s, data=data))
        else:  # a frame transaction from a leanSPHINCS owner
            h = r.send(r.frame(by[0], [by[1]], [C.self_verify(), F.Frame(F.SENDER, 0, s, 300000, 400000, 0, data)]).raw())
        topic = hx(keccak(b"ExecutionSuccess(bytes32,uint256)"))
        return r.included(name, h, statuses, check=lambda x: [
            (any(lg["topics"][0] == topic for lg in x["logs"]), "no ExecutionSuccess"),
            (r.balance(sink) - before == (expect if expect is not None else tx.fields[1]), f"the sink got {r.balance(sink) - before}")])

    # 1. Baseline: ECDSA owners and classic transactions.
    tx = SafeTx(r, s, sink, W)
    execute("ECDSA owners 1+2 send ETH (safeTxGas 0)", tx, {e1.address: ecdsa(e1, tx.hash), e2.address: ecdsa(e2, tx.hash)})
    tx = SafeTx(r, s, sink, W, safe_gas=100000, base_gas=50000, gas_price=10**9)
    paid = r.balance(s)
    execute("ECDSA owners 2+3, safeTxGas and a refund to tx.origin", tx, {e2.address: ecdsa(e2, tx.hash), e3.address: ecdsa(e3, tx.hash)})
    r.row("the refund was paid from the Safe", paid - r.balance(s) > W, f"{(paid - r.balance(s) - W) / 1e9:,.0f} gwei refunded")
    batch = b"".join(b"\0" + sink + W.to_bytes(32, "big") + bytes(32) for _ in range(2))
    tx = SafeTx(r, s, k["MultiSendCallOnly"], 0, call("multiSend(bytes)", ["bytes"], [batch]), operation=1)
    execute("ECDSA owners 1+3, MultiSendCallOnly batch of two transfers", tx, {e1.address: ecdsa(e1, tx.hash), e3.address: ecdsa(e3, tx.hash)}, expect=2 * W)

    # 2. Owners 1 and 2 move to leanSPHINCS: delegate to the test wallet, set the key, ECDSA off (EIP-7851).
    wallet = C.deploy(r, "deploy the leanSPHINCS test wallet")
    for e, l, n in ((e1, l1, 1), (e2, l2, 2)):
        body = C.upgrade(wallet, b"\1" + l.key)
        r.included(f"owner {n} moves to leanSPHINCS, ECDSA revoked", r.send(r.frame(e.address, [e, l], body).raw()), [1] * 5,
                   check=lambda _, e=e: C.indicator(r, e.address, "01", wallet))

    # 3. What still works.
    tx = SafeTx(r, s, sink, W)
    got = eth_call_both(r, r.funder.address, s, tx.exec_data({e1.address: ecdsa(e1, tx.hash), e3.address: ecdsa(e3, tx.hash)}))
    r.row("REVOKED owner's ECDSA signature is refused by the Safe (GS026 on both)", got == ["GS026", "GS026"], f"node {got[0]} reference {got[1]}")

    ah = call("approveHash(bytes32)", ["bytes32"], [tx.hash])
    r.included("owner 1 approves the Safe tx hash in a leanSPHINCS frame tx",
               r.send(r.frame(e1.address, [l1], [C.self_verify(), F.Frame(F.SENDER, 0, s, 100000, 100000, 0, ah)]).raw()), [1, 1, 1],
               check=lambda _: [(int(r.node("eth_call", {"to": hx(s), "data": hx(call("approvedHashes(address,bytes32)", ["address", "bytes32"], [e1.address, tx.hash]))}, "latest"), 16) == 1, "approvedHashes is not 1")])
    execute("approved hash (owner 1, leanSPHINCS) + ECDSA (owner 3) executes", tx, {e1.address: approved(e1.address), e3.address: ecdsa(e3, tx.hash)})

    tx = SafeTx(r, s, sink, W)
    r.included("owner 1 approves the next Safe tx in a leanSPHINCS frame tx",
               r.send(r.frame(e1.address, [l1], [C.self_verify(), F.Frame(F.SENDER, 0, s, 100000, 100000, 0, call("approveHash(bytes32)", ["bytes32"], [tx.hash]))]).raw()), [1, 1, 1])
    execute("NO ECDSA: owner 2 executes in its leanSPHINCS frame tx, with owner 1's approval", tx,
            {e1.address: approved(e1.address), e2.address: approved(e2.address)}, by=(e2.address, l2), statuses=[1, 1, 1])

    # Owner 3 becomes a keyed account of the default code, and vouches for its own ECDSA signature.
    l3 = r.lean("safe-owner-3")
    r.fund({e3.address: 5 * 10**16})
    r.included("owner 3 becomes a keyed account, ECDSA revoked", r.send(r.frame(e3.address, [e3, l3], [C.self_verify(), C.set_key(l3.key)]).raw()), [1] * 4,
               check=lambda _: C.indicator(r, e3.address, "01", F.DEFAULT_ACCOUNT))
    tx = SafeTx(r, s, sink, W)
    ah = call("approveHash(bytes32)", ["bytes32"], [tx.hash])
    r.included("owner 1 approves a third Safe tx", r.send(r.frame(e1.address, [l1], [C.self_verify(), F.Frame(F.SENDER, 0, s, 100000, 100000, 0, ah)]).raw()), [1, 1, 1])
    sig = ecdsa(e3, tx.hash)
    data = tx.exec_data({e1.address: approved(e1.address), e3.address: sig})
    got = eth_call_both(r, r.funder.address, s, data)
    r.row("owner 3's ECDSA signature is refused while nobody vouches (GS026 on both)", got == ["GS026", "GS026"], f"node {got[0]} reference {got[1]}")
    words = tx.hash + sig[64:].rjust(32, b"\0") + sig[:64]
    vouch = F.Frame(F.SENDER, 0, None, 30000, data=F.VOUCH + keccak(words) + (1).to_bytes(32, "big"))
    before = r.balance(sink)
    r.included("VOUCH: the same signature executes once owner 3 vouches for it in the same transaction",
               r.send(r.frame(e3.address, [l3], [C.self_verify(), vouch, F.Frame(F.SENDER, 0, s, 300000, 400000, 0, data)]).raw()), [1] * 4,
               check=lambda _: [(r.balance(sink) - before == W, f"the sink got {r.balance(sink) - before}")])

    tx = SafeTx(r, s, sink, W)
    contract_sig = e1.address.rjust(32, b"\0") + (130).to_bytes(32, "big") + b"\0"  # data after both 65-byte parts
    got = eth_call_both(r, r.funder.address, s, tx.exec_data({e1.address: contract_sig, e3.address: ecdsa(e3, tx.hash)}, bytes(32)))
    r.row("EIP-1271 signature for owner 1: the test wallet has no isValidSignature", "INFO", f"node {got[0]} reference {got[1]}")


def add_commands(sub):
    sub.add_parser("safe")


COMMANDS = {"safe": safe}
