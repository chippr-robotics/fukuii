package com.chipprbots.ethereum.consensus

import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList
import cats.effect.unsafe.IORuntime

import org.scalamock.scalatest.MockFactory
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.NormalPatience
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.EveryStateReadable
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImportFailedDueToMissingNode
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImportResult
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImportStateFault
import com.chipprbots.ethereum.blockchain.sync.regular.MovedOff
import com.chipprbots.ethereum.consensus.Consensus.BranchExecutionFailure
import com.chipprbots.ethereum.consensus.Consensus.ConsensusErrorDueToMissingNode
import com.chipprbots.ethereum.consensus.Consensus.ConsensusStateFault
import com.chipprbots.ethereum.consensus.Consensus.ExtendedCurrentBestBranch
import com.chipprbots.ethereum.consensus.Consensus.ExtendedCurrentBestBranchPartially
import com.chipprbots.ethereum.consensus.Consensus.KeptCurrentBestBranch
import com.chipprbots.ethereum.consensus.Consensus.SelectedNewBestBranch
import com.chipprbots.ethereum.consensus.Consensus.SelectedNewBestBranchPartially
import com.chipprbots.ethereum.consensus.engine.DesignatedHead
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.BranchPin
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockAccessList
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.ledger.BlockData
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockExecutionError
import com.chipprbots.ethereum.ledger.BlockExecutionError.MPTError
import com.chipprbots.ethereum.ledger.BlockExecutionError.ValidationAfterExecError
import com.chipprbots.ethereum.ledger.BlockQueue
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config.SyncConfig

