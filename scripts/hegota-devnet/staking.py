"""Staking and unstaking on hegota-devnet-1: deposits (EIP-6110), EIP-7002 withdrawals, EIP-7251 consolidations.

The validators' withdrawal credentials are 0x02 (compounding) to the funder, so the funder controls them by request.
Their BLS keys derive from the wallet's seed and a fixed index, not from the run id: they outlive a run.
"""

import json
import sys
import time
import urllib.request
from hashlib import sha256

from eth_abi import encode
from py_ecc.bls import G2ProofOfPossession as bls

DEPOSIT = bytes.fromhex("00000000219ab540356cBB839Cbe05303d7705Fa")
WITHDRAWAL = bytes.fromhex("00000961Ef480Eb55e80D19ad83579A64c007002")
CONSOLIDATION = bytes.fromhex("0000BBdDc7CE488642fb579F8B00f3a590007251")
SECONDS_PER_EPOCH = 384
NO_REQUESTS = "0x" + sha256(b"").hexdigest()


def h2(a, b):
    return sha256(a + b).digest()


def secret(seed, i):
    return bls.KeyGen(sha256(seed + b"validator" + i.to_bytes(4, "big")).digest())


def deposit_data(sk, credentials, gwei, fork_version):
    pk = bls.SkToPk(sk)
    pk_root, amount = sha256(pk + bytes(16)).digest(), gwei.to_bytes(8, "little") + bytes(24)
    message = h2(h2(pk_root, credentials), h2(amount, bytes(32)))
    domain = b"\x03\0\0\0" + h2(fork_version + bytes(28), bytes(32))[:28]
    root = h2(message, domain)
    sig = bls.Sign(sk, root)
    assert bls.Verify(pk, root, sig)
    sig_root = h2(sha256(sig[:64]).digest(), sha256(sig[64:] + bytes(32)).digest())
    return pk, sig, h2(h2(pk_root, credentials), h2(amount, sig_root))


def beacon(r, path):
    return json.load(urllib.request.urlopen(r.args.beacon + path, timeout=60))["data"]


def validators(r, count=64):
    """{index in this wallet: the beacon record} of the deposited ones."""
    pks = {"0x" + bls.SkToPk(secret(r.seed, i)).hex(): i for i in range(count)}
    got = beacon(r, "/eth/v1/beacon/states/head/validators?id=" + ",".join(pks))
    return {pks[v["validator"]["pubkey"]]: v for v in got}


def has_request(r, receipt):
    """The block's requests hash is not the empty one, and both clients have the same."""
    ours, theirs = (c("eth_getBlockByNumber", receipt["blockNumber"], False)["requestsHash"] for c in (r.node, r.ref))
    return [(ours != NO_REQUESTS, "the block carries no requests"), (ours == theirs, f"requestsHash {ours} reference {theirs}")]


def stake(r):
    total = r.args.count * (32 + r.args.extra)
    r.need(total + 0.1)
    version = bytes.fromhex(beacon(r, "/eth/v1/config/spec")["GENESIS_FORK_VERSION"][2:])
    credentials = b"\x02" + bytes(11) + r.funder.address
    pending = {d["pubkey"] for d in beacon(r, "/eth/v1/beacon/states/head/pending_deposits")}
    for i in range(r.args.first, r.args.first + r.args.count):
        sk = secret(r.seed, i)
        pk = bls.SkToPk(sk)
        if i in validators(r) or "0x" + pk.hex() in pending:
            sys.exit(f"validator {i} is already deposited; use --first")
        wei = int((32 + r.args.extra) * 10**9) * 10**9
        pk, sig, root = deposit_data(sk, credentials, wei // 10**9, version)
        data = bytes.fromhex("22895118") + encode(["bytes", "bytes", "bytes", "bytes32"], [pk, credentials, sig, root])
        r.included(f"deposit of validator {i}, {wei / 1e18:g} ETH", r.send(r.classic(r.funder, DEPOSIT, wei, data)),
                   check=lambda x: has_request(r, x))
    print("activation: after the deposit's block is finalized and the queue drains, then about 5 epochs")


def fee(r, predeploy):
    return int(r.node("eth_call", {"to": "0x" + predeploy.hex()}, "latest"), 16)


def unstake(r):
    r.need(0.01)
    vs = validators(r)
    now = int(beacon(r, "/eth/v1/beacon/headers/head")["header"]["message"]["slot"]) // 32
    period = int(beacon(r, "/eth/v1/config/spec")["SHARD_COMMITTEE_PERIOD"])

    def pick(i):
        if i not in vs:
            sys.exit(f"validator {i} is not on the beacon chain")
        ready = int(vs[i]["validator"]["activation_epoch"]) + period
        if now < ready and not r.args.early:
            hours = (ready - now) * SECONDS_PER_EPOCH / 3600
            sys.exit(f"validator {i} may leave from epoch {ready}, {hours:.1f} h from now; the consensus layer ignores a request before that (--early sends it anyway)")
        return bytes.fromhex(vs[i]["validator"]["pubkey"][2:])

    def request(name, to, data):
        r.included(name, r.send(r.classic(r.funder, to, 2 * fee(r, to), data)), check=lambda x: has_request(r, x))

    if r.args.partial is not None:
        gwei = int(r.args.eth * 10**9)
        request(f"EIP-7002 partial withdrawal of {r.args.eth:g} ETH from validator {r.args.partial}", WITHDRAWAL, pick(r.args.partial) + gwei.to_bytes(8, "big"))
    if r.args.consolidate:
        a, b = r.args.consolidate
        request(f"EIP-7251 consolidation of validator {a} into {b}", CONSOLIDATION, pick(a) + pick(b))
    if r.args.exit is not None:
        request(f"EIP-7002 full exit of validator {r.args.exit}", WITHDRAWAL, pick(r.args.exit) + bytes(8))


def status(r):
    vs = validators(r)
    now = int(beacon(r, "/eth/v1/beacon/headers/head")["header"]["message"]["slot"]) // 32
    print(f"epoch {now}; funder balance {r.balance(r.funder.address) / 1e18:.6f} ETH")
    for i, v in sorted(vs.items()):
        x = v["validator"]
        print(f"  {i}: index {v['index']} {v['status']} balance {int(v['balance']) / 1e9:g} activation {x['activation_epoch']} exit {x['exit_epoch']} withdrawable {x['withdrawable_epoch']}")
    for q in ("pending_deposits", "pending_partial_withdrawals", "pending_consolidations"):
        print(f"  {q}: {len(beacon(r, '/eth/v1/beacon/states/head/' + q))} in the whole chain")
    r.row("this wallet's validators", "INFO", "; ".join(f"{i}: {v['index']} {v['status']}" for i, v in sorted(vs.items())) or "none yet")


def add_commands(sub):
    s = sub.add_parser("stake")
    s.add_argument("--count", type=int, default=1)
    s.add_argument("--first", type=int, default=0, help="the first validator's number in this wallet")
    s.add_argument("--extra", type=float, default=0, help="ETH above 32 on each")
    u = sub.add_parser("unstake")
    u.add_argument("--partial", type=int, metavar="N")
    u.add_argument("--eth", type=float, default=1)
    u.add_argument("--exit", type=int, metavar="N")
    u.add_argument("--consolidate", type=int, nargs=2, metavar=("FROM", "INTO"))
    u.add_argument("--early", action="store_true", help="send before the consensus layer will act on it")
    sub.add_parser("staking-status")


COMMANDS = {"stake": stake, "unstake": unstake, "staking-status": status}
