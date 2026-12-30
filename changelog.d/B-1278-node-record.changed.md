- **discv4 and discv5 give others the same record of this node (B-1278).** It has one sequence number, which rises with
  every change and over a restart, and its fork id follows the head on every chain. What changes with default settings:
  - The address in the record is `fukuii.network.discovery.host`, or else `server-address.advertised-address`. If neither
    is set, it is a public address that the server has detected (`external-ip-detection`) or listens on, else the address
    and UDP port at which enough other nodes see this one, else a private address of the node. If none is known, the
    record names no address; before, it named what a web service said, or one of the machine's own. The detection takes
    some moments after the start; behind a router without UPnP, it takes the answers of nodes in five networks.
    `docs/runbooks/peering.md` has the details.
  - Discovery no longer asks a web service for the node's address.
  - Over discv5, the node names to others the nodes that answer its PINGs, as long as they do. With
    `discv5-enabled = false`, those are the nodes that contacted it, and it looks for no others.
  - A record with an IPv6 address has its TCP port under `tcp`, which holds for both kinds of address.
