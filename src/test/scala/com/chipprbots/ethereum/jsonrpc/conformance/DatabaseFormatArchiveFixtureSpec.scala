package com.chipprbots.ethereum.jsonrpc.conformance

import java.nio.file.Files

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpecLike

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.DatabaseFormat
import com.chipprbots.ethereum.db.storage.pathstate.ArchiveChains
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.PositionKey
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.mpt.PositionTestKit.RawTrieWalk
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 data-model 15.8 (B-1149): what holds a later release to the bytes of an '''archive''' of `db.format = 1`.
  *
  * `spec018/database-format-1-archive/` is to an archive what [[DatabaseFormatFixtureSpec]]'s directory is to `basic`,
  * in the same files. It has the state history (`y`, `z`) and `state.archive`, which that one has not. Its chain is its
  * own, of proof of work under the rules of Berlin, and made for the storage of one contract: deployed by CREATE2 with
  * twenty slots (block 1), written (2), destroyed (3), deployed again over its dead rows (4), written (5), written,
  * destroyed and deployed again in one block (6), written (7), destroyed (8). Blocks 6 to 8 were reversed once and
  * applied again. The file has a ninth block, which deploys it once more. The blocks carry no seal.
  *
  * '''It is never written again''', as the other is not.
  */
class DatabaseFormatArchiveFixtureSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with DatabaseFormatFixtures
    with ArchiveChains:

  protected val Fixture = "spec018/database-format-1-archive/"
  override protected val ofAnArchive: Boolean = true

  // The same two rows as of a `basic` database, for the same reasons, and none of the history.
  protected val MayDiffer: Map[(Char, String), String] = Map(
    ('s', "chain.weight.invariant") ->
      "versioned by its value: a build that does not know the value checks the chain weights again",
    ('s', "snap.heal.datadirCreated") ->
      "versioned by its value: a build that does not know the value takes the datadir for an older one's"
  )

  // The values are written out, not taken from the build under test.
  private val HeadHash = hash("da6878e659d0d5b463d71d0ac5ede9238267941c04f64d5ae714fc604fe801b0")
  private val HeadRoot = hash("b1484424141c6ed140e6b7a8dcf700cd106cbcd699516c987561689564448082")
  private val GenesisHash = "457b83e67d17b04eb8762ae1c9bcad337b64fb2efb47d513cc31b5450510ef6b"
  private val Contract = Address(hash("10d9a386c0cfeac5c3f1bf167b63b6faca780633"))

  /** Every node of the state of every block, read at its position by the rule of data-model 15.2: a state of the past
    * is whole, and is the one its block's header names.
    */
  private def servesEveryState(source: DataSource, genesisRoot: ByteString, blocks: Seq[Block]): Unit =
    val now = families(source)
    val live = now.live
    val nodes =
      (live.values ++ now.y.values ++ now.z.values).map(node => ByteString(kec256(node.toArray)) -> node).toMap
    val states = (BigInt(0) -> genesisRoot) +: blocks.map(b => b.header.number.value -> b.header.stateRoot.value)
    states.foreach { (height, root) =>
      RawTrieWalk
        .statePositions(root.toArray, wanted => nodes(ByteString(wanted)).toArray)
        .foreach { (trie, rows) =>
          rows.foreach { (hp, node) =>
            val position = PositionKey(trie, hp)
            withClue(s"block $height, ${position.show}: ") {
              readAt(source, live, codeOf(position), height) shouldBe Some(node)
            }
          }
        }
    }

  "An archive of format 1" should "be opened by this build on RocksDB, read at every height, and have its head moved back and forth" taggedAs
    (UnitTest, ConsensusTest) in {
      // it holds what it is there for: rows of each family of the history, some of them of no row before, and its key
      Seq('t', 'u', 'v', 'y', 'z').foreach { letter =>
        withClue(s"family $letter: ")(stored.keys.count(_.head == letter.toByte) should be > 8)
      }
      Seq('y', 'z').foreach { letter =>
        withClue(s"family $letter: ")(
          stored.exists((key, value) => key.head == letter.toByte && value.isEmpty) shouldBe true
        )
      }
      stored(ByteString("sstate.archive")).utf8String shouldBe s"v1:0:$GenesisHash"

      val directory = Files.createTempDirectory("database-format-1-archive").toFile
      try
        val written = rocks(directory)
        try written.update(asUpdates(stored))
        finally written.close()

        val source = rocks(directory)
        try
          val storages = storagesOver(source)
          val reader = BlockchainReader(storages)
          val writer = BlockchainWriter(storages)
          val state = storages.pathStateStorage.get
          DatabaseFormat.refusalOf(storages.appStateStorage) shouldBe None
          state.settleHistory(drop = false)
          storages.appStateStorage.getArchiveStart().map(_.number) shouldBe Some(BigInt(0))

          val head = inTheDatabase.last.header
          state.anchor shouldBe Some(BlockRef(HeadHash, 8, HeadRoot))
          reader.getBestBlockNumber shouldBe 8
          reader.accountAt(head, Contract) shouldBe None
          val genesisRoot = reader.getBlockHeaderByNumber(0).get.stateRoot.value
          servesEveryState(source, genesisRoot, inTheDatabase)

          // over blocks that destroy and deploy the contract, by their undo records and by the redo records they leave
          val before = families(source)
          val below = inTheDatabase(2).header
          move(state, reader, writer, below) shouldBe a[PathStateStorage.MoveOutcome.Moved]
          state.anchor shouldBe Some(refOf(below))
          servesEveryState(source, genesisRoot, inTheDatabase.take(3))
          // no row of a block above the head is left
          val height = (key: ByteString) => BigInt(1, key.takeRight(8).toArray)
          val history = families(source)
          (history.y.keys ++ history.z.keys).map(height).max shouldBe 3
          move(state, reader, writer, head) shouldBe a[PathStateStorage.MoveOutcome.Moved]
          state.anchor shouldBe Some(BlockRef(HeadHash, 8, HeadRoot))
          families(source) shouldBe before
        finally source.close()
      finally deleteRecursively(directory)
    }

  it should "be gone on with: every block taken back and applied again, and the next one imported" taggedAs
    (UnitTest, ConsensusTest) in {
      val source = new EphemDataSource(Map.empty)
      source.update(asUpdates(stored))
      val on = new Node(source)
      val before = families(source)
      on.moves(chain.head.header)
      on.moves(inTheDatabase.last.header)
      families(source) shouldBe before
      on.imports(chain(8))
      on.state.anchor shouldBe Some(refOf(chain(8).header))
      servesEveryState(source, on.reader.getBlockHeaderByNumber(0).get.stateRoot.value, chain)
    }

  "This build" should "store an archive in the bytes of format 1" taggedAs (UnitTest, ConsensusTest) in {
    val on = new Node(new EphemDataSource(Map.empty))
    inTheDatabase.foreach(on.imports)
    on.moves(inTheDatabase(4).header)
    on.moves(inTheDatabase.last.header)
    storesTheSame(on.rows)
  }
