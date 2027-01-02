- **`admin_` peer methods say what happened (B-1326).** `admin_removePeer` answers `true` when it removed the node from
  the maintained peers, connected or not. A peer manager that does not answer makes `admin_addPeer`, `removePeer`,
  `addTrustedPeer`, `removeTrustedPeer`, `maxPeers` and `peers` an error (`-32603`) instead of `false` or an empty list.
