- **Connections of our own choice are spread over networks (B-1278).** The node has at most two such outgoing connections
  per address (IPv4 address or IPv6 /64), four per network (IPv4 /24 or IPv6 /48) and 16 per IPv6 /32 at a time. That
  holds for nodes from discovery, public lists and earlier runs. Within half an hour, it takes no more nodes than that
  from the searches of discovery, and only nodes that have answered at their address. Bootstrap, static, trusted and
  allowlisted peers, explicit requests, remembered snap peers and addresses of the local network are exempt and take no
  share. Local addresses in a DNS list are left out, unless `fukuii.network.discovery.host` is a local address too.
  Lookups slow down while they find nobody new to dial, a node that did not work out is offered again after a minute at
  the earliest, and a failed lookup or enrolment does not end the background search of discv4.
