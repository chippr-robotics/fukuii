- **Connections of our own choice are spread over networks (B-1278).** Of the nodes that discovery finds, the node
  considers at most two per address (IPv4 address or IPv6 /64) and four per network (IPv4 /24 or IPv6 /48) within half an
  hour, and has at most as many outgoing connections there at a time. Bootstrap, static and trusted peers, explicit
  requests, remembered snap peers and addresses of the local network are exempt. Lookups also slow down while they find
  nobody new to dial, a node that did not work out is offered again after a minute at the earliest, and the background
  search of discv4 goes on after an error.
