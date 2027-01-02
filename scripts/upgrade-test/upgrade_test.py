#!/usr/bin/env python3
"""Upgrade test (B-1340): a datadir made by the published release opens with the candidate build and goes on.

    python3 -I scripts/upgrade-test/upgrade_test.py run --old <release dir> --new <candidate dir> --work <dir>

A "release dir" is an unpacked distribution (bin/fukuii, lib/, conf/): the release archive for --old,
target/universal/stage (`sbt stage`) for --new. Every node listens on 127.0.0.1 only, on ports 30620-30623, with
discovery off and no bootstrap nodes; one JVM runs at a time. Python 3 standard library only.

`make-etc-chain --old <dir> --work <dir>` writes fixtures/etc again (a one-time step; the test reads what is committed).
See README.md beside this file.
"""

import argparse
import gzip
import json
import os
import pathlib
import re
import shutil
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
FIXTURES = HERE / "fixtures"
RPC_PORT = 30620
ENGINE_PORT = 30621
P2P_PORT = 30622
ADMIN_PORT = 30623
HEAP = ["-J-Xms256m", "-J-Xmx2g"]
PASSPHRASE = "upgrade-test-passphrase"
# A published example key: it holds nothing on any chain.
TEST_KEY = "0x" + "4c0883a69102937d6231471b5dbb6204fe5129617082792ae468d01a3f362318"


class Failed(Exception):
    pass


def check(condition, message):
    if not condition:
        raise Failed(message)


def note(message):
    print(f"[{time.strftime('%H:%M:%S')}] {message}", flush=True)


# ---------------------------------------------------------------------------------------------------- chain files


def rlp_item_end(data, at):
    first = data[at]
    check(first >= 0xC0, f"chain file: no list at byte {at}")
    if first <= 0xF7:
        return at + 1 + first - 0xC0
    size = first - 0xF7
    return at + 1 + size + int.from_bytes(data[at + 1 : at + 1 + size], "big")


def list_payload(data, at):
    first = data[at]
    return at + 1 if first <= 0xF7 else at + 1 + first - 0xF7


def block_number(block):
    at = list_payload(block, list_payload(block, 0))  # into the block, then into its header
    for _ in range(8):  # parent, ommers, coinbase, state, txs, receipts, bloom, difficulty
        first = block[at]
        if first < 0x80:
            at += 1
        elif first <= 0xB7:
            at += 1 + first - 0x80
        else:
            size = first - 0xB7
            at += 1 + size + int.from_bytes(block[at + 1 : at + 1 + size], "big")
    first = block[at]
    return first if first < 0x80 else int.from_bytes(block[at + 1 : at + 1 + first - 0x80], "big")


def read_chain(path):
    """The blocks of a chain file, by number, block 0 left out."""
    raw = pathlib.Path(path).read_bytes()
    data = gzip.decompress(raw) if str(path).endswith(".gz") else raw
    blocks, at = {}, 0
    while at < len(data):
        end = rlp_item_end(data, at)
        block = data[at:end]
        blocks[block_number(block)] = block
        at = end
    blocks.pop(0, None)
    return blocks


def write_chain(blocks, first, last, path):
    path.write_bytes(b"".join(blocks[n] for n in range(first, last + 1)))
    return path


