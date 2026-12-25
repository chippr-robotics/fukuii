package com.chipprbots.ethereum.blockchain.sync.regular

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.ActorRef
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestActor
import org.apache.pekko.testkit.TestActor.AutoPilot
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList
import cats.effect.IO
import cats.effect.unsafe.implicits.global

import scala.concurrent.Await
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Mocks.MockValidatorsAlwaysSucceed
import com.chipprbots.ethereum.blockchain.data.GenesisData
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
import com.chipprbots.ethereum.blockchain.sync.PeersClient
import com.chipprbots.ethereum.blockchain.sync.fast.FastSyncBranchResolverActor
import com.chipprbots.ethereum.blockchain.sync.regular.RegularSync.ProgressProtocol.StartingFrom
import com.chipprbots.ethereum.blockchain.sync.regular.RegularSyncMetrics
import com.chipprbots.ethereum.blockchain.sync.snap.PowHeaderFixtures
import com.chipprbots.ethereum.consensus.ReorgBlockhashParitySpec
import com.chipprbots.ethereum.consensus.engine.DesignatedHead
import com.chipprbots.ethereum.consensus.mining.GetBlockHeaderByHash
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderPoWError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValidator
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.jsonrpc.NewBlockImported
import com.chipprbots.ethereum.ledger.BranchResolution
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent.MessageFromPeer
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscribeCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.MessageClassifier
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.Codes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.BlockBodies
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.BlockHeaders
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockBodies
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockHeaders
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config.SyncConfig

/** B-1149 (forge F1): a reorganisation longer than the fetcher holds ready, met by the block importer of an archive.
  * With the shipped setting (512) the archive waits for its operator, and names the setting; started with a higher one,
  * on the same data directory, it follows the branch. Nothing is cleared, and the history goes back to the genesis.
  *
  * The node is the one of [[ReorgBlockhashParitySpec]]: real blocks, stores, consensus and escalation. The peers are
  * the test's, the common block with the peer is told to the importer, and the fetcher is a probe in one case and the
  * node's own in the other (the importer's messages for them are its package's, which this file is of; it lies with the
  * spec whose node it uses, since the two have to be in one test unit).
  */
