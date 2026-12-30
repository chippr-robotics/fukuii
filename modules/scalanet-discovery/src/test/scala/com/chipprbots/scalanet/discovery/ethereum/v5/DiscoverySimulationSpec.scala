package com.chipprbots.scalanet.discovery.ethereum.v5

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** One case of [[DiscoverySimulation]], small enough for every run of the tests. */
class DiscoverySimulationSpec extends AnyFlatSpec with Matchers:

  "A search for both others of a chain of 4 among 900 nodes" should "take less than a minute" in {
    (1 to 4).foreach { seed =>
      withClue(s"seed $seed: ") {
        val outcome =
          DiscoverySimulation.search(DiscoverySimulation.ChainOf4, 2, DiscoverySimulation.Tables.New, seed)
        outcome.timeForAll should be < 60.seconds
      }
    }
  }
