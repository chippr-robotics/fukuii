- **The node can look for peers over discv5 (B-1278).** Off by default: `fukuii.network.discovery.discv5-enabled = true`
  turns it on, beside discv4 or, with `discv4-enabled = false`, instead of it. Bootstrap nodes written as `enr:` are then
  used, and the log warns about them only while discv5 is off. Nodes of other chains share the discv5 network; they are
  used for the search and never dialled. The log lines and metrics on discovery have the protocol `v5` beside `v4`.
  If one of the two protocols cannot start, the other runs alone; if only one finds a bootstrap node, the log warns about
  the other. The metric `app_network_discovery_remembered` says how many entries each store of discovery holds.
  `discv5.request-timeout` and `discv5.lookup-interval` tune it. As before, the node answers others over discv5 either way.
