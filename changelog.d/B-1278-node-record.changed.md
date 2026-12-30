- **discv4 and discv5 give others the same record of this node (B-1278).** It has one sequence number, which rises with
  every change and over a restart, and its fork id follows the head on every chain. What changes with default settings:
  - The address in the record is `fukuii.network.discovery.host`, or else `server-address.advertised-address`. If neither
    is set, it is a public address that the server has detected (`external-ip-detection`) or listens on, else the address
    and UDP port at which enough other nodes see this one, else a private address of the node, on a network without
    public nodes. If none is known, the record names no address; before, it named what a web service said, or one of the
    machine's own. Behind a router without UPnP, the node knows its address within 15 seconds after nodes in five networks
    have answered. `docs/runbooks/peering.md` says what the record holds behind which router.
  - A configured name that has no address is left out with a warning, and the node starts.
  - A node whose record names no address is kept at the one where it answered, over discv4 and discv5, and can be dialled
    there. So nodes with default settings on one private network find each other.
  - Discovery no longer asks a web service for the node's address.
  - Over discv5, the node names to others the nodes that answer its PINGs, as long as they do. With
    `discv5-enabled = false`, those are the nodes that contacted it, and it looks for no others.
  - A discv5 node with an IPv4 and an IPv6 address is named to others too.
  - A record with an IPv6 address has its TCP port under `tcp`, which holds for both kinds of address.
