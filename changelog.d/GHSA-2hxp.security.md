- **Keys never committed (GHSA-2hxp-g38m-9mc2).** CI now refuses any tracked keystore or private key
  (`scripts/check-no-committed-keys.sh`). The sample TLS keystore once shipped under `tls/` (removed in 0.11.22) must
  be treated as **compromised**: anyone who used it should generate a new certificate with `tls/gen-cert.sh`, point
  the listener's TLS profile at the new keystore, and remove the old certificate from every client trust store that
  trusts it explicitly.
