package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.json4s.JsonAST.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.EveryStateReadable
import com.chipprbots.ethereum.consensus.blocks.GasLimitCalculator
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.engine.BuiltBlock
import com.chipprbots.ethereum.consensus.engine.EngineApiService
import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.engine.PayloadAttributes
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.jsonrpc.TestingService.*
import com.chipprbots.ethereum.ledger.*
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
import com.chipprbots.ethereum.rlp.encode as rlpEncode
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.NetworkType

/** execution-apis `testing_*` namespace.
  *
  * What is actually being pinned here, in order of how badly a regression would hurt:
  *   1. `testing_buildBlockV1` MUST NOT move the head. It is a read-only payload generator; the hive fixture
  *      `build-block-invalid-transaction.io` asserts the chain is untouched after a failed call, and `build-block-*.io`
  *      all run before the commit fixtures which expect the head still at the imported tip. 2. `extraData` is used
  *      verbatim. The engine path hardcodes `"fukuii"`; a payload built here with that in it hashes differently from
  *      every other client's and every fixture fails. 3. The gas limit converges toward the configured target with
  *      go-ethereum's `CalcGasLimit`, NOT the parent's gas limit the engine path keeps. This single field decides the
  *      block hash. 4. An unapplicable transaction is an error with code -32000 and the head does not move.
  */
