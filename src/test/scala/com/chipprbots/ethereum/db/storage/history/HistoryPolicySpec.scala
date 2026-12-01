package com.chipprbots.ethereum.db.storage.history

import org.apache.pekko.util.ByteString

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Hex
import com.chipprbots.ethereum.utils.HistoryPoint

/** Spec 018 T294 (C9a PR3): `fukuii.history.chain` on every chain. The values and their go-ethereum aliases parse; each
  * ETH named point is go-ethereum's (`core/history/historymode.go` staticPrunePoints, master 6fe8b63d41, byte-checked
  * 2026-11-30), on the chain file whose genesis is go-ethereum's for that network (`params.{Mainnet,Sepolia,Hoodi}
  * GenesisHash`); a named mode a chain has no point for, and a malformed custom point, are refused with a message
  * naming the value.
  *
  * The ETC `spiral` points (T329, signed by forge 2026-11-30 in `baselines/c9-etc-history-points.md`) are in the ETC
  * and Mordor chain files (PR4, T302's ETC half): the hash only, the number read from `spiral-block-number` (F-W1).
  * `spiral` resolves there and nowhere else.
  */
class HistoryPolicySpec extends AnyFlatSpec with Matchers:

  private lazy val shippedRoot: TypesafeConfig =
    ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()
  private def rawChain(chain: String): TypesafeConfig = shippedRoot.getConfig(s"fukuii.blockchains.$chain")
  private def shipped(chain: String): BlockchainConfig = BlockchainConfig.fromRawConfig(rawChain(chain))

  private def h(hex: String): ByteString = ByteString(Hex.decode(hex.stripPrefix("0x")))

  /** go-ethereum's table, as copied into plan.md "The ETH named points, verified" (beacon, 2026-11-30). */
  private val gethTable: Map[String, Map[String, (BigInt, String)]] = Map(
    "eth" -> Map(
      "merge" -> (BigInt(15537393), "0x55b11b918355b1ef9c5db810302ebad0bf2544255b530cdce90674d5887bb286"),
      "prague" -> (BigInt(22431084), "0x50c8cab760b2948349c590461b166773c45d8f4858cccf5a43025ab2960152e8"),
      "osaka" -> (BigInt(23935694), "0x8281db4990564caca17e620a70847c7b001ad70cd7bb5e64aa78adea16747677")
    ),
    "sepolia" -> Map(
      "merge" -> (BigInt(1450409), "0x229f6b18ca1552f1d5146deceb5387333f40dc6275aebee3f2c5c4ece07d02db"),
      "prague" -> (BigInt(7836331), "0xe6571beb68bf24dbd8a6ba354518996920c55a3f8d8fdca423e391b8ad071f22"),
      "osaka" -> (BigInt(9408577), "0xae5366ffdd520588a2a1c01e179c127903eac47e781602368ff88308a5583208")
    ),
    "hoodi" -> Map(
      "prague" -> (BigInt(60412), "0x1562792812ef418eaafc8f1f093d84d9634971e9dd6b0771302eb5b9fd4d2c46"),
      "osaka" -> (BigInt(1507304), "0xff88199acc4b4e29b6129b2fe691e4c84c1bfde3b75727eba2ec2dde89847d24")
    )
  )

  /** go-ethereum `params/config.go`: the genesis hashes its table is keyed by. */
  private val gethGenesis: Map[String, String] = Map(
    "eth" -> "d4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3",
    "sepolia" -> "25a5cc106eea7138acab33231d7160d69cb777ee0c2c553fcddf5138993e6dd9",
    "hoodi" -> "bbe312868b376a3001692a646dd2d7d1e4406380dfd86b98aa8a34d1557c971b"
  )

  private def resolved(raw: String, chain: String): Either[String, HistoryPolicy] =
    HistoryPolicy.of(raw, chain, shipped(chain))

  private def refusal(raw: String, chain: String): String =
    resolved(raw, chain).left.getOrElse(fail(s"'$raw' on $chain was accepted"))

  "HistoryPolicy.parse" should "read none, pivot, the named modes and a custom point" taggedAs UnitTest in {
    HistoryPolicy.parse("none") shouldBe Right(HistoryPolicy.Setting.All)
    HistoryPolicy.parse("pivot") shouldBe Right(HistoryPolicy.Setting.UsePivot)
    Seq("merge", "prague", "osaka", "spiral").foreach { name =>
      HistoryPolicy.parse(name) shouldBe Right(HistoryPolicy.Setting.Named(name))
    }
    val hash = "0x" + "ab" * 32
    HistoryPolicy.parse(s"1234:$hash") shouldBe Right(HistoryPolicy.Setting.Custom(BigInt(1234), h(hash)))
    HistoryPolicy.parse(s" 1234 : ${hash.drop(2)} ") shouldBe Right(HistoryPolicy.Setting.Custom(BigInt(1234), h(hash)))
  }

  it should "take go-ethereum's spellings as aliases" taggedAs UnitTest in {
    HistoryPolicy.parse("all") shouldBe Right(HistoryPolicy.Setting.All)
    HistoryPolicy.parse("postmerge") shouldBe Right(HistoryPolicy.Setting.Named("merge"))
    HistoryPolicy.parse("postprague") shouldBe Right(HistoryPolicy.Setting.Named("prague"))
    HistoryPolicy.parse("postosaka") shouldBe Right(HistoryPolicy.Setting.Named("osaka"))
    HistoryPolicy.parse("PostMerge") shouldBe Right(HistoryPolicy.Setting.Named("merge"))
  }

  it should "refuse a custom point without a hash, at block 0, with a zero hash or a broken hash, naming the value" taggedAs UnitTest in {
    def refused(raw: String, words: String*): Unit =
      val message = HistoryPolicy.parse(raw).left.getOrElse(fail(s"'$raw' was accepted"))
      message should include(raw.trim)
      words.foreach(w => message should include(w))
    refused("15537393", "needs its block hash")
    refused("0:0x" + "ab" * 32, "above the genesis block")
    refused("12:0x" + "00" * 32, "not zero")
    refused("12:0xabcd", "not 32 bytes")
    refused("x12:0x" + "ab" * 32, "not a number")
  }

  it should "refuse a mode it does not know, amsterdam included, naming it and listing the modes" taggedAs UnitTest in {
    Seq("amsterdam", "postamsterdam", "olympia", "mystique", "keepall", "").foreach { raw =>
      val message = HistoryPolicy.parse(raw).left.getOrElse(fail(s"'$raw' was accepted"))
      message should include(s"\"$raw\"")
      message should include("none, merge, prague, osaka, spiral, pivot")
    }
  }

  "The ETH chain files" should "hold exactly go-ethereum's named points, number and hash" taggedAs UnitTest in {
    gethTable.foreach { case (chain, points) =>
      withClue(s"$chain: ") {
        shipped(chain).historyPoints shouldBe points.map { case (name, (n, hash)) => name -> HistoryPoint(n, h(hash)) }
      }
    }
  }

  it should "resolve each named mode, and its alias, to go-ethereum's point" taggedAs UnitTest in {
    for
      (chain, points) <- gethTable
      (name, (n, hash)) <- points
      raw <- Seq(name, s"post$name")
    do
      withClue(s"$raw on $chain: ") {
        resolved(raw, chain) shouldBe Right(HistoryPolicy.Point(HistoryCutoff(n, h(hash)), Some(name)))
      }
  }

  // The genesis is loaded as a node loads it, on each state layout (the only case of this spec that reads a store)
  for layout <- EphemOnLayout.Both do
    it should s"be the chain files of go-ethereum's networks: each genesis is the one its table is keyed by ${EphemOnLayout
        .name(layout)}" taggedAs UnitTest in {
      gethGenesis.foreach { case (chain, expected) =>
        withClue(s"$chain: ") {
          val node = new EphemOnLayout:
            def pathLive: Boolean = layout
          given BlockchainConfig = shipped(chain)
          GenesisDataLoader
            .over(node.blockchainReader, node.blockchainWriter, node.storagesInstance.storages)
            .loadGenesisData()
          val genesis = node.blockchainReader.getBlockHeaderByNumber(0).getOrElse(fail("no genesis loaded"))
          Hex.toHexString(genesis.hash.value.toArray) shouldBe expected
        }
      }
    }

  it should "say the mainnet merge point is go-ethereum's, the terminal proof-of-work block" taggedAs UnitTest in {
    // Beacon's T294 note, checked 2026-11-30 against a public mainnet endpoint (eth_getBlockByNumber): block 15,537,393
    // has the hash above and difficulty 11,055,787,484,078,698 (proof of work); block 15,537,394 (0x56a9bb03...a664) has
    // difficulty 0, the first proof-of-stake block. So the `merge` mode keeps one proof-of-work block, as go-ethereum's.
    val raw = rawChain("eth").getConfig("history-cutoffs.merge")
    raw.getString("number") shouldBe "15537393"
    val conf = scala.io.Source.fromResource("conf/base/chains/eth-chain.conf").mkString
    conf should include("go-ethereum's merge point: block 15537393 is the terminal proof-of-work block")
  }

  /** T329's signed points (`baselines/c9-etc-history-points.md`): the first block kept, its hash, on each chain. */
  private val spiralPoints: Map[String, (BigInt, String)] = Map(
    "etc" -> (BigInt(19250000), "0xf302cfb92fd618dac5c69ba85acc945e55d1df63ad60b02d58e217af2b909a68"),
    "mordor" -> (BigInt(9957000), "0x159fd662290149137adfc05f6080ba0939e3814c9ee5dbe1eab8761ab4145724")
  )

  "The ETC and Mordor chain files" should "hold exactly T329's signed spiral point, and no other" taggedAs UnitTest in {
    spiralPoints.foreach { case (chain, (n, hash)) =>
      withClue(s"$chain: ") {
        shipped(chain).historyPoints shouldBe Map("spiral" -> HistoryPoint(n, h(hash)))
      }
    }
  }

  it should "take the number from spiral-block-number: the file holds the hash only (F-W1)" taggedAs UnitTest in {
    spiralPoints.foreach { case (chain, (n, _)) =>
      withClue(s"$chain: ") {
        val raw = rawChain(chain)
        raw.hasPath("history-cutoffs.spiral.number") shouldBe false
        BigInt(raw.getString("spiral-block-number")) shouldBe n
        shipped(chain).forkBlockNumbers.spiralBlockNumber shouldBe n
      }
    }
  }

  it should "resolve spiral to that point, on ETC and Mordor only" taggedAs UnitTest in {
    spiralPoints.foreach { case (chain, (n, hash)) =>
      withClue(s"$chain: ") {
        resolved("spiral", chain) shouldBe Right(HistoryPolicy.Point(HistoryCutoff(n, h(hash)), Some("spiral")))
        resolved("Spiral", chain) shouldBe Right(HistoryPolicy.Point(HistoryCutoff(n, h(hash)), Some("spiral")))
      }
    }
    Seq("eth", "sepolia", "hoodi", "gorgoroth").foreach { chain =>
      withClue(s"$chain: ")(refusal("spiral", chain) should include(s"no spiral point on this chain ($chain"))
    }
  }

  "A named mode a chain has no point for" should "be refused, with one rule for every chain" taggedAs UnitTest in {
    val cases = Seq(
      "merge" -> "hoodi",
      "postmerge" -> "hoodi",
      "merge" -> "etc",
      "merge" -> "mordor",
      "spiral" -> "sepolia",
      "spiral" -> "eth",
      "osaka" -> "etc",
      "merge" -> "gorgoroth",
      "prague" -> "gorgoroth",
      "spiral" -> "gorgoroth",
      "spiral" -> "hoodi",
      "prague" -> "mordor"
    )
    cases.foreach { case (raw, chain) =>
      withClue(s"$raw on $chain: ") {
        val message = refusal(raw, chain)
        message should include("fukuii.history.chain")
        message should include(s"no ${HistoryPolicy.Aliases.getOrElse(raw, raw)} point on this chain ($chain")
      }
    }
  }

  it should "leave none, a custom point and pivot to every chain" taggedAs UnitTest in {
    Seq("eth", "sepolia", "hoodi", "etc", "mordor", "gorgoroth").foreach { chain =>
      resolved("none", chain) shouldBe Right(HistoryPolicy.KeepAll)
      resolved("pivot", chain) shouldBe Right(HistoryPolicy.Pivot)
      resolved("7:0x" + "cd" * 32, chain) shouldBe Right(
        HistoryPolicy.Point(HistoryCutoff(7, h("cd" * 32)), name = None)
      )
    }
  }

  "A chain file's point" should "take its number from the chain's fork key where there is one (F-W1)" taggedAs UnitTest in {
    val hash = "0x" + "5a" * 32
    def withPoint(point: String): TypesafeConfig =
      ConfigFactory.parseString(s"history-cutoffs { spiral { $point } }").withFallback(rawChain("mordor"))
    val mordor = shipped("mordor")
    // the number is spiral-block-number's: it is written nowhere else
    BlockchainConfig.fromRawConfig(withPoint(s"""hash = "$hash"""")).historyPoints shouldBe Map(
      "spiral" -> HistoryPoint(mordor.forkBlockNumbers.spiralBlockNumber, h(hash))
    )
    mordor.forkBlockNumbers.spiralBlockNumber shouldBe BigInt(9957000)
    // a number written beside the fork key must equal it
    val drifted = the[IllegalArgumentException] thrownBy
      BlockchainConfig.fromRawConfig(withPoint(s"""number = "9957001", hash = "$hash""""))
    drifted.getMessage should include("spiral-block-number is 9957000")
  }

  it should "refuse an unknown name, a missing number and a broken hash at load" taggedAs UnitTest in {
    def loading(block: String): IllegalArgumentException =
      the[IllegalArgumentException] thrownBy BlockchainConfig.fromRawConfig(
        // over a chain file with no points, so nothing of the block is filled in from the fallback
        ConfigFactory.parseString(s"history-cutoffs { $block }").withFallback(rawChain("etc"))
      )
    loading(s"""amsterdam { number = "1", hash = "0x${"ab" * 32}" }""").getMessage should include("not a history point")
    loading(s"""merge { hash = "0x${"ab" * 32}" }""").getMessage should include("has no number")
    loading("""merge { number = "5", hash = "0x1234" }""").getMessage should include("32-byte block hash")
    loading(s"""merge { number = "0", hash = "0x${"ab" * 32}" }""").getMessage should include("above the genesis")
  }

  "HistoryCutoff.contradictedBy" should "be a header at the checked block with another hash, and nothing else" taggedAs UnitTest in {
    val header = com.chipprbots.ethereum.Fixtures.Blocks.Block3125369.header
    val n = header.number.value
    HistoryCutoff(n, header.hash.value).contradictedBy(header) shouldBe false
    HistoryCutoff(n, h("77" * 32)).contradictedBy(header) shouldBe true
    HistoryCutoff(n + 1, h("77" * 32)).contradictedBy(header) shouldBe false // another height
    // pivot's cutoff P + 1 is checked at P, the anchor
    HistoryCutoff(n + 1, header.hash.value, anchored = true).contradictedBy(header) shouldBe false
    HistoryCutoff(n + 1, h("77" * 32), anchored = true).contradictedBy(header) shouldBe true
  }

  "HistoryCutoff" should "be stored and read back, anchored or not" taggedAs UnitTest in {
    val point = HistoryCutoff(BigInt(1450409), h(gethTable("sepolia")("merge")._2))
    HistoryCutoff.decode(point.encode) shouldBe point
    point.checkAt shouldBe BigInt(1450409)
    val anchored = HistoryCutoff(BigInt(101), h("ef" * 32), anchored = true)
    anchored.encode should endWith(":anchor")
    HistoryCutoff.decode(anchored.encode) shouldBe anchored
    anchored.checkAt shouldBe BigInt(100)
    an[IllegalStateException] should be thrownBy HistoryCutoff.decode("12")
    an[IllegalStateException] should be thrownBy HistoryCutoff.decode("12:0xab:anchor")
  }
