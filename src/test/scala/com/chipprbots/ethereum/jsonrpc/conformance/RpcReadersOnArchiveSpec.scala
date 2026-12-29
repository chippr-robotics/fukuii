package com.chipprbots.ethereum.jsonrpc.conformance

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.json4s.*
import org.scalatest.flatspec.AnyFlatSpecLike

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.jsonrpc.BlockParam
import com.chipprbots.ethereum.jsonrpc.DebugTracingService.TraceBlockByNumberRequest
import com.chipprbots.ethereum.jsonrpc.DebugTracingService.TraceConfig
import com.chipprbots.ethereum.jsonrpc.DebugTracingService.TraceTransactionRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.StateRead
import com.chipprbots.ethereum.jsonrpc.TraceService.TraceBlockRequest
import com.chipprbots.ethereum.jsonrpc.TraceService.TraceFilterRequest
import com.chipprbots.ethereum.ledger.rootOnceSaved
import com.chipprbots.ethereum.mpt.NibblePath
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 data-model 15.9 (B-1149): the readers behind RPC on an archive answer about '''every''' block of the chain
  * what they answer from the hash store, by way of the state history.
  *
  * The archive's records lead one block back (`archive.view-reach = 1`), where the shipped 1,024 would reach over this
  * whole chain: whatever is answered further behind the head is answered by the history.
  */
class RpcReadersOnArchiveSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with RpcReadersCompared:

  private given IORuntime = IORuntime.global

  override protected def tuned(config: StateConfig): StateConfig =
    config.copy(pruning = config.pruning.copy(mode = StateConfig.Mode.Archive), archiveViewReach = 1)

  /** Every block but the head, from the genesis. */
  override protected lazy val behind: Seq[BigInt] = BigInt(0).until(head.header.number.value)
  private lazy val some: Seq[BigInt] = behind.filter(_ % 9 == 0) :+ behind.last

  "The readers behind RPC on an archive" should "answer balance, nonce, code and storage at every height as the hash store does" taggedAs
    (UnitTest, RPCTest) in {
      behind.size should be > 40
      var differsFromHead = 0
      behind.foreach { number =>
        val at = hex(number)
        accounts.foreach { address =>
          val balance = bothAnswer("eth_getBalance", JString(address), at)
          (balance \ "error") shouldBe JNothing
          if balance != ask(onPositions, "eth_getBalance", JString(address), JString("latest")) then
            differsFromHead += 1
          bothAnswer("eth_getTransactionCount", JString(address), at)
          bothAnswer("eth_getCode", JString(address), at)
          (0 to 1).foreach(slot => bothAnswer("eth_getStorageAt", JString(address), hex(slot), at))
        }
      }
      differsFromHead should be > 0
    }

  it should "prove accounts and slots at every height, against the root in the header" taggedAs (UnitTest, RPCTest) in {
    val absent = "0x" + "5a" * 20
    behind.foreach { number =>
      val header = onHashes.blockchainReader.getBlockHeaderByNumber(number).get
      (accounts :+ absent).foreach { address =>
        withClue(s"eth_getProof $address at $number: ") {
          val fromPositions = proof(onPositions, address, 0 to 2, BlockParam.WithNumber(number))
          fromPositions shouldBe proof(onHashes, address, 0 to 2, BlockParam.WithHash(header.hash.value))
          val nodes = fromPositions.toOption.get.accountProof
          ByteString(kec256(nodes.head.toArray)) shouldBe header.stateRoot.value
        }
      }
    }
  }

  it should "refuse a request for more slots than one may ask for, and answer one for as many" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val at = BlockParam.WithNumber(behind.last)
    proof(onPositions, accounts.head, 1 to 1025, at) shouldBe
      Left(JsonRpcError.InvalidParams("too many storage keys requested (max 1024, got 1025)"))
    proof(onPositions, accounts.head, 1 to 1024, at).map(_.storageProof.size) shouldBe Right(1024)
    def values(of: Seq[Int]) =
      val entries = accounts.take(of.size).zip(of).map { (address, slots) =>
        address -> JArray((1 to slots).map(slot => hex(slot)).toList)
      }
      ask(onPositions, "eth_getStorageValues", JObject(entries.toList), hex(behind.last))
    (values(Seq(1000, 25)) \ "error" \ "code") shouldBe JInt(-38026)
    (values(Seq(1000, 25)) \ "error" \ "message") shouldBe JString("too many slots (max 1024)")
    (values(Seq(1000, 24)) \ "error") shouldBe JNothing
  }

  it should "execute eth_call, eth_estimateGas, eth_createAccessList and eth_simulateV1 as the hash store does" taggedAs
    (UnitTest, RPCTest) in {
      val from = accounts.head
      var executed = 0
      some.foreach { number =>
        val at = hex(number)
        accounts.foreach { to =>
          val call = JObject("from" -> JString(from), "to" -> JString(to), "data" -> JString("0x"))
          if (bothAnswer("eth_call", call, at) \ "result") != JNothing then executed += 1
          bothAnswer("eth_estimateGas", call, at)
          bothAnswer("eth_createAccessList", call, at)
        }
        val transfer = s"""{"from":"${accounts.head}","to":"${accounts(1)}","value":"0x1"}"""
        val payload = s"""{"blockStateCalls":[{"calls":[$transfer]},{"calls":[$transfer,$transfer]}]}"""
        simulate(onPositions, payload, at) shouldBe simulate(onHashes, payload, at)
      }
      executed should be > 0
    }

  it should "trace each block on its parent's state, a transaction and the whole chain, as the hash store does" taggedAs
    (UnitTest, RPCTest) in {
      val withTransactions = RpcCompatNode.blocks.filter(_.body.transactionList.nonEmpty)
      withTransactions.foreach { block =>
        val at = BlockParam.WithNumber(block.header.number.value)
        withClue(s"block ${block.header.number.value}: ") {
          val ofBlock = debug(onPositions).traceBlockByNumber(TraceBlockByNumberRequest(at)).unsafeRunSync()
          ofBlock shouldBe debug(onHashes).traceBlockByNumber(TraceBlockByNumberRequest(at)).unsafeRunSync()
          ofBlock.map(_.results.size) shouldBe Right(block.body.transactionList.size)
          val hash = block.body.transactionList.last.hash.value
          val ofTransaction = debug(onPositions).traceTransaction(TraceTransactionRequest(hash)).unsafeRunSync()
          ofTransaction shouldBe debug(onHashes).traceTransaction(TraceTransactionRequest(hash)).unsafeRunSync()
          ofTransaction.isRight shouldBe true
          traces(onPositions).traceBlock(TraceBlockRequest(at)).unsafeRunSync() shouldBe
            traces(onHashes).traceBlock(TraceBlockRequest(at)).unsafeRunSync()
          // executed again, it leaves the state its parent's block was built on
          val stxs = SignedTransactionWithSender
            .getSignedTransactionsOfBlock(block.header, block.body.transactionList)(using RpcCompatNode.chainConfig)
          val parent = onHashes.blockchainReader.getBlockHeaderByHash(block.header.parentHash).get
          StateRead.scoped {
            onPositions.stxLedger.advanceWorldToTx(block.header, stxs, stxs.size, parent).rootOnceSaved
          } shouldBe onHashes.stxLedger.advanceWorldToTx(block.header, stxs, stxs.size, parent).rootOnceSaved
        }
      }
      val (from, until) = (BlockParam.WithNumber(0), BlockParam.WithNumber(head.header.number.value))
      val range = debug(onPositions).traceChainBlockRange(from, until, TraceConfig()).unsafeRunSync()
      range shouldBe debug(onHashes).traceChainBlockRange(from, until, TraceConfig()).unsafeRunSync()
      range.map(_.count(_.traces.nonEmpty)).getOrElse(0) should be > 20
      val filtered = traces(onPositions).traceFilter(TraceFilterRequest(from, until)).unsafeRunSync()
      filtered shouldBe traces(onHashes).traceFilter(TraceFilterRequest(from, until)).unsafeRunSync()
      filtered.map(_.traces.nonEmpty) shouldBe Right(true)
    }

  it should "answer calls into the contracts that keep block hashes and beacon roots, and BLOCKHASH, with the headers' own" taggedAs
    (UnitTest, RPCTest) in {
      def word(n: BigInt): String = "%064x".format(n.bigInteger)
      def result(call: JObject, at: BigInt): String =
        (bothAnswer("eth_call", call, hex(at)) \ "result").asInstanceOf[JString].s
      def header(number: BigInt) = onHashes.blockchainReader.getBlockHeaderByNumber(number).get
      def said(bytes: ByteString): String = "0x" + com.chipprbots.ethereum.utils.Hex.toHexString(bytes.toArray)
      val from = "from" -> JString(accounts.head)
      var roots, hashes, opcodes = 0
      behind.foreach { number =>
        val here = header(number)
        // EIP-4788: the beacon root of the parent, asked for by the block's own timestamp
        here.parentBeaconBlockRoot.foreach { root =>
          result(
            JObject(
              from,
              "to" -> JString("0x000f3df6d732807ef1319fb7b8bb8522d0beac02"),
              "data" -> JString("0x" + word(here.unixTimestamp.toLong))
            ),
            number
          ) shouldBe said(root.value)
          roots += 1
        }
        // EIP-2935: the hash of the parent, and of the block before it when the contract was told that one too
        if here.unixTimestamp.toLong >= 450 then
          Seq(number - 1, number - 2).filter(n => header(n + 1).unixTimestamp.toLong >= 450).foreach { asked =>
            result(
              JObject(
                from,
                "to" -> JString("0x0000f90827f1c53a10cb7a02335b175320002935"),
                "data" -> JString("0x" + word(asked))
              ),
              number
            ) shouldBe said(header(asked).hash.value)
            hashes += 1
          }
        // BLOCKHASH: a creation whose code is the hash, which none may be that begins with 0xef (EIP-3541)
        Seq(1, 2, 9).map(number - _).filter(n => n >= 0 && header(n).hash.value.head != 0xef.toByte).foreach { asked =>
          result(
            JObject(from, "data" -> JString(s"0x61${word(asked).takeRight(4)}4060005260206000f3")),
            number
          ) shouldBe
            said(header(asked).hash.value)
          opcodes += 1
        }
      }
      roots should be > 5
      hashes should be > 5
      opcodes should be > 100
    }

  it should "answer GraphQL as the hash store does" taggedAs (UnitTest, RPCTest) in {
    val slot = "0x" + "0" * 64
    var answered = 0
    for number <- some; address <- accounts.take(12) do
      val query =
        s"""{ block(number: $number) {
           |  account(address: "$address") { balance transactionCount code storage(slot: "$slot") }
           |  estimateGas(data: {to: "$address"})
           |  call(data: {to: "$address"}) { data gasUsed status }
           |} }""".stripMargin
      withClue(s"block $number, $address: ") {
        val fromPositions = graphql(onPositions, query)
        fromPositions shouldBe graphql(onHashes, query)
        if fromPositions.hcursor.downField("errors").failed then answered += 1
      }
    answered should be > 0
  }

  it should "serve a state to a peer by its root, and read as many blocks in one scope as it asks for" taggedAs
    (UnitTest, RPCTest) in {
      val headers = behind.map(onHashes.blockchainReader.getBlockHeaderByNumber(_).get)
      headers.foreach { header =>
        val served = onPositions.blockchainReader.stateForRoot(header.stateRoot.value).get.forOwner(None)
        ByteString(served.getAt(NibblePath.Empty, header.stateRoot.value.toArray).encode) shouldBe
          ByteString(onHashes.blockchainReader.stateAt(header).get(header.stateRoot.value.toArray).encode)
      }
      // more than `max-reads-behind-head`: a state out of the history holds no index, and the request is counted once
      // for all the deep ones, and once for those near the head
      StateRead.scoped {
        headers.foreach(onPositions.blockchainReader.stateAt)
        (state.readsBehindInFlight, state.readsNearHeadInFlight) shouldBe ((0, 0))
        state.historyReadsInFlight shouldBe 2
      }
      state.historyReadsInFlight shouldBe 0
    }

  "An archive that began at a block" should "say so of the blocks below it, over JSON-RPC and GraphQL, and answer from it on" taggedAs
    (UnitTest, RPCTest) in {
      val source = EphemDataSource()
      val (before, after) = RpcCompatNode.blocks.splitAt(20)
      def importing(node: RpcCompatNode, execution: com.chipprbots.ethereum.ledger.BlockExecution, blocks: Seq[?]) =
        given com.chipprbots.ethereum.utils.BlockchainConfig = node.blockchainConfig
        blocks.foreach { case block: com.chipprbots.ethereum.domain.Block =>
          val weight = node.blockchainReader.getChainWeightByHash(block.header.parentHash).getOrElse(ChainWeight.zero)
          execution.executeAndValidateBlocks(List(block), weight, adoptEachBlock = true)._2 shouldBe None
        }
      val (basic, onBasic) = unified(source, identity)
      importing(basic, onBasic, before)
      // the same datadir, started as an archive
      val (archive, onArchive) = unified(source, tuned)
      importing(archive, onArchive, after)

      val address = JString(accounts.head)
      val said =
        "missing trie node: the state of that block is not held; the state history of this node begins at block 20, " +
          "and traces, which run on the state of the parent block, at block 21"
      Seq(0, 1, 19).foreach { number =>
        val call = JObject("from" -> address, "to" -> address, "data" -> JString("0x"))
        Seq(
          ask(archive, "eth_getBalance", address, hex(number)),
          ask(archive, "eth_getStorageAt", address, hex(0), hex(number)),
          ask(archive, "eth_call", call, hex(number))
        ).foreach { answer =>
          (answer \ "error" \ "code") shouldBe JInt(JsonRpcError.StateNotHeld.code)
          (answer \ "error" \ "message") shouldBe JString(said)
        }
        proof(archive, accounts.head, Nil, BlockParam.WithNumber(number)) shouldBe
          Left(JsonRpcError.stateBeforeHistory(20))
        // GraphQL gives no value for a state it could not read
        Seq(
          s"""account(address: "${accounts.head}") { balance }""",
          s"""estimateGas(data: {to: "${accounts.head}"})""",
          s"""call(data: {to: "${accounts.head}"}) { status }"""
        ).foreach { field =>
          val answer = graphql(archive, s"{ block(number: $number) { $field } }").noSpaces
          answer should include(said)
          (answer should not).include("\"estimateGas\":0")
        }
      }
      // a block is traced on its parent's state: the first that can be is one above the first that can be read
      def traced(number: Int) =
        com.chipprbots.ethereum.jsonrpc.StateRead
          .request(debug(archive).traceBlockByNumber(TraceBlockByNumberRequest(BlockParam.WithNumber(number))))
          .unsafeRunSync()
      RpcCompatNode.blocks(19).body.transactionList should not be empty
      traced(20) shouldBe Left(JsonRpcError.stateBeforeHistory(20))
      traced(21).isRight shouldBe true
      (20 to head.header.number.value.toInt).foreach { number =>
        accounts.foreach { of =>
          ask(archive, "eth_getBalance", JString(of), hex(number)) shouldBe
            ask(onHashes, "eth_getBalance", JString(of), hex(number))
        }
      }
    }
