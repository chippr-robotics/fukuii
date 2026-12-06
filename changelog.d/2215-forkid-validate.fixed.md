- **A real Olympia block next to a timestamp-activated ETC fork is refused (B-700).** With `olympia-block-number` set
  to a real block, Bastion, Olympia Zero or Frames activated by timestamp would put a block fork after a timestamp
  fork, which breaks the fork id; the node now refuses to start on such a config (no shipped config is affected). The
  EIP-2124 peer checks are now tested against the ETC fork schedule: a peer still advertising Spiral with next 10^18,
  Bastion by block and by timestamp on both sides of it, and a block Bastion and Zero followed by a timestamp Frames.
