package com.chipprbots.ethereum.blockchain.sync

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path

import scala.jdk.CollectionConverters.*
import scala.util.Using

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-796: sync and node wiring read the configuration the node was built with (`instanceConfig.config`), never the
  * process's `Config.config`, so a node built from its own config (every test that builds one) gets its own SNAP
  * settings, background-audit switch and task-file directory. It was written for the multi-instance runtime, where two
  * instances shared one task directory; spec 023 removed that runtime, and the rule stays. The two reads left are
  * fallbacks for unit fixtures.
  */
class PerInstanceConfigRatchetSpec extends AnyFlatSpec with Matchers:

  private val roots = Seq(
    "src/main/scala/com/chipprbots/ethereum/blockchain/sync",
    "src/main/scala/com/chipprbots/ethereum/nodebuilder"
  ).map(Path.of(_))

  /** file name -> the trimmed line that may read the process's configuration */
  private val Allowed = Set(
    "SyncController.scala" -> "nodeConfig: com.typesafe.config.Config = Config.config,",
    "BackgroundAudit.scala" -> """enabledIn(com.chipprbots.ethereum.utils.Config.config.getConfig("sync"))"""
  )

  private val GlobalRead = """(?<![\w.])(?:com\.chipprbots\.ethereum\.utils\.)?Config\.config\b""".r

  private def reads: Seq[(String, String)] =
    roots.flatMap { root =>
      Using.resource(Files.walk(root))(_.iterator.asScala.filter(_.toString.endsWith(".scala")).toList).flatMap { f =>
        Files
          .readAllLines(f, UTF_8)
          .asScala
          .map(_.trim)
          .filterNot(l => l.startsWith("//") || l.startsWith("*") || l.startsWith("/*"))
          .filter(l => GlobalRead.findFirstIn(l).isDefined)
          .map(f.getFileName.toString -> _)
      }
    }

  "sync and node wiring" should "read only the node's own configuration" taggedAs UnitTest in {
    reads.filterNot(Allowed).toList shouldBe empty
  }

  it should "still hold the two fixture fallbacks, so this ratchet sees what it is meant to" taggedAs UnitTest in {
    reads.toSet shouldBe Allowed
  }
