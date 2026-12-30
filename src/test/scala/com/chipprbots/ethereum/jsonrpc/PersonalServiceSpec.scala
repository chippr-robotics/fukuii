package com.chipprbots.ethereum.jsonrpc

import java.time.Duration

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration
import scala.reflect.ClassTag

import org.bouncycastle.util.encoders.Hex
import org.scalamock.matchers.MatcherBase
import org.scalamock.scalatest.MockFactory
import org.scalatest.concurrent.Eventually
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Timeouts
import com.chipprbots.ethereum.consensus.mining.Mining
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.branch.EmptyBranch
import com.chipprbots.ethereum.jsonrpc.JsonRpcError.*
import com.chipprbots.ethereum.jsonrpc.PersonalService.*
import com.chipprbots.ethereum.keystore.KeyStore
import com.chipprbots.ethereum.keystore.KeyStore.DecryptionFailed
import com.chipprbots.ethereum.keystore.KeyStore.IOError
import com.chipprbots.ethereum.keystore.Wallet
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.ForkBlockNumbers
import com.chipprbots.ethereum.utils.MonetaryPolicyConfig
import com.chipprbots.ethereum.utils.TxPoolConfig

class PersonalServiceSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with MockFactory
    with ScalaFutures
    with Eventually
    with ScalaCheckPropertyChecks:

  implicit val runtime: IORuntime = IORuntime.global
  implicit private val classicActorSystem: ActorSystem = system.toClassic

  "PersonalService" should "import private keys" taggedAs (UnitTest, RPCTest) in new TestSetup:
    keyStore.importPrivateKey.expects(prvKey, passphrase).returning(Right(address))

    val req: ImportRawKeyRequest = ImportRawKeyRequest(prvKey, passphrase)
    val res: Either[JsonRpcError, ImportRawKeyResponse] = personal.importRawKey(req).unsafeRunSync()

    res shouldEqual Right(ImportRawKeyResponse(address))

  it should "create new accounts" taggedAs (UnitTest, RPCTest) in new TestSetup:
    keyStore.newAccount.expects(passphrase).returning(Right(address))

    val req: NewAccountRequest = NewAccountRequest(passphrase)
    val res: Either[JsonRpcError, NewAccountResponse] = personal.newAccount(req).unsafeRunSync()

    res shouldEqual Right(NewAccountResponse(address))

  it should "handle too short passphrase error" taggedAs (UnitTest, RPCTest) in new TestSetup:
    keyStore.newAccount.expects(passphrase).returning(Left(KeyStore.PassPhraseTooShort(7)))

    val req: NewAccountRequest = NewAccountRequest(passphrase)
    val res: Either[JsonRpcError, NewAccountResponse] = personal.newAccount(req).unsafeRunSync()

    res shouldEqual Left(PersonalService.PassPhraseTooShort(7))

  it should "list accounts" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val addresses: List[Address] = List(123, 42, 1).map(Address(_))
    (() => keyStore.listAccounts).expects().returning(Right(addresses))

    val res: Either[JsonRpcError, ListAccountsResponse] = personal.listAccounts(ListAccountsRequest()).unsafeRunSync()

    res shouldEqual Right(ListAccountsResponse(addresses))

  it should "translate KeyStore errors to JsonRpc errors" taggedAs (UnitTest, RPCTest) in new TestSetup:
    (() => keyStore.listAccounts).expects().returning(Left(IOError("boom!")))
    val res1: Either[JsonRpcError, ListAccountsResponse] = personal.listAccounts(ListAccountsRequest()).unsafeRunSync()
    res1 shouldEqual Left(LogicError("boom!"))

    keyStore.unlockAccount.expects(*, *).returning(Left(KeyStore.KeyNotFound))
    val res2: Either[JsonRpcError, UnlockAccountResponse] =
      personal.unlockAccount(UnlockAccountRequest(Address(42), "passphrase", None)).unsafeRunSync()
    res2 shouldEqual Left(KeyNotFound)

    keyStore.unlockAccount.expects(*, *).returning(Left(KeyStore.DecryptionFailed))
    val res3: Either[JsonRpcError, UnlockAccountResponse] =
      personal.unlockAccount(UnlockAccountRequest(Address(42), "passphrase", None)).unsafeRunSync()
    res3 shouldEqual Left(InvalidPassphrase)

  // B-1126: every keystore error has an answer. An unmapped one was a MatchError, so an internal error to the caller.
  it should "answer a key file that holds another account's key, or is not a version 3 file" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    keyStore.unlockAccount.expects(*, *).returning(Left(KeyStore.KeyAddressMismatch))
    personal.unlockAccount(UnlockAccountRequest(Address(42), "passphrase", None)).unsafeRunSync() shouldEqual
      Left(LogicError("the key file does not hold this account's key"))

    keyStore.unlockAccount.expects(*, *).returning(Left(KeyStore.InvalidKeyFormat))
    personal.unlockAccount(UnlockAccountRequest(Address(42), "passphrase", None)).unsafeRunSync() shouldEqual
      Left(LogicError("the account's key file is not a readable version 3 keystore file"))

  it should "return an error when trying to import an invalid key" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val invalidKey = prvKey.tail
    val req: ImportRawKeyRequest = ImportRawKeyRequest(invalidKey, passphrase)
    val res: Either[JsonRpcError, ImportRawKeyResponse] = personal.importRawKey(req).unsafeRunSync()
    res shouldEqual Left(InvalidKey)

  it should "unlock an account given a correct passphrase" taggedAs (UnitTest, RPCTest) in new TestSetup:
    keyStore.unlockAccount.expects(address, passphrase).returning(Right(wallet))

    val req: UnlockAccountRequest = UnlockAccountRequest(address, passphrase, None)
    val res: Either[JsonRpcError, UnlockAccountResponse] = personal.unlockAccount(req).unsafeRunSync()

    res shouldEqual Right(UnlockAccountResponse(true))

  it should "send a transaction (given sender address and a passphrase)" taggedAs (UnitTest, RPCTest) in new TestSetup:
    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Right(wallet))

    expectHead(1234)
    blockchainReader.accountAt.expects(headAt(1234), address).returning(Some(Account(nonce, 2 * txValue)))

    val req: SendTransactionWithPassphraseRequest = SendTransactionWithPassphraseRequest(tx, passphrase)
    val res: Future[Either[JsonRpcError, SendTransactionWithPassphraseResponse]] =
      personal.sendTransaction(req).unsafeToFuture()

    replyPTM(PendingTransactionsResponse(Nil))

    res.futureValue shouldEqual Right(SendTransactionWithPassphraseResponse(stx.hash.value))
    txPool.expectMsgType[SubmitLocalTransaction].signedTransaction shouldBe stx

  it should "send a transaction when having pending txs from the same sender" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val newTx: SignedTransaction = wallet.signTx(legacyTx(nonce + 1), None).tx

    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Right(wallet))

    expectHead(1234)
    // geth GetPoolNonce: the state nonce advanced over the sender's consecutive pooled txs
    blockchainReader.accountAt.expects(headAt(1234), address).returning(Some(Account(nonce, 2 * txValue)))

    val req: SendTransactionWithPassphraseRequest = SendTransactionWithPassphraseRequest(tx, passphrase)
    val res: Future[Either[JsonRpcError, SendTransactionWithPassphraseResponse]] =
      personal.sendTransaction(req).unsafeToFuture()

    replyPTM(PendingTransactionsResponse(Seq(PendingTransaction(stxWithSender, 0))))

    res.futureValue shouldEqual Right(SendTransactionWithPassphraseResponse(newTx.hash.value))
    txPool.expectMsgType[SubmitLocalTransaction].signedTransaction shouldBe newTx

  it should "fill the state nonce past a nonce-gapped pooled tx, which does not count" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val gapped: SignedTransactionWithSender = wallet.signTx(legacyTx(nonce + 2), None)

    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Right(wallet))

    expectHead(1234)
    blockchainReader.accountAt.expects(headAt(1234), address).returning(Some(Account(nonce, 2 * txValue)))

    val req: SendTransactionWithPassphraseRequest = SendTransactionWithPassphraseRequest(tx, passphrase)
    val res: Future[Either[JsonRpcError, SendTransactionWithPassphraseResponse]] =
      personal.sendTransaction(req).unsafeToFuture()

    replyPTM(PendingTransactionsResponse(Seq(PendingTransaction(gapped, 0))))

    res.futureValue shouldEqual Right(SendTransactionWithPassphraseResponse(stx.hash.value))
    txPool.expectMsgType[SubmitLocalTransaction].signedTransaction shouldBe stx

  it should "fail to send a transaction given a wrong passphrase" taggedAs (UnitTest, RPCTest) in new TestSetup:
    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Left(KeyStore.DecryptionFailed))

    val req: SendTransactionWithPassphraseRequest = SendTransactionWithPassphraseRequest(tx, passphrase)
    val res: Either[JsonRpcError, SendTransactionWithPassphraseResponse] = personal.sendTransaction(req).unsafeRunSync()

    res shouldEqual Left(InvalidPassphrase)
    txPool.expectNoMessage()

  it should "answer -32021 while the node is fenced, before the passphrase or the account is looked at" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // conduit W3: no keyStore expectation, so a passphrase tried would fail the mock
    nodeFence.raise()
    personal
      .sendTransaction(SendTransactionWithPassphraseRequest(tx, "wrong"))
      .unsafeRunSync() shouldEqual Left(JsonRpcError.IngestFenced)
    // a locked account would answer AccountLocked: the fence answers first
    personal.sendTransaction(SendTransactionRequest(tx)).unsafeRunSync() shouldEqual Left(JsonRpcError.IngestFenced)
    txPool.expectNoMessage()
    nodeFence.lower()
    personal.sendTransaction(SendTransactionRequest(tx)).unsafeRunSync() shouldEqual Left(AccountLocked)

  it should "send a transaction (given sender address and using an unlocked account)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Right(wallet))

    personal.unlockAccount(UnlockAccountRequest(address, passphrase, None)).unsafeRunSync()

    expectHead(1234)
    blockchainReader.accountAt.expects(headAt(1234), address).returning(Some(Account(nonce, 2 * txValue)))

    val req: SendTransactionRequest = SendTransactionRequest(tx)
    val res: Future[Either[JsonRpcError, SendTransactionResponse]] = personal.sendTransaction(req).unsafeToFuture()

    replyPTM(PendingTransactionsResponse(Nil))

    res.futureValue shouldEqual Right(SendTransactionResponse(stx.hash.value))
    txPool.expectMsgType[SubmitLocalTransaction].signedTransaction shouldBe stx

  it should "fail to send a transaction when account is locked" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val req: SendTransactionRequest = SendTransactionRequest(tx)
    val res: Either[JsonRpcError, SendTransactionResponse] = personal.sendTransaction(req).unsafeRunSync()

    res shouldEqual Left(AccountLocked)
    txPool.expectNoMessage()

  it should "lock an unlocked account" taggedAs (UnitTest, RPCTest) in new TestSetup:
    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Right(wallet))

    personal.unlockAccount(UnlockAccountRequest(address, passphrase, None)).unsafeRunSync()

    val lockRes: Either[JsonRpcError, LockAccountResponse] =
      personal.lockAccount(LockAccountRequest(address)).unsafeRunSync()
    val txRes: Either[JsonRpcError, SendTransactionResponse] =
      personal.sendTransaction(SendTransactionRequest(tx)).unsafeRunSync()

    lockRes shouldEqual Right(LockAccountResponse(true))
    txRes shouldEqual Left(AccountLocked)

  it should "sign a message when correct passphrase is sent" taggedAs (UnitTest, RPCTest) in new TestSetup:

    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Right(wallet))

    val message: ByteString = ByteString(Hex.decode("deadbeaf"))

    val r: ByteString = ByteString(Hex.decode("d237344891a90a389b7747df6fbd0091da20d1c61adb961b4491a4c82f58dcd2"))
    val s: ByteString = ByteString(Hex.decode("5425852614593caf3a922f48a6fe5204066dcefbf6c776c4820d3e7522058d00"))
    val v: Byte = ByteString(Hex.decode("1b")).last

    val req: SignRequest = SignRequest(message, address, Some(passphrase))

    val res: Either[JsonRpcError, SignResponse] = personal.sign(req).unsafeRunSync()
    res shouldEqual Right(SignResponse(ECDSASignature(r, s, v)))

    // Account should still be locked after calling sign with passphrase
    val txReq: SendTransactionRequest = SendTransactionRequest(tx)
    val txRes: Either[JsonRpcError, SendTransactionResponse] = personal.sendTransaction(txReq).unsafeRunSync()
    txRes shouldEqual Left(AccountLocked)

  it should "sign a message using an unlocked account" taggedAs (UnitTest, RPCTest) in new TestSetup:

    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Right(wallet))

    val message: ByteString = ByteString(Hex.decode("deadbeaf"))

    val r: ByteString = ByteString(Hex.decode("d237344891a90a389b7747df6fbd0091da20d1c61adb961b4491a4c82f58dcd2"))
    val s: ByteString = ByteString(Hex.decode("5425852614593caf3a922f48a6fe5204066dcefbf6c776c4820d3e7522058d00"))
    val v: Byte = ByteString(Hex.decode("1b")).last

    val req: SignRequest = SignRequest(message, address, None)

    personal.unlockAccount(UnlockAccountRequest(address, passphrase, None)).unsafeRunSync()
    val res: Either[JsonRpcError, SignResponse] = personal.sign(req).unsafeRunSync()
    res shouldEqual Right(SignResponse(ECDSASignature(r, s, v)))

  it should "return an error if signing a message using a locked account" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:

    val message: ByteString = ByteString(Hex.decode("deadbeaf"))

    val req: SignRequest = SignRequest(message, address, None)

    val res: Either[JsonRpcError, SignResponse] = personal.sign(req).unsafeRunSync()
    res shouldEqual Left(AccountLocked)

  it should "return an error when signing a message if passphrase is wrong" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:

    val wrongPassphase = "wrongPassphrase"

    keyStore.unlockAccount
      .expects(address, wrongPassphase)
      .returning(Left(DecryptionFailed))

    val message: ByteString = ByteString(Hex.decode("deadbeaf"))

    val req: SignRequest = SignRequest(message, address, Some(wrongPassphase))

    val res: Either[JsonRpcError, SignResponse] = personal.sign(req).unsafeRunSync()
    res shouldEqual Left(InvalidPassphrase)

  it should "return an error when signing if unexistent address is sent" taggedAs (UnitTest, RPCTest) in new TestSetup:

    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Left(KeyStore.KeyNotFound))

    val message: ByteString = ByteString(Hex.decode("deadbeaf"))

    val req: SignRequest = SignRequest(message, address, Some(passphrase))

    val res: Either[JsonRpcError, SignResponse] = personal.sign(req).unsafeRunSync()
    res shouldEqual Left(KeyNotFound)

  it should "recover address form signed message" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val sigAddress: Address = Address(ByteString(Hex.decode("12c2a3b877289050FBcfADC1D252842CA742BE81")))

    val message: ByteString = ByteString(Hex.decode("deadbeaf"))

    val r: ByteString = ByteString(Hex.decode("117b8d5b518dc428d97e5e0c6f870ad90e561c97de8fe6cad6382a7e82134e61"))
    val s: ByteString = ByteString(Hex.decode("396d881ef1f8bc606ef94b74b83d76953b61f1bcf55c002ef12dd0348edff24b"))
    val v: Byte = ByteString(Hex.decode("1b")).last

    val req: EcRecoverRequest = EcRecoverRequest(message, ECDSASignature(r, s, v))

    val res: Either[JsonRpcError, EcRecoverResponse] = personal.ecRecover(req).unsafeRunSync()
    res shouldEqual Right(EcRecoverResponse(sigAddress))

  it should "allow to sign and recover the same message" taggedAs (UnitTest, RPCTest) in new TestSetup:

    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Right(wallet))

    val message: ByteString = ByteString(Hex.decode("deadbeaf"))

    personal
      .sign(SignRequest(message, address, Some(passphrase)))
      .unsafeRunSync()
      .left
      .map(_ => fail())
      .map(response => EcRecoverRequest(message, response.signature))
      .foreach { req =>
        val res = personal.ecRecover(req).unsafeRunSync()
        res shouldEqual Right(EcRecoverResponse(address))
      }

  it should "produce not chain specific transaction before eip155" taggedAs (UnitTest, RPCTest) in new TestSetup:
    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Right(wallet))

    expectHead(1234)
    blockchainReader.accountAt.expects(headAt(1234), address).returning(Some(Account(nonce, 2 * txValue)))

    val req: SendTransactionWithPassphraseRequest = SendTransactionWithPassphraseRequest(tx, passphrase)
    val res: Future[Either[JsonRpcError, SendTransactionWithPassphraseResponse]] =
      personal.sendTransaction(req).unsafeToFuture()

    replyPTM(PendingTransactionsResponse(Nil))

    res.futureValue shouldEqual Right(SendTransactionWithPassphraseResponse(stx.hash.value))
    txPool.expectMsgType[SubmitLocalTransaction].signedTransaction shouldBe stx

  it should "produce chain specific transaction after eip155" taggedAs (UnitTest, RPCTest) in new TestSetup:
    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Right(wallet))

    expectHead(forkBlockNumbers.eip155BlockNumber)
    blockchainReader.accountAt
      .expects(headAt(forkBlockNumbers.eip155BlockNumber), address)
      .returning(Some(Account(nonce, 2 * txValue)))

    val req: SendTransactionWithPassphraseRequest = SendTransactionWithPassphraseRequest(tx, passphrase)
    val res: Future[Either[JsonRpcError, SendTransactionWithPassphraseResponse]] =
      personal.sendTransaction(req).unsafeToFuture()

    replyPTM(PendingTransactionsResponse(Nil))

    res.futureValue shouldEqual Right(SendTransactionWithPassphraseResponse(chainSpecificStx.hash.value))
    txPool.expectMsgType[SubmitLocalTransaction].signedTransaction shouldBe chainSpecificStx

  it should "return NodeNotFound when sending transaction during sync (state unavailable)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Right(wallet))

    expectHead(1234)
    blockchainReader.accountAt
      .expects(headAt(1234), address)
      .throwing(new MissingNodeException(ByteString(new Array[Byte](32))))

    val req: SendTransactionWithPassphraseRequest = SendTransactionWithPassphraseRequest(tx, passphrase)
    val res: Future[Either[JsonRpcError, SendTransactionWithPassphraseResponse]] =
      personal.sendTransaction(req).unsafeToFuture()

    replyPTM(PendingTransactionsResponse(Nil))

    res.futureValue shouldEqual Left(JsonRpcError.NodeNotFound)

  it should "return NodeNotFound when sending transaction with unlocked account during sync" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    keyStore.unlockAccount
      .expects(address, passphrase)
      .returning(Right(wallet))

    personal.unlockAccount(UnlockAccountRequest(address, passphrase, None)).unsafeRunSync()

    expectHead(1234)
    blockchainReader.accountAt
      .expects(headAt(1234), address)
      .throwing(new MissingNodeException(ByteString(new Array[Byte](32))))

    val req: SendTransactionRequest = SendTransactionRequest(tx)
    val res: Future[Either[JsonRpcError, SendTransactionResponse]] =
      personal.sendTransaction(req).unsafeToFuture()

    replyPTM(PendingTransactionsResponse(Nil))

    res.futureValue shouldEqual Left(JsonRpcError.NodeNotFound)

  it should "return an error when importing a duplicated key" taggedAs (UnitTest, RPCTest) in new TestSetup:
    keyStore.importPrivateKey.expects(prvKey, passphrase).returning(Left(KeyStore.DuplicateKeySaved))

    val req: ImportRawKeyRequest = ImportRawKeyRequest(prvKey, passphrase)
    val res: Either[JsonRpcError, ImportRawKeyResponse] = personal.importRawKey(req).unsafeRunSync()
    res shouldEqual Left(LogicError("account already exists"))

  it should "unlock an account given a correct passphrase for specified duration" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    keyStore.unlockAccount.expects(address, passphrase).returning(Right(wallet))

    val message: ByteString = ByteString(Hex.decode("deadbeaf"))

    val r: ByteString = ByteString(Hex.decode("d237344891a90a389b7747df6fbd0091da20d1c61adb961b4491a4c82f58dcd2"))
    val s: ByteString = ByteString(Hex.decode("5425852614593caf3a922f48a6fe5204066dcefbf6c776c4820d3e7522058d00"))
    val v: Byte = ByteString(Hex.decode("1b")).last

    val reqSign: SignRequest = SignRequest(message, address, None)

    val req: UnlockAccountRequest = UnlockAccountRequest(address, passphrase, Some(Duration.ofSeconds(2)))
    val res: Either[JsonRpcError, UnlockAccountResponse] = personal.unlockAccount(req).unsafeRunSync()
    res shouldEqual Right(UnlockAccountResponse(true))

    val res2: Either[JsonRpcError, SignResponse] = personal.sign(reqSign).unsafeRunSync()
    res2 shouldEqual Right(SignResponse(ECDSASignature(r, s, v)))

    eventually {
      personal.sign(reqSign).unsafeRunSync() shouldEqual Left(AccountLocked)
    }

  trait TestSetup:
    val prvKey: ByteString = ByteString(Hex.decode("7a44789ed3cd85861c0bbf9693c7e1de1862dd4396c390147ecf1275099c6e6f"))
    val address: Address = Address(Hex.decode("aa6826f00d01fe4085f0c3dd12778e206ce4e2ac"))
    val passphrase = "aaa"

    val nonce = 7
    val txValue = 128000

    val chainId: BigInt = 0x03
    val forkBlockNumbers: ForkBlockNumbers = ForkBlockNumbers.Empty.copy(
      eip155BlockNumber = 12345,
      eip161BlockNumber = 0,
      frontierBlockNumber = 0,
      difficultyBombPauseBlockNumber = 0,
      difficultyBombContinueBlockNumber = 0,
      homesteadBlockNumber = 0,
      eip150BlockNumber = 0,
      eip160BlockNumber = 0,
      eip106BlockNumber = 0,
      byzantiumBlockNumber = 0,
      constantinopleBlockNumber = 0,
      istanbulBlockNumber = 0,
      atlantisBlockNumber = 0,
      aghartaBlockNumber = 0,
      phoenixBlockNumber = 0,
      petersburgBlockNumber = 0
    )

    val wallet: Wallet = Wallet(address, prvKey)
    val tx: TxArgs = TxArgs(from = Some(address), to = Some(Address(42)), value = Some(txValue))
    // The transaction eth_sendTransaction builds from `tx` before EIP-1559 (no London on this config): legacy, gas from
    // the estimator stub below, gas price from the oracle stub (20 gwei).
    val stubbedGasEstimate: BigInt = 90000
    def legacyTx(n: BigInt): LegacyTransaction =
      LegacyTransaction(
        n,
        GasPrice(2 * BigInt(10).pow(10)),
        GasAmount(stubbedGasEstimate),
        Some(Address(42)),
        txValue,
        ByteString.empty
      )
    val stxWithSender: SignedTransactionWithSender = wallet.signTx(legacyTx(nonce), None)
    val stx = stxWithSender.tx
    val chainSpecificStx: SignedTransaction = wallet.signTx(legacyTx(nonce), Some(chainId)).tx

    val txPoolConfig: TxPoolConfig = new TxPoolConfig:
      override val txPoolSize: Int = 30
      override val pendingTxManagerQueryTimeout: FiniteDuration = Timeouts.normalTimeout
      override val transactionTimeout: FiniteDuration = Timeouts.normalTimeout
      override val getTransactionFromPoolTimeout: FiniteDuration = Timeouts.normalTimeout

    val keyStore: KeyStore = mock[KeyStore]

    val txPool: TestProbe = TestProbe()
    // the services ask the pool to take each local submission; this one takes them all (the probe still sees them)
    txPool.setAutoPilot(com.chipprbots.ethereum.transactions.testing.AcceptLocalSubmissions)
    val blockchainReader: BlockchainReader = mock[BlockchainReader]
    (() => blockchainReader.getBestBranch).expects().returning(EmptyBranch).anyNumberOfTimes()
    val blockchain: BlockchainImpl = mock[BlockchainImpl]

    // suggestGasPrice() is private[jsonrpc] — ScalaMock generates its proxy outside the package
    // and cannot intercept package-private methods.  Use an anonymous subclass override instead.
    val probe2: TestProbe = TestProbe()
    implicit val oracleCfg: BlockchainConfig = Config.blockchains.blockchainConfig
    // spec 023 S5b-4: the node's fence, down unless a test raises it
    val nodeFence = new com.chipprbots.ethereum.utils.FenceSignal
    val ethTxService: EthTxService = new EthTxService(
      blockchain,
      stub[BlockchainReader],
      stub[Mining],
      probe2.ref.toTyped[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
      Timeouts.normalTimeout,
      stub[TransactionMappingStorage],
      system.scheduler,
      // every argument given, in order: a named one with defaults skipped makes Scala 3 read the setup before this
      // subclass is initialised (a VerifyError)
      RpcTxSubmission.Default,
      None,
      None,
      PendingSource.Unavailable,
      _ => None,
      None,
      nodeFence
    ):
      // Return defaultGasPrice (20 gwei) so stx/chainSpecificStx fixture hashes match.
      // tx.toTransaction(nonce) uses 2 * 10^10 as the gas-price fallback.
      override private[jsonrpc] def suggestGasPrice(): BigInt = 2 * BigInt(10).pow(10)
      // Pool admission (#1629 S0, EthTxService.admitLocal) has its own spec, EthTxServiceAdmissionSpec, and reads chain
      // state this fixture does not model; PersonalServiceTypedTxSpec runs sends through the real gate.
      override private[jsonrpc] def admitLocal(
          stx: SignedTransaction,
          sidecar: Option[com.chipprbots.ethereum.transactions.BlobSidecar]
      ): Either[JsonRpcError, EthTxService.LocalAdmission] =
        Right(
          EthTxService.LocalAdmission(
            Address(1), // the pool is a probe here; the sender it would read is not looked at
            Account.empty(),
            Fixtures.Blocks.Block3125369.header
          )
        )

    val gasEstimator: TxGasEstimator = new TxGasEstimator with NoFrameGas:
      def estimateGas(args: TxArgs, head: BlockHeader): cats.effect.IO[Either[JsonRpcError, BigInt]] =
        cats.effect.IO.pure(Right(stubbedGasEstimate))

    val personal =
      new PersonalService(
        keyStore,
        blockchainReader,
        txPool.ref.toTyped[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
        txPoolConfig,
        new BlockchainConfigBuilder with com.chipprbots.ethereum.TestInstanceConfigProvider:
          override def blockchainConfig: BlockchainConfig = BlockchainConfig(
            chainId = ChainId(chainId),
            // unused
            networkId = 1,
            maxCodeSize = None,
            forkBlockNumbers = forkBlockNumbers,
            customGenesisFileOpt = None,
            customGenesisJsonOpt = None,
            accountStartNonce = UInt256.Zero,
            monetaryPolicyConfig = MonetaryPolicyConfig(0, 0, 0, 0),
            daoForkConfig = None,
            bootstrapNodes = Set(),
            ethCompatibleStorage = true
          )
        ,
        ethTxService,
        gasEstimator,
        system.scheduler
      )

    /** The head at `number`, as an argument: the account is read at the block the service took as the head, by its
      * header and not by its number.
      */
    def headAt(number: BigInt): MatcherBase =
      argThat[BlockHeader]((header: BlockHeader) => header.number.value == number)

    /** The chain head every send/sign/fill reads once: an ETC-style header (no base fee) at `number`. */
    def expectHead(number: BigInt): Unit =
      val header = Fixtures.Blocks.Block3125369.header.copy(number = BlockNumber(number))
      (() => blockchainReader.getBestBlock).expects().returning(Some(Block(header, BlockBody.empty)))

    def replyPTM(
        response: com.chipprbots.ethereum.transactions.PendingTransactionsManager.PendingTransactionsResponse
    ): Unit =
      txPool.expectMsgPF() {
        case req: com.chipprbots.ethereum.transactions.PendingTransactionsManager.GetPendingTransactionsReq =>
          req.replyTo ! response
      }

    def array[T](arr: Array[T])(implicit ev: ClassTag[Array[T]]): MatcherBase =
      argThat((_: Array[T]).sameElements(arr))
