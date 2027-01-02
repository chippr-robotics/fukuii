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
import base64
import gzip
import hashlib
import hmac
import json
import os
import pathlib
import re
import shutil
import signal
import socket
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
PORTS = (RPC_PORT, ENGINE_PORT, P2P_PORT, ADMIN_PORT)
JWT_SECRET = "42" * 32
# state.conf, retention: a pruned node keeps undo records for at most max-blocks = 512 blocks below its head
# (without-finality = 512 on these chains), so a state read from `head - 512` up must go on being answered.
WINDOW = 512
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


# ---------------------------------------------------------------------------------------------------- mutations

# Proof that the test can fail: `--mutate NAME` damages a datadir (with Mutate.java) at the named point.
MUTATIONS = {
    "raise-format-before-open": ("before-open", ("put", "s", "db.format", "2")),
    "raise-format-on-way-back": ("way-back", ("put", "s", "db.format", "2")),
    "empty-undo-records": ("before-reorg", ("empty", "v")),
    "change-old-value": ("before-open", ("flip", "r")),
    "cut-history": ("after-import", ("empty", "v")),
    "damage-on-way-back": ("way-back", ("flip", "r")),
}
MUTATE = None


def mutate(point, build, datadir, operation=None):
    if operation is None:
        if MUTATE is None or MUTATIONS[MUTATE][0] != point:
            return
        operation = MUTATIONS[MUTATE][1]
    command = [
        "java", "-Xmx512m", "-XX:+PerfDisableSharedMem", f"-Djava.io.tmpdir={os.environ['TMPDIR']}",
        "--enable-native-access=ALL-UNNAMED", "-cp", f"{build.directory / 'lib'}/*", str(HERE / "Mutate.java"),
        str(datadir.database()), *operation,
    ]
    done = subprocess.run(command, capture_output=True, text=True, timeout=300)
    check(done.returncode == 0, f"Mutate.java: {done.stdout}{done.stderr}")
    note(f"MUTATION at {point}: {done.stdout.strip().splitlines()[-1]}")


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
        jars = list((self.directory / "lib").glob("com.chipprbots.fukuii-[0-9]*.jar"))
        check(len(jars) == 1, f"{name}: no single fukuii jar in {self.directory / 'lib'}")
        # What the version of a node started from this directory begins with: fukuii/v<version>-<commit>/...
        self.version = re.match(r"com\.chipprbots\.fukuii-(\d+\.\d+\.\d+)", jars[0].name).group(1)
        self.commit = ""

    def check_version(self, said):
        """`said` is what a process of this build calls itself."""
        prefix = f"fukuii/v{self.version}-{self.commit}"
        check(said.startswith(prefix), f"the {self.name} is not the binary meant: it says {said}, expected {prefix}...")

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

    def database(self):
        found = [p.parent for p in self.data.rglob("CURRENT") if p.parent.name == "rocksdb"]
        check(len(found) == 1, f"no single database under {self.data}")
        return found[0]

    def conf(self, extra="", operator=""):
        """`operator` goes before the test's settings, which win over it; `extra` after them."""
        scenario = self.scenario
        engine_api = "engine-api.enabled = false"
        if scenario.family.name == "eth":
            # A proof-of-stake chain does not start without the Engine API; no consensus client calls it here.
            secret = self.root / "jwt.hex"
            secret.write_text(JWT_SECRET)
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
        said = re.search(r"Fukuii app (fukuii/\S+)", pathlib.Path(log).read_text(errors="replace"))
        if args[0] == "import":
            check(said is not None, f"{build.name}: the log does not say which version ran: see {log}")
            build.check_version(said.group(1))
        return code, log

    def imports(self, build, path, extra=""):
        _, log = self.cli(build, "import", str(path), extra=extra)
        return log

    def node(self, build, extra="", properties=(), operator=""):
        return Node(self, build, extra, properties, operator)


