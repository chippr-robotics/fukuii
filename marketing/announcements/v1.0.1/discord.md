**fukuii 1.0.1 is out. Please upgrade if you run an Ethereum node** (mainnet, Sepolia, Hoodi, Ephemery).

In 1.0.0, a node that needed more than about 13 minutes to catch up could throw its state away and sync again from the network. 1.0.1 keeps the state as long as the node is making progress.

It also returns unused memory to the system and fixes a false "unhealthy" in Docker.

Upgrading is simple: replace the program and restart. No resync. For Ethereum Classic and Mordor, the upgrade is optional.

Release notes: https://docs.fukuii.com/releases/1.0.1/
