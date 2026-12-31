- **What discv4 remembers is bounded (B-1278).** There is a limit for the nodes with a record (16,384), the bonds and the
  callers (32,768 each), and the bondings and record requests at the same time (1,024 each). Of one address there are at
  most 5 nodes, bonds and callers each, of one network (an IPv4 /24 or an IPv6 /48) 10, and of one IPv6 /32 40. The
  address that counts is the one a node's packets come from, not the one in its record. The local network has no such
  share, and nodes in the routing table and bootstrap nodes have a place beyond it. A bond leaves within minutes after it
  has expired, 12 hours after the node's last answer; of a bootstrap node the last one stays. Nodes in the routing table
  stay. The gauge `app_network_discovery_remembered` also shows the number of discv4 nodes, the new
  `app_network_discovery_oldest_bond_seconds` the age of the oldest bond, and `app_network_discovery_rejected_total` how
  often a record, bond or caller found no room.
