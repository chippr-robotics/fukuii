#!/usr/bin/env python3
"""Self-test of scripts/ci/cbom (spec 037 S10, B-961). Every check has a case it must reject.

    python3 -I scripts/ci/cbom/test_cbom.py

Needs scripts/ci/cbom/requirements.txt (ruamel.yaml, jsonschema).
"""

from __future__ import annotations

import json
import shutil
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
sys.path.insert(0, str(HERE))

import check_drift  # noqa: E402
import crypto_scan  # noqa: E402
import registry  # noqa: E402
import render_cbom  # noqa: E402

SOURCE = textwrap.dedent(
    """\
    package x

    import org.bouncycastle.util.encoders.Hex
    import org.bouncycastle.crypto.digests.{
      KeccakDigest,
      SHA256Digest as Sha
    }
    import org.bouncycastle.crypto.params._
    import javax.crypto.{given, Mac}
    // import org.bouncycastle.crypto.engines.AESEngine
    /* import org.bouncycastle.crypto.engines.DESEngine
       /* nested */ still a comment */

    object X:
      val d = java.security.MessageDigest.getInstance("SHA-256")
      val r = new SecureRandom()
      def c(alg: String) = Cipher.getInstance(alg)
      val s = "org.bouncycastle.crypto.engines.RC4Engine"
    """
)

REGISTRY = textwrap.dedent(
    """\
    assets:
      - id: keccak-256
        name: Keccak-256
        description: Keccak-256.
        assetType: algorithm
        algorithmProperties: {primitive: hash, cryptoFunctions: [digest], nistQuantumSecurityLevel: 2}
        implementedBy: [org.bouncycastle:bcprov-jdk18on]
        uses: Hashing.
        detect: [import:org.bouncycastle.crypto.digests.KeccakDigest]
      - id: rest
        name: The rest
        description: Everything else the fixture uses.
        assetType: algorithm
        algorithmProperties: {primitive: other}
        implementedBy: [jdk]
        uses: Tests.
        detect:
          - import:org.bouncycastle.crypto.digests.SHA256Digest
          - import:org.bouncycastle.crypto.params.*
          - import:javax.crypto.Mac
          - import:java.security.MessageDigest
          - jca:MessageDigest:SHA-256
          - jca:SecureRandom:new
          - jca:Cipher:<dynamic>
      - id: proto
        name: A protocol
        description: Uses Keccak.
        assetType: protocol
        protocolProperties: {type: other}
        relatedAssets: [keccak-256]
        implementedBy: [com.example:app]
        uses: Tests.
        detect: []
        sites: [src/main/scala/x/X.scala]
    """
)

SBOM = {
    "bomFormat": "CycloneDX",
    "specVersion": "1.7",
    "version": 1,
    "metadata": {"component": {"type": "library", "bom-ref": "pkg:maven/com.example/app@1", "group": "com.example",
                               "name": "app", "version": "1"}},
    "components": [{"type": "library", "bom-ref": "pkg:maven/org.bouncycastle/bcprov-jdk18on@1.87",
                    "group": "org.bouncycastle", "name": "bcprov-jdk18on", "version": "1.87"}],
    "dependencies": [{"ref": "pkg:maven/org.bouncycastle/bcprov-jdk18on@1.87", "dependsOn": []}],
}


class Fixture(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp())
        src = self.tmp / "src/main/scala/x"
        src.mkdir(parents=True)
        (src / "X.scala").write_text(SOURCE, encoding="utf-8")
        (self.tmp / "security/cbom").mkdir(parents=True)
        shutil.copy(REPO / registry.REGISTRY_SCHEMA, self.tmp / registry.REGISTRY_SCHEMA)
        self.write_registry(REGISTRY)

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp)

    def write_registry(self, text: str) -> None:
        (self.tmp / registry.REGISTRY).write_text(text, encoding="utf-8")


class ScanTest(Fixture):
    def test_tokens(self) -> None:
        tokens = set(crypto_scan.scan(self.tmp))
        self.assertEqual(
            tokens,
            {
                "import:org.bouncycastle.crypto.digests.KeccakDigest",
                "import:org.bouncycastle.crypto.digests.SHA256Digest",
                "import:org.bouncycastle.crypto.params.*",
                "import:javax.crypto.Mac",
                "import:java.security.MessageDigest",
                "jca:MessageDigest:SHA-256",
                "jca:SecureRandom:new",
                "jca:Cipher:<dynamic>",
            },
        )

    def test_lines(self) -> None:
        uses = crypto_scan.scan(self.tmp)
        self.assertEqual(uses["import:org.bouncycastle.crypto.digests.SHA256Digest"].occurrences[0].line, 4)
        self.assertEqual(uses["jca:MessageDigest:SHA-256"].occurrences[0].line, 15)

    def test_crypto_module_files_are_tokens(self) -> None:
        d = self.tmp / crypto_scan.CRYPTO_MODULE / "c"
        d.mkdir(parents=True)
        (d / "Own.scala").write_text("object Own\n", encoding="utf-8")
        self.assertIn(f"source:{crypto_scan.CRYPTO_MODULE}/c/Own.scala", crypto_scan.scan(self.tmp))


