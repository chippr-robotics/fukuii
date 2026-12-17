#!/usr/bin/env python3
"""Merge fukuii's cryptographic asset registry into the build SBOM: one CycloneDX document carrying both (spec 037
S10, B-961; research R17).

    python3 -I scripts/ci/cbom/render_cbom.py --sbom target/fukuii-sbom.json --out target/fukuii-sbom.json

Each registry entry becomes a component of type `cryptographic-asset` (bom-ref `crypto:<id>`) with its
cryptoProperties, the scan's use sites (plus the entry's hand-named `sites`) as evidence occurrences, and its usage
note as the property `fukuii:usage`. Each component in an entry's `implementedBy` gets a `provides` link to it in
`dependencies`; `jdk` becomes a platform component for the Java runtime's JCA/JSSE providers, which the SBOM does not
list. A protocol's or key's `relatedAssets` become its relatedCryptographicAssets. The result is validated against the
CycloneDX schema of the SBOM's own specVersion (vendored under scripts/ci/cbom/schema/) and written only when valid.

Exit 0 written; 1 the result is not valid CycloneDX or names a component the SBOM lacks; 2 the registry is malformed.
"""

from __future__ import annotations

import argparse
import copy
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import crypto_scan  # noqa: E402
import registry  # noqa: E402

SCHEMA_DIR = Path(__file__).resolve().parent / "schema"
JDK_REF = "platform:java-se"
CRYPTO_PREFIX = "crypto:"
# relatedCryptographicAssets[].type: the kind of the asset referred to.
KIND = {"algorithm": "algorithm", "protocol": "protocol", "related-crypto-material": "relatedCryptoMaterial"}


class RenderError(Exception):
    pass


def _component_refs(sbom: dict) -> dict[str, str]:
    """group:name → bom-ref for every component of the SBOM, the root (metadata.component) included."""
    out = {}
    comps = list(sbom.get("components", []))
    root = sbom.get("metadata", {}).get("component")
    if root:
        comps.append(root)
    for c in comps:
        key = f"{c.get('group', '')}:{c['name']}" if c.get("group") else c["name"]
        out[key] = c["bom-ref"]
    return out


def _crypto_properties(asset: dict, kinds: dict[str, str]) -> dict:
    props: dict = {"assetType": asset["assetType"]}
    related = [{"type": kinds[r], "ref": CRYPTO_PREFIX + r} for r in asset.get("relatedAssets", [])]
    if asset["assetType"] == "algorithm":
        props["algorithmProperties"] = copy.deepcopy(asset["algorithmProperties"])
    elif asset["assetType"] == "protocol":
        p = copy.deepcopy(asset["protocolProperties"])
        if related:
            p["relatedCryptographicAssets"] = related
        props["protocolProperties"] = p
    else:
        p = copy.deepcopy(asset["relatedCryptoMaterialProperties"])
        if related:
            p["relatedCryptographicAssets"] = related
        props["relatedCryptoMaterialProperties"] = p
    if "oid" in asset:
        props["oid"] = asset["oid"]
    return props


