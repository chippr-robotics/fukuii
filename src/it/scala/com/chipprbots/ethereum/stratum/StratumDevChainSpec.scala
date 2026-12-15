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
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.jsonrpc.NewBlockImported
import com.chipprbots.ethereum.jsonrpc.PoWPendingSource
import com.chipprbots.ethereum.jsonrpc.SyncingProbe
import com.chipprbots.ethereum.stratum.job.*
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.stratum.share.ShareValidator
import com.chipprbots.ethereum.stratum.share.VerificationMode
import com.chipprbots.ethereum.stratum.share.Verified
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S5 (T055, Q2): both dialects on one port of a Mordor dev chain. A scripted EthereumStratum/1.0.0 client
  * ([[Es1TestClient]]) and an EthProxy client, each with its own login, each find a block, and each block pays its
  * finder's login. The ES1 shares go through the same validator (counted `dialect="es1"`), the same abuse policy and
  * the same worker statistics as EthProxy's.
  *
  * What is not real, as in [[SoloTwoMinersSpec]]: the Ethash seal. The chain's seal rule is mocked
  * (`Protocol.MockedPow`) and the validator's hashimoto is a stub that gives a block for any nonce ending in
  * `0x000b10c5` (an ES1 full nonce starts with the session's extranonce, so the stub keys on the low bytes the miner
  * chooses) and a result no share target meets for any other; its mix digest is `Mix`. ES1 sends no mix digest, so the
  * block it seals carries the stub's. Everything else (templates, coinbases, the validator's checks, import, the
  * extranonce, the dialect detection on one port) is the node's code.
  */
