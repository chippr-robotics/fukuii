## 🛡️ How fukuii tests itself now
Pull-request checks run side by side, and a merge to staging no longer cuts a release. One nightly builds staging and judges every slow suite on that commit. It ships an SBOM that is also a cryptography bill of materials, scans every image, and sends hostile input to running ETC and ETH nodes: JSON-RPC, GraphQL, Engine API and devp2p. Counts are public; reproducers stay private until a fix ships.

https://docs.fukuii.com/blog/2026/12/16/testing-and-security-pipeline/