def check_ports():
    for port in PORTS:
        with socket.socket() as probe:
            probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                probe.bind(("127.0.0.1", port))
            except OSError as error:
                raise Failed(f"port {port} on 127.0.0.1 is taken ({error.strerror}): stop what holds it")


def tail(log, lines=15):
    text = pathlib.Path(log).read_text(errors="replace").splitlines()
    interesting = [line for line in text if " ERROR " in line or "Exception" in line]
    return f"see {log}\n  " + "\n  ".join((interesting[:lines] or text[-lines:]))


class Node:
    def __init__(self, datadir, build, extra, properties, operator):
        self.datadir, self.build, self.extra, self.operator = datadir, build, extra, operator
        self.properties = [*datadir.scenario.family.properties, *properties]

    def __enter__(self):
        check_ports()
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
                said = self.rpc("web3_clientVersion")
            except (OSError, Failed):
                if time.monotonic() > deadline:
                    self.kill()
                    raise Failed(f"{self.build.name} node: no RPC after 180 s: {tail(self.log)}")
                time.sleep(0.5)
                continue
            try:
                self.build.check_version(said)
            except Failed:
                self.kill()
                raise
            return self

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

    def engine(self, method, *params):
        """A call of the Engine API, which takes a token signed with the shared secret."""

        def encode(data):
            return base64.urlsafe_b64encode(data).rstrip(b"=")

        signed = encode(b'{"alg":"HS256","typ":"JWT"}') + b"." + encode(json.dumps({"iat": int(time.time())}).encode())
        token = signed + b"." + encode(hmac.new(bytes.fromhex(JWT_SECRET), signed, hashlib.sha256).digest())
        body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": list(params)}).encode()
        request = urllib.request.Request(
            f"http://127.0.0.1:{ENGINE_PORT}",
            data=body,
            headers={"Content-Type": "application/json", "Authorization": f"Bearer {token.decode()}"},
        )
        with urllib.request.urlopen(request, timeout=60) as response:
            answer = json.load(response)
        check("error" not in answer, f"{method}: {answer.get('error')}")
        return answer["result"]

    def rpc(self, method, *params):
        answer = self.call(method, *params)
        check("error" not in answer, f"{method}{params}: {answer.get('error')}")
        return answer.get("result")


# ---------------------------------------------------------------------------------------------------- what is read


