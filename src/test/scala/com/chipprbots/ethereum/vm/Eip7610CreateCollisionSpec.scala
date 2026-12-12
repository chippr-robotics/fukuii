package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.Fixtures.Blocks as BlockFixtures
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.ArchiveNodeStorage
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.NodeStorage
import com.chipprbots.ethereum.db.storage.SerializingMptStorage
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostShanghai
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxyStorage
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.testing.Tags.*

import Fixtures.blockchainConfig

/** A CREATE whose target address has storage but a zero nonce and no code is NOT an address collision, on any chain or
  * fork: the rule is EIP-684's alone (nonce or code). ETH applied EIP-7610's storage condition until B-723 (2026-12-12,
  * the owner's decision to follow go-ethereum master, which has dropped it); ETC never did (core-geth). The creation
  * goes ahead and the new contract starts with an empty storage: the old trie is replaced whole (yellow paper, eq. 79;
  * execution-specs `process_create_message` calls `destroy_storage`).
  */
class Eip7610CreateCollisionSpec extends AnyWordSpec with Matchers:

  private val powHeader: BlockHeader = BlockFixtures.ValidBlock.header
  private val posHeader: BlockHeader =
    powHeader.copy(
      difficulty = Difficulty.Zero,
      extraFields = HefPostShanghai(BigInt(1_000_000_000), BlockHeader.EmptyMpt)
    )
  private val creator: Address = Address(0xca11)
  private val startGas: BigInt = 1_000_000
  private val OldSlot0: BigInt = 7

  /** initcode: slot 1 := SLOAD(0) + 1; STOP. Slot 1 ends at 8 if the new contract saw the old storage, at 1 if not. */
  private val initCode: ByteString = Assembly(PUSH1, 0, SLOAD, PUSH1, 1, ADD, PUSH1, 1, SSTORE, STOP).code

  private type W = InMemoryWorldStateProxy
  private type S = InMemoryWorldStateProxyStorage

  /** The creator (nonce 1) and the CREATE target: zero nonce, no code, slot 0 = 7, persisted so its storage root is
    * set.
    */
  private def world(noEmptyAccounts: Boolean): (W, Address) =
    val empty = InMemoryWorldStateProxy(
      new EvmCodeStorage(EphemDataSource()),
      new SerializingMptStorage(new ArchiveNodeStorage(new NodeStorage(EphemDataSource()))),
      (_: BigInt) => None,
      UInt256.Zero,
      ByteString(MerklePatriciaTrie.EmptyRootHash),
      noEmptyAccounts = noEmptyAccounts,
      ethCompatibleStorage = true
    )
    val withCreator = empty.saveAccount(creator, Account(nonce = 1, balance = 1000))
    val target = withCreator.createAddress(creator)
    val withTarget = withCreator.saveAccount(target, Account())
    val stored = withTarget.saveStorage(target, withTarget.getStorage(target).store(BigInt(0), OldSlot0))
    val persisted = InMemoryWorldStateProxy.persistState(stored)
    val account = persisted.getAccount(target)
    account.map(_.nonce) shouldBe Some(UInt256.Zero)
    account.map(_.codeHash) shouldBe Some(Account.EmptyCodeHash)
    account.map(_.storageRoot) should not be Some(Account.EmptyStorageRootHash)
    (persisted, target)

  private def run(config: EvmConfig, header: BlockHeader): (ProgramResult[W, S], Address) =
    val (w, target) = world(noEmptyAccounts = true)
    val result = new VM[W, S].run(
      ProgramContext(
        callerAddr = creator,
        originAddr = creator,
        recipientAddr = None, // contract-creation transaction
        gasPrice = 1,
        startGas = startGas,
        inputData = initCode,
        value = UInt256.Zero,
        endowment = UInt256.Zero,
        doTransfer = true,
        blockHeader = header,
        callDepth = 0,
        world = w,
        initialAddressesToDelete = Set(),
        evmConfig = config,
        originalWorld = w,
        warmAddresses = Set(creator),
        warmStorage = Set.empty
      )
    )
    (result, target)

  private def createsOverTheStorage(config: EvmConfig, header: BlockHeader): Unit =
    val (result, target) = run(config, header)
    result.error shouldBe None
    result.gasRemaining should be > BigInt(0)
    val storage = result.world.getStorage(target)
    storage.load(BigInt(1)) shouldBe BigInt(1) // SLOAD(0) read 0, not the old 7
    storage.load(BigInt(0)) shouldBe BigInt(0) // the old slot is gone
    result.world.getAccount(target).map(_.nonce) shouldBe Some(UInt256.One) // EIP-161: a new contract starts at 1

  "CREATE onto an address with storage but no nonce/code" should {

    "succeed on ETH before Paris (Byzantium rules, PoW header), the new contract not seeing the old storage" taggedAs (
      UnitTest,
      VMTest,
      ConsensusTest
    ) in {
      powHeader.isPoS shouldBe false
      createsOverTheStorage(EvmConfig.ByzantiumConfigBuilder(blockchainConfig.copy(isEthereum = true)), powHeader)
    }

    "succeed on ETH after the merge (London rules, PoS header), the new contract not seeing the old storage" taggedAs (
      UnitTest,
      VMTest,
      ConsensusTest
    ) in {
      posHeader.isPoS shouldBe true
      createsOverTheStorage(EvmConfig.LondonConfigBuilder(blockchainConfig.copy(isEthereum = true)), posHeader)
    }

    "succeed on ETC (Atlantis rules), matching core-geth, the new contract not seeing the old storage" taggedAs (
      UnitTest,
      VMTest,
      ConsensusTest
    ) in {
      createsOverTheStorage(EvmConfig.AtlantisConfigBuilder(blockchainConfig.copy(isEthereum = false)), powHeader)
    }
  }
