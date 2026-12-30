package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.concurrent.atomic.AtomicReference

import org.json4s.JsonAST.JObject
import org.json4s.JsonAST.JString
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.ByteStringUtils

/** B-739: the MCP `get_block` tool answers `latest`, its default, from the best header, as it answers by hash and by
  * number. After SNAP's pivot bootstrap the best block's header is stored and its body is not
  * (`BlockchainReader.getBestBlockHeader`); `latest` read the whole block and said "Block not found" there.
  */
class GetBlockToolSpec extends AnyFlatSpec with Matchers:

  private trait HeaderOnlyBest extends EphemBlockchainTestSetup:
    val pivot = Fixtures.Blocks.ValidBlock.header
    blockchainWriter.storeBlockHeader(pivot).commit()
    storagesInstance.storages.appStateStorage.putBestBlockInfo(BlockInfo(pivot.hash.value, pivot.number.value)).commit()

    val deps: McpDependencies = McpDependencies(
      peerManager = null,
      syncController = null,
      blockchainReader = blockchainReader,
      blockchainConfig = blockchainConfig,
      nodeStatusHolder = new AtomicReference(null),
      transactionMappingStorage = storagesInstance.storages.transactionMappingStorage,
      scheduler = null
    )

    def answer(block: Option[String]): String =
      GetBlockTool.execute(block.map(b => JObject("block" -> JString(b))), deps).map(_.text).unsafeRunSync()

  "get_block" should "answer latest from the best header while the best block has no body (SNAP pivot)" taggedAs (
    UnitTest,
    RPCTest
  ) in new HeaderOnlyBest:
    blockchainReader.getBestBlock shouldBe None
    val byHash: String = answer(Some("0x" + ByteStringUtils.hash2string(pivot.hash.value)))
    byHash should include(s"Block #${pivot.number}:")
    answer(Some("latest")) shouldBe byHash
    // `latest` is the default
    answer(None) shouldBe byHash
