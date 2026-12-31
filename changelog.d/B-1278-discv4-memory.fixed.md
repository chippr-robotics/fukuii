- **What discv4 remembers is bounded (B-1278).** The time of a node's last answer is forgotten once it has expired, after
  12 hours, without a further contact, and with it that the node answered at another address than the one in its record.
  There is a limit for the nodes with a record (16,384), the bonds and the callers (32,768 each), and the bondings and
  record requests at the same time (1,024 each). At the limit a new node takes the place of one whose bond has expired;
  nodes in the routing table and bootstrap nodes stay. The gauge `app_network_discovery_remembered` also shows the number
  of discv4 nodes.