class ConsensusImplSpec extends AnyFlatSpec with Matchers with ScalaFutures with NormalPatience with MockFactory:
  import ConsensusImplSpec.*
  "Consensus" should "extend the current best chain" taggedAs (UnitTest, ConsensusTest) in new ConsensusSetup:
    val chainExtension: List[Block] = BlockHelpers.generateChain(3, initialBestBlock)

    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(chainExtension)).unsafeToFuture()) {
      _ shouldBe a[ExtendedCurrentBestBranch]
    }

    blockchainReader.getBestBlock shouldBe Some(chainExtension.last)

  it should "hand peer-supplied access lists to execution, and take the unchanged path without them" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    val chainExtension: List[Block] = BlockHelpers.generateChain(2, initialBestBlock)
    val lists: Map[ByteString, BlockAccessList] = Map(chainExtension.head.hash.value -> BlockAccessList(Nil))

    whenReady(
      consensus.evaluateBranchWithAccessLists(NonEmptyList.fromListUnsafe(chainExtension), lists).unsafeToFuture()
    )(_ shouldBe a[ExtendedCurrentBestBranch])
    suppliedLists shouldBe Some(lists)

    suppliedLists = None
    val next: List[Block] = BlockHelpers.generateChain(1, chainExtension.last)
    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(next)).unsafeToFuture())(
      _ shouldBe a[ExtendedCurrentBestBranch]
    )
    suppliedLists shouldBe None

  it should "extends the branch partially if one block is invalid" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    val chainExtension: List[Block] = BlockHelpers.generateChain(3, initialBestBlock)
    setFailingBlock(chainExtension(1))

    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(chainExtension)).unsafeToFuture()) {
      _ shouldBe a[ExtendedCurrentBestBranchPartially]
    }
    blockchainReader.getBestBlock shouldBe Some(chainExtension.head)

  it should "keep the current best chain if the passed one is not better" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    val chainWithLowWeight: List[Block] =
      BlockHelpers.generateChain(3, initialChain(2), b => b.copy(header = b.header.copy(difficulty = Difficulty(1))))

    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(chainWithLowWeight)).unsafeToFuture()) {
      _ shouldBe KeptCurrentBestBranch
    }
    blockchainReader.getBestBlock shouldBe Some(initialBestBlock)

  it should "reorganise the chain if the new chain is better" taggedAs (UnitTest, ConsensusTest) in new ConsensusSetup:
    val newBetterBranch: List[Block] =
      BlockHelpers.generateChain(
        3,
        initialChain(2),
        b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000)))
      )

    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(newBetterBranch)).unsafeToFuture()) {
      _ shouldBe a[SelectedNewBestBranch]
    }
    blockchainReader.getBestBlock shouldBe Some(newBetterBranch.last)

  // B-345: the node's consensus (NodeBuilder's) tells as much of a reorganisation as the block queue keeps behind the
  // head, `sync.max-queued-block-number-behind`; B-344: of the blocks it moved the head onto too, the nearest it.
  it should "tell of a reorganisation as many blocks of each branch as the sync setting keeps behind the head" taggedAs (
    UnitTest,
    ConsensusTest
  ) in (new ConsensusSetup:
    override lazy val syncConfig: SyncConfig =
      SyncConfig(instanceConfig.config).copy(maxQueuedBlockNumberBehind = 2)
    // b2..b4 leave the canonical chain; b2'..b5', heavier, become it
    val newBetterBranch: List[Block] =
      BlockHelpers.generateChain(
        4,
        initialChain(1),
        b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000)))
      )

    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(newBetterBranch)).unsafeToFuture()) {
      case SelectedNewBestBranch(oldBranch, newBranch, weights, _) =>
        oldBranch shouldBe initialChain.takeRight(2)
        newBranch shouldBe newBetterBranch.takeRight(2)
        weights.size shouldBe 2
      case other => fail(s"expected SelectedNewBestBranch, got $other")
    }
    blockchainReader.getBestBlock shouldBe Some(newBetterBranch.last)
  )

  // execute-first: chain advances to the last successfully executed block even on partial failure
  it should "return an error a block execution is failing during a reorganisation" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    val newBetterBranch: List[Block] =
      BlockHelpers.generateChain(
        3,
        initialChain(2),
        b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000)))
      )

    // first block succeeds, second fails
    setFailingBlock(newBetterBranch(1))

    // B-291: the prefix that became the head is told as a reorganisation, with the failure
    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(newBetterBranch)).unsafeToFuture()) {
      _ shouldBe a[SelectedNewBestBranchPartially]
    }
    // chain advances to the first successful block, not reverted to pre-reorg tip
    blockchainReader.getBestBlock shouldBe Some(newBetterBranch.head)

  // execute-first: when ALL new-branch blocks fail, the old canonical chain is completely untouched
  it should "leave the old chain unchanged when all reorg blocks fail to execute" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    val newBetterBranch: List[Block] =
      BlockHelpers.generateChain(
        3,
        initialChain(2),
        b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000)))
      )

    // first block fails immediately — no blocks execute
    setFailingBlock(newBetterBranch.head)

    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(newBetterBranch)).unsafeToFuture()) {
      _ shouldBe a[BranchExecutionFailure]
    }
    // old chain untouched — no revertChainReorganisation, no bestBlock side-effects
    blockchainReader.getBestBlock shouldBe Some(initialBestBlock)

  // execute-first: old branch blocks remain accessible by hash after successful reorg (not deleted)
  it should "retain old branch blocks in the DB after a successful reorganisation" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    val oldTip = initialBestBlock // b4
    val oldBlock: Block = initialChain(3) // b3 (gets evicted)
    val newBetterBranch: List[Block] =
      BlockHelpers.generateChain(
        3,
        initialChain(2),
        b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000)))
      )

    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(newBetterBranch)).unsafeToFuture()) {
      _ shouldBe a[SelectedNewBestBranch]
    }
    blockchainReader.getBestBlock shouldBe Some(newBetterBranch.last)
    // stale old-branch blocks are NOT deleted (reference client behaviour — GC'd by RocksDB)
    blockchainReader.getBlockByHash(oldTip.hash) shouldBe Some(oldTip)
    blockchainReader.getBlockByHash(oldBlock.hash) shouldBe Some(oldBlock)

  // execute-first eliminates the minority-tip loop: depth-1 reorg succeeds without pre-emptive SetHead
  it should "handle a depth-1 reorg where a minority block is at the canonical tip" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    // single block at same height as initialBestBlock (b4), building on b3
    val newTip: List[Block] =
      BlockHelpers.generateChain(
        1,
        initialChain(3),
        b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000)))
      )

    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(newTip)).unsafeToFuture()) {
      _ shouldBe a[SelectedNewBestBranch]
    }
    // new block is canonical, old b4 is stale (still accessible, not deleted)
    blockchainReader.getBestBlock shouldBe Some(newTip.head)
    blockchainReader.getBlockByHash(initialBestBlock.hash) shouldBe Some(initialBestBlock)

  // ---------------------------------------------------------------------------------------------------------------
  // PoW fork choice under the PRODUCTION wiring of the PoS arm.
  //
  // In production ConsensusImpl is never built with `designatedHead = None`: NodeBuilder passes
  // `Some(designatedHead)`, a DesignatedHead.LateBound, on EVERY network. On ETC/Mordor/Gorgoroth that holder is
  // never bound (EngineApiBuilder.bindDesignatedHead requires the Engine API AND a terminal-total-difficulty), so its
  // `headBlockHash` is None. These cases pin that shape explicitly — an unbound LateBound — and show that the TD rule
  // is the whole decision under it.
  // ---------------------------------------------------------------------------------------------------------------

  it should "KEEP the current chain for an equal-TD competing PoW branch at its height when the coin keeps it, under an unbound LateBound" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup(coin = () => 0.5):
    // Same height as the tip and same per-block difficulty (generateBlock copies the parent's), so equal total
    // difficulty. core-geth's tie rule (B-284): at the same height, neither block this node's own, the coin decides;
    // from one half it keeps the chain.
    val equalTdBranch: List[Block] = BlockHelpers.generateChain(2, initialChain(2))
    val etcShaped: ConsensusImpl = consensusWith(Some(new DesignatedHead.LateBound))

    whenReady(etcShaped.evaluateBranch(NonEmptyList.fromListUnsafe(equalTdBranch)).unsafeToFuture()) {
      _ shouldBe KeptCurrentBestBranch
    }
    blockchainReader.getBestBlock shouldBe Some(initialBestBlock)

  it should "SELECT an equal-TD competing PoW branch at its height when the coin takes it, under an unbound LateBound" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup(coin = () => 0.0):
    val equalTdBranch: List[Block] = BlockHelpers.generateChain(2, initialChain(2))
    val etcShaped: ConsensusImpl = consensusWith(Some(new DesignatedHead.LateBound))

    whenReady(etcShaped.evaluateBranch(NonEmptyList.fromListUnsafe(equalTdBranch)).unsafeToFuture()) {
      _ shouldBe a[SelectedNewBestBranch]
    }
    blockchainReader.getBestBlock shouldBe Some(equalTdBranch.last)

  it should "SELECT a heavier competing PoW branch, under an unbound LateBound" taggedAs (UnitTest, ConsensusTest) in
    (new ConsensusSetup:
      val heavierBranch: List[Block] =
        BlockHelpers.generateChain(
          2,
          initialChain(2),
          b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000)))
        )
      val etcShaped: ConsensusImpl = consensusWith(Some(new DesignatedHead.LateBound))

      whenReady(etcShaped.evaluateBranch(NonEmptyList.fromListUnsafe(heavierBranch)).unsafeToFuture()) {
        _ shouldBe a[SelectedNewBestBranch]
      }
      blockchainReader.getBestBlock shouldBe Some(heavierBranch.last)
    )

  it should "be sensitive to the binding — a BOUND holder does change the equal-TD outcome" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    // The permanent form of the negative control for the two cases above. Same equal-TD branch, same constructor
    // shape, the only difference is that the holder is bound to a head on that branch — and the result flips. So
    // the unbound cases pass because the binding gate holds, not because nothing reaches the arm.
    val equalTdBranch: List[Block] = BlockHelpers.generateChain(2, initialChain(2))
    val holder = new DesignatedHead.LateBound
    holder.bind(DesignatedHead(() => Some(equalTdBranch.last.hash.value)))

    whenReady(consensusWith(Some(holder)).evaluateBranch(NonEmptyList.fromListUnsafe(equalTdBranch)).unsafeToFuture()) {
      _ shouldBe a[SelectedNewBestBranch]
    }

  it should "read the cake's own DesignatedHead holder — the wiring every other case in this spec runs under" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup(coin = () => 0.5):
    // `consensus` in this spec is NodeBuilder's ConsensusBuilder.consensus (StdTestMiningBuilder mixes it in), i.e.
    // `new ConsensusImpl(..., Some(invalidChainReporter), Some(designatedHead))`. Unbound, it keeps an equal-TD
    // branch the coin keeps (B-284); binding THAT holder flips it. This proves every pre-existing case above already ran under the
    // production shape, with an unbound LateBound.
    val equalTdBranch: List[Block] = BlockHelpers.generateChain(2, initialChain(2))
    designatedHead.isBound shouldBe false
    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(equalTdBranch)).unsafeToFuture()) {
      _ shouldBe KeptCurrentBestBranch
    }

    designatedHead.bind(DesignatedHead(() => Some(equalTdBranch.last.hash.value)))
    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(equalTdBranch)).unsafeToFuture()) {
      _ shouldBe a[SelectedNewBestBranch]
    }

  it should "keep the old head when the PoS designated-head arm's branch fails after a valid prefix (B-505)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    // Equal-TD branch b3'..b4' (same height, same TD as b3..b4, so NOT heavier) is selected solely because the bound
    // holder names b4'; b4' fails, so only b3' executes. Until B-505 this arm moved best to b3' on the hash layout. The
    // unified layout (`settleOnLayers`, the user's decision of 2026-11-14) and go-ethereum (SetCanonical only on a head
    // inserted whole) keep b4: the consensus layer's branch becomes the head whole or not at all.
    val equalTdBranch: List[Block] = BlockHelpers.generateChain(2, initialChain(2))
    val holder = new DesignatedHead.LateBound
    holder.bind(DesignatedHead(() => Some(equalTdBranch.last.hash.value)))
    setFailingBlock(equalTdBranch(1))

    whenReady(consensusWith(Some(holder)).evaluateBranch(NonEmptyList.fromListUnsafe(equalTdBranch)).unsafeToFuture()) {
      case BranchExecutionFailure(toEnqueue, failing, _) =>
        // the executed prefix is queued again, as a lighter prefix of the weight arm is
        toEnqueue shouldBe List(equalTdBranch.head)
        failing shouldBe equalTdBranch(1).hash.value
      case other => fail(s"not a failure of the branch: $other")
    }
    blockchainReader.getBestBlock shouldBe Some(initialBestBlock)
    blockchainReader.getBlockHeaderByNumber(initialChain(3).number.value).map(_.hash) shouldBe
      Some(initialChain(3).hash)

  it should "keep the heavier old head when a weight-selected reorg executes only a lighter prefix (core-geth)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    // The weight-selected counterpart of the case above, with the ETC-shaped (unbound) holder: b3' at difficulty 1,
    // b4'/b5' heavy. The whole branch outweighs b3..b4, so it is selected and executed; b4' fails, and b3' alone does
    // not outweigh b4. core-geth's writeBlockAndSetHead keeps b4, and the index at height 3 goes back to b3.
    val branch: List[Block] = BlockHelpers.generateChain(
      3,
      initialChain(2),
      b =>
        b.copy(header =
          b.header.copy(difficulty =
            Difficulty(if b.number.value == initialChain(2).number.value + 1 then 1 else 10000000)
          )
        )
    )
    setFailingBlock(branch(1))

    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(branch)).unsafeToFuture()) {
      _ shouldBe a[BranchExecutionFailure]
    }
    blockchainReader.getBestBlock shouldBe Some(initialBestBlock)
    blockchainReader.getBlockHeaderByNumber(initialChain(3).number.value).map(_.hash) shouldBe Some(
      initialChain(3).hash
    )

  // B-291 (forge, C4e part 3 Q4): a weight-selected reorganisation whose valid prefix outweighs the head adopts it, and
  // then meets an invalid block. The blocks it replaced are told, to be queued again and their transactions put back,
  // and the head's followers are told of the new head; before, it was answered as a failure that enqueued the prefix.
  it should "tell a reorganisation whose heavier prefix became the head before an invalid block as one" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    val branch: List[Block] = BlockHelpers.generateChain(
      2,
      initialChain(2),
      b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000)))
    )
    setFailingBlock(branch(1))

    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(branch)).unsafeToFuture()) {
      case SelectedNewBestBranchPartially(oldBranch, newBranch, weights, BranchExecutionFailure(Nil, failing, error)) =>
        oldBranch shouldBe List(initialChain(3), initialChain(4))
        newBranch shouldBe List(branch.head)
        weights should have size 1
        failing shouldBe branch(1).hash.value
        error should startWith(Consensus.ReorganiseFailurePrefix)
      case other => fail(s"not a partial reorganisation: $other")
    }
    blockchainReader.getBestBlock shouldBe Some(branch.head)

  it should "adopt the validated prefix when a later block hits a missing node, and return the error for that block only" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    // b5 extends the best block; b6 executes; b7 hits a missing node. b5 and b6 are validated, so they are adopted
    // exactly as a successful two-block batch would have been, and the retry starts at b7. Before, best stayed put
    // and the whole batch was applied again, which skewed the reference counts of everything b5/b6 touched.
    val branch: List[Block] = BlockHelpers.generateChain(3, initialBestBlock)
    setMissingNodeAt(branch(2))

    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(branch)).unsafeToFuture()) {
      case ConsensusErrorDueToMissingNode(enqueue, _, imported) =>
        enqueue shouldBe Nil
        imported.map(_.block) shouldBe branch.take(2)
      case other => fail(s"expected ConsensusErrorDueToMissingNode, got $other")
    }
    blockchainReader.getBestBlock shouldBe Some(branch(1))

  it should "adopt nothing when the FIRST block of the branch hits a missing node" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    val branch: List[Block] = BlockHelpers.generateChain(2, initialBestBlock)
    setMissingNodeAt(branch.head)

    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(branch)).unsafeToFuture()) {
      case ConsensusErrorDueToMissingNode(_, _, imported) => imported shouldBe Nil
      case other => fail(s"expected ConsensusErrorDueToMissingNode, got $other")
    }
    blockchainReader.getBestBlock shouldBe Some(initialBestBlock)

  // Spec 018 Track C, C4b: a fault of this node's own state ends a batch as a result of its own. The blocks before it
  // are adopted, the rest are handed back to be tried again, and no block is reported invalid: none was judged.
  private def stateFault = BlockExecutionError.StateFaulted(
    new com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable("the head moved under the batch")
  )

  it should "adopt the prefix and hand the rest back when a block meets a fault of this node's state, and report nothing" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    val branch: List[Block] = BlockHelpers.generateChain(4, initialBestBlock)
    val fault: BlockExecutionError.StateFaulted = stateFault
    setFailingBlockWith(branch(2), fault)
    var reported: List[ByteString] = Nil
    val reporter: com.chipprbots.ethereum.consensus.engine.InvalidChainReporter =
      (blockHash: ByteString, _: ByteString) => reported ::= blockHash
    val reporting = new ConsensusImpl(blockchainReader, blockchainWriter, blockExecution, Some(reporter), None)

    whenReady(reporting.evaluateBranch(NonEmptyList.fromListUnsafe(branch)).unsafeToFuture()) {
      case ConsensusStateFault(met, imported, toEnqueue) =>
        (met should be).theSameInstanceAs(fault.fault)
        imported.map(_.block) shouldBe branch.take(2)
        toEnqueue shouldBe branch.drop(2)
      case other => fail(s"expected ConsensusStateFault, got $other")
    }
    blockchainReader.getBestBlock shouldBe Some(branch(1))
    reported shouldBe Nil

  it should "adopt nothing when the FIRST block of the branch meets a fault of this node's state" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    val branch: List[Block] = BlockHelpers.generateChain(2, initialBestBlock)
    setFailingBlockWith(branch.head, stateFault)

    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(branch)).unsafeToFuture()) {
      case ConsensusStateFault(_, imported, toEnqueue) =>
        imported shouldBe Nil
        toEnqueue shouldBe branch
      case other => fail(s"expected ConsensusStateFault, got $other")
    }
    blockchainReader.getBestBlock shouldBe Some(initialBestBlock)

  it should "answer a reorganisation that meets a fault of this node's state as that, and not as a branch that failed" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    // a branch from below the head that outweighs it
    val branch: List[Block] = BlockHelpers.generateChain(
      3,
      initialChain(2),
      b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000)))
    )
    // at the first block of the branch: where a branch that is not adopted as it is executed is refused today
    setFailingBlockWith(branch.head, stateFault)
    var reported: List[ByteString] = Nil
    val reporter: com.chipprbots.ethereum.consensus.engine.InvalidChainReporter =
      (blockHash: ByteString, _: ByteString) => reported ::= blockHash
    val reporting = new ConsensusImpl(blockchainReader, blockchainWriter, blockExecution, Some(reporter), None)

    whenReady(reporting.evaluateBranch(NonEmptyList.fromListUnsafe(branch)).unsafeToFuture()) {
      case ConsensusStateFault(_, imported, toEnqueue) =>
        // nothing of the branch was executed, and all of it is handed back
        imported shouldBe Nil
        toEnqueue shouldBe branch
      case other => fail(s"expected ConsensusStateFault, got $other")
    }
    reported shouldBe Nil
    // the head and the index are as they were
    blockchainReader.getBestBlock shouldBe Some(initialBestBlock)

  // spec 022 T062: the importer tells this node's own state fault from a bad block by the text that reaches it, and
  // blames no peer for the first. These drive that text through ConsensusImpl itself, so a reworded message fails here
  // instead of quietly putting the blame back on peers.
  private val localStateFault = MPTError(new MPTException("Invalid Node"))

  it should "write a trie error that is not a missing node as a local state fault when extending the head" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup with EveryStateReadable:
    val extension: List[Block] = BlockHelpers.generateChain(2, initialBestBlock)
    setFailingBlockWith(extension.head, localStateFault)
    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(extension)).unsafeToFuture()) {
      case BranchExecutionFailure(_, _, error) => Consensus.isLocalStateFault(error) shouldBe true
      case other                               => fail(s"expected BranchExecutionFailure, got $other")
    }

    val partly: List[Block] = BlockHelpers.generateChain(3, initialBestBlock)
    setFailingBlockWith(partly(1), localStateFault)
    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(partly)).unsafeToFuture()) {
      case ExtendedCurrentBestBranchPartially(_, BranchExecutionFailure(_, _, error)) =>
        Consensus.isLocalStateFault(error) shouldBe true
      case other => fail(s"expected ExtendedCurrentBestBranchPartially, got $other")
    }

  // B-336 (forge F1 on B-291): a local fault met after a prefix became the head judged no block. The prefix stays the
  // head, and the failing block and those after it are handed back to wait in the queue; no block is reported
  // invalid. A block's own error after a prefix hands nothing back, as before.
  it should "hand back the blocks a local state fault stopped an extension at, after a prefix became the head" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup with EveryStateReadable:
    var reported: List[ByteString] = Nil
    val reporter: com.chipprbots.ethereum.consensus.engine.InvalidChainReporter =
      (blockHash: ByteString, _: ByteString) => reported ::= blockHash
    val reporting = new ConsensusImpl(blockchainReader, blockchainWriter, blockExecution, Some(reporter), None)

    val partly: List[Block] = BlockHelpers.generateChain(4, initialBestBlock)
    setFailingBlockWith(partly(1), localStateFault)
    whenReady(reporting.evaluateBranch(NonEmptyList.fromListUnsafe(partly)).unsafeToFuture()) {
      case ExtendedCurrentBestBranchPartially(imported, BranchExecutionFailure(toEnqueue, failing, error)) =>
        imported.map(_.block) shouldBe partly.take(1)
        failing shouldBe partly(1).hash.value
        toEnqueue shouldBe partly.drop(1)
        Consensus.isLocalStateFault(error) shouldBe true
      case other => fail(s"expected ExtendedCurrentBestBranchPartially, got $other")
    }
    blockchainReader.getBestBlock shouldBe Some(partly.head)
    reported shouldBe Nil

    withClue("a fault at the first block hands the whole branch back: ") {
      val first: List[Block] = BlockHelpers.generateChain(2, partly.head)
      setFailingBlockWith(first.head, localStateFault)
      whenReady(reporting.evaluateBranch(NonEmptyList.fromListUnsafe(first)).unsafeToFuture()) {
        case BranchExecutionFailure(toEnqueue, _, error) =>
          toEnqueue shouldBe first
          Consensus.isLocalStateFault(error) shouldBe true
        case other => fail(s"expected BranchExecutionFailure, got $other")
      }
    }

    withClue("a block's own error after a prefix hands nothing back: ") {
      val invalid: List[Block] = BlockHelpers.generateChain(3, partly.head)
      setFailingBlockWith(invalid(1), ValidationAfterExecError("Block has invalid state root"))
      whenReady(reporting.evaluateBranch(NonEmptyList.fromListUnsafe(invalid)).unsafeToFuture()) {
        case ExtendedCurrentBestBranchPartially(imported, BranchExecutionFailure(toEnqueue, failing, error)) =>
          imported.map(_.block) shouldBe invalid.take(1)
          failing shouldBe invalid(1).hash.value
          toEnqueue shouldBe Nil
          Consensus.isLocalStateFault(error) shouldBe false
        case other => fail(s"expected ExtendedCurrentBestBranchPartially, got $other")
      }
    }

  // B-450 (forge on B-336): on the unified layout a trie error is this node's own state's, never the block's, as the
  // adoption of a branch (`settleOnLayers`) and the commit in place at the cap read it. An extension of the head that
  // meets one answers it as the fault it is, so that the escalation's feed is told of the blocks not judged at once.
  // What became the head is the same as on the hash layout: the prefix; and no block is reported invalid.
  it should "answer a trie error that is not a missing node as a fault of this node's state when extending the head, on the unified layout" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    var reported: List[ByteString] = Nil
    val reporter: com.chipprbots.ethereum.consensus.engine.InvalidChainReporter =
      (blockHash: ByteString, _: ByteString) => reported ::= blockHash
    val onPositions = new ConsensusImpl(blockchainReader, blockchainWriter, blockExecution, Some(reporter), None)

    val partly: List[Block] = BlockHelpers.generateChain(4, initialBestBlock)
    setFailingBlockWith(partly(1), localStateFault)
    whenReady(onPositions.evaluateBranch(NonEmptyList.fromListUnsafe(partly)).unsafeToFuture()) {
      case ConsensusStateFault(fault, imported, toEnqueue) =>
        fault shouldBe a[com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable]
        fault.getMessage should include("Invalid Node")
        imported.map(_.block) shouldBe partly.take(1)
        toEnqueue shouldBe partly.drop(1)
      case other => fail(s"expected ConsensusStateFault, got $other")
    }
    blockchainReader.getBestBlock shouldBe Some(partly.head)

    withClue("a fault at the first block hands the whole branch back: ") {
      val first: List[Block] = BlockHelpers.generateChain(2, partly.head)
      setFailingBlockWith(first.head, localStateFault)
      whenReady(onPositions.evaluateBranch(NonEmptyList.fromListUnsafe(first)).unsafeToFuture()) {
        case ConsensusStateFault(
              _: com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable,
              imported,
              toEnqueue
            ) =>
          imported shouldBe Nil
          toEnqueue shouldBe first
        case other => fail(s"expected ConsensusStateFault, got $other")
      }
    }

    withClue("a missing node is still fetched or escalated as the adapter decides (C5a part 10, C5b): ") {
      val missing: List[Block] = BlockHelpers.generateChain(2, partly.head)
      setFailingBlockWith(missing.head, MPTError(new MissingNodeException(missing.head.hash.value)))
      whenReady(onPositions.evaluateBranch(NonEmptyList.fromListUnsafe(missing)).unsafeToFuture()) {
        case _: ConsensusErrorDueToMissingNode => ()
        case other                             => fail(s"expected ConsensusErrorDueToMissingNode, got $other")
      }
    }

    withClue("no block of this node's faults is reported invalid: ")(reported shouldBe Nil)

    withClue("a block's own error is still the block's: ") {
      val invalid: List[Block] = BlockHelpers.generateChain(3, partly.head)
      setFailingBlockWith(invalid(1), ValidationAfterExecError("Block has invalid state root"))
      whenReady(onPositions.evaluateBranch(NonEmptyList.fromListUnsafe(invalid)).unsafeToFuture()) {
        case ExtendedCurrentBestBranchPartially(_, BranchExecutionFailure(Nil, failing, error)) =>
          failing shouldBe invalid(1).hash.value
          Consensus.isLocalStateFault(error) shouldBe false
        case other => fail(s"expected ExtendedCurrentBestBranchPartially, got $other")
      }
    }

  it should "write a trie error that is not a missing node as a local state fault when reorganising, and nothing else" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup with EveryStateReadable:
    def heavier(from: Block): List[Block] =
      BlockHelpers.generateChain(3, from, b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000))))

    val reorg: List[Block] = heavier(initialChain(2))
    setFailingBlockWith(reorg(1), localStateFault)
    // this node's own fault keeps the text the importer escalates it by, after a prefix became the head too; the
    // prefix is told as the reorganisation it is, and the blocks that were not judged are handed back (B-337)
    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(reorg)).unsafeToFuture()) {
      case SelectedNewBestBranchPartially(oldBranch, adopted, _, BranchExecutionFailure(toEnqueue, failing, error)) =>
        error should startWith(Consensus.ReorganiseFailurePrefix)
        Consensus.isLocalStateFault(error) shouldBe true
        oldBranch shouldBe List(initialChain(3), initialChain(4))
        adopted shouldBe List(reorg.head)
        failing shouldBe reorg(1).hash.value
        toEnqueue shouldBe reorg.drop(1)
      case other => fail(s"expected a partial reorganisation, got $other")
    }
    blockchainReader.getBestBlock shouldBe Some(reorg.head)

    withClue("a fault at the branch's first block moves nothing, and hands the whole branch back: ") {
      val first = heavier(initialChain(1))
      setFailingBlockWith(first.head, localStateFault)
      whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(first)).unsafeToFuture()) {
        case BranchExecutionFailure(toEnqueue, _, error) =>
          Consensus.isLocalStateFault(error) shouldBe true
          toEnqueue shouldBe first
        case other => fail(s"expected BranchExecutionFailure, got $other")
      }
      blockchainReader.getBestBlock shouldBe Some(reorg.head)
    }

    withClue("a block that fails validation is still the block's fault: ") {
      val invalid = BlockHelpers
        .generateChain(3, initialChain(1), b => b.copy(header = b.header.copy(difficulty = Difficulty(30000000))))
      setFailingBlockWith(invalid(1), ValidationAfterExecError("Block has invalid state root"))
      whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(invalid)).unsafeToFuture()) {
        case SelectedNewBestBranchPartially(_, _, _, BranchExecutionFailure(_, _, error)) =>
          error should startWith(Consensus.ReorganiseFailurePrefix)
          Consensus.isLocalStateFault(error) shouldBe false
        case other => fail(s"expected a partial reorganisation, got $other")
      }
    }

  // B-337 (forge F2 on B-291): a reorganisation's prefix that outweighed the head became it, and then a block met a
  // missing node, or a fault of this node's state. What was adopted is told as imported, the blocks it moved the head
  // off are handed back to be queued again, and the node is still fetched or the fault still escalated.
  private def heavierFrom(from: Block): List[Block] =
    BlockHelpers.generateChain(3, from, b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000))))

  it should "tell the prefix a reorganisation adopted before a missing node as imported, with the old branch to queue" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup with EveryStateReadable:
    val reorg: List[Block] = heavierFrom(initialChain(2))
    setMissingNodeAt(reorg(1))
    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(reorg)).unsafeToFuture()) {
      case ConsensusErrorDueToMissingNode(toEnqueue, _, imported) =>
        imported.map(_.block) shouldBe List(reorg.head)
        // the blocks the head left, queued again as a reorganisation's are; not the prefix, which is the head
        toEnqueue shouldBe List(initialChain(3), initialChain(4))
      case other => fail(s"expected ConsensusErrorDueToMissingNode, got $other")
    }
    blockchainReader.getBestBlock shouldBe Some(reorg.head)

  it should "hand back a prefix that did not outweigh the head before a missing node, and move nothing, as before" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup with EveryStateReadable:
    // two blocks above block 2 at difficulty 1: lighter than the head's two
    val lighter: List[Block] =
      BlockHelpers.generateChain(3, initialChain(2), b => b.copy(header = b.header.copy(difficulty = Difficulty(1))))
    val reorg: List[Block] = lighter.take(2) :+ BlockHelpers
      .generateChain(
        1,
        lighter(1),
        b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000)))
      )
      .head
    setMissingNodeAt(reorg(2))
    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(reorg)).unsafeToFuture()) {
      case ConsensusErrorDueToMissingNode(toEnqueue, _, imported) =>
        imported shouldBe Nil
        toEnqueue shouldBe reorg.take(2)
      case other => fail(s"expected ConsensusErrorDueToMissingNode, got $other")
    }
    blockchainReader.getBestBlock shouldBe Some(initialBestBlock)

  it should "tell the prefix a reorganisation adopted before a fault of this node's state as imported, on the hash layout" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup with EveryStateReadable:
    val reorg: List[Block] = heavierFrom(initialChain(2))
    val fault: BlockExecutionError.StateFaulted = stateFault
    setFailingBlockWith(reorg(1), fault)
    whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(reorg)).unsafeToFuture()) {
      case ConsensusStateFault(met, imported, toEnqueue) =>
        (met should be).theSameInstanceAs(fault.fault)
        imported.map(_.block) shouldBe List(reorg.head)
        // the blocks the head left, and those of the branch that were not judged
        toEnqueue shouldBe List(initialChain(3), initialChain(4)) ++ reorg.drop(1)
      case other => fail(s"expected ConsensusStateFault, got $other")
    }
    blockchainReader.getBestBlock shouldBe Some(reorg.head)

  // The unified layout answers both as this node's fault and moves nothing, whatever of the branch was executed before
  // it: the prefix is not told as imported, no block is named as left, and the whole branch is handed back.
  for (what, errorOf) <- Seq[(String, Block => BlockExecutionError)](
      "a missing node" -> (block => MPTError(new MissingNodeException(block.hash.value))),
      "a fault of this node's state" -> (_ => stateFault),
      "a trie error that is not a missing node" -> (_ => localStateFault)
    )
  do
    it should s"adopt nothing of a reorganisation whose heavier prefix is followed by $what, on the unified layout" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new ConsensusSetup:
      private val state = storagesInstance.storages.pathStateStorage.get
      private def refOf(block: Block) =
        BlockRef(block.hash.value, block.header.number.value, block.header.stateRoot.value)
      // an executed payload on the head: a forward layer that is not the branch's
      private val onTheHead: Block = BlockHelpers.generateChain(1, initialBestBlock).head
      commitExecuted(onTheHead, ChainWeight.zero, apart = true)

      val reorg: List[Block] = heavierFrom(initialChain(2))
      setFailingBlockWith(reorg(1), errorOf(reorg(1)))
      whenReady(consensus.evaluateBranch(NonEmptyList.fromListUnsafe(reorg)).unsafeToFuture()) {
        case ConsensusStateFault(_, imported, toEnqueue) =>
          imported shouldBe Nil
          toEnqueue shouldBe reorg
        case other => fail(s"expected ConsensusStateFault, got $other")
      }
      blockchainReader.getBestBlock shouldBe Some(initialBestBlock)
      initialChain.foreach { block =>
        blockchainReader.getCanonicalHashByNumber(block.header.number.value) shouldBe Some(block.hash)
      }
      withClue("the state the disk holds, and the layers over it, are as they were, and the branch's pin is gone: ") {
        state.anchor shouldBe Some(refOf(initialBestBlock))
        state.holdsLayer(refOf(onTheHead)) shouldBe true
        state.overlayUsage.pinnedLayers shouldBe 0
      }
      val answer: BlockImportResult = answered(reorg)
      answer shouldBe a[BlockImportStateFault]
      MovedOff.by(answer) shouldBe Nil
      MovedOff.onto(answer) shouldBe Nil

  // B-460 N3 (beacon): the adapter names the blocks the head left (`leftBy`) as the blocks a fault's result queues
  // again that are not of the branch. That holds only while ConsensusImpl queues the old chain's blocks there once the
  // head has left them, and no other block not of the branch: pinned here against the real producers, through the
  // adapter, as the importer reads the answer (MovedOff).
  "The blocks a fault after a reorganisation's prefix names as left" should "be the old chain the head left, after a missing node" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup with EveryStateReadable:
    val reorg: List[Block] = heavierFrom(initialChain(2))
    setMissingNodeAt(reorg(1))
    val answer: BlockImportResult = answered(reorg)
    answer shouldBe a[BlockImportFailedDueToMissingNode]
    MovedOff.by(answer) shouldBe List(initialChain(3), initialChain(4))
    MovedOff.onto(answer) shouldBe Nil

  it should "be the old chain the head left, after a fault of this node's state" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup with EveryStateReadable:
    val reorg: List[Block] = heavierFrom(initialChain(2))
    setFailingBlockWith(reorg(1), stateFault)
    val answer: BlockImportResult = answered(reorg)
    answer shouldBe a[BlockImportStateFault]
    MovedOff.by(answer) shouldBe List(initialChain(3), initialChain(4))
    MovedOff.onto(answer) shouldBe Nil

  it should "be none when the prefix did not outweigh the head and the head did not move" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup with EveryStateReadable:
    val lighter: List[Block] =
      BlockHelpers.generateChain(3, initialChain(2), b => b.copy(header = b.header.copy(difficulty = Difficulty(1))))
    val reorg: List[Block] = lighter.take(2) :+ BlockHelpers
      .generateChain(1, lighter(1), b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000))))
      .head
    setMissingNodeAt(reorg(2))
    val answer: BlockImportResult = answered(reorg)
    answer shouldBe a[BlockImportFailedDueToMissingNode]
    MovedOff.by(answer) shouldBe Nil
    blockchainReader.getBestBlock shouldBe Some(initialBestBlock)

  // The same prefix on the unified layout: nothing is adopted before the whole branch is, so none is left there either.
  it should "be none when the prefix did not outweigh the head, on the unified layout" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new ConsensusSetup:
    val lighter: List[Block] =
      BlockHelpers.generateChain(3, initialChain(2), b => b.copy(header = b.header.copy(difficulty = Difficulty(1))))
    val reorg: List[Block] = lighter.take(2) :+ BlockHelpers
      .generateChain(1, lighter(1), b => b.copy(header = b.header.copy(difficulty = Difficulty(10000000))))
      .head
    setMissingNodeAt(reorg(2))
    val answer: BlockImportResult = answered(reorg)
    answer shouldBe a[BlockImportStateFault]
    MovedOff.by(answer) shouldBe Nil
    MovedOff.onto(answer) shouldBe Nil
    blockchainReader.getBestBlock shouldBe Some(initialBestBlock)

  // SCALA 3 MIGRATION: Moved ConsensusSetup inside class to access MockFactory context
  /** @param coin
    *   the coin of the proof-of-work fork choice's tie rule (B-284), for the cake's consensus and [[consensusWith]]: by
    *   default one that fails the case if a tie is ever left to it
    */
  class ConsensusSetup(coin: () => Double = PowForkChoiceSpec.NoCoin) extends EphemBlockchainTestSetup:
    override lazy val blockExecution: BlockExecution = stub[BlockExecution]
    override lazy val powForkChoice: PowForkChoice = new PowForkChoice(_ => false, coin)

    // Set up stub behavior: what execution leaves of the blocks before the failing one
    private def executed(
        blocks: List[Block],
        weight: ChainWeight,
        apart: Boolean,
        pin: Option[BranchPin] = None
    ): (List[BlockData], Option[BlockExecutionError]) =
      val done = commitAllExecuted(blocks.takeWhile(b => !failingBlockHash.contains(b.hash)), weight, apart, pin)
      val failure = blocks
        .find(b => failingBlockHash.contains(b.hash))
        .map(b =>
          failureOverride.getOrElse(
            if missingNodeFailure then MPTError(new MissingNodeException(b.hash.value))
            else ValidationAfterExecError("test error")
          )
        )
      (done, failure)

    (blockExecution
      .executeAndValidateBlocks(_: List[Block], _: ChainWeight, _: Boolean)(using _: BlockchainConfig))
      .when(*, *, *, *)
      .anyNumberOfTimes()
      .onCall((blocks, weight, adoptEachBlock, _) => executed(blocks, weight, apart = !adoptEachBlock))

    (blockExecution
      .executeAndValidateBranch(
        _: List[Block],
        _: ChainWeight,
        _: Map[ByteString, BlockAccessList],
        _: Option[BranchPin]
      )(using _: BlockchainConfig))
      .when(*, *, *, *, *)
      .anyNumberOfTimes()
      .onCall((blocks, weight, _, pin, _) => executed(blocks, weight, apart = true, pin))

    // The same behaviour for a branch that arrives with peer-supplied EIP-7928 lists; records what it was handed.
    var suppliedLists: Option[Map[ByteString, BlockAccessList]] = None
    (blockExecution
      .executeAndValidateBlocksWithAccessLists(
        _: List[Block],
        _: ChainWeight,
        _: Boolean,
        _: Map[ByteString, BlockAccessList]
      )(using
        _: BlockchainConfig
      ))
      .when(*, *, *, *, *)
      .anyNumberOfTimes()
      .onCall { (blocks, weight, adoptEachBlock, lists, _) =>
        suppliedLists = Some(lists)
        executed(blocks, weight, apart = !adoptEachBlock)
      }

    // Initialize chain
    private val genesisWeight: ChainWeight = ChainWeight.zero.increase(initialChain.head.header)
    holdState(initialChain.head, genesisWeight)
    commitAllExecuted(initialChain.tail, genesisWeight, apart = false)

    private var failingBlockHash: Option[ByteString] = None
    private var missingNodeFailure: Boolean = false
    private var failureOverride: Option[BlockExecutionError] = None

    implicit val runtime: IORuntime = IORuntime.global

    def setFailingBlock(block: Block): Unit = failingBlockHash = Some(block.hash.value)
    def setMissingNodeAt(block: Block): Unit =
      failingBlockHash = Some(block.hash.value)
      missingNodeFailure = true
    def setFailingBlockWith(block: Block, error: BlockExecutionError): Unit =
      failingBlockHash = Some(block.hash.value)
      failureOverride = Some(error)

    def consensusWith(designatedHead: Option[DesignatedHead]): ConsensusImpl =
      new ConsensusImpl(
        blockchainReader,
        blockchainWriter,
        blockExecution,
        None,
        designatedHead,
        powForkChoice = powForkChoice
      )

    /** `branch` evaluated through an adapter over this setup's consensus, as the importer is answered. */
    def answered(branch: List[Block]): BlockImportResult =
      new ConsensusAdapter(consensus, blockchainReader, new BlockQueue(blockchainReader, 100, 100), null, runtime)
        .evaluateBranch(NonEmptyList.fromListUnsafe(branch))
        .unsafeRunSync()

object ConsensusImplSpec:
  val initialChain: List[Block] = BlockHelpers.genesis +: BlockHelpers.generateChain(4, BlockHelpers.genesis)
  val initialBestBlock = initialChain.last