class DriftTest(Fixture):
    def test_clean(self) -> None:
        self.assertEqual(check_drift.main(["--repo", str(self.tmp)]), 0)

    def test_rejects_an_unnamed_use(self) -> None:
        self.assertIn("      - jca:SecureRandom:new\n", REGISTRY)
        self.write_registry(REGISTRY.replace("      - jca:SecureRandom:new\n", ""))
        unnamed, stale = check_drift.drift(crypto_scan.scan(self.tmp), registry.load(self.tmp))
        self.assertEqual(set(unnamed), {"jca:SecureRandom:new"})
        self.assertEqual(stale, [])
        self.assertEqual(check_drift.main(["--repo", str(self.tmp)]), 1)

    def test_rejects_a_stale_token(self) -> None:
        self.write_registry(REGISTRY.replace("      - jca:SecureRandom:new\n",
                                            "      - jca:SecureRandom:new\n      - jca:Cipher:DES\n"))
        _, stale = check_drift.drift(crypto_scan.scan(self.tmp), registry.load(self.tmp))
        self.assertEqual(stale, [("jca:Cipher:DES", "rest")])
        self.assertEqual(check_drift.main(["--repo", str(self.tmp)]), 1)

    def test_rejects_a_malformed_registry(self) -> None:
        for bad in (
            REGISTRY.replace("assetType: protocol", "assetType: gadget"),
            REGISTRY.replace("relatedAssets: [keccak-256]", "relatedAssets: [sha-1]"),
            REGISTRY.replace("sites: [src/main/scala/x/X.scala]", "sites: [src/main/scala/x/Gone.scala]"),
            REGISTRY.replace("    detect: []\n    sites: [src/main/scala/x/X.scala]\n", "    detect: []\n"),
            REGISTRY.replace("id: rest", "id: keccak-256"),
        ):
            with self.subTest(bad=bad[:0]):
                self.assertNotEqual(bad, REGISTRY)
                self.write_registry(bad)
                with self.assertRaises(registry.RegistryError):
                    registry.load(self.tmp)
                self.assertEqual(check_drift.main(["--repo", str(self.tmp)]), 2)


class RenderTest(Fixture):
    def render(self) -> dict:
        return render_cbom.render(SBOM, registry.load(self.tmp), crypto_scan.scan(self.tmp))

    def test_valid_cyclonedx(self) -> None:
        bom = self.render()
        self.assertEqual(render_cbom.validate(bom), [])
        crypto = {c["bom-ref"]: c for c in bom["components"] if c["type"] == "cryptographic-asset"}
        self.assertEqual(set(crypto), {"crypto:keccak-256", "crypto:rest", "crypto:proto"})
        self.assertEqual(crypto["crypto:proto"]["cryptoProperties"]["protocolProperties"]["relatedCryptographicAssets"],
                         [{"type": "algorithm", "ref": "crypto:keccak-256"}])
        self.assertEqual(crypto["crypto:keccak-256"]["evidence"]["occurrences"][0]["line"], 4)
        provides = {d["ref"]: d.get("provides") for d in bom["dependencies"]}
        self.assertEqual(provides["pkg:maven/org.bouncycastle/bcprov-jdk18on@1.87"], ["crypto:keccak-256"])
        self.assertEqual(provides[render_cbom.JDK_REF], ["crypto:rest"])
        self.assertEqual(provides["pkg:maven/com.example/app@1"], ["crypto:proto"])

    def test_rejects_invalid_cyclonedx(self) -> None:
        bom = self.render()
        comp = next(c for c in bom["components"] if c["bom-ref"] == "crypto:keccak-256")
        comp["cryptoProperties"]["algorithmProperties"]["primitive"] = "magic"
        self.assertTrue(render_cbom.validate(bom))

    def test_rejects_an_unknown_implementer(self) -> None:
        self.write_registry(REGISTRY.replace("implementedBy: [com.example:app]", "implementedBy: [com.example:gone]"))
        with self.assertRaises(render_cbom.RenderError):
            self.render()

    def test_main_writes_only_valid_output(self) -> None:
        sbom = self.tmp / "sbom.json"
        out = self.tmp / "out.json"
        sbom.write_text(json.dumps(SBOM), encoding="utf-8")
        self.assertEqual(render_cbom.main(["--repo", str(self.tmp), "--sbom", str(sbom), "--out", str(out)]), 0)
        self.assertTrue(out.is_file())
        # Rendering twice is refused: the input must be the SBOM sbt makeBom wrote.
        self.assertEqual(render_cbom.main(["--repo", str(self.tmp), "--sbom", str(out), "--out", str(out)]), 1)


class RepositoryTest(unittest.TestCase):
    def test_registry_is_valid_and_exact(self) -> None:
        assets = registry.load(REPO)
        unnamed, stale = check_drift.drift(crypto_scan.scan(REPO), assets)
        self.assertEqual((sorted(unnamed), stale), ([], []))


if __name__ == "__main__":
    unittest.main(verbosity=1)
