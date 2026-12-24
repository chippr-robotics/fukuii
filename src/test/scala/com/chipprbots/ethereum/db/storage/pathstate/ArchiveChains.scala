package com.chipprbots.ethereum.db.storage.pathstate

import java.nio.ByteBuffer

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.PositionTestKit.RawTrieWalk

/** What the specs of an archive's state history share (B-1149): chains of blocks on any data source, '''a reader of CF
  * `y` and CF `z` that is the tests' own''', and what it is held to: a full copy of CF `t` and CF `u` after each block,
  * dead rows included, and the nodes of each block's state as a hash store has them.
  */
trait ArchiveChains:
  self: Matchers =>

  import PathStateStorage.*
  import PathStateTestKit.*

  type Tx = World => World
  type Family = Map[ByteString, ByteString]

  val archive: CommitSettings = CommitSettings(keepsHistory = true)

  def slots(address: Address, written: (Int, Int)*): Tx = withSlots(address, written)
  def delete(address: Address): Tx = _.deleteAccount(address)
  def account(address: Address, nonce: Int, balance: Int): Tx = world =>
    world.saveAccount(
      address,
      world.getAccount(address).getOrElse(Account(0, 0)).copy(nonce = nonce, balance = balance)
    )

  /** A block of the tests' tree: what it is made of, so that any chain can make it again. */
  final case class Made(ref: BlockRef, parent: BlockRef, transactions: Seq[Tx])

  private val Above = Array.fill[Byte](128)(0xff.toByte)

  def family(source: DataSource, namespace: IndexedSeq[Byte]): Family =
    source
      .scanRange(namespace, Array.emptyByteArray, Above)
      .map((key, value) => ByteString(key) -> ByteString(value))
      .toMap

  /** What a datadir holds of a state and its history: `t`, `u`, `y` and `z`. */
  final case class Families(t: Family, u: Family, y: Family, z: Family):
    /** Every row of the state by its position: `t` and `u` together, told apart by the letter in front. */
    def live: Family = t.map((k, v) => coded('t', k, 0) -> v) ++ u.map((k, v) => coded('u', k, 32) -> v)

  def families(source: DataSource): Families =
    Families(
      family(source, Namespaces.StateTriePathNamespace),
      family(source, Namespaces.StorageTriePathNamespace),
      family(source, Namespaces.AccountTrieHistoryNamespace),
      family(source, Namespaces.StorageTrieHistoryNamespace)
    )

  /** The undo records, of CF `v`. The record of a block reversed stays, with a redo record beside it. */
  def undoRecords(source: DataSource): Family =
    family(source, Namespaces.StateChangesetNamespace).filter(_._1.head == BlockDiffCodec.UndoKind)

  /** The key of a live row as the head of its history's keys, its path's length in front of the path; and the letter of
    * its family before it all.
    */
  private def coded(letter: Char, key: ByteString, owner: Int): ByteString =
    ByteString(letter.toByte) ++ key.take(owner) ++ ByteString((key.length - owner).toByte) ++ key.drop(owner)

  def codeOf(position: PositionKey): ByteString =
    coded(if position.owner.isEmpty then 't' else 'u', ByteString(position.rowKey), position.owner.fold(0)(_.length))

  /** The row at the position `code` in the state of height `height`, by the read rule of data-model 15.2: the first row
    * above the height, or the live one. By a seek of the source, so that a buffer's overlay is part of it.
    */
  def readAt(source: DataSource, live: Family, code: ByteString, height: BigInt): Option[ByteString] =
    val namespace =
      if code.head == 'u'.toByte then Namespaces.StorageTrieHistoryNamespace else Namespaces.AccountTrieHistoryNamespace
    val position = code.tail.toArray
    val from = position ++ ByteBuffer.allocate(8).putLong((height + 1).toLong).array()
    source.scanRangeLimit(namespace, from, position ++ Array.fill[Byte](9)(0xff.toByte), 1).nextOption() match
      case Some((_, value)) => Option.when(value.nonEmpty)(ByteString(value))
      case None             => live.get(code)

  /** A chain on the position store that begins with `HashedState`'s state at block 1. */
  final class Net(settings: CommitSettings = archive, val source: DataSource = EphemDataSource()):
    val hashed = new HashedState
    val first: BlockRef = block(1, hashed.root)
    val made: mutable.Map[ByteString, Made] = mutable.Map.empty
    val appState = new AppStateStorage(source)
    if appState.getStateAnchor().isEmpty then
      writeState(new PathNodeStorage(source), hashed.positions())
      appState.putStateAnchor(first).commit()
    var state: PathStateStorage = opened(settings)

    /** The datadir opened as a node opens it. */
    private def opened(settings: CommitSettings): PathStateStorage =
      val store = new PathStateStorage(new PathNodeStorage(source), new AppStateStorage(source), 8, settings)
      store.settleHistory(drop = false)
      store

    def reopen(settings: CommitSettings): Unit = state = opened(settings)

    def anchor: BlockRef = state.anchor.get
    def start: Option[ArchiveStart] = appState.getArchiveStart()
    def held: Families = families(source)

    /** The whole of CF `v`. */
    def records: Family = family(source, Namespaces.StateChangesetNamespace)

    private def pointer(ref: BlockRef): Option[DataSourceBatchUpdate] =
      Some(appState.putBestBlockInfo(BlockInfo(ref.hash, ref.number)))

    private def run(start: World, transactions: Seq[Tx]): World =
      transactions.foldLeft(start)((world, tx) => InMemoryWorldStateProxy.persistState(tx(world)))

    /** A block of `transactions` on `parent`, by the hash store: named by its parent and its state. */
    private def make(parent: BlockRef, transactions: Seq[Tx]): Made =
      val root = run(hashed.world(parent.stateRoot), transactions).stateRootHash
      val ref = BlockRef(ByteString(kec256((parent.hash ++ root).toArray)), parent.number + 1, root)
      val block = Made(ref, parent, transactions)
      made(ref.hash) = block
      block

    private def staged(block: Made): PathStagedState =
      val layer = state.stageOf(block.parent)
      run(worldOver(layer.storage, block.parent.stateRoot, hashed.codes), block.transactions).stateRootHash shouldBe
        block.ref.stateRoot
      layer

    /** The blocks of another chain, their headers and their states on the hash store, parents first. */
    def remember(blocks: Iterable[Made]): Unit =
      blocks.toSeq.sortBy(_.ref.number).foreach(block => make(block.parent, block.transactions).ref shouldBe block.ref)

    /** Executed on the head and committed in place. */
    def commit(transactions: Tx*): BlockRef = commitMade(make(anchor, transactions))
    def commitMade(block: Made): BlockRef =
      made(block.ref.hash) = block
      // the hash store has to have the state too
      make(block.parent, block.transactions).ref shouldBe block.ref
      state.commitCanonical(Some(staged(block)), block.ref, pointer(block.ref)) shouldBe a[CommitOutcome.Applied]
      block.ref

    /** Executed on any block that is held, and kept as a layer. */
    def layer(parent: BlockRef, transactions: Tx*): BlockRef =
      val block = make(parent, transactions)
      state.commitOverlay(staged(block), block.ref) shouldBe a[OverlayOutcome.Kept]
      block.ref

    /** As a node of a consensus client takes up the next block: its layer is written, and nothing executed. */
    def promote(block: BlockRef): Unit =
      state.promote(block, pointer(block)) shouldBe a[CommitOutcome.Applied]

    def move(target: BlockRef): MoveOutcome =
      state.moveHead(
        target,
        hash =>
          if hash == first.hash then Some(HeadMovePlan.Link(first, ByteString(kec256("before".getBytes))))
          else made.get(hash).map(m => HeadMovePlan.Link(m.ref, m.parent.hash)),
        chunk => pointer(chunk.head)
      )

    /** The blocks from the first to `tip`, the first left out. */
    def pathTo(tip: BlockRef): Vector[Made] =
      Iterator
        .iterate(made.get(tip.hash))(_.flatMap(m => made.get(m.parent.hash)))
        .takeWhile(_.isDefined)
        .flatten
        .toVector
        .reverse

    private def refAt(height: BigInt): BlockRef =
      if height == first.number then first else pathTo(anchor).find(_.ref.number == height).get.ref

    /** The history serves the state of every block from its beginning to the head: '''each node of each state''', at
      * its position, as a hash store has it.
      */
    def servesEveryState(): Unit =
      val now = held.live
      start.get shouldBe ArchiveStart.at(refAt(start.get.number))
      for height <- start.get.number to anchor.number do
        val ref = refAt(height)
        RawTrieWalk.statePositions(ref.stateRoot.toArray, hashed.nodes.load).foreach { (trie, rows) =>
          rows.foreach { (hp, node) =>
            val position = PositionKey(trie, hp)
            withClue(s"block $height, ${position.show}: ") {
              readAt(source, now, codeOf(position), height) shouldBe Some(node)
            }
          }
        }

    /** '''The oracle''': at every height, every position any state or any copy ever had holds what the full copy of
      * that height has. The copies are of a chain that committed the same blocks in place, one after the other, and the
      * families of this one are byte for byte that one's, however it came here: `t`, `u`, `y` and `z` whole, and of `v`
      * the undo record of each block of the chain. What a move leaves in `v` beside those is of blocks it reversed.
      */
    def isTheStraightChains(): Unit =
      val path = pathTo(anchor)
      val (copies, records) = straight(path)
      val now = held
      val ofThePath = path.map(block => ByteString(ChangesetStorage.undoKey(block.ref.number, block.ref.hash))).toSet
      withClue("the records of the chain's blocks: ") {
        records.keySet shouldBe ofThePath
        undoRecords(source).filter((key, _) => ofThePath(key)) shouldBe records
      }
      withClue("the families against a chain that went straight here: ")(now shouldBe copies.last._2)
      val codes = copies.flatMap(_._2.live.keySet).toSet
      copies.foreach { (height, copy) =>
        val was = copy.live
        codes.foreach { code =>
          val read = readAt(source, now.live, code, height)
          if read != was.get(code) then
            fail(s"block $height, position $code: read $read, and the copy has ${was.get(code)}")
        }
      }

    /** What `path` leaves on a fresh archive, committed in place one block after the other: a copy of each height, and
      * the whole of CF `v` at the end.
      */
    private def straight(path: Vector[Made]): (Vector[(BigInt, Families)], Family) =
      val other = new Net(settings.copy(maxBlocksPerMove = 256))
      val copies = (first.number -> other.held) +: path.map { block =>
        other.commitMade(block)
        block.ref.number -> other.held
      }
      (copies, other.records)
