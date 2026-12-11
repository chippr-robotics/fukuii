package com.chipprbots.ethereum.stratum

import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.stream.BoundedSourceQueue
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Keep
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.scaladsl.SinkQueueWithCancel
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.unsafe.IORuntime

import scala.collection.concurrent.TrieMap
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.parse
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.regular.BlockImportResult
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImportedToTop
import com.chipprbots.ethereum.consensus.pow.EthashUtils.EthashProofOfWork
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.jsonrpc.NewBlockImported
import com.chipprbots.ethereum.jsonrpc.PoWPendingSource
import com.chipprbots.ethereum.jsonrpc.SyncingProbe
import com.chipprbots.ethereum.stratum.events.*
import com.chipprbots.ethereum.stratum.job.*
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.stratum.share.ShareValidator
import com.chipprbots.ethereum.stratum.share.VerificationMode
import com.chipprbots.ethereum.stratum.share.Verified
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S6 (T059, Q4, FR-019): solo mining for outside miners, end to end on a Mordor dev chain.
  *
  * Two EthProxy sessions with different logins each find a block, and each block's coinbase is its finder's login,
  * never the other's or the node's etherbase. The jobs come from the node's own template path (the JobManager's
  * [[GeneratorTemplateSource]], `PoWBlockGenerator.generateBlockAt`, per (head, login)), solutions are judged by the
  * [[ShareValidator]] and the found blocks imported through block import (`ConsensusAdapter.evaluateBranchBlock`). A
  * third client sends invalid work: it is throttled, disconnected and then banned while the first two keep mining.
  *
  * What is not real: the Ethash seal. No test can find a real seal for a fresh header, so the chain's seal rule is
  * mocked (`Protocol.MockedPow`, as [[StratumTestChain]] sets it) and the validator's hashimoto is a stub that gives a
  * block for the nonce `BlockNonce` with mix digest `Mix`. Everything else (templates, coinbases, the validator's
  * checks, import, the abuse policy) is the node's code. The three clients come from distinct documentation addresses
  * (RFC 5737), as they would over the network, so that the abuser's ban is not the miners'.
  */
