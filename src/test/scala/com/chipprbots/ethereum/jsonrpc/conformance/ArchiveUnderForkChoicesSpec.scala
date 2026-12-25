package com.chipprbots.ethereum.jsonrpc.conformance

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpecLike

import com.chipprbots.ethereum.consensus.engine.EngineApiService
import com.chipprbots.ethereum.consensus.engine.ForkChoiceState
import com.chipprbots.ethereum.consensus.engine.PayloadAttributes
import com.chipprbots.ethereum.consensus.engine.PayloadStatus
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Withdrawal
import com.chipprbots.ethereum.jsonrpc.DebugTracingService.TraceConfig
import com.chipprbots.ethereum.mpt.NibblePath
import com.chipprbots.ethereum.mpt.PositionTestKit.RawTrieWalk
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Spec 018 T356a, as far as it goes without a consensus client (B-1149, beacon B2): a chain from the merge to
  * Amsterdam, each block of it kept as a layer when it comes and written when the fork choice names it, with branches
  * the head goes onto and leaves again. '''Every node of every state is read back through the node's readers''', of the
  * chain and of each branch while the head is on it.
  */
class ArchiveUnderForkChoicesSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with RpcReadersCompared:

  private given IORuntime = IORuntime.global
  private given Scheduler = system.scheduler

  // The records lead no further back than the branches need: what is read behind that is read out of the history.
  override protected def tuned(config: StateConfig): StateConfig =
    config.copy(pruning = config.pruning.copy(mode = StateConfig.Mode.Archive), archiveViewReach = 4)

  /** Where the first Shanghai block is, by the chain's configuration: a consensus client's blocks from there on. */
  private lazy val ofTheClient: Int = RpcCompatNode.blocks.indexWhere(_.body.withdrawals.isDefined)

  private def rows(source: EphemDataSource, families: IndexedSeq[Byte]*): Seq[(ByteString, ByteString)] =
    families.flatMap(
      source
        .scanRange(_, Array.emptyByteArray, Array.fill[Byte](128)(0xff.toByte))
        .map((key, value) => ByteString(key) -> ByteString(value))
    )

  /** Each stored node of each state of `headers`, asked of `node` as a reader asks, by its place and its hash. The
    * places come from a walk from the state root in the header, over every node the database holds by its hash: a node
    * that is not there, or a state that is not whole, fails the walk.
    */
  private def readsBack(node: RpcCompatNode, source: EphemDataSource, headers: Seq[BlockHeader]): Unit =
    val nodes = rows(
      source,
      Namespaces.StateTriePathNamespace,
      Namespaces.StorageTriePathNamespace,
      Namespaces.AccountTrieHistoryNamespace,
      Namespaces.StorageTrieHistoryNamespace
    ).map((_, value) => ByteString(kec256(value.toArray)) -> value).toMap
    headers.foreach { header =>
      ReadScope.run {
        val storage = node.blockchainReader.stateAt(header)
        RawTrieWalk
          .statePositions(header.stateRoot.value.toArray, wanted => nodes(ByteString(wanted)).toArray)
          .foreach { (trie, held) =>
            val reader = storage.forOwner(trie)
            held.foreach { (hp, encoded) =>
              val path = NibblePath.fromHexPrefix(hp.toArray)
              withClue(s"block ${header.number.value}, [${path.show}]: ") {
                ByteString(reader.getAt(path, kec256(encoded.toArray)).encode) shouldBe encoded
              }
            }
          }
      }
    }

  /** An archive that is told what to execute and which block is the head, as a consensus client tells it. */
  final private class Following:
    val source: EphemDataSource = EphemDataSource()
    val (node, execution) = unified(source, tuned)
    private given BlockchainConfig = node.blockchainConfig
    val reader = node.blockchainReader
    def pathState: com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage =
      node.storagesInstance.storages.pathStateStorage.get
    val engine = new EngineApiService(
      reader,
      node.blockchainWriter,
      execution,
      node.forkChoiceManager,
      None,
      stateHeldInPlace = Some(() => pathState.anchor.map(_.hash))
    )
    val none: ByteString = ByteString(new Array[Byte](32))
    def choose(head: Block, attributes: Option[PayloadAttributes] = None): Option[ByteString] =
      val answer =
        engine.forkchoiceUpdated(ForkChoiceState(head.header.hash.value, none, none), attributes).unsafeRunSync()
      answer.map(_.payloadStatus.status) shouldBe Right(PayloadStatus.Valid)
      pathState.anchor.map(_.hash) shouldBe Some(head.header.hash.value)
      answer.toOption.flatMap(_.payloadId)

    def imported(block: Block, adopt: Boolean): Unit =
      val weight = reader.getChainWeightByHash(block.header.parentHash).getOrElse(ChainWeight.zero)
      execution.executeAndValidateBlocks(List(block), weight, adoptEachBlock = adopt)._2 shouldBe None

    /** A payload: executed beside the disk, and nothing moved. */
    def kept(block: Block): Unit =
      val held = pathState.anchor
      imported(block, adopt = false)
      pathState.anchor shouldBe held

    /** A block built on the head, of withdrawals and the system contracts' work, unlike any of the chain's. */
    def built(on: Block, n: Int): Block =
      val h = on.header
      val attributes = PayloadAttributes(
        h.unixTimestamp.toLong + 10,
        ByteString(kec256(s"randao $n".getBytes)),
        Address(0x4200 + n),
        withdrawals = Some(
          Seq(
            Withdrawal(BigInt(9000 + n), BigInt(1), Address(0xaaa000 + n), BigInt(1000000 + n)),
            Withdrawal(
              BigInt(9100 + n),
              BigInt(2),
              Address(Hex.decode(accounts(n % accounts.size).drop(2))),
              BigInt(7)
            )
          )
        ),
        parentBeaconBlockRoot =
          Option.when(h.unixTimestamp.toLong + 10 >= 420)(ByteString(kec256(s"beacon root $n".getBytes))),
        slotNumber = Option.when(h.unixTimestamp.toLong + 10 >= 570)(BigInt(5000 + n))
      )
      val id = choose(on, Some(attributes))
      withClue(s"a payload on block ${h.number.value}: ")(id should not be empty)
      engine.getPayload(id.get).unsafeRunSync().fold(e => fail(s"nothing was built: $e"), identity)

  "An archive that follows fork choices from the merge to Amsterdam" should "read back every state of the chain, and of each branch while the head is on it" taggedAs
    (UnitTest, ConsensusTest) in {
      val following = new Following
      import following.*
      val genesis = reader.getBlockHeaderByNumber(0).get
      val (mined, sent) = RpcCompatNode.blocks.splitAt(ofTheClient)
      mined.foreach(imported(_, adopt = true))
      choose(mined.last)
      var (branches, reversed) = (0, 0)
      sent.zipWithIndex.foreach { (block, i) =>
        withClue(s"block ${block.header.number.value}: ") {
          val parent = RpcCompatNode.blocks(ofTheClient + i - 1)
          kept(block)
          if i % 3 == 1 then
            // the head goes onto a branch first, one to three blocks long, and back across it to the chain
            val branch = (1 to 1 + branches % 3).scanLeft(parent) { (on, n) =>
              val made = built(on, i * 10 + n)
              kept(made)
              choose(made)
              made
            }
            branches += 1
            reversed += branch.size - 1
            val below = (genesis +: RpcCompatNode.blocks.take(ofTheClient + i).map(_.header)).takeRight(3)
            readsBack(node, source, below ++ branch.tail.map(_.header))
          choose(block)
        }
      }
      branches should be > 5
      reversed should be > 10

      // every state there ever was on the chain
      val chain = genesis +: RpcCompatNode.blocks.map(_.header)
      reader.getBestBlockHeader.map(_.hash) shouldBe Some(chain.last.hash)
      readsBack(node, source, chain)
      // and what the accounts hold, against the hash store
      chain.foreach { header =>
        accounts.foreach { address =>
          val at = hex(header.number.value)
          val of = org.json4s.JString(address)
          ask(node, "eth_getBalance", of, at) shouldBe ask(onHashes, "eth_getBalance", of, at)
          ask(node, "eth_getStorageAt", of, hex(0), at) shouldBe ask(onHashes, "eth_getStorageAt", of, hex(0), at)
        }
      }

      // The families are what the same chain leaves when each block is committed in place, and nothing of a branch.
      val straight = EphemDataSource()
      val (other, onOther) = unified(straight, tuned)
      importing(other, onOther)(using node.blockchainConfig)
      Seq(
        Namespaces.StateTriePathNamespace,
        Namespaces.StorageTriePathNamespace,
        Namespaces.AccountTrieHistoryNamespace,
        Namespaces.StorageTrieHistoryNamespace
      ).foreach(family => rows(source, family).toMap shouldBe rows(straight, family).toMap)

      // It is what the test is of: withdrawals, and the storage of the system contracts changing in one block and
      // another. Not that of EIP-7251's: no transaction of this chain asks for a consolidation, so it is called and
      // writes nothing. A contract made and destroyed in one block (EIP-6780) is in `ArchiveWritesSpec`.
      sent.count(_.body.withdrawals.exists(_.nonEmpty)) should be > 0
      val history = rows(source, Namespaces.StorageTrieHistoryNamespace).map(_._1)
      Seq(
        "EIP-4788" -> "000f3df6d732807ef1319fb7b8bb8522d0beac02",
        "EIP-2935" -> "0000f90827f1c53a10cb7a02335b175320002935",
        "EIP-7002" -> "00000961ef480eb55e80d19ad83579a64c007002"
      ).foreach { (eip, address) =>
        withClue(s"$eip: ")(history.count(_.startsWith(kec256(Hex.decode(address)))) should be > 1)
      }
      val destroying = debug(onHashes)
        .traceChainBlockRange(
          com.chipprbots.ethereum.jsonrpc.BlockParam.WithNumber(mined.size),
          com.chipprbots.ethereum.jsonrpc.BlockParam.WithNumber(chain.size - 1),
          TraceConfig()
        )
        .unsafeRunSync()
        .toOption
        .get
        .count(_.toString.contains("SELFDESTRUCT"))
      info(s"$branches branches, $reversed blocks reversed, SELFDESTRUCT in $destroying blocks")
    }

  // B-1177: down the head's own chain, with nothing in the place of the blocks it leaves
  it should "drop the history of the blocks the head is taken back from, read every state below, and hold them again when it goes up" taggedAs
    (UnitTest, ConsensusTest) in {
      val following = new Following
      import following.*
      val families = Seq(
        Namespaces.StateTriePathNamespace,
        Namespaces.StorageTriePathNamespace,
        Namespaces.AccountTrieHistoryNamespace,
        Namespaces.StorageTrieHistoryNamespace
      )
      def held = families.map(family => rows(source, family).toMap)
      val genesis = reader.getBlockHeaderByNumber(0).get
      val (mined, sent) = RpcCompatNode.blocks.splitAt(ofTheClient)
      mined.foreach(imported(_, adopt = true))
      choose(mined.last)
      val above = sent.take(8)
      // what the archive holds with the head at each block, as the chain goes up
      val heldAt = above.map { block =>
        kept(block)
        choose(block)
        held
      }
      Seq(5, 1).foreach { at =>
        withClue(s"back to block ${above(at).header.number.value}: ") {
          choose(above(at))
          held shouldBe heldAt(at)
          readsBack(node, source, (genesis +: (mined ++ above.take(at + 1)).map(_.header)).toSeq)
          // the heights it left name no block, and are answered as any height above the head
          val dropped = hex(above(at + 1).header.number.value)
          val beyond = hex(above.last.header.number.value + 100)
          val of = org.json4s.JString(accounts.head)
          ask(node, "eth_getBalance", of, dropped) shouldBe ask(node, "eth_getBalance", of, beyond)
          reader.getBlockHeaderByNumber(above(at + 1).header.number.value) shouldBe None
        }
      }
      choose(above.last)
      held shouldBe heldAt.last
      readsBack(node, source, above.map(_.header))
    }

  "A read by a block's number" should "be answered with the block that took its place, when a reorganisation comes between" taggedAs
    (UnitTest, ConsensusTest, RPCTest) in {
      import org.json4s.*
      import com.chipprbots.ethereum.jsonrpc.BlockParam
      import com.chipprbots.ethereum.jsonrpc.EthProofService
      import com.chipprbots.ethereum.jsonrpc.EthUserService
      import com.chipprbots.ethereum.jsonrpc.EthUserService.*
      import com.chipprbots.ethereum.jsonrpc.JsonRpcError
      import com.chipprbots.ethereum.jsonrpc.PendingSource
      import com.chipprbots.ethereum.jsonrpc.ProofService.*
      import com.chipprbots.ethereum.jsonrpc.StateRead
      import com.chipprbots.ethereum.domain.BlockchainReader

      val following = new Following
      import following.*
      val (mined, sent) = RpcCompatNode.blocks.splitAt(ofTheClient)
      mined.foreach(imported(_, adopt = true))
      choose(mined.last)
      // the chain to `fork`, three blocks of a branch on it, and then the chain to `tip`, so far above that `replaced` is
      // out of the records
      val (fork, replaced, tip) = (sent(1), sent(2), sent(8))
      sent.take(2).foreach { block =>
        kept(block)
        choose(block)
      }
      kept(replaced)
      val branch = (1 to 3).scanLeft(fork) { (on, n) =>
        val made = built(on, 700 + n)
        kept(made)
        choose(made)
        made
      }
      val other = branch(1)
      other.header.number shouldBe replaced.header.number
      choose(replaced)
      sent.slice(3, 9).foreach { block =>
        kept(block)
        choose(block)
      }

      // The services over a reader that lets the head go over to the branch once a block's header is found, and before
      // its state is asked for.
      val armed = new java.util.concurrent.atomic.AtomicBoolean(false)
      val between = BlockchainReader(
        node.storagesInstance.storages,
        afterLayerLook = () => if armed.compareAndSet(true, false) then choose(branch.last): Unit
      )
      val users = new EthUserService(
        node.blockchain,
        between,
        node.mining,
        node.storagesInstance.storages.evmCodeStorage,
        node
      )
      val proofs =
        new EthProofService(
          node.blockchain,
          between,
          PendingSource.Unavailable,
          node.blockchainConfig.ethCompatibleStorage
        )
      // one that only the branch pays: a withdrawal of its first block
      val paid = Address(0xaaa000 + 701)
      val contract = Address(Hex.decode("0000f90827f1c53a10cb7a02335b175320002935"))
      val slots = (0 to 60).map(BigInt(_))
      val asked: Seq[(String, BlockParam => Either[JsonRpcError, Any])] = Seq(
        "eth_getBalance" -> (at => users.getBalance(GetBalanceRequest(paid, at)).unsafeRunSync()),
        "eth_getTransactionCount" ->
          (at => users.getTransactionCount(GetTransactionCountRequest(paid, at)).unsafeRunSync()),
        "eth_getStorageAt" -> (at => users.getStorageAt(GetStorageAtRequest(contract, 1, at)).unsafeRunSync()),
        "eth_getStorageRoot" -> (at => users.getStorageRoot(GetStorageRootRequest(contract, at)).unsafeRunSync()),
        "eth_getStorageValues" ->
          (at =>
            users
              .getStorageValues(GetStorageValuesRequest(Seq(StorageValuesEntry("0x", contract, slots)), at))
              .unsafeRunSync()
          ),
        "eth_getCode" -> (at => users.getCode(GetCodeRequest(contract, at)).unsafeRunSync()),
        "eth_getProof" ->
          (at => proofs.getProof(GetProofRequest(paid, slots.map(slot => StorageProofKey(slot)), at)).unsafeRunSync()),
        "a request that executes" ->
          (at =>
            StateRead
              .request(StateRead.reading {
                users.resolveHeader(at).map { found =>
                  between.accountIn(between.scratchStateAt(found.header), found.header, paid)
                }
              })
              .unsafeRunSync()
          )
      )
      val byNumber = BlockParam.WithNumber(replaced.header.number.value)
      val byHash = BlockParam.WithHash(replaced.header.hash.value)
      asked.foreach { (method, ask) =>
        withClue(s"$method: ") {
          choose(tip)
          val was = ask(byNumber)
          was shouldBe ask(byHash)
          armed.set(true)
          val answer = ask(byNumber)
          armed.get shouldBe false
          pathState.anchor.map(_.hash) shouldBe Some(branch.last.header.hash.value)
          answer.isRight shouldBe true
          answer shouldBe ask(BlockParam.WithHash(other.header.hash.value))
          if Set("eth_getBalance", "eth_getProof", "a request that executes")(method) then answer should not be was
          // named by its hash it is the block that was asked for, and no other: not held
          choose(tip)
          armed.set(true)
          ask(byHash) shouldBe Left(JsonRpcError.StateNotHeld)
          armed.get shouldBe false
          ask(byHash) shouldBe Left(JsonRpcError.StateNotHeld)
        }
      }
      // over JSON-RPC, once it is over: the number is the new block's
      val ofPaid = JString("0x" + Hex.toHexString(paid.bytes.toArray))
      val balance = ask(node, "eth_getBalance", ofPaid, hex(replaced.header.number.value))
      (balance \ "result") shouldBe hex(BigInt(1000701) * BigInt(10).pow(9))
    }
