package com.chipprbots.ethereum.chainspec

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigRenderOptions
import com.typesafe.config.ConfigValueFactory

/** Shared fixtures for the registry specs: the shipped entries, assembled as the application assembles them, and small
  * edits of them. An invalid fixture is a shipped entry with one change, so it cannot drift from the real ones.
  */
object ChainSpecFixtures:

  lazy val shippedBlockchains: TypesafeConfig =
    ConfigFactory
      .parseResources("conf/base/blockchains.conf")
      .atPath("fukuii")
      .resolve()
      .getConfig("fukuii.blockchains")

  def entry(key: String): TypesafeConfig = shippedBlockchains.getConfig(key)

  extension (c: TypesafeConfig)
    def set(path: String, value: Any): TypesafeConfig = c.withValue(path, ConfigValueFactory.fromAnyRef(value))
    def unset(path: String): TypesafeConfig = c.withoutPath(path)

  def source(key: String): ChainSpecSource = ChainSpecSource.BuiltIn(s"test fixture $key")

  /** An entry as an operator would write it to `<dir>/<key>-chain.conf`: the HOCON of the entry, resolved. */
  def writeEntry(dir: Path, key: String, entry: TypesafeConfig): Path =
    val file = dir.resolve(s"$key${ChainRegistry.FileSuffix}")
    Files.writeString(
      file,
      entry.root().render(ConfigRenderOptions.concise().setFormatted(true)),
      StandardCharsets.UTF_8
    )
    file

  def writeText(dir: Path, fileName: String, text: String): Path =
    Files.writeString(dir.resolve(fileName), text, StandardCharsets.UTF_8)
