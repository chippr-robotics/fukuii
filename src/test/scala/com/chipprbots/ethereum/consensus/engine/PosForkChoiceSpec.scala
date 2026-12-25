package com.chipprbots.ethereum.consensus.engine

import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList
import cats.effect.unsafe.IORuntime

import scala.collection.mutable

import org.scalamock.scalatest.MockFactory
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.NormalPatience
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.Consensus.*
import com.chipprbots.ethereum.consensus.ConsensusImpl
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.db.storage.pathstate.BranchPin
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostAmsterdam
import com.chipprbots.ethereum.domain.BlockHeaderImplicits.*
import com.chipprbots.ethereum.ledger.BlockData
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockExecutionError
import com.chipprbots.ethereum.ledger.BlockExecutionError.*
import com.chipprbots.ethereum.ledger.BranchResolution
import com.chipprbots.ethereum.ledger.ExtendsCanonicalHead
import com.chipprbots.ethereum.ledger.NewBetterBranch
import com.chipprbots.ethereum.ledger.NoChainSwitch
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Post-merge fork choice on the p2p import path.
  *
  * WHAT THIS PINS, AND WHY. `ChainWeight.increase` adds `header.difficulty`, and every post-merge header carries
  * difficulty 0. So on a PoS chain every branch rooted at the same parent has IDENTICAL weight, and the two places that
  * decide a fork by comparing weights could never once accept a competing branch:
  *
  *   - `BranchResolution.compareBranch`: `newWeight > oldWeight` is false; the equal-weight escape hatch next to it
  *     requires `oldBlocks.isEmpty`, which is exactly the NON-reorg case. A real competing branch fell through to
  *     `NoChainSwitch`.
  *   - `ConsensusImpl.importToNewBranch`: `newBranchWeight(branch, parentWeight) > currentBestBlockWeight` is false for
  *     the same reason, so `KeptCurrentBestBranch`.
  *
  * A branch has to pass BOTH to be executed, so a CL-designated branch arriving over p2p was fetched and then dropped
  * without ever running — and the invalid block planted on it was never found, and the consensus layer was never told.
  * Measured on hive `engine` 6c8bc97: 24 `Invalid Missing Ancestor Syncing ReOrg … CanonicalReOrg=True` failures plus 4
  * `Withdrawals … Re-Org Sync` timeouts.
  *
  * The replacement rule is CL-driven: follow the branch the consensus layer designated, because on PoS the execution
  * layer does not choose. Roughly half the assertions below are NEGATIVE and pin the cases where we must still refuse —
  * no consensus layer (the ETC configuration), an unbound channel, and a consensus layer that designated some OTHER
  * branch. Those are the safety property: p2p gossip must never move a PoS node's head on its own.
  */
