package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.mining.CoinbaseProvider
import com.chipprbots.ethereum.consensus.mining.ifEthash
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.jsonrpc.EthMiningService.*
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.stratum.job.GeneratorTemplateSource
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.job.JobManager
import com.chipprbots.ethereum.stratum.job.JobManagerConfig
import com.chipprbots.ethereum.stratum.job.StratumTestChain
import com.chipprbots.ethereum.stratum.job.TemplateSource
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.Config

/** Spec 031 S2, T017: `eth_getWork` and `eth_submitWork` answer the same with a stratum JobManager running beside them
  * as without one, and the node generator's prepared work is the same.
  *
  * The same scenario runs twice on two fresh Mordor nodes with the real proof-of-work generator at one fixed clock:
  * once alone, and once after a JobManager has built its jobs on the same head for the etherbase and three solo
  * coinbases from the same pool. Each run reads work, submits a solution for it, submits it again, and reads the
  * generator's prepared work and pending block. The two runs must observe the same.
  *
  * The generator's prepared work is read without being taken (B-625, B-637): `getPrepared` leaves a block where it is,
  * so a solution submitted again is answered true and imported once (B-639). Tasks T017 and research R-02 call the
  * cache "take-once"; it has not been since B-625, and this pins what it is.
  *
  * And the discriminating case: a solution for a JobManager job's seal hash is not taken by `eth_submitWork`. The jobs
  * are built by the JobManager's own generator, so the node's never holds them.
  */
// scalastyle:off magic.number
class EthGetWorkUnchangedSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers:
  import StratumTestChain.*

  implicit private val runtime: IORuntime = IORuntime.global
  implicit private val classicSystem: ActorSystem = system.toClassic

  private val Nonce = ByteString(Hex.decode("0102030405060708"))
  private val MixHash = ByteString(Hex.decode("11" * 32))

  /** What a miner and a reader of the generator see in one run. */
  final private case class Observed(
      work: GetWorkResponse,
      submitted: Boolean,
      submittedAgain: Boolean,
      imported: Seq[Block],
      prepared: Option[PendingBlock],
      pending: Option[PendingBlock]
  )

  private def jobsOn(chain: StratumTestChain, parent: Block, run: Run): Seq[Job] =
    val sibling = TemplateSource.siblingGenerator(chain.nodeGenerator).fold(fail(_), identity)
    def source(buildContext: ExecutionContext): TemplateSource = new GeneratorTemplateSource(
      chain.blockchainReader,
      sibling,
      SyncingProbe.Never,
      run.pool,
      5.seconds,
      run.ommers,
      5.seconds,
      system.scheduler,
      buildContext,
      chain.blockchainConfig
    )
    val settings = JobManager.Settings(
      staleThreshold = chain.miningConfig.staleThreshold,
      recommitInterval = PoWPendingSource.recommitIntervalOf(chain.miningConfig.recommitInterval),
      ecip1099BlockNumber = chain.blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong,
      config = JobManagerConfig.Defaults.copy(measureCoinbases = 3)
    )
    val manager = testKit.spawn(
      JobManager(
        settings,
        source,
        () => Some(Etherbase),
        testKit.spawn(Topic[NewBlockImported](s"stratum-unchanged-${java.util.UUID.randomUUID()}")),
        None,
        () => Some(parent.number.value),
        () => Some(parent),
        new AtomicLong(0L),
        runtime
      )
    )
    val watcher = testKit.createTestProbe[JobManager.JobEvent]()
    (Etherbase +: JobManager.measurementCoinbases(3)).map { coinbase =>
      manager ! JobManager.Watch(coinbase, watcher.ref)
      watcher.expectMessageType[JobManager.JobIssued](10.seconds).job
    }

  final private class Run(val chain: StratumTestChain):
    val pool: ActorRef[PendingTransactionsManager.Command] =
      testKit.spawn(StratumTestChain.pool(Seq(chain.transfer(0), chain.storeCoinbase(1))))
    val ommers: ActorRef[OmmersPool.Command] = testKit.spawn(noOmmers)
    val sync: TestProbe[SyncController.Command] = testKit.createTestProbe[SyncController.Command]()
    val coinbaseProvider = new CoinbaseProvider(Etherbase)
    val jsonRpcConfig: com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig =
      com.chipprbots.ethereum.jsonrpc.server.controllers.JsonRpcBaseController.JsonRpcConfig(
        Config.config,
        (new com.chipprbots.ethereum.nodebuilder.ApisBuilder {}).available
      )
    val pendingSource: PendingSource = chain.mining.ifEthash[PendingSource](ethash =>
      new PoWPendingSource(
        chain.blockchainReader,
        ethash,
        ommers,
        pool,
        5.seconds,
        coinbaseProvider,
        classicSystem,
        chain.blockchainConfig,
        runtime
      )
    )(PendingSource.Unavailable)
    val service = new EthMiningService(
      chain.blockchainReader,
      chain.mining,
      jsonRpcConfig,
      sync.ref,
      chain,
      coinbaseProvider,
      pendingSource
    )

    def submit(sealHash: ByteString): Boolean =
      service
        .submitWork(SubmitWorkRequest(Nonce, sealHash, MixHash))
        .unsafeRunSync()
        .fold(e => fail(e.toString), _.success)

    def imported(): Seq[Block] =
      sync.receiveMessages(1, 5.seconds).collect {
        case SyncController.WrappedSyncProtocol(SyncProtocol.MinedBlock(block)) => block
      }

  private def scenario(withJobManager: Boolean): (Observed, Seq[Job], Run) =
    val run = new Run(new StratumTestChain)
    val parent = run.chain.saveParent()
    val jobs = if withJobManager then jobsOn(run.chain, parent, run) else Nil
    val work = run.service.getWork(GetWorkRequest()).unsafeRunSync().fold(e => fail(e.toString), identity)
    val submitted = run.submit(work.powHeaderHash)
    val imported = run.imported()
    val submittedAgain = run.submit(work.powHeaderHash)
    // a solution sent again is not imported again (B-639)
    run.sync.expectNoMessage(300.millis)
    val observed = Observed(
      work,
      submitted,
      submittedAgain,
      imported,
      run.chain.nodeGenerator.getPrepared(work.powHeaderHash),
      run.chain.nodeGenerator.getPendingBlock
    )
    (observed, jobs, run)

  "eth_getWork and eth_submitWork" should "answer the same with a stratum JobManager running as without one" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val (alone, _, _) = scenario(withJobManager = false)
    val (beside, jobs, run) = scenario(withJobManager = true)

    jobs.size shouldBe 4
    beside shouldBe alone
    alone.submitted shouldBe true
    alone.submittedAgain shouldBe true
    alone.imported.size shouldBe 1
    // the prepared work is read, not taken
    alone.prepared.map(_.block.header.beneficiary) shouldBe Some(Etherbase.bytes)

    // the JobManager's job for the etherbase is the node's work: the same block, built by the same code
    jobs.head.sealHash shouldBe alone.work.powHeaderHash
    // but it was not taken from the node's generator: the node's holds the getWork block only, and no solo job
    jobs.tail.foreach { job =>
      run.chain.nodeGenerator.getPrepared(job.sealHash) shouldBe None
      run.submit(job.sealHash) shouldBe false
    }
    run.sync.expectNoMessage(300.millis)
  }
