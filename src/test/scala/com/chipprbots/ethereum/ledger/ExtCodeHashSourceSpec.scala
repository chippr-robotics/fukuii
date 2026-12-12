package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures.Blocks as BlockFixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingCodeException
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.ProgramContext
import com.chipprbots.ethereum.vm.ProgramResult
import com.chipprbots.ethereum.vm.VM

/** EXTCODEHASH (EIP-1052) pushes the account's own code hash, as go-ethereum's `GetCodeHash` does, instead of hashing
  * the code on each call (B-869). Differential: through the VM, the opcode answers what the rule it replaced answered
  * (0 for a dead account, `EmptyCodeHash` for no code, else the Keccak-256 of `getCode`), on every source of code and
  * on both chain families, each through its own dispatch: ETC Mordor at Spiral by block number, ETH Sepolia at
  * Amsterdam by timestamp. Structural: the hash comes from the account where the world has it, and code deployed
  * earlier and not yet persisted is hashed once, not per call.
  */
class ExtCodeHashSourceSpec extends AnyFlatSpec with Matchers:

  import ExtCodeHashSourceSpec.*

  private val mordor: BlockchainConfig = Config.blockchains.blockchains("mordor")
  private val sepolia: BlockchainConfig = Config.blockchains.blockchains("sepolia")

  /** ETC: the block after Spiral on Mordor, through the (number, timestamp) `forBlock` every ETC execution path uses;
    * timestamp 0 activates no ETC overlay, so this is the Spiral ladder config.
    */
  private val etc: Fork =
    val number = mordor.forkBlockNumbers.spiralBlockNumber + 1
    Fork(
      "ETC Mordor Spiral (forBlock)",
      EvmConfig.forBlock(number, Timestamp(0L), mordor),
      BlockFixtures.ValidBlock.header.copy(number = BlockNumber(number), unixTimestamp = Timestamp(0L))
    )

  /** ETH: Sepolia at its Amsterdam timestamp, the timestamp overlays on the same entry point. */
  private val eth: Fork =
    val ts = sepolia.forkTimestamps.amsterdamTimestamp.getOrElse(fail("sepolia has no amsterdam-timestamp"))
    val number = BigInt(10_000_000)
    Fork(
      "ETH Sepolia Amsterdam (forTimestamp)",
      EvmConfig.forBlock(number, Timestamp(ts), sepolia),
      BlockFixtures.ValidBlock.header.copy(number = BlockNumber(number), unixTimestamp = Timestamp(ts))
    )

  "the fork configs" should "be the ones each case claims" taggedAs (UnitTest, VMTest, ConsensusTest) in {
    sepolia.isAmsterdamTimestamp(eth.header.unixTimestamp) shouldBe true
    etc.config.eip6780Enabled shouldBe false
    eth.config.eip6780Enabled shouldBe true
    for f <- Seq(etc, eth) do
      withClue(f.name)(f.config.byteToOpCode.get(0x3f.toByte).map(_.toString) shouldBe Some("EXTCODEHASH"))
      withClue(f.name)(f.config.noEmptyAccounts shouldBe true)
  }

  for f <- Seq(etc, eth) do
    s"EXTCODEHASH at ${f.name}" should "answer 0 for an absent account and for an EIP-161 empty one" taggedAs (
      UnitTest,
      VMTest,
      ConsensusTest
    ) in new Setup(f):
      differential(world, Absent) shouldBe UInt256.Zero
      differential(world.saveAccount(Target, Account.empty()), Target) shouldBe UInt256.Zero
      differential(world, Address(1)) shouldBe UInt256.Zero

    it should "answer EmptyCodeHash for a live account without code, a funded precompile among them" taggedAs (
      UnitTest,
      VMTest,
      ConsensusTest
    ) in new Setup(f):
      differential(world.saveAccount(Target, Account(balance = 7)), Target) shouldBe Empty
      differential(world.saveAccount(Address(1), Account(balance = 1)), Address(1)) shouldBe Empty

    it should "answer the code's hash for code in the code store" taggedAs (
      UnitTest,
      VMTest,
      ConsensusTest
    ) in new Setup(f):
      codeStore.update(Nil, Seq(kec256(BigCode) -> BigCode)).commit()
      val w: InMemoryWorldStateProxy =
        world.saveAccount(Target, Account(nonce = 1, codeHash = CodeHash(kec256(BigCode))))
      w.getCodeAndHash(Target)._2 shouldBe Some(kec256(BigCode))
      differential(w, Target) shouldBe UInt256(kec256(BigCode))

    it should "answer the code's hash for code persisted earlier in the block and not written" taggedAs (
      UnitTest,
      VMTest,
      ConsensusTest
    ) in new Setup(f):
      val w: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(
        world.saveAccount(Target, Account(nonce = 1)).saveCode(Target, BigCode)
      )
      w.deployedCode.keySet shouldBe Set(kec256(BigCode))
      differential(w, Target) shouldBe UInt256(kec256(BigCode))

    it should "answer the code's hash for code deployed earlier in the transaction (not persisted)" taggedAs (
      UnitTest,
      VMTest,
      ConsensusTest
    ) in new Setup(f):
      val w: InMemoryWorldStateProxy = world.saveAccount(Target, Account(nonce = 1)).saveCode(Target, BigCode)
      w.getCodeAndHash(Target)._2 shouldBe None
      differential(w, Target) shouldBe UInt256(kec256(BigCode))

    it should "answer EmptyCodeHash for code cleared earlier in the transaction over persisted code" taggedAs (
      UnitTest,
      VMTest,
      ConsensusTest
    ) in new Setup(f):
      val persisted: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(
        world.saveAccount(Target, Account(nonce = 1)).saveCode(Target, BigCode)
      )
      differential(persisted.saveCode(Target, ByteString.empty), Target) shouldBe Empty

    it should "answer the hash of a delegation indicator itself, never its delegate's code" taggedAs (
      UnitTest,
      VMTest,
      ConsensusTest
    ) in new Setup(f):
      val delegate: Address = Address(0xde1e)
      val indicator: ByteString = ByteString(Hex.decode("ef0100")) ++ delegate.bytes
      val disabled: ByteString = ByteString(Hex.decode("ef0101")) ++ delegate.bytes
      codeStore.update(Nil, Seq(kec256(indicator) -> indicator)).commit()
      val base: InMemoryWorldStateProxy = world
        .saveAccount(delegate, Account(nonce = 1))
        .saveCode(delegate, BigCode)
        .saveAccount(Target, Account(nonce = 1, codeHash = CodeHash(kec256(indicator))))
      differential(base, Target) shouldBe UInt256(kec256(indicator))
      differential(base.saveCode(Target, disabled), Target) shouldBe UInt256(kec256(disabled))

    it should "answer EmptyCodeHash for a contract whose initcode is running, and its code's hash once deployed" taggedAs (
      UnitTest,
      VMTest,
      ConsensusTest
    ) in new Setup(f):
      differential(world.initialiseAccount(Target), Target) shouldBe Empty

      // The initcode returns EXTCODEHASH(ADDRESS) as the contract's code; the creator then reads EXTCODEHASH of the new
      // contract (code saved in this transaction, not persisted) and copies the deployed code out.
      val result: ProgramResult[InMemoryWorldStateProxy, InMemoryWorldStateProxyStorage] =
        run(world.saveAccount(Owner, Account(nonce = 1)).saveCode(Owner, CreateProgram))
      result.error shouldBe None
      val words: Seq[ByteString] = result.returnData.grouped(32).toSeq
      val created: Address = Address(words(0).takeRight(20))
      UInt256(words(2)) shouldBe Empty
      UInt256(words(1)) shouldBe UInt256(kec256(words(2)))
      UInt256(words(1)) shouldBe oldRule(result.world, created)
      result.world.getCodeAndHash(created)._2 shouldBe None

    it should "answer the code's hash for an account SELFDESTRUCTed earlier in the transaction, and 0 once deleted" taggedAs (
      UnitTest,
      VMTest,
      ConsensusTest
    ) in new Setup(f):
      codeStore.update(Nil, Seq(kec256(SelfDestructCode) -> SelfDestructCode)).commit()
      val pre: InMemoryWorldStateProxy = world
        .saveAccount(Owner, Account(nonce = 1))
        .saveCode(Owner, callThenHash(Target))
        .saveAccount(Target, Account(nonce = 1, balance = 5, codeHash = CodeHash(kec256(SelfDestructCode))))
      val result: ProgramResult[InMemoryWorldStateProxy, InMemoryWorldStateProxyStorage] = run(pre)
      result.error shouldBe None
      // Before EIP-6780 (ETC Spiral) the deletion waits for the end of the transaction; after it (ETH) a contract that
      // existed before the transaction is not deleted at all. Either way the code is there for the rest of the tx.
      result.addressesToDelete.contains(Target) shouldBe !f.config.eip6780Enabled
      UInt256(result.returnData) shouldBe UInt256(kec256(SelfDestructCode))
      UInt256(result.returnData) shouldBe oldRule(result.world, Target)
      differential(result.world.deleteAccount(Target), Target) shouldBe UInt256.Zero

    it should "still throw MissingCodeException for an account whose code is in no store" taggedAs (
      UnitTest,
      VMTest,
      ConsensusTest
    ) in new Setup(f):
      val w: InMemoryWorldStateProxy =
        world.saveAccount(Target, Account(nonce = 1, codeHash = CodeHash(kec256(BigCode))))
      a[MissingCodeException] should be thrownBy oldRule(w, Target)
      a[MissingCodeException] should be thrownBy run(withProgram(w, Target))

  "EXTCODEHASH of code in the store" should "push the account's codeHash, not a hash of the code it read" taggedAs (
    UnitTest,
    VMTest,
    ConsensusTest
  ) in new Setup(etc):
    // A world whose code under a hash is not that hash's preimage cannot arise (the code store checks every read
    // against its key, and persist keys code by its own hash); here it shows which of the two the opcode returns.
    val named: ByteString = kec256(ByteString("not the code"))
    val w: InMemoryWorldStateProxy = world
      .withDeployedCode(Map(named -> BigCode))
      .saveAccount(Target, Account(nonce = 1, codeHash = CodeHash(named)))
    w.getCodeHash(Target) shouldBe named
    UInt256(run(withProgram(w, Target)).returnData) shouldBe UInt256(named)

  "EXTCODEHASH of code deployed earlier and not persisted" should "hash it once for the block, not per call" taggedAs (
    UnitTest,
    VMTest
  ) in new Setup(eth):
    val w: InMemoryWorldStateProxy = world.saveAccount(Target, Account(nonce = 1)).saveCode(Target, BigCode)
    val first: ByteString = w.getCodeHash(Target)
    first shouldBe kec256(BigCode)
    // A fresh hash is a new value each time; the same instance back means nothing was hashed again, here or in a later
    // copy of the world (copies share the block's memos).
    (kec256(BigCode) eq kec256(BigCode)) shouldBe false
    (w.getCodeHash(Target) eq first) shouldBe true
    (w.saveAccount(Absent, Account(balance = 1)).getCodeHash(Target) eq first) shouldBe true

  it should "never answer for other bytes at the same address" taggedAs (UnitTest, VMTest) in new Setup(eth):
    val w: InMemoryWorldStateProxy = world.saveAccount(Target, Account(nonce = 1)).saveCode(Target, BigCode)
    w.getCodeHash(Target) shouldBe kec256(BigCode)
    val flipped = BigCode.toArray
    flipped(0) = (flipped(0) ^ 1).toByte
    val other: ByteString = ByteString(flipped)
    w.saveCode(Target, other).getCodeHash(Target) shouldBe kec256(other)
    // equal bytes held as another value are hashed afresh, and correctly
    val copy: ByteString = ByteString(BigCode.toArray)
    w.saveCode(Target, copy).getCodeHash(Target) shouldBe kec256(BigCode)

  private class Setup(val fork: Fork) extends EphemBlockchainTestSetup:
    val world: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      blockchain.getBackingMptStorage(-1),
      (_: BigInt) => None,
      UInt256.Zero,
      ByteString(MerklePatriciaTrie.EmptyRootHash),
      noEmptyAccounts = fork.config.noEmptyAccounts,
      ethCompatibleStorage = true
    )

    def codeStore = storagesInstance.storages.evmCodeStorage

    def run(w: InMemoryWorldStateProxy): ProgramResult[InMemoryWorldStateProxy, InMemoryWorldStateProxyStorage] =
      new VM[InMemoryWorldStateProxy, InMemoryWorldStateProxyStorage]().run(
        ProgramContext[InMemoryWorldStateProxy, InMemoryWorldStateProxyStorage](
          callerAddr = Caller,
          originAddr = Caller,
          recipientAddr = Some(Owner),
          gasPrice = UInt256.Zero,
          startGas = 10_000_000,
          inputData = ByteString.empty,
          value = UInt256.Zero,
          endowment = UInt256.Zero,
          doTransfer = false,
          blockHeader = fork.header,
          callDepth = 0,
          world = w,
          initialAddressesToDelete = Set.empty,
          evmConfig = fork.config,
          originalWorld = w,
          warmAddresses = Set(Owner, Caller),
          warmStorage = Set.empty
        )
      )

    /** What the VM's EXTCODEHASH pushes for `target` in `w`, checked against the rule it replaced. */
    def differential(w: InMemoryWorldStateProxy, target: Address): UInt256 =
      val result = run(withProgram(w, target))
      withClue(fork.name)(result.error shouldBe None)
      val pushed = UInt256(result.returnData)
      withClue(fork.name)(pushed shouldBe oldRule(w, target))
      pushed

