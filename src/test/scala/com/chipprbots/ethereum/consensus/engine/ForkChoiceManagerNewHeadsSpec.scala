package com.chipprbots.ethereum.consensus.engine

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.EphemOnTheHashLayout
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.domain.CanonicalHeadLock
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.ledger.MovedBlocks
import com.chipprbots.ethereum.testing.Tags.*

/** B-245: a fork choice tells the block topic's publisher of each block it makes canonical, the last as the head, so
  * that `eth_subscribe logs` sees every adopted block and `newHeads` the head the Engine API makes (BlockImporter, the
  * other publisher, is never reached by it).
  *
  * The publisher is called synchronously on the fork choice's thread, so the recording needs no waiting.
  */
class ForkChoiceManagerNewHeadsSpec extends AnyFlatSpec with Matchers:

  trait Fixture extends EphemBlockchainTestSetup:
    @volatile var told: Vector[Block] = Vector.empty
    @volatile var toldAsHead: Vector[Boolean] = Vector.empty
    @volatile var toldUnderTheLock: Vector[Boolean] = Vector.empty
    @volatile var toldRemoved: Vector[Seq[Block]] = Vector.empty
    @volatile var toldMadeCanonical: Vector[Boolean] = Vector.empty

    lazy val fcm = new ForkChoiceManager(
      blockchainReader,
      blockchainWriter,
      onNewCanonical = event =>
        told :+= event.block
        toldRemoved :+= event.removed
        toldAsHead :+= event.head
        toldMadeCanonical :+= event.madeCanonical
        toldUnderTheLock :+= CanonicalHeadLock.isHeldByCurrentThread
    )

    def header(number: Int, parent: Option[BlockHeader], salt: Int): BlockHeader =
      BlockHeader(
        parentHash = BlockHash(parent.map(_.hash.value).getOrElse(ByteString(new Array[Byte](32)))),
        ommersHash = BlockHash(BlockHeader.EmptyOmmers),
        beneficiary = ByteString(new Array[Byte](20)),
        stateRoot = TrieRoot(BlockHeader.EmptyMpt),
        transactionsRoot = TrieRoot(BlockHeader.EmptyMpt),
        receiptsRoot = TrieRoot(BlockHeader.EmptyMpt),
        logsBloom = BloomFilter.Empty,
        difficulty = Difficulty.Zero,
        number = BlockNumber(number),
        gasLimit = GasAmount(30000000),
        gasUsed = GasAmount(0),
        unixTimestamp = Timestamp(1700000000L + number),
        extraData = ByteString(salt.toByte),
        mixHash = BlockHash(ByteString(new Array[Byte](32))),
        nonce = ByteString(new Array[Byte](8)),
        extraFields = HefPostOlympia(BigInt("1000000000"))
      )

    def blockOf(h: BlockHeader): Block = Block(h, BlockBody.empty)

    // canonical: genesis, a1. On a1: a2, a3, a4 (stored by hash only, as newPayload stores them). On genesis: s1, s2.
    val genesis: BlockHeader = header(0, None, 0)
    val a1: BlockHeader = header(1, Some(genesis), 0)
    val a2: BlockHeader = header(2, Some(a1), 0)
    val a3: BlockHeader = header(3, Some(a2), 0)
    val a4: BlockHeader = header(4, Some(a3), 0)
    val s1: BlockHeader = header(1, Some(genesis), 1)
    val s2: BlockHeader = header(2, Some(s1), 1)

    if fixtureOnPositions then
      holdState(blockOf(genesis))
      commitExecuted(blockOf(a1), ChainWeight.zero)
      Seq(a2, a3, a4, s1, s2).foreach(h => commitExecuted(blockOf(h), ChainWeight.zero, apart = true))
    else
      Seq(genesis, a1).foreach(h => blockchainWriter.storeBlock(blockOf(h)).commit())
      Seq(a2, a3, a4, s1, s2).foreach(h => blockchainWriter.storeBlockByHashOnly(blockOf(h)).commit())
      storagesInstance.storages.appStateStorage.putBestBlockInfo(BlockInfo(a1.hash.value, 1)).commit()

    def choose(head: BlockHeader): Either[ForkChoiceManager.Refusal, Unit] =
      fcm.applyForkChoiceState(ForkChoiceState(head.hash.value, ByteString.empty, ByteString.empty))

    def toldHashes: Seq[ByteString] = told.map(_.header.hash.value)

  "ForkChoiceManager" should "tell the publisher of the new head a forkchoiceUpdated moves to" taggedAs UnitTest in new Fixture:
    choose(a2) shouldBe Right(())
    toldHashes shouldBe Seq(a2.hash.value)

  it should "tell of every block a jump of several makes canonical, lowest first, only the last as the head" taggedAs UnitTest in new Fixture:
    choose(a4) shouldBe Right(())
    toldHashes shouldBe Seq(a2, a3, a4).map(_.hash.value)
    // logs for each, newHeads for the head only: go-ethereum's SetCanonical sends one ChainEvent, for the head
    toldAsHead shouldBe Vector(false, false, true)

  it should "tell of the new branch's blocks on a reorg, and not of the ones it leaves" taggedAs UnitTest in new Fixture:
    choose(s2) shouldBe Right(())
    toldHashes shouldBe Seq(s1, s2).map(_.hash.value)
    toldAsHead shouldBe Vector(false, true)
    blockchainReader.getCanonicalHashByNumber(1) shouldBe Some(s1.hash)

  it should "tell the blocks a reorg drops with the first block of the new branch, oldest first (B-1060)" taggedAs UnitTest in new Fixture:
    // a2 is canonical on top of a1; s1, s2 replace a1 (and a2)
    choose(a2) shouldBe Right(())
    toldRemoved = Vector.empty
    told = Vector.empty
    choose(s2) shouldBe Right(())
    toldHashes shouldBe Seq(s1, s2).map(_.hash.value)
    toldRemoved.map(_.map(_.header.hash.value)) shouldBe Vector(Seq(a1, a2).map(_.hash.value), Seq.empty)

  it should "not tell as dropped a block newPayload indexed above the old best that was never the head (B-1060)" taggedAs UnitTest in new Fixture
    with EphemOnTheHashLayout:
    // a2 is indexed (as newPayload's storeBlock leaves it) but the best block is a1
    blockchainWriter.storeBlock(blockOf(a2)).commit()
    blockchainReader.getCanonicalHashByNumber(2) shouldBe Some(a2.hash)
    choose(s2) shouldBe Right(())
    toldHashes shouldBe Seq(s1, s2).map(_.hash.value)
    toldRemoved.map(_.map(_.header.hash.value)) shouldBe Vector(Seq(a1.hash.value), Seq.empty)

  it should "tell no dropped blocks of a move that extends the chain (B-1060)" taggedAs UnitTest in new Fixture:
    choose(a3) shouldBe Right(())
    toldRemoved shouldBe Vector.fill(2)(Seq.empty)
    toldMadeCanonical shouldBe Vector(true, true)

  // B-1068: a move down to an ancestor drops blocks and makes none canonical. It is told with the head it leaves, which
  // is canonical already (its logs are not sent again), as the new head: go-ethereum's SetCanonical sends the removed
  // logs of its reorg and a ChainEvent for the head.
  // The hash layout's move only: on the unified layout a fork choice never moves the head down.
  it should "tell the blocks a move down to an ancestor drops, with the head it leaves, as canonical already (B-1068)" taggedAs UnitTest in new Fixture
    with EphemOnTheHashLayout:
    choose(a3) shouldBe Right(())
    told = Vector.empty
    toldRemoved = Vector.empty
    toldAsHead = Vector.empty
    toldMadeCanonical = Vector.empty
    choose(a1) shouldBe Right(())
    blockchainReader.getBestBlockHeader.map(_.hash) shouldBe Some(a1.hash)
    toldHashes shouldBe Seq(a1.hash.value)
    toldRemoved.map(_.map(_.header.hash.value)) shouldBe Vector(Seq(a2, a3).map(_.hash.value))
    toldAsHead shouldBe Vector(true)
    toldMadeCanonical shouldBe Vector(false)
    // and a fork choice to it again tells nothing: nothing more was dropped
    choose(a1) shouldBe Right(())
    told.size shouldBe 1

  it should "not tell again of a block already canonical (imported and published), nor of a repeated fork choice" taggedAs UnitTest in new Fixture:
    // a1 is canonical, as BlockImporter leaves a block it has imported and published
    choose(a1) shouldBe Right(())
    told shouldBe empty
    choose(a3) shouldBe Right(())
    choose(a3) shouldBe Right(())
    toldHashes shouldBe Seq(a2, a3).map(_.hash.value)
    // extending by one tells only of the new block
    choose(a4) shouldBe Right(())
    toldHashes shouldBe Seq(a2, a3, a4).map(_.hash.value)

  it should "tell after the move is committed and the head's lock is released" taggedAs UnitTest in new Fixture:
    var bestWhenTold: Vector[Option[ByteString]] = Vector.empty
    val observing = new ForkChoiceManager(
      blockchainReader,
      blockchainWriter,
      onNewCanonical = _ => bestWhenTold :+= blockchainReader.getBestBlockHeader.map(_.hash.value)
    )
    observing.applyForkChoiceState(ForkChoiceState(a3.hash.value, ByteString.empty, ByteString.empty)) shouldBe Right(
      ()
    )
    bestWhenTold shouldBe Vector.fill(2)(Some(a3.hash.value))
    // choose() through `fcm` records the lock state of its own call
    choose(a4) shouldBe Right(())
    toldUnderTheLock shouldBe Vector(false)

  it should "not fail a fork choice whose publisher throws" taggedAs UnitTest in new Fixture:
    val failing = new ForkChoiceManager(
      blockchainReader,
      blockchainWriter,
      onNewCanonical = _ => throw new RuntimeException("topic gone")
    )
    failing.applyForkChoiceState(ForkChoiceState(a2.hash.value, ByteString.empty, ByteString.empty)) shouldBe Right(())
    blockchainReader.getBestBlockHeader.map(_.hash) shouldBe Some(a2.hash)

  // B-1043: on the hash layout newPayload stores a block with storeBlock, which writes the number→hash index for it
  // without moving the best block. The blocks a fork choice makes canonical are the ones above the old best block, not
  // the ones the index does not name yet.

  /** `h` stored as newPayload stores it on the hash layout: by hash, and in the number→hash index. */
  private def indexed(f: Fixture, hs: BlockHeader*): Unit =
    hs.foreach(h => f.blockchainWriter.storeBlock(f.blockOf(h)).commit())

  it should "tell of a head the index already names, as newPayload leaves it, exactly once" taggedAs UnitTest in new Fixture
    with EphemOnTheHashLayout:
    indexed(this, a2)
    blockchainReader.getCanonicalHashByNumber(2) shouldBe Some(a2.hash)
    choose(a2) shouldBe Right(())
    toldHashes shouldBe Seq(a2.hash.value)
    toldAsHead shouldBe Vector(true)

  it should "tell of every indexed block a jump makes canonical, lowest first, only the last as the head" taggedAs UnitTest in new Fixture
    with EphemOnTheHashLayout:
    indexed(this, a2, a3)
    choose(a3) shouldBe Right(())
    toldHashes shouldBe Seq(a2, a3).map(_.hash.value)
    toldAsHead shouldBe Vector(false, true)

  it should "not tell again of an indexed block an earlier fork choice made canonical" taggedAs UnitTest in new Fixture
    with EphemOnTheHashLayout:
    indexed(this, a2, a3)
    choose(a2) shouldBe Right(())
    choose(a3) shouldBe Right(())
    choose(a3) shouldBe Right(())
    toldHashes shouldBe Seq(a2, a3).map(_.hash.value)
    toldAsHead shouldBe Vector(true, true)

  it should "tell of the new branch only on a reorg away from an indexed block that was never the head" taggedAs UnitTest in new Fixture
    with EphemOnTheHashLayout:
    indexed(this, a2)
    choose(s2) shouldBe Right(())
    toldHashes shouldBe Seq(s1, s2).map(_.hash.value)
    toldAsHead shouldBe Vector(false, true)
    blockchainReader.getCanonicalHashByNumber(2) shouldBe Some(s2.hash)

  it should "tell of the head and the newest blocks under it only, on a jump longer than the walk" taggedAs UnitTest in new Fixture
    with EphemOnTheHashLayout:
    val walk = com.chipprbots.ethereum.ledger.AdoptedChainWeights.MaxWalk
    val chain: IndexedSeq[BlockHeader] = (2 to walk + 3).scanLeft(a1)((parent, n) => header(n, Some(parent), 2)).tail
    indexed(this, chain*)
    choose(chain.last) shouldBe Right(())
    told.size shouldBe walk
    toldHashes.last shouldBe chain.last.hash.value
    toldHashes.head shouldBe chain(chain.size - walk).hash.value
    toldAsHead.count(identity) shouldBe 1

  // The same bound on the unified layout. No fork choice there makes that many blocks canonical at once: it moves over
  // forward layers, `state.overlay.max-forward-layers` of them at most. So the bound is put to what tells of its moves.
  it should "tell of the head and the newest blocks under it only, of a move longer than the walk, on the unified layout" taggedAs UnitTest in new Fixture:
    val walk = com.chipprbots.ethereum.ledger.AdoptedChainWeights.MaxWalk
    val chain: IndexedSeq[BlockHeader] = (2 to walk + 3).scanLeft(a1)((parent, n) => header(n, Some(parent), 2)).tail
    chain.foreach(h => blockchainWriter.storeBlockByHashOnly(blockOf(h)).commit())
    private def refOf(h: BlockHeader) = BlockRef(h.hash.value, h.number.value, h.stateRoot.value)
    private val move = PathStateStorage.MoveOutcome.Moved(
      from = refOf(a1),
      to = refOf(chain.last),
      fork = refOf(a1),
      reversed = 0,
      applied = chain.size,
      recorded = 0,
      batches = 1,
      nanos = 0L
    )
    private val (adopted, left) = MovedBlocks.of(move, chain.last, blockchainReader, "Fork choice")
    adopted shouldBe chain.takeRight(walk).map(_.hash)
    left shouldBe empty