// scalastyle:off magic.number
class ArchiveDeepReorgSpec extends AnyFlatSpec with Matchers:

  private val kit = new ReorgBlockhashParitySpec
  private val Fork = 4
  private val Shipped = 512
  // the head is further above the fork than the shipped setting, and the branch is the longer
  private val OwnBlocks = Fork + 520
  private val BranchBlocks = 530
  private val Weight = BigInt(200000)

  /** A start of the archive on `source`, and its importer. With `served`, the fetcher is the node's own, over a peers
    * client that answers its requests for headers and bodies out of those blocks, from block 5 on; else it is a probe.
    * With `onlyBodies` it answers for no header by number, so every body asked for is one of a branch that was judged.
    */
  final private class Started(
      source: EphemDataSource,
      readyBlocks: Int,
      restart: Boolean,
      served: Option[Vector[Block]] = None,
      deepBytes: Long = SyncConfig.DefaultMaxDeepBranchBytes,
      state: StateConfig => StateConfig = ReorgBlockhashParitySpec.archiveOfShortViews,
      invalid: Option[BlockHash] = None,
      followsConsensusLayer: Boolean = false,
      withoutBodies: Boolean = false,
      onlyBodies: Boolean = false,
      // how many bodies are served before the peers have none to give, until it is raised
      bodiesAtFirst: Int = Int.MaxValue,
      headerLimits: BlockImporter.BranchHeaderLimits = BlockImporter.BranchHeaderLimits(),
      // on Mordor's genesis, with its configuration
      onMordor: Boolean = false,
      // the headers are checked by the rules of a proof-of-work node: difficulty, seal and all
      realRules: Boolean = false,
      answerWithin: FiniteDuration = 20.seconds,
      // told who holds the import lock, at each check of a header
      onHeaderCheck: Option[String] => Unit = _ => ()
  ):
    // before the node, whose validators read it
    private val lock = ImportLock()
    val bodiesServed: AtomicInteger = new AtomicInteger(bodiesAtFirst)
    val node: kit.Node =
      new kit.Node(guard = true, state, Some(source), restart):
        override lazy val mining: TestMining = buildTestMining()
          .withValidators(
            if realRules then ValidatorsExecutor(Protocol.PoW)
            else new HeaderRejected(invalid, () => onHeaderCheck(lock.heldBy))
          )
          .withVM(vm)
        implicit override lazy val blockchainConfig: BlockchainConfig =
          if onMordor then PowHeaderFixtures.mordorConfig else super.blockchainConfig
        override protected def genesisData: GenesisData =
          if onMordor then ArchiveDeepReorgSpec.MordorGenesis else super.genesisData
        override lazy val syncConfig: SyncConfig =
          SyncConfig(com.chipprbots.ethereum.utils.Config.config).copy(
            maxReadyBlocksQueueSize = readyBlocks,
            maxDeepBranchBytes = deepBytes,
            peerResponseTimeout = if withoutBodies then 100.millis else answerWithin
          )
    given system: ActorSystem = node.classicSystem
    val fetcher: TestProbe = TestProbe()
    val networkPeerManager: TestProbe = TestProbe()
    val peerEventBus: TestProbe = TestProbe()
    private val others: TestProbe = TestProbe()
    private val storages = node.storagesInstance.storages

    /** What this node gave its state up for: the clears a basic node would make. */
    val givenUp: AtomicReference[Vector[EscalationWatch.Request]] = new AtomicReference(Vector.empty)
    node.escalationRequests.set(request => givenUp.updateAndGet(_ :+ request): Unit)

    /** How many bodies the node's own fetcher asked for, and the peers it blamed. */
    val bodiesAsked: AtomicInteger = new AtomicInteger
    val blamed: AtomicReference[Vector[PeerId]] = new AtomicReference(Vector.empty)
    lazy val fetcherRef: TypedActorRef[BlockFetcher.FetchCommand] = served match
      case None => fetcher.ref.toTyped
      case Some(blocks) =>
        val peersClient = TestProbe()
        peersClient.setAutoPilot(
          new Serving(blocks, peer, bodiesAsked, blamed, withoutBodies, onlyBodies, bodiesServed)
        )
        system.spawn(
          BlockFetcher(
            peersClient.ref.toTyped,
            others.ref.toTyped,
            others.ref.toTyped,
            node.syncConfig,
            node.mining.validators.blockValidator
          ),
          "fetcher"
        )
    lazy val importer: TypedActorRef[BlockImporter.Command] = system.spawn(
      BlockImporter(
        fetcherRef,
        node.consensusAdapter,
        node.blockchainReader,
        node.blockchainWriter,
        storages.stateStorage,
        storages.evmCodeStorage,
        new BranchResolution(
          node.blockchainReader,
          designatedHead = Option.when(followsConsensusLayer)(new DesignatedHead.LateBound)
        ),
        node.syncConfig,
        others.ref.toTyped,
        others.ref.toTyped,
        others.ref.toTyped,
        system.spawn(Topic[NewBlockImported]("heads"), "heads"),
        others.ref.toTyped,
        peerEventBus.ref.toTyped,
        networkPeerManager.ref.toTyped,
        node.blockchain,
        CacheBasedBlacklist.empty(10),
        node,
        reorgState = node.blockchain,
        exhausts = new BlockImporter.ExhaustCount,
        importLock = lock,
        headerLimits = headerLimits
      ),
      "importer"
    )
    private lazy val peer = named("master")
    private def named(name: String): Peer =
      Peer(PeerId(name), new java.net.InetSocketAddress("127.0.0.1", 9), TestProbe().ref.toTyped, false)

    // what the importer is told before it has started is not acted on
    private lazy val started: Unit =
      importer
      if served.isEmpty then fetcher.expectMsgClass(20.seconds, classOf[BlockFetcher.Start])
      else others.fishForSpecificMessage(20.seconds) { case StartingFrom(_) => () }

    def awaitStart(): Unit = started

    /** The importer finds that a peer's chain leaves this one at the fork, as a fork recovery does. */
    def meetsTheFork(at: BigInt = Fork, tip: Option[BigInt] = None, of: String = "master"): Unit =
      started
      importer ! BlockImporter.StartForkRecovery(
        BigInt(OwnBlocks),
        tip.map(BlockImporter.BranchBeyondTheFetch(at, _))
      )
      importer ! BlockImporter.BranchResolverMsg(
        FastSyncBranchResolverActor.BranchResolvedSuccessful(at, named(of))()
      )

    /** The same, where the resolver finds only peers that are passed over. */
    def meetsNoPeerForTheFork(): Unit =
      started
      importer ! BlockImporter.StartForkRecovery(BigInt(OwnBlocks))
      importer ! BlockImporter.BranchResolverMsg(
        FastSyncBranchResolverActor.BranchResolutionFailed(
          FastSyncBranchResolverActor.BranchResolutionFailed.PeersPassedOver
        )
      )

    /** Answers the requests for the branch's headers until the archive is held. */
    def answersHeadersUntilHeld(branch: Vector[BlockHeader]): Unit =
      answersHeadersUntil(branch)(node.archiveHolds.get.held.nonEmpty)

    /** Answers them until `done`: how many headers were served. */
    def answersHeadersUntil(branch: Vector[BlockHeader], above: Int = Fork)(done: => Boolean): Int =
      answersHeaders(branch, above)(_ => done)

    /** Answers them until none is asked for, and what was fetched is judged: how many headers were served. */
    def answersHeadersWhileAsked(branch: Vector[BlockHeader], above: Int = Fork): Int =
      answersHeaders(branch, above)(quiet => quiet >= 8 && lock.guardAs("the test")(IO.unit).as(true).unsafeRunSync())

    // `done` is told how many times in a row nothing was asked
    private def answersHeaders(branch: Vector[BlockHeader], above: Int)(done: Int => Boolean): Int =
      var served = 0
      var quiet = 0
      val deadline = System.nanoTime() + 120.seconds.toNanos
      while !done(quiet) do
        if System.nanoTime() > deadline then fail("not reached in time")
        val asked = networkPeerManager.receiveOne(200.millis) match
          case NetworkPeerManagerActor.SendMessageCmd(message, to) =>
            message.underlyingMsg match
              case request: GetBlockHeaders if request.block.isLeft => Some((request, to))
              case _                                                => None
          case _ => None
        quiet = if asked.isEmpty then quiet + 1 else 0
        asked.foreach { (request, to) =>
          val answerTo = peerEventBus.fishForSpecificMessage(5.seconds) {
            case SubscribeCmd(MessageClassifier(codes, _), subscriber) if codes.contains(Codes.BlockHeadersCode) =>
              subscriber
          }
          val from = (request.block.left.toOption.get - above - 1).toInt
          val headers = branch.slice(from, from + request.maxHeaders.toInt)
          served += headers.size
          answerTo ! MessageFromPeer(BlockHeaders(request.requestId, headers), to)
        }
      served

    /** Waits until the archive is held no longer, and checks that it is on the branch with all it had. */
    def followed(own: List[Block], branch: List[Block]): Unit =
      val deadline = System.nanoTime() + 120.seconds.toNanos
      while (node.archiveHolds.get.held.nonEmpty || node.bestHash != branch.last.hash) && System.nanoTime() < deadline
      do Thread.onSpinWait()
      node.archiveHolds.get.held shouldBe None
      node.bestHash shouldBe branch.last.hash
      storages.appStateStorage.getArchiveHold() shouldBe None
      storages.appStateStorage.getStateEscalationLast() shouldBe None
      historyFrom shouldBe Some(BigInt(0))
      // the state of a block of the branch, and of one under the fork, out of the history
      Seq(own(1), branch(3), branch.last).foreach { block =>
        ReadScope.run(
          node.blockchainReader.accountAt(block.header, ReorgBlockhashParitySpec.SenderAddress)
        ) should not be empty
      }

    def head: BigInt = node.blockchainReader.getBestBlockNumber
    def weightOfTheHead: BigInt =
      node.blockchainReader.getChainWeightByHash(node.bestHash).get.totalDifficulty.value
    def historyFrom: Option[BigInt] = storages.appStateStorage.getArchiveStart().map(_.number)
    def stop(): Unit =
      val _ = Await.result(system.terminate(), 30.seconds)

  /** A peer that has `blocks`, consecutive ones, asked through the peers client. */
  private class Serving(
      blocks: Vector[Block],
      peer: => Peer,
      bodiesAsked: AtomicInteger,
      blamed: AtomicReference[Vector[PeerId]],
      withoutBodies: Boolean,
      onlyBodies: Boolean,
      toServe: AtomicInteger
  ) extends AutoPilot:
    private val byHash = blocks.map(block => block.hash.value -> block.body).toMap
    def run(sender: ActorRef, message: Any): AutoPilot =
      message match
        case PeersClient.Request(GetBlockHeaders(id, Left(first), most, _, _), _, _, replyTo) =>
          val headers = blocks.map(_.header).filter(of => of.number.value >= first && of.number.value < first + most)
          replyTo ! PeersClient.Response(peer, BlockHeaders(id, if onlyBodies then Nil else headers))
        case PeersClient.Request(GetBlockBodies(id, hashes), _, _, replyTo) =>
          bodiesAsked.addAndGet(hashes.size)
          val bodies = if withoutBodies then Nil else hashes.flatMap(byHash.get).take(toServe.get)
          if toServe.get != Int.MaxValue then toServe.addAndGet(-bodies.size): Unit
          replyTo ! PeersClient.Response(peer, BlockBodies(id, bodies))
        case PeersClient.BlacklistPeer(of, _) => blamed.updateAndGet(_ :+ of): Unit
        case _                                => ()
      TestActor.KeepRunning

  /** An archive on its own chain that has met the branch with the shipped setting, and was stopped. */
  private class Waiting:
    private val oracle = new kit.Oracle
    val own: List[Block] = oracle.extendCanonical(oracle.genesis, OwnBlocks, difficulty = Weight)
    val branch: List[Block] = oracle.extendSide(own(Fork - 1), BranchBlocks, difficulty = Weight, tag = 0x61)
    val source: EphemDataSource = EphemDataSource()
    // with no branch longer than that followed (T362)
    private val first = new Started(source, Shipped, restart = false, deepBytes = 0)
    try
      own.grouped(100).foreach(first.node.importAll)
      first.head shouldBe BigInt(OwnBlocks)
      first.meetsTheFork()
      first.answersHeadersUntilHeld(branch.map(_.header).toVector)
      val held = first.node.archiveHolds.get.held.get
      (held.branch.number, held.branch.hash) shouldBe ((BigInt(Fork + 1), branch.head.hash.value))
      held.reach shouldBe Some(BigInt(OwnBlocks - Fork))
      held.why should include("sync.max-ready-blocks-queue-size")
      first.head shouldBe BigInt(OwnBlocks)
      first.historyFrom shouldBe Some(BigInt(0))
    finally first.stop()

  "An archive that meets a heavier branch longer than the fetcher holds ready" should
    "wait and name the setting, and follow the branch once it is raised, with nothing cleared" taggedAs (
      UnitTest,
      SyncTest
    ) in {
      val waiting = new Waiting
      import waiting.*
      val second = new Started(source, 2 * (OwnBlocks - Fork), restart = true)
      try
        second.node.archiveHolds.get.held should not be empty
        second.meetsTheFork()
        fishFor(second.fetcher) { case BlockFetcher.InvalidateBlocksFrom(from, _, _) => from } shouldBe
          BigInt(Fork + 1)
        val pick = fishFor(second.fetcher) { case pick: BlockFetcher.StrictPickBlocks => pick }
        (pick.from, pick.atLEastWith) shouldBe ((BigInt(Fork + 1), BigInt(OwnBlocks)))
        (pick.atLEastWith - pick.from + 1) should be <= BigInt(second.node.syncConfig.maxReadyBlocksQueueSize)
        pick.replyTo ! BlockFetcher.PickedBlocks(NonEmptyList.fromListUnsafe(branch))
        second.followed(own, branch)
      finally second.stop()
    }

  it should "fetch the branch with the node's own fetcher once the setting is raised, and follow it" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val waiting = new Waiting
    import waiting.*
    val second = new Started(source, 2 * (OwnBlocks - Fork), restart = true, served = Some(branch.toVector))
    try
      second.node.archiveHolds.get.held should not be empty
      second.meetsTheFork()
      second.followed(own, branch)
    finally second.stop()
  }

  // T362, step 1

  /** An archive (or another node) on its own chain, and the branch that leaves it: nothing refused yet. */
  private class Chains(branchFrom: Int = Fork, branchBlocks: Int = BranchBlocks, own: Int = OwnBlocks):
    private val oracle = new kit.Oracle

    /** The next block of its own chain, as its miner seals one. */
    def mined(on: Block): Block = oracle.extendCanonical(on, 1, difficulty = Weight).head
    val chain: List[Block] = oracle.extendCanonical(oracle.genesis, own, difficulty = Weight)
    val branch: List[Block] = oracle.extendSide(chain(branchFrom - 1), branchBlocks, difficulty = Weight, tag = 0x61)

    /** A branch from the same block as heavy as the chain, in half the blocks. */
    def lowerTie: List[Block] =
      oracle.extendSide(chain(branchFrom - 1), (own - branchFrom) / 2, difficulty = Weight * 2, tag = 0x62)
    val headers: Vector[BlockHeader] = branch.map(_.header).toVector
    val source: EphemDataSource = EphemDataSource()
    val ownBytes: Long = chain.drop(branchFrom).map(Block.size).sum
    def on(started: Started): Started =
      chain.grouped(100).foreach(started.node.importAll)
      started.head shouldBe BigInt(own)
      started

  /** Mordor's first blocks, real ones with their seals ([[PowHeaderFixtures]]), and a node on another chain above the
    * first [[Shared]] of them, a lighter one that its own miner made and no rule was asked about.
    */
  private class OnMordor:
    val Shared = 4
    private val mordorBlocks: Vector[Block] = PowHeaderFixtures.fromGenesis.tail
      .takeWhile(h => h.transactionsRoot.value == BlockHeader.EmptyMpt && h.ommersHash.value == BlockHeader.EmptyOmmers)
      .map(Block(_, BlockBody(Nil, Nil)))
      .toVector
    val real: Vector[Block] = mordorBlocks.drop(Shared)
    private val oracle = new kit.Oracle:
      implicit override lazy val blockchainConfig: BlockchainConfig = PowHeaderFixtures.mordorConfig
      override protected def genesisData: GenesisData = ArchiveDeepReorgSpec.MordorGenesis
    oracle.genesis.hash shouldBe PowHeaderFixtures.fromGenesis.head.hash
    private val shared = mordorBlocks.take(Shared).toList
    shared.foreach { block =>
      oracle.blockExecution
        .executeBlockNoValidation(block)(using oracle.blockchainConfig)
        .map(_._3) shouldBe Right(block.header.stateRoot.value)
      oracle.blockchainWriter.storeBlock(block).commit()
    }
    val own: List[Block] = shared ++ oracle.extendCanonical(shared.last, 12, difficulty = 131072)
    private val source: EphemDataSource = EphemDataSource()

    /** Started again on that chain, with the rules of a proof-of-work node, fetching at most 8 blocks as it meets them.
      */
    def started(
        served: Vector[Block],
        state: StateConfig => StateConfig = ReorgBlockhashParitySpec.archiveOfShortViews
    ): Started =
      val before = new Started(source, readyBlocks = 8, restart = false, onMordor = true)
      try
        before.node.importAll(own): Unit
        before.head shouldBe own.last.number.value
      finally before.stop()
      new Started(
        source,
        8,
        restart = true,
        served = Some(served),
        onlyBodies = true,
        state = state,
        onMordor = true,
        realRules = true
      )

  private def onABlockOf(started: Started, branch: List[Block]): Boolean =
    branch.exists(_.hash == started.node.bestHash)

  "An archive on a proof-of-work chain" should
    "follow a heavier branch longer than the fetcher holds ready, with no restart, no hold and no clear" taggedAs (
      UnitTest,
      SyncTest
    ) in {
      val chains = new Chains
      import chains.*
      val node = on(new Started(source, Shipped, restart = false, served = Some(branch.toVector)))
      try
        node.meetsTheFork()
        node.answersHeadersUntil(headers)(onABlockOf(node, branch))
        // the headers were asked for until they outweighed the head; what is above them comes as on any chain
        node.followed(chain, branch)
        node.givenUp.get shouldBe empty
      finally node.stop()
    }

  it should "follow it where a block is mined on its own chain while the blocks of the branch arrive" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val chains = new Chains
    import chains.*
    val node = on(
      new Started(
        source,
        Shipped,
        restart = false,
        served = Some(branch.toVector),
        onlyBodies = true,
        bodiesAtFirst = 200
      )
    )
    try
      node.meetsTheFork()
      node.answersHeadersUntil(headers)(node.bodiesServed.get <= 0): Unit
      node.importer ! BlockImporter.MinedBlock(mined(chain.last))
      node.answersHeadersUntil(headers)(node.head == BigInt(OwnBlocks + 1)): Unit
      node.bodiesServed.set(Int.MaxValue)
      node.answersHeadersUntil(headers)(onABlockOf(node, branch)): Unit
      node.followed(chain, branch)
      node.givenUp.get shouldBe empty
    finally node.stop()
  }

  it should "wait where the branch takes more than the bytes allowed, not fetch it again, and follow it once they are raised" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val chains = new Chains
    import chains.*
    // this node's own blocks fit, and a part of the branch with them
    val cap = ownBytes + branch.take(200).map(Block.size).sum
    val node = on(
      new Started(source, Shipped, restart = false, served = Some(branch.toVector), onlyBodies = true, deepBytes = cap)
    )
    try
      node.meetsTheFork()
      node.answersHeadersUntilHeld(headers)
      val held = node.node.archiveHolds.get.held.get
      held.why should include("sync.max-deep-branch-bytes")
      held.reach shouldBe Some(BigInt(OwnBlocks - Fork))
      node.head shouldBe BigInt(OwnBlocks)
      node.givenUp.get shouldBe empty
      // it stopped at the bound: at most one answer of the peers above it
      val asked = node.bodiesAsked.get
      asked should be < BranchBlocks
      // met again: its headers are judged, and none of its bodies is asked for
      node.meetsTheFork()
      node.answersHeadersWhileAsked(headers) should be > 0
      node.bodiesAsked.get shouldBe asked
      node.head shouldBe BigInt(OwnBlocks)
    finally node.stop()
    // the hold stands over a restart, and ends by itself once the branch fits
    val raised = new Started(source, Shipped, restart = true, served = Some(branch.toVector), onlyBodies = true)
    try
      raised.node.archiveHolds.get.held should not be empty
      raised.meetsTheFork()
      raised.answersHeadersUntil(headers)(onABlockOf(raised, branch))
      raised.followed(chain, branch)
    finally raised.stop()
  }

  it should "count its own blocks above the fork against the bytes allowed" taggedAs (UnitTest, SyncTest) in {
    val chains = new Chains
    import chains.*
    val node =
      on(
        new Started(
          source,
          Shipped,
          restart = false,
          served = Some(branch.toVector),
          onlyBodies = true,
          deepBytes = ownBytes - 1
        )
      )
    try
      node.meetsTheFork()
      node.answersHeadersUntilHeld(headers)
      node.node.archiveHolds.get.held.get.why should include("sync.max-deep-branch-bytes")
      node.bodiesAsked.get shouldBe 0
      node.head shouldBe BigInt(OwnBlocks)
    finally node.stop()
  }

  it should "wait where the fork is below its records, and ask for no block of the branch" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val chains = new Chains
    import chains.*
    val node = on(
      new Started(
        source,
        Shipped,
        restart = false,
        served = Some(branch.toVector),
        onlyBodies = true,
        state = config => ReorgBlockhashParitySpec.archiveOfShortViews(config).copy(archiveRecordBlocks = 512)
      )
    )
    try
      node.meetsTheFork()
      node.answersHeadersUntilHeld(headers)
      node.node.archiveHolds.get.held.get.reach shouldBe None
      node.bodiesAsked.get shouldBe 0
      node.head shouldBe BigInt(OwnBlocks)
    finally node.stop()
  }

  it should "ask for no block of a branch with a header that is not valid, and blame the peer" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val chains = new Chains
    import chains.*
    val node = on(
      new Started(
        source,
        Shipped,
        restart = false,
        served = Some(branch.toVector),
        onlyBodies = true,
        invalid = Some(branch(300).hash)
      )
    )
    try
      node.meetsTheFork()
      node.answersHeadersUntil(headers)(node.blamed.get.nonEmpty) should be <= BlockImporter.MaxBranchHeadersFetched
      node.answersHeadersWhileAsked(headers) shouldBe 0
      node.blamed.get.distinct shouldBe Vector(PeerId("master"))
      node.bodiesAsked.get shouldBe 0
      node.head shouldBe BigInt(OwnBlocks)
      node.node.archiveHolds.get.held shouldBe None
    finally node.stop()
  }

  it should "wait, after a few tries, where no peer serves the blocks of the branch" taggedAs (UnitTest, SyncTest) in {
    val chains = new Chains
    import chains.*
    val node =
      on(
        new Started(
          source,
          Shipped,
          restart = false,
          served = Some(branch.toVector),
          onlyBodies = true,
          withoutBodies = true
        )
      )
    try
      var met = 0
      while node.node.archiveHolds.get.held.isEmpty do
        met += 1
        met should be <= 20
        // each time it goes on from its head, and meets the branch again
        node.meetsTheFork()
        val until = System.nanoTime() + 3.seconds.toNanos
        node.answersHeadersUntil(headers)(
          node.node.archiveHolds.get.held.nonEmpty || System.nanoTime() > until
        ): Unit
      met should be >= BlockImporter.DeepBranchFetches
      node.node.archiveHolds.get.held.get.why should include("its blocks did not all arrive")
      node.bodiesAsked.get should be > 0
      node.head shouldBe BigInt(OwnBlocks)
    finally node.stop()
  }

  it should "ask for no block of a branch that is not strictly the heavier" taggedAs (UnitTest, SyncTest) in {
    // as heavy as its own: 520 blocks of the same difficulty
    val chains = new Chains(branchBlocks = OwnBlocks - Fork)
    import chains.*
    val node = on(new Started(source, Shipped, restart = false, served = Some(branch.toVector), onlyBodies = true))
    try
      node.meetsTheFork()
      node.answersHeadersWhileAsked(headers) shouldBe headers.size
      node.bodiesAsked.get shouldBe 0
      node.blamed.get shouldBe empty
      node.head shouldBe BigInt(OwnBlocks)
      node.node.archiveHolds.get.held shouldBe None
    finally node.stop()
  }

  // forge F1 (#2497): more headers than are followed are weighed, so that a wait is for a chain known to be the heavier
  it should "wait at a heavier branch that takes more headers than it follows, name that limit, and stay held" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val chains = new Chains
    import chains.*
    val node = on(
      new Started(
        source,
        Shipped,
        restart = false,
        served = Some(branch.toVector),
        onlyBodies = true,
        headerLimits = BlockImporter.BranchHeaderLimits(followed = 400, weighed = 2000)
      )
    )
    try
      node.meetsTheFork()
      node.answersHeadersUntilHeld(headers)
      val held = node.node.archiveHolds.get.held.get
      held.why should include("more than the 400 headers of a branch this node follows")
      held.totalDifficulty.get should be > node.weightOfTheHead
      node.bodiesAsked.get shouldBe 0
      node.head shouldBe BigInt(OwnBlocks)
      // met again at once: one answer says which branch it is, and no more is asked for
      node.meetsTheFork()
      node.answersHeadersWhileAsked(headers) should ((be > 0).and(be <= node.node.syncConfig.blockHeadersPerRequest))
      // the peer that offered it again is not asked a third time, and another is
      node.meetsTheFork()
      node.answersHeadersWhileAsked(headers) shouldBe 0
      node.meetsTheFork(of = "another")
      node.answersHeadersWhileAsked(headers) should be > 0
      node.node.archiveHolds.get.held should not be empty
    finally node.stop()
  }

  it should "wait again at once at a branch that has grown, once its own chain outweighed what it waited for" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val chains = new Chains(branchBlocks = BranchBlocks + 30)
    import chains.*
    val node = on(
      new Started(
        source,
        Shipped,
        restart = false,
        served = Some(branch.toVector),
        onlyBodies = true,
        headerLimits = BlockImporter.BranchHeaderLimits(followed = 400, weighed = 2000)
      )
    )
    try
      node.meetsTheFork()
      node.answersHeadersUntilHeld(headers.take(BranchBlocks))
      // others mine on its chain: it outweighs the headers it was held for, and not the branch
      val more = (1 to 12).foldLeft(Vector(chain.last))((made, _) => made :+ mined(made.last)).tail
      node.node.importAll(more.toList)
      node.node.archiveHolds.get.held shouldBe None
      node.meetsTheFork()
      node.answersHeadersUntilHeld(headers)
      node.node.archiveHolds.get.held.get.totalDifficulty.get should be > node.weightOfTheHead
      node.bodiesAsked.get shouldBe 0
    finally node.stop()
  }

  // forge F3 (#2497): the feed counts by a looser rule than a branch is followed by, and checks seals where it counts
  it should "check no header under the import lock where only the escalation's rule takes the branch" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    // the same difficulty in fewer blocks: the rule takes the lower tip of a tie (B-284)
    val chains = new Chains(branchBlocks = 0)
    val lower = chains.lowerTie
    val checkedUnder = new AtomicReference(Vector.empty[Option[String]])
    val node = chains.on(
      new Started(
        chains.source,
        Shipped,
        restart = false,
        served = Some(lower.toVector),
        onlyBodies = true,
        onHeaderCheck = holder => checkedUnder.updateAndGet(_ :+ holder): Unit
      )
    )
    try
      checkedUnder.set(Vector.empty)
      node.meetsTheFork()
      node.answersHeadersUntilHeld(lower.map(_.header).toVector)
      // each once, and a few of them as they arrived
      checkedUnder.get.size should ((be > lower.size).and(be < 2 * lower.size))
      checkedUnder.get.flatten shouldBe empty
      node.bodiesAsked.get shouldBe 0
    finally node.stop()
  }

  it should "decide nothing by as many headers as it weighs that do not outweigh its head" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val chains = new Chains
    import chains.*
    val node = on(
      new Started(
        source,
        Shipped,
        restart = false,
        served = Some(branch.toVector),
        onlyBodies = true,
        headerLimits = BlockImporter.BranchHeaderLimits(followed = 300, weighed = 400)
      )
    )
    val undecided = RegularSyncMetrics.deepBranchUndecided
    try
      node.meetsTheFork()
      // 520 of its own: 400 of the same difficulty will not outweigh them, and none past the 300 is asked for once
      // that is seen
      node.answersHeadersWhileAsked(headers) should ((be >= 300).and(be < 400))
      RegularSyncMetrics.deepBranchUndecided shouldBe undecided + 1
      node.bodiesAsked.get shouldBe 0
      node.node.archiveHolds.get.held shouldBe None
      node.head shouldBe BigInt(OwnBlocks)
    finally node.stop()
  }

  // forge, herald (#2497): a peer that holds the fetch for nothing does not get it again at once
  it should "not ask a peer again that gave no heavier branch, and ask another" taggedAs (UnitTest, SyncTest) in {
    val chains = new Chains
    import chains.*
    val node = on(new Started(source, Shipped, restart = false, served = Some(branch.toVector), onlyBodies = true))
    try
      node.meetsTheFork()
      // it has no more than these
      node.answersHeadersWhileAsked(headers.take(100)) shouldBe 100
      node.blamed.get shouldBe empty
      node.meetsTheFork()
      node.answersHeadersWhileAsked(headers) shouldBe 0
      node.meetsTheFork(of = "another")
      node.answersHeadersUntil(headers)(onABlockOf(node, branch))
      node.blamed.get shouldBe empty
    finally node.stop()
  }

  // herald (#2497): the resolver does not wait for peers that are passed over, and the importer does not wait for it
  it should "go on with its own chain where every peer to find the common block with is passed over" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val chains = new Chains
    import chains.*
    val node = on(new Started(source, Shipped, restart = false))
    try
      node.meetsNoPeerForTheFork()
      fishFor(node.fetcher) { case BlockFetcher.InvalidateBlocksFrom(from, _, None) => from } shouldBe
        BigInt(OwnBlocks + 1)
      node.importer ! BlockImporter.MinedBlock(mined(chain.last))
      val deadline = System.nanoTime() + 20.seconds.toNanos
      while node.head != BigInt(OwnBlocks + 1) && System.nanoTime() < deadline do Thread.onSpinWait()
      node.head shouldBe BigInt(OwnBlocks + 1)
    finally node.stop()
  }

  // forge F4 (#2497): real headers under the rules a proof-of-work node checks them by
  "An archive on Mordor's genesis" should
    "follow Mordor's own blocks off a lighter chain, their difficulties and seals checked" taggedAs (
      UnitTest,
      SyncTest
    ) in {
      val mordor = new OnMordor
      import mordor.*
      val node = started(real)
      try
        node.meetsTheFork(at = Shared)
        node.answersHeadersUntil(real.map(_.header), above = Shared)(onABlockOf(node, real.toList))
        node.blamed.get shouldBe empty
        node.node.archiveHolds.get.held shouldBe None
        node.givenUp.get shouldBe empty
      finally node.stop()
    }

  for (what, spoil) <- Seq[(String, BlockHeader => BlockHeader)](
      // what follows it stands on it, and has the difficulty the rules give it: only its seal is wrong
      "a seal no one mined" -> (header => header.copy(nonce = ByteString(Array.fill[Byte](8)(1)))),
      "a difficulty the rules do not give it" -> (header =>
        header.copy(difficulty = Difficulty(header.difficulty.value * 1000))
      )
    )
  do
    it should s"ask for no block of a branch with $what, and blame the peer" taggedAs (UnitTest, SyncTest) in {
      val mordor = new OnMordor
      import mordor.*
      val spoiled = real.map(_.header).take(100).foldLeft(Vector.empty[BlockHeader]) { (made, header) =>
        val on = made.lastOption.fold(header)(parent => header.copy(parentHash = parent.hash))
        made :+ (if made.size == 40 then spoil(on) else on)
      }
      val node = started(real)
      try
        node.meetsTheFork(at = Shared)
        node.answersHeadersUntil(spoiled, above = Shared)(node.blamed.get.nonEmpty): Unit
        node.answersHeadersWhileAsked(spoiled, above = Shared) shouldBe 0
        node.bodiesAsked.get shouldBe 0
        node.head shouldBe mordor.own.last.number.value
        node.node.archiveHolds.get.held shouldBe None
      finally node.stop()
    }

  // forge, herald (#2497): as anywhere else, where the fork is below the records and nothing of it is followed
  it should "blame the peer for headers no one mined, at the first of them, also where the fork is below its records" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    for (what, spoil) <- Seq[(String, BlockHeader => BlockHeader)](
        "a seal no one mined" -> (header => header.copy(nonce = ByteString(Array.fill[Byte](8)(1)))),
        "a difficulty the rules do not give it" -> (header =>
          header.copy(difficulty = Difficulty(header.difficulty.value * 1000))
        )
      )
    do
      withClue(s"$what: ") {
        val mordor = new OnMordor
        import mordor.*
        // every one of them, so the first is enough
        val madeUp = real.map(_.header).take(100).foldLeft(Vector.empty[BlockHeader]) { (made, header) =>
          made :+ spoil(made.lastOption.fold(header)(parent => header.copy(parentHash = parent.hash)))
        }
        // the head may be moved back 2 blocks, and the fork is 12 below it
        val node = started(
          real,
          state = config =>
            ReorgBlockhashParitySpec.archiveOfShortViews(config).copy(reorgMaxDepth = StateConfig.ReorgDepth.Fixed(2))
        )
        try
          node.node.blockchainWriter
            .refusalOfMoveBackTo(mordor.own(Shared - 1).header, node.node.blockchainReader) should not be empty
          node.meetsTheFork(at = Shared)
          node.answersHeadersUntil(madeUp, above = Shared)(node.blamed.get.nonEmpty): Unit
          node.answersHeadersWhileAsked(madeUp, above = Shared) shouldBe 0
          node.blamed.get shouldBe Vector(PeerId("master"))
          node.bodiesAsked.get shouldBe 0
          node.node.archiveHolds.get.held shouldBe None
        finally node.stop()
      }
  }

  // herald H1 (#2497): the fetch of a branch no one picks ends, all its blocks there or not
  "The fetch of a deep branch" should "end where all its blocks are here and none asks for them" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val chains = new Chains(own = 30, branchBlocks = 40)
    import chains.*
    val node = on(
      new Started(
        source,
        Shipped,
        restart = false,
        served = Some(branch.toVector),
        onlyBodies = true,
        answerWithin = 200.millis
      )
    )
    try
      given ActorSystem = node.system
      val asks = TestProbe()
      // what the fetcher is told before its start is dropped
      node.awaitStart()
      node.fetcherRef ! BlockFetcher.FetchBranch(
        NonEmptyList.fromListUnsafe(headers.toList),
        SyncConfig.DefaultMaxDeepBranchBytes,
        asks.ref.toTyped
      )
      asks.expectMsg(
        20.seconds,
        BlockFetcher.BranchFetchEnded(headers.last.hash, BlockFetcher.BranchFetchEnded.Why.Stalled)
      )
      node.bodiesAsked.get should be >= branch.size
    finally node.stop()
  }

  // the same change applies to the other modes: the fork is within their records, and only the length was in the way
  "A basic node" should "follow such a branch that leaves its chain within its records, and clear nothing" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val chains = new Chains(own = 30)
    import chains.*
    val node = on(
      new Started(source, Shipped, restart = false, served = Some(branch.toVector), onlyBodies = true, state = identity)
    )
    try
      node.node.archiveHolds shouldBe None
      // the branch not taken that became the heavier: its tip is what is beyond the fetch
      node.meetsTheFork(tip = Some(branch.last.number.value))
      node.answersHeadersUntil(headers)(onABlockOf(node, branch))
      node.givenUp.get shouldBe empty
    finally node.stop()
  }

  it should "give its state up, as before, where the branch takes more than the bytes allowed" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val chains = new Chains(own = 30)
    import chains.*
    val node = on(
      new Started(
        source,
        Shipped,
        restart = false,
        served = Some(branch.toVector),
        onlyBodies = true,
        deepBytes = 1,
        state = identity
      )
    )
    try
      node.meetsTheFork(tip = Some(branch.last.number.value))
      node.answersHeadersUntil(headers)(node.givenUp.get.nonEmpty)
      node.bodiesAsked.get shouldBe 0
      node.head shouldBe BigInt(30)
    finally node.stop()
  }

  it should "stay on its chain, as before, where the branch does not outweigh it by the headers it follows" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val chains = new Chains(own = 500, branchBlocks = 520)
    import chains.*
    val node = on(
      new Started(
        source,
        Shipped,
        restart = false,
        served = Some(branch.toVector),
        onlyBodies = true,
        state = identity,
        headerLimits = BlockImporter.BranchHeaderLimits(followed = 400, weighed = 2000)
      )
    )
    try
      node.meetsTheFork(tip = Some(branch.last.number.value))
      node.answersHeadersWhileAsked(headers) shouldBe 400
      node.bodiesAsked.get shouldBe 0
      node.givenUp.get shouldBe empty
      node.head shouldBe BigInt(500)
    finally node.stop()
  }

  "A node that follows a consensus layer" should "ask for no block of such a branch, as before" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val chains = new Chains
    import chains.*
    val node = on(
      new Started(
        source,
        Shipped,
        restart = false,
        served = Some(branch.toVector),
        onlyBodies = true,
        followsConsensusLayer = true
      )
    )
    try
      node.meetsTheFork()
      node.answersHeadersUntilHeld(headers)
      node.node.archiveHolds.get.held.get.why should include("never fetched whole")
      node.bodiesAsked.get shouldBe 0
      node.head shouldBe BigInt(OwnBlocks)
    finally node.stop()
  }

  // every header is valid but the one named
  private class HeaderRejected(rejected: Option[BlockHash], onCheck: () => Unit) extends MockValidatorsAlwaysSucceed:
    override val blockHeaderValidator: BlockHeaderValidator = new BlockHeaderValidator:
      override def validate(header: BlockHeader, getBlockHeaderByHash: GetBlockHeaderByHash)(implicit
          blockchainConfig: BlockchainConfig
      ): Either[BlockHeaderError, BlockHeaderValid] = validateHeaderOnly(header)
      override def validateHeaderOnly(header: BlockHeader)(implicit
          blockchainConfig: BlockchainConfig
      ): Either[BlockHeaderError, BlockHeaderValid] =
        onCheck()
        if rejected.contains(header.hash) then Left(HeaderPoWError) else Right(BlockHeaderValid)

  private def fishFor[A](probe: TestProbe)(what: PartialFunction[Any, A]): A =
    probe.fishForSpecificMessage(30.seconds)(what)

object ArchiveDeepReorgSpec:
  /** `mordor-genesis.json`. */
  private val MordorGenesis: GenesisData = GenesisData(
    nonce = ByteString(new Array[Byte](8)),
    mixHash = Some(ByteString(new Array[Byte](32))),
    difficulty = "0x20000",
    extraData = ByteString("phoenix chicken absurd banana"),
    gasLimit = "0x2fefd8",
    coinbase = ByteString(new Array[Byte](20)),
    timestamp = "0x5d9676db",
    alloc = Map.empty
  )
