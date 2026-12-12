package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.defaultByteArraySerializable
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.FrameEvaluation.Job
import com.chipprbots.ethereum.transactions.FrameEvaluation.Verdict
import com.chipprbots.ethereum.transactions.FrameTestTxs.*
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig

/** B-858 slices S1 and S2: the evaluation job simulates a validation prefix that runs code once its claims hold, on the
  * evaluator's own thread, over the job's head, inside a read scope of that thread (EIP-8141 @ 2a8d5a46 "Mempool",
  * "Acceptance Algorithm" steps 5 to 7).
  *
  * Peers stay closed in this slice: the pool refuses a peer's prefix that runs code at intake, before any job is made,
  * so no job the pool makes reaches the simulation. These specs reach it by calling the evaluator directly
  * ([[FrameClaimEvaluator.onExecutor]] with [[FrameClaimEvaluator.simulation]] over a real [[FramePrefixSimulator]]),
  * with a job built here.
  */
class FrameEvaluationSimulationSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll:

  private val sepolia: BlockchainConfig =
    BlockchainConfig.fromRawConfig(ConfigFactory.load().getConfig("fukuii.blockchains.sepolia"))
  private val amsterdamTs: Long = sepolia.forkTimestamps.amsterdamTimestamp.getOrElse(fail("no amsterdam-timestamp"))
  private given bogota: BlockchainConfig =
    sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(amsterdamTs + 1_000)))
  private val chainId: BigInt = sepolia.chainId.value

  private val Approve = "60035f5faa"
  private val Wallet = Address(Hex.decode("00000000000000000000000000000000000a11e7"))
  private val Rich = BigInt(10).pow(24)

  private def code(hex: String) = ByteString(Hex.decode(hex))
  private def keyOf(label: String) = crypto.keyPairFromPrvKey(crypto.kec256(label.getBytes))

  /** The pool's own executor, one thread, as the node makes it: its threads are `fukuii-frame-evaluation-N`. */
  private val executor = FrameClaimEvaluator.newExecutor(1)
  private val ec = ExecutionContext.fromExecutorService(executor)
  override def afterAll(): Unit = executor.shutdownNow()

  /** The chain: one block at the Bogotá head, whose state holds the wallet with `walletCode` and a funded key holder.
    * `scratch` sees each scratch read the simulation makes: whether a read scope is open on the reading thread, and may
    * throw instead.
    */
  private class Chain(walletCode: String, scratch: () => Unit = () => ()):
    private val stateStorage = StateStorage.createTestStateStorage(EphemDataSource())._1
    private val codeStorage = new EvmCodeStorage(EphemDataSource())
    val holder: AsymmetricCipherKeyPair = keyOf("fukuii B-858 key holder")
    val walletAccount: Account =
      Account(balance = UInt256(Rich), codeHash = CodeHash(ByteString(crypto.kec256(Hex.decode(walletCode)))))
    codeStorage.put(walletAccount.codeHash.value, code(walletCode)).commit()
    private val accounts = Map(Wallet -> walletAccount, Address(holder) -> Account(balance = UInt256(Rich)))
    private val root = accounts
      .foldLeft(
        MerklePatriciaTrie[Array[Byte], Account](stateStorage.getBackingStorage(0))(using
          defaultByteArraySerializable,
          Account.accountSerializer
        )
      ) { case (trie, (address, account)) => trie.put(crypto.kec256(address.toArray), account) }
      .getRootHash
    val head: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(9_000_000),
      unixTimestamp = Timestamp(amsterdamTs + 1_012),
      gasLimit = GasAmount(60_000_000),
      stateRoot = TrieRoot(ByteString(root)),
      extraFields = HefPostOlympia(Gwei)
    )
    val reader: BlockchainReader = new BlockchainReader(null, null, null, stateStorage, null, null, null, null):
      override def getBestBlockHeader: Option[BlockHeader] = Some(head)
      override def scratchStateAt(header: BlockHeader): MptStorage =
        scratch()
        super.scratchStateAt(header)
    val simulator = new FramePrefixSimulator(reader, codeStorage)

    /** A job for `tx`, at the head, its sender's account as the pool would have read it. */
    def job(tx: FrameTransaction): Job =
      Job(
        SignedTransactionWithSender(SignedTransaction(tx), tx.sender),
        tx,
        PeerId("peer"),
        "debtor",
        100,
        FramePoolAdmission.ClaimRules(warmAccess = 100),
        head,
        accounts.getOrElse(tx.sender, Account.empty())
      )

    /** The wallet's tx: the holder's secp256k1 proof, then the wallet's `self_verify` (its code runs), then a call. */
    def fromWallet: FrameTransaction =
      signed(holder, chainId, Seq(selfVerify(exec = 60_000), call()), sender = Some(Wallet))

    /** The holder's own tx: its default code approves on its claim, so nothing runs code. */
    def fromHolder: FrameTransaction = signed(holder, chainId, Seq(selfVerify(), call()))

  private def verdictOf(f: Future[Verdict]): Verdict = Await.result(f, 10.seconds)

  "the evaluation job" should "simulate a prefix that runs code on the evaluator's thread, once its claims hold, and return its dependency set" taggedAs UnitTest in {
    val chain = new Chain(Approve)
    val threads = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val evaluator = FrameClaimEvaluator.onExecutor(
      ec,
      simulate = job =>
        threads.add(Thread.currentThread.getName)
        FrameClaimEvaluator.simulation(chain.simulator)(job)
    )
    val verdict = verdictOf(evaluator.evaluate(chain.job(chain.fromWallet)))
    verdict.rejection shouldBe None
    verdict.nodeFault shouldBe None
    verdict.dependencies.map(_.sender) shouldBe Some(Wallet)
    chain.simulator.simulations shouldBe 1L
    // on the pool's evaluator thread, not the caller's (the pool actor's, in the node)
    threads.size shouldBe 1
    threads.peek should startWith("fukuii-frame-evaluation-")
    threads.peek should not be Thread.currentThread.getName
  }

  it should "mark a simulation's refusal as the simulation's, and skip the claims of a second attempt (B-858 S3)" taggedAs UnitTest in {
    val chain = new Chain("5f5ffd") // the wallet's code reverts
    val verified = new java.util.concurrent.atomic.AtomicInteger(0)
    val evaluator = FrameClaimEvaluator.onExecutor(
      ec,
      verify = _ =>
        verified.incrementAndGet()
        None
      ,
      simulate = FrameClaimEvaluator.simulation(chain.simulator)
    )
    val first = verdictOf(evaluator.evaluate(chain.job(chain.fromWallet)))
    first.simulated shouldBe true
    verified.get shouldBe 1
    val second = verdictOf(evaluator.evaluate(chain.job(chain.fromWallet).copy(attempt = 2, claimsHeld = true)))
    second.simulated shouldBe true
    verified.get shouldBe 1 // the claims were held
    chain.simulator.simulations shouldBe 2L
    // a claim's refusal is not the simulation's
    val claims = FrameClaimEvaluator.onExecutor(
      ec,
      verify = _ => Some(Rejection.FramePrefixInvalid("claim")),
      simulate = FrameClaimEvaluator.simulation(chain.simulator)
    )
    verdictOf(claims.evaluate(chain.job(chain.fromWallet))).simulated shouldBe false
  }

  it should "not simulate a prefix that runs no code" taggedAs UnitTest in {
    val chain = new Chain(Approve)
    val evaluator = FrameClaimEvaluator.onExecutor(ec, simulate = FrameClaimEvaluator.simulation(chain.simulator))
    val verdict = verdictOf(evaluator.evaluate(chain.job(chain.fromHolder)))
    (verdict.rejection, verdict.dependencies, verdict.nodeFault) shouldBe (None, None, None)
    chain.simulator.simulations shouldBe 0L
  }

  it should "refuse a prefix whose simulation fails, with the simulation's reason" taggedAs UnitTest in {
    // the wallet's code reverts
    val chain = new Chain("5f5ffd")
    val evaluator = FrameClaimEvaluator.onExecutor(ec, simulate = FrameClaimEvaluator.simulation(chain.simulator))
    val verdict = verdictOf(evaluator.evaluate(chain.job(chain.fromWallet)))
    verdict.rejection.map(_.getClass) shouldBe Some(classOf[Rejection.FramePrefixInvalid])
    (verdict.crash, verdict.nodeFault, verdict.dependencies) shouldBe (None, None, None)
  }

  it should "read the head's state inside a read scope of the evaluator's thread, closed when the simulation returns" taggedAs UnitTest in {
    val openAtRead = new java.util.concurrent.ConcurrentLinkedQueue[java.lang.Boolean]()
    val chain = new Chain(Approve, scratch = () => openAtRead.add(ReadScope.isOpen))
    val openAfter = new java.util.concurrent.ConcurrentLinkedQueue[java.lang.Boolean]()
    val evaluator = FrameClaimEvaluator.onExecutor(
      ec,
      simulate = job =>
        val result = FrameClaimEvaluator.simulation(chain.simulator)(job)
        openAfter.add(ReadScope.isOpen)
        result
    )
    verdictOf(evaluator.evaluate(chain.job(chain.fromWallet))).dependencies should not be empty
    // every scratch read of the simulation was made inside a scope, and none is left open after it
    val reads = openAtRead.toArray.toSeq.map(_.asInstanceOf[java.lang.Boolean].booleanValue)
    reads should not be empty
    reads.forall(identity) shouldBe true
    openAfter.toArray.toSeq.map(_.asInstanceOf[java.lang.Boolean].booleanValue) shouldBe Seq(false)
  }

  it should "give a node fault, not a refusal, when the head's state is not available" taggedAs UnitTest in {
    val chain = new Chain(Approve, scratch = () => throw new StateUnavailable("pruned"))
    val evaluator = FrameClaimEvaluator.onExecutor(ec, simulate = FrameClaimEvaluator.simulation(chain.simulator))
    val verdict = verdictOf(evaluator.evaluate(chain.job(chain.fromWallet)))
    verdict.rejection shouldBe None
    verdict.crash shouldBe None
    verdict.dependencies shouldBe None
    verdict.nodeFault.exists(_.contains("pruned")) shouldBe true
  }

  it should "give a node fault, not a refusal, when a node of the head's trie is missing (hash scheme, B-858 W2)" taggedAs UnitTest in {
    val missing = ByteString(Array.fill[Byte](32)(7))
    val chain = new Chain(Approve, scratch = () => throw new MerklePatriciaTrie.MissingNodeException(missing))
    val evaluator = FrameClaimEvaluator.onExecutor(ec, simulate = FrameClaimEvaluator.simulation(chain.simulator))
    val verdict = verdictOf(evaluator.evaluate(chain.job(chain.fromWallet)))
    verdict.rejection shouldBe None
    verdict.crash shouldBe None
    verdict.nodeFault.exists(_.contains("MissingNodeException")) shouldBe true
    // wrapped, as a simulator's own exception may carry it: still the node's
    val wrapped = new Chain(
      Approve,
      scratch = () => throw new IllegalStateException("read", new MerklePatriciaTrie.MissingNodeException(missing))
    )
    val evaluator2 = FrameClaimEvaluator.onExecutor(ec, simulate = FrameClaimEvaluator.simulation(wrapped.simulator))
    verdictOf(evaluator2.evaluate(wrapped.job(wrapped.fromWallet))).nodeFault should not be empty
  }

  it should "give a crash verdict, a refusal the pool charges, when the simulation throws" taggedAs UnitTest in {
    val chain = new Chain(Approve)
    val evaluator = FrameClaimEvaluator.onExecutor(ec, simulate = _ => throw new IllegalStateException("vm fault"))
    val verdict = verdictOf(evaluator.evaluate(chain.job(chain.fromWallet)))
    verdict.rejection shouldBe Some(Rejection.FramePrefixInvalid("the validation prefix could not be simulated"))
    verdict.crash.exists(_.contains("vm fault")) shouldBe true
    verdict.nodeFault shouldBe None
    // a verifier that throws is still said as one
    val claims = FrameClaimEvaluator.onExecutor(ec, verify = _ => throw new IllegalStateException("verifier fault"))
    verdictOf(claims.evaluate(chain.job(chain.fromWallet))).rejection shouldBe
      Some(Rejection.FramePrefixInvalid("the proof claims could not be verified"))
  }

  it should "give a charged crash verdict, and keep its thread, when the simulation overflows the stack" taggedAs UnitTest in {
    val chain = new Chain(Approve)
    val evaluator = FrameClaimEvaluator.onExecutor(ec, simulate = _ => throw new StackOverflowError("deep prefix"))
    val verdict = verdictOf(evaluator.evaluate(chain.job(chain.fromWallet)))
    verdict.rejection shouldBe Some(Rejection.FramePrefixInvalid("the prefix's simulation overflowed the stack"))
    verdict.simulated shouldBe true
    verdict.crash should not be empty
    verdict.nodeFault shouldBe None
    // charged as any simulation crash: the measured time, the floor at least
    FrameEvaluationConfig.Default.verdictCharge(
      verdict.rejection.get,
      verdict.elapsedNanos,
      simulated = true,
      crashed = true
    ) should be >=
      FrameEvaluationConfig.Default.chargeFloor.toNanos
    // a verifier that overflows is not the prefix's: no verdict, as before
    val claims = FrameClaimEvaluator.onExecutor(ec, verify = _ => throw new StackOverflowError("verifier"))
    scala.concurrent.Await
      .ready(claims.evaluate(chain.job(chain.fromWallet)), 10.seconds)
      .value
      .get
      .isFailure shouldBe true
  }

  it should "not simulate when the claims do not hold" taggedAs UnitTest in {
    val chain = new Chain(Approve)
    val evaluator = FrameClaimEvaluator.onExecutor(
      ec,
      verify = _ => Some(Rejection.FrameClaim(0)),
      simulate = FrameClaimEvaluator.simulation(chain.simulator)
    )
    verdictOf(evaluator.evaluate(chain.job(chain.fromWallet))).rejection shouldBe Some(Rejection.FrameClaim(0))
    chain.simulator.simulations shouldBe 0L
  }