def read_chain_answers(node, addresses_of_genesis, extra_heights=(), extra_addresses=()):
    """What the node says of its chain and state: blocks, receipts, logs, and accounts and storage at old and new
    blocks. An error answer is kept by its code, so that two builds can be compared."""

    def answer(method, *params):
        reply = node.call(method, *params)
        return {"error": reply["error"]["code"]} if "error" in reply else reply.get("result")

    head = int(node.rpc("eth_blockNumber"), 16)
    blocks, receipts = {}, {}
    addresses = {*addresses_of_genesis, *extra_addresses}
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

    wanted = (1, head // 4, head // 2, head - 65, head - 10, head, *extra_heights)
    heights = sorted({n for n in wanted if 0 < n <= head})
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
    access_lists = {}
    for number, block in blocks.items():
        if "blockAccessListHash" in block:
            body = node.engine("engine_getPayloadBodiesByHashV2", [block["hash"]])[0]
            access_lists[number] = body and body.get("blockAccessList")
    return {
        "head": head,
        "headHash": blocks[head]["hash"],
        "stateRoot": blocks[head]["stateRoot"],
        "blocks": blocks,
        "receipts": receipts,
        "accessLists": access_lists,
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
    for section in ("blocks", "receipts", "accessLists", "transactions", "state"):
        check(left[section].keys() == right[section].keys(), f"{what}: different {section} were read")
        differing = [k for k in left[section] if left[section][k] != right[section][k]]
        if differing:
            key = differing[0]
            raise Failed(
                f"{what}: {len(differing)} of {len(left[section])} {section} differ, first {key}:\n"
                f"  {json.dumps(left[section][key])[:600]}\n  {json.dumps(right[section][key])[:600]}"
            )
    check(left["logs"] == right["logs"], f"{what}: eth_getLogs differs")


def refused(value):
    return isinstance(value, dict) and "error" in value


def kept(earlier, later, mode, what, up_to=None):
    """What an earlier build answered must still be answered, and the same: every block and receipt list, and every
    state read; in a pruned datadir a read may only go when it is below the window of the later head. `up_to` leaves
    out heights above it (blocks a reorganisation has replaced)."""
    top = earlier["head"] if up_to is None else up_to
    for section in ("blocks", "receipts", "accessLists"):
        for number, value in earlier[section].items():
            if number <= top:
                check(later[section].get(number) == value, f"{what}: {section} of block {number} is not what it was")
    gone, pruned = [], 0
    for key, reads in earlier["state"].items():
        height = int(key.split()[0])
        if height > top:
            continue
        check(key in later["state"], f"{what}: {key} was not read again")
        for read, value in reads.items():
            if refused(value):
                continue
            now = later["state"][key][read]
            if not refused(now):
                check(now == value, f"{what}: {read} of {key} changed:\n  {value}\n  {now}")
            elif mode == "pruned" or mode == "basic":
                if height >= later["head"] - WINDOW:
                    gone.append(f"{read} of {key}")
                else:
                    pruned += 1
            else:
                gone.append(f"{read} of {key}")
    check(not gone, f"{what}: {len(gone)} reads that were answered are refused now, first {gone[:1]}")
    return pruned


def same_chain(upgraded, fresh, mode, what):
    """An upgraded datadir against one the candidate made alone. History that only one of them holds may differ (an
    offline import writes no undo records below the retention floor of the file it was given), so a state read is
    compared where both answer it, and the head's must all be answered."""
    for key in ("head", "headHash", "stateRoot"):
        check(upgraded[key] == fresh[key], f"{what}: {key} differs: {upgraded[key]} and {fresh[key]}")
    for section in ("blocks", "receipts", "accessLists", "transactions"):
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
                inside = mode == "archive" or int(key.split()[0]) >= upgraded["head"] - WINDOW
                check(failed != [True, False] or not inside, f"{what}: {read} of {key} is answered by the candidate-only datadir and not by this one")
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
    top = max(scenario.family.chain())
    # the oldest state a pruned node must still answer after each of the candidate's imports, and the block below it
    edges = [h - WINDOW + d for h in (SPLITS[scenario.family.name][1], top) for d in (-1, 0)]

    note(f"{scenario.name}: {old.name} imports the first blocks and serves them")
    main.imports(old, prefix)
    with main.node(old) as node:
        account = node.rpc("personal_importRawKey", TEST_KEY, PASSPHRASE)
        signature = sign(node, account)
        identity = node_identity(node)
        before = read_chain_answers(node, genesis, edges)
    good, total, slots = state_reads(before, before["head"])
    check(good == total and total > 0, f"{old.name} answers {good} of {total} state reads at its head")
    check(slots > 0, "no storage slot that holds anything was read")
    check(isinstance(before["logs"], list) and before["logs"] != [], f"no logs read: {before['logs']}")
    check(all(isinstance(r, list) for r in before["receipts"].values()), "eth_getBlockReceipts was refused")
    if scenario.family.name == "eth":
        lists = [v for v in before["accessLists"].values() if v]
        check(lists and len(lists) == len(before["accessLists"]), f"{old.name} serves no block access list")
    heights = history(before)
    if scenario.mode == "archive":
        none = {h: c[1] for h, c in heights.items() if c[1]}
        check(not none, f"an archive datadir of {old.name} refuses state reads at {none}")
    answered = ", ".join(f"{h}: {c[0]}/{c[0] + c[1]}" for h, c in sorted(heights.items()))
    imported = (main.root / "01-release-import.log").read_text(errors="replace")
    records = re.findall(r"records are written from block (\d+)", imported)
    report[scenario.name + " history"] = (
        f"state reads answered by {old.name} per height {answered}; undo records from block "
        f"{', '.join(records) or 'no line'}; {len(before['accessLists'])} block access lists"
    )
    node_key = (main.data / "node.key").read_bytes()
    as_released = Datadir(scenario, "as-released", copy_of=main)
    mutate("before-open", new, main)

    note(f"{scenario.name}: {new.name} opens the same datadir")
    with main.node(new) as node:
        opened = read_chain_answers(node, genesis, edges)
        same(before, opened, f"{scenario.name}: the {old.name} datadir read by {new.name}")
        check(node_identity(node) == identity, "the node's identity or keystore accounts changed")
        check(sign(node, account) == signature, "the keystore key signs otherwise")
    check((main.data / "node.key").read_bytes() == node_key, "node.key changed")

    # every height read from now on includes those the release answered
    again = sorted({*heights, *edges})
    note(f"{scenario.name}: {new.name} imports more blocks")
    main.imports(new, middle)
    with main.node(new) as node:
        midway = read_chain_answers(node, genesis, again)
    kept(before, midway, scenario.mode, f"{scenario.name}: after {new.name}'s first import")
    back = Datadir(scenario, "way-back", copy_of=main)
    main.imports(new, last)
    mutate("after-import", new, main)
    again = sorted({*again, *history(midway)})  # and every height midway answered
    with main.node(new) as node:
        upgraded = read_chain_answers(node, genesis, again)
    pruned = kept(before, upgraded, scenario.mode, f"{scenario.name}: after {new.name}'s imports")
    kept(midway, upgraded, scenario.mode, f"{scenario.name}: between {new.name}'s two imports")

    note(f"{scenario.name}: {new.name} alone, from the genesis")
    alone = Datadir(scenario, "candidate-only")
    alone.imports(new, whole)
    with alone.node(new) as node:
        fresh = read_chain_answers(node, genesis, again)
    unanswered = same_chain(upgraded, fresh, scenario.mode, f"{scenario.name}: upgraded and candidate-only")

    report[scenario.name] = (
        f"head {before['head']} -> {upgraded['head']}, state root {upgraded['stateRoot'][:18]}.., "
        f"{len(before['state'])} account reads x4 identical on the release's datadir ({good}/{total} at the head, "
        f"{slots} non-zero slots); {pruned} reads pruned below the window, none lost inside it; {unanswered}"
    )

    note(f"{scenario.name}: the way back, {old.name} on the datadir the candidate wrote")
    way_back(scenario, old, new, back, midway, fresh, last, genesis, again, report)

    note(f"{scenario.name}: {new.name} with the release's shipped configuration files")
    report[scenario.name + " release's conf"] = release_conf(scenario, old, new, as_released, before, genesis, edges)


# What the release says of a datadir of a later database format, or of one with a column family it does not know.
LATER_VERSION = "written by a later version of fukuii"


def way_back(scenario, old, new, back, midway, fresh, last, genesis, heights, report):
    """The release on a datadir the candidate has written. Three results: WORKS (it reads the same, imports, and the
    candidate reopens it the same), REFUSED (it says the datadir is a later version's and leaves it as it was), and
    DAMAGED (anything else), which fails the run."""
    mutate("way-back", new, back)
    step = "the release opens it"
    try:
        try:
            with back.node(old) as node:
                seen = read_chain_answers(node, genesis, heights)
        except Failed as failure:
            logs = sorted(back.root.glob("*-release-node.log"))
            if not logs or LATER_VERSION not in logs[-1].read_text(errors="replace"):
                raise
            step = "the candidate reopens what the release refused"
            if MUTATE == "raise-format-on-way-back":  # stands for a candidate that reads the format it wrote
                mutate("way-back", new, back, ("put", "s", "db.format", "1"))
            with back.node(new) as node:
                same(midway, read_chain_answers(node, genesis, heights), "after the refusal")
            report[WAY_BACK + scenario.name] = f"REFUSED cleanly: {old.name} says it is a later version's datadir"
            return
        same(midway, seen, "read back by the release")
        step = "the release imports on it"
        back.imports(old, last)
        with back.node(old) as node:
            further = read_chain_answers(node, genesis, heights)
        same_chain(further, fresh, scenario.mode, "after the release's import")
        kept(midway, further, scenario.mode, "after the release's import")
        step = "the candidate opens it again"
        with back.node(new) as node:
            same(further, read_chain_answers(node, genesis, heights), "reopened")
    except Exception as failure:
        report[WAY_BACK + scenario.name] = f"DAMAGED when {step}: {failure}"
        return
    report[WAY_BACK + scenario.name] = (
        f"WORKS: {old.name} opens it, reads the same, imports to head {further['head']}; the candidate reopens it"
    )


def release_conf(scenario, old, new, datadir, before, genesis, edges):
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
        seen = read_chain_answers(node, genesis, edges)
    same(before, seen, "with the release's configuration")
    text = node.log.read_text(errors="replace")
    unnamed = [key for key in stale if not any(" WARN " in line and f"fukuii.{key}" in line for line in text.splitlines())]
    check(not unnamed, f"no warning names {unnamed}: see {node.log}")
    return f"starts and reads the same; warnings name the settings of before 1.0.0 that were added: {', '.join(stale)}"


def log_size(datadir):
    """The bytes of the write-ahead log of the database."""
    total = 0
    for path in datadir.data.rglob("*.log"):
        if path.parent.name == "rocksdb":
            try:
                total += path.stat().st_size
            except FileNotFoundError:
                pass
    return total


def kill_while_writing(scenario, old, datadir, whole, buffered):
    """Starts the release's import and sends SIGKILL the moment the write-ahead log grows: a write is then under way.
    With the buffer, the growth is a flush that has not yet said it is done. None when the import ended first."""
    # A flush every few blocks, so that something is durable when the kill lands: the default holds 256 MiB.
    setting = "max-bytes = 65536" if buffered else "enabled = false"
    log = datadir.log(f"{old.name}-import-killed")
    with open(log, "wb") as out:
        process = subprocess.Popen(
            old.command(
                datadir.conf(f"fukuii.db.write-back-buffer.{setting}"),
                "import",
                str(whole),
                properties=scenario.family.properties,
            ),
            stdout=out,
            stderr=subprocess.STDOUT,
            cwd=datadir.root,
            start_new_session=True,
        )

    def flushes():
        return log.read_text(errors="replace").count("Durable to block")

    try:
        while process.poll() is None:
            if (flushes() >= 2) if buffered else ("Chain import (strict): importing" in log.read_text(errors="replace")):
                break
            time.sleep(0.005)
        if not buffered:  # well into the chain, not at its first block
            while process.poll() is None and log_size(datadir) < 400_000:
                time.sleep(0.005)
        reported, size, seen = flushes(), log_size(datadir), time.monotonic()
        while process.poll() is None:
            now = log_size(datadir)
            if now > size:
                os.killpg(process.pid, signal.SIGKILL)
                since = (time.monotonic() - seen) * 1000
                process.wait()
                if "Chain import (strict) complete" in log.read_text(errors="replace"):
                    return None
                if buffered and flushes() != reported:
                    return None  # the flush had finished: try again
                return now - size, since, log
            size, seen = now, time.monotonic()
        return None
    finally:
        if process.poll() is None:
            os.killpg(process.pid, signal.SIGKILL)
        process.wait()


def killed(scenario, old, new, report, buffered=True):
    """kill -9 of the release in the middle of an import. The candidate opens the datadir as the kill left it; a second
    copy is reopened by the release first. Both are read and finished."""
    blocks = scenario.family.chain()
    genesis = scenario.family.genesis_addresses
    top = max(blocks)
    whole = write_chain(blocks, 1, top, scenario.work / "whole.rlp")
    for attempt in range(1, 9):
        raw = Datadir(scenario, f"killed-{attempt}")
        result = kill_while_writing(scenario, old, raw, whole, buffered)
        if result is not None:
            break
    else:
        raise Failed("no kill landed while the release's import was writing, eight times")
    grew, since, log = result
    text = log.read_text(errors="replace")
    durable = int(text.rsplit("Durable to block ", 1)[-1].split(".")[0]) if "Durable to block " in text else 0
    # copied before anything opens the datadir
    reopened = Datadir(scenario, "killed-reopened-by-release", copy_of=raw)
    # An interrupted offline import is refused at start, by design (B-1145), until an import finishes it; the release
    # and the candidate must answer alike, refused or not. accept-incomplete opens it all the same, to read it.
    accept = "fukuii.state.import.accept-incomplete = true"

    def refuses(build, where):
        try:
            with where.node(build):
                return False
        except Failed as failure:
            check("did not finish" in str(failure), str(failure))
            return True

    def read(build, where):
        with where.node(build, extra=accept) as node:
            return read_chain_answers(node, genesis)

    # the candidate alone on the raw copy
    candidate_refused = refuses(new, raw)
    interrupted = read(new, raw)
    # the other order
    release_refused = refuses(old, reopened)
    check(release_refused == candidate_refused, "a start after the kill is refused by one build only")
    by_release = read(old, reopened)
    same(by_release, interrupted, f"{scenario.name}: the killed datadir read by both builds")
    same(by_release, read(new, reopened), f"{scenario.name}: reopened by the release, then read by the candidate")
    head = interrupted["head"]
    check(0 < head < top, f"the kill landed nowhere: head {head} of {top}")
    check(head >= durable, f"head {head} is below the block said durable, {durable}")
    good, total, _ = state_reads(interrupted, head)
    check(good == total, f"after the kill the candidate answers {good} of {total} state reads at head {head}")

    alone = Datadir(scenario, "candidate-only-for-kill")
    alone.imports(new, whole)
    with alone.node(new) as node:
        fresh = read_chain_answers(node, genesis)
    for where, what in ((raw, "the raw copy"), (reopened, "the copy the release reopened")):
        where.imports(new, whole)
        with where.node(new) as node:
            finished = read_chain_answers(node, genesis)
        unanswered = same_chain(finished, fresh, scenario.mode, f"{scenario.name}: {what}, finished")
    report[f"{scenario.name} kill -9{'' if buffered else ' (writing through)'}"] = (
        f"the log had grown {grew} bytes within {since:.0f} ms before SIGKILL"
        f"{', its flush not yet reported' if buffered else ''}; head {head} of {top} (durable {durable}); a start is "
        f"{'refused by both builds until the import is finished' if candidate_refused else 'accepted by both builds'}; "
        f"the candidate opens the raw copy and finishes to {finished['head']} with the candidate-only state root, "
        f"as on the copy the release reopened ({unanswered})"
    )


def killed_writing_through(scenario, old, new, report):
    """As a node that follows the chain writes: no write-back buffer, every write goes to the database as it is made."""
    killed(scenario, old, new, report, buffered=False)


def reorg(scenario, old, new, report):
    """A reorganisation the candidate makes below the head the release wrote: it needs the release's undo records.
    fixtures/etc/side.rlp.gz leaves the chain at block FORK and is heavier than the release's head."""
    blocks = scenario.family.chain()
    genesis = scenario.family.genesis_addresses
    at = SPLITS[scenario.family.name][0]
    side = read_chain(scenario.family.fixtures / "side.rlp.gz")
    side_file = write_chain(side, min(side), max(side), scenario.work / "side.rlp")
    fork = min(side) - 1
    check(fork < at < max(side), f"the side branch {fork + 1}..{max(side)} does not fork below the head {at}")

    datadir = Datadir(scenario, "reorganised")
    datadir.imports(old, write_chain(blocks, 1, at, scenario.work / "prefix.rlp"))
    with datadir.node(old) as node:
        before = read_chain_answers(node, genesis, [fork])
    mutate("before-reorg", new, datadir)
    # The node's own import at start (hive's loader) takes a side branch by its fork choice; `import` refuses forks.
    load = [f"-Dfukuii.import-chain-file={side_file}"]
    with datadir.node(new, properties=load) as node:
        deadline = time.monotonic() + 120
        while int(node.rpc("eth_blockNumber"), 16) < max(side):
            check(time.monotonic() < deadline, f"the candidate did not reorganise to the side branch: {tail(node.log)}")
            time.sleep(0.5)
        # accounts that only the replaced blocks touched are asked for all the same
        touched = sorted({key.split()[1] for key in before["state"]})
        after = read_chain_answers(node, genesis, sorted(history(before)), touched)
        log = node.log.read_text(errors="replace")
    depth = re.findall(r"reorganised to a heavier branch of (\d+) block", log)
    check(depth, f"the log names no reorganisation: see {node.log}")
    kept(before, after, scenario.mode, f"{scenario.name}: below the fork", up_to=fork)

    alone = Datadir(scenario, "candidate-only")
    alone.imports(new, write_chain(blocks, 1, fork, scenario.work / "to-fork.rlp"))
    alone.imports(new, side_file)
    with alone.node(new) as node:
        fresh = read_chain_answers(node, genesis, sorted(history(before)), touched)
    unanswered = same_chain(after, fresh, scenario.mode, f"{scenario.name}: reorganised and candidate-only")
    report[scenario.name] = (
        f"{old.name}'s head {at}, side branch from block {fork} to {max(side)}: the candidate moves {at - fork} blocks "
        f"back with the release's undo records and ends with the candidate-only state root ({unanswered})"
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


FORK, SIDE_BLOCKS = 600, 70


def make_etc_side(old, work):
    """The side branch: the release imports the chain to FORK and mines on it, with other transactions."""
    scenario = Scenario(work / "make-side", "etc", "archive")
    blocks = scenario.family.chain()
    datadir = Datadir(scenario, "side")
    datadir.imports(old, write_chain(blocks, 1, FORK, scenario.work / "prefix.rlp"))
    contracts = json.loads((scenario.family.fixtures / "accounts.json").read_text())
    extra = f'fukuii.mining.mining-enabled = true\nfukuii.mining.coinbase = "{"0x" + "d0" * 20}"\n'
    with datadir.node(old, extra=extra) as node:
        account = node.rpc("personal_importRawKey", TEST_KEY, PASSPHRASE)
        height, count = FORK, 0
        while height < FORK + SIDE_BLOCKS:
            if count % 2:
                to = next(a for a in contracts[count % len(contracts) :] + contracts if a != account.lower())
                tx = {"from": account, "to": to, "data": f"0x{count % 16:064x}{count + 5000:064x}", "gas": hex(100000)}
            else:
                tx = {"from": account, "to": f"0x{0x1000 + count % 64:040x}", "value": hex(7 * 10**14 + count)}
            node.rpc("personal_sendTransaction", tx, PASSPHRASE)
            height = min(height + 7, FORK + SIDE_BLOCKS)
            mine_to(node, height, True)
            count += 1
    exported = scenario.work / "side.rlp.gz"
    datadir.cli(old, "export", str(exported), str(FORK + 1), str(FORK + SIDE_BLOCKS))
    mined = read_chain(exported)
    sealed = reseal(mined, keccak256(rlp_items(blocks[FORK])[0]))
    data = b"".join(sealed[n] for n in sorted(sealed))
    (scenario.family.fixtures / "side.rlp.gz").write_bytes(gzip.compress(data, mtime=0))
    note(f"side branch {FORK + 1}..{FORK + SIDE_BLOCKS}: {scenario.family.fixtures / 'side.rlp.gz'}")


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

WAY_BACK = "way back "

SCENARIOS = {
    "eth-basic": (upgrade, "eth", "basic"),
    "eth-archive": (upgrade, "eth", "archive"),
    "etc-basic": (upgrade, "etc", "basic"),
    "etc-archive": (upgrade, "etc", "archive"),
    "eth-basic-kill": (killed, "eth", "basic"),
    "etc-basic-kill": (killed, "etc", "basic"),
    "etc-archive-kill": (killed, "etc", "archive"),
    "etc-basic-kill-writing": (killed_writing_through, "etc", "basic"),
    "etc-basic-reorg": (reorg, "etc", "basic"),
    "etc-archive-reorg": (reorg, "etc", "archive"),
    "etc-checkpoint": (checkpoint, "etc", "basic"),
}


def summary(report, failures, seconds, old, new):
    lines = [f"Upgrade test, {seconds:.0f} s: fukuii {old.version} -> {new.version} {new.commit}".rstrip()]
    way = {k.removeprefix(WAY_BACK): v for k, v in report.items() if k.startswith(WAY_BACK)}
    lines.append("Way back (the release on the candidate's datadir):")
    lines += [f"  {name}: {line}" for name, line in way.items()] or ["  not run"]
    lines.append("Upgrade:")
    lines += [f"  {name}: {line}" for name, line in report.items() if not name.startswith(WAY_BACK)]
    lines += [f"  FAILED {name}: {line}" for name, line in failures.items()]
    lines.append(f"RESULT: {'FAIL' if failures else 'PASS'}")
    return "\n".join(lines)


def main():
    global MUTATE
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=["run", "make-etc-chain", "make-etc-side"])
    parser.add_argument("--old", required=True, help="the unpacked release")
    parser.add_argument("--new", help="the candidate's distribution")
    parser.add_argument("--new-commit", default="", help="the commit the candidate must say it was built from")
    parser.add_argument("--work", required=True, help="a directory for the datadirs and logs")
    parser.add_argument("--only", action="append", choices=sorted(SCENARIOS), help="one scenario (repeatable)")
    parser.add_argument(
        "--fail-on-refused-way-back",
        action=argparse.BooleanOptionalAction,
        default=True,
        help="whether a release that refuses the candidate's datadir fails the run (default: it does)",
    )
    parser.add_argument("--mutate", choices=sorted(MUTATIONS), help="damage a datadir, to see the test fail")
    args = parser.parse_args()
    MUTATE = args.mutate
    old = Build("release", args.old)
    pinned = json.loads((HERE / "release.json").read_text())["version"]
    check(old.version == pinned, f"--old is {old.version}; release.json pins {pinned}")
    work = pathlib.Path(args.work).resolve()
    (work / "tmp").mkdir(parents=True, exist_ok=True)
    os.environ["TMPDIR"] = str(work / "tmp")
    if args.command == "make-etc-chain":
        make_etc_chain(old, work)
        return 0
    if args.command == "make-etc-side":
        make_etc_side(old, work)
        return 0
    check(args.new, "--new is needed")
    new = Build("candidate", args.new)
    check(new.version != old.version, f"--new is {new.version}, the release itself")
    new.commit = args.new_commit[:8]
    report, failures, started = {}, {}, time.monotonic()
    for name in args.only or SCENARIOS:
        test, family, mode = SCENARIOS[name]
        try:
            test(Scenario(work / name, family, mode), old, new, report)
        except Exception as failure:  # a surprise in one scenario must not hide the others
            failures[name] = f"{type(failure).__name__}: {failure}" if not isinstance(failure, Failed) else str(failure)
            note(f"FAILED {name}: {failure}")
    for name, line in report.items():
        if name.startswith(WAY_BACK) and (
            line.startswith("DAMAGED") or (line.startswith("REFUSED") and args.fail_on_refused_way_back)
        ):
            failures[name] = line.split("\n")[0]
    text = summary(report, failures, time.monotonic() - started, old, new)
    print("\n" + text)
    if "GITHUB_STEP_SUMMARY" in os.environ:
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as out:
            out.write(f"```\n{text}\n```\n")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
