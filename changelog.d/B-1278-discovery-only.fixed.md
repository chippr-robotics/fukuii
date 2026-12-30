- **Bootstrap nodes without a TCP port are used for discovery (B-1278).** Node discovery (discv4) dropped every node whose
  record has no TCP port. It now asks such a node for other nodes and never dials it. A node record with an IPv4 and an
  IPv6 address no longer has the address of one combined with the port of the other, nodes on the local network no
  longer count towards the limit of nodes for each network, and nodes found through DNS pass the same fork filter as
  those found through discv4, which also refuses an `eth` entry that cannot be read.
