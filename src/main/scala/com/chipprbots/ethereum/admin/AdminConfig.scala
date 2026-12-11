package com.chipprbots.ethereum.admin

import com.typesafe.config.Config

/** `fukuii.admin` (spec 023 data-model §5).
  *
  * @param readyLagBlocks
  *   a follower or `sim` node is ready only while its `sourceLag` is at most this; an `ingest` node whose lag is known
  *   is held to it too
  */
final case class AdminConfig(
    enabled: Boolean,
    interface: String,
    port: Int,
    allowInsecureBind: Boolean,
    readyLagBlocks: Long
)

object AdminConfig:

  /** The `fukuii` section of the node's configuration. */
  def apply(config: Config): AdminConfig =
    val admin = config.getConfig("admin")
    AdminConfig(
      enabled = admin.getBoolean("enabled"),
      interface = admin.getString("interface"),
      port = admin.getInt("port"),
      allowInsecureBind = admin.getBoolean("allow-insecure-bind"),
      readyLagBlocks = admin.getLong("ready-lag-blocks")
    )
