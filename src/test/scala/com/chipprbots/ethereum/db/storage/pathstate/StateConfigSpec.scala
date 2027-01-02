package com.chipprbots.ethereum.db.storage.pathstate

import scala.concurrent.duration.*

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.storage.pathstate.StateConfig.Mode
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig.ReorgDepth
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 Track C, T069: the `fukuii.state` keys of data-model 10 load with the defaults the node ships, the
  * retention floor is what the reorg depth resolves to, and the retired pruning mode is refused.
  */
class StateConfigSpec extends AnyFlatSpec with Matchers:

  /** The node's configuration with `overrides` on top, resolved as the node resolves it. */
  private def fukuii(overrides: String = ""): Config =
    ConfigFactory
      .load(ConfigFactory.parseString(overrides).withFallback(ConfigFactory.parseResources("application.conf")))
      .getConfig("fukuii")

  "The state configuration" should "load every key with the default the node ships" taggedAs UnitTest in {
    val config = StateConfig(fukuii())
    config.pathLive shouldBe true
    config.pruning shouldBe StateConfig.Pruning(Mode.Basic, 64)
    config.changeset shouldBe StateConfig.Changeset(maxEntriesPerOwnerDelete = 1000000L, maxRecordBytes = 268435456L)
    config.retention shouldBe StateConfig.Retention(finalityMargin = 16, maxBlocks = 512, withoutFinality = 512)
    config.overlay shouldBe StateConfig.Overlay(
      maxBytes = 268435456L,
      pinnedMaxBytes = 268435456L,
      maxForwardLayers = 32,
      residentReverseBlocks = 16,
      maxLayerBytes = 67108864L,
      maxViewAgeMoves = 8,
      maxReadsBehindHead = 4,
      maxSharersPerBlockBehindHead = 16,
      nearHeadBlocks = 8,
      maxReadsNearHead = 16
    )
    config.maxBlocksPerMoveBatch shouldBe 256
    config.archiveViewReach shouldBe 1024
    config.recovery shouldBe
      StateConfig.Recovery(maxBlocks = 64, escalationRefusals = 64, escalationCooldown = 6.hours, maxCatchUp = 8192)
    config.reorgMaxDepth shouldBe ReorgDepth.Floor
  }

  it should "bound the overlay as it says: half its bytes for the forward layers, half for the reverse indexes" taggedAs
    UnitTest in {
      val settings = PathStateStorage.CommitSettings.of(
        StateConfig(
          fukuii(
            """fukuii.state.overlay { max-bytes = 1000, pinned-max-bytes = 700, max-forward-layers = 5,
              |  max-layer-bytes = 300 }""".stripMargin
          )
        ),
        () => None,
        PathStateStorage.CommitObserver.Silent
      )
      settings.maxForwardLayers shouldBe 5
      settings.maxForwardBytes shouldBe 500L
      settings.maxLayerBytes shouldBe 300L
      settings.pinnedMaxBytes shouldBe 700L
      settings.maxReversePoolBytes shouldBe 500L
      // no index may be more than its pool
      settings.maxReverseIndexBytes shouldBe 500L
      // and the node's defaults
      val shipped =
        PathStateStorage.CommitSettings.of(StateConfig(fukuii()), () => None, PathStateStorage.CommitObserver.Silent)
      (shipped.maxForwardLayers, shipped.maxForwardBytes, shipped.maxLayerBytes, shipped.pinnedMaxBytes) shouldBe
        (32, 134217728L, 67108864L, 268435456L)
      (shipped.maxReversePoolBytes, shipped.maxReverseIndexBytes) shouldBe (134217728L, 67108864L)
      // a view reaches as far behind the anchor as the records that are kept; in the archive mode, which keeps far more
      // of them than a block is executed over, as far as the archive's own key says
      def reach(overrides: String): Int =
        PathStateStorage.CommitSettings
          .of(StateConfig(fukuii(overrides)), () => None, PathStateStorage.CommitObserver.Silent)
          .maxReverseHops
      shipped.maxReverseHops shouldBe 512
      reach("fukuii.state { retention.max-blocks = 700, archive.view-reach = 90 }") shouldBe 700
      reach(
        """fukuii { pruning.mode = "archive", state { retention.max-blocks = 700, archive.view-reach = 90 } }"""
      ) shouldBe 90

      // a bound of one block above what all of them may hold is a configuration nothing could be kept under
      val refused = the[IllegalArgumentException] thrownBy PathStateStorage.CommitSettings.of(
        StateConfig(fukuii("fukuii.state.overlay { max-bytes = 1000, max-layer-bytes = 501 }")),
        () => None,
        PathStateStorage.CommitObserver.Silent
      )
      refused.getMessage should include("state.overlay.max-layer-bytes (501)")
    }

  it should "read the near-head reads' keys when they are set, and default them when they are not (B-616)" taggedAs
    UnitTest in {
      def near(overrides: String): (Int, Int) =
        val settings = PathStateStorage.CommitSettings
          .of(StateConfig(fukuii(overrides)), () => None, PathStateStorage.CommitObserver.Silent)
        (settings.nearHeadBlocks, settings.maxReadsNearHead)
      near("") shouldBe (8, 16)
      near("fukuii.state.overlay.near-head-blocks = 0") shouldBe (0, 16)
      near("fukuii.state.overlay.max-reads-near-head = 64") shouldBe (8, 64)
      (the[IllegalArgumentException] thrownBy near("fukuii.state.overlay.near-head-blocks = 65") should
        have).message(
        "requirement failed: state.overlay.near-head-blocks (65) is not between 0 and 64: a read that near the anchor is cheap, a read further is not"
      )
      the[IllegalArgumentException] thrownBy near("fukuii.state.overlay.max-reads-near-head = 0")
    }

  it should "read the cap of blocks behind the head that may be read at once (B-598), and refuse one that is out of bounds" taggedAs
    UnitTest in {
      def cap(overrides: String): Int =
        PathStateStorage.CommitSettings
          .of(StateConfig(fukuii(overrides)), () => None, PathStateStorage.CommitObserver.Silent)
          .maxReadsBehindHead
      cap("") shouldBe 4
      cap("fukuii.state.overlay.max-reads-behind-head = 8") shouldBe 8
      cap("fukuii.state.overlay.max-reads-behind-head = 64") shouldBe 64
      Seq(0, -1, 65).foreach { bad =>
        val refused = the[IllegalArgumentException] thrownBy cap(s"fukuii.state.overlay.max-reads-behind-head = $bad")
        refused.getMessage should include(s"state.overlay.max-reads-behind-head ($bad)")
      }
      def sharers(overrides: String): Int =
        PathStateStorage.CommitSettings
          .of(StateConfig(fukuii(overrides)), () => None, PathStateStorage.CommitObserver.Silent)
          .maxSharersPerBlockBehindHead
      sharers("") shouldBe 16
      sharers("fukuii.state.overlay.max-sharers-per-block-behind-head = 2") shouldBe 2
      Seq(0, 65).foreach { bad =>
        (the[IllegalArgumentException] thrownBy sharers(
          s"fukuii.state.overlay.max-sharers-per-block-behind-head = $bad"
        )).getMessage should include(s"state.overlay.max-sharers-per-block-behind-head ($bad)")
      }
    }

  it should "end every excuse no earlier than an escalation waits without one (B-1341)" taggedAs UnitTest in {
    def atMost(overrides: String): Int = StateConfig(fukuii(overrides)).recovery.escalationRefusalsAtMost
    val key = "fukuii.state.recovery.escalation-refusals"
    atMost("") shouldBe 256
    atMost(s"$key-at-most = 1000") shouldBe 1000
    atMost(s"$key-at-most = 10") shouldBe 64
    withClue("as the note of 1.0.1 advised: ")(atMost(s"$key = 1000000") shouldBe 1000000)
  }

  it should "have no key the code does not read" taggedAs UnitTest in {
    import scala.jdk.CollectionConverters.*
    fukuii().getConfig("state").entrySet.asScala.map(_.getKey).toSet shouldBe Set(
      "changeset.max-entries-per-owner-delete",
      "changeset.max-record-bytes",
      "retention.finality-margin",
      "retention.max-blocks",
      "retention.without-finality",
      "overlay.max-bytes",
      "overlay.pinned-max-bytes",
      "overlay.max-forward-layers",
      "overlay.resident-reverse-blocks",
      "overlay.max-layer-bytes",
      "overlay.max-view-age-moves",
      "overlay.max-reads-behind-head",
      "overlay.max-sharers-per-block-behind-head",
      "move.max-blocks-per-batch",
      "archive.view-reach",
      "archive.record-blocks",
      "archive.allow-clear",
      "archive.max-history-reads",
      "archive.drop-history",
      "recovery.max-blocks",
      "recovery.escalation-refusals",
      "recovery.escalation-refusals-at-most",
      "recovery.escalation-cooldown",
      "recovery.forget-given-up-branches",
      "recovery.max-catch-up",
      "import.skip-changeset-records",
      "import.accept-incomplete",
      "reorg.max-depth"
    )
  }

  it should "read how many records an archive keeps, and refuse a number no reorganisation is served by (B-1149)" taggedAs
    UnitTest in {
      def kept(text: String): Int = StateConfig(fukuii(text)).archiveRecordBlocks
      kept("") shouldBe 65536
      kept("fukuii.state.archive.record-blocks = 512") shouldBe 512
      Seq(511, 0, -1, 65537).foreach { bad =>
        (the[IllegalArgumentException] thrownBy kept(s"fukuii.state.archive.record-blocks = $bad")).getMessage should
          include(s"state.archive.record-blocks ($bad)")
      }
      def history(mode: String): String =
        s"""fukuii { pruning { mode = "$mode", history = 600 }
           |  state { archive.record-blocks = 512, retention.max-blocks = 700 } }""".stripMargin
      (the[IllegalArgumentException] thrownBy kept(history("archive"))).getMessage should include("pruning.history")
      kept(history("basic")) shouldBe 512
    }

  it should "take the block an archive may be cleared for as a whole hash or not at all (B-1149)" taggedAs UnitTest in {
    val hex = "0a" * 32
    def allowed(value: String) =
      StateConfig(fukuii(s"""fukuii.state.archive.allow-clear = "$value"""")).archiveAllowClear
    StateConfig(fukuii()).archiveAllowClear shouldBe None
    allowed(" ") shouldBe None
    Seq(hex, s"0x$hex", s" 0X${hex.toUpperCase} ").foreach { value =>
      allowed(value) shouldBe Some(org.apache.pekko.util.ByteString(Array.fill[Byte](32)(10)))
    }
    Seq("true", "0x", hex.drop(1), hex + "0a", "zz" * 32).foreach { bad =>
      (the[IllegalArgumentException] thrownBy allowed(bad)).getMessage should include("state.archive.allow-clear")
    }
  }

  it should "keep a history under archive alone, and give it up only when told to (B-1149)" taggedAs UnitTest in {
    def settings(text: String) =
      PathStateStorage.CommitSettings.of(StateConfig(fukuii(text)), () => None, PathStateStorage.CommitObserver.Silent)
    settings("").keepsHistory shouldBe false
    settings("""fukuii.pruning.mode = "archive"""").keepsHistory shouldBe true
    settings("").maxHistoryReads shouldBe 64
    settings("fukuii.state.archive.max-history-reads = 7").maxHistoryReads shouldBe 7
    Seq(0, 4097).foreach { bad =>
      (the[IllegalArgumentException] thrownBy settings(
        s"fukuii.state.archive.max-history-reads = $bad"
      )).getMessage should include(s"state.archive.max-history-reads ($bad)")
    }
    StateConfig(fukuii()).dropHistory shouldBe false
    StateConfig(fukuii("fukuii.state.archive.drop-history = true")).dropHistory shouldBe true
  }

  it should "let a re-execution cover as many blocks as the history, whatever the history is set to" taggedAs
    UnitTest in {
      StateConfig(fukuii("fukuii.pruning.history = 128")).recovery.maxBlocks shouldBe 128
    }

  it should "keep changesets for the history, raised to reach the finalized block with a margin, up to the bound" taggedAs
    UnitTest in {
      val config = StateConfig(fukuii())
      // a finalized block close behind: the history
      config.retained(1000, Some(BigInt(990))) shouldBe 64
      // the usual lag of a consensus client, 90 blocks: 90 + the margin of 16
      config.retained(1000, Some(BigInt(910))) shouldBe 106
      // finality that has stopped: the bound
      config.retained(5000, Some(BigInt(1000))) shouldBe 512
      // an anchor behind the finalized block, while the node catches up: the history
      config.retained(1000, Some(BigInt(5000))) shouldBe 64
      // a bound below the history is refused when the configuration is read: the history is the least that is kept
      an[IllegalArgumentException] should be thrownBy StateConfig(fukuii("fukuii.state.retention.max-blocks = 32"))
    }

  // User decision, 2026-11-11. A proof-of-work chain has no finalized block to stretch the floor to, and 64 blocks is
  // far less than ETC has been reorganised by: a deeper reorganisation would be refused and the state synced again.
  it should "keep 512 blocks of changesets where there is no finalized block, as on a proof-of-work chain" taggedAs
    UnitTest in {
      val config = StateConfig(fukuii())
      config.retained(anchorNumber = 25000000, finalized = None) shouldBe 512
      config.maxReorgDepth(25000000, None) shouldBe 512
      // the same for a node whose consensus client has not reported a finalized block yet
      config.retained(1000, None) shouldBe 512

      // it is a setting: never below the history, never above the bound
      StateConfig(fukuii("fukuii.state.retention.without-finality = 200")).retained(1000, None) shouldBe 200
      StateConfig(fukuii("fukuii.state.retention.without-finality = 10")).retained(1000, None) shouldBe 64
      an[IllegalArgumentException] should be thrownBy StateConfig(
        fukuii("fukuii.state.retention.without-finality = 1000")
      )
      // and it says nothing where there is a finalized block
      StateConfig(fukuii("fukuii.state.retention.without-finality = 200"))
        .retained(1000, Some(BigInt(910))) shouldBe 106
    }

  it should "resolve the reorg depth to the retention floor, and honour a number only below it" taggedAs UnitTest in {
    val floor = StateConfig(fukuii())
    floor.maxReorgDepth(1000, None) shouldBe 512
    // a reorg at the finalized lag is inside the floor, where a bare history would refuse it
    floor.maxReorgDepth(1000, Some(BigInt(910))) shouldBe 106

    val shallow = StateConfig(fukuii("fukuii.state.reorg.max-depth = 10"))
    shallow.reorgMaxDepth shouldBe ReorgDepth.Fixed(10)
    shallow.maxReorgDepth(1000, Some(BigInt(910))) shouldBe 10

    // deeper than the records reach cannot be honoured
    StateConfig(fukuii("fukuii.state.reorg.max-depth = 5000")).maxReorgDepth(1000, None) shouldBe 512

    // What the store is given as its policy: the configuration's depth; and in the archive mode, which keeps every
    // record, what one plan holds unless a depth is configured. What can be reversed at all is the records' to say.
    def policy(overrides: String): Int =
      PathStateStorage.CommitSettings
        .of(StateConfig(fukuii(overrides)), () => None, PathStateStorage.CommitObserver.Silent)
        .maxReorgDepth(1000, Some(BigInt(910)))
    policy("") shouldBe 106
    policy("fukuii.state.reorg.max-depth = 10") shouldBe 10
    policy("fukuii.pruning.mode = archive") shouldBe HeadMovePlan.MaxBlocks
    HeadMovePlan.MaxBlocks shouldBe 65536
    policy("fukuii.pruning.mode = archive, fukuii.state.reorg.max-depth = 10") shouldBe 10

    an[IllegalArgumentException] should be thrownBy StateConfig(fukuii("fukuii.state.reorg.max-depth = deepest"))
    an[IllegalArgumentException] should be thrownBy StateConfig(fukuii("fukuii.state.reorg.max-depth = 0"))
  }

  it should "take the two pruning modes of the unified layout, and refuse the retired one by name" taggedAs UnitTest in {
    StateConfig(fukuii("""fukuii.pruning.mode = "archive"""")).pruning.mode shouldBe Mode.Archive
    StateConfig(fukuii("""fukuii.pruning.mode = "basic"""")).pruning.mode shouldBe Mode.Basic

    val retired = the[IllegalArgumentException] thrownBy StateConfig(fukuii("""fukuii.pruning.mode = "inmemory""""))
    retired.getMessage should (include("inmemory").and(include("basic")).and(include("archive")))
    an[IllegalArgumentException] should be thrownBy StateConfig(fukuii("""fukuii.pruning.mode = "aggressive""""))
  }
