- **Consensus validation matches go-ethereum and core-geth on malformed transactions and payloads.** fukuii accepted
  encodings and transactions that geth and core-geth reject, so a crafted block could split a fukuii node from the
  network, and a crafted blob transaction could make a fukuii-backed validator miss proposals. Fixed: canonical RLP
  only (size and integer encodings, no trailing bytes); exact field widths for access lists, `to`, EIP-7702
  authorizations and blob hashes; an empty authorization list, an empty blob-hash list, a bad blob hash version and more
  than 6 blobs per transaction (from Osaka) are invalid; `engine_newPayload` answers INVALID for an undecodable
  transaction; blob transactions need their sidecar to enter the pool or a built payload. Advisories GHSA-mc9c-xh2h-84w3,
  GHSA-934q-p7v4-7crp, GHSA-xgrh-7vgh-5465 and GHSA-c5w7-4v2m-4v73. Upgrade every node.
