- **ETC and Mordor no longer advertise a placeholder next fork (#2215, spec 032, B-693).** Past Spiral, the fork id's
  `next` was the far-future Olympia placeholder 10^18; it is now none, as core-geth advertises. Fork hashes are
  unchanged, and peers still sending 10^18 (older fukuii) are accepted under EIP-2124.
