"""Compile LeanSphincsOwner.sol into LeanSphincsOwner.json, the artifact `check.py safe-1271` reads (B-992).

    python -I contracts/build.py /path/to/solc

Pinned: solc 0.8.28, the official static Linux build, checked by the sha256 binaries.soliditylang.org lists for it
(linux-amd64/list.json). The JSON records the compiler, its sha256, the settings, the source's sha256 and the bytecode,
so a reader can rebuild and compare; check.py itself needs no compiler.
"""

import json
import subprocess
import sys
from hashlib import sha256
from pathlib import Path

from eth_hash.auto import keccak

SOLC_VERSION = "0.8.28"
SOLC_SHA256 = "9a0fb7e0db2c0641dbae1c5cc645dc686820c83af516226abb1c0a2f76636f25"
SETTINGS = {"optimizer": {"enabled": True, "runs": 200}, "viaIR": True, "evmVersion": "cancun",
            "outputSelection": {"*": {"LeanSphincsOwner": ["abi", "evm.bytecode.object", "evm.deployedBytecode.object", "evm.deployedBytecode.immutableReferences"]}}}
HERE = Path(__file__).resolve().parent
SOURCE = HERE / "LeanSphincsOwner.sol"
OUT = HERE / "LeanSphincsOwner.json"


def main():
    solc = Path(sys.argv[1])
    if sha256(solc.read_bytes()).hexdigest() != SOLC_SHA256:
        sys.exit(f"{solc} is not the pinned solc {SOLC_VERSION} (sha256 {SOLC_SHA256})")
    src = SOURCE.read_text()
    job = {"language": "Solidity", "sources": {"LeanSphincsOwner.sol": {"content": src}}, "settings": SETTINGS}
    res = json.loads(subprocess.run([str(solc), "--standard-json"], input=json.dumps(job), capture_output=True,
                                    text=True, check=True).stdout)
    errors = [e for e in res.get("errors", []) if e["severity"] == "error"]
    for e in res.get("errors", []):
        print(e["formattedMessage"], file=sys.stderr)
    if errors:
        sys.exit("compilation failed")
    c = res["contracts"]["LeanSphincsOwner.sol"]["LeanSphincsOwner"]
    runtime = bytes.fromhex(c["evm"]["deployedBytecode"]["object"])
    OUT.write_text(json.dumps({
        "compiler": SOLC_VERSION, "compiler_sha256": SOLC_SHA256, "settings": SETTINGS,
        "source_sha256": sha256(src.encode()).hexdigest(), "abi": c["abi"],
        "bytecode": "0x" + c["evm"]["bytecode"]["object"], "runtime": "0x" + runtime.hex(),
        "runtime_keccak": "0x" + keccak(runtime).hex(),
        # where the constructor writes keyHash into the runtime code: [[start, length], ...]
        "immutable_offsets": [[r["start"], r["length"]] for refs in c["evm"]["deployedBytecode"]["immutableReferences"].values() for r in refs]},
        indent=1) + "\n")
    print(f"{OUT.name}: {len(runtime):,} bytes of runtime code, keccak {keccak(runtime).hex()[:16]}")


if __name__ == "__main__":
    main()
