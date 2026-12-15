package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit

import cats.effect.IO

import org.scalamock.scalatest.AsyncMockFactory

import com.chipprbots.ethereum.ByteGenerators
import com.chipprbots.ethereum.FlatSpecBase
import com.chipprbots.ethereum.SpecFixtures
import com.chipprbots.ethereum.consensus.mining.Mining
import com.chipprbots.ethereum.consensus.pow.EthashConfig
import com.chipprbots.ethereum.consensus.pow.miners.MockedMiner.MineBlocks
import com.chipprbots.ethereum.consensus.pow.miners.MockedMiner.MockedMinerResponses.MiningOrdered
import com.chipprbots.ethereum.jsonrpc.QAService.*
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.testing.Tags.*

class QAServiceSpec
    extends ScalaTestWithActorTestKit
    with FlatSpecBase
    with SpecFixtures
    with ByteGenerators
    with AsyncMockFactory:

  "QAService" should "send msg to miner and return miner's response" taggedAs (UnitTest, RPCTest) in testCaseM[IO] {
    fixture =>
      import fixture.*
      testMining.askMiner
        .expects(mineBlocksMsg)
        .returning(IO.pure(MiningOrdered))
        .atLeastOnce()

      qaService.mineBlocks(mineBlocksReq).map(_ shouldBe Right(MineBlocksResponse(MiningOrdered)))
  }

  it should "send msg to miner and return InternalError taggedAs (UnitTest, RPCTest) in case of problems" in testCaseM[
    IO
  ] { fixture =>
    import fixture.*
    testMining.askMiner
      .expects(mineBlocksMsg)
      .returning(IO.raiseError(new ClassCastException("error")))
      .atLeastOnce()

    qaService.mineBlocks(mineBlocksReq).map(_ shouldBe Left(JsonRpcError.InternalError))
  }

  // spec 023 S5b-2: nothing is mined while the node is fenced; the miner is not asked (the mock would fail on it)
  it should "refuse qa_mineBlocks with -32021 while the node is fenced, and ask the miner after the unfence (S5b-2)" taggedAs (
    UnitTest,
    RPCTest
  ) in testCaseM[IO] { fixture =>
    import fixture.*
    fence.raise() shouldBe true
    qaService.mineBlocks(mineBlocksReq).flatMap { refused =>
      refused shouldBe Left(JsonRpcError.IngestFenced)
      fence.lower() shouldBe true
      testMining.askMiner.expects(mineBlocksMsg).returning(IO.pure(MiningOrdered)).once()
      qaService.mineBlocks(mineBlocksReq).map(_ shouldBe Right(MineBlocksResponse(MiningOrdered)))
    }
  }

  class Fixture extends BlockchainConfigBuilder with com.chipprbots.ethereum.TestInstanceConfigProvider:
    protected trait TestMining extends Mining:
      override type Config = EthashConfig

    lazy val testMining: TestMining = mock[TestMining]

    // the node's fence (spec 023 S5b-2): a test raises it
    val fence: com.chipprbots.ethereum.utils.FenceSignal = new com.chipprbots.ethereum.utils.FenceSignal

    lazy val qaService = new QAService(
      testMining,
      fence
    )

    lazy val mineBlocksReq: MineBlocksRequest = MineBlocksRequest(1, true, None)
    lazy val mineBlocksMsg: MineBlocks =
      MineBlocks(mineBlocksReq.numBlocks, mineBlocksReq.withTransactions, mineBlocksReq.parentBlock)
    val fakeChainId: Byte = 42.toByte

  def createFixture(): Fixture = new Fixture
