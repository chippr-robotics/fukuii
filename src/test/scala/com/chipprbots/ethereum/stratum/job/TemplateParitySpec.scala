package com.chipprbots.ethereum.stratum.job

import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.pubsub.Topic

import cats.effect.unsafe.IORuntime

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.regular.BlockImportedToTop
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.jsonrpc.EthMiningService
import com.chipprbots.ethereum.jsonrpc.NewBlockImported
import com.chipprbots.ethereum.jsonrpc.PoWPendingSource
import com.chipprbots.ethereum.jsonrpc.SyncingProbe
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S2, T016 (proposer–import parity, `.claude/agent-protocols/proposer-import-parity.md`): a block sealed from
  * a JobManager job is the block import computes for it.
  *
  * The job is made as the node makes it: the JobManager's own generator derived from the node's by
  * [[TemplateSource.siblingGenerator]], built through [[GeneratorTemplateSource]] and pushed by the [[JobManager]] on
  * the head, from the pool's transactions. Then it is sealed (any seal: the mocked seal rules) and imported through
  * `ConsensusAdapter.evaluateBranchBlock`, which checks every header rule and executes the block, holding its state
  * root, receipts root and gas used to the header's. The header is also the one the node's own generator builds for the
  * same parent, transactions, coinbase and timestamp: the block `eth_getWork` would have given for that coinbase.
  */
// scalastyle:off magic.number
class TemplateParitySpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers:
  import StratumTestChain.*

  implicit private val runtime: IORuntime = IORuntime.global

  private def jobOn(chain: StratumTestChain, parent: Block, coinbase: Address): Job =
    val transactions = Seq(chain.transfer(0), chain.storeCoinbase(1))
    val sibling = TemplateSource.siblingGenerator(chain.nodeGenerator).fold(fail(_), identity)
    sibling should not be theSameInstanceAs(chain.nodeGenerator)
    def source(buildContext: ExecutionContext): TemplateSource = new GeneratorTemplateSource(
      chain.blockchainReader,
      sibling,
      SyncingProbe.Never,
      testKit.spawn(pool(transactions)),
      5.seconds,
      testKit.spawn(noOmmers),
      5.seconds,
      system.scheduler,
      buildContext,
      chain.blockchainConfig
    )
    val settings = JobManager.Settings(
      staleThreshold = chain.miningConfig.staleThreshold,
      recommitInterval = PoWPendingSource.recommitIntervalOf(chain.miningConfig.recommitInterval),
      ecip1099BlockNumber = chain.blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong,
      config = JobManagerConfig.Defaults
    )
    val manager = testKit.spawn(
      JobManager(
        settings,
        source,
        () => Some(Etherbase),
        testKit.spawn(Topic[NewBlockImported](s"stratum-parity-${java.util.UUID.randomUUID()}")),
        None,
        () => Some(parent.number.value),
        () => Some(parent),
        new AtomicLong(0L),
        runtime
      )
    )
    val watcher = testKit.createTestProbe[JobManager.JobEvent]()
    manager ! JobManager.Watch(coinbase, watcher.ref)
    watcher.expectMessageType[JobManager.JobIssued](10.seconds).job

  "A block sealed from a JobManager job on Mordor" should "import with the state, receipts and header import computes" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val chain = new StratumTestChain
    val parent = chain.saveParent()
    val job = jobOn(chain, parent, SoloA)
    val template = job.template.block

    template.header.parentHash shouldBe parent.hash
    template.header.beneficiary shouldBe SoloA.bytes
    template.body.transactionList.size shouldBe 2
    job.clean shouldBe true
    job.parentHash shouldBe parent.hash
    job.height shouldBe parent.number.value + 1
    val work = EthMiningService.workPackage(
      template.header,
      chain.blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong
    )
    (job.sealHash, job.seedHash, job.networkTarget) shouldBe (work.powHeaderHash, work.dagSeed, work.target)

    // the node's own generator builds the same header for the same inputs: the block eth_getWork would give
    val byNode = chain.nodeGenerator
      .generateBlockAt(
        parent,
        Seq(chain.transfer(0), chain.storeCoinbase(1)),
        SoloA,
        Nil,
        None,
        Timestamp(chain.clock.now)
      )(using chain.blockchainConfig)
      .pendingBlock
      .block
    template.header shouldBe byNode.header
    template.body shouldBe byNode.body

    val mined = chain.withSeal(template)
    chain.importBlock(mined) shouldBe a[BlockImportedToTop]
    chain.blockchainReader.getBestBlock.map(_.header) shouldBe Some(mined.header)
  }