def render(sbom: dict, assets: list[dict], uses: dict[str, crypto_scan.Use]) -> dict:
    bom = copy.deepcopy(sbom)
    refs = _component_refs(bom)
    problems = []

    needs_jdk = any("jdk" in a["implementedBy"] for a in assets)
    if needs_jdk and JDK_REF not in {c["bom-ref"] for c in bom.get("components", [])}:
        bom.setdefault("components", []).append(
            {
                "type": "platform",
                "bom-ref": JDK_REF,
                "name": "Java SE platform",
                "description": (
                    "The Java runtime's JCA and JSSE providers (SunJCE, SunEC, SunJSSE). The release images run "
                    "Eclipse Temurin 25; a distribution runs on the JDK its operator installs."
                ),
            }
        )
        refs["jdk"] = JDK_REF

    kinds = {a["id"]: KIND[a["assetType"]] for a in assets}
    provides: dict[str, list[str]] = {}
    for a in assets:
        ref = CRYPTO_PREFIX + a["id"]
        occurrences = []
        seen = set()
        for token in a["detect"]:
            for o in uses.get(token, crypto_scan.Use(token)).occurrences:
                if (o.path, o.line) not in seen:
                    seen.add((o.path, o.line))
                    occurrences.append({"location": o.path, "line": o.line, "symbol": token})
        for site in a.get("sites", []):
            if not any(o["location"] == site for o in occurrences):
                occurrences.append({"location": site})
        occurrences.sort(key=lambda o: (o["location"], o.get("line", 0)))
        comp = {
            "type": "cryptographic-asset",
            "bom-ref": ref,
            "name": a["name"],
            "description": " ".join(a["description"].split()),
            "cryptoProperties": _crypto_properties(a, kinds),
            "properties": [{"name": "fukuii:usage", "value": " ".join(a["uses"].split())}],
        }
        if occurrences:
            comp["evidence"] = {"occurrences": occurrences}
        bom.setdefault("components", []).append(comp)
        for impl in a["implementedBy"]:
            if impl not in refs:
                problems.append(f"{a['id']}: implementedBy {impl} is not a component of the SBOM")
                continue
            provides.setdefault(refs[impl], []).append(ref)

    deps = bom.setdefault("dependencies", [])
    by_ref = {d["ref"]: d for d in deps}
    for provider, provided in provides.items():
        d = by_ref.get(provider)
        if d is None:
            d = {"ref": provider}
            deps.append(d)
            by_ref[provider] = d
        d["provides"] = sorted(set(d.get("provides", [])) | set(provided))

    if problems:
        raise RenderError("\n".join(problems))
    return bom


def validate(bom: dict) -> list[str]:
    from jsonschema import Draft7Validator
    from referencing import Registry, Resource

    spec = bom.get("specVersion")
    main = SCHEMA_DIR / f"bom-{spec}.schema.json"
    if not main.is_file():
        return [f"no vendored CycloneDX schema for specVersion {spec!r} under {SCHEMA_DIR}"]
    resources = []
    for f in SCHEMA_DIR.glob("*.schema.json"):
        doc = json.loads(f.read_text(encoding="utf-8"))
        res = Resource.from_contents(doc)
        resources.append((doc["$id"], res))
        resources.append((f.name, res))
    reg = Registry().with_resources(resources)
    schema = json.loads(main.read_text(encoding="utf-8"))
    v = Draft7Validator(schema, registry=reg)
    return [
        f"{'/'.join(str(p) for p in e.absolute_path) or '(root)'}: {e.message[:300]}"
        for e in sorted(v.iter_errors(bom), key=lambda e: list(map(str, e.absolute_path)))
    ]


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--sbom", required=True, help="the SBOM sbt makeBom wrote")
    ap.add_argument("--out", required=True, help="where to write the merged SBOM + CBOM (may be --sbom)")
    ap.add_argument("--repo", default=".")
    ap.add_argument("--registry", default=registry.REGISTRY)
    a = ap.parse_args(argv)
    repo = Path(a.repo)

    try:
        assets = registry.load(repo, a.registry)
    except registry.RegistryError as e:
        print(f"::error title=CBOM registry::{a.registry} is malformed")
        print(e)
        return 2

    sbom = json.loads(Path(a.sbom).read_text(encoding="utf-8"))
    if any(c.get("type") == "cryptographic-asset" for c in sbom.get("components", [])):
        print(f"::error title=CBOM::{a.sbom} already has cryptographic assets; render from the SBOM sbt makeBom wrote")
        return 1
    try:
        bom = render(sbom, assets, crypto_scan.scan(repo))
    except RenderError as e:
        print("::error title=CBOM::the registry names components the SBOM does not have")
        print(e)
        return 1
    errors = validate(bom)
    if errors:
        print(f"::error title=CBOM::the merged BOM is not valid CycloneDX {bom.get('specVersion')}")
        print("\n".join(errors[:50]))
        return 1
    Path(a.out).write_text(json.dumps(bom, indent=2) + "\n", encoding="utf-8")
    n = sum(1 for c in bom["components"] if c["type"] == "cryptographic-asset")
    print(f"CBOM: {n} cryptographic assets merged into {a.out} (CycloneDX {bom['specVersion']}, valid).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
