- **SNAP sync no longer copies the state into a hash-keyed store, and has no hash-keyed mode (spec 018 C8a, B-069).**
  The publish at the end of a SNAP sync (`PathToHashExporter`) and `StorageScheme` are deleted. SNAP writes the trie
  rows by position on every network, and the hand-off to block import is one synced write with no copy.
