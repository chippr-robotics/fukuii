#!/usr/bin/env python3
"""A minimal consensus client for the ETH probe node (spec 037 S5, T030, research R8).

Every `--interval` seconds it asks the node to build a block and makes it the head, over the Engine API with a JWT:

  engine_forkchoiceUpdated(head, payloadAttributes) -> payloadId
  engine_getPayload(payloadId)                       -> executionPayload, blobsBundle, executionRequests
  engine_newPayload(payload, blob hashes, beacon root, requests)
  engine_forkchoiceUpdated(new head)

Versions follow the genesis: a genesis with `slotNumber` (Amsterdam, EIP-7843) uses forkchoiceUpdatedV4 (with
`slotNumber` in the attributes), getPayloadV6 and newPayloadV5; otherwise Osaka's V3, V5 and V4. The blob versioned
hashes are computed from the built block's commitments, so a block that carries the fuzzer's blob transactions is
accepted. When a status is not VALID, or the head moved under it (the fuzzer has the JWT too), it re-reads the latest
block and goes on from there; it stops only on --blocks, a signal, or --max-errors consecutive failures.

    cl_driver.py --rpc http://127.0.0.1:18545 --engine http://127.0.0.1:18551 --jwt-secret jwt.hex [--blocks N]
"""

from __future__ import annotations

import argparse
import hashlib
import signal
import sys
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))
import exposure  # noqa: E402  (jwt, read_jwt_secret)
import transport  # noqa: E402

FEE_RECIPIENT = "0x" + "00" * 19 + "fe"


@dataclass(frozen=True)
class Fork:
    name: str
    fcu: str
    get_payload: str
    new_payload: str
    slot_number: bool


AMSTERDAM = Fork("amsterdam", "engine_forkchoiceUpdatedV4", "engine_getPayloadV6", "engine_newPayloadV5", True)
OSAKA = Fork("osaka", "engine_forkchoiceUpdatedV3", "engine_getPayloadV5", "engine_newPayloadV4", False)


class EngineError(Exception):
    pass


def versioned_hash(commitment_hex: str) -> str:
    """EIP-4844 kzg_to_versioned_hash: 0x01 followed by sha256(commitment)[1:]."""
    digest = hashlib.sha256(bytes.fromhex(commitment_hex.removeprefix("0x"))).digest()
    return "0x01" + digest[1:].hex()


def quantity(n: int) -> str:
    return hex(n)


