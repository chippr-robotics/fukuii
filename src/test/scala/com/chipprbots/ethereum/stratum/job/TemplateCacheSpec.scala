package com.chipprbots.ethereum.stratum.job

import java.time.Instant

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImportedToTop
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.jsonrpc.SyncingProbe
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S2, T015 (research R-03): one template per (head, coinbase), built once and shared, at most `maxCoinbases`
  * solo coinbases a head; and a template built for one coinbase is not a template for another.
  */
// scalastyle:off magic.number
class TemplateCacheSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers:
  import StratumTestChain.*
  import TemplateCache.Request

  implicit private val runtime: IORuntime = IORuntime.global

  private val HeadOne = BlockHash(ByteString(Array.fill[Byte](32)(1)))
  private val HeadTwo = BlockHash(ByteString(Array.fill[Byte](32)(2)))
  private val SoloC = Address(0xc0c0)

  private def jobFor(coinbase: Address): Job =
    val header = Fixtures.Blocks.ValidBlock.header.copy(beneficiary = coinbase.bytes)
    Job.of(JobId(1L, 1L), HeadOne, PendingBlock(Block(header, BlockBody.empty), Nil), 0L, Instant.EPOCH, clean = true)

  "The template cache" should "build a coinbase's template once on a head, and share it after" taggedAs UnitTest in {
    val cache = new TemplateCache(maxCoinbases = 4)
    cache.reset(HeadOne)
    cache.request(SoloA, pool = false) shouldBe Request.Build
    cache.request(SoloA, pool = false) shouldBe Request.Building
    val job = jobFor(SoloA)
    cache.firstFor(SoloA) shouldBe true
    cache.built(SoloA, job)
    cache.firstFor(SoloA) shouldBe false
    cache.request(SoloA, pool = false) shouldBe Request.Ready(job)
  }

  it should "build again after a failed build" taggedAs UnitTest in {
    val cache = new TemplateCache(maxCoinbases = 4)
    cache.reset(HeadOne)
    cache.request(SoloA, pool = false) shouldBe Request.Build
    cache.failed(SoloA)
    cache.request(SoloA, pool = false) shouldBe Request.Build
  }

  it should "refuse the cap + 1th distinct solo coinbase on a head, and count afresh on the next head" taggedAs UnitTest in {
    val cache = new TemplateCache(maxCoinbases = 2)
    cache.reset(HeadOne)
    cache.request(Etherbase, pool = true) shouldBe Request.Build // the pool coinbase is not counted
    cache.request(SoloA, pool = false) shouldBe Request.Build
    cache.request(SoloB, pool = false) shouldBe Request.Build
    cache.soloCoinbases shouldBe 2
    cache.request(SoloC, pool = false) shouldBe Request.Refused(TemplateCache.capReached(2))
    // a coinbase already served on the head is not refused
    cache.request(SoloA, pool = false) shouldBe Request.Building

    cache.reset(HeadTwo)
    cache.soloCoinbases shouldBe 0
    cache.request(SoloC, pool = false) shouldBe Request.Build
    cache.head shouldBe Some(HeadTwo)
  }

  it should "build again only a coinbase that has a template and no build under way" taggedAs UnitTest in {
    val cache = new TemplateCache(maxCoinbases = 4)
    cache.reset(HeadOne)
    cache.request(SoloA, pool = false)
    cache.rebuild(SoloA) shouldBe false // still building
    cache.built(SoloA, jobFor(SoloA))
    cache.rebuild(SoloA) shouldBe true
    cache.rebuild(SoloA) shouldBe false // and now it is building again
    cache.rebuild(SoloB) shouldBe false // never requested
  }

  "A template" should "have a state root of its own coinbase's, and not import as a template for another" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val chain = new StratumTestChain
    val parent = chain.saveParent()
    val sibling = TemplateSource.siblingGenerator(chain.nodeGenerator).fold(fail(_), identity)
    val source = new GeneratorTemplateSource(
      chain.blockchainReader,
      sibling,
      SyncingProbe.Never,
      testKit.spawn(pool(Nil)),
      5.seconds,
      testKit.spawn(noOmmers),
      5.seconds,
      system.scheduler,
      ExecutionContext.global,
      chain.blockchainConfig
    )
    // a transfer, and a creation that stores COINBASE: the state depends on the coinbase beyond its credits
    val inputs = RoundInputs(Seq(chain.transfer(0), chain.storeCoinbase(1)), Nil)
    val at = Timestamp(chain.clock.now)
    def build(coinbase: Address): PendingBlock =
      source.build(parent, inputs, coinbase, at).unsafeRunSync().fold(fail(_), _.template)

    val forA = build(SoloA)
    val forB = build(SoloB)
    forA.block.body.transactionList.size shouldBe 2
    forA.block.header.stateRoot should not be forB.block.header.stateRoot
    // the same transactions, difficulty and gas: only the coinbase differs as built
    forA.block.body shouldBe forB.block.body
    forA.block.header.difficulty shouldBe forB.block.header.difficulty
    forA.block.header.gasUsed shouldBe forB.block.header.gasUsed

    // A's template re-labelled for B is not B's block: import refuses its state root
    val relabelled = forA.block.copy(header = forA.block.header.copy(beneficiary = SoloB.bytes))
    chain.importBlock(chain.withSeal(relabelled)) should not be a[BlockImportedToTop]
    // and A's own imports
    chain.importBlock(chain.withSeal(forA.block)) shouldBe a[BlockImportedToTop]
  }
