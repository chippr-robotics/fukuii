- **A node can fetch only some cells of blob transactions (B-1281).** With eth/72 on, the new setting
  `fukuii.txPool.blob-full-fetch-percent` (EIP-8070, 15 to 100, default 100) sets the share of blob transactions that
  is fetched whole. Of the others the node fetches the cells its consensus client keeps, and `engine_getBlobsV4` answers
  with those. Nothing changes at the default. A node that builds blocks fetches everything whole. See "Blob
  transactions" in the node configuration runbook.
