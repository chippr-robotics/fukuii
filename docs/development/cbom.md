# Cryptography bill of materials (CBOM)

Every fukuii release and nightly pre-release ships one CycloneDX document, `fukuii-sbom-<version>.json`, that is both
its software bill of materials and its cryptography bill of materials (spec 037 S10, B-961):

- the **SBOM** part lists every library the distribution ships, from the resolved build (`sbt makeBom`, sbt-sbom),
  with hashes and licences;
- the **CBOM** part lists every cryptographic algorithm, protocol and key type fukuii uses, as CycloneDX
  `cryptographic-asset` components, each linked to the library that implements it.

The CBOM is the inventory a post-quantum migration starts from: it says which assets a cryptographically relevant
quantum computer breaks (every elliptic-curve and pairing asset: secp256k1 transaction signatures and node identity,
ECIES and ECDH in RLPx and discovery, BN254, BLS12-381, KZG), and which only lose margin (hashes, AES).

## What an entry says

The source is a curated registry, [`security/cbom/crypto-assets.yaml`](https://github.com/chippr-robotics/fukuii/blob/staging/security/cbom/crypto-assets.yaml).
Each entry renders as one component:

| Registry field | CycloneDX |
|----------------|-----------|
| `id` | `bom-ref` `crypto:<id>` |
| `name`, `description` | `name`, `description` |
| `assetType` and its `*Properties` | `cryptoProperties` (primitive, curve, mode, functions, classical and NIST quantum security levels, protocol version, key size) |
| `relatedAssets` | `relatedCryptographicAssets` of a protocol or key |
| `implementedBy` | a `provides` link from that SBOM component in `dependencies`; `jdk` is a `platform` component for the Java runtime's JCA/JSSE providers |
| the scan's use sites, and `sites` | `evidence.occurrences` (file and line) |
| `uses` | property `fukuii:usage` |

To list the assets of a release:

```bash
jq -r '.components[] | select(.type == "cryptographic-asset")
       | [.name, .cryptoProperties.assetType,
          (.cryptoProperties.algorithmProperties.nistQuantumSecurityLevel // "-")] | @tsv' \
   fukuii-sbom-<version>.json
```

and what implements one:

```bash
jq -r '.dependencies[] | select(.provides // [] | index("crypto:secp256k1-ecdsa")) | .ref' fukuii-sbom-<version>.json
```

## Why a curated registry

The CBOM generators that exist (IBM's sonar-cryptography and CBOMkit) analyse Java and Python source, not Scala, and an
inferred inventory would miss the primitives fukuii implements itself (BN254, the BLAKE2b F function, Ethash, the
concatenation KDF, leanSPHINCS). A registry stays exact and reviewable, and a drift check keeps it honest.

## The drift check

`scripts/ci/cbom/crypto_scan.py` finds every place the shipped sources reach a cryptographic API: imports and qualified
references from BouncyCastle (except its byte utilities), `javax.crypto`, `javax.net.ssl`, `java.security`, blst,
c-kzg and Besu's native library; every JCA factory call, `Class.getInstance("ALG")`; `new SecureRandom`; and every file
of the crypto module. `scripts/ci/cbom/check_drift.py` fails when a use is named by no entry's `detect`, or an entry
names a token the sources no longer use. It runs as the `cbom` job of the SAST workflow on every pull request that
touches Scala or the registry.

The scan cannot see a pure-Scala implementation outside the crypto module that imports nothing; the registry names
those by hand (`sites`), and a reviewer has to notice a new one.

When the check fails on a pull request:

1. Run `python3 -I scripts/ci/cbom/crypto_scan.py .` to see every token and its first site.
2. Add the new token to the `detect` of the entry for its algorithm or protocol, or add an entry (an algorithm needs
   its `algorithmProperties`, with security levels; a protocol its `relatedAssets`).
3. A new entry, or a change of security level, is reviewed by the specialist for the area: watchword for quantum
   levels and post-quantum schemes, forge and beacon for consensus primitives, herald for RLPx and discovery, conduit
   for TLS and JWT.

## Rendering

`scripts/ci/cbom/render_cbom.py --sbom target/fukuii-sbom.json --out target/fukuii-sbom.json` merges the registry into
the SBOM `sbt makeBom` wrote and validates the result against the CycloneDX schema of its `specVersion` (vendored under
`scripts/ci/cbom/schema/`); an invalid result, or an `implementedBy` naming a component the SBOM lacks, fails the
release or nightly. Its dependencies are hash-locked in `scripts/ci/cbom/requirements.txt`. `test_cbom.py` is its
self-test; every check in it has a case it must reject.
