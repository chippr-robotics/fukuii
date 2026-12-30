package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Mocks.MockValidatorsAlwaysSucceed
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.jsonrpc.CallErrors
import com.chipprbots.ethereum.jsonrpc.DebugTracingService
import com.chipprbots.ethereum.jsonrpc.ReplayClock
import com.chipprbots.ethereum.jsonrpc.TxFailure
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.Config.SyncConfig

/** `DebugTracingService.failureOf` (B-1279) tells what a mined transaction failed of by running its block again as
  * import ran it. Each block here is executed by the node's own block execution, whose receipts are stored: none is
  * written by hand. The failed transaction has one of the same sender before it, which the bare VM of
  * `advanceWorldToTx` leaves with a wrong balance before Amsterdam and on every ETC fork.
  */
class FailureReplaySpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private def code(hex: String): ByteString = ByteString(Hex.decode(hex.replace(" ", "")))

  private val Gwei = BigInt(1_000_000_000)
  private val Ether = Gwei * Gwei
  private val Price = Gwei * 100
  private val Payee = Address(0x9001)
  private val Loop = Address(0x9002)
  private val Balances = Address(0x9003)
  private val Reverter = Address(0x9004)
  private val Echo = Address(0x9005)
  private val PassesOn = Address(0x9006)
  private val Tolerates = Address(0x9007)
  private val Maker = Address(0x9008)

  /** CALLDATACOPY(0, 0, size) */
  private val inputToMemory = "36 6000 6000 37"

  /** CALL(60,000 gas, Echo, no value, the input, no output), its result dropped */
  private val callEcho = "6000 6000 36 6000 6000 73" + "00" * 18 + "9005" + "61ea60 f1 50"

  private val contracts = Seq(
    // JUMPDEST, PUSH1 0, JUMP
    Loop -> code("5b 6000 56"),
    // reverts with BALANCE(CALLER) and BALANCE(COINBASE)
    Balances -> code("33 31 6000 52 41 31 6020 52 6040 6000 fd"),
    Reverter -> code("6000 6000 fd"),
    // reverts with its input
    Echo -> code(inputToMemory + "36 6000 fd"),
    // calls Echo and reverts with what that returned
    PassesOn -> code(inputToMemory + callEcho + "3d 6000 6000 3e 3d 6000 fd"),
    // calls Echo, goes on, and then jumps to where there is no JUMPDEST
    Tolerates -> code(inputToMemory + callEcho + "6000 56"),
    // CREATE(no value, no init code), then REVERT without data
    Maker -> code("6000 6000 6000 f0 6000 6000 fd")
  )

  private case class Fork(name: String, config: BlockchainConfig, header: BlockHeader, typed: Boolean):
    /** What the coinbase gets of [[Price]] for each unit of gas. */
    def tip: BigInt = Price - header.baseFee.getOrElse(BigInt(0))

  private val far = BigInt(Long.MaxValue)

  /** ETC with every fork to Mystique from the start, and none after. */
  private val mystique: BlockchainConfig = Config.blockchains.blockchainConfig.withUpdatedForkBlocks(
    _.copy(
      frontierBlockNumber = 0,
      homesteadBlockNumber = 0,
      eip106BlockNumber = 0,
      eip150BlockNumber = 0,
      eip155BlockNumber = 0,
      eip160BlockNumber = 0,
      eip161BlockNumber = 0,
      atlantisBlockNumber = 0,
      aghartaBlockNumber = 0,
      phoenixBlockNumber = 0,
      magnetoBlockNumber = 0,
      mystiqueBlockNumber = 0,
      spiralBlockNumber = far
    )
  )

  private val etcHeader = Fixtures.Blocks.ValidBlock.header.copy(
    number = BlockNumber(46),
    gasLimit = GasAmount(30_000_000),
    beneficiary = Address(0xcafe).bytes,
    extraFields = HefEmpty
  )

  private val prague = Fork("ETH Prague", amsterdamConfig, preAmsterdamHeader(46, 130), typed = true)
  private val etc = Fork("ETC Mystique", mystique, etcHeader, typed = false)
  private val amsterdam = Fork("ETH Amsterdam", amsterdamConfig, amsterdamHeader(46, 460), typed = true)
  private val forks = Seq(prague, etc, amsterdam)

  private case class Tx(
      to: Option[Address],
      gasLimit: BigInt,
      value: BigInt = 0,
      input: ByteString = ByteString.empty
  )

  /** A block of `txs`, all of one sender that holds one ether, executed and stored with its receipts. */
  private class Executed(fork: Fork, taken: Seq[Address] = Nil)(txs: Tx*) extends EphemBlockchainTestSetup:
    implicit override lazy val blockchainConfig: BlockchainConfig = fork.config
    override lazy val blockQueue: BlockQueue = BlockQueue(blockchainReader, SyncConfig(Config.config))
    override lazy val blockValidation: BlockValidation =
      new BlockValidation(mining.withValidators(MockValidatorsAlwaysSucceed), blockchainReader, blockQueue)

    private val parent: InMemoryWorldStateProxy =
      val empty = InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        scratchState,
        (_: BigInt) => None,
        UInt256.Zero,
        ByteString(MerklePatriciaTrie.EmptyRootHash),
        noEmptyAccounts = true,
        ethCompatibleStorage = true
      )
      val funded = empty
        .saveAccount(senderAddress, Account(UInt256(0), UInt256(Ether)))
        .saveAccount(Payee, Account(UInt256(0), UInt256(1)))
      val held = contracts ++ taken.map(_ -> code("00"))
      InMemoryWorldStateProxy.persistStateAndWriteCode(held.foldLeft(funded) { case (w, (address, runtime)) =>
        w.saveAccount(address, Account(UInt256(1), UInt256(0), codeHash = CodeHash(kec256(runtime))))
          .saveCode(address, runtime)
      })

    private val parentHeader =
      fork.header.copy(number = BlockNumber(45), stateRoot = TrieRoot(parent.stateRootHash))
    holdState(Block(parentHeader, BlockBody.empty))
    blockchainWriter.storeBlockHeader(parentHeader).commit()

    private val signed = txs.zipWithIndex.map { (tx, nonce) =>
      val unsigned =
        if fork.typed then
          TransactionWithDynamicFee(
            fork.config.chainId.value,
            nonce,
            maxPriorityFeePerGas = Price,
            maxFeePerGas = Price,
            GasAmount(tx.gasLimit),
            tx.to,
            tx.value,
            tx.input,
            Nil
          )
        else LegacyTransaction(nonce, GasPrice(Price), GasAmount(tx.gasLimit), tx.to, tx.value, tx.input)
      SignedTransaction.sign(unsigned, senderKeyPair, Some(fork.config.chainId.value))
    }
    private val block = Block(fork.header.copy(parentHash = parentHeader.hash), BlockBody(signed, Nil))

    private val execution = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      blockValidation
    )
    val result: BlockResult =
      execution.executeBlockTransactions(block, parent).fold(e => fail(s"${fork.name}: $e"), identity)

    blockchainWriter.storeBlock(block).and(blockchainWriter.storeReceipts(block.header.hash, result.receipts)).commit()
    signed.zipWithIndex.foreach { (stx, i) =>
      storagesInstance.storages.transactionMappingStorage
        .put(stx.hash.value, TransactionLocation(block.header.hash.value, i))
        .commit()
    }

    /** The gas of each transaction, by the receipts. */
    val gas: Seq[BigInt] =
      val total = result.receipts.map(_.cumulativeGasUsed)
      total.zip(BigInt(0) +: total).map(_ - _)

    private val ledger =
      new StxLedger(blockchainReader, storagesInstance.storages.evmCodeStorage, mining.blockPreparator, this)
    private val tracing = new DebugTracingService(
      blockchain,
      blockchainReader,
      mining,
      ledger,
      storagesInstance.storages.transactionMappingStorage,
      chainConfig = blockchainConfig
    )

    /** What transaction `i` failed of. */
    def failure(i: Int): TxFailure =
      result.receipts(i).postTransactionStateHash shouldBe FailureOutcome
      tracing.failureOf(signed(i).hash.value, new ReplayClock(5.minutes)).unsafeRunSync() match
        case Right(f) => f
        case Left(e)  => fail(s"${fork.name}: ${e.message}")

    /** The state the replay reaches, and the one execution did. */
    def roots: (ByteString, ByteString) =
      val senders = signed.map(SignedTransactionWithSender(_, senderAddress))
      val replayed = senders.foldLeft(ledger.advanceWorldToTx(block.header, senders, 0, parentHeader)) { (w, stx) =>
        ledger.replayAsImported(stx, block.header, w, None).worldState
      }
      def root(w: InMemoryWorldStateProxy) = InMemoryWorldStateProxy.persistState(w).stateRootHash
      (root(replayed), root(result.worldState))

  private def onEach(check: Fork => Any): Unit = forks.foreach(fork => withClue(fork.name)(check(fork)))

  /** Error(string) with `text`, of at most 32 bytes. */
  private def error(text: String): ByteString =
    code("08c379a0" + "00" * 31 + "20" + "00" * 31 + f"${text.length}%02x") ++ ByteString(text.padTo(32, '\u0000'))

  "The failure of a transaction" should "be told where its sender needs the refund of the one before" taggedAs (
    UnitTest,
    StateTest
  ) in onEach { fork =>
    // a limit of 1,000,000 at 100 gwei holds back 0.1 of the ether, and nearly all of it comes back
    val node = new Executed(fork)(Tx(Some(Payee), 1_000_000), Tx(Some(Loop), 100_000, value = Ether * 95 / 100))
    node.gas(1) shouldBe BigInt(100_000)
    node.failure(1).kind shouldBe TxFailure.Kind.OutOfGas
    val (replayed, executed) = node.roots
    replayed shouldBe executed
  }

  it should "come from the balances it ran on: the sender's and the coinbase's" taggedAs (UnitTest, StateTest) in
    onEach { fork =>
      val node = new Executed(fork)(Tx(Some(Payee), 1_000_000, value = 5), Tx(Some(Balances), 100_000))
      val failure = node.failure(1)
      failure.kind shouldBe TxFailure.Kind.Reverted
      BigInt(1, failure.returned.take(32).toArray) shouldBe Ether - 5 - (node.gas.head + 100_000) * Price
      BigInt(1, failure.returned.slice(32, 64).toArray) shouldBe node.gas.head * fork.tip
    }

  it should "be told where the calldata floor set the gas" taggedAs (UnitTest, StateTest) in onEach { fork =>
    val bytes = ByteString(Array.fill[Byte](1000)(1))
    val node = new Executed(fork)(Tx(Some(Payee), 200_000, input = bytes), Tx(Some(Reverter), 200_000, input = bytes))
    // EIP-7623: 21,000 and 40 a byte that is not zero; without the floor 16 a byte, and two pushes
    if fork == prague then node.gas(1) shouldBe BigInt(61_000)
    if fork == etc then node.gas(1) shouldBe BigInt(37_006)
    if fork == amsterdam then node.gas(1) should be > BigInt(64_000)
    node.failure(1).kind shouldBe TxFailure.Kind.Reverted
  }

  it should "name the call whose reason was passed on, and not blame one it went on after" taggedAs (
    UnitTest,
    StateTest
  ) in onEach { fork =>
    val why = error("too late")
    val node = new Executed(fork)(
      Tx(Some(Payee), 100_000),
      Tx(Some(PassesOn), 200_000, input = why),
      Tx(Some(Tolerates), 200_000, input = why)
    )
    val passed = node.failure(1)
    (passed.kind, passed.reason, passed.passedOn) shouldBe (TxFailure.Kind.Reverted, Some("too late"), true)
    passed.inner.map(c => (c.to, c.depth, c.reason)) shouldBe Some((Echo, 1, Some("too late")))
    val own = node.failure(2)
    (own.kind, own.passedOn, own.inner.map(_.to)) shouldBe (TxFailure.Kind.Invalid, false, Some(Echo))
    own.error should include("jump")
  }

  it should "name a new contract's address that is taken" taggedAs (UnitTest, StateTest) in onEach { fork =>
    val taken = Seq(CallErrors.createAddress(senderAddress, 1), CallErrors.createAddress(Maker, 1))
    val node = new Executed(fork, taken)(
      Tx(Some(Payee), 100_000),
      Tx(None, 200_000, input = code("6000 6000 f3")),
      Tx(Some(Maker), 200_000)
    )
    val top = node.failure(1)
    (top.kind, top.error) shouldBe (TxFailure.Kind.Collision, TxFailure.Collision)
    val inside = node.failure(2)
    inside.kind shouldBe TxFailure.Kind.Reverted
    inside.inner.map(c => (c.opCode, c.to, c.error)) shouldBe Some(("CREATE", taken(1), TxFailure.Collision))
  }

  it should "call only the fork's own precompiled contracts so" taggedAs (UnitTest, StateTest) in {
    // RIPEMD-160 takes 600 gas; the 100 above the intrinsic gas do not pay it
    val etcNode = new Executed(etc)(Tx(Some(Payee), 100_000), Tx(Some(Address(3)), 21_100))
    val ripemd = etcNode.failure(1)
    (ripemd.kind, ripemd.toPrecompile) shouldBe (TxFailure.Kind.OutOfGas, true)
    // no contract is at 0x64: from Amsterdam the account the value would make costs more than this
    val ethNode = new Executed(amsterdam)(Tx(Some(Payee), 100_000), Tx(Some(Address(0x64)), 40_000, value = 1))
    val unused = ethNode.failure(1)
    (unused.kind, unused.toPrecompile) shouldBe (TxFailure.Kind.OutOfGas, false)
  }