def keccak256(data):
    """Keccak-256 as Ethereum has it (not hashlib's SHA3-256, which pads otherwise)."""
    rotations = [[0, 36, 3, 41, 18], [1, 44, 10, 45, 2], [62, 6, 43, 15, 61], [28, 55, 25, 21, 56], [27, 20, 39, 8, 14]]
    mask = (1 << 64) - 1

    def rol(value, by):
        return ((value << by) | (value >> (64 - by))) & mask if by else value

    padded = bytearray(data) + b"\x01" + bytes(135 - len(data) % 136)
    padded[-1] |= 0x80
    lanes = [[0] * 5 for _ in range(5)]
    for start in range(0, len(padded), 136):
        for i in range(17):
            lanes[i % 5][i // 5] ^= int.from_bytes(padded[start + 8 * i : start + 8 * i + 8], "little")
        register = 1
        for _ in range(24):
            parity = [lanes[x][0] ^ lanes[x][1] ^ lanes[x][2] ^ lanes[x][3] ^ lanes[x][4] for x in range(5)]
            for x in range(5):
                d = parity[(x - 1) % 5] ^ rol(parity[(x + 1) % 5], 1)
                lanes[x] = [lane ^ d for lane in lanes[x]]
            moved = [[0] * 5 for _ in range(5)]
            for x in range(5):
                for y in range(5):
                    moved[y][(2 * x + 3 * y) % 5] = rol(lanes[x][y], rotations[x][y])
            for x in range(5):
                for y in range(5):
                    lanes[x][y] = moved[x][y] ^ ((~moved[(x + 1) % 5][y] & mask) & moved[(x + 2) % 5][y])
            for bit in range(7):
                register = ((register << 1) ^ ((register >> 7) * 0x71)) % 256
                if register & 2:
                    lanes[0][0] ^= 1 << ((1 << bit) - 1)
    return b"".join(lanes[i % 5][i // 5].to_bytes(8, "little") for i in range(4))


def rlp_items(data):
    """The encoded items of the encoded list `data`."""
    at, items = list_payload(data, 0), []
    while at < len(data):
        first = data[at]
        if first < 0x80:
            end = at + 1
        elif first <= 0xB7:
            end = at + 1 + first - 0x80
        elif first <= 0xBF:
            end = at + 1 + first - 0xB7 + int.from_bytes(data[at + 1 : at + 1 + first - 0xB7], "big")
        else:
            end = rlp_item_end(data, at)
        items.append(data[at:end])
        at = end
    return items


def rlp_list(items):
    payload = b"".join(items)
    if len(payload) <= 55:
        return bytes([0xC0 + len(payload)]) + payload
    size = len(payload).to_bytes((len(payload).bit_length() + 7) // 8, "big")
    return bytes([0xF7 + len(size)]) + size + payload


def reseal(blocks, genesis_hash):
    """The mocked miner leaves `mixHash` and `nonce` empty, which no chain file may: gives every header zero bytes of
    their lengths, and links the headers again. States, transactions and receipts are as they were."""
    parent, sealed = genesis_hash, {}
    for number in sorted(blocks):
        parts = rlp_items(blocks[number])
        header = rlp_items(parts[0])
        header[0] = b"\xa0" + parent
        header[13] = b"\xa0" + bytes(32)
        header[14] = b"\x88" + bytes(8)
        parts[0] = rlp_list(header)
        parent = keccak256(parts[0])
        sealed[number] = rlp_list(parts)
    return sealed


# ---------------------------------------------------------------------------------------------------- builds and nodes


class Build:
    def __init__(self, name, directory):
        self.name = name
        self.directory = pathlib.Path(directory).resolve()
        self.launcher = self.directory / "bin" / "fukuii"
        check(self.launcher.is_file(), f"{name}: no {self.launcher}")

    def command(self, conf, *args, properties=()):
        # Temporary files stay beside the datadirs, and the JVM writes no performance file to /tmp.
        temporary = [f"-J-Djava.io.tmpdir={os.environ['TMPDIR']}", "-J-XX:+PerfDisableSharedMem"]
        return [str(self.launcher), *HEAP, *temporary, *properties, f"-Dconfig.file={conf}", *args]


class Datadir:
    """A data directory and the configuration that opens it."""

    def __init__(self, scenario, name, copy_of=None):
        self.scenario = scenario
        self.root = scenario.work / name
        self.root.mkdir(parents=True)
        self.data = self.root / "data"
        if copy_of is not None:
            shutil.copytree(copy_of.data, self.data)
        self.runs = 0

    def conf(self, extra="", operator=""):
        """`operator` goes before the test's settings, which win over it; `extra` after them."""
        scenario = self.scenario
        engine_api = "engine-api.enabled = false"
        if scenario.family.name == "eth":
            # A proof-of-stake chain does not start without the Engine API; no consensus client calls it here.
            secret = self.root / "jwt.hex"
            secret.write_text("42" * 32)
            engine_api = (
                f'engine-api {{{{ enabled = true, interface = "127.0.0.1", port = {ENGINE_PORT}, '
                f'jwt-secret-path = "{secret}" }}}}'
            ).replace("{{", "{").replace("}}", "}")
        text = scenario.family.base_conf() + operator + scenario.family.chain_conf() + f"""
fukuii {{
  datadir = "{self.data}"
  pruning.mode = "{scenario.mode}"
  sync.do-snap-sync = false
  admin.port = {ADMIN_PORT}
  network {{
    server-address {{ interface = "127.0.0.1", port = {P2P_PORT}, advertised-address = "127.0.0.1" }}
    automatic-port-forwarding = false
    discovery {{ discovery-enabled = false, discv4-enabled = false, discv5-enabled = false, interface = "127.0.0.1", port = {P2P_PORT} }}
    {engine_api}
    rpc {{
      http {{ interface = "127.0.0.1", port = {RPC_PORT} }}
      ipc.enabled = false
      apis = "eth,web3,net,debug,admin,personal,qa"
    }}
  }}
}}
{extra}
"""
        path = self.root / "node.conf"
        path.write_text(text)
        return path

    def log(self, what):
        self.runs += 1
        return self.root / f"{self.runs:02d}-{what}.log"

    def cli(self, build, *args, extra="", expect=0):
        log = self.log(f"{build.name}-{args[0]}")
        with open(log, "wb") as out:
            code = subprocess.run(
                build.command(self.conf(extra), *args, properties=self.scenario.family.properties),
                stdout=out,
                stderr=subprocess.STDOUT,
                cwd=self.root,
                timeout=900,
            ).returncode
        check(expect is None or code == expect, f"{build.name} {' '.join(args)} exited {code}: {tail(log)}")
        return code, log

    def imports(self, build, path, extra=""):
        _, log = self.cli(build, "import", str(path), extra=extra)
        return log

    def node(self, build, extra="", properties=(), operator=""):
        return Node(self, build, extra, properties, operator)


def tail(log, lines=15):
    text = pathlib.Path(log).read_text(errors="replace").splitlines()
    interesting = [line for line in text if " ERROR " in line or "Exception" in line]
    return f"see {log}\n  " + "\n  ".join((interesting[:lines] or text[-lines:]))


class Node:
    def __init__(self, datadir, build, extra, properties, operator):
        self.datadir, self.build, self.extra, self.operator = datadir, build, extra, operator
        self.properties = [*datadir.scenario.family.properties, *properties]

    def __enter__(self):
        self.log = self.datadir.log(f"{self.build.name}-node")
        self.out = open(self.log, "wb")
        self.process = subprocess.Popen(
            self.build.command(self.datadir.conf(self.extra, self.operator), properties=self.properties),
            stdout=self.out,
            stderr=subprocess.STDOUT,
            cwd=self.datadir.root,
            start_new_session=True,
        )
        deadline = time.monotonic() + 180
        while True:
            if self.process.poll() is not None:
                raise Failed(f"{self.build.name} node exited {self.process.returncode} at start: {tail(self.log)}")
            try:
                self.rpc("eth_blockNumber")
                return self
            except (OSError, Failed):
                if time.monotonic() > deadline:
                    self.kill()
                    raise Failed(f"{self.build.name} node: no RPC after 180 s: {tail(self.log)}")
                time.sleep(0.5)

    def __exit__(self, kind, value, trace):
        if self.process.poll() is None:
            os.killpg(self.process.pid, signal.SIGTERM)
            try:
                self.process.wait(timeout=120)
            except subprocess.TimeoutExpired:
                self.kill()
                if kind is None:
                    raise Failed(f"{self.build.name} node did not stop within 120 s of SIGTERM: see {self.log}")
        elif kind is None:
            raise Failed(f"{self.build.name} node ended by itself, exit {self.process.returncode}: {tail(self.log)}")
        self.out.close()

    def kill(self):
        os.killpg(self.process.pid, signal.SIGKILL)
        self.process.wait()

    def call(self, method, *params):
        """The whole answer: {"result": ...} or {"error": ...}."""
        body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": list(params)}).encode()
        request = urllib.request.Request(
            f"http://127.0.0.1:{RPC_PORT}", data=body, headers={"Content-Type": "application/json"}
        )
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                return json.load(response)
        except urllib.error.HTTPError as error:
            return json.load(error)

    def rpc(self, method, *params):
        answer = self.call(method, *params)
        check("error" not in answer, f"{method}{params}: {answer.get('error')}")
        return answer.get("result")


# ---------------------------------------------------------------------------------------------------- what is read


def read_chain_answers(node, addresses_of_genesis):
    """What the node says of its chain and state: blocks, receipts, logs, and accounts and storage at old and new
    blocks. An error answer is kept by its code, so that two builds can be compared."""

    def answer(method, *params):
        reply = node.call(method, *params)
        return {"error": reply["error"]["code"]} if "error" in reply else reply.get("result")

    head = int(node.rpc("eth_blockNumber"), 16)
    blocks, receipts = {}, {}
    addresses = set(addresses_of_genesis)
    transactions = []
    for number in range(head + 1):
        block = node.rpc("eth_getBlockByNumber", hex(number), True)
        check(block is not None, f"block {number} is missing below the head {head}")
        blocks[number] = block
        receipts[number] = answer("eth_getBlockReceipts", hex(number))
        addresses.add(block["miner"])
        for tx in block["transactions"]:
            transactions.append(tx["hash"])
            addresses.update(a for a in (tx["from"], tx.get("to")) if a)
        for withdrawal in block.get("withdrawals") or []:
            addresses.add(withdrawal["address"])
        for receipt in receipts[number] if isinstance(receipts[number], list) else []:
            if receipt.get("contractAddress"):
                addresses.add(receipt["contractAddress"])
            addresses.update(log["address"] for log in receipt.get("logs", []))
    addresses = sorted({a.lower() for a in addresses})

    heights = sorted({n for n in (1, head // 4, head // 2, head - 65, head - 10, head) if 0 <= n <= head})
    slots = [hex(n) for n in range(16)]
    state = {}
    for number in heights:
        for address in addresses:
            at = hex(number)
            state[f"{number} {address}"] = {
                "balance": answer("eth_getBalance", address, at),
                "nonce": answer("eth_getTransactionCount", address, at),
                "code": answer("eth_getCode", address, at),
                "proof": answer("eth_getProof", address, slots, at),
            }
    sample = transactions[:: max(1, len(transactions) // 40)]
    return {
        "head": head,
        "headHash": blocks[head]["hash"],
        "stateRoot": blocks[head]["stateRoot"],
        "blocks": blocks,
        "receipts": receipts,
        "transactions": {h: answer("eth_getTransactionByHash", h) for h in sample},
        "logs": answer("eth_getLogs", {"fromBlock": "0x0", "toBlock": "latest"}),
        "state": state,
    }


def state_reads(answers, height):
    """How many accounts have a proof at `height`, and how many of the values read there are not empty."""
    proofs = [v["proof"] for k, v in answers["state"].items() if k.split()[0] == str(height)]
    good = [p for p in proofs if isinstance(p, dict) and "accountProof" in p]
    slots = sum(1 for p in good for s in p["storageProof"] if int(s["value"], 16) != 0)
    return len(good), len(proofs), slots


def history(answers):
    """The account reads answered and refused at each height read. Two equal refusals compare as identical, so this is
    what says how much was compared."""
    counts = {}
    for key, reads in answers["state"].items():
        answered = counts.setdefault(int(key.split()[0]), [0, 0])
        for value in reads.values():
            answered[isinstance(value, dict) and "error" in value] += 1
    return counts


def same(left, right, what):
    for key in ("head", "headHash", "stateRoot"):
        check(left[key] == right[key], f"{what}: {key} differs: {left[key]} and {right[key]}")
    for section in ("blocks", "receipts", "transactions", "state"):
        check(left[section].keys() == right[section].keys(), f"{what}: different {section} were read")
        differing = [k for k in left[section] if left[section][k] != right[section][k]]
        if differing:
            key = differing[0]
            raise Failed(
                f"{what}: {len(differing)} of {len(left[section])} {section} differ, first {key}:\n"
                f"  {json.dumps(left[section][key])[:600]}\n  {json.dumps(right[section][key])[:600]}"
            )
    check(left["logs"] == right["logs"], f"{what}: eth_getLogs differs")


def same_chain(upgraded, fresh, what):
    """An upgraded datadir against one the candidate made alone. History that only one of them holds may differ (an
    offline import writes no undo records below the retention floor of the file it was given), so a state read is
    compared where both answer it, and the head's must all be answered."""
    for key in ("head", "headHash", "stateRoot"):
        check(upgraded[key] == fresh[key], f"{what}: {key} differs: {upgraded[key]} and {fresh[key]}")
    for section in ("blocks", "receipts", "transactions"):
        check(upgraded[section] == fresh[section], f"{what}: {section} differ")
    check(upgraded["logs"] == fresh["logs"], f"{what}: eth_getLogs differs")
    only_upgraded = only_fresh = 0
    for key, mine in upgraded["state"].items():
        theirs = fresh["state"][key]
        for read, value in mine.items():
            other = theirs[read]
            failed = [isinstance(v, dict) and "error" in v for v in (value, other)]
            if key.split()[0] == str(upgraded["head"]):
                check(not any(failed), f"{what}: {read} of {key} is not answered")
            if any(failed):
                only_upgraded += failed == [False, True]
                only_fresh += failed == [True, False]
            else:
                check(value == other, f"{what}: {read} of {key} differs:\n  {value}\n  {other}")
    return f"{only_upgraded} historical reads answered by this datadir only, {only_fresh} by the candidate-only one"


# ---------------------------------------------------------------------------------------------------- families


class Family:
    def __init__(self, name):
        self.name = name
        self.fixtures = FIXTURES / name
        genesis = json.loads((self.fixtures / "genesis.json").read_text())
        self.genesis_addresses = ["0x" + a.lower().removeprefix("0x") for a in genesis["alloc"]]
        # ETH: the pre-merge blocks of the hive chain carry no real seal (as hive/fukuii/fukuii.sh says).
        self.properties = ["-Dfukuii.mining.skip-pow-validation=true"] if name == "eth" else []

    def base_conf(self):
        return 'include classpath("conf/hive.conf")\n' if self.name == "eth" else 'include classpath("application.conf")\n'

    def chain_conf(self):
        key = "hive" if self.name == "eth" else "upgradetest"
        return f"""include file("{self.fixtures / 'chain.conf'}")
fukuii.blockchains.{key}.custom-genesis-file = "{self.fixtures / 'genesis.json'}"
"""

    def chain(self):
        name = "chain.rlp.gz" if (self.fixtures / "chain.rlp.gz").is_file() else "chain.rlp"
        return read_chain(self.fixtures / name)


# The last block the release imports, and the last the candidate imports before the way back is tried.
SPLITS = {"eth": (57, 58), "etc": (650, 730)}


class Scenario:
    def __init__(self, work, family, mode):
        self.family = Family(family)
        self.mode = mode
        self.name = f"{family}-{mode}"
        self.work = work
        shutil.rmtree(self.work, ignore_errors=True)
        self.work.mkdir(parents=True)

    def files(self):
        blocks = self.family.chain()
        old_last, new_last = SPLITS[self.family.name]
        last = max(blocks)
        return (
            write_chain(blocks, 1, old_last, self.work / "prefix.rlp"),
            write_chain(blocks, old_last + 1, new_last, self.work / "middle.rlp"),
            write_chain(blocks, new_last + 1, last, self.work / "last.rlp"),
            write_chain(blocks, 1, last, self.work / "whole.rlp"),
        )


def node_identity(node):
    return (
        node.rpc("admin_nodeInfo")["id"],
        sorted(node.rpc("personal_listAccounts")),
    )


def sign(node, address):
    return node.rpc("personal_sign", "0x75706772616465", address, PASSPHRASE)


def upgrade(scenario, old, new, report):
    prefix, middle, last, whole = scenario.files()
    genesis = scenario.family.genesis_addresses
    main = Datadir(scenario, "upgraded")

    note(f"{scenario.name}: {old.name} imports the first blocks and serves them")
    main.imports(old, prefix)
    with main.node(old) as node:
        account = node.rpc("personal_importRawKey", TEST_KEY, PASSPHRASE)
        signature = sign(node, account)
        identity = node_identity(node)
        before = read_chain_answers(node, genesis)
    good, total, slots = state_reads(before, before["head"])
    check(good == total and total > 0, f"{old.name} answers {good} of {total} state reads at its head")
    check(slots > 0, "no storage slot that holds anything was read")
    check(isinstance(before["logs"], list) and before["logs"] != [], f"no logs read: {before['logs']}")
    check(all(isinstance(r, list) for r in before["receipts"].values()), "eth_getBlockReceipts was refused")
    heights = history(before)
    if scenario.mode == "archive":
        refused = {h: c[1] for h, c in heights.items() if c[1]}
        check(not refused, f"an archive datadir of {old.name} refuses state reads at {refused}")
    answered = ", ".join(f"{h}: {c[0]}/{c[0] + c[1]}" for h, c in sorted(heights.items()))
    imported = (main.root / "01-release-import.log").read_text(errors="replace")
    records = re.findall(r"records are written from block (\d+)", imported)
    report[scenario.name + " history"] = f"state reads answered by {old.name} per height {answered}; undo records from block {', '.join(records) or 'no line'}"
    node_key = (main.data / "node.key").read_bytes()
    as_released = Datadir(scenario, "as-released", copy_of=main)

    note(f"{scenario.name}: {new.name} opens the same datadir")
    with main.node(new) as node:
        opened = read_chain_answers(node, genesis)
        same(before, opened, f"{scenario.name}: the {old.name} datadir read by {new.name}")
        check(node_identity(node) == identity, "the node's identity or keystore accounts changed")
        check(sign(node, account) == signature, "the keystore key signs otherwise")
    check((main.data / "node.key").read_bytes() == node_key, "node.key changed")

    note(f"{scenario.name}: {new.name} imports more blocks")
    main.imports(new, middle)
    with main.node(new) as node:
        midway = read_chain_answers(node, genesis)
    back = Datadir(scenario, "way-back", copy_of=main)
    main.imports(new, last)
    with main.node(new) as node:
        upgraded = read_chain_answers(node, genesis)

    note(f"{scenario.name}: {new.name} alone, from the genesis")
    alone = Datadir(scenario, "candidate-only")
    alone.imports(new, whole)
    with alone.node(new) as node:
        fresh = read_chain_answers(node, genesis)
    unanswered = same_chain(upgraded, fresh, f"{scenario.name}: upgraded and candidate-only")

    report[scenario.name] = (
        f"head {before['head']} -> {upgraded['head']}, state root {upgraded['stateRoot'][:18]}.., "
        f"{len(before['state'])} account reads x4 identical on the release's datadir ({good}/{total} at the head, "
        f"{slots} non-zero slots); {unanswered}"
    )

    note(f"{scenario.name}: the way back, {old.name} on the datadir the candidate wrote")
    report[scenario.name + " way back"] = way_back(scenario, old, new, back, midway, fresh, last, genesis)

    note(f"{scenario.name}: {new.name} with the release's shipped configuration files")
    report[scenario.name + " release's conf"] = release_conf(scenario, old, new, as_released, before, genesis)


def way_back(scenario, old, new, back, midway, fresh, last, genesis):
    """Reports, never fails: what the release does with a datadir the candidate has written."""
    steps = "opening"
    try:
        with back.node(old) as node:
            seen = read_chain_answers(node, genesis)
        same(midway, seen, "read back")
        steps = "importing on it"
        back.imports(old, last)
        with back.node(old) as node:
            further = read_chain_answers(node, genesis)
        same_chain(further, fresh, "after the release's import")
        steps = "opening again with the candidate"
        with back.node(new) as node:
            again = read_chain_answers(node, genesis)
        same(further, again, "reopened")
    except Failed as failure:
        return f"NOT CLEAN at {steps}: {failure}"
    return f"{old.name} opens it, reads the same, imports to head {further['head']}; the candidate reopens it the same"


def release_conf(scenario, old, new, datadir, before, genesis):
    """An operator who keeps the release's configuration files: every setting of them over the candidate's defaults,
    and the release's logback.xml."""
    base = old.directory / "conf" / "base"
    # fukuii.conf includes the other base files; pekko.conf and logging.conf are app.conf's own.
    operator = "".join(f'include file("{base / name}")\n' for name in ("fukuii.conf", "pekko.conf", "logging.conf"))
    logback = f"-Dlogback.configurationFile={old.directory / 'conf' / 'logback.xml'}"
    # Settings 1.0.0 removed or renamed, as an old file may still carry them: 1.0.1 and the candidate ignore or take
    # them with a warning that names them.
    stale = ["node-caching", "db.state-node-reads", "state-read-caches.decoded-node-cache-bytes"]
    operator += "".join(f"fukuii.{key} = 1048576\n" for key in stale)
    with datadir.node(new, operator=operator, properties=[logback]) as node:
        seen = read_chain_answers(node, genesis)
    same(before, seen, "with the release's configuration")
    text = node.log.read_text(errors="replace")
    unnamed = [key for key in stale if not any(" WARN " in line and f"fukuii.{key}" in line for line in text.splitlines())]
    check(not unnamed, f"no warning names {unnamed}: see {node.log}")
    return f"starts and reads the same; warnings name the settings of before 1.0.0 that were added: {', '.join(stale)}"


def killed(scenario, old, new, report):
    """kill -9 of the release in the middle of an import; the candidate opens the datadir and finishes."""
    blocks = scenario.family.chain()
    genesis = scenario.family.genesis_addresses
    whole = write_chain(blocks, 1, max(blocks), scenario.work / "whole.rlp")
    # A flush every few blocks, so that something is durable when the kill lands: the default holds 256 MiB.
    small = "fukuii.db.write-back-buffer.max-bytes = 65536"
    for attempt in range(1, 6):
        datadir = Datadir(scenario, f"killed-{attempt}")
        log = datadir.log(f"{old.name}-import-killed")
        with open(log, "wb") as out:
            process = subprocess.Popen(
                old.command(datadir.conf(small), "import", str(whole), properties=scenario.family.properties),
                stdout=out,
                stderr=subprocess.STDOUT,
                cwd=datadir.root,
                start_new_session=True,
            )
        flushes = 0
        while process.poll() is None and flushes < 3:
            flushes = log.read_text(errors="replace").count("Durable to block")
            time.sleep(0.01)
        if process.poll() is None:
            os.killpg(process.pid, signal.SIGKILL)
            process.wait()
            text = log.read_text(errors="replace")
            if "Chain import (strict) complete" not in text:
                break
        process.wait()
    else:
        raise Failed("the release's import ended before it could be killed, five times")

    durable = int(text.rsplit("Durable to block ", 1)[-1].split(".")[0])
    # An interrupted offline import is refused at start, by design (B-1145), until an import finishes it; the release
    # and the candidate must answer alike, refused or not. accept-incomplete opens it all the same, to read it.
    copy = Datadir(scenario, "killed-copy", copy_of=datadir)
    refused = {}
    for build, where in ((old, datadir), (new, copy)):
        try:
            with where.node(build):
                refused[build.name] = False
        except Failed as failure:
            refused[build.name] = "did not finish" in str(failure)
            check(refused[build.name], str(failure))
    check(len(set(refused.values())) == 1, f"a start after the kill is refused by one build only: {refused}")
    accept = "fukuii.state.import.accept-incomplete = true"
    answers = {}
    for build, where in ((old, datadir), (new, copy)):
        with where.node(build, extra=accept) as node:
            answers[build.name] = read_chain_answers(node, genesis)
    interrupted = answers[new.name]
    same(answers[old.name], interrupted, f"{scenario.name}: the killed datadir read by {new.name}")
    head = interrupted["head"]
    check(0 < head < max(blocks), f"the kill landed nowhere: head {head} of {max(blocks)}")
    check(head >= durable, f"head {head} is below the block said durable, {durable}")
    good, total, _ = state_reads(interrupted, head)
    check(good == total, f"after the kill the candidate answers {good} of {total} state reads at head {head}")
    datadir.imports(new, whole)
    with datadir.node(new) as node:
        finished = read_chain_answers(node, genesis)
    alone = Datadir(scenario, "candidate-only-for-kill")
    alone.imports(new, whole)
    with alone.node(new) as node:
        fresh = read_chain_answers(node, genesis)
    unanswered = same_chain(finished, fresh, f"{scenario.name}: killed, then finished")
    report[f"{scenario.name} kill -9"] = (
        f"killed with head {head} of {max(blocks)} (durable {durable}); a start is "
        f"{'refused by both builds until the import is finished' if refused[new.name] else 'accepted by both builds'}; "
        f"both read the same; the candidate finishes the import "
        f"to {finished['head']} with the candidate-only state root ({unanswered})"
    )


def checkpoint(scenario, old, new, report):
    """The nearest thing to a datadir from SNAP that needs no peer: state at a block with no history below it, made by
    the release's own checkpoint export and import."""
    blocks = scenario.family.chain()
    genesis = scenario.family.genesis_addresses
    at, new_last = SPLITS[scenario.family.name]
    prefix = write_chain(blocks, 1, at, scenario.work / "prefix.rlp")
    rest = write_chain(blocks, at + 1, max(blocks), scenario.work / "rest.rlp")
    source = Datadir(scenario, "source")
    source.imports(old, prefix)
    archive = scenario.work / "state.checkpoint"
    source.cli(old, "checkpoint", "export", "--output", str(archive))
    with source.node(old) as node:
        block = node.rpc("eth_getBlockByNumber", hex(at), False)

    datadir = Datadir(scenario, "from-checkpoint")
    load = f"""
fukuii.sync.checkpoint-sync-file = "{archive}"
fukuii.sync.checkpoint-sync-expected-hash = "{block['hash']}"
"""
    with datadir.node(old, extra=load) as node:
        deadline = time.monotonic() + 120
        while int(node.rpc("eth_blockNumber"), 16) < at:
            check(time.monotonic() < deadline, f"{old.name} did not import its checkpoint: {tail(node.log)}")
            time.sleep(0.5)
        before = read_head(node, genesis, at)
    with datadir.node(new) as node:
        after = read_head(node, genesis, at)
    check(before == after, f"{scenario.name}: the checkpoint datadir reads otherwise with the candidate")
    datadir.imports(new, rest)
    alone = Datadir(scenario, "candidate-only")
    alone.imports(new, write_chain(blocks, 1, max(blocks), scenario.work / "whole.rlp"))
    top = max(blocks)
    with alone.node(new) as node:
        expected = read_head(node, genesis, top)
    with datadir.node(new) as node:
        got = read_head(node, genesis, top)
    check(got == expected, f"{scenario.name}: after more blocks the checkpoint datadir differs from a whole one")
    report[f"{scenario.name} from a checkpoint"] = (
        f"checkpoint at {at} imported by the release; candidate reads the same state, imports to {top}, state root "
        f"{got[0][:18]}.. as candidate-only"
    )


def read_head(node, genesis, height):
    """The state at `height` only: a datadir that started from a checkpoint has nothing older."""
    head = int(node.rpc("eth_blockNumber"), 16)
    check(head == height, f"head {head}, expected {height}")
    # At the checkpoint's own block a node has no body to give: the answer is null, and stays so. The state root is
    # the hash of the first node of every account proof.
    block = node.rpc("eth_getBlockByNumber", hex(head), False)
    addresses = set(genesis)
    # The accounts the chain's own transactions touch, from the logs the fixture generator leaves: fixed addresses.
    addresses.update(f"0x{n:040x}" for n in range(0x1000, 0x1040))
    contracts = json.loads((FIXTURES / "etc" / "accounts.json").read_text())
    addresses.update(contracts)
    slots = [hex(n) for n in range(16)]
    proofs = {a: node.rpc("eth_getProof", a, slots, "latest") for a in sorted(addresses)}
    roots = {"0x" + keccak256(bytes.fromhex(p["accountProof"][0][2:])).hex() for p in proofs.values()}
    check(len(roots) == 1, f"proofs under {len(roots)} state roots")
    return (roots.pop(), block, proofs)


# ---------------------------------------------------------------------------------------------------- the ETC chain

BLOCKS = 800
# PUSH1 32 CALLDATALOAD PUSH1 0 CALLDATALOAD SSTORE PUSH1 0 PUSH1 0 LOG0 STOP, behind a constructor that returns it.
STORE = "0x600d600c600039600d6000f3" + "60203560003555600060 00a000".replace(" ", "")


def mine_to(node, height, with_transactions):
    """Has the mocked miner mine up to `height`. It is asked again when it is still ending its last run (it waits a
    second after each block), and when it gave a run up short of the height."""
    deadline = time.monotonic() + 120
    node.rpc("qa_mineBlocks", height - int(node.rpc("eth_blockNumber"), 16), with_transactions)
    last, moved = -1, 0.0
    while (head := int(node.rpc("eth_blockNumber"), 16)) < height:
        check(time.monotonic() < deadline, f"block {height} was not mined: {tail(node.log)}")
        if head != last:
            last, moved = head, time.monotonic()
        if time.monotonic() - moved > 3:
            node.rpc("qa_mineBlocks", height - head, with_transactions)
            moved = time.monotonic()
        time.sleep(0.1)


def write_fixture(exported, family):
    blocks = read_chain(exported)
    genesis_hash = rlp_items(rlp_items(blocks[1])[0])[0][1:]
    sealed = reseal(blocks, genesis_hash)
    data = b"".join(sealed[n] for n in sorted(sealed))
    (family / "chain.rlp.gz").write_bytes(gzip.compress(data, mtime=0))


def make_etc_chain(old, work):
    family = FIXTURES / "etc"
    scenario = Scenario(work / "make-etc", "etc", "archive")

    # The account's address is the node's to say; the genesis funds it.
    probe = Datadir(scenario, "probe")
    with probe.node(old) as node:
        account = node.rpc("personal_importRawKey", TEST_KEY, PASSPHRASE)
    genesis = json.loads((family / "genesis.json").read_text())
    genesis["alloc"] = {account[2:]: {"balance": str(10**24)}}
    (family / "genesis.json").write_text(json.dumps(genesis, indent=2) + "\n")
    scenario.family = Family("etc")

    datadir = Datadir(scenario, "chain")
    extra = f'fukuii.mining.mining-enabled = true\nfukuii.mining.coinbase = "{"0x" + "c0" * 20}"\n'
    contracts = []
    with datadir.node(old, extra=extra) as node:
        node.rpc("personal_importRawKey", TEST_KEY, PASSPHRASE)
        # Past EIP-155 (block 5) and Atlantis first: the RPC takes only replay-protected transactions.
        mine_to(node, 12, False)
        mined, count = 12, 0
        while mined < BLOCKS:
            if count % 3 == 0 and len(contracts) < 6 and count % 24 == 0:
                tx = {"from": account, "data": STORE, "gas": hex(200000)}
            elif count % 3 == 1 and contracts:
                key, value = count % 16, count + 1
                data = "0x" + f"{key:064x}{value:064x}"
                tx = {"from": account, "to": contracts[count % len(contracts)], "data": data, "gas": hex(100000)}
            else:
                tx = {"from": account, "to": f"0x{0x1000 + count % 64:040x}", "value": hex(10**15 + count)}
            sent = node.rpc("personal_sendTransaction", tx, PASSPHRASE)
            step = min(6, BLOCKS - mined)
            mine_to(node, mined + step, True)
            mined += step
            deadline = time.monotonic() + 90
            while (receipt := node.rpc("eth_getTransactionReceipt", sent)) is None:
                check(time.monotonic() < deadline, f"transaction {count} was not mined: {tail(node.log)}")
                time.sleep(0.02)
            check(receipt.get("status") in (None, "0x1") or receipt["status"] == 1, f"transaction {count} failed: {receipt}")
            if receipt.get("contractAddress"):
                contracts.append(receipt["contractAddress"])
            count += 1
    exported = scenario.work / "chain.rlp.gz"
    datadir.cli(old, "export", str(exported))
    write_fixture(exported, family)
    (family / "accounts.json").write_text(
        json.dumps(sorted([account.lower(), *(c.lower() for c in contracts)]), indent=2) + "\n"
    )
    note(f"{BLOCKS} blocks, {count} transactions, {len(contracts)} contracts: {family / 'chain.rlp.gz'}")


# ---------------------------------------------------------------------------------------------------- main

SCENARIOS = {
    "eth-basic": (upgrade, "eth", "basic"),
    "eth-archive": (upgrade, "eth", "archive"),
    "etc-basic": (upgrade, "etc", "basic"),
    "etc-archive": (upgrade, "etc", "archive"),
    "eth-basic-kill": (killed, "eth", "basic"),
    "etc-basic-kill": (killed, "etc", "basic"),
    "etc-archive-kill": (killed, "etc", "archive"),
    "etc-checkpoint": (checkpoint, "etc", "basic"),
}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=["run", "make-etc-chain"])
    parser.add_argument("--old", required=True, help="the unpacked release")
    parser.add_argument("--new", help="the candidate's distribution")
    parser.add_argument("--work", required=True, help="a directory for the datadirs and logs")
    parser.add_argument("--only", action="append", choices=sorted(SCENARIOS), help="one scenario (repeatable)")
    args = parser.parse_args()
    old = Build("release", args.old)
    work = pathlib.Path(args.work).resolve()
    (work / "tmp").mkdir(parents=True, exist_ok=True)
    os.environ["TMPDIR"] = str(work / "tmp")
    if args.command == "make-etc-chain":
        make_etc_chain(old, work)
        return 0
    check(args.new, "--new is needed")
    new = Build("candidate", args.new)
    report, failures, started = {}, {}, time.monotonic()
    for name in args.only or SCENARIOS:
        test, family, mode = SCENARIOS[name]
        try:
            test(Scenario(work / name, family, mode), old, new, report)
        except Exception as failure:  # a surprise in one scenario must not hide the others
            failures[name] = f"{type(failure).__name__}: {failure}" if not isinstance(failure, Failed) else str(failure)
            note(f"FAILED {name}: {failure}")
    print(f"\nUpgrade test, {time.monotonic() - started:.0f} s")
    for name, line in report.items():
        print(f"  {name}: {line}")
    for name, line in failures.items():
        print(f"  FAILED {name}: {line}")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
