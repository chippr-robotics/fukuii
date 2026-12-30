- **The node looks for peers over discv5 as well as discv4 on every bundled network on which discovery is on
  (B-1278).** `gorgoroth` has it off. `fukuii.network.discovery.discv5-enabled = false` turns it off, and
  `discv4-enabled = false` leaves the search to discv5 alone. Bootstrap nodes written as `enr:` are used by discv5,
  and the log warns about them only while discv5 is off. Nodes of other chains share the discv5 network; they are used
  for the search and never dialled. The log lines and metrics on discovery have the protocol `v5` beside `v4`. If one
  of the two protocols cannot start, the other runs alone; if only one finds a bootstrap node, the log warns about the
  other. The metric `app_network_discovery_remembered` says how many entries each store of discovery holds.
  `discv5.request-timeout` and `discv5.lookup-interval` tune it. As before, the node answers others over discv5 either
  way.
