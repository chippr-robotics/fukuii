- **Connections of our own choice are spread over networks (B-1278).** The node has at most two such outgoing
  connections per address (IPv4 address or IPv6 /64), four per network (IPv4 /24 or IPv6 /48) and 16 per IPv6 /32 at a
  time. Those held and those being made both count. That holds for nodes from discovery, public lists and earlier
  runs. Bootstrap, static, trusted and allowlisted peers, explicit requests, remembered snap peers and addresses of
  the local network are exempt and take no share. The searches of discovery offer only nodes that have answered, and
  at most as many new ones of one address and network within half an hour. If a node answered discv4 at another public
  address than the one in its record, it is dialled where it answered. Local addresses in a DNS list are left out,
  unless `fukuii.network.discovery.host` is a local address too. Lookups slow down while they find nobody new to dial,
  a node that did not work out is offered again after a minute at the earliest, and a failed lookup or enrolment does
  not end the background search of discv4.
