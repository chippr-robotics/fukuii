"""Prepares the ML-DSA corpora for fukuii's precompile tests (see src/test/resources/elysium/README.md).

Usage: python3 -I prep.py <upstream dir> <resources dir> <cases dir>

The upstream dir holds, at the revisions the README pins:
  wycheproof-{44,65,87}.json   C2SP/wycheproof testvectors_v1/mldsa_<set>_verify_test.json
  acvp-sigVer.json, acvp-sigGen.json   ACVP-Server ML-DSA-<mode>-FIPS204/internalProjection.json
  eip8355.json                 ethereum/EIPs assets/eip-8355/test-vectors.json

Writes the test resources, and cases-<set>.json (the flattened input of main.go) to the cases dir.
"""
import json
import pathlib
import shutil
import sys

up, res, cases_dir = (pathlib.Path(p) for p in sys.argv[1:4])
for d in ("wycheproof", "acvp", "eip-8355"):
    (res / d).mkdir(parents=True, exist_ok=True)


def dump(path, value):
    path.write_text(json.dumps(value, indent=2) + "\n")


acvp = {mode: json.loads((up / f"acvp-{mode}.json").read_text()) for mode in ("sigVer", "sigGen")}
eip = json.loads((up / "eip8355.json").read_text())

for pset in ("44", "65", "87"):
    name = f"mldsa_{pset}_verify_test"
    shutil.copyfile(up / f"wycheproof-{pset}.json", res / "wycheproof" / f"{name}.json")
    out = []
    for g in json.loads((up / f"wycheproof-{pset}.json").read_text())["testGroups"]:
        for t in g["tests"]:
            out.append(dict(source="wycheproof", id=f"{name} tcId {t['tcId']}", comment=t["comment"],
                            pk=g["publicKey"], sig=t["sig"], msg=t["msg"], ctx=t.get("ctx", ""),
                            label=t["result"] == "valid"))
    for mode, projection in acvp.items():
        groups = [g for g in projection["testGroups"]
                  if g["parameterSet"] == f"ML-DSA-{pset}" and g["signatureInterface"] == "external"
                  and g["preHash"] == "pure"]
        groups = [{**g, "tests": [{k: v for k, v in t.items() if k != "sk"} for t in g["tests"]]} for g in groups]
        dump(res / "acvp" / f"ML-DSA-{mode}-FIPS204-{pset}-pure.json", {**projection, "testGroups": groups})
        for g in groups:
            for t in g["tests"]:
                out.append(dict(source=f"acvp-{mode}", id=f"tg {g['tgId']} tc {t['tcId']}",
                                comment=t.get("reason", "sigGen output"), pk=t["pk"], sig=t["signature"],
                                msg=t["message"], ctx=t.get("context", ""), label=t.get("testPassed", True)))
    for o in out:
        for k in ("pk", "sig", "msg", "ctx"):
            o[k] = o[k].lower()
    (cases_dir / f"cases-{pset}.json").write_text(json.dumps(out))
    # The short-input entry names no parameter set; its Gas (6500) is VERIFY_MLDSA44's base.
    dump(res / "eip-8355" / f"test-vectors-mldsa{pset}.json",
         [v for v in eip if f"mldsa_{pset}_" in v["Name"] or v["Name"].startswith("input shorter")])
    print(pset, len(out))
