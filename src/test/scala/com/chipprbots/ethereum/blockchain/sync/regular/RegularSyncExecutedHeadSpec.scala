package com.chipprbots.ethereum.blockchain.sync.regular

import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.testing.Tags.*

/** B-589, B-1107: which head named by the consensus layer moves the fetcher forward. */
class RegularSyncExecutedHeadSpec extends AnyFlatSpec with Matchers with MockFactory:

  private val blocks = BlockHelpers.generateChain(2, BlockHelpers.genesis)
  private val head: BlockHeader = blocks.last.header
  private val sibling: BlockHeader = BlockHelpers.generateChain(2, BlockHelpers.genesis).last.header

  private def executed(inPlace: Boolean, receipts: Boolean, best: BigInt, canonical: Option[BlockHeader]): Boolean =
    val reader = stub[BlockchainReader]
    (() => reader.holdsStateInPlace).when().returns(inPlace)
    reader.hasReceipts.when(head.hash).returns(receipts)
    (() => reader.getBestBlockNumber).when().returns(best)
    (reader.getBlockHeaderByNumber(_: BigInt)).when(head.number.value).returns(canonical)
    RegularSync.executedHead(head, reader)

  "A head on the hash layout" should "count as executed with its receipts stored, before its move is written" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    executed(inPlace = false, receipts = true, best = head.number.value - 1, canonical = None) shouldBe true
    executed(inPlace = false, receipts = false, best = head.number.value - 1, canonical = None) shouldBe false
  }

  "A head on the unified layout" should "not count when its move was refused, though it was executed beside the chain" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    sibling.hash should not be head.hash
    executed(inPlace = true, receipts = true, best = head.number.value, canonical = Some(sibling)) shouldBe false
    executed(inPlace = true, receipts = true, best = head.number.value - 1, canonical = None) shouldBe false
  }

  it should "count when the node stands on it" taggedAs (UnitTest, SyncTest) in {
    executed(inPlace = true, receipts = true, best = head.number.value, canonical = Some(head)) shouldBe true
  }
