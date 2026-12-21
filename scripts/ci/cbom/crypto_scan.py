"""Find every place fukuii's main sources reach a cryptographic API (spec 037 S10, B-961).

Shared by check_drift.py (every use must be named by an entry of security/cbom/crypto-assets.yaml) and
render_cbom.py (the uses become each asset's evidence occurrences in the CBOM).

A use is a token plus the places it occurs:

  import:<fully qualified name>   an import, or an inline qualified reference, from a cryptographic package:
                                  BouncyCastle (not org.bouncycastle.util, whose Hex, Arrays, Pack and
                                  BigIntegers are byte utilities), javax.crypto, javax.net.ssl, java.security,
                                  supranational.blst, ethereum.ckzg4844, org.hyperledger.besu.nativelib
  jca:<Class>:<algorithm>         a JCA factory call, Class.getInstance("ALG"); <dynamic> when the argument is
                                  not a string literal. `new SecureRandom` is jca:SecureRandom:new
  source:<path>                   a main source file of the crypto module: fukuii's own implementations (Keccak
                                  and SHA wrappers, ECDSA recovery, ECIES, BN128, leanSPHINCS) live there, and a
                                  new file there is a new primitive until an entry says otherwise

Not found by the scan: pure-Scala implementations outside the crypto module that import nothing (the BLAKE2b F
function, Ethash's hashimoto). The registry names those by hand; the drift check cannot see a new one.

Standard library only, so the check runs before any dependency is installed.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from pathlib import Path

# Main (shipped) source roots, relative to the repository root.
MAIN_ROOTS = (
    "src/main/scala",
    "modules/crypto/src/main/scala",
    "modules/bytes/src/main/scala",
    "modules/rlp/src/main/scala",
    "modules/scalanet/src/main/scala",
    "modules/scalanet-discovery/src/main/scala",
)
CRYPTO_MODULE = "modules/crypto/src/main/scala"

CRYPTO_PACKAGES = (
    "org.bouncycastle.",
    "javax.crypto.",
    "javax.net.ssl.",
    "java.security.",
    "supranational.blst.",
    "ethereum.ckzg4844.",
    "org.hyperledger.besu.nativelib.",
)
NOT_CRYPTO = ("org.bouncycastle.util.",)

JCA_CLASSES = (
    "MessageDigest",
    "Cipher",
    "Mac",
    "KeyFactory",
    "KeyPairGenerator",
    "Signature",
    "SecretKeyFactory",
    "KeyAgreement",
    "KeyGenerator",
    "SSLContext",
    "TrustManagerFactory",
    "KeyManagerFactory",
    "KeyStore",
    "SecureRandom",
    "CertificateFactory",
    "AlgorithmParameters",
)

_IMPORT = re.compile(r"^\s*import\s+(.+)$")
_JCA = re.compile(r"\b(" + "|".join(JCA_CLASSES) + r")\s*\.\s*getInstance(?:Strong)?\s*\(\s*([^)]*)\)")
_NEW_SECURE_RANDOM = re.compile(r"\bnew\s+(?:java\.security\.)?SecureRandom\b")
_QUALIFIED = re.compile(r"\b((?:org\.bouncycastle|javax\.crypto|javax\.net\.ssl|java\.security|supranational\.blst"
                        r"|ethereum\.ckzg4844|org\.hyperledger\.besu\.nativelib)(?:\.[A-Za-z_]\w*)+)")
_STRING = re.compile(r'"(?:[^"\\]|\\.)*"')


@dataclass(frozen=True)
class Occurrence:
    path: str
    line: int


@dataclass
class Use:
    token: str
    occurrences: list[Occurrence] = field(default_factory=list)


def _strip_comments(text: str) -> list[str]:
    """The source's lines with comments blanked out (line numbers kept). Strings are kept: JCA algorithm names are
    string literals."""
    out, i, n = [], 0, len(text)
    buf = []
    depth = 0
    in_str = False
    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if depth:
            if c == "/" and nxt == "*":
                depth += 1
                i += 2
                continue
            if c == "*" and nxt == "/":
                depth -= 1
                i += 2
                continue
            buf.append("\n" if c == "\n" else " ")
            i += 1
            continue
        if in_str:
            buf.append(c)
            if c == "\\" and nxt:
                buf.append(nxt)
                i += 2
                continue
            if c == '"' or c == "\n":
                in_str = False
            i += 1
            continue
        if c == '"':
            in_str = True
            buf.append(c)
            i += 1
            continue
        if c == "/" and nxt == "/":
            while i < n and text[i] != "\n":
                i += 1
            continue
        if c == "/" and nxt == "*":
            depth = 1
            i += 2
            continue
        buf.append(c)
        i += 1
    out = "".join(buf).split("\n")
    return out


def _import_names(clause: str) -> list[str]:
    """`a.b.{C, D as E, given}` → [a.b.C, a.b.D]; `a.b.C` → [a.b.C]; `a.b.*` / `a.b._` → [a.b.*]."""
    clause = clause.strip().rstrip(";")
    names = []
    for part in _split_top(clause):
        part = part.strip()
        if "{" in part:
            prefix, _, rest = part.partition("{")
            for sel in rest.rstrip("}").split(","):
                sel = sel.strip()
                if not sel or sel == "given":
                    continue
                sel = re.split(r"\s+as\s+|\s*=>\s*", sel)[0].strip()
                sel = "*" if sel in ("_", "*") else sel
                names.append(prefix + sel)
        else:
            part = re.split(r"\s+as\s+", part)[0].strip()
            if part.endswith("._"):
                part = part[:-1] + "*"
            names.append(part)
    return names


def _split_top(s: str) -> list[str]:
    parts, depth, cur = [], 0, []
    for ch in s:
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
        if ch == "," and depth == 0:
            parts.append("".join(cur))
            cur = []
        else:
            cur.append(ch)
    parts.append("".join(cur))
    return parts


def _is_crypto(name: str) -> bool:
    return name.startswith(CRYPTO_PACKAGES) and not name.startswith(NOT_CRYPTO)


def scan_file(path: Path, rel: str) -> dict[str, list[Occurrence]]:
    found: dict[str, list[Occurrence]] = {}

    def add(token: str, line: int) -> None:
        occ = Occurrence(rel, line)
        lst = found.setdefault(token, [])
        if occ not in lst:
            lst.append(occ)

    lines = _strip_comments(path.read_text(encoding="utf-8"))
    i = 0
    while i < len(lines):
        line = lines[i]
        lineno = i + 1
        m = _IMPORT.match(line)
        if m:
            clause = m.group(1)
            # A selector list may span lines.
            while clause.count("{") > clause.count("}") and i + 1 < len(lines):
                i += 1
                clause += " " + lines[i].strip()
            for name in _import_names(clause):
                if _is_crypto(name):
                    add("import:" + name, lineno)
            i += 1
            continue
        for jm in _JCA.finditer(line):
            arg = jm.group(2).strip()
            lit = _STRING.fullmatch(arg)
            alg = arg[1:-1] if lit else "<dynamic>"
            add(f"jca:{jm.group(1)}:{alg}", lineno)
        if _NEW_SECURE_RANDOM.search(line):
            add("jca:SecureRandom:new", lineno)
        code = _STRING.sub('""', line)
        for qm in _QUALIFIED.finditer(code):
            name = qm.group(1)
            if _is_crypto(name):
                # Keep the class (first capitalised segment), not a member path after it.
                segs = name.split(".")
                for k, seg in enumerate(segs):
                    if seg[:1].isupper():
                        name = ".".join(segs[: k + 1])
                        break
                add("import:" + name, lineno)
        i += 1
    return found


def scan(repo: Path) -> dict[str, Use]:
    uses: dict[str, Use] = {}
    for root in MAIN_ROOTS:
        base = repo / root
        if not base.is_dir():
            continue
        for path in sorted(base.rglob("*.scala")):
            rel = path.relative_to(repo).as_posix()
            per_file = scan_file(path, rel)
            if root == CRYPTO_MODULE:
                per_file.setdefault("source:" + rel, []).append(Occurrence(rel, 1))
            for token, occs in per_file.items():
                uses.setdefault(token, Use(token)).occurrences.extend(occs)
    return uses


if __name__ == "__main__":
    import sys

    repo = Path(sys.argv[1] if len(sys.argv) > 1 else ".")
    for token, use in sorted(scan(repo).items()):
        print(f"{token}\t{len(use.occurrences)}\t{use.occurrences[0].path}:{use.occurrences[0].line}")
