package com.chipprbots.ethereum.blockchain.sync.snap.actors

import java.net.InetSocketAddress

import org.apache.pekko.actor.testkit.typed.scaladsl.BehaviorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestInbox
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.OffActorWrites
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPRequestTracker
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.blockchain.sync.snap.StorageRootRefresh
import com.chipprbots.ethereum.blockchain.sync.snap.StorageTask
import com.chipprbots.ethereum.blockchain.sync.snap.controller.StateIngest
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BfsQueueStorage
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.ExcludedAccount
import com.chipprbots.ethereum.db.storage.ExcludedReason
import com.chipprbots.ethereum.db.storage.FlatSlotStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.SnapStorageDoneStorage
import com.chipprbots.ethereum.db.storage.SnapSyncProgressStorage
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.mpt.BranchNode
import com.chipprbots.ethereum.mpt.ExtensionNode
import com.chipprbots.ethereum.mpt.HashNode
import com.chipprbots.ethereum.mpt.LeafNode
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.mpt.MptTraversals
import com.chipprbots.ethereum.mpt.byteStringSerializer
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.SNAP
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.testing.TestMptStorage

/** A contract whose storage root moves while it is downloaded, through the coordinator's own messages: the peers of a
  * scripted network answer every request from real tries, with real proofs, as go-ethereum does.
  */