// scalastyle:off magic.number
class SoloTwoMinersSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers with BeforeAndAfterAll:
  import StratumTestChain.*

  implicit private val runtime: IORuntime = IORuntime.global
  private given Materializer = Materializer(system)
  override given patienceConfig: PatienceConfig = PatienceConfig(30.seconds, 50.millis)

  private val Mix = ByteString(Hex.decode("22" * 32))
  private val BlockNonce = ByteString(Hex.decode("00000000000b10c5"))
  private val One = ByteString(new Array[Byte](31) :+ 1.toByte)

  private val minerA = new InetSocketAddress("192.0.2.11", 40001)
  private val minerB = new InetSocketAddress("198.51.100.12", 40002)
  private val abuser = new InetSocketAddress("192.0.2.66", 40003)
  private val loginA = SoloA
  private val loginB = SoloB
  private val loginAbuser = Address("0x0000000000000000000000000000000000000bad")

  private val verification = Executors.newFixedThreadPool(2)
  override protected def afterAll(): Unit =
    verification.shutdownNow(): Unit
    super.afterAll()

  private val chain = new StratumTestChain
  private val parent = chain.saveParent()
  private val topic = testKit.spawn(Topic[NewBlockImported](s"stratum-solo-${java.util.UUID.randomUUID()}"))
  private val imported = TrieMap.empty[Address, BlockImportResult]

  private val jobs: ActorRef[JobManager.Command] =
    val sibling = TemplateSource.siblingGenerator(chain.nodeGenerator).fold(fail(_), identity)
    def source(buildContext: ExecutionContext): TemplateSource = new GeneratorTemplateSource(
      chain.blockchainReader,
      sibling,
      SyncingProbe.Never,
      testKit.spawn(pool(Nil)),
      5.seconds,
      testKit.spawn(noOmmers),
      5.seconds,
      system.scheduler,
      buildContext,
      chain.blockchainConfig
    )
    testKit.spawn(
      JobManager(
        JobManager.Settings(
          staleThreshold = chain.miningConfig.staleThreshold,
          recommitInterval = PoWPendingSource.recommitIntervalOf(chain.miningConfig.recommitInterval),
          ecip1099BlockNumber = chain.blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong,
          config = JobManagerConfig.Defaults
        ),
        source,
        () => Some(Etherbase),
        topic,
        None,
        () => Some(chain.blockchainReader.getBestBlockNumber),
        () => chain.blockchainReader.getBestBlock,
        new AtomicLong(0L),
        runtime
      )
    )

  // the found block goes to import, then the importer's head event to the JobManager, as the node's does
  private def importFound(block: Block): Unit =
    val result = chain.importBlock(block)
    imported.update(Address(block.header.beneficiary), result)
    chain.clock.now = chain.clock.now + BlockTime
    topic ! Topic.Publish(NewBlockImported(block, head = true))

  private val validator =
    given ExecutionContext = system.executionContext
    given Timeout = Timeout(10.seconds)
    new ShareValidator(
      lookup = id => jobs.ask[JobManager.LookupResult](JobManager.Lookup(id, _)),
      // the stub hashimoto: a block for BlockNonce, low difficulty for any other nonce; the mix digest is Mix
      pow = (_, nonce) =>
        Verified(
          EthashProofOfWork(Mix, if nonce == BlockNonce then One else ByteString(Array.fill[Byte](32)(-1))),
          VerificationMode.Light
        ),
      sealCheck = header =>
        chain.validators.blockHeaderValidator
          .validateHeaderOnly(header)(using chain.blockchainConfig)
          .left
          .map(_.toString)
          .map(_ => ()),
      submitBlock = importFound,
      isKnown = hash => chain.blockchainReader.getBlockHeaderByHash(hash).isDefined,
      currentWorkNumber = () => chain.blockchainReader.getBestBlockNumber + 1,
      staleThreshold = chain.miningConfig.staleThreshold,
      verification = verification
    )

  // the session clock: advanced past a throttled session's submit interval, never slept
  private val nanoClock = new AtomicLong(1_000_000_000L)
  private val abuse = new AbusePolicy(AbuseSettings(checkAfterShares = 4, invalidRatio = 0.3))
  private val stats = new WorkerStats(1.hour)

  // S7: the sessions' events, into an outbox (in memory here) and its found-block tracker, as the node wires them
  private val outbox = EventOutbox
    .open(EphemDataSource(), "c0ffee", chain.blockchainConfig.chainId.value, OutboxSettings(1_000_000L, 7.days))
    .fold(fail(_), identity)
  private val tracker = new FoundBlockTracker(
    (body, found) => outbox.appendDurable(body, found),
    new FoundBlockTracker.Chain:
      def canonicalHash(height: BigInt): Option[ByteString] =
        chain.blockchainReader.getCanonicalHashByNumber(height).map(_.value)
      def ommersOf(hash: ByteString) = Nil
    ,
    128
  )

  private val deps = StratumConnection.Deps(
    Session.Settings(
      Set(Dialect.EthProxy),
      BigInt(4000000000L),
      maxLineBytes = 4096,
      malformedLimit = 5,
      // six invalid submits in a row close a session (a strike); the ratio strikes once a window only
      invalidShareLimit = 6
    ),
    2.minutes,
    jobs,
    (job, nonce, mix, difficulty, dialect) => validator.submitJudged(job, nonce, mix, difficulty, dialect.label),
    abuse = abuse,
    stats = stats,
    nanoTime = () => nanoClock.get(),
    events = new OutboxEventSink(outbox, tracker, includeRemoteAddr = false)
  )

  /** One client connection from `remote`: lines in, lines out. */
  private class Client(remote: InetSocketAddress):
    private val queues: (BoundedSourceQueue[ByteString], SinkQueueWithCancel[ByteString]) =
      Source
        .queue[ByteString](64)
        .via(StratumConnection.flow(deps, remote))
        .toMat(Sink.queue[ByteString]())(Keep.both)
        .run()
    private var nextId = 1

    def send(method: String, params: String): Int =
      nextId += 1
      queues._1.offer(
        ByteString(s"""{"id":$nextId,"jsonrpc":"2.0","method":"$method","params":[$params]}""" + "\n")
      ): Unit
      nextId

    /** The next line, or None where the server closed the connection. */
    def next(): Option[JValue] = queues._2.pull().futureValue.map(b => parse(b.utf8String))

    // the pushes read and not yet taken by nextPush, oldest first
    private val pushes = scala.collection.mutable.Queue.empty[JValue]
    var latest: Option[JValue] = None

    /** The answer to request `id`; the pushes read before it are kept for [[nextPush]]. */
    def answer(id: Int): JValue =
      Iterator
        .continually(next().getOrElse(fail(s"closed before the answer to $id")))
        .map { line =>
          if (line \ "id") == JInt(0) then
            pushes.enqueue(line)
            latest = Some(line)
          line
        }
        .find(_ \ "id" == JInt(id))
        .get

    /** The next pushed job's seal hash. */
    def nextPush(): String =
      val push =
        if pushes.nonEmpty then pushes.dequeue()
        else Iterator.continually(next().getOrElse(fail("closed before a push"))).find(_ \ "id" == JInt(0)).get
      latest = Some(push)
      sealHash(push)

    def latestSealHash: String = sealHash(latest.getOrElse(fail("no work yet")))

    def login(address: Address, worker: String): Unit =
      val id = send("eth_submitLogin", s""""${address.toString}.$worker"""")
      answer(id) \ "result" shouldBe JBool(true)
      nextPush(): Unit

    def submit(nonce: ByteString, sealHash: String, mix: ByteString): JValue =
      answer(send("eth_submitWork", s""""${hex(nonce)}","$sealHash","${hex(mix)}""""))

    /** The connection was closed by the server, once any lines before the close are read. */
    def closed(): Unit = Iterator.continually(next()).find(_.isEmpty) shouldBe Some(None)

  private def sealHash(push: JValue): String = push \ "result" match
    case JArray(JString(hash) :: _) => hash
    case other                      => fail(s"no work: $other")

  private def hex(bytes: ByteString): String = "0x" + Hex.toHexString(bytes.toArray)

  private def nonce(i: Int): ByteString = ByteString(BigInt(1000 + i).toByteArray.reverse.padTo(8, 0.toByte).reverse)

  "Solo mining for outside miners" should "pay each block to its finder's login while an abusive client is banned" taggedAs (
    IntegrationTest,
    ConsensusTest
  ) in {
    val clientA = new Client(minerA)
    val clientB = new Client(minerB)
    clientA.login(loginA, "rigA")
    clientB.login(loginB, "rigB")
    // each login has its own template (R-03): the seal hashes differ, since the coinbase is in the header
    clientA.latestSealHash should not be clientB.latestSealHash

    // A finds the block on the parent: it pays A
    clientA.submit(BlockNonce, clientA.latestSealHash, Mix) \ "result" shouldBe JBool(true)
    eventually(imported.get(loginA) shouldBe defined)
    imported(loginA) shouldBe a[BlockImportedToTop]
    val first = chain.blockchainReader.getBestBlock.getOrElse(fail("no best block"))
    first.header.number.value shouldBe parent.number.value + 1
    Address(first.header.beneficiary) shouldBe loginA

    // the new head: each miner gets a job on it, for its own login
    val onFirstA = clientA.nextPush()
    val onFirstB = clientB.nextPush()
    onFirstA should not be onFirstB

    // the abuser: invalid work (a wrong mix digest) from 192.0.2.66, judged in fours (check-after-shares = 4)
    val bad = ByteString(Hex.decode("33" * 32))
    val actionsBefore = AbuseAction.values.map(x => x -> StratumMetrics.abuseActionCount(x)).toMap
    val c1 = new Client(abuser)
    c1.login(loginAbuser, "x")
    def invalid(client: Client, i: Int): Unit =
      nanoClock.addAndGet(2.seconds.toNanos)
      (client.submit(nonce(i), client.latestSealHash, bad) \ "error" \ "code") shouldBe JInt(23)
    // strike 1 (four of four invalid): throttled, its submits capped at one a second (the clock moves 2 s a submit)
    (1 to 4).foreach(invalid(c1, _))
    abuse.throttled(abuser.getAddress) shouldBe true
    invalid(c1, 5)
    // a throttled session submitting faster than its cap is answered busy, unverified
    (c1.submit(nonce(6), c1.latestSealHash, bad) \ "error" \ "code") shouldBe JInt(26)
    // strike 2 (six invalid in a row, invalid-share-limit; the busy one is not invalid): disconnected
    invalid(c1, 7)
    c1.closed()
    // it comes back (the server's accept would let it in: not banned yet), and strike 3 bans it; its ratio is over
    // again on the way, but the ratio strikes once a window
    abuse.bannedIp(abuser.getAddress) shouldBe None
    val c2 = new Client(abuser)
    c2.login(loginAbuser, "x")
    (8 to 13).foreach(invalid(c2, _))
    c2.closed()
    abuse.bannedIp(abuser.getAddress).map(_.key) shouldBe Some(BanKey.Ip(abuser.getAddress))
    StratumMetrics.abuseActionCount(AbuseAction.Ban) shouldBe actionsBefore(AbuseAction.Ban) + 1
    StratumMetrics.abuseActionCount(AbuseAction.Disconnect) shouldBe actionsBefore(AbuseAction.Disconnect) + 1
    // only the address is banned, never the login (anyone may type an address)
    abuse.banCount("login") shouldBe 0
    abuse.bannedIp(minerA.getAddress) shouldBe None
    abuse.bannedIp(minerB.getAddress) shouldBe None

    // the miners kept mining: B finds the block on A's, and it pays B
    clientB.submit(BlockNonce, onFirstB, Mix) \ "result" shouldBe JBool(true)
    eventually(imported.get(loginB) shouldBe defined)
    imported(loginB) shouldBe a[BlockImportedToTop]
    val second = chain.blockchainReader.getBestBlock.getOrElse(fail("no best block"))
    second.header.parentHash shouldBe first.hash
    Address(second.header.beneficiary) shouldBe loginB
    // A is still connected, and gets the job on B's block
    clientA.nextPush() should not be onFirstA
    // no block paid the node's etherbase
    Seq(first, second).map(block => Address(block.header.beneficiary)) should not contain Etherbase

    // the worker statistics saw each miner's block and the abuser's invalid work
    val byLogin = stats.snapshot.map(w => w.login -> w).toMap
    byLogin(loginA).accepted shouldBe 1
    byLogin(loginB).accepted shouldBe 1
    byLogin(loginAbuser).invalid shouldBe 12

    // the event stream (S7) told the same story: the sessions, the shares, one block.found per block imported with
    // the hash import made canonical, and its status once the next block is on it
    tracker.onHead(second.header.number.value)
    def events: Vector[PoolEventBody] =
      outbox
        .read(1L, 1000)
        .fold(e => fail(e.toString), _.events)
        .map(e => PoolEventCodec.decode(e.json).fold(fail(_), _.body))
    eventually {
      events.collect { case f: PoolEventBody.BlockFound =>
        (f.blockHash, f.height, f.login, f.coinbase)
      } shouldBe Vector(
        (first.hash.value, first.header.number.value, loginA, loginA),
        (second.hash.value, second.header.number.value, loginB, loginB)
      )
      events.collect { case s: PoolEventBody.BlockStatus => (s.blockHash, s.status, s.depth) } shouldBe
        Vector((first.hash.value, BlockState.Canonical, 1L))
      events.collect { case o: PoolEventBody.SessionOpened => o.login } shouldBe
        Vector(loginA, loginB, loginAbuser, loginAbuser)
      events.collect { case a: PoolEventBody.ShareAccepted => (a.login, a.blockCandidate) } shouldBe
        Vector((loginA, true), (loginB, true))
      events.collect {
        case r: PoolEventBody.ShareRejected if r.reason == RejectReason.Invalid => r.login
      }.size shouldBe 12
      events.collect { case c: PoolEventBody.SessionClosed => c.reason } shouldBe
        Vector(CloseReason.Abuse, CloseReason.Abuse)
    }
    outbox.close()
  }
