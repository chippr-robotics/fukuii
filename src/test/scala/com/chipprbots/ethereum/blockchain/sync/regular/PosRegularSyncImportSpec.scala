package com.chipprbots.ethereum.blockchain.sync.regular

import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList
import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.TestSyncConfig
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor
import com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcher.PickBlocks
import com.chipprbots.ethereum.consensus.ConsensusAdapter
import com.chipprbots.ethereum.consensus.ConsensusImpl
import com.chipprbots.ethereum.consensus.engine.DesignatedHead
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.pathstate.BranchPin
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostAmsterdam
import com.chipprbots.ethereum.domain.BlockHeaderImplicits.*
import com.chipprbots.ethereum.jsonrpc.NewBlockImported
import com.chipprbots.ethereum.ledger.BlockData
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockExecutionError
import com.chipprbots.ethereum.ledger.BlockExecutionError.ValidationAfterExecError
import com.chipprbots.ethereum.ledger.BlockExecutionError.ValidationBeforeExecError
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.ledger.BranchResolution
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config.SyncConfig

/** Regular sync on a post-merge chain whose consensus layer is far ahead — the Platåberget soak failure (#1432).
  *
  * WHAT BROKE. A fresh post-merge node with `do-snap-sync = false` must fetch the execution chain over devp2p toward a
  * head the CL has designated but the node cannot reach (Lighthouse sends only forkchoiceUpdated during finalized
  * sync). Live, fukuii imported 0 → 200 and then looped forever:
  *
  * {{{
  *   Attempting to import blocks starting from 201 and ending with 250       (8 min of execution follows)
  *   Attempting to import blocks starting from 251 and ending with 252       (95 ms later, same importer)
  *   Unknown branch, going back to block nr 136 in order to resolve branches
  *   Attempting to import blocks starting from 135 and ending with 210 → Imported no blocks
  *   Attempting to import blocks starting from 211 and ending with 260 → Unknown branch …   (forever)
  * }}}
  *
  * Two defects, both driven here through the REAL BlockImporter, BranchResolution, ConsensusAdapter and ConsensusImpl
  * over real (ephemeral) storage; only block execution is stubbed and the fetcher is a probe that hands out batches:
  *
  *   1. The livelock. After ANY rewind the fetcher re-serves from below the head, so a batch re-presents canonical
  *      N-65..N before extending the head. The whole batch reached ConsensusImpl with a parent that is not the head,
  *      i.e. down the side-branch path, where equal post-merge weight and an unreachable CL head answer
  *      KeptCurrentBestBranch: nothing imported, the next batch is UnknownBranch, rewind, repeat. 2. The trigger. Two
  *      PickBlocks can be in flight when an import starts, and a picked batch was resolved on arrival even mid-import —
  *      against the head as it was before that import commits — so it read as UnknownBranch.
  *
  * The tests marked "#1432" fail on the unfixed importer: the first leaves the head at N, the second sees the rewind.
  * The rest are guards that pass either way: the head+1 shape that always worked, the side-branch refusal, the hive
  * CanonicalReOrg acceptance, and the ETC/Mordor/Gorgoroth wiring, which must not move at all.
  */
