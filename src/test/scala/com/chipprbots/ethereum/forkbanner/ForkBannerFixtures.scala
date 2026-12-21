package com.chipprbots.ethereum.forkbanner

import java.time.Instant

import com.typesafe.config.ConfigFactory

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Chains of linked headers and the shipped chain configurations, for the spec 036 tests. */
object ForkBannerFixtures:

  private lazy val shipped = ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()

  /** A shipped chain's configuration: `etc`, `mordor`, `sepolia`, `eth`. */
  def chainConfig(name: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(shipped.getConfig(s"fukuii.blockchains.$name"))

  /** `length` headers, each the parent of the next, the `i`th numbered `first + i` and at `timestampOf(i)`. */
  def chain(length: Int, timestampOf: Int => Long, first: Long = 0): IndexedSeq[BlockHeader] =
    val genesis = Fixtures.Blocks.Genesis.header
    (1 until length).scanLeft(genesis.copy(number = BlockNumber(first), unixTimestamp = Timestamp(timestampOf(0)))) {
      (parent, i) =>
        genesis.copy(
          parentHash = parent.hash,
          number = BlockNumber(first + i),
          unixTimestamp = Timestamp(timestampOf(i))
        )
    }

  /** A genesis header at `timestamp`. */
  def genesisAt(timestamp: Long): BlockHeader =
    Fixtures.Blocks.Genesis.header.copy(number = BlockNumber(0), unixTimestamp = Timestamp(timestamp))

  /** Reads a header's parent from `headers`, as the node's store would. */
  def parentsIn(headers: Seq[BlockHeader]): BlockHeader => Option[BlockHeader] =
    val byHash = headers.map(h => h.hash -> h).toMap
    h => byHash.get(h.parentHash)

  def crossing(
      forks: Seq[String] = Seq("Wasp"),
      network: String = "etc",
      chainId: BigInt = 61,
      number: BigInt = 23456789,
      timestamp: Long = 1797000000L,
      forkIdBefore: String = "0xbe46d57c (next 23456789)",
      forkIdAfter: String = "0x7fd1bb25 (next 0)"
  ): ForkCrossing =
    ForkCrossing(
      forks = forks,
      network = network,
      chainId = chainId,
      number = number,
      hash = "0x" + "ab12" * 16,
      timestamp = timestamp,
      forkIdBefore = forkIdBefore,
      forkIdAfter = forkIdAfter,
      seenAt = Instant.ofEpochSecond(timestamp + 2),
      live = true
    )
