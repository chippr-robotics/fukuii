package com.chipprbots.ethereum.network.discovery

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import com.chipprbots.ethereum.utils.ConfigUtils
import com.chipprbots.ethereum.utils.Logger

case class DiscoveryConfig(
    discoveryEnabled: Boolean,
    host: Option[String],
    interface: String,
    port: Int,
    // The bootstrap and static nodes written as `enode://`: for discv4, and dialled if they have a TCP port. Those written
    // as `enr:` are left out, as nothing has checked that they are of our chain; see `discoveryStartNodes`.
    bootstrapNodes: Set[Node],
    reuseKnownNodes: Boolean,
    scanInterval: FiniteDuration,
    messageExpiration: FiniteDuration,
    maxClockDrift: FiniteDuration,
    requestTimeout: FiniteDuration,
    kademliaTimeout: FiniteDuration,
    kademliaBucketSize: Int,
    kademliaAlpha: Int,
    channelCapacity: Int,
    // Cap on live server-side UDP channels (one per remote address); 0 = unlimited (#1519).
    maxServerChannels: Int,
    // Size of the dedicated discovery compute pool, i.e. the most cores discovery may occupy (task #52).
    computeThreads: Int,
    // EIP-1459 trees to seed peers from, each with the public key its root must be signed with. Only the names and keys
    // live here: PeerDiscoveryManager walks them in the background once the node is up, so config load never waits on
    // DNS (H9). Empty when bootstrap nodes are disabled.
    dnsTrees: Seq[Eip1459.DnsTree],
    // How that walk is scheduled (per-tree deadline, queries in flight).
    dnsWalk: DnsDiscovery.WalkSettings,
    // Where discv5 starts: `bootstrapNodes` and the bootstrap nodes written as `enr:`. Never dialled for being here.
    discoveryStartNodes: Set[BootstrapNode],
    // Which protocols look for nodes. discv5 answers other nodes either way, while discovery is on.
    discv4Enabled: Boolean,
    discv5Enabled: Boolean,
    // How long discv5 waits for the next packet of an answer.
    discv5RequestTimeout: FiniteDuration,
    // The pause between two discv5 lookups while they bring new nodes and peers are wanted.
    discv5LookupInterval: FiniteDuration
):
  require(discv5LookupInterval > Duration.Zero, "network.discovery.discv5.lookup-interval must be longer than 0")

  /** The ids of the bootstrap nodes, static nodes included. */
  val bootstrapIds: Set[ByteString] =
    bootstrapNodes.map(_.id) ++ discoveryStartNodes.map(b => NodeSource.toNode(b.node).id)

