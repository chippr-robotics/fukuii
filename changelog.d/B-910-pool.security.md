- **The transaction pool verifies a blob sidecar delivered again for a pooled transaction (B-910).** It skips the
  check only when the bytes are the ones it already stores. Before, in one case, such a sidecar could be stored without
  verification, then served to peers and to the Engine API payload build.
