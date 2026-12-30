- **The version counts the merges to staging.** A build of staging is `MAJOR.MINOR.N`, where N is the number of merges
  since the last minor release: twelve merges after `v1.0.0` it is 1.0.12. A patch release takes the number its commit
  has, so the first after 1.0.0 may be 1.0.20. Any other build says what it is: `1.0.12-wasp-devnet-0` for a devnet
  image, `1.0.12-<commit>` for a branch, `1.0.0-unknown` for a source archive or a shallow clone. The client name peers
  see, `web3_clientVersion`, `/buildinfo`, the MCP server and file names carry it (`.github/VERSIONING.md`).