// scalastyle:off magic.number
class PosForkChoiceSpec extends AnyFlatSpec with Matchers with ScalaFutures with NormalPatience with MockFactory:

  // ---------------------------------------------------------------------------------------------------------------
  // 1. The shared predicate. Both weight sites delegate to this, so it is asserted once, here.
  // ---------------------------------------------------------------------------------------------------------------

  "leadsToDesignatedHead" should "accept the branch tip itself" taggedAs (UnitTest, ConsensusTest) in
    (new HeaderStore:
      val chain: List[Block] = storeChain(3)
      DesignatedHead.leadsToDesignatedHead(
        headAt(chain.last),
        blockchainReader,
        chain.last.hash.value
      ) shouldBe true
    )

  it should "accept a tip the designated head descends from, one hop up" taggedAs (UnitTest, ConsensusTest) in
    (new HeaderStore:
      // The hive shape exactly: the CL hands us a tip whose parent is the last block we fetched.
      val chain: List[Block] = storeChain(3)
      DesignatedHead.leadsToDesignatedHead(
        headAt(chain.last),
        blockchainReader,
        chain(1).hash.value
      ) shouldBe true
    )

  it should "accept a tip several hops below the designated head" taggedAs (UnitTest, ConsensusTest) in
    (new HeaderStore:
      val chain: List[Block] = storeChain(6)
      DesignatedHead.leadsToDesignatedHead(
        headAt(chain.last),
        blockchainReader,
        chain.head.hash.value
      ) shouldBe true
    )

  it should "REFUSE when there is no consensus layer — the ETC/Mordor/Gorgoroth configuration" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new HeaderStore:
    val chain: List[Block] = storeChain(3)
    DesignatedHead.leadsToDesignatedHead(None, blockchainReader, chain.last.hash.value) shouldBe false

  it should "REFUSE when the channel exists but nothing bound it" taggedAs (UnitTest, ConsensusTest) in
    (new HeaderStore:
      val chain: List[Block] = storeChain(3)
      val unbound = new DesignatedHead.LateBound
      unbound.isBound shouldBe false
      DesignatedHead.leadsToDesignatedHead(Some(unbound), blockchainReader, chain.last.hash.value) shouldBe false
    )

  it should "REFUSE when the consensus layer has not spoken yet" taggedAs (UnitTest, ConsensusTest) in
    (new HeaderStore:
      val chain: List[Block] = storeChain(3)
      val silent: DesignatedHead = DesignatedHead(() => None)
      DesignatedHead.leadsToDesignatedHead(Some(silent), blockchainReader, chain.last.hash.value) shouldBe false
    )

  it should "REFUSE a tip the designated head does not descend from" taggedAs (UnitTest, ConsensusTest) in
    (new HeaderStore:
      // THE safety case: the CL named a head on some other branch, so this branch is not ours to follow.
      val chain: List[Block] = storeChain(3)
      val other: List[Block] = storeChain(3)
      DesignatedHead.leadsToDesignatedHead(
        headAt(chain.last),
        blockchainReader,
        other.last.hash.value
      ) shouldBe false
    )

  it should "REFUSE when the ancestry walk hits a header we do not hold" taggedAs (UnitTest, ConsensusTest) in
    (new HeaderStore:
      // Chain generated but NOT stored except for the head: the walk cannot link it to the tip, so we do not guess.
      val chain: List[Block] = BlockHelpers.generateChain(4, BlockHelpers.genesis)
      blockchainWriter.storeBlockHeader(chain.last.header).commit()
      DesignatedHead.leadsToDesignatedHead(
        headAt(chain.last),
        blockchainReader,
        chain.head.hash.value
      ) shouldBe false
    )

  it should "REFUSE rather than walk forever when headers never run out" taggedAs (UnitTest, ConsensusTest) in {
    // Pins MaxAncestryWalk. A reader that answers with a header for ANY hash is an infinite virtual ancestry; the
    // only thing that can terminate the walk is the cap, and the only safe answer on hitting it is false.
    val neverEnding = stub[BlockchainReader]
    (neverEnding
      .getBlockHeaderByHash(_: BlockHash))
      .when(*)
      .returns(Some(BlockHelpers.genesis.header.copy(parentHash = BlockHash(BlockHelpers.randomHash()))))
    val head = DesignatedHead(() => Some(BlockHelpers.randomHash()))
    DesignatedHead.leadsToDesignatedHead(Some(head), neverEnding, BlockHelpers.randomHash()) shouldBe false
  }

  // ---------------------------------------------------------------------------------------------------------------
  // 2. BranchResolution — gate one of two. This is also where "does step 1 alone fix anything" is answered: the
  //    ChainWeight write makes the lookup succeed, and the verdict is still NoChainSwitch.
  // ---------------------------------------------------------------------------------------------------------------

  "BranchResolution on a post-merge chain" should
    "still refuse a competing branch when only the ChainWeight write is in place" taggedAs (
      UnitTest,
      ConsensusTest
    ) in (new PosChainSetup:
      // Every block here HAS a stored weight — this fixture is the world after the EngineApiService ChainWeight
      // write, so `compareBranch` gets past the lookup that used to abort it with
      // "ChainWeight for N: … not found when resolving branch". It then computes newWeight == oldWeight (difficulty
      // is 0 everywhere), finds oldBlocks non-empty, and refuses. Weights alone flip nothing.
      val resolution = new BranchResolution(blockchainReader, designatedHead = None)
      resolution.resolveBranch(NonEmptyList.fromListUnsafe(sideBranch.map(_.header))) shouldBe NoChainSwitch
    )

  it should "accept a competing branch the consensus layer designated" taggedAs (UnitTest, ConsensusTest) in
    (new PosChainSetup:
      val resolution = new BranchResolution(blockchainReader, Some(clDesignatedSideTip))
      resolution.resolveBranch(NonEmptyList.fromListUnsafe(sideBranch.map(_.header))) match
        case NewBetterBranch(oldBranch) =>
          // The old canonical suffix from the fork point up, which the caller re-queues as pending txs / ommers.
          oldBranch.map(_.number) shouldBe canonicalSuffix.map(_.number)
        case other => fail(s"expected NewBetterBranch, got $other")
    )

  it should "REFUSE a competing branch when the consensus layer designated the canonical head" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new PosChainSetup:
    // The safety property, at the gate that matters. A peer offering us a side branch must not move us while the CL
    // is still pointing at our own chain.
    val resolution = new BranchResolution(blockchainReader, Some(DesignatedHead(() => Some(canonicalTip.hash.value))))
    resolution.resolveBranch(NonEmptyList.fromListUnsafe(sideBranch.map(_.header))) shouldBe NoChainSwitch

  // ---------------------------------------------------------------------------------------------------------------
  // 3. ConsensusImpl.importToNewBranch — gate two of two.
  // ---------------------------------------------------------------------------------------------------------------

  "ConsensusImpl on a post-merge chain" should "keep the current branch with no consensus layer" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new PosChainSetup:
    // The ETC/Mordor/Gorgoroth configuration, and also the pre-change behaviour: equal weight, so no reorg.
    val posConsensus: ConsensusImpl = consensusWith(designatedHead = None)
    whenReady(posConsensus.evaluateBranch(NonEmptyList.fromListUnsafe(sideBranch)).unsafeToFuture()) { result =>
      result shouldBe KeptCurrentBestBranch
    }
    executedBlocks shouldBe empty

  it should "reorganise onto a branch the consensus layer designated" taggedAs (UnitTest, ConsensusTest) in
    (new PosChainSetup:
      val posConsensus: ConsensusImpl = consensusWith(Some(clDesignatedSideTip))
      whenReady(posConsensus.evaluateBranch(NonEmptyList.fromListUnsafe(sideBranch)).unsafeToFuture()) { result =>
        result shouldBe a[SelectedNewBestBranch]
      }
      // And it actually EXECUTED the branch, which is the whole point — an unexecuted branch can never be judged.
      executedBlocks.toList.map(_.number) shouldBe sideBranch.map(_.number)
    )

  it should "REFUSE to reorganise onto a branch the consensus layer did not designate" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new PosChainSetup:
    val posConsensus: ConsensusImpl = consensusWith(Some(DesignatedHead(() => Some(canonicalTip.hash.value))))
    whenReady(posConsensus.evaluateBranch(NonEmptyList.fromListUnsafe(sideBranch)).unsafeToFuture()) { result =>
      result shouldBe KeptCurrentBestBranch
    }
    executedBlocks shouldBe empty

  it should "find and report the invalid block on a designated branch" taggedAs (UnitTest, ConsensusTest) in
    (new PosChainSetup:
      // The end of the hive CanonicalReOrg=True story. Once the branch is allowed to execute, the existing
      // invalid-chain channel does the rest: the failing block and everything queued behind it are reported, with
      // the failing block's parent as latestValidHash.
      failAt(sideBranch(1))
      val posConsensus: ConsensusImpl = consensusWith(Some(clDesignatedSideTip))
      whenReady(posConsensus.evaluateBranch(NonEmptyList.fromListUnsafe(sideBranch)).unsafeToFuture())(_ => ())

      val lvh: ByteString = sideBranch(0).hash.value
      reported.toList shouldBe sideBranch.drop(1).map(_.hash.value -> lvh)
    )

  // ---------------------------------------------------------------------------------------------------------------
  // 4. The head SOURCE, driven through the real ForkChoiceManager rather than injected.
  //
  //    Sections 2 and 3 hand the gates a DesignatedHead that already names the side head. Production never did: both
  //    bindings read ForkChoiceManager.getHeadBlockHash, which only moves on EXECUTED heads, while the FCU naming an
  //    ACCEPTED side head goes through notifyBeaconHead and leaves it on the old canonical tip. Measured on hive
  //    `engine` 4854b7d20: 0 of 28 targets cleared, branch fetched (`headers=14 … range=[1-14]`) and silently dropped.
  //    These cases reproduce that sequence exactly: canonical head applied, side head ACCEPTED by hash only, FCU to it
  //    notify-only.
  // ---------------------------------------------------------------------------------------------------------------

  "The CL's designated head, routed through ForkChoiceManager" should
    "follow a side head the CL named notify-only, while the executed head stays put" taggedAs (
      UnitTest,
      ConsensusTest
    ) in (new NotifyOnlySideHead:
      // Executed-only invariant: notifyBeaconHead must not move the executed head.
      fcm.getHeadBlockHash shouldBe Some(canonicalTip.hash.value)
      fcm.getRequestedHeadBlockHash shouldBe Some(acceptedSideHead.hash.value)

      // The binding the fix installs: walks acceptedSideHead -> sideBranch.last and meets the tip.
      DesignatedHead.leadsToDesignatedHead(
        Some(DesignatedHead(() => fcm.getRequestedHeadBlockHash)),
        blockchainReader,
        sideBranch.last.hash.value
      ) shouldBe true

      // The binding on 4854b7d20. Pinned as FALSE because that is the measured defect: the walk starts from the old
      // canonical tip and can never meet a side-branch tip. If this ever flips, the executed-only invariant broke.
      DesignatedHead.leadsToDesignatedHead(
        Some(DesignatedHead(() => fcm.getHeadBlockHash)),
        blockchainReader,
        sideBranch.last.hash.value
      ) shouldBe false
    )

  it should "let BranchResolution accept the side branch the CL named notify-only" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new NotifyOnlySideHead:
    val resolution = new BranchResolution(blockchainReader, Some(DesignatedHead(() => fcm.getRequestedHeadBlockHash)))
    resolution.resolveBranch(NonEmptyList.fromListUnsafe(sideBranch.map(_.header))) match
      case NewBetterBranch(oldBranch) => oldBranch.map(_.number) shouldBe canonicalSuffix.map(_.number)
      case other                      => fail(s"expected NewBetterBranch, got $other")

  it should "let ConsensusImpl execute the side branch and report the invalid block on it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new NotifyOnlySideHead:
    failAt(sideBranch(1))
    val posConsensus: ConsensusImpl = consensusWith(Some(DesignatedHead(() => fcm.getRequestedHeadBlockHash)))
    whenReady(posConsensus.evaluateBranch(NonEmptyList.fromListUnsafe(sideBranch)).unsafeToFuture())(_ => ())

    executedBlocks.toList.map(_.number) shouldBe List(sideBranch.head.number)
    val lvh: ByteString = sideBranch(0).hash.value
    reported.toList shouldBe sideBranch.drop(1).map(_.hash.value -> lvh)

  it should "still REFUSE the side branch once the CL names the canonical head again" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new NotifyOnlySideHead:
    // The requested head follows the CL in BOTH directions: a later executed FCU back to our own chain must restore
    // the refusal, or a stale side-head request would keep p2p gossip able to move us.
    fcm.applyForkChoiceState(ForkChoiceState(canonicalTip.hash.value, zero32, zero32)) shouldBe Right(())
    val resolution = new BranchResolution(blockchainReader, Some(DesignatedHead(() => fcm.getRequestedHeadBlockHash)))
    resolution.resolveBranch(NonEmptyList.fromListUnsafe(sideBranch.map(_.header))) shouldBe NoChainSwitch

  // ---------------------------------------------------------------------------------------------------------------
  // 5. Far behind the CL head (Platåberget #1432). The executed head is at N; the CL has designated a head ~278k
  //    blocks above it that the node cannot walk to. Regular sync must keep importing the head's own extension.
  //
  //    The shape that broke is the batch the fetcher serves after ANY rewind: it restarts below the head, so it
  //    re-presents canonical N-65..N before the extension N+1..N+10. The whole batch reaches ConsensusImpl with a
  //    parent that is not the head, i.e. down the side-branch path, where equal post-merge weight and an unreachable
  //    designated head answer KeptCurrentBestBranch. Section 3 above is untouched by any of this: a real side branch
  //    still needs the CL to have designated it.
  // ---------------------------------------------------------------------------------------------------------------

  "BranchResolution far behind the CL head" should
    "classify a post-rewind batch — canonical prefix, then the head's extension — as ExtendsCanonicalHead" taggedAs (
      UnitTest,
      ConsensusTest
    ) in (new FarBehindClHead:
      val resolution = new BranchResolution(blockchainReader, Some(unreachableClHead))
      resolution.resolveBranch(headersOf(postRewindBatch)) shouldBe ExtendsCanonicalHead(canonicalPrefix.size)
      // The importer drops exactly that many blocks; what is left starts at the head's child.
      postRewindBatch.drop(canonicalPrefix.size).map(_.number) shouldBe extension.take(10).map(_.number)
      postRewindBatch.drop(canonicalPrefix.size).head.header.parentHash shouldBe head.hash
    )

  it should "keep NewBetterBranch(Nil) for a batch that starts at the head's child — no prefix, nothing to drop" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new FarBehindClHead:
    // The shape first suspected in #1432 (N+1..N+50). It was never the problem: it goes to importToTop as-is.
    val resolution = new BranchResolution(blockchainReader, Some(unreachableClHead))
    resolution.resolveBranch(headersOf(extension.take(50))) shouldBe NewBetterBranch(Nil)

  it should "classify the post-rewind batch exactly as before on a PoW-configured resolution — the ETC gate" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new FarBehindClHead:
    // designatedHead = None is what SyncController builds on every chain without terminal-total-difficulty.
    val resolution = new BranchResolution(blockchainReader, designatedHead = None)
    resolution.followsConsensusLayer shouldBe false
    resolution.resolveBranch(headersOf(postRewindBatch)) shouldBe NewBetterBranch(Nil)

  it should "still REFUSE a side branch the CL did not designate, even behind a canonical prefix" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new FarBehindClHead:
    // Same batch shape as the fix targets (starts 65 below the head), but it leaves the canonical chain at N-2: the
    // old blocks N-2..N are displaced, so this IS a side branch, and the CL head does not descend from it.
    val resolution = new BranchResolution(blockchainReader, Some(unreachableClHead))
    resolution.resolveBranch(headersOf(prefixedSideBranch)) shouldBe NoChainSwitch

  "ConsensusImpl far behind the CL head" should
    "refuse the whole post-rewind batch yet import its extension — which is why the importer drops the prefix" taggedAs (
      UnitTest,
      ConsensusTest
    ) in (new FarBehindClHead:
      // Unchanged behaviour, pinned because it is the mechanism of #1432. The whole batch goes to importToNewBranch
      // (parent N-66 is not the head): equal weight, CL head out of reach, so nothing executes.
      val posConsensus: ConsensusImpl = consensusWith(Some(unreachableClHead))
      whenReady(posConsensus.evaluateBranch(NonEmptyList.fromListUnsafe(postRewindBatch)).unsafeToFuture()) {
        _ shouldBe KeptCurrentBestBranch
      }
      executedBlocks shouldBe empty

      // The same blocks minus the canonical prefix go to importToTop and execute.
      val onlyTheExtension: NonEmptyList[Block] =
        NonEmptyList.fromListUnsafe(postRewindBatch.drop(canonicalPrefix.size))
      whenReady(posConsensus.evaluateBranch(onlyTheExtension).unsafeToFuture()) {
        _ shouldBe a[ExtendedCurrentBestBranch]
      }
      executedBlocks.toList.map(_.number) shouldBe onlyTheExtension.toList.map(_.number)
      blockchainReader.getBestBlockNumber shouldBe onlyTheExtension.last.number.value
    )

  // ---------------------------------------------------------------------------------------------------------------
  // Fixtures
  // ---------------------------------------------------------------------------------------------------------------

  /** The live Platåberget shape (#1432) at unit scale: canonical 1..100 executed, head N = 100; the CL has designated a
    * head far above it. As on the live node, the few headers the CL pushed through `engine_newPayload` are stored BY
    * HASH ONLY and their parent is unknown, so the designated-head walk stops after three hops without reaching N.
    */
  class FarBehindClHead extends PosChainSetup:
    val farChain: List[Block] = BlockHelpers.generateChain(100, canonicalTip, amsterdamBlock)
    farChain.foldLeft(ChainWeight.totalDifficultyOnly(BlockHelpers.genesis.header.difficulty.value)) { (w, b) =>
      val next = w.increase(b.header)
      commitExecuted(b, next)
      next
    }
    val head: Block = farChain.last

    /** Mirrors `branchResolutionRequestSize = 64`: the rewind lands the fetcher at N - 64 and it re-serves from N - 65.
      */
    val canonicalPrefix: List[Block] = farChain.takeRight(66)
    val extension: List[Block] = BlockHelpers.generateChain(60, head, amsterdamBlock)
    val postRewindBatch: List[Block] = canonicalPrefix ++ extension.take(10)

    /** Leaves the canonical chain at N-2: shares canonical N-65..N-3, then N-2'..N+2'. */
    val prefixedSideBranch: List[Block] =
      val keep = canonicalPrefix.takeWhile(_.number.value <= head.number.value - 3)
      keep ++ BlockHelpers.generateChain(5, keep.last, amsterdamBlock)

    private val clParent: Block = BlockHelpers.genesis.copy(
      header = BlockHelpers.genesis.header.copy(number = BlockNumber(head.number.value + 278600))
    )
    val clHeaders: List[Block] = BlockHelpers.generateChain(3, clParent, posBlock)
    clHeaders.foreach(b => blockchainWriter.storeBlockByHashOnly(b).commit())
    val unreachableClHead: DesignatedHead = DesignatedHead(() => Some(clHeaders.last.hash.value))

    /** The headers as a peer delivers them — RLP-encoded by the sender, decoded by us — while the canonical side comes
      * back out of storage through boopickle. `compareBranch` finds the canonical prefix by header EQUALITY across
      * exactly those two decoders, on 23-field Amsterdam headers as on Platåberget; if they ever disagreed, the prefix
      * would read as a side branch and none of section 5 would hold.
      */
    def headersOf(blocks: List[Block]): NonEmptyList[BlockHeader] =
      NonEmptyList.fromListUnsafe(blocks.map(_.header.toBytes.toBlockHeader))

  /** hive's sequence up to the moment the peer delivers the side branch: our canonical tip was applied by an executed
    * FCU; the CL then sent `engine_newPayload` for a side head whose parent we lack (stored by hash only, exactly what
    * `EngineApiService` does before answering ACCEPTED), and an FCU to it that took the notify-only SYNCING path.
    */
  class NotifyOnlySideHead extends PosChainSetup:
    val zero32: ByteString = ByteString(new Array[Byte](32))
    val fcm = new ForkChoiceManager(blockchainReader, blockchainWriter)
    fcm.applyForkChoiceState(ForkChoiceState(canonicalTip.hash.value, zero32, zero32)) shouldBe Right(())

    val acceptedSideHead: Block = BlockHelpers.generateChain(1, sideBranch.last, posBlock).head
    blockchainWriter.storeBlockByHashOnly(acceptedSideHead).commit()
    fcm.notifyBeaconHead(ForkChoiceState(acceptedSideHead.hash.value, zero32, zero32))

  /** Just a place to put headers so the ancestry walk has something to walk. */
  class HeaderStore extends EphemBlockchainTestSetup:
    def storeChain(n: Int): List[Block] =
      val chain = BlockHelpers.generateChain(n, BlockHelpers.genesis, posBlock)
      chain.foreach(b => blockchainWriter.storeBlockHeader(b.header).commit())
      chain

    def headAt(block: Block): Option[DesignatedHead] = Some(DesignatedHead(() => Some(block.hash.value)))

  /** A post-merge chain that has already forked: canonical 1..6, and a side branch 4..6 off canonical block 3.
    *
    * Equal height and — because every header carries `difficulty = 0` — equal weight, which is the situation no weight
    * comparison can resolve. Weights ARE stored for every block, so this fixture is the world AFTER the
    * EngineApiService ChainWeight write; anything still refused here is refused for fork-choice reasons, not for want
    * of a weight.
    */
  class PosChainSetup extends EphemBlockchainTestSetup:
    implicit val runtime: IORuntime = IORuntime.global

    val reported: mutable.ListBuffer[(ByteString, ByteString)] = mutable.ListBuffer.empty
    val executedBlocks: mutable.ListBuffer[Block] = mutable.ListBuffer.empty

    private val genesisWeight = ChainWeight.totalDifficultyOnly(BlockHelpers.genesis.header.difficulty.value)
    holdState(BlockHelpers.genesis, genesisWeight)

    /** canonical 1..6; the fork point is block 3. */
    val canonical: List[Block] = BlockHelpers.generateChain(6, BlockHelpers.genesis, posBlock)
    canonical.foldLeft(genesisWeight) { (w, b) =>
      val next = w.increase(b.header)
      commitExecuted(b, next)
      next
    }
    val canonicalTip: Block = canonical.last
    val forkPoint: Block = canonical(2)

    /** The canonical blocks a reorg would displace: everything strictly above the fork point. */
    val canonicalSuffix: List[Block] = canonical.drop(3)

    /** side 4..6 off canonical block 3 — same height as canonical, therefore same weight. */
    val sideBranch: List[Block] = BlockHelpers.generateChain(3, forkPoint, posBlock)

    /** The CL has designated a head one hop above the side branch: exactly hive's shape, where the tip arrives through
      * `engine_newPayload` (stored header, unexecuted) while its ancestors are still being fetched.
      */
    val clTip: Block = BlockHelpers.generateChain(1, sideBranch.last, posBlock).head
    blockchainWriter.storeBlockHeader(clTip.header).commit()
    val clDesignatedSideTip: DesignatedHead = DesignatedHead(() => Some(clTip.hash.value))

    private var failingBlockHash: Option[ByteString] = None
    def failAt(block: Block): Unit = failingBlockHash = Some(block.hash.value)

    override lazy val blockExecution: BlockExecution = stub[BlockExecution]
    private def executed(
        blocks: List[Block],
        weight: ChainWeight,
        apart: Boolean,
        pin: Option[BranchPin] = None
    ): (List[BlockData], Option[BlockExecutionError]) =
      val ok = blocks.takeWhile(b => !failingBlockHash.contains(b.hash.value))
      executedBlocks ++= ok
      val failure: Option[BlockExecutionError] =
        blocks
          .find(b => failingBlockHash.contains(b.hash.value))
          .map(_ => ValidationBeforeExecError(BlockHeaderError.HeaderGasLimitError))
      (commitAllExecuted(ok, weight, apart, pin), failure)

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

    def consensusWith(designatedHead: Option[DesignatedHead]): ConsensusImpl =
      new ConsensusImpl(
        blockchainReader,
        blockchainWriter,
        blockExecution,
        Some { (hash, lvh) =>
          reported += (hash -> lvh); ()
        },
        designatedHead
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