class StorageRootRefreshDownloadSpec extends ScalaTestWithActorTestKit() with AnyFlatSpecLike with Matchers:

  private val Zero = ByteString(Array.fill[Byte](32)(0))
  private val SlotCount = 2000

  private def compare(a: ByteString, b: ByteString): Int = java.util.Arrays.compareUnsigned(a.toArray, b.toArray)

  /** The storage of a contract: `n` slots, of which every `changedEvery`-th has a value of its own `version`. */
  final private class Contract(n: Int, version: Int, changedEvery: Int = 50):
    val slots: Vector[(ByteString, ByteString)] = (0 until n).toVector
      .map { i =>
        val of = if i % changedEvery == 0 then version else 0
        kec256(ByteString(s"slot-$i")) -> kec256(ByteString(s"value-$i-$of"))
      }
      .sortWith((a, b) => compare(a._1, b._1) < 0)
    val nodes: TestMptStorage = new TestMptStorage()
    val trie: MerklePatriciaTrie[ByteString, ByteString] =
      slots.foldLeft(MerklePatriciaTrie[ByteString, ByteString](nodes)) { case (t, (k, v)) => t.put(k, v) }
    val root: ByteString = ByteString(trie.getRootHash)

  /** The state at one pivot: the contract under test (absent when it is gone) among other accounts. */
  final private class World(
      name: String,
      contract: Option[Contract],
      codeHash: ByteString = kec256(ByteString("code"))
  ):
    private val trie: MerklePatriciaTrie[ByteString, Account] =
      val others = (0 until 40).map(i => kec256(ByteString(s"other-$i")) -> Account(nonce = i))
      // Differs in every world, so that no two share a state root.
      val marker = kec256(ByteString(s"marker-$name")) -> Account(nonce = 7)
      val subject =
        contract.map(c => Subject -> Account(nonce = 1, storageRoot = TrieRoot(c.root), codeHash = CodeHash(codeHash)))
      (others ++ Seq(marker) ++ subject).foldLeft(MerklePatriciaTrie[ByteString, Account](new TestMptStorage())) {
        case (t, (k, a)) => t.put(k, a)
      }
    val root: ByteString = ByteString(trie.getRootHash)

    private def encoded(nodes: Seq[MptNode]): Seq[ByteString] =
      nodes.distinctBy(n => ByteString(n.hash)).map(n => ByteString(MptTraversals.encodeNode(n)))

    def account(request: SNAP.GetAccountRange): SNAP.AccountRange =
      if request.rootHash != root then SNAP.AccountRange(request.requestId, Nil, Nil)
      else
        // The reply's accounts are not looked at, only its proof: a peer may put the next account there.
        SNAP.AccountRange(request.requestId, Nil, encoded(trie.getProof(request.startingHash).getOrElse(Vector.empty)))

    def storage(request: SNAP.GetStorageRanges, maxSlots: Int): SNAP.StorageRanges =
      request.accountHashes should have size 1
      val nothing = SNAP.StorageRanges(request.requestId, Nil, Nil)
      contract.filter(_ => request.rootHash == root && request.accountHashes.head == Subject).fold(nothing) { c =>
        val inRange = c.slots.filter { case (k, _) =>
          compare(k, request.startingHash) >= 0 && compare(k, request.limitHash) <= 0
        }
        val served = inRange.take(maxSlots)
        val proof =
          if request.startingHash == Zero && served.size == inRange.size then Nil
          else
            val edges = request.startingHash +: served.lastOption.map(_._1).toSeq
            encoded(edges.flatMap(k => c.trie.getProof(k).getOrElse(Vector.empty)))
        SNAP.StorageRanges(request.requestId, if served.isEmpty then Nil else Seq(served), proof)
      }

  private val Subject: ByteString = kec256(ByteString("subject"))

  private type Request = SNAP.GetAccountRange | SNAP.GetStorageRanges

  /** A coordinator over stores of its own, two peers, and the requests they have not answered yet. */
  final private class Rig(first: World, maxSlots: Int = 100, newestFirst: Boolean = false):
    val controller: TestInbox[SNAPSyncController.Command] = TestInbox[SNAPSyncController.Command]()
    val positions: PathNodeStorage = new PathNodeStorage(EphemDataSource())
    val progress: SnapSyncProgressStorage = new SnapSyncProgressStorage(EphemDataSource())
    private val peerManager = TestInbox[NetworkPeerManagerActor.Command]()
    private val flatSlotStore = new FlatSlotStorage(EphemDataSource())
    val peers: Seq[Peer] = Seq(30301, 30302).map { port =>
      Peer(PeerId(s"peer-$port"), new InetSocketAddress("127.0.0.1", port), TestInbox[PeerActor.Command]().ref, false)
    }

    private val ingest: StateIngest = new StateIngest:
      private def notReached(member: String): Nothing =
        throw new UnsupportedOperationException(s"the storage download read StateIngest.$member")
      def appState: AppStateStorage = notReached("appState")
      def flatSlots: FlatSlotStorage = flatSlotStore
      def pathNodes: Option[PathNodeStorage] = Some(positions)
      def bytecode: EvmCodeStorage = notReached("bytecode")
      def chainReader: BlockchainReader = notReached("chainReader")
      def chainWriter: BlockchainWriter = notReached("chainWriter")
      def durability: StateIngest.Durability = StateIngest.Durability.Default
      def snapProgress: SnapSyncProgressStorage = progress
      def storageDone: SnapStorageDoneStorage = notReached("storageDone")
      def bfsQueue: Option[BfsQueueStorage] = notReached("bfsQueue")
      def writes: OffActorWrites = OffActorWrites.Unwatched

    private var captured: StorageRangeCoordinatorImpl = null
    val kit: BehaviorTestKit[StorageRangeCoordinator.Command] =
      BehaviorTestKit(Behaviors.setup[StorageRangeCoordinator.Command] { ctx =>
        Behaviors.withTimers { timers =>
          captured = new StorageRangeCoordinatorImpl(
            ctx,
            timers,
            initialStateRoot = first.root,
            networkPeerManager = peerManager.ref,
            requestTracker = new SNAPRequestTracker()(using system.classicSystem.scheduler),
            maxAccountsPerBatch = 1,
            maxInFlightRequests = 8,
            requestTimeout = 10.minutes, // a request times out here when the test says so
            snapSyncController = controller.ref,
            flatBatchEcOverride = Some(scala.concurrent.ExecutionContext.parasitic),
            deferredMerkleization = false,
            stateIngest = ingest,
            recordExcluded = true
          )
          captured.start()
        }
      })
    val impl: StorageRangeCoordinatorImpl = captured

    private val waiting = mutable.ArrayDeque.empty[(Request, PeerId)]
    var accountRequests: Int = 0

    private def collect(): Unit =
      while kit.selfInbox().hasMessages do kit.runOne()
      peerManager.receiveAll().foreach {
        case NetworkPeerManagerActor.SendMessageCmd(message, peerId) =>
          message.underlyingMsg match
            case r: SNAP.GetAccountRange =>
              accountRequests += 1
              waiting.append((r, peerId))
            case r: SNAP.GetStorageRanges => waiting.append((r, peerId))
            case other                    => fail(s"unexpected request $other")
        case _ => ()
      }

    /** The next request to answer, once the coordinator has nothing left to do by itself. */
    def next(): Option[(Request, PeerId)] =
      collect()
      if waiting.isEmpty then
        kit.run(StorageRangeCoordinator.StorageCheckCompletion)
        collect()
      if waiting.isEmpty then None
      else Some(if newestFirst then waiting.removeLast() else waiting.removeHead())

    def start(contractRoot: ByteString): Unit =
      kit.run(StorageRangeCoordinator.AddStorageTasks(Seq(StorageTask.createStorageTask(Subject, contractRoot))))
      kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
      peers.foreach(p => kit.run(StorageRangeCoordinator.StoragePeerAvailable(p)))

    def answer(world: World, request: Request): Unit = request match
      case r: SNAP.GetAccountRange => kit.run(StorageRangeCoordinator.StorageAccountRecord(world.account(r)))
      case r: SNAP.GetStorageRanges =>
        kit.run(StorageRangeCoordinator.StorageRangesResponseMsg(world.storage(r, maxSlots)))

    /** Let the peers answer from `world` until `done`, or until nothing is asked any more. */
    def serve(world: World, done: => Boolean = false): Unit =
      var turns = 0
      var idle = false
      while !idle && !done do
        turns += 1
        withClue("the download does not end: ")(turns should be < 5000)
        next() match
          case Some((request, _)) => answer(world, request)
          case None               => idle = true

    def pivotTo(world: World): Unit =
      collect()
      kit.run(StorageRangeCoordinator.StoragePivotRefreshed(world.root))
      collect()
      waiting.clear() // cancelled by the coordinator
      impl.postRefreshCooldownUntilMs = 0L

    def excluded: Option[ExcludedAccount] = progress.excludedPage(None, 10).find(_.subject == Subject)

    def phaseEnded: Boolean =
      impl.isComplete && controller.receiveAll().contains(SNAPSyncController.StorageRangeSyncComplete)

    /** Heal the contract as state healing does, from its root down: a node present at its position is taken with all
      * that is below it. Returns how many nodes had to be fetched.
      */
    def heal(contract: Contract): Int =
      visit(contract, stopAtPresent = true)

    /** The nodes missing anywhere below the contract's root, present parents or not. */
    def missing(contract: Contract): Int = visit(contract, stopAtPresent = false)

    private def visit(contract: Contract, stopAtPresent: Boolean): Int =
      def at(hash: ByteString, path: Array[Byte]): Int =
        val present = positions.readStorageNode(Subject, path).exists(rlp => kec256(ByteString(rlp)) == hash)
        if present && stopAtPresent then 0
        else
          val node = contract.nodes.get(hash.toArray)
          if stopAtPresent then positions.writeStorageNode(Subject, path, MptTraversals.encodeNode(node))
          (if present then 0 else 1) + below(node, path)
      def below(node: MptNode, path: Array[Byte]): Int = node match
        case branch: BranchNode =>
          branch.children.zipWithIndex.map { case (child, i) => below(child, path :+ i.toByte) }.sum
        case extension: ExtensionNode => below(extension.next, path ++ extension.sharedKey.toArray[Byte])
        case HashNode(hash)           => at(ByteString(hash), path)
        case _: LeafNode              => 0
        case _                        => 0
      at(contract.root, Array.empty[Byte])

  /** What every refreshed contract must come to: recorded, healed with few fetches, and then whole. */
  private def checkHealed(rig: Rig, contract: Contract): Unit =
    val healed = rig.heal(contract)
    info(s"healed $healed node(s) of a contract with ${contract.slots.size} slots")
    healed should be < contract.slots.size / 4
    withClue("a node healing took for complete has an absent node below it: ")(rig.missing(contract) shouldBe 0)

  "A contract whose storage root moves during its download" should "go on with the new root, and leave little to healing" taggedAs UnitTest in {
    val (old, moved) = (new Contract(SlotCount, version = 0), new Contract(SlotCount, version = 1))
    val newCode = kec256(ByteString("new-code"))
    val (before, after) = (new World("before", Some(old)), new World("after", Some(moved), newCode))
    val rig = new Rig(before)
    rig.start(old.root)
    rig.serve(before, done = rig.impl.slotsDownloaded >= SlotCount / 2)
    rig.accountRequests shouldBe 0

    rig.pivotTo(after)
    rig.serve(after)

    rig.phaseEnded shouldBe true
    rig.accountRequests shouldBe 1
    rig.impl.abandonedAccounts shouldBe empty
    withClue("no slot is asked for again: ")(rig.impl.slotsDownloaded shouldBe SlotCount.toLong)
    // The code moved as well: healing reads the record's hash at the root it ends on, and this says which to expect.
    rig.excluded.map(e => (e.reason, e.claimedStorageRoot, e.claimedCodeHash)) shouldBe
      Some((ExcludedReason.StorageRootMismatch, moved.root, newCode))
    checkHealed(rig, moved)
  }

  it should "keep its place when the root goes from A to B and back to A, with answers out of order" taggedAs UnitTest in {
    val (a, b) = (new Contract(SlotCount, version = 0), new Contract(SlotCount, version = 1))
    val worlds = Seq(new World("a1", Some(a)), new World("b", Some(b)), new World("a2", Some(a)))
    val rig = new Rig(worlds.head, newestFirst = true)
    rig.start(a.root)
    rig.serve(worlds.head, done = rig.impl.pendingOrderedChunks.nonEmpty && rig.impl.slotsDownloaded > 0)
    rig.pivotTo(worlds(1))
    val before = rig.impl.slotsDownloaded
    rig.serve(worlds(1), done = rig.impl.slotsDownloaded >= before + 300)
    rig.pivotTo(worlds(2))
    rig.serve(worlds(2))

    rig.phaseEnded shouldBe true
    rig.accountRequests shouldBe 2
    rig.impl.slotsDownloaded shouldBe SlotCount.toLong
    rig.excluded.map(_.claimedStorageRoot) shouldBe Some(a.root)
    checkHealed(rig, a)
  }

  it should "finish although the root changes at every pivot, as long as each one brings it further" taggedAs UnitTest in {
    val pivots = StorageRootRefresh.MaxWithoutProgress + 4
    val contracts = (0 to pivots).map(v => new Contract(SlotCount, version = v))
    val worlds = contracts.zipWithIndex.map { case (c, i) => new World(s"w$i", Some(c)) }
    val rig = new Rig(worlds.head, maxSlots = 40)
    rig.start(contracts.head.root)
    rig.serve(worlds.head, done = rig.impl.storageTrieCursor.contains(Subject))
    worlds.tail.init.zipWithIndex.foreach { case (world, i) =>
      rig.pivotTo(world)
      val cursor = rig.impl.storageTrieCursor.get(Subject)
      rig.serve(world, done = rig.accountRequests == i + 1 && rig.impl.storageTrieCursor.get(Subject) != cursor)
      rig.impl.storageTrieCursor.contains(Subject) shouldBe true
    }
    rig.pivotTo(worlds.last)
    rig.serve(worlds.last)

    rig.phaseEnded shouldBe true
    rig.accountRequests shouldBe pivots
    rig.impl.abandonedAccounts shouldBe empty
    rig.impl.slotsDownloaded shouldBe SlotCount.toLong
    rig.excluded.map(_.claimedStorageRoot) shouldBe Some(contracts.last.root)
    checkHealed(rig, contracts.last)
  }

  it should "be left to healing when its root changes at every pivot and nothing of it arrives in between" taggedAs UnitTest in {
    val contracts = (0 to StorageRootRefresh.MaxWithoutProgress + 1).map(v => new Contract(20, v, changedEvery = 2))
    val worlds = contracts.zipWithIndex.map { case (c, i) => new World(s"still-$i", Some(c)) }
    val rig = new Rig(worlds.head)
    rig.start(contracts.head.root)
    (1 to StorageRootRefresh.MaxWithoutProgress).foreach { i =>
      rig.pivotTo(worlds(i))
      rig.serve(worlds(i), done = rig.accountRequests == i && rig.impl.rootRefresh.isEmpty)
      rig.impl.abandonedAccounts shouldBe empty
    }
    rig.pivotTo(worlds.last)
    rig.serve(worlds.last)

    rig.accountRequests shouldBe StorageRootRefresh.MaxWithoutProgress
    rig.impl.abandonedAccounts should contain(Subject)
    rig.excluded.map(_.reason) shouldBe Some(ExcludedReason.StorageAbandoned)
    rig.phaseEnded shouldBe true
  }

  it should "be downloaded whole when it had not begun, as after a restart that read the task from its file" taggedAs UnitTest in {
    val (old, moved) = (new Contract(20, version = 0), new Contract(20, version = 1))
    val world = new World("resumed", Some(moved))
    val rig = new Rig(world)
    rig.start(old.root) // the root the persisted task still has
    rig.serve(world)

    rig.phaseEnded shouldBe true
    rig.accountRequests shouldBe 1
    rig.impl.completedAccountCount shouldBe 1L
    // The leaf on disk names the old root, so the account is recorded although its new trie is complete.
    rig.excluded.map(_.claimedStorageRoot) shouldBe Some(moved.root)
    rig.heal(moved) shouldBe 0
    rig.missing(moved) shouldBe 0
  }

  "An account that is gone" should "be dropped on the proof of its absence, when it had not begun" taggedAs UnitTest in {
    val old = new Contract(20, version = 0)
    val world = new World("gone-small", None)
    val rig = new Rig(world)
    rig.start(old.root)
    rig.serve(world)

    rig.phaseEnded shouldBe true
    rig.accountRequests shouldBe 1
    rig.impl.abandonedAccounts should contain(Subject)
    rig.impl.pendingAccountTries shouldBe empty
    rig.excluded.map(_.reason) shouldBe Some(ExcludedReason.StorageAbandoned)
  }

  it should "be dropped with all its ranges when it was half downloaded" taggedAs UnitTest in {
    val old = new Contract(SlotCount, version = 0)
    val (before, after) = (new World("alive", Some(old)), new World("gone-large", None))
    val rig = new Rig(before)
    rig.start(old.root)
    rig.serve(before, done = rig.impl.slotsDownloaded >= SlotCount / 2)
    rig.pivotTo(after)
    rig.serve(after)

    rig.phaseEnded shouldBe true
    rig.accountRequests shouldBe 1
    rig.impl.abandonedAccounts should contain(Subject)
    rig.impl.tasks shouldBe empty
    rig.impl.accountSubtaskCounters shouldBe empty
    rig.excluded shouldBe defined
  }

  "A contract whose storage was emptied" should "be dropped, and recorded for healing" taggedAs UnitTest in {
    val old = new Contract(20, version = 0)
    val world = new World("emptied", Some(new Contract(0, version = 0)))
    val rig = new Rig(world)
    rig.start(old.root)
    rig.serve(world)

    rig.phaseEnded shouldBe true
    rig.accountRequests shouldBe 1
    rig.impl.abandonedAccounts should contain(Subject)
    rig.excluded.map(_.reason) shouldBe Some(ExcludedReason.StorageAbandoned)
  }

  "A root that has not moved" should "put the fault with the replies: a few more tries from two peers, then healing" taggedAs UnitTest in {
    val (real, wrong) = (new Contract(20, version = 0), new Contract(20, version = 1))
    val honest = new World("honest", Some(real))
    val rig = new Rig(honest)
    // The peers give the true account record, and slots that are not the contract's.
    def misserve(done: => Boolean): Unit =
      var turns = 0
      while !done do
        turns += 1
        turns should be < 100
        rig.next().map(_._1) match
          case Some(r: SNAP.GetStorageRanges) =>
            rig.kit.run(
              StorageRangeCoordinator.StorageRangesResponseMsg(SNAP.StorageRanges(r.requestId, Seq(wrong.slots), Nil))
            )
          case Some(r) => rig.answer(honest, r)
          case None    => fail("nothing is asked any more")
    rig.start(real.root)
    misserve(rig.accountRequests == 1 && rig.impl.rootRefresh.isEmpty)
    rig.impl.abandonedAccounts shouldBe empty
    rig.excluded shouldBe None

    misserve(rig.impl.staleRootFailuresByAccount.get(Subject).exists(_.size == 2))
    // The next answer comes from the other peer.
    val answering = rig.impl.staleRootFailuresByAccount(Subject).last.peerId
    rig.kit.run(StorageRangeCoordinator.StoragePeerUnavailable(answering))
    misserve(rig.impl.abandonedAccounts.contains(Subject))

    rig.accountRequests shouldBe 1
    rig.excluded.map(_.reason) shouldBe Some(ExcludedReason.StorageAbandoned)
  }

  /** A contract parked on its account's record, with the request for it in flight. */
  private def parked(name: String): (Rig, World, Contract, SNAP.GetAccountRange, PeerId) =
    val (old, moved) = (new Contract(20, version = 0), new Contract(20, version = 1))
    val world = new World(name, Some(moved))
    val rig = new Rig(world)
    rig.start(old.root)
    var found: Option[(SNAP.GetAccountRange, PeerId)] = None
    while found.isEmpty do
      rig.next() match
        case Some((r: SNAP.GetAccountRange, peerId)) => found = Some((r, peerId))
        case Some((r, _))                            => rig.answer(world, r)
        case None                                    => fail("the account is not asked for")
    val (request, peerId) = found.get
    request.startingHash shouldBe Subject
    request.limitHash shouldBe Subject
    request.rootHash shouldBe world.root
    rig.impl.rootRefresh.isParked(Subject) shouldBe true
    rig.impl.tasks shouldBe empty
    rig.impl.isComplete shouldBe false
    (rig, world, moved, request, peerId)

  "A request for an account's record" should "be asked again at the new root when the pivot moves, its late reply ignored" taggedAs UnitTest in {
    val (rig, world, _, request, _) = parked("in-flight-1")
    val newer = new Contract(20, version = 2)
    val next = new World("in-flight-2", Some(newer))
    rig.pivotTo(next)
    rig.impl.rootRefresh.isParked(Subject) shouldBe true
    rig.answer(world, request)
    rig.impl.rootRefresh.isParked(Subject) shouldBe true
    rig.excluded shouldBe None

    rig.serve(next)
    rig.phaseEnded shouldBe true
    rig.accountRequests shouldBe 2
    rig.excluded.map(_.claimedStorageRoot) shouldBe Some(newer.root)
    rig.missing(newer) shouldBe 0
  }

  it should "say nothing about the account when the reply has no proof, or one that does not hold" taggedAs UnitTest in {
    val (rig, world, moved, request, _) = parked("no-proof")
    rig.kit.run(StorageRangeCoordinator.StorageAccountRecord(SNAP.AccountRange(request.requestId, Nil, Nil)))
    rig.impl.abandonedAccounts shouldBe empty
    rig.impl.rootRefresh.isParked(Subject) shouldBe true

    rig.next() match
      case Some((again: SNAP.GetAccountRange, _)) =>
        val lie = Seq(Subject -> Account(nonce = 1))
        rig.kit.run(
          StorageRangeCoordinator.StorageAccountRecord(
            SNAP.AccountRange(again.requestId, lie, Seq(ByteString("not a node of the state")))
          )
        )
      case other => fail(s"expected the account to be asked for again, not $other")
    rig.impl.abandonedAccounts shouldBe empty
    rig.impl.rootRefresh.isParked(Subject) shouldBe true

    rig.serve(world)
    rig.phaseEnded shouldBe true
    rig.missing(moved) shouldBe 0
  }

  it should "give the ranges back to the queue after a number of timeouts, with nothing given up" taggedAs UnitTest in {
    val (rig, _, _, request, _) = parked("timeouts")
    var last = request
    (1 to StorageRootRefresh.MaxUnanswered).foreach { i =>
      rig.kit.run(StorageRangeCoordinator.StorageRequestTimedOut(last.requestId))
      if i < StorageRootRefresh.MaxUnanswered then
        rig.next() match
          case Some((again: SNAP.GetAccountRange, _)) => last = again
          case other                                  => fail(s"expected the account to be asked for again, not $other")
    }
    rig.impl.rootRefresh.isEmpty shouldBe true
    rig.impl.abandonedAccounts shouldBe empty
    val open = rig.impl.tasks.toSeq ++ rig.impl.activeTasks.values.flatMap(_._2)
    open.map(_.accountHash) shouldBe Seq(Subject)
    rig.impl.isComplete shouldBe false
  }

  it should "wait for a peer when the one it was sent to is gone and there is no other" taggedAs UnitTest in {
    val (rig, world, moved, _, _) = parked("no-peer")
    rig.peers.foreach(p => rig.kit.run(StorageRangeCoordinator.StoragePeerUnavailable(p.id.value)))
    rig.impl.rootRefresh.inFlightCount shouldBe 0
    rig.next().collect { case (r: SNAP.GetStorageRanges, _) => r } shouldBe None
    rig.impl.rootRefresh.isParked(Subject) shouldBe true
    rig.impl.isComplete shouldBe false

    val late = Peer(
      PeerId("peer-late"),
      new InetSocketAddress("127.0.0.1", 30303),
      TestInbox[PeerActor.Command]().ref,
      false
    )
    rig.kit.run(StorageRangeCoordinator.StoragePeerAvailable(late))
    rig.serve(world)
    rig.phaseEnded shouldBe true
    rig.missing(moved) shouldBe 0
  }

  it should "leave its account recorded when the phase is force-completed meanwhile" taggedAs UnitTest in {
    val (rig, _, _, _, _) = parked("forced")
    rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
    rig.impl.rootRefresh.isEmpty shouldBe true
    rig.impl.rootRefresh.inFlightCount shouldBe 0
    rig.excluded.map(_.reason) shouldBe Some(ExcludedReason.StorageAbandoned)
  }