// scalastyle:off magic.number
class TestingServiceSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private val GenesisGasLimit: BigInt = 3_000_000
  private val GasLimitTarget: BigInt = 60_000_000

  "GasLimitCalculator.calcGasLimit" should {

    // The three values below are read straight off the execution-apis fixtures for
    // testing_commitBlockV1: the imported chain tip carries gasLimit 0xbebc200 and geth's built
    // children carry 0xbe8c711 then 0xbe5cce1. Any drift here changes the block hash.
    "reproduce go-ethereum's descent from the rpc-compat fixture chain" taggedAs UnitTest in {
      val target = BigInt(60_000_000)
      val tip = BigInt(0xbebc200) // 200,000,000
      val child = GasLimitCalculator.calcGasLimit(tip, target)
      val grandchild = GasLimitCalculator.calcGasLimit(child, target)
      child shouldBe BigInt(0xbe8c711)
      grandchild shouldBe BigInt(0xbe5cce1)
    }

    "step up toward a higher target by parent/1024 - 1" taggedAs UnitTest in {
      GasLimitCalculator.calcGasLimit(BigInt(1_000_000), BigInt(60_000_000)) shouldBe
        BigInt(1_000_000) + (BigInt(1_000_000) / 1024 - 1)
    }

    "clamp to the target rather than overshoot" taggedAs UnitTest in {
      GasLimitCalculator.calcGasLimit(BigInt(1_000_000), BigInt(1_000_100)) shouldBe BigInt(1_000_100)
      GasLimitCalculator.calcGasLimit(BigInt(1_000_100), BigInt(1_000_000)) shouldBe BigInt(1_000_000)
    }

    "hold a parent already at target" taggedAs UnitTest in {
      GasLimitCalculator.calcGasLimit(BigInt(60_000_000), BigInt(60_000_000)) shouldBe BigInt(60_000_000)
    }
  }

  "testing_buildBlockV1" should {

    "build an empty block on the given parent without touching the canonical head" taggedAs UnitTest in new Setup:
      val before = blockchainReader.getBestBlockNumber

      val res: Either[JsonRpcError, BuildBlockResponse] = service
        .buildBlock(BuildBlockRequest(genesisHeader.hash.value, attrs(), Some(Nil), Some(ByteString.empty)))
        .unsafeRunSync()

      val built: BuildBlockResponse = res.getOrElse(fail(s"build failed: $res"))
      built.block.header.parentHash shouldBe genesisHeader.hash
      built.block.header.number shouldBe BlockNumber(1)
      built.block.body.transactionList shouldBe empty

      // read-only: no head move, and the block was not stored
      blockchainReader.getBestBlockNumber shouldBe before
      blockchainReader.getBlockByHash(built.block.header.hash) shouldBe None

    "use the supplied extraData verbatim, not the miner's configured header-extra-data" taggedAs UnitTest in
      (new Setup:
        val marker: ByteString = ByteString("test_name".getBytes)
        val built: BuildBlockResponse = service
          .buildBlock(BuildBlockRequest(genesisHeader.hash.value, attrs(), Some(Nil), Some(marker)))
          .unsafeRunSync()
          .getOrElse(fail("build failed"))

        built.block.header.extraData shouldBe marker
      )

    "default extraData to empty when the parameter is absent" taggedAs UnitTest in new Setup:
      val built: BuildBlockResponse = service
        .buildBlock(BuildBlockRequest(genesisHeader.hash.value, attrs(), Some(Nil), None))
        .unsafeRunSync()
        .getOrElse(fail("build failed"))

      built.block.header.extraData shouldBe ByteString.empty

    // B-1193. "the client MUST set the extraData field of the resulting payload to this value": a build keeps a long
    // value, and the payload is then one engine_newPayload refuses. A commit is another matter (see below).
    "keep an extraData longer than 32 bytes in a build" taggedAs UnitTest in new Setup:
      val long: ByteString = ByteString(Array.fill(33)(0x5a.toByte))
      val built: BuildBlockResponse = service
        .buildBlock(BuildBlockRequest(genesisHeader.hash.value, attrs(), Some(Nil), Some(long)))
        .unsafeRunSync()
        .getOrElse(fail("build failed"))
      built.block.header.extraData shouldBe long

    "refuse a timestamp that is not after the parent's with -32000" taggedAs UnitTest in new Setup:
      for ts <- Seq(genesisHeader.unixTimestamp.toLong, genesisHeader.unixTimestamp.toLong - 1) do
        val res: Either[JsonRpcError, BuildBlockResponse] = service
          .buildBlock(BuildBlockRequest(genesisHeader.hash.value, attrs(ts), Some(Nil), None))
          .unsafeRunSync()
        withClue(s"timestamp $ts: ") {
          res.swap.map(_.code) shouldBe Right(-32000)
          res.swap.map(_.message).getOrElse("") should include("invalid timestamp")
        }

    "converge the gas limit toward the target instead of inheriting the parent's" taggedAs UnitTest in new Setup:
      val built: BuildBlockResponse = service
        .buildBlock(BuildBlockRequest(genesisHeader.hash.value, attrs(), Some(Nil), Some(ByteString.empty)))
        .unsafeRunSync()
        .getOrElse(fail("build failed"))

      built.block.header.gasLimit.value shouldBe GasLimitCalculator.calcGasLimit(GenesisGasLimit, GasLimitTarget)
      built.block.header.gasLimit.value should not be GenesisGasLimit

    "include the supplied transactions, in order" taggedAs UnitTest in new Setup:
      val tx0: ByteString = rawTx(nonce = 0)
      val tx1: ByteString = rawTx(nonce = 1)
      val res: Either[JsonRpcError, BuildBlockResponse] = service
        .buildBlock(
          BuildBlockRequest(genesisHeader.hash.value, attrs(), Some(Seq(tx0, tx1)), Some(ByteString.empty))
        )
        .unsafeRunSync()
      val built: BuildBlockResponse = res.getOrElse(fail(s"build failed: ${res.swap.map(_.message)}"))

      built.block.body.transactionList.map(_.tx.nonce) shouldBe Seq(BigInt(0), BigInt(1))

    "reject an unapplicable transaction with -32000 and leave the chain untouched" taggedAs UnitTest in new Setup:
      val before = blockchainReader.getBestBlockNumber

      val res: Either[JsonRpcError, BuildBlockResponse] = service
        .buildBlock(
          BuildBlockRequest(genesisHeader.hash.value, attrs(), Some(Seq(rawTx(nonce = 999))), Some(ByteString.empty))
        )
        .unsafeRunSync()

      res.isLeft shouldBe true
      res.swap.getOrElse(fail("expected an error")).code shouldBe -32000
      // `data` must stay absent: hive's rpc-compat redacts only `message` before diffing, so an
      // extra key in the error object is a mismatch.
      res.swap.getOrElse(fail("expected an error")).data shouldBe None
      blockchainReader.getBestBlockNumber shouldBe before

    "reject an unknown parent hash with -32602" taggedAs UnitTest in new Setup:
      val res: Either[JsonRpcError, BuildBlockResponse] = service
        .buildBlock(
          BuildBlockRequest(ByteString(Array.fill(32)(0x99.toByte)), attrs(), Some(Nil), Some(ByteString.empty))
        )
        .unsafeRunSync()

      res.swap.getOrElse(fail("expected an error")).code shouldBe -32602

    "build from the mempool when transactions is null" taggedAs UnitTest in new Setup:
      // The stub pool is empty, so "from the mempool" is an empty block here — which is exactly
      // what the spec permits ("MAY build a block from its local transaction pool").
      val built: BuildBlockResponse = service
        .buildBlock(BuildBlockRequest(genesisHeader.hash.value, attrs(), None, Some(ByteString.empty)))
        .unsafeRunSync()
        .getOrElse(fail("build failed"))

      built.block.body.transactionList shouldBe empty
  }

  "testing_commitBlockV1" should {

    "insert the block and advance the canonical head" taggedAs UnitTest in new Setup:
      blockchainReader.getBestBlockNumber shouldBe BigInt(0)

      val res: CommitBlockResponse = service
        .commitBlock(CommitBlockRequest(attrs(), Some(Nil), Some(ByteString.empty)))
        .unsafeRunSync()
        .getOrElse(fail("commit failed"))

      blockchainReader.getBestBlockNumber shouldBe BigInt(1)
      val head: Block = blockchainReader.getBestBlock.getOrElse(fail("no head"))
      head.header.hash.value shouldBe res.blockHash
      head.header.parentHash shouldBe genesisHeader.hash
      blockchainReader.getBlockByHash(BlockHash(res.blockHash)).isDefined shouldBe true
      blockchainReader.getReceiptsByHash(BlockHash(res.blockHash)).isDefined shouldBe true

    // B-1193. A commit inserts the block. On the hash layout it stored what it built with no header rule applied, so a
    // block no node accepts became the head; on the unified layout import refused it after the build. go-ethereum's
    // commit inserts through the chain's own verification ("extra-data longer than 32 bytes (%d)"), -32000.
    "refuse an extraData longer than 32 bytes with -32000 and leave the head, on both layouts" taggedAs UnitTest in new Setup:
      val long: ByteString = ByteString(Array.fill(33)(0x5a.toByte))
      for (layout, committing) <- Seq("unified" -> service, "hash" -> onTheHashLayout) do
        val res: Either[JsonRpcError, CommitBlockResponse] = committing
          .commitBlock(CommitBlockRequest(attrs(), Some(Nil), Some(long)))
          .unsafeRunSync()
        withClue(s"$layout layout: ") {
          res.swap.map(_.code) shouldBe Right(-32000)
          res.swap.map(_.message).getOrElse("") should include("extra-data longer than 32 bytes (33)")
          blockchainReader.getBestBlockNumber shouldBe BigInt(0)
          blockchainReader.getBlockHeaderByNumber(1) shouldBe None
        }

    "commit an extraData of exactly 32 bytes" taggedAs UnitTest in new Setup:
      val full: ByteString = ByteString(Array.fill(32)(0x5a.toByte))
      service
        .commitBlock(CommitBlockRequest(attrs(), Some(Nil), Some(full)))
        .unsafeRunSync()
        .isRight shouldBe true
      blockchainReader.getBestBlock.map(_.header.extraData) shouldBe Some(full)

    // The control for the refusals above, on a node that holds its state in the hash layout: with 32 bytes the block
    // is stored and is the head.
    "commit a block with an extraData of exactly 32 bytes on the hash layout" taggedAs UnitTest in
      (new Setup with EveryStateReadable:
        val full: ByteString = ByteString(Array.fill(32)(0x5a.toByte))
        onTheHashLayout
          .commitBlock(CommitBlockRequest(attrs(), Some(Nil), Some(full)))
          .unsafeRunSync()
          .isRight shouldBe true
        blockchainReader.getBestBlock.map(b => (b.header.number.value, b.header.extraData)) shouldBe
          Some((BigInt(1), full))
      )

    // B-1214. A fork choice that refused the block after it was stored was only logged: the method answered the
    // hash, as for a head that was set. On the unified layout the import has made the block the head by then, so
    // the pool and the events follow it; on the hash layout's arm the head has not moved, and neither do they.
    "answer -32603 when the fork choice does not follow the block the import made the head, the pool and the events on it" taggedAs UnitTest in
      (new Setup:
        val refused: Either[JsonRpcError, CommitBlockResponse] =
          withForkChoice(inPlace = true)(Left(ForkChoiceManager.Refusal.NotHeld("refused by the test")))
            .commitBlock(CommitBlockRequest(attrs(), Some(Seq(rawTx(nonce = 0))), None))
            .unsafeRunSync()
        val head: BlockHeader = blockchainReader.getBestBlock.map(_.header).getOrElse(fail("no head"))
        head.number.value shouldBe BigInt(1)
        refused.left.map(_.code) shouldBe Left(-32603)
        refused.left.map(_.message).left.getOrElse("") should (
          include("was stored, but the fork choice did not follow it")
            .and(include("it is the head"))
            .and(include("refused by the test"))
        )
        txPoolHead.current.map(_.hash) shouldBe Some(head.hash)
        publishedSoFar().map(_.block.header.hash) shouldBe List(head.hash)
      )

    "keep the pool and the events on the head the import made when the fork choice throws" taggedAs UnitTest in
      (new Setup:
        val thrown: IllegalStateException = intercept[IllegalStateException] {
          withForkChoice(inPlace = true)(throw new IllegalStateException("thrown by the test"))
            .commitBlock(CommitBlockRequest(attrs(), Some(Seq(rawTx(nonce = 0))), None))
            .unsafeRunSync()
        }
        thrown.getMessage shouldBe "thrown by the test"
        val head: BlockHeader = blockchainReader.getBestBlock.map(_.header).getOrElse(fail("no head"))
        head.number.value shouldBe BigInt(1)
        txPoolHead.current.map(_.hash) shouldBe Some(head.hash)
        publishedSoFar().map(_.block.header.hash) shouldBe List(head.hash)
      )

    // On a node the fork choice tells the block topic of every block it makes canonical (NodeBuilder's
    // `onNewCanonical`), which on the hash layout is this commit's block: the service published it a second time, and
    // an eth_subscribe newHeads listener saw the block twice (B-1224). On the unified layout the fork choice finds the
    // head already there and tells nothing, so the service's publish is the one.
    "publish the committed block once on the hash layout, where the fork choice has told the topic" taggedAs UnitTest in
      (new Setup with EveryStateReadable:
        val asOnANode = new ForkChoiceManager(
          blockchainReader,
          blockchainWriter,
          onNewCanonical = event => topic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(event)
        )
        val committed: ByteString = publishingWith(asOnANode, inPlace = false)
          .commitBlock(CommitBlockRequest(attrs(), Some(Seq(rawTx(nonce = 0))), None))
          .unsafeRunSync()
          .fold(e => fail(s"refused: $e"), _.blockHash)
        blockchainReader.getBestBlock.map(_.header.hash.value) shouldBe Some(committed)
        txPoolHead.current.map(_.hash.value) shouldBe Some(committed)
        publishedSoFar().map(e => (e.block.header.hash.value, e.head)) shouldBe List((committed, true))
      )

    // B-1225. A fork choice takes its own lock, then the head's and the chain's. The commit took the head's and the
    // chain's, and asked the fork choice inside them: the opposite order, and two threads that wait for each other
    // without end (the hash layout), or with a chain import queued between them (the unified one). The commit takes
    // the fork choice's lock first.
    "take the fork choice's lock before the head's and the chain's, on the unified layout" taggedAs UnitTest in
      (new Setup:
        val choices = new ForkChoiceManager(blockchainReader, blockchainWriter)
        val fence = new WatchingFence(choices)
        publishingWith(choices, inPlace = true, fence)
          .commitBlock(CommitBlockRequest(attrs(), Some(Nil), None))
          .unsafeRunSync()
          .isRight shouldBe true
        import scala.jdk.CollectionConverters.*
        fence.heldWhenLookedAt.asScala.toList shouldBe List(true)
        choices.heldByThisThread shouldBe false
      )

    "take the fork choice's lock before the head's and the chain's, on the hash layout" taggedAs UnitTest in
      (new Setup with EphemOnTheHashLayout:
        val choices = new ForkChoiceManager(blockchainReader, blockchainWriter)
        val fence = new WatchingFence(choices)
        publishingWith(choices, inPlace = false, fence)
          .commitBlock(CommitBlockRequest(attrs(), Some(Nil), None))
          .unsafeRunSync()
          .isRight shouldBe true
        import scala.jdk.CollectionConverters.*
        fence.heldWhenLookedAt.asScala.toList shouldBe List(true)
        choices.heldByThisThread shouldBe false
      )

    "publish the committed block once, as the head, on the unified layout" taggedAs UnitTest in
      (new Setup:
        val asOnANode = new ForkChoiceManager(
          blockchainReader,
          blockchainWriter,
          onNewCanonical = event => topic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(event)
        )
        val committed: ByteString = publishingWith(asOnANode, inPlace = true)
          .commitBlock(CommitBlockRequest(attrs(), Some(Seq(rawTx(nonce = 0))), None))
          .unsafeRunSync()
          .fold(e => fail(s"refused: $e"), _.blockHash)
        publishedSoFar().map(e => (e.block.header.hash.value, e.head)) shouldBe List((committed, true))
      )

    "answer -32603 on the hash layout when the fork choice refuses: the head, the pool and the events stay" taggedAs UnitTest in
      (new Setup with EveryStateReadable:
        val refused: Either[JsonRpcError, CommitBlockResponse] =
          withForkChoice(inPlace = false)(Left(ForkChoiceManager.Refusal.NotHeld("refused by the test")))
            .commitBlock(CommitBlockRequest(attrs(), Some(Seq(rawTx(nonce = 0))), None))
            .unsafeRunSync()
        refused.left.map(_.code) shouldBe Left(-32603)
        refused.left.map(_.message).left.getOrElse("") should include("it is not the head")
        blockchainReader.getBestBlock.map(_.header.hash) shouldBe Some(genesisHeader.hash)
        txPoolHead.current shouldBe None
        publishedSoFar() shouldBe Nil
      )

    // B-1210. go-ethereum's miner refuses them ("unexpected withdrawals before shanghai", miner/worker.go), the empty
    // list too. Here they were copied into the body and credited; the hash layout committed that block.
    "refuse withdrawals before Shanghai with -32000 and leave the head, on both layouts" taggedAs UnitTest in new Setup:
      val head: Option[BlockHash] = blockchainReader.getBestBlock.map(_.header.hash)
      val one: Withdrawal = Withdrawal(BigInt(0), BigInt(1), Address(0x77), BigInt(5))
      Seq(Seq.empty[Withdrawal], Seq(one)).foreach { list =>
        val early = attrs().copy(withdrawals = Some(list))
        val built = service.buildBlock(BuildBlockRequest(genesisHeader.hash.value, early, Some(Nil), None))
        built.unsafeRunSync().left.map(e => (e.code, e.message)) shouldBe
          Left((-32000, "unexpected withdrawals before shanghai"))
        Seq(service, onTheHashLayout).foreach { on =>
          on.commitBlock(CommitBlockRequest(early, Some(Nil), None))
            .unsafeRunSync()
            .left
            .map(e => (e.code, e.message)) shouldBe Left((-32000, "unexpected withdrawals before shanghai"))
          blockchainReader.getBestBlock.map(_.header.hash) shouldBe head
          blockchainReader.getBlockHeaderByNumber(1) shouldBe None
        }
      }

    "refuse a timestamp that is not after the head's with -32000 and leave the head, on both layouts" taggedAs UnitTest in new Setup:
      for (layout, committing) <- Seq("unified" -> service, "hash" -> onTheHashLayout) do
        val res: Either[JsonRpcError, CommitBlockResponse] = committing
          .commitBlock(CommitBlockRequest(attrs(genesisHeader.unixTimestamp.toLong), Some(Nil), None))
          .unsafeRunSync()
        withClue(s"$layout layout: ") {
          res.swap.map(_.code) shouldBe Right(-32000)
          res.swap.map(_.message).getOrElse("") should include("invalid timestamp")
          blockchainReader.getBestBlockNumber shouldBe BigInt(0)
          blockchainReader.getBlockHeaderByNumber(1) shouldBe None
        }

    "build on the CURRENT head, so two commits chain" taggedAs UnitTest in new Setup:
      val first: CommitBlockResponse = service
        .commitBlock(CommitBlockRequest(attrs(ts = 1001), Some(Nil), Some(ByteString.empty)))
        .unsafeRunSync()
        .getOrElse(fail("first commit failed"))
      val second: CommitBlockResponse = service
        .commitBlock(CommitBlockRequest(attrs(ts = 1002), Some(Nil), Some(ByteString.empty)))
        .unsafeRunSync()
        .getOrElse(fail("second commit failed"))

      blockchainReader.getBestBlockNumber shouldBe BigInt(2)
      val head: Block = blockchainReader.getBestBlock.getOrElse(fail("no head"))
      head.header.hash.value shouldBe second.blockHash
      head.header.parentHash.value shouldBe first.blockHash

    // B-230: a build writes no code. On the hash store this commit keeps the build's own writes as the block's state,
    // so it writes the code the build deployed, or the head refers to a contract with none.
    "write the code the committed block deploys" taggedAs UnitTest in new Setup:
      // PUSH4 0xdeadbeef PUSH1 0 MSTORE PUSH1 4 PUSH1 28 RETURN: deploys the 4 bytes deadbeef
      val runtime: ByteString = ByteString(org.bouncycastle.util.encoders.Hex.decode("deadbeef"))
      val runtimeHash: ByteString = crypto.kec256(runtime)
      storagesInstance.storages.evmCodeStorage.get(runtimeHash) shouldBe None
      service
        .commitBlock(
          CommitBlockRequest(
            attrs(),
            Some(Seq(rawTx(nonce = 0, to = None, gas = 100000, data = "63deadbeef6000526004601cf3"))),
            Some(ByteString.empty)
          )
        )
        .unsafeRunSync()
        .getOrElse(fail("commit failed"))
      blockchainReader.getBestBlockNumber shouldBe BigInt(1)
      storagesInstance.storages.evmCodeStorage.get(runtimeHash) shouldBe Some(runtime)

    // B-466: the code, the block and its receipts are one batch on the hash store: lost whole, none of them is left.
    // (The access list goes in the same batch on an Amsterdam block; this chain's block has none.)
    "write the block's code, the block and its receipts in one batch, and none of them when that batch is lost" taggedAs UnitTest in new RecordingSetup:
      val runtime: ByteString = ByteString(org.bouncycastle.util.encoders.Hex.decode("deadbeef"))
      val runtimeHash: ByteString = crypto.kec256(runtime)
      val deploys: CommitBlockRequest = CommitBlockRequest(
        attrs(),
        Some(Seq(rawTx(nonce = 0, to = None, gas = 100000, data = "63deadbeef6000526004601cf3"))),
        Some(ByteString.empty)
      )
      import com.chipprbots.ethereum.db.storage.Namespaces
      val (code, header, body, receipts) =
        (Namespaces.CodeNamespace, Namespaces.HeaderNamespace, Namespaces.BodyNamespace, Namespaces.ReceiptsNamespace)
      recorder.batches.clear() // the setup's own writes (its genesis) are not the block's
      // the block's write is lost, as a kill at it would lose it
      recorder.refuse = _.contains(header)
      a[RecordingDataSource.Refused] should be thrownBy service.commitBlock(deploys).unsafeRunSync()
      storagesInstance.storages.evmCodeStorage.get(runtimeHash) shouldBe None
      recorder.batches.filter(batch => Seq(code, header, body, receipts).exists(batch.contains)) shouldBe empty
      blockchainReader.getBestBlockNumber shouldBe BigInt(0)

      // and written, it is one batch with all four in it
      recorder.refuse = _ => false
      val res: CommitBlockResponse = service.commitBlock(deploys).unsafeRunSync().getOrElse(fail("commit failed"))
      val written: List[Set[IndexedSeq[Byte]]] =
        recorder.batches.filter(batch => Seq(code, header, body, receipts).exists(batch.contains)).toList
      written should have size 1
      (written.head should contain).allOf(code, header, body, receipts)
      storagesInstance.storages.evmCodeStorage.get(runtimeHash) shouldBe Some(runtime)
      blockchainReader.getReceiptsByHash(BlockHash(res.blockHash)).isDefined shouldBe true
      blockchainReader.getBestBlockNumber shouldBe BigInt(1)

    // B-462: on the unified layout the import is refused, with nothing written, while another thread's adoption holds
    // the head: answered as a state to ask for again, and not as a difference between the builder and the import
    "answer a commit refused while another adoption holds the head as busy, and not move the head" taggedAs UnitTest in new Setup:
      val busyService = new TestingService(
        engineApi,
        blockchainReader,
        blockchainWriter,
        forkChoiceManager,
        blockTopic = None,
        gasLimitTarget = GasLimitTarget,
        importInPlace = Some(_ =>
          throw new com.chipprbots.ethereum.db.storage.pathstate.StateBusy(
            "the adoption on thread 'adopter'",
            "the commit of block 1 was not made"
          )
        )
      )(using blockchainConfig)
      busyService
        .commitBlock(CommitBlockRequest(attrs(), Some(Nil), Some(ByteString.empty)))
        .unsafeRunSync() shouldBe Left(JsonRpcError.HeadBusy)
      blockchainReader.getBestBlockNumber shouldBe BigInt(0)

    // spec 023 S5b-4 (beacon W2): a commit that passed the controller's -32021 gate before the fence went up finds it
    // under the fence's barrier, and writes nothing; with the fence down, it commits as before, under the locks
    "answer -32021 when the node was fenced after the controller's gate, storing nothing" taggedAs UnitTest in new Setup:
      val fence = new com.chipprbots.ethereum.utils.FenceSignal
      val fenced = new TestingService(
        engineApi,
        blockchainReader,
        blockchainWriter,
        forkChoiceManager,
        blockTopic = None,
        gasLimitTarget = GasLimitTarget,
        importInPlace = commitsInPlace,
        fence = fence
      )(using blockchainConfig)
      fence.raise()
      fenced
        .commitBlock(CommitBlockRequest(attrs(), Some(Nil), Some(ByteString.empty)))
        .unsafeRunSync() shouldBe Left(JsonRpcError.IngestFenced)
      blockchainReader.getBestBlockNumber shouldBe BigInt(0)
      blockchainReader.getBlockHeaderByNumber(1) shouldBe None
      fence.lower()
      val res: CommitBlockResponse = fenced
        .commitBlock(CommitBlockRequest(attrs(), Some(Nil), Some(ByteString.empty)))
        .unsafeRunSync()
        .getOrElse(fail("commit failed"))
      blockchainReader.getBestBlockNumber shouldBe BigInt(1)
      blockchainReader.getBestBlock.map(_.header.hash.value) shouldBe Some(res.blockHash)

    // B-498: the commit resets the pool as engine_forkchoiceUpdated does (B-253), from the node's one record of the
    // pool's head (B-515), and records the block it committed there. A bare removal of the block's transactions left
    // the record where it was, and the next fork choice or import reset the pool from a head the chain had left.
    "reset the pool onto the committed head as a fork choice does, and record it as the pool's head" taggedAs UnitTest in new Setup:
      txPoolHead.current shouldBe None
      val res: CommitBlockResponse = service
        .commitBlock(CommitBlockRequest(attrs(), Some(Seq(rawTx(nonce = 0))), Some(ByteString.empty)))
        .unsafeRunSync()
        .getOrElse(fail("commit failed"))
      val committed: Block = blockchainReader.getBlockByHash(BlockHash(res.blockHash)).getOrElse(fail("not stored"))
      committed.body.transactionList should have size 1

      txPoolHead.current.map(_.hash.value) shouldBe Some(res.blockHash)
      val deadline: Long = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
      while resetsTold.isEmpty && System.nanoTime() < deadline do Thread.onSpinWait()
      resetsTold.peek() shouldBe
        com.chipprbots.ethereum.transactions.PendingTransactionsManager.HeadReset(
          Seq(committed.body.transactionList),
          Nil
        )

    "NOT move the head when a transaction cannot be applied" taggedAs UnitTest in new Setup:
      val res: Either[JsonRpcError, CommitBlockResponse] = service
        .commitBlock(CommitBlockRequest(attrs(), Some(Seq(rawTx(nonce = 999))), Some(ByteString.empty)))
        .unsafeRunSync()

      res.isLeft shouldBe true
      res.swap.getOrElse(fail("expected an error")).code shouldBe -32000
      blockchainReader.getBestBlockNumber shouldBe BigInt(0)
      blockchainReader.getBestBlock.map(_.header.hash) shouldBe Some(genesisHeader.hash)
  }

  "the shared proposer builder" should {

    "keep engine_forkchoiceUpdated's lenient behaviour: a bad transaction does NOT abort the build" taggedAs
      UnitTest in (new Setup:
        // Regression guard on the extraction. The engine path always builds a payload, even when
        // a transaction fails to apply: it leaves that transaction out and hands the CL a payload
        // that executes. Only the testing_* namespace is strict. If `strict = false` ever starts
        // returning Left, forkchoiceUpdated throws instead of answering.
        val bad: SignedTransaction = rawTx(nonce = 999).toArray.toSignedTransaction

        val lenient: Either[String, BuiltBlock] = engineApi.buildBlockOnParent(
          Block(genesisHeader, BlockBody(Nil, Nil)),
          attrs(),
          Seq(bad),
          ByteString.empty,
          GasAmount(GenesisGasLimit),
          strict = false
        )
        val strict: Either[String, BuiltBlock] = engineApi.buildBlockOnParent(
          Block(genesisHeader, BlockBody(Nil, Nil)),
          attrs(),
          Seq(bad),
          ByteString.empty,
          GasAmount(GenesisGasLimit),
          strict = true
        )

        lenient.isRight shouldBe true
        // ...and it leaves the unapplicable transaction OUT rather than sealing it into a block no
        // client can execute.
        lenient.map(_.block.body.transactionList) shouldBe Right(Nil)
        strict.isLeft shouldBe true
      )

    "produce the identical block for the engine and testing paths given identical inputs" taggedAs UnitTest in
      (new Setup:
        // The point of routing both through buildBlockOnParent: with the same parent, attributes,
        // transactions, extraData and gasLimit the two surfaces cannot disagree on a single header
        // field. Everything they DO differ on (extraData default, gas-limit policy) is a caller
        // argument, visible at the call site, not a hidden fork in the builder.
        val parent: Block = Block(genesisHeader, BlockBody(Nil, Nil))
        val gasLimit: GasAmount =
          engineApi.proposerGasLimit(genesisHeader, 1, Timestamp(attrs().timestamp), Some(GasLimitTarget))

        val viaBuilder: BuiltBlock = engineApi
          .buildBlockOnParent(parent, attrs(), Nil, ByteString.empty, gasLimit, strict = true)
          .getOrElse(fail("builder failed"))
        val viaService: BuildBlockResponse = service
          .buildBlock(BuildBlockRequest(genesisHeader.hash.value, attrs(), Some(Nil), Some(ByteString.empty)))
          .unsafeRunSync()
          .getOrElse(fail("service failed"))

        viaService.block.header.hash shouldBe viaBuilder.block.header.hash
      )

    "keep the parent gas limit when proposerGasLimit gets no target, converge when it gets one" taggedAs
      UnitTest in (new Setup:
        engineApi.proposerGasLimit(genesisHeader, 1, Timestamp(attrs().timestamp), None).value shouldBe GenesisGasLimit
        engineApi.proposerGasLimit(genesisHeader, 1, Timestamp(attrs().timestamp), Some(GasLimitTarget)).value shouldBe
          GasLimitCalculator.calcGasLimit(GenesisGasLimit, GasLimitTarget)
        // The engine path no longer keeps the parent's limit: like go-ethereum's prepareWork it moves toward the
        // node's gas ceiling on every fork, which by default is this namespace's 60,000,000 target.
        engineApi.enginePayloadGasLimit(genesisHeader, attrs()).value shouldBe
          GasLimitCalculator.calcGasLimit(GenesisGasLimit, EngineApiService.DefaultBuilderGasCeil)
      )
  }

  "the testing_* codecs" should {
    import TestingJsonMethodsImplicits.given
    import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder
    import com.chipprbots.ethereum.jsonrpc.serialization.JsonEncoder

    val decodeBuild = summon[JsonMethodDecoder[BuildBlockRequest]]
    val encodeBuild = summon[JsonEncoder[BuildBlockResponse]]
    val decodeCommit = summon[JsonMethodDecoder[CommitBlockRequest]]
    val encodeCommit = summon[JsonEncoder[CommitBlockResponse]]

    val attrsJson = JObject(
      "parentBeaconBlockRoot" -> JString("0x" + "cf" * 32),
      "prevRandao" -> JString("0x" + "00" * 32),
      "suggestedFeeRecipient" -> JString("0x" + "00" * 20),
      "timestamp" -> JString("0x228"),
      "withdrawals" -> JArray(Nil)
    )

    // B-1212. A parameter past the last the method has was ignored. go-ethereum's RPC server refuses it, with the
    // text engine_* answers here (EngineApiController, B-1204).
    "refuse a parameter past the method's last with -32602, a null one too" taggedAs UnitTest in {
      val build: List[JValue] = List(JString("0x" + "11" * 32), attrsJson, JArray(Nil), JString("0x"))
      val commit: List[JValue] = List(attrsJson, JArray(Nil), JString("0x"))
      decodeBuild.decodeJson(Some(JArray(build))).isRight shouldBe true
      decodeCommit.decodeJson(Some(JArray(commit))).isRight shouldBe true
      Seq[JValue](JNull, JString("0x"), JInt(1)).foreach { extra =>
        decodeBuild.decodeJson(Some(JArray(build :+ extra))).left.map(e => (e.code, e.message)) shouldBe
          Left((-32602, "too many arguments, want at most 4"))
        decodeCommit.decodeJson(Some(JArray(commit :+ extra))).left.map(e => (e.code, e.message)) shouldBe
          Left((-32602, "too many arguments, want at most 3"))
      }
    }

    // B-1212. The refusal of a hash of the wrong length repeated the caller's string whole, whatever its length.
    "refuse a parentBlockHash of the wrong length without repeating it" taggedAs UnitTest in {
      val long = "0x" + "ab" * 4096
      val refused = decodeBuild.decodeJson(Some(JArray(List(JString(long), attrsJson, JArray(Nil)))))
      refused.left.map(e => (e.code, e.message)) shouldBe Left((-32602, "Invalid value, expected 32 bytes, got 4096"))
    }

    "distinguish an empty transactions array from null" taggedAs UnitTest in {
      val empty = decodeBuild
        .decodeJson(Some(JArray(List(JString("0x" + "11" * 32), attrsJson, JArray(Nil), JString("0x")))))
        .getOrElse(fail("decode failed"))
      val fromPool = decodeBuild
        .decodeJson(Some(JArray(List(JString("0x" + "11" * 32), attrsJson, JNull, JString("0x")))))
        .getOrElse(fail("decode failed"))

      empty.transactions shouldBe Some(Nil)
      fromPool.transactions shouldBe None
    }

    "distinguish an explicit empty extraData from an absent one" taggedAs UnitTest in {
      val explicit = decodeBuild
        .decodeJson(Some(JArray(List(JString("0x" + "11" * 32), attrsJson, JArray(Nil), JString("0x")))))
        .getOrElse(fail("decode failed"))
      val absent = decodeBuild
        .decodeJson(Some(JArray(List(JString("0x" + "11" * 32), attrsJson, JArray(Nil)))))
        .getOrElse(fail("decode failed"))

      explicit.extraData shouldBe Some(ByteString.empty)
      absent.extraData shouldBe None
    }

    "decode payload attributes including withdrawals and the beacon root" taggedAs UnitTest in {
      val withWithdrawal = attrsJson.copy(obj = attrsJson.obj.map {
        case ("withdrawals", _) =>
          "withdrawals" -> JArray(
            List(
              JObject(
                "index" -> JString("0x1"),
                "validatorIndex" -> JString("0x2"),
                "address" -> JString("0x" + "ab" * 20),
                "amount" -> JString("0x3")
              )
            )
          )
        case other => other
      })
      val req = decodeCommit
        .decodeJson(Some(JArray(List(withWithdrawal, JArray(Nil), JString("0x")))))
        .getOrElse(fail("decode failed"))

      req.payloadAttributes.timestamp shouldBe 0x228L
      req.payloadAttributes.parentBeaconBlockRoot shouldBe Some(ByteString(Array.fill(32)(0xcf.toByte)))
      req.payloadAttributes.withdrawals.map(_.map(_.amount)) shouldBe Some(Seq(BigInt(3)))
    }

    "reject params that are not an array of the expected arity" taggedAs UnitTest in {
      decodeBuild.decodeJson(Some(JArray(List(JString("0x11"))))).isLeft shouldBe true
      decodeCommit.decodeJson(None).isLeft shouldBe true
      decodeBuild.decodeJson(Some(JArray(List(JString("0x" + "11" * 32), attrsJson, JInt(7))))).isLeft shouldBe true
    }

    "encode the commit response as a bare block hash string" taggedAs UnitTest in {
      encodeCommit.encodeJson(CommitBlockResponse(ByteString(Array.fill(32)(0x7f.toByte)))) shouldBe
        JString("0x" + "7f" * 32)
    }

    "emit exactly the fixture's envelope keys, and omit executionRequests pre-Prague" taggedAs UnitTest in
      (new Setup:
        val built: BuildBlockResponse = service
          .buildBlock(BuildBlockRequest(genesisHeader.hash.value, attrs(), Some(Nil), Some(ByteString.empty)))
          .unsafeRunSync()
          .getOrElse(fail("build failed"))

        val prague: List[String] = encodeBuild
          .encodeJson(built.copy(executionRequests = Some(Nil)))
          .asInstanceOf[JObject]
          .obj
          .map(_._1)
        prague should contain theSameElementsAs List(
          "executionPayload",
          "blockValue",
          "blobsBundle",
          "shouldOverrideBuilder",
          "executionRequests"
        )

        val preShanghai: List[String] = encodeBuild
          .encodeJson(built.copy(executionRequests = None))
          .asInstanceOf[JObject]
          .obj
          .map(_._1)
        preShanghai should not contain "executionRequests"

        val bundle: List[String] = encodeBuild
          .encodeJson(built)
          .asInstanceOf[JObject]
          .obj
          .toMap
          .apply("blobsBundle")
          .asInstanceOf[JObject]
          .obj
          .map(_._1)
        bundle should contain theSameElementsAs List("commitments", "proofs", "blobs")
      )
  }

  /** Harness modelled on EngineApiGasLimitElasticitySpec: real VM, ephemeral storage, a funded genesis, and a stub
    * transaction pool that answers immediately.
    */
  /** [[Setup]] over a data source that records the namespaces of each batch, and can lose one whole (B-466). */
  private trait RecordingSetup extends Setup:
    trait Recording extends com.chipprbots.ethereum.db.components.EphemDataSourceComponent:
      override val dataSource: RecordingDataSource = new RecordingDataSource
    override lazy val storagesInstance
        : com.chipprbots.ethereum.db.components.EphemDataSourceComponent & LocalPruningConfigBuilder & com.chipprbots.ethereum.db.components.Storages.DefaultStorages =
      new Recording
        with LocalPruningConfigBuilder
        with com.chipprbots.ethereum.db.components.Storages.DefaultStorages
        with com.chipprbots.ethereum.TestInstanceConfigProvider:
        override protected def statePathLive: Boolean = fixtureOnPositions
    def recorder: RecordingDataSource = storagesInstance.dataSource.asInstanceOf[RecordingDataSource]

  private trait Setup extends EphemBlockchainTestSetup:

    implicit override def blockchainConfig: BlockchainConfig =
      initBlockchainConfig
        // a chain past its merge: without a terminal total difficulty import refuses a header of difficulty 0
        .copy(networkType = NetworkType.ETH, terminalTotalDifficulty = Some(BigInt(0)))
        .withUpdatedForkBlocks(_.copy(londonBlockNumber = BigInt(0)))

    // REAL validators, not ScenarioSetup's MockValidatorsAlwaysSucceed. The whole point of the
    // invalid-transaction cases is that signed-transaction validation (nonce, funds, signature)
    // actually runs and actually fails; with the success mock a nonce-999 transaction sails
    // through and the test silently asserts nothing.
    override lazy val validators: com.chipprbots.ethereum.consensus.validators.Validators =
      com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor(
        com.chipprbots.ethereum.consensus.mining.Protocol.EngineApi
      )

    override lazy val vm: VMImpl = new VMImpl
    override lazy val blockQueue: BlockQueue = BlockQueue(blockchainReader, syncConfig)
    override lazy val blockValidation = new BlockValidation(mining, blockchainReader, blockQueue)

    lazy val blockExec = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      blockValidation
    )
    lazy val forkChoiceManager = new ForkChoiceManager(blockchainReader, blockchainWriter)

    // the pool's resets, as the stub was told them, and the node's one record of the pool's head (B-498)
    val resetsTold: java.util.concurrent.ConcurrentLinkedQueue[
      com.chipprbots.ethereum.transactions.PendingTransactionsManager.HeadReset
    ] = new java.util.concurrent.ConcurrentLinkedQueue()
    lazy val txPoolHead: com.chipprbots.ethereum.transactions.TxPoolHead =
      new com.chipprbots.ethereum.transactions.TxPoolHead

    lazy val pendingTxManager: org.apache.pekko.actor.typed.ActorRef[
      com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command
    ] = classicSystem.spawn(
      org.apache.pekko.actor.typed.scaladsl.Behaviors
        .receiveMessage[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command] {
          case com.chipprbots.ethereum.transactions.PendingTransactionsManager.GetPendingTransactionsReq(replyTo) =>
            replyTo ! com.chipprbots.ethereum.transactions.PendingTransactionsManager
              .PendingTransactionsResponse(Nil)
            org.apache.pekko.actor.typed.scaladsl.Behaviors.same
          case reset: com.chipprbots.ethereum.transactions.PendingTransactionsManager.HeadReset =>
            resetsTold.add(reset)
            org.apache.pekko.actor.typed.scaladsl.Behaviors.same
          case _ => org.apache.pekko.actor.typed.scaladsl.Behaviors.same
        },
      s"ptm-stub-testing-${java.util.UUID.randomUUID()}"
    )
    implicit lazy val typedScheduler: org.apache.pekko.actor.typed.Scheduler = classicSystem.toTyped.scheduler

    lazy val engineApi = new EngineApiService(
      blockchainReader,
      blockchainWriter,
      blockExec,
      forkChoiceManager,
      Some(pendingTxManager),
      txPoolHead = txPoolHead,
      stateHeldInPlace = stateHeldAt
    )(using blockchainConfig, typedScheduler)

    /** How the node commits what it built: by the import, as NodeBuilder wires it. */
    def commitsInPlace: Option[Block => Either[String, Unit]] =
      Some(TestingService.importInPlace(blockchainReader, blockExec)(using blockchainConfig))

    lazy val service = new TestingService(
      engineApi,
      blockchainReader,
      blockchainWriter,
      forkChoiceManager,
      blockTopic = None,
      gasLimitTarget = GasLimitTarget,
      importInPlace = commitsInPlace
    )(using blockchainConfig)

    /** What `testing_commitBlockV1` publishes, as the block topic is told it. */
    val published: java.util.concurrent.ConcurrentLinkedQueue[NewBlockImported] =
      new java.util.concurrent.ConcurrentLinkedQueue()
    lazy val topic: org.apache.pekko.actor.typed.ActorRef[
      org.apache.pekko.actor.typed.pubsub.Topic.Command[NewBlockImported]
    ] =
      val name = s"topic-testing-${java.util.UUID.randomUUID()}"
      val made = classicSystem.spawn(org.apache.pekko.actor.typed.pubsub.Topic[NewBlockImported](name), name)
      // subscribed before anything is published: the topic takes its messages in order
      made ! org.apache.pekko.actor.typed.pubsub.Topic.Subscribe(
        classicSystem.spawn(
          org.apache.pekko.actor.typed.scaladsl.Behaviors.receiveMessage[NewBlockImported] { event =>
            published.add(event)
            org.apache.pekko.actor.typed.scaladsl.Behaviors.same
          },
          s"$name-subscriber"
        )
      )
      made

    /** Every event published before this call, in order: a marker is published after them and waited for. */
    def publishedSoFar(): List[NewBlockImported] =
      import scala.jdk.CollectionConverters.*
      val marker = NewBlockImported(Block(genesisHeader, BlockBody(Nil, Nil)), head = false)
      topic ! org.apache.pekko.actor.typed.pubsub.Topic.Publish(marker)
      val deadline: Long = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
      while !published.contains(marker) && System.nanoTime() < deadline do Thread.onSpinWait()
      published.contains(marker) shouldBe true
      published.asScala.toList.filterNot(_ == marker)

    /** A service whose fork choice answers `outcome` instead of moving the head (B-1214). */
    def withForkChoice(inPlace: Boolean)(outcome: => Either[ForkChoiceManager.Refusal, Unit]): TestingService =
      publishingWith(
        new ForkChoiceManager(blockchainReader, blockchainWriter):
          override def applyForkChoiceState(
              newState: com.chipprbots.ethereum.consensus.engine.ForkChoiceState
          ): Either[ForkChoiceManager.Refusal, Unit] = outcome
        ,
        inPlace
      )

    /** A service on the block topic, with `choices` as its fork choice. */
    def publishingWith(
        choices: ForkChoiceManager,
        inPlace: Boolean,
        fence: com.chipprbots.ethereum.utils.FenceState = com.chipprbots.ethereum.utils.FenceState.Never
    ): TestingService =
      new TestingService(
        engineApi,
        blockchainReader,
        blockchainWriter,
        choices,
        blockTopic = Some(topic),
        gasLimitTarget = GasLimitTarget,
        importInPlace = if inPlace then commitsInPlace else None,
        fence = fence
      )(using blockchainConfig)

    /** A fence that is down, and records, each time it is looked at, whether the thread holds `choices`'s lock. It is
      * looked at inside the head's lock and the chain's, where the commit writes.
      */
    final class WatchingFence(choices: ForkChoiceManager) extends com.chipprbots.ethereum.utils.FenceState:
      val heldWhenLookedAt: java.util.concurrent.ConcurrentLinkedQueue[Boolean] =
        new java.util.concurrent.ConcurrentLinkedQueue()
      def isFenced: Boolean =
        heldWhenLookedAt.add(choices.heldByThisThread)
        false

    /** The same service committing as the hash layout does: the built block stored, then the head moved. */
    lazy val onTheHashLayout = new TestingService(
      engineApi,
      blockchainReader,
      blockchainWriter,
      forkChoiceManager,
      blockTopic = None,
      gasLimitTarget = GasLimitTarget,
      importInPlace = None
    )(using blockchainConfig)

    val senderKeys: org.bouncycastle.crypto.AsymmetricCipherKeyPair = crypto.generateKeyPair(
      new java.security.SecureRandom()
    )
    val senderAddress: Address = Address(
      crypto
        .kec256(
          senderKeys.getPublic
            .asInstanceOf[org.bouncycastle.crypto.params.ECPublicKeyParameters]
            .getQ
            .getEncoded(false)
            .tail
        )
        .drop(12)
    )

    private val genesisStateRoot =
      val world = InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        scratchState,
        (n: BigInt) => blockchainReader.getBlockHeaderByNumber(n).map(_.hash.value),
        UInt256.Zero,
        ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash),
        noEmptyAccounts = false,
        ethCompatibleStorage = true
      )
      val funded = world.saveAccount(
        senderAddress,
        Account(balance = UInt256(BigInt("1000000000000000000")))
      )
      InMemoryWorldStateProxy.persistState(funded).stateRootHash

    val genesisHeader: BlockHeader = BlockHeader(
      parentHash = BlockHash(ByteString(new Array[Byte](32))),
      ommersHash = BlockHash(BlockHeader.EmptyOmmers),
      beneficiary = ByteString(new Array[Byte](20)),
      stateRoot = TrieRoot(genesisStateRoot),
      transactionsRoot = TrieRoot(BlockHeader.EmptyMpt),
      receiptsRoot = TrieRoot(BlockHeader.EmptyMpt),
      logsBloom = BloomFilter.Empty,
      difficulty = Difficulty.Zero,
      number = BlockNumber(0),
      gasLimit = GasAmount(GenesisGasLimit),
      gasUsed = GasAmount(0),
      unixTimestamp = Timestamp(1000),
      extraData = ByteString.empty,
      mixHash = BlockHash(ByteString(new Array[Byte](32))),
      nonce = ByteString(new Array[Byte](8)),
      extraFields = HefPostOlympia(BaseFeeCalculator.InitialBaseFee)
    )

    holdState(Block(genesisHeader, BlockBody(Nil, Nil)))

    def attrs(ts: Long = 1001L): PayloadAttributes = PayloadAttributes(
      timestamp = ts,
      prevRandao = ByteString(Array.fill(32)(0x42.toByte)),
      suggestedFeeRecipient = Address(ByteString(new Array[Byte](20)))
      // no withdrawals: these timestamps are before Shanghai, and import refuses a body that has them there
    )

    /** A signed, fundable value transfer at `nonce`, in the raw form the RPC parameter carries.
      *
      * Type-2 (EIP-1559) on purpose: every transaction in the execution-apis testing_* fixtures is type-2, and the
      * y-parity signing schema sidesteps the legacy EIP-155 `v = chainId*2+35` encoding, which does not fit this
      * chain's id.
      */
    def rawTx(
        nonce: BigInt,
        to: Option[Address] = Some(Address(0x42)),
        gas: BigInt = 21000,
        data: String = ""
    ): ByteString =
      val tx = TransactionWithDynamicFee(
        chainId = blockchainConfig.chainId.value,
        nonce = nonce,
        maxPriorityFeePerGas = BigInt(500),
        maxFeePerGas = BigInt(2_000_000_000L),
        gasLimit = GasAmount(gas),
        receivingAddress = to,
        value = BigInt(1),
        payload = ByteString(org.bouncycastle.util.encoders.Hex.decode(data)),
        accessList = Nil
      )
      val stx = SignedTransaction.sign(tx, senderKeys, Some(blockchainConfig.chainId.value))
      ByteString(rlpEncode(SignedTransactionEnc(stx).toRLPEncodable))
