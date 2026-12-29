package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import scala.util.Random

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.MptStorageDecorator
import com.chipprbots.ethereum.db.storage.MptStorageDecorator.Removals
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.mpt.PositionTestKit.ReferenceStore
import com.chipprbots.ethereum.testing.Tags.*

/** B-1257: a world is persisted after each transaction, and writes only the storage tries changed since the last time,
  * not every one the block has written. The reference here is a world opened anew from the state root for every
  * transaction: it holds no trie of an earlier one, so there is nothing for it to skip.
  */
class PersistChangedStorageSpec extends AnyFlatSpec with Matchers:
  import PathStateTestKit.*

  private val addresses: Vector[Address] = (1 to 12).map(i => Address(BigInt(0xc0de00) + i)).toVector

  private def opened(world: World, address: Address): World =
    if world.getAccount(address).isDefined then world else world.saveAccount(address, Account(0, 1))

  private def stored(world: World, address: Address, slots: (Int, Int)*): World = withSlots(address, slots)(world)

  /** One step of a transaction, drawn from what execution does to accounts and their storage. */
  private def step(r: Random)(world: World): World =
    val address = addresses(r.nextInt(addresses.size))
    val there = opened(world, address)
    val account = there.getGuaranteedAccount(address)
    r.nextInt(10) match
      case 0 | 1 | 2 => stored(there, address, Seq.fill(3)(r.nextInt(12) -> r.nextInt(4))*) // a 0 deletes the slot
      case 3         => there.saveAccount(address, account.copy(nonce = account.nonce + 1))
      case 4         => there.saveAccount(address, account.increaseBalance(UInt256(5)))
      case 5         => there.saveStorage(address, there.getStorage(address)) // held, nothing written
      case 6 => // written with the value it has
        val slot = BigInt(r.nextInt(12))
        there.saveStorage(address, there.getStorage(address).store(slot, there.getStorage(address).load(slot)))
      case 7 =>
        val gone = there.deleteAccount(address)
        if r.nextBoolean() then gone else stored(gone.saveAccount(address, Account(1, 9)), address, 3 -> 1)
      case 8 =>
        val created = there.initialiseAccount(address)
        if r.nextBoolean() then created else stored(created, address, 4 -> 2)
      case _ =>
        // a frame that reverts: its world is thrown away
        stored(there.deleteAccount(address).saveAccount(address, Account(3, 3)), address, 1 -> 3): Unit
        there.saveCode(address, ByteString(r.nextInt(100).toByte, 1.toByte))

  private def sameAsReopened(storageOf: () => MptStorage): Unit =
    (1 to 40).foreach { seed =>
      val r = new Random(seed)
      val (held, reference) = (storageOf(), storageOf())
      val (codes, referenceCodes) = (new EvmCodeStorage(EphemDataSource()), new EvmCodeStorage(EphemDataSource()))
      (1 to 25).foldLeft((worldOver(held, EmptyRoot, codes), EmptyRoot)) { case ((world, root), tx) =>
        val transaction = r.nextLong()
        def run(on: World): World =
          val steps = new Random(transaction)
          InMemoryWorldStateProxy.persistStateAndWriteCode((1 to 3).foldLeft(on)((w, _) => step(steps)(w)))
        val after = run(world)
        val expected = run(worldOver(reference, root, referenceCodes))
        withClue(s"seed $seed, transaction $tx: ") {
          after.stateRootHash shouldBe expected.stateRootHash
          // what makes the skip right: a trie the world holds is the one its account names
          after.contractStorages.foreach { case (address, trie) =>
            ByteString(trie.inner.getRootHash) shouldBe after.getGuaranteedAccount(address).storageRoot.value
          }
          addresses.foreach { address =>
            (0 until 12).foreach { slot =>
              after.getStorage(address).load(BigInt(slot)) shouldBe expected.getStorage(address).load(BigInt(slot))
            }
          }
        }
        (after, expected.stateRootHash)
      }
    }

  "A world persisted after each transaction" should
    "have the state of one opened anew for each, over nodes by hash" taggedAs UnitTest in
    sameAsReopened(() => new ReferenceStore)

  it should "have the state of one opened anew for each, over nodes by position" taggedAs UnitTest in
    sameAsReopened(() => PathMptStorage.throwaway(StateView.ofNothing))

  it should "write nothing for a contract the transaction did not change" taggedAs UnitTest in {
    val codes = new EvmCodeStorage(EphemDataSource())
    var writes = 0
    final class Counting(override protected val underlying: MptStorage) extends MptStorageDecorator:
      override protected def decorate(scoped: MptStorage): MptStorage = new Counting(scoped)
      override protected def update(newRoot: Option[MptNode], removals: Removals): Option[MptNode] =
        writes += 1
        super.update(newRoot, removals)
    val start = addresses.foldLeft(worldOver(new Counting(new ReferenceStore), EmptyRoot, codes)) { (world, address) =>
      stored(world, address, 1 -> 1, 2 -> 2)
    }
    val held = InMemoryWorldStateProxy.persistState(start)
    held.contractStorages.size shouldBe addresses.size

    writes = 0
    InMemoryWorldStateProxy.persistState(held): Unit
    writes shouldBe 0

    // one slot of one contract: its storage trie once, the account trie once
    InMemoryWorldStateProxy.persistState(stored(held, addresses.head, 1 -> 7)): Unit
    writes shouldBe 2
  }
