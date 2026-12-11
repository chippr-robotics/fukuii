- **Managed miners in the Mining view (B-777, spec 031 FR-068).** An ETC node with stratum on can register miners
  that serve the cgminer API (TCP 4028, as Etchash ASIC firmware ships it) in `fukuii.mining.stratum.managed-miners`
  (`[{ name, address, port = 4028, api = "cgminer", write = false }]`, empty by default; a list on any other chain
  refuses the start). The node polls each one every 10 s on threads of its own. The Mining view gains, from M, a
  Miners panel: each miner's state, five-minute hash rate, shares, hardware errors, temperatures and fans (`n/r` where
  it reports none), and active pool, marked where it is this node's stratum. `miner <name>` opens its detail: pools,
  devices, uptime. For a miner registered with `write = true`, new Ops actions, each a Disrupt with its preview and
  `y` and each cgminer command sent once: `miner <name> addpool <url> <user> <pass>` (the password is shown and
  logged as `***`), `switchpool`, `enablepool`, `disablepool`, `removepool <n>`, `restart`; and `point-here`, which
  adds this node's stratum and switches to it, and `restore`, which switches back to the pool from before and removes
  this node's. New metrics: `app_stratum_managed_miner_up{miner}` and `app_stratum_managed_miner_hashrate{miner}` (H/s).
