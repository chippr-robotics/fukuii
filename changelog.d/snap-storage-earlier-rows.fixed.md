- **SNAP storage download: a restart in the middle of a large contract cannot leave a hole behind.** When a contract is
  downloaded again over what an earlier run stored of it, the earlier storage trie nodes are now deleted together with
  the first write of the new ones. Before, a process killed part way could leave an earlier node above newer children,
  and healing would have taken it for complete if the contract went back to its earlier content.
