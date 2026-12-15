package com.chipprbots.ethereum.admin

import scala.concurrent.duration.*

import com.typesafe.config.Config

/** `fukuii.admin` (spec 023 data-model §5).
  *
  * @param readyLagBlocks
  *   a follower or `sim` node is ready only while its `sourceLag` is at most this; an `ingest` node whose lag is known
  *   is held to it too
  * @param drainTimeout
  *   how long a `drain` (and the drain half of a `stop`) waits for the requests in flight; a SIGTERM drain is also
  *   capped by a share of `shutdown-timeout` (`StdNode`)
  */
final case class AdminConfig(
    enabled: Boolean,
    interface: String,
    port: Int,
    allowInsecureBind: Boolean,
    readyLagBlocks: Long,
    drainTimeout: FiniteDuration = AdminConfig.DefaultDrainTimeout
)

object AdminConfig:

  val DefaultDrainTimeout: FiniteDuration = 30.seconds

  /** The `fukuii` section of the node's configuration. */
  def apply(config: Config): AdminConfig =
    val admin = config.getConfig("admin")
    AdminConfig(
      enabled = admin.getBoolean("enabled"),
      interface = admin.getString("interface"),
      port = admin.getInt("port"),
      allowInsecureBind = admin.getBoolean("allow-insecure-bind"),
      readyLagBlocks = admin.getLong("ready-lag-blocks"),
      drainTimeout = admin.getDuration("drain-timeout").toMillis.millis
    )