// scalastyle:off magic.number
class PosRegularSyncImportSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers with MockFactory:

  "BlockImporter on a post-merge chain far behind the CL head" should
    "import a batch that starts at the head's child — the control, this shape always worked" taggedAs (
      UnitTest,
      SyncTest,
      ConsensusTest
    ) in (new ImporterFixture():
      start()
      requestPick()
      servePick(ahead.take(50))

      fetcher.expectMessageType[BlockFetcher.PickBlocks](importTimeout) // sent once the import is done
      blockchainReader.getBestBlockNumber shouldBe head.number.value + 50
      stop()
    )

  it should "import the head's extension out of a post-rewind batch instead of looping forever (#1432)" taggedAs (
    UnitTest,
    SyncTest,
    ConsensusTest
  ) in new ImporterFixture():
    start()
    // Any rewind (branch resolution, header rejection, an import error) leaves the fetcher re-serving from below the
    // head: canonical N-65..N, then the head's extension N+1..N+10. Live: `135..210` with the head at 200.
    requestPick()
    servePick(canonical.takeRight(66) ++ ahead.take(10))

    val next: PickBlocks = fetcher.expectMessageType[BlockFetcher.PickBlocks](importTimeout)
    // Unfixed: "Imported no blocks" and the head stays at N.
    blockchainReader.getBestBlockNumber shouldBe head.number.value + 10

    next.replyTo ! BlockFetcher.PickedBlocks(fromWire(ahead.slice(10, 60)))
    // Unfixed: InvalidateBlocksFrom(N - 64) — the UnknownBranch rewind that re-serves the batch above, forever.
    fetcher.expectMessageType[BlockFetcher.PickBlocks](importTimeout)
    blockchainReader.getBestBlockNumber shouldBe head.number.value + 60
    // The canonical prefix was never re-executed; each block of the extension ran exactly once.
    executedNumbers shouldBe ahead.map(_.number.value)
    stop()

  // B-1243: a payload's block is left for the fork choice when a peer sends it too
  it should "leave a held block to the fork choice, and import the next batch once the fork choice made it the head" taggedAs (
    UnitTest,
    SyncTest,
    ConsensusTest
  ) in new ImporterFixture():
    clHead = Some(head.hash.value)
    holdPayload(ahead.head)
    start()
    requestPick()
    servePick(ahead.take(1))
    val next: PickBlocks = fetcher.expectMessageType[BlockFetcher.PickBlocks](importTimeout)
    executedNumbers shouldBe empty
    blockchainReader.getBestBlockNumber shouldBe head.number.value

    commitExecuted(ahead.head, blockchainReader.getChainWeightByHash(head.hash).get.increase(ahead.head.header))
    clHead = Some(ahead.head.hash.value)
    next.replyTo ! BlockFetcher.PickedBlocks(fromWire(ahead.slice(1, 3)))
    fetcher.expectMessageType[BlockFetcher.PickBlocks](importTimeout)
    blockchainReader.getBestBlockNumber shouldBe head.number.value + 3
    stop()

  it should "fetch a held block again with the batch on it, not 64 blocks back, when the fork choice does not come" taggedAs (
    UnitTest,
    SyncTest,
    ConsensusTest
  ) in new ImporterFixture():
    clHead = Some(head.hash.value)
    holdPayload(ahead.head)
    start()
    requestPick()
    servePick(ahead.take(1))
    servePick(ahead.slice(1, 3))

    val rewind: BlockFetcher.InvalidateBlocksFrom =
      fetcher.expectMessageType[BlockFetcher.InvalidateBlocksFrom](importTimeout)
    rewind.fromBlock shouldBe head.number.value + 1
    rewind.toBlacklist shouldBe None
    val both: BlockFetcher.StrictPickBlocks = fetcher.expectMessageType[BlockFetcher.StrictPickBlocks](importTimeout)
    both.from shouldBe head.number.value + 1
    both.atLEastWith shouldBe head.number.value + 2 // never the held block alone: it would be left again
    both.replyTo ! BlockFetcher.PickedBlocks(fromWire(ahead.take(3)))
    fetcher.expectMessageType[BlockFetcher.PickBlocks](importTimeout)
    blockchainReader.getBestBlockNumber shouldBe head.number.value + 3
    stop()

  it should "not resolve a batch that arrives while the previous import is still executing (#1432)" taggedAs (
    UnitTest,
    SyncTest,
    ConsensusTest
  ) in new ImporterFixture():
    start()
    // Two idle SyncRetryTicks put two PickBlocks in flight; the fetcher answers both.
    requestPick()
    requestPick()
    val first: PickBlocks = fetcher.expectMessageType[BlockFetcher.PickBlocks]
    val second: PickBlocks = fetcher.expectMessageType[BlockFetcher.PickBlocks]

    val (started, release) = holdBatchStartingAt(head.number.value + 1)
    try
      first.replyTo ! BlockFetcher.PickedBlocks(fromWire(ahead.take(50)))
      started.await(10, TimeUnit.SECONDS) shouldBe true
      second.replyTo ! BlockFetcher.PickedBlocks(fromWire(ahead.slice(50, 52)))
      // Unfixed: resolved at once against head N, whose child N+51's parent is not yet stored → UnknownBranch →
      // InvalidateBlocksFrom(N - 64) arrives right here. Live: `201..250` executing, `251..252` → "going back to 136".
      fetcher.expectNoMessage(2.seconds)
    finally release.countDown()

    fetcher.expectMessageType[BlockFetcher.PickBlocks](importTimeout) // only after BOTH imports
    blockchainReader.getBestBlockNumber shouldBe head.number.value + 52
    executedNumbers shouldBe ahead.take(52).map(_.number.value)
    stop()

  it should "still REFUSE a side branch the CL did not designate, even behind a canonical prefix" taggedAs (
    UnitTest,
    SyncTest,
    ConsensusTest
  ) in new ImporterFixture():
    start()
    // The batch shape the fix targets — it starts 65 below the head — but it leaves the canonical chain at N-2 and so
    // displaces N-2..N: a side branch, and not one the CL head descends from.
    val keep: List[Block] = canonical.takeRight(66).takeWhile(_.number.value <= head.number.value - 3)
    val side: List[Block] = keep ++ BlockHelpers.generateChain(5, keep.last, amsterdamBlock)
    requestPick()
    servePick(side)

    fetcher.expectMessageType[BlockFetcher.PickBlocks](importTimeout)
    executedNumbers shouldBe empty
    blockchainReader.getBestBlockNumber shouldBe head.number.value
    blockchainReader.getBestBlock.map(_.hash) shouldBe Some(head.hash)
    stop()

  it should "still follow a side branch the CL DID designate — the hive CanonicalReOrg shape" taggedAs (
    UnitTest,
    SyncTest,
    ConsensusTest
  ) in new ImporterFixture():
    start()
    val side: List[Block] = BlockHelpers.generateChain(5, canonical(canonical.size - 4), amsterdamBlock) // N-2'..N+2'
    // The CL's tip arrives through engine_newPayload, which stores it by hash only, one hop above the side branch.
    val clTip: Block = BlockHelpers.generateChain(1, side.last, amsterdamBlock).head
    blockchainWriter.storeBlockByHashOnly(clTip).commit()
    clHead = Some(clTip.hash.value)
    requestPick()
    servePick(side)

    fetcher.expectMessageType[BlockFetcher.PickBlocks](importTimeout)
    executedNumbers shouldBe side.map(_.number.value)
    blockchainReader.getBestBlock.map(_.hash) shouldBe Some(side.last.hash)
    stop()

  // The importer answers the resolver by resolving the branch from lca + 1 (B-300), so the pick is of that branch.
  it should "pick again after a fork recovery raised mid-import while a batch was deferred" taggedAs (
    UnitTest,
    SyncTest,
    ConsensusTest
  ) in new ImporterFixture():
    start()
    requestPick()
    requestPick()
    val first: PickBlocks = fetcher.expectMessageType[BlockFetcher.PickBlocks]
    val second: PickBlocks = fetcher.expectMessageType[BlockFetcher.PickBlocks]

    val (started, release) = holdBatchStartingAt(head.number.value + 1)
    raiseForkRecoveryFromImport(head.number.value + 1)
    val finished: Long = importsDone()
    try
      first.replyTo ! BlockFetcher.PickedBlocks(fromWire(ahead.take(50)))
      started.await(10, TimeUnit.SECONDS) shouldBe true
      second.replyTo ! BlockFetcher.PickedBlocks(fromWire(ahead.slice(50, 52))) // deferred: the import is running
    finally release.countDown()
    // The held import now raises StartForkRecovery from inside itself and then finishes, so its ImportDone reaches
    // resolvingFork. Only once that ImportDone has been sent does the resolver answer.
    awaitImportDoneSent(finished)
    importer ! BlockImporter.BranchResolverMsg(
      FastSyncBranchResolverActor.BranchResolvedSuccessful(lca, resolverPeer)
    )
    fetcher.expectMessageType[BlockFetcher.InvalidateBlocksFrom](importTimeout).fromBlock shouldBe lca + 1

    requestPick()
    // Unfixed: resolvingFork dropped that ImportDone, `importing` stayed true, and this pick — like every later one —
    // was ignored: regular sync wedged for good, with the deferred batch pinned.
    fetcher.expectMessageType[BlockFetcher.StrictPickBlocks](importTimeout).from shouldBe lca + 1
    stop()

  it should "drop, not replay, batches deferred behind an import that failed and already rewound the fetcher" taggedAs (
    UnitTest,
    SyncTest,
    ConsensusTest
  ) in new ImporterFixture():
    start()
    requestPick()
    requestPick()
    val first: PickBlocks = fetcher.expectMessageType[BlockFetcher.PickBlocks]
    val second: PickBlocks = fetcher.expectMessageType[BlockFetcher.PickBlocks]

    failAt(ahead.head)
    val (started, release) = holdBatchStartingAt(head.number.value + 1)
    try
      first.replyTo ! BlockFetcher.PickedBlocks(fromWire(ahead.take(50)))
      started.await(10, TimeUnit.SECONDS) shouldBe true
      second.replyTo ! BlockFetcher.PickedBlocks(fromWire(ahead.slice(50, 52))) // deferred: the import is running
    finally release.countDown()

    // The failed import rewinds the fetcher to its own first block: exactly one InvalidateBlocksFrom …
    fetcher.expectMessageType[BlockFetcher.InvalidateBlocksFrom](importTimeout).fromBlock shouldBe head.number.value + 1
    // … and the next thing the fetcher hears is a fresh pick. Unfixed: the deferred batch was handed back, resolved as
    // UnknownBranch and rewound the fetcher a second, deeper time — InvalidateBlocksFrom(N - 64) arrived here.
    fetcher.expectMessageType[BlockFetcher.PickBlocks](importTimeout)
    executedNumbers shouldBe empty
    blockchainReader.getBestBlockNumber shouldBe head.number.value
    stop()

  "BlockImporter on a PoW chain (the ETC/Mordor/Gorgoroth wiring)" should
    "drop the canonical prefix of a post-rewind batch and execute only the head's extension (#1592)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in (new ImporterFixture(postMerge = false):
      start()
      val batch: List[Block] = canonical.takeRight(66) ++ ahead.take(10)
      requestPick()
      servePick(batch)

      fetcher.expectMessageType[BlockFetcher.PickBlocks](importTimeout)
      // Until #1592 this pinned the whole batch, prefix included, as re-executed: weight selected it and
      // ConsensusImpl.reorganise re-ran N-65..N against N-66's state (pruned under basic pruning at history 64), and
      // settleHead then abandoned those same canonical blocks. core-geth's insertChain skips known canonical blocks
      // below the head; so does the importer now, and only N+1..N+10 reach consensus, through importToTop. Not tagged
      // SyncTest, so it runs in testEssential.
      executedNumbers shouldBe ahead.take(10).map(_.number.value)
      blockchainReader.getBestBlockNumber shouldBe head.number.value + 10
      stop()
    )

  it should "resolve a batch that arrives mid-import only once that import has ended: the import lock (#1705)" taggedAs (
    UnitTest,
    SyncTest,
    ConsensusTest
  ) in new ImporterFixture(postMerge = false):
    // Until #1705 this pinned, without endorsing it, the second batch resolved on arrival against head N, whose child
    // N+51's parent was not stored yet: UnknownBranch, and the fetcher rewound to N - 64. The deferral gate is still off
    // on PoW, but every import now holds the node's import lock, branch resolution included (forge, beacon), so the
    // second waits for the first to commit and then extends it, as core-geth's insertChain does under its chain mutex.
    // The same blocks are imported on the same weights: fork choice does not move.
    start()
    requestPick()
    requestPick()
    val first: PickBlocks = fetcher.expectMessageType[BlockFetcher.PickBlocks]
    val second: PickBlocks = fetcher.expectMessageType[BlockFetcher.PickBlocks]

    val (started, release) = holdBatchStartingAt(head.number.value + 1)
    try
      first.replyTo ! BlockFetcher.PickedBlocks(fromWire(ahead.take(50)))
      started.await(10, TimeUnit.SECONDS) shouldBe true
      second.replyTo ! BlockFetcher.PickedBlocks(fromWire(ahead.slice(50, 52)))
      // Before: InvalidateBlocksFrom(N - 64) arrived right here.
      fetcher.expectNoMessage(2.seconds)
    finally release.countDown()

    fetcher.awaitAssert(blockchainReader.getBestBlockNumber shouldBe head.number.value + 52, importTimeout, 10.millis)
    executedNumbers shouldBe ahead.take(52).map(_.number.value)
    stop()

  // The importer answers the resolver by resolving the branch from lca + 1 (B-300), so the pick is of that branch.
  it should "pick again after a fork recovery raised mid-import — the stale importing flag is cleared here too" taggedAs (
    UnitTest,
    SyncTest,
    ConsensusTest
  ) in new ImporterFixture(postMerge = false):
    // A liveness fix on ETC as well (forge review): resolvingFork used to drop the ImportDone of the import that
    // raised StartForkRecovery, on every chain. The only ETC change is that flag — no consensus rule moves.
    start()
    requestPick()
    val first: PickBlocks = fetcher.expectMessageType[BlockFetcher.PickBlocks]

    raiseForkRecoveryFromImport(head.number.value + 1)
    val finished: Long = importsDone()
    first.replyTo ! BlockFetcher.PickedBlocks(fromWire(ahead.take(50)))
    awaitImportDoneSent(finished)
    importer ! BlockImporter.BranchResolverMsg(
      FastSyncBranchResolverActor.BranchResolvedSuccessful(lca, resolverPeer)
    )
    fetcher.expectMessageType[BlockFetcher.InvalidateBlocksFrom](importTimeout).fromBlock shouldBe lca + 1

    requestPick()
    // Unfixed: ignored, `importing` still true — wedged.
    fetcher.expectMessageType[BlockFetcher.StrictPickBlocks](importTimeout).from shouldBe lca + 1
    stop()

  // ---------------------------------------------------------------------------------------------------------------
  // Fixture
  // ---------------------------------------------------------------------------------------------------------------

  // The code of a contract the failing block calls is looked for in the state the block was executed on, its parent's
  // (B-070): read from the hash store, which holds nothing of the chain's state, no code was ever found missing.
  it should "fetch the code its parent's state names and this node does not hold, for a block that fails on its gas" taggedAs (
    UnitTest,
    SyncTest,
    ConsensusTest
  ) in new CalledContractFixture():
    start()
    failAt(calling)
    requestPick()
    servePick(List(calling))

    val asked: BlockFetcher.FetchStateNode = fetcher.expectMessageType[BlockFetcher.FetchStateNode](importTimeout)
    asked.hash shouldBe kec256(code)
    asked.isByteCode shouldBe true
    asked.stateRoot shouldBe Some(head.header.stateRoot.value)
    blockchainReader.getBestBlockNumber shouldBe head.number.value
    stop()

  it should "take a block that fails on its gas for invalid when the code it calls is held" taggedAs (
    UnitTest,
    SyncTest,
    ConsensusTest
  ) in new CalledContractFixture():
    storagesInstance.storages.evmCodeStorage.put(kec256(code), code).commit()
    start()
    failAt(calling)
    requestPick()
    servePick(List(calling))

    val refused: BlockFetcher.InvalidateBlocksFrom =
      fetcher.expectMessageType[BlockFetcher.InvalidateBlocksFrom](importTimeout)
    refused.fromBlock shouldBe calling.number.value
    refused.reason should include("Block has invalid gas used")
    stop()

  /** A chain whose state has one contract, of which the node holds no code, and the next block, which calls it and
    * fails on its gas.
    */
  class CalledContractFixture extends ImporterFixture(postMerge = false):
    lazy val code: ByteString = ByteString(0x60, 0x01, 0x60, 0x00, 0x55)
    lazy val contract: Address = Address(0xc0de)
    private lazy val stateRoot: TrieRoot = TrieRoot(
      ByteString(
        MerklePatriciaTrie[Address, Account](scratchState)(using
          Address.hashedAddressEncoder,
          Account.accountSerializer
        ).put(contract, Account.empty().copy(codeHash = CodeHash(kec256(code)))).getRootHash
      )
    )
    override protected def genesisBlock: Block =
      BlockHelpers.genesis.copy(header = BlockHelpers.genesis.header.copy(stateRoot = stateRoot))
    override protected def importerCodes: EvmCodeStorage = storagesInstance.storages.evmCodeStorage
    override protected def failure: BlockExecutionError =
      ValidationAfterExecError("Block has invalid gas used, expected 50000 but got 21000")

    val calling: Block =
      val call = Fixtures.Blocks.Block3125369.body.transactionList.head
      val toTheContract = call.tx match
        case legacy: LegacyTransaction => call.copy(tx = legacy.copy(receivingAddress = Some(contract)))
        case other                     => fail(s"not a legacy transaction: $other")
      ahead.head.copy(body = ahead.head.body.copy(transactionList = List(toTheContract)))

  /** Canonical 1..100 executed with weights, head N = 100, and the next 60 blocks ready to be served.
    *
    * @param postMerge
    *   `true`: the production wiring on a terminal-total-difficulty chain with the Engine API on — difficulty-0 blocks,
    *   and BranchResolution and ConsensusImpl both reading the CL's designated head. That head starts where the live
    *   node's was: far above N, three headers stored by hash only (as engine_newPayload stores them) over a parent the
    *   node does not hold, so no ancestry walk can reach N. `false`: the ETC/Mordor/Gorgoroth wiring — PoW difficulty,
    *   no designated head for BranchResolution (SyncController builds none without TTD) and an UNBOUND LateBound for
    *   ConsensusImpl (NodeBuilder always passes one; only the Engine API on a TTD chain binds it).
    */
  class ImporterFixture(postMerge: Boolean = true) extends EphemBlockchainTestSetup with TestSyncConfig:
    // The cake's own classic system, should anything in it ask: the test kit's, so no stray ActorSystem is started.
    override lazy val classicSystem: org.apache.pekko.actor.ActorSystem = testKit.system.classicSystem

    override lazy val syncConfig: SyncConfig = defaultSyncConfig.copy(
      syncRetryInterval = 1.hour, // no timer-driven picks: every batch is handed out by the test
      blocksBatchSize = 50,
      branchResolutionRequestSize = 64 // the production value: a rewind lands 64 below the head
    )

    /** Upper bound for anything that waits on an import: generous, because the stubbed execution still writes every
      * block to storage and a loaded CI box can take seconds over 76 of them.
      */
    val importTimeout: FiniteDuration = 30.seconds

    private val adjust: Block => Block = if postMerge then amsterdamBlock else powBlock

    /** The block the chain starts at, with its state in [[scratchState]]; every block of the chain leaves it as it is.
      */
    protected def genesisBlock: Block = BlockHelpers.genesis

    /** Where the importer looks for the code of a contract. */
    protected def importerCodes: EvmCodeStorage = stub[EvmCodeStorage]

    /** What [[failAt]]'s block fails with. */
    protected def failure: BlockExecutionError = ValidationBeforeExecError(BlockHeaderError.HeaderGasLimitError)

    private val genesisWeight = ChainWeight.totalDifficultyOnly(genesisBlock.header.difficulty.value)
    holdState(genesisBlock, genesisWeight)

    val canonical: List[Block] = BlockHelpers.generateChain(100, genesisBlock, adjust)
    canonical.foldLeft(genesisWeight) { (w, b) =>
      val next = w.increase(b.header)
      commitExecuted(b, next)
      next
    }
    val head: Block = canonical.last
    val ahead: List[Block] = BlockHelpers.generateChain(60, head, adjust)

    private val clParent: Block = BlockHelpers.genesis.copy(
      header = BlockHelpers.genesis.header.copy(number = BlockNumber(head.number.value + 278600))
    )
    private val clHeaders: List[Block] = BlockHelpers.generateChain(3, clParent, posBlock)
    clHeaders.foreach(b => blockchainWriter.storeBlockByHashOnly(b).commit())

    /** What `ForkChoiceManager.getRequestedHeadBlockHash` would return: the head of the latest forkchoiceUpdated. */
    @volatile var clHead: Option[ByteString] = Some(clHeaders.last.hash.value)
    private val designatedHead: DesignatedHead = DesignatedHead(() => clHead)

    // --- block execution: stubbed, but it writes exactly what BlockExecution writes for an executed block ---------
    private val executed = new ConcurrentLinkedQueue[Block]()
    def executedNumbers: List[BigInt] = executed.asScala.toList.map(_.number.value)

    @volatile private var hold: Option[(BigInt, CountDownLatch, CountDownLatch)] = None
    @volatile private var failing: Option[ByteString] = None
    @volatile private var forkRecoveryFrom: Option[BigInt] = None

    /** Make `block` fail validation: the blocks before it in its batch execute, it and the rest do not. */
    def failAt(block: Block): Unit = failing = Some(block.hash.value)

    /** Have the import of the batch that starts at `firstBlock` raise StartForkRecovery from INSIDE itself, the way
      * FORK-DETECT does (tryImportBlocks, on the import's own IO) — so that import's ImportDone is sent after it.
      */
    def raiseForkRecoveryFromImport(firstBlock: BigInt): Unit = forkRecoveryFrom = Some(firstBlock)

    /** Make the execution of the batch that starts at `firstBlock` block until released: an import still running. */
    def holdBatchStartingAt(firstBlock: BigInt): (CountDownLatch, CountDownLatch) =
      val started = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      hold = Some((firstBlock, started, release))
      (started, release)

    @volatile private var held: Set[ByteString] = Set.empty

    /** `block` came as a payload: it is stored by its hash, and its state is held beside the head's. */
    def holdPayload(block: Block): Unit =
      blockchainWriter.storeBlockByHashOnly(block).commit()
      held = held + block.hash.value

    private val execution: BlockExecution = stub[BlockExecution]
    (execution
      .isHeldApart(_: Block))
      .when(*)
      .anyNumberOfTimes()
      .onCall((block: Block) => held.contains(block.hash.value))
    private def execute(
        blocks: List[Block],
        weight: ChainWeight,
        apart: Boolean,
        pin: Option[BranchPin] = None
    ): (List[BlockData], Option[BlockExecutionError]) =
      hold.filter { case (first, _, _) => blocks.headOption.exists(_.number.value == first) }.foreach {
        case (_, started, release) =>
          started.countDown()
          release.await(30, TimeUnit.SECONDS)
      }
      val valid = blocks.takeWhile(b => !failing.contains(b.hash.value))
      val data = commitAllExecuted(valid, weight, apart, pin)
      valid.foreach(executed.add)
      val failed: Option[BlockExecutionError] = blocks.find(b => failing.contains(b.hash.value)).map(_ => failure)
      forkRecoveryFrom.filter(first => blocks.headOption.exists(_.number.value == first)).foreach { first =>
        importer ! BlockImporter.StartForkRecovery(first)
      }
      (data, failed)

    (execution
      .executeAndValidateBlocks(_: List[Block], _: ChainWeight, _: Boolean)(using _: BlockchainConfig))
      .when(*, *, *, *)
      .anyNumberOfTimes()
      .onCall((blocks, weight, adoptEachBlock, _) => execute(blocks, weight, apart = !adoptEachBlock))
    (execution
      .executeAndValidateBranch(
        _: List[Block],
        _: ChainWeight,
        _: Map[ByteString, BlockAccessList],
        _: Option[BranchPin]
      )(using _: BlockchainConfig))
      .when(*, *, *, *, *)
      .anyNumberOfTimes()
      .onCall((blocks, weight, _, pin, _) => execute(blocks, weight, apart = true, pin))

    // --- the production objects under test ----------------------------------------------------------------------
    private val branchResolution =
      new BranchResolution(blockchainReader, if postMerge then Some(designatedHead) else None)

    private val consensusAdapter = new ConsensusAdapter(
      new ConsensusImpl(
        blockchainReader,
        blockchainWriter,
        execution,
        invalidChainReporter = None,
        designatedHead = if postMerge then Some(designatedHead) else Some(new DesignatedHead.LateBound)
      ),
      blockchainReader,
      blockQueue,
      stub[BlockValidation],
      IORuntime.global
    )

    val fetcher: TestProbe[BlockFetcher.FetchCommand] = createTestProbe[BlockFetcher.FetchCommand]()
    private val supervisor = createTestProbe[RegularSync.Command]()

    val importer: ActorRef[BlockImporter.Command] = spawn(
      BlockImporter(
        fetcher.ref,
        consensusAdapter,
        blockchainReader,
        blockchainWriter,
        importerCodes,
        branchResolution,
        syncConfig,
        createTestProbe[OmmersPool.Command]().ref,
        createTestProbe[BlockBroadcasterActor.BroadcasterMsg]().ref,
        createTestProbe[PendingTransactionsManager.Command]().ref,
        createTestProbe[Topic.Command[NewBlockImported]]().ref,
        supervisor.ref,
        createTestProbe[PeerEventBusActor.Command]().ref,
        createTestProbe[NetworkPeerManagerActor.Command]().ref,
        CacheBasedBlacklist.empty(100),
        this,
        exhausts = new BlockImporter.ExhaustCount,
        importLock = ImportLock()
      )
    )

    /** The importer starts as it is spawned (#1705): it starts the fetcher from the head. */
    def start(): Unit =
      fetcher.expectMessageType[BlockFetcher.Start].fromBlock shouldBe head.number.value

    /** What an idle SyncRetryTick does. */
    def requestPick(): Unit = importer ! BlockImporter.PickBlocks

    /** Answer the next pick request the importer sends the fetcher with `blocks`. */
    def servePick(blocks: List[Block]): Unit =
      fetcher.expectMessageType[BlockFetcher.PickBlocks].replyTo ! BlockFetcher.PickedBlocks(fromWire(blocks))

    /** As the fetcher hands blocks over: headers RLP-decoded off the wire, while the canonical ones the importer
      * compares them against come back out of storage (boopickle).
      */
    def fromWire(blocks: List[Block]): NonEmptyList[Block] =
      NonEmptyList.fromListUnsafe(blocks.map(b => b.copy(header = b.header.toBytes.toBlockHeader)))

    def stop(): Unit = testKit.stop(importer)

    /** Where an injected fork resolution lands: ten blocks below the head. */
    val lca: BigInt = head.number.value - 10

    lazy val resolverPeer: Peer = Peer(
      PeerId("fork-resolver-master"),
      new InetSocketAddress("127.0.0.1", 30303),
      createTestProbe[PeerActor.Command]().ref,
      incomingConnection = false
    )

    /** How many imports have finished. `importWith` records this timer only AFTER it has sent that import's ImportDone,
      * so once it moves past a reading, the ImportDone is in the importer's mailbox, ahead of anything the test sends
      * next. Suites run one at a time in the forked test JVM (build.sbt: testForkedParallel := false).
      */
    def importsDone(): Long = RegularSyncMetrics.DefaultBlockPropagationTimer.count()

    def awaitImportDoneSent(before: Long): Unit =
      fetcher.awaitAssert(importsDone() should be > before, importTimeout, 10.millis)

  /** A PoW block as it crosses the wire: BlockHelpers' 1-byte nonce widened to the 8 bytes the decoder requires. */
  private def powBlock(block: Block): Block =
    block.copy(header =
      block.header.copy(nonce = ByteString(java.nio.ByteBuffer.allocate(8).putLong(block.number.value.toLong).array()))
    )

  /** Post-merge shape: difficulty 0, and no ommers (a PoS block cannot carry them). */
  private def posBlock(block: Block): Block =
    block.copy(
      header = block.header.copy(difficulty = Difficulty.Zero),
      body = block.body.copy(uncleNodesList = Nil)
    )

  /** A post-merge block with Platåberget's header shape: all 23 RLP fields (HefPostAmsterdam), and the 8-byte zero
    * nonce EIP-3675 fixes — BlockHelpers makes a 1-byte one, which the strict wire decoder rightly rejects.
    */
  private def amsterdamBlock(block: Block): Block =
    val pos = posBlock(block)
    def b32(fill: Int): ByteString = ByteString(Array.fill[Byte](32)(fill.toByte))
    pos.copy(header =
      pos.header.copy(
        nonce = ByteString(new Array[Byte](8)),
        extraFields = HefPostAmsterdam(
          baseFee = BigInt(7),
          withdrawalsRoot = b32(0x11),
          blobGasUsed = BigInt(0),
          excessBlobGas = BigInt(0),
          parentBeaconBlockRoot = b32(0x22),
          requestsHash = b32(0x33),
          blockAccessListHash = b32(0x44),
          slotNumber = pos.header.number.value * 2
        )
      )
    )
