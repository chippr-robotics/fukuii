#!/usr/bin/env bash
# check-no-committed-keys.sh: fail if the tree tracks a keystore or a private key.
#
# A TLS keystore and its password were once committed (tls/fukuiiCA.p12; advisory GHSA-2hxp-g38m-9mc2). Keys are
# generated per deployment (tls/gen-cert.sh) and never committed. This check refuses:
#   - keystore and key files by extension: .p12 .pfx .jks .jceks .bks .keystore .key, and .pem holding a private key;
#   - a PEM private-key block in any tracked text file.
# Test fixtures that truly need a private key must generate it at test time instead.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
bad=0
while IFS= read -r f; do
  echo "check-no-committed-keys: keystore or key file is tracked: $f" >&2
  bad=1
done < <(git ls-files | grep -iE '\.(p12|pfx|jks|jceks|bks|keystore|key)$' || true)
while IFS= read -r f; do
  echo "check-no-committed-keys: a private key block is tracked in: $f" >&2
  bad=1
done < <(git grep -lIE -e '-----BEGIN ([A-Z]+ )?PRIVATE KEY-----' -- . ':!scripts/check-no-committed-keys.sh' || true)
if [ "$bad" -ne 0 ]; then
  echo "Remove the key material and generate keys at deployment or test time (tls/gen-cert.sh). A key that was ever pushed is compromised: rotate it." >&2
  exit 1
fi
echo "check-no-committed-keys: no keystore or private key is tracked"