object DiscoveryConfig extends Logger:
  val DefaultComputeThreads: Int = 1

  /** The config key that says whether bootstrap nodes (and DNS seeding) are used at all. */
  val UseBootstrapNodesPath: String = "fukuii.network.discovery.use-bootstrap-nodes"

  // Whether bootstrap nodes (and DNS seeding) are used at all: the operator's config (a config file, or a -D property,
  // which overrides it) and else true. The `enterprise` modifier sets it false only when the operator has not (B-401);
  // this used to read the system property alone, so a config file could not set it.
  private def bootstrapNodesEnabled: Boolean =
    try
      val config = com.typesafe.config.ConfigFactory.load()
      if config.hasPath(UseBootstrapNodesPath) then config.getBoolean(UseBootstrapNodesPath) else true
    catch case _: Exception => true

  def apply(
      etcClientConfig: com.typesafe.config.Config,
      bootstrapNodes: Set[String],
      dnsDiscoveryDomains: Seq[String] = Seq.empty,
      useBootstrapNodes: Boolean = bootstrapNodesEnabled,
      // Spec 030 FR-055: with the node allowlist on, discv4, discv5 and the DNS tree walk do not run, and no UDP port is
      // bound, whatever `discovery-enabled` says.
      allowlistEnabled: Boolean = false
  ): DiscoveryConfig =
    val discoveryConfig = etcClientConfig.getConfig("network.discovery")

    // Load static nodes from datadir/static-nodes.json if it exists.
    // MIGRATION: redirected from discovery.StaticNodesLoader (prefix-only check) to
    // network.StaticNodesLoader (full pubkey + port validation, matching Besu reference).
    // network.StaticNodesLoader.load() returns Seq[URI]; convert to Set[String] for NodeParser.
    val datadir = etcClientConfig.getString("datadir")
    val staticNodes: Set[String] =
      com.chipprbots.ethereum.network.StaticNodesLoader.load(datadir).map(_.toString).toSet

    val configuredDiscovery = discoveryConfig.getBoolean("discovery-enabled")
    if allowlistEnabled && configuredDiscovery then
      log.warn(
        "Discovery is off because the node allowlist is on (network.discovery.discovery-enabled = true is ignored)"
      )

    val discv4Enabled = discoveryConfig.getBoolean("discv4-enabled")
    val discv5Enabled = discoveryConfig.getBoolean("discv5-enabled")
    if configuredDiscovery && !discv4Enabled && !discv5Enabled then
      log.warn("Discovery is off because both network.discovery.discv4-enabled and discv5-enabled are false")

    // An entry of `dns-discovery-domains` is an `enrtree://<key>@<domain>` URL or one of the shipped domains; any other
    // has no key to verify its tree with, so it is not walked (EIP-1459: a tree is trusted through its root signature).
    val dnsTrees: Seq[Eip1459.DnsTree] =
      if allowlistEnabled then Seq.empty
      else if useBootstrapNodes then
        dnsDiscoveryDomains.flatMap { entry =>
          DnsTrustAnchors.resolve(entry) match
            case Right(tree) => Some(tree)
            case Left(reason) =>
              log.warn(s"DNS discovery: not walking '$entry': $reason")
              None
        }
      else Seq.empty

    // Bootstrap nodes written as records are kept apart: only discv5 starts from them.
    val (records, enodes) = bootstrapNodes.filter(_ => useBootstrapNodes).partition(NodeParser.isRecord)
    val parsedRecords = NodeParser.parseBootstrapNodes(records)
    if records.nonEmpty && !discv5Enabled then
      log.warn(
        s"${records.size} bootstrap node(s) written as enr: are not used, because discv5 is off " +
          "(network.discovery.discv5-enabled = false)"
      )
    val usableRecords = if discv5Enabled then parsedRecords.size else 0

    // Combine nodes based on configuration
    val allBootstrapNodes = if useBootstrapNodes then
      // Public/default mode: merge bootstrap nodes and static nodes. DNS-discovered nodes join later, as the
      // background walk of `dnsTrees` finds them; nothing is resolved here.
      val combined = enodes ++ staticNodes
      val sources = Seq(
        if enodes.nonEmpty then Some(s"${enodes.size} config") else None,
        if usableRecords > 0 then Some(s"$usableRecords enr") else None,
        if staticNodes.nonEmpty then Some(s"${staticNodes.size} static") else None
      ).flatten
      if sources.nonEmpty then
        log.info(s"Bootstrap nodes: ${combined.size + usableRecords} total (${sources.mkString(", ")})")
      if dnsTrees.nonEmpty then
        log.info(
          s"DNS discovery: ${dnsTrees.size} tree(s) will be resolved and verified in the background: " +
            dnsTrees.map(_.domain).mkString(", ")
        )
      combined
    else
      // Enterprise mode: use only static nodes, ignore bootstrap nodes and DNS
      if staticNodes.nonEmpty then
        log.info(s"Using ${staticNodes.size} static node(s) from static-nodes.json (bootstrap nodes ignored)")
      else log.warn("Bootstrap nodes disabled but no static-nodes.json found - node may not connect to any peers")
      staticNodes

    val parsedEnodes = NodeParser.parseNodes(allBootstrapNodes)

    val defaultWalk = DnsDiscovery.WalkSettings.Default

    DiscoveryConfig(
      discoveryEnabled = configuredDiscovery && !allowlistEnabled && (discv4Enabled || discv5Enabled),
      host = ConfigUtils.getOptionalValue(discoveryConfig, _.getString, "host"),
      interface = discoveryConfig.getString("interface"),
      port = discoveryConfig.getInt("port"),
      bootstrapNodes = parsedEnodes,
      reuseKnownNodes = discoveryConfig.getBoolean("reuse-known-nodes"),
      scanInterval = discoveryConfig.getDuration("scan-interval").toMillis.millis,
      messageExpiration = discoveryConfig.getDuration("message-expiration").toMillis.millis,
      maxClockDrift = discoveryConfig.getDuration("max-clock-drift").toMillis.millis,
      requestTimeout = discoveryConfig.getDuration("request-timeout").toMillis.millis,
      kademliaTimeout = discoveryConfig.getDuration("kademlia-timeout").toMillis.millis,
      kademliaBucketSize = discoveryConfig.getInt("kademlia-bucket-size"),
      kademliaAlpha = discoveryConfig.getInt("kademlia-alpha"),
      channelCapacity = discoveryConfig.getInt("channel-capacity"),
      maxServerChannels =
        if discoveryConfig.hasPath("max-server-channels") then discoveryConfig.getInt("max-server-channels") else 2048,
      computeThreads =
        if discoveryConfig.hasPath("compute-threads") then discoveryConfig.getInt("compute-threads")
        else DefaultComputeThreads,
      dnsTrees = dnsTrees,
      dnsWalk = DnsDiscovery.WalkSettings(
        treeDeadline =
          if discoveryConfig.hasPath("dns-tree-deadline") then
            discoveryConfig.getDuration("dns-tree-deadline").toMillis.millis
          else defaultWalk.treeDeadline,
        concurrency =
          if discoveryConfig.hasPath("dns-concurrency") then discoveryConfig.getInt("dns-concurrency")
          else defaultWalk.concurrency,
        recheckInterval =
          if discoveryConfig.hasPath("dns-recheck-interval") then
            discoveryConfig.getDuration("dns-recheck-interval").toMillis.millis
          else defaultWalk.recheckInterval
      ),
      discoveryStartNodes = NodeParser.toBootstrapNodes(parsedEnodes) ++ parsedRecords,
      discv4Enabled = discv4Enabled,
      discv5Enabled = discv5Enabled,
      discv5RequestTimeout = discoveryConfig.getDuration("discv5.request-timeout").toMillis.millis,
      discv5LookupInterval = discoveryConfig.getDuration("discv5.lookup-interval").toMillis.millis
    )
