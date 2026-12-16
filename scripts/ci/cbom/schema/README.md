# Vendored CycloneDX JSON schemas

`render_cbom.py` validates the merged SBOM + CBOM against these, offline. They are unmodified copies of
<https://github.com/CycloneDX/specification/tree/master/schema> (Apache License 2.0, © OWASP Foundation), fetched
2026-12-16: `bom-1.7.schema.json` and the three schemas it references (`spdx.schema.json`, `jsf-0.82.schema.json`,
`cryptography-defs.schema.json`).

When sbt-sbom moves the SBOM to a new `specVersion`, add that version's `bom-<v>.schema.json` (and any schema it
references) here; `render_cbom.py` picks the file by the SBOM's `specVersion` and fails when it has none.
