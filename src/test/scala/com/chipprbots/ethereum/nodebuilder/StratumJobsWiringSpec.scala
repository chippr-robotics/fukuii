package com.chipprbots.ethereum.nodebuilder

import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.Timeout

import scala.concurrent.Await
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.stratum.job.JobId
import com.chipprbots.ethereum.stratum.job.JobManager
import com.chipprbots.ethereum.stratum.job.JobManagerConfig
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.NetworkType

/** Spec 031 S2 (T023): the stratum JobManager is wired on the real node cake (`StdNode`, the class `App` runs). On
  * Mordor it starts with the node's own generator, pool and topics and answers; on an ETH-family chain it is refused.
  * Without the hidden keys the shipped config turns nothing on.
  */
class StratumJobsWiringSpec extends AnyFlatSpec with Matchers:

  private val chains: Map[String, BlockchainConfig] = Config.blockchains.blockchains

  /** The production node cake with only the chain changed. */
  private class NodeOn(chain: BlockchainConfig) extends StdNode(Config) with EphemBlockchainTestSetup:
    override lazy val ioRuntime: cats.effect.unsafe.IORuntime = cats.effect.unsafe.IORuntime.global
    implicit override def blockchainConfig: BlockchainConfig = chain

  "The stratum JobManager" should "be off in the shipped config" taggedAs UnitTest in {
    new NodeOn(chains("mordor")).stratumJobsConfig shouldBe Right(None)
  }

  it should "start on Mordor with the node's own generator, and answer" taggedAs (UnitTest, ConsensusTest) in {
    val node = new NodeOn(chains("mordor"))
    try
      val manager = node.spawnStratumJobManager(JobManagerConfig.Defaults).fold(fail(_), identity)
      given org.apache.pekko.actor.typed.Scheduler = node.classicSystem.toTyped.scheduler
      given Timeout = Timeout(10.seconds)
      val answer = Await.result(manager.ask[JobManager.LookupResult](JobManager.Lookup(JobId(1L, 1L), _)), 10.seconds)
      answer should (be(JobManager.Unknown).or(be(JobManager.Stale)))
    finally
      // the build pool is shut down as the actor stops (loom W1)
      val _ = Await.result(node.classicSystem.terminate(), 30.seconds)
  }

  it should "be refused on an ETH-family chain" taggedAs UnitTest in {
    val (_, eth) = chains.toSeq.filter(_._2.networkType == NetworkType.ETH).minBy(_._1)
    val node = new NodeOn(eth)
    try
      node.stratumJobsRunnable.isLeft shouldBe true
      node.spawnStratumJobManager(JobManagerConfig.Defaults).isLeft shouldBe true
    finally
      val _ = Await.result(node.classicSystem.terminate(), 30.seconds)
  }

  it should "be found runnable on Mordor before anything binds, with the plain proof-of-work generator's sibling" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val node = new NodeOn(chains("mordor"))
    try
      val (_, generator) = node.stratumJobsRunnable.fold(fail(_), identity)
      generator should not be theSameInstanceAs(node.mining.blockGenerator)
    finally
      val _ = Await.result(node.classicSystem.terminate(), 30.seconds)
  }
