package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.compatible.Assertion
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.ArchiveNodeStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.MptStorageDecorator
import com.chipprbots.ethereum.db.storage.ReadOnlyNodeStorage
import com.chipprbots.ethereum.db.storage.SerializingMptStorage
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.mpt.LeafNode
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingAccountNodeException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingCodeException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingStorageNodeException
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.Generators

class InMemoryWorldStateProxySpec extends AnyFlatSpec with Matchers:

  "InMemoryWorldStateProxy" should "allow to create and retrieve an account" taggedAs (
    UnitTest,
    StateTest
  ) in new TestSetup:
    worldState.newEmptyAccount(address1).accountExists(address1) shouldBe true

  it should "allow to save and retrieve code" taggedAs (UnitTest, StateTest) in new TestSetup:
    val code: ByteString = Generators.getByteStringGen(1, 100).sample.get
    worldState.saveCode(address1, code).getCode(address1) shouldEqual code

  it should "allow to save and get storage" taggedAs (UnitTest, StateTest) in new TestSetup:
    val addr: BigInt = Generators.getUInt256Gen().sample.getOrElse(UInt256.MaxValue).toBigInt
    val value: BigInt = Generators.getUInt256Gen().sample.getOrElse(UInt256.MaxValue).toBigInt

    val storage: InMemoryWorldStateProxyStorage = worldState
      .getStorage(address1)
      .store(addr, value)

    worldState.saveStorage(address1, storage).getStorage(address1).load(addr) shouldEqual value

  it should "allow to transfer value to other address" taggedAs (UnitTest, StateTest) in new TestSetup:
    val account: Account = Account(0, 100)
    val toTransfer: UInt256 = account.balance - 20
    val finalWorldState: InMemoryWorldStateProxy = worldState
      .saveAccount(address1, account)
      .newEmptyAccount(address2)
      .transfer(address1, address2, UInt256(toTransfer))

    finalWorldState.getGuaranteedAccount(address1).balance shouldEqual (account.balance - toTransfer)
    finalWorldState.getGuaranteedAccount(address2).balance shouldEqual toTransfer

  it should "not store within contract store if value is zero" in new TestSetup:
    val account: Account = Account(0, 100)
    val worldStateWithAnAccount: InMemoryWorldStateProxy = worldState.saveAccount(address1, account)
    val persistedWorldStateWithAnAccount: InMemoryWorldStateProxy =
      InMemoryWorldStateProxy.persistState(worldStateWithAnAccount)

    val persistedWithContractStorageValue: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(
      persistedWorldStateWithAnAccount.saveStorage(
        address1,
        worldState
          .getStorage(address1)
          .store(UInt256.One, UInt256.Zero)
      )
    )
    persistedWorldStateWithAnAccount.stateRootHash shouldEqual persistedWithContractStorageValue.stateRootHash

  it should "storing a zero on a contract store position should remove it from the underlying tree" in new TestSetup:
    val account: Account = Account(0, 100)
    val worldStateWithAnAccount: InMemoryWorldStateProxy = worldState.saveAccount(address1, account)
    val persistedWorldStateWithAnAccount: InMemoryWorldStateProxy =
      InMemoryWorldStateProxy.persistState(worldStateWithAnAccount)

    val persistedWithContractStorageValue: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(
      persistedWorldStateWithAnAccount.saveStorage(
        address1,
        worldState
          .getStorage(address1)
          .store(UInt256.One, UInt256.One)
      )
    )
    persistedWorldStateWithAnAccount.stateRootHash.equals(
      persistedWithContractStorageValue.stateRootHash
    ) shouldBe false

    val persistedWithZero: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(
      persistedWorldStateWithAnAccount.saveStorage(
        address1,
        worldState
          .getStorage(address1)
          .store(UInt256.One, UInt256.Zero)
      )
    )

    persistedWorldStateWithAnAccount.stateRootHash shouldEqual persistedWithZero.stateRootHash

  it should "be able to persist changes and continue working after that" in new TestSetup:

    val account: Account = Account(0, 100)
    val addr = UInt256.Zero.toBigInt
    val value = UInt256.MaxValue.toBigInt
    val code: ByteString = ByteString(Hex.decode("deadbeefdeadbeefdeadbeef"))

    val validateInitialWorld: InMemoryWorldStateProxy => Assertion = (ws: InMemoryWorldStateProxy) =>
      ws.accountExists(address1) shouldEqual true
      ws.accountExists(address2) shouldEqual true
      ws.getCode(address1) shouldEqual code
      ws.getStorage(address1).load(addr) shouldEqual value
      ws.getGuaranteedAccount(address1).balance shouldEqual 0
      ws.getGuaranteedAccount(address2).balance shouldEqual account.balance

    // Update WS with some data
    val afterUpdatesWorldState: InMemoryWorldStateProxy = worldState
      .saveAccount(address1, account)
      .saveCode(address1, code)
      .saveStorage(
        address1,
        worldState
          .getStorage(address1)
          .store(addr, value)
      )
      .newEmptyAccount(address2)
      .transfer(address1, address2, UInt256(account.balance))

    validateInitialWorld(afterUpdatesWorldState)

    // Persist and check
    val persistedWorldState: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(afterUpdatesWorldState)
    validateInitialWorld(persistedWorldState)

    // Commit the code, as the path that commits a block's state does (persisting a world writes none, B-230)
    InMemoryWorldStateProxy.deployedCodeWrite(persistedWorldState).foreach(_.commit())

    // Create a new WS instance based on storages and new root state and check
    val newWorldState: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      scratchState,
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      persistedWorldState.stateRootHash,
      noEmptyAccounts = true,
      ethCompatibleStorage = true
    )

    validateInitialWorld(newWorldState)

    // Update this new WS check everything is ok
    val updatedNewWorldState: InMemoryWorldStateProxy =
      newWorldState.transfer(address2, address1, UInt256(account.balance))
    updatedNewWorldState.getGuaranteedAccount(address1).balance shouldEqual account.balance
    updatedNewWorldState.getGuaranteedAccount(address2).balance shouldEqual 0
    updatedNewWorldState.getStorage(address1).load(addr) shouldEqual value

    // Persist and check again
    val persistedNewWorldState: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(updatedNewWorldState)

    persistedNewWorldState.getGuaranteedAccount(address1).balance shouldEqual account.balance
    persistedNewWorldState.getGuaranteedAccount(address2).balance shouldEqual 0
    persistedNewWorldState.getStorage(address1).load(addr) shouldEqual value

  // B-230: a world that is thrown away (eth_call, an estimate, a simulation, a trace, a build, a block that fails) is
  // persisted too, and used to write every contract it deployed to the code store.
  it should "keep the code it persists out of the code store, and read it from the world" taggedAs (
    UnitTest,
    StateTest
  ) in new TestSetup:
    val code: ByteString = ByteString(Hex.decode("6001600055deadbeef"))
    val codeHash: ByteString = kec256(code)
    val persisted: InMemoryWorldStateProxy =
      InMemoryWorldStateProxy.persistState(worldState.newEmptyAccount(address1).saveCode(address1, code))

    storagesInstance.storages.evmCodeStorage.get(codeHash) shouldBe None
    persisted.getGuaranteedAccount(address1).codeHash.value shouldEqual codeHash
    persisted.getCode(address1) shouldEqual code
    persisted.getCodeAndHash(address1) shouldEqual ((code, Some(codeHash)))
    persisted.getCodeSize(address1) shouldEqual code.length
    persisted.deployedCode shouldEqual Map(codeHash -> code)

    // kept through a later transaction's persist, and through the deletion of the account (content-addressed)
    val later: InMemoryWorldStateProxy =
      InMemoryWorldStateProxy.persistState(persisted.deleteAccount(address1).newEmptyAccount(address2))
    later.deployedCode shouldEqual Map(codeHash -> code)
    storagesInstance.storages.evmCodeStorage.get(codeHash) shouldBe None

  it should "write the code it persisted only through deployedCodeWrite, where a world over the store reads it" taggedAs (
    UnitTest,
    StateTest
  ) in new TestSetup:
    val code: ByteString = ByteString(Hex.decode("6002600155cafe"))
    val codeHash: ByteString = kec256(code)
    InMemoryWorldStateProxy.deployedCodeWrite(worldState) shouldBe None
    val persisted: InMemoryWorldStateProxy =
      InMemoryWorldStateProxy.persistState(worldState.newEmptyAccount(address1).saveCode(address1, code))
    // a world read from the store without the code throws, as missing code must
    val fresh: () => InMemoryWorldStateProxy = () =>
      InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        scratchState,
        (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
        UInt256.Zero,
        persisted.stateRootHash,
        noEmptyAccounts = false,
        ethCompatibleStorage = true
      )
    assertThrows[MissingCodeException](fresh().getCode(address1))

    InMemoryWorldStateProxy.deployedCodeWrite(persisted).foreach(_.commit())
    storagesInstance.storages.evmCodeStorage.get(codeHash) shouldBe Some(code)
    fresh().getCode(address1) shouldEqual code

  it should "be able to do transfers with the same origin and destination" in new TestSetup:
    val account: Account = Account(0, 100)
    val toTransfer: UInt256 = account.balance - 20
    val finalWorldState: InMemoryWorldStateProxy = worldState
      .saveAccount(address1, account)
      .transfer(address1, address1, UInt256(toTransfer))

    finalWorldState.getGuaranteedAccount(address1).balance shouldEqual account.balance

  it should "not allow transfer to create empty accounts post EIP161" in new TestSetup:
    val account: Account = Account(0, 100)
    val zeroTransfer = UInt256.Zero
    val nonZeroTransfer: UInt256 = account.balance - 20

    val worldStateAfterEmptyTransfer: InMemoryWorldStateProxy = postEIP161WorldState
      .saveAccount(address1, account)
      .transfer(address1, address2, zeroTransfer)

    worldStateAfterEmptyTransfer.getGuaranteedAccount(address1).balance shouldEqual account.balance
    worldStateAfterEmptyTransfer.getAccount(address2) shouldBe None

    val finalWorldState: InMemoryWorldStateProxy =
      worldStateAfterEmptyTransfer.transfer(address1, address2, nonZeroTransfer)

    finalWorldState.getGuaranteedAccount(address1).balance shouldEqual account.balance - nonZeroTransfer

    val secondAccount: Account = finalWorldState.getGuaranteedAccount(address2)
    secondAccount.balance shouldEqual nonZeroTransfer
    secondAccount.nonce shouldEqual UInt256.Zero

  it should "correctly mark touched accounts post EIP161" in new TestSetup:
    val account: Account = Account(0, 100)
    val zeroTransfer = UInt256.Zero
    val nonZeroTransfer: UInt256 = account.balance - 80

    val worldAfterSelfTransfer: InMemoryWorldStateProxy = postEIP161WorldState
      .saveAccount(address1, account)
      .transfer(address1, address1, nonZeroTransfer)

    val worldStateAfterFirstTransfer: InMemoryWorldStateProxy = worldAfterSelfTransfer
      .transfer(address1, address2, zeroTransfer)

    val worldStateAfterSecondTransfer: InMemoryWorldStateProxy = worldStateAfterFirstTransfer
      .transfer(address1, address3, nonZeroTransfer)

    worldStateAfterSecondTransfer.touchedAccounts should contain theSameElementsAs Set(address1, address3)

  it should "update touched accounts using keepPrecompieContract method" in new TestSetup:
    val account: Account = Account(0, 100)
    val zeroTransfer = UInt256.Zero
    val nonZeroTransfer: UInt256 = account.balance - 80

    val precompiledAddress: Address = Address(3)

    val worldAfterSelfTransfer: InMemoryWorldStateProxy = postEIP161WorldState
      .saveAccount(precompiledAddress, account)
      .transfer(precompiledAddress, precompiledAddress, nonZeroTransfer)

    val worldStateAfterFirstTransfer: InMemoryWorldStateProxy = worldAfterSelfTransfer
      .saveAccount(address1, account)
      .transfer(address1, address2, zeroTransfer)

    val worldStateAfterSecondTransfer: InMemoryWorldStateProxy = worldStateAfterFirstTransfer
      .transfer(address1, address3, nonZeroTransfer)

    val postEip161UpdatedWorld: InMemoryWorldStateProxy =
      postEIP161WorldState.keepPrecompileTouched(worldStateAfterSecondTransfer)

    postEip161UpdatedWorld.touchedAccounts should contain theSameElementsAs Set(precompiledAddress)

  it should "correctly determine if account is dead" in new TestSetup:
    val emptyAccountWorld: InMemoryWorldStateProxy = worldState.newEmptyAccount(address1)

    emptyAccountWorld.accountExists(address1) shouldBe true
    emptyAccountWorld.isAccountDead(address1) shouldBe true

    emptyAccountWorld.accountExists(address2) shouldBe false
    emptyAccountWorld.isAccountDead(address2) shouldBe true

  it should "remove all ether from existing account" in new TestSetup:
    val startValue = 100

    val account: Account = Account(UInt256.One, startValue)
    ByteString(Hex.decode("deadbeefdeadbeefdeadbeef"))

    val initialWorld: InMemoryWorldStateProxy =
      InMemoryWorldStateProxy.persistState(worldState.saveAccount(address1, account))

    val worldAfterEtherRemoval: InMemoryWorldStateProxy = initialWorld.removeAllEther(address1)

    val acc1: Account = worldAfterEtherRemoval.getGuaranteedAccount(address1)

    acc1.nonce shouldEqual UInt256.One
    acc1.balance shouldEqual UInt256.Zero

  it should "get changed account from not persisted read only world" in new TestSetup:
    val account: Account = Account(0, 100)

    val worldStateWithAnAccount: InMemoryWorldStateProxy = worldState.saveAccount(address1, account)

    val persistedWorldStateWithAnAccount: InMemoryWorldStateProxy =
      InMemoryWorldStateProxy.persistState(worldStateWithAnAccount)

    val readWorldState: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      new SerializingMptStorage(ReadOnlyNodeStorage(new ArchiveNodeStorage(scratchNodes))),
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      persistedWorldStateWithAnAccount.stateRootHash,
      noEmptyAccounts = false,
      ethCompatibleStorage = false
    )

    readWorldState.getAccount(address1) shouldEqual Some(account)

    val changedAccount: Account = account.copy(balance = 90)

    val changedReadState: InMemoryWorldStateProxy = readWorldState
      .saveAccount(address1, changedAccount)

    val changedReadWorld: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(
      changedReadState
    )

    assertThrows[MPTException] {
      val newReadWorld = InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        new SerializingMptStorage(ReadOnlyNodeStorage(new ArchiveNodeStorage(scratchNodes))),
        (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
        UInt256.Zero,
        changedReadWorld.stateRootHash,
        noEmptyAccounts = false,
        ethCompatibleStorage = false
      )

      newReadWorld.getAccount(address1) shouldEqual Some(changedAccount)
    }

    changedReadState.getAccount(address1) shouldEqual Some(changedAccount)

  // spec 022 T062: on Mordor a corrupt account leaf failed import as a decode error ("Invalid Node", or an out-of-bounds
  // read), or decoded (0x80) and read as no account at all. It is a missing account node, so the importer fetches it.
  it should "read a corrupt account leaf as a missing account node, with the leaf's hash" taggedAs (
    UnitTest,
    StateTest
  ) in new TestSetup:
    val root: ByteString = InMemoryWorldStateProxy
      .persistState(worldState.saveAccount(address1, Account(0, 100)).saveAccount(address2, Account(0, 200)))
      .stateRootHash
    val leafHash: ByteString =
      MerklePatriciaTrie[Address, Account](root.toArray, scratchState)(using
        Address.hashedAddressEncoder,
        Account.accountSerializer
      ).getProof(address1).flatMap(_.lastOption) match
        case Some(leaf: LeafNode) => ByteString(leaf.hash)
        case other                => fail(s"no account leaf for address1: $other")
    leafHash should not be root

    Seq(Array(0x01.toByte), Array(0xc1.toByte), Array(0x80.toByte)).foreach { junk =>
      scratchNodes.put(leafHash, junk)
      val fresh = InMemoryWorldStateProxy(
        storagesInstance.storages.evmCodeStorage,
        scratchState,
        (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
        UInt256.Zero,
        root,
        noEmptyAccounts = false,
        ethCompatibleStorage = true
      )
      withClue(s"0x${Hex.toHexString(junk)}: ") {
        val thrown = intercept[MissingAccountNodeException](fresh.getAccount(address1))
        thrown.hash shouldBe leafHash
        thrown.accountAddress shouldBe address1.bytes
        thrown.location shouldBe defined
      }
    }

  // B-075: a write that meets a corrupt node of a storage trie said no account and no position, so the importer asked
  // for the node by hash alone, which no peer serves.
  it should "say a corrupt node met while persisting a storage trie as that account's, with its position" taggedAs (
    UnitTest,
    StateTest
  ) in new TestSetup:
    val first: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(
      worldState
        .saveAccount(address1, Account(0, 100))
        .saveStorage(address1, worldState.getStorage(address1).store(BigInt(1), BigInt(10)))
    )
    // The storage is told to replace a node of the trie, and cannot: its wrapper does not unwrap.
    var replacedAt: Option[ByteString] = None
    class FailingReplace(val underlying: MptStorage) extends MptStorageDecorator:
      protected def decorate(scoped: MptStorage): MptStorage = new FailingReplace(scoped)
      override protected def update(newRoot: Option[MptNode], removals: MptStorageDecorator.Removals): Option[MptNode] =
        removals match
          case MptStorageDecorator.Removals.Positioned(replaced, _) if replaced.nonEmpty =>
            val (path, node) = replaced.last
            replacedAt = Some(ByteString(path.toHexPrefix))
            throw new MerklePatriciaTrie.CorruptNodeException(ByteString(node.hash), "wrapper does not unwrap")
          case _ => super.update(newRoot, removals)
    val failing: MptStorage = new FailingReplace(scratchState)
    val again: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      failing,
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      first.stateRootHash,
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )

    val thrown: MissingStorageNodeException = intercept[MerklePatriciaTrie.MissingStorageNodeException](
      InMemoryWorldStateProxy.persistState(
        again.saveStorage(address1, again.getStorage(address1).store(BigInt(2), BigInt(20)))
      )
    )

    thrown.accountAddress shouldBe address1.bytes
    replacedAt shouldBe defined
    thrown.location shouldBe replacedAt

  it should "properly handle address collision during initialisation" in new TestSetup:
    // This is a known test vector from Ethereum/ETC general state tests
    // The address is computed as keccak256(rlp([calling_address, 0]))
    val alreadyExistingAddress: Address = Address("0x6295ee1b4f6dd65047762f924ecd367c17eabf8f")
    val accountBalance = 100

    val callingAccount: Address = Address("0xa94f5374fce5edbc8e2a8697c15331677e6ebf0b")

    val world1: InMemoryWorldStateProxy = InMemoryWorldStateProxy.persistState(
      worldState
        .saveAccount(alreadyExistingAddress, Account.empty().increaseBalance(accountBalance))
        .saveAccount(callingAccount, Account.empty().increaseNonce())
        .saveStorage(alreadyExistingAddress, worldState.getStorage(alreadyExistingAddress).store(0, 1))
    )

    val world2: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      scratchState,
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      world1.stateRootHash,
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )

    world2.getStorage(alreadyExistingAddress).load(0) shouldEqual 1

    val collidingAddress: Address = world2.createAddress(callingAccount)

    collidingAddress shouldEqual alreadyExistingAddress

    val world3: InMemoryWorldStateProxy =
      InMemoryWorldStateProxy.persistState(world2.initialiseAccount(collidingAddress))

    world3.getGuaranteedAccount(collidingAddress).balance shouldEqual accountBalance
    world3.getGuaranteedAccount(collidingAddress).nonce shouldEqual blockchainConfig.accountStartNonce
    world3.getStorage(collidingAddress).load(0) shouldEqual 0

  trait TestSetup extends EphemBlockchainTestSetup:
    val postEip161Config: EvmConfig =
      EvmConfig.PostEIP161ConfigBuilder(com.chipprbots.ethereum.vm.Fixtures.blockchainConfig)

    val worldState: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      scratchState,
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString(MerklePatriciaTrie.EmptyRootHash),
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )

    val postEIP161WorldState: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      scratchState,
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString(MerklePatriciaTrie.EmptyRootHash),
      noEmptyAccounts = postEip161Config.noEmptyAccounts,
      ethCompatibleStorage = false
    )

    val address1: Address = Address(0x123456)
    val address2: Address = Address(0xabcdef)
    val address3: Address = Address(0xfedcba)