class Driver:
    def __init__(self, rpc: str, engine: str, secret: bytes, timeout: float = 10.0, seed: int = 0) -> None:
        self.rpc, self.engine, self.secret, self.timeout, self.seed = rpc, engine, secret, timeout, seed
        self.fork: Fork | None = None

    def engine_call(self, method: str, params: list[Any]) -> Any:
        token = exposure.jwt(self.secret)  # a fresh iat per call: the node allows 60 s of skew
        reply = transport.http_rpc(self.engine, method, params, self.timeout, {"Authorization": f"Bearer {token}"})
        if not isinstance(reply.body, dict):
            raise EngineError(f"{method}: {reply.error or reply.status}")
        if "error" in reply.body:
            raise EngineError(f"{method}: {reply.body['error']}")
        return reply.body.get("result")

    def block(self, tag: str) -> dict[str, Any]:
        reply = transport.http_rpc(self.rpc, "eth_getBlockByNumber", [tag, False], self.timeout)
        if not (isinstance(reply.body, dict) and isinstance(reply.body.get("result"), dict)):
            raise EngineError(f"eth_getBlockByNumber({tag}): {reply.error or reply.body}")
        return reply.body["result"]

    def detect(self, expect_genesis: str | None = None) -> Fork:
        genesis = self.block("0x0")
        if expect_genesis and genesis["hash"].lower() != expect_genesis.lower():
            raise EngineError(f"genesis {genesis['hash']} is not the expected {expect_genesis}")
        self.fork = AMSTERDAM if "slotNumber" in genesis else OSAKA
        return self.fork

    def attributes(self, parent: dict[str, Any]) -> dict[str, Any]:
        number = int(parent["number"], 16) + 1
        attrs: dict[str, Any] = {
            "timestamp": quantity(max(int(time.time()), int(parent["timestamp"], 16) + 1)),
            # deterministic per seed and height, so a run can be replayed
            "prevRandao": "0x" + hashlib.sha256(f"randao/{self.seed}/{number}".encode()).hexdigest(),
            "suggestedFeeRecipient": FEE_RECIPIENT,
            "withdrawals": [],
            "parentBeaconBlockRoot": "0x" + hashlib.sha256(f"beacon/{self.seed}/{number}".encode()).hexdigest(),
        }
        if self.fork is not None and self.fork.slot_number:
            attrs["slotNumber"] = quantity(int(parent.get("slotNumber", "0x0"), 16) + 1)
            # PayloadAttributesV4 has both fields; go-ethereum answers -38003 without the target (here: B-1213)
            attrs["targetGasLimit"] = parent["gasLimit"]
        return attrs

    def step(self) -> str:
        """Build one block on the latest head and make it the head. Returns its hash."""
        assert self.fork is not None, "detect() first"
        parent = self.block("latest")
        head = parent["hash"]
        state = {"headBlockHash": head, "safeBlockHash": head, "finalizedBlockHash": head}
        attrs = self.attributes(parent)
        built = self.engine_call(self.fork.fcu, [state, attrs])
        status = (built or {}).get("payloadStatus", {}).get("status")
        payload_id = (built or {}).get("payloadId")
        if status != "VALID" or not payload_id:
            raise EngineError(f"{self.fork.fcu} with attributes: {status}, payloadId {payload_id}")
        envelope = self.engine_call(self.fork.get_payload, [payload_id])
        payload = envelope["executionPayload"]
        hashes = [versioned_hash(c) for c in (envelope.get("blobsBundle") or {}).get("commitments", [])]
        requests = envelope.get("executionRequests") or []
        verdict = self.engine_call(self.fork.new_payload, [payload, hashes, attrs["parentBeaconBlockRoot"], requests])
        if (verdict or {}).get("status") != "VALID":
            raise EngineError(f"{self.fork.new_payload}: {verdict}")
        new_head = payload["blockHash"]
        moved = self.engine_call(self.fork.fcu, [dict(state, headBlockHash=new_head), None])
        if (moved or {}).get("payloadStatus", {}).get("status") != "VALID":
            raise EngineError(f"{self.fork.fcu} to {new_head}: {moved}")
        return new_head


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--rpc", required=True)
    ap.add_argument("--engine", required=True)
    ap.add_argument("--jwt-secret", type=Path, required=True)
    ap.add_argument("--interval", type=float, default=2.0)
    ap.add_argument("--blocks", type=int, default=0, help="stop after this many blocks (0: until stopped)")
    ap.add_argument("--max-errors", type=int, default=30, help="consecutive failures before giving up")
    ap.add_argument("--expect-genesis")
    ap.add_argument("--seed", type=int, default=0)
    a = ap.parse_args(argv)

    stop = False

    def on_signal(*_: Any) -> None:
        nonlocal stop
        stop = True

    signal.signal(signal.SIGTERM, on_signal)
    signal.signal(signal.SIGINT, on_signal)

    driver = Driver(a.rpc, a.engine, exposure.read_jwt_secret(a.jwt_secret), seed=a.seed)
    fork = driver.detect(a.expect_genesis)
    print(f"cl_driver: {fork.name} ({fork.fcu}, {fork.get_payload}, {fork.new_payload})", flush=True)
    made, errors = 0, 0
    while not stop and (a.blocks == 0 or made < a.blocks):
        started = time.monotonic()
        try:
            head = driver.step()
            made += 1
            errors = 0
            print(f"cl_driver: block {made} {head}", flush=True)
        except (EngineError, KeyError, TypeError, ValueError) as e:
            errors += 1
            print(f"cl_driver: step failed ({errors}/{a.max_errors}): {e}", file=sys.stderr, flush=True)
            if errors >= a.max_errors:
                return 1
        time.sleep(max(0.0, a.interval - (time.monotonic() - started)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