object ExtCodeHashSourceSpec:

  final case class Fork(name: String, config: EvmConfig, header: BlockHeader)

  val Owner: Address = Address(0x0e0e)
  val Caller: Address = Address(0xca11)
  val Target: Address = Address(0x7a7a)
  val Absent: Address = Address(0xab5e)
  val Empty: UInt256 = UInt256(Account.EmptyCodeHash.value)

  /** 24 KiB of fixed pseudo-random bytes: the largest code a contract may have before Amsterdam (EIP-7954 raises it).
    */
  val BigCode: ByteString =
    val r = new scala.util.Random(869)
    ByteString(Array.fill(24 * 1024)(r.nextInt(256).toByte))

  /** CALLER SELFDESTRUCT */
  val SelfDestructCode: ByteString = ByteString(Hex.decode("33ff"))

  private def hex(a: Address): String = Hex.toHexString(a.bytes.toArray)

  /** PUSH20 target EXTCODEHASH, returned as one word. */
  def hashProgram(target: Address): ByteString =
    ByteString(Hex.decode(s"73${hex(target)}3f60005260206000f3"))

  /** CALL target (no value, no data), then [[hashProgram]]. */
  def callThenHash(target: Address): ByteString =
    ByteString(Hex.decode(s"60006000600060006000${"73" + hex(target)}5af150")) ++ hashProgram(target)

  /** CREATE with initcode `ADDRESS EXTCODEHASH` returned as the code; returns (address, EXTCODEHASH of the new
    * contract, its deployed code), three words.
    */
  val CreateProgram: ByteString = ByteString(
    Hex.decode(
      "69303f60005260206000f3" + // PUSH10 initcode
        "600052" + // MSTORE at 0: the initcode is memory[22, 32)
        "600a60166000f0" + // CREATE(value 0, offset 22, size 10)
        "803f602052" + // DUP1 EXTCODEHASH, MSTORE at 32
        "602060006040833c" + // EXTCODECOPY(address, dest 64, offset 0, size 32)
        "600052" + // MSTORE the address at 0
        "60606000f3" // RETURN [0, 96)
    )
  )

  def withProgram(w: InMemoryWorldStateProxy, target: Address): InMemoryWorldStateProxy =
    w.saveAccount(Owner, Account(nonce = 1)).saveCode(Owner, hashProgram(target))

  /** The rule EXTCODEHASH followed before B-869: hash whatever code the world reads. */
  def oldRule(w: InMemoryWorldStateProxy, a: Address): UInt256 =
    if w.isAccountDead(a) then UInt256.Zero
    else
      val code = w.getCode(a)
      if code.isEmpty then UInt256(Account.EmptyCodeHash.value) else UInt256(kec256(code))
