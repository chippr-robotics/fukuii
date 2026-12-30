- **discv4 and discv5 give others the same record of this node (B-1278).** It has one sequence number, which rises with
  every change and over a restart, and its fork id follows the head on every chain. What changes with default settings:
  - The address in the record is `fukuii.network.discovery.host`, or else `server-address.advertised-address`. If neither
    is set, it is a public address that the server has detected (`external-ip-detection`) or listens on, else the address
    and UDP port at which enough other nodes see this one, else a private address of the node. If none is known, the
    record names no address; before, it named one of the machine's own. So for some moments after the start, until the
    detection is done, the record may have no address.
  - Discovery no longer asks a web service for the node's address.
  - Over discv5, the node names the nodes that contacted it and answer its PINGs, as long as they answer. It does so with
    `discv5-enabled = false` too, and looks for no others then.
  - A record with an IPv6 address has its TCP port under `tcp`, which holds for both kinds of address.