// scalastyle:off magic.number
class StratumDevChainSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers with BeforeAndAfterAll:
  import StratumTestChain.*

  implicit private val runtime: IORuntime = IORuntime.global
  private given Materializer = Materializer(system)
  override given patienceConfig: PatienceConfig = PatienceConfig(30.seconds, 50.millis)

  private val Mix = ByteString(Hex.decode("22" * 32))
  private val BlockNonce = ByteString(Hex.decode("00000000000b10c5"))
  private val One = ByteString(new Array[Byte](31) :+ 1.toByte)

  private val ethProxyMiner = new InetSocketAddress("192.0.2.21", 40011)
  private val es1Miner = new InetSocketAddress("198.51.100.22", 40012)
  private val ethProxyLogin = SoloA
  private val es1Login = SoloB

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
      // the stub hashimoto: a block for a nonce whose low four bytes are BlockNonce's, low difficulty for any other
      pow = (_, nonce) =>
        Verified(
          EthashProofOfWork(
            Mix,
            if nonce.takeRight(4) == BlockNonce.takeRight(4) then One else ByteString(Array.fill[Byte](32)(-1))
          ),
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

  private val extranonces = new ExtranonceAllocator(2)

  private val deps = StratumConnection.Deps(
    // one listener, both dialects
    Session.Settings(Set(Dialect.EthProxy, Dialect.Es1), BigInt(4000000000L), maxLineBytes = 4096, malformedLimit = 5),
    2.minutes,
    jobs,
    (job, nonce, mix, difficulty, dialect) => validator.submitJudged(job, nonce, mix, difficulty, dialect.label),
    abuse = abuse,
    stats = stats,
    extranonces = extranonces,
    nanoTime = () => nanoClock.get()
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

  "Both dialects on one port" should "pay each block to its finder's login, an ES1 miner's and an EthProxy miner's" taggedAs (
    IntegrationTest,
    ConsensusTest
  ) in {
    val es1Before = StratumMetrics.shareCount("accepted", "es1")
    val es1LowBefore = StratumMetrics.shareCount("low_difficulty", "es1")
    val ethProxyBefore = StratumMetrics.shareCount("accepted", "ethproxy")

    val ethProxy = new Client(ethProxyMiner)
    ethProxy.login(ethProxyLogin, "rigA")

    val es1 = new Es1TestClient(Es1TestClient.streamTransport(StratumConnection.flow(deps, es1Miner)))
    val extranonce = es1.subscribe()
    extranonce.length shouldBe 2
    extranonces.inUse shouldBe 1
    es1.extranonceSubscribe() shouldBe true
    es1.authorize(s"${es1Login.toString}.cpu1", "x") \ "result" shouldBe JBool(true)
    val first = es1.nextJob()
    first.clean shouldBe true
    // set_difficulty came first: the job carries the share target the miner derived from it
    es1.difficulty shouldBe defined
    first.shareTarget should be > BigInt(0)
    first.extranonce shouldBe extranonce
    // each login has its own template: the ES1 job is not the EthProxy one
    s"0x${Hex.toHexString(first.headerHash.toArray)}" should not be ethProxy.latestSealHash

    // a share below the target: low difficulty (23), in the ES1 form, counted under es1
    val low = es1.submit("cpu1", first, first.minerNonce(1L))
    (low \ "error")(0) shouldBe JInt(23)

    // the ES1 miner finds the block on the parent: it pays the ES1 login
    val winning = first.minerNonce(BigInt(1, BlockNonce.toArray).toLong)
    first.fullNonce(winning).takeRight(4) shouldBe BlockNonce.takeRight(4)
    es1.submit("cpu1", first, winning) \ "result" shouldBe JBool(true)
    eventually(imported.get(es1Login) shouldBe defined)
    imported(es1Login) shouldBe a[BlockImportedToTop]
    val firstBlock = chain.blockchainReader.getBestBlock.getOrElse(fail("no best block"))
    firstBlock.header.number.value shouldBe parent.number.value + 1
    Address(firstBlock.header.beneficiary) shouldBe es1Login
    // the nonce sealed is the extranonce, high-order, then the miner's part; the mix digest is the recomputed one
    firstBlock.header.nonce shouldBe first.fullNonce(winning)
    firstBlock.header.nonce.take(2) shouldBe extranonce
    firstBlock.header.mixHash.value shouldBe Mix

    // the new head reaches both: a clean notify for ES1, a push for EthProxy
    val onFirstEs1 = es1.nextJob()
    onFirstEs1.clean shouldBe true
    val onFirstEthProxy = ethProxy.nextPush()

    // the EthProxy miner finds the next block: it pays the EthProxy login
    ethProxy.submit(BlockNonce, onFirstEthProxy, Mix) \ "result" shouldBe JBool(true)
    eventually(imported.get(ethProxyLogin) shouldBe defined)
    imported(ethProxyLogin) shouldBe a[BlockImportedToTop]
    val secondBlock = chain.blockchainReader.getBestBlock.getOrElse(fail("no best block"))
    secondBlock.header.parentHash shouldBe firstBlock.hash
    Address(secondBlock.header.beneficiary) shouldBe ethProxyLogin
    // the ES1 miner is still connected, and gets the job on the EthProxy miner's block
    es1.nextJob().clean shouldBe true
    Seq(firstBlock, secondBlock).map(b => Address(b.header.beneficiary)) should not contain Etherbase

    // the validator counted each share under its own dialect
    StratumMetrics.shareCount("accepted", "es1") shouldBe es1Before + 1
    StratumMetrics.shareCount("low_difficulty", "es1") shouldBe es1LowBefore + 1
    StratumMetrics.shareCount("accepted", "ethproxy") shouldBe ethProxyBefore + 1
    // the worker statistics saw both workers; nobody was struck
    val byLogin = stats.snapshot.map(w => w.login -> w).toMap
    byLogin(es1Login).worker shouldBe "cpu1"
    byLogin(es1Login).accepted shouldBe 1
    byLogin(es1Login).invalid shouldBe 1
    byLogin(ethProxyLogin).accepted shouldBe 1
    abuse.bannedIp(es1Miner.getAddress) shouldBe None
    abuse.throttled(es1Miner.getAddress) shouldBe false

    // the ES1 connection ends: its extranonce goes back
    es1.close()
    eventually(extranonces.inUse shouldBe 0)
  }
