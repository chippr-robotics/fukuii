"""Load and check security/cbom/crypto-assets.yaml (spec 037 S10, B-961). Shared by check_drift.py and render_cbom.py.

Needs ruamel.yaml and jsonschema (scripts/ci/cbom/requirements.txt).
"""

from __future__ import annotations

import json
from pathlib import Path

REGISTRY = "security/cbom/crypto-assets.yaml"
REGISTRY_SCHEMA = "security/cbom/crypto-assets.schema.json"


class RegistryError(Exception):
    pass


def load(repo: Path, registry: str = REGISTRY) -> list[dict]:
    """The registry's assets, checked against its schema and for internal consistency. Raises RegistryError with every
    problem found."""
    from jsonschema import Draft7Validator
    from ruamel.yaml import YAML

    data = YAML(typ="safe").load((repo / registry).read_text(encoding="utf-8"))
    schema = json.loads((repo / REGISTRY_SCHEMA).read_text(encoding="utf-8"))
    problems = [
        f"{'/'.join(str(p) for p in e.absolute_path) or '(root)'}: {e.message}"
        for e in sorted(Draft7Validator(schema).iter_errors(data), key=lambda e: list(map(str, e.absolute_path)))
    ]
    if problems:
        raise RegistryError("\n".join(problems))

    assets = data["assets"]
    ids = [a["id"] for a in assets]
    seen: set[str] = set()
    for i in ids:
        if i in seen:
            problems.append(f"duplicate id {i}")
        seen.add(i)
    for a in assets:
        for ref in a.get("relatedAssets", []):
            if ref not in seen:
                problems.append(f"{a['id']}: relatedAssets names {ref}, which is not an entry")
            if ref == a["id"]:
                problems.append(f"{a['id']}: relatedAssets names itself")
        for site in a.get("sites", []):
            if not (repo / site).is_file():
                problems.append(f"{a['id']}: site {site} does not exist")
        if len(set(a["detect"])) != len(a["detect"]):
            problems.append(f"{a['id']}: a detect token is listed twice")
    if problems:
        raise RegistryError("\n".join(problems))
    return assets
