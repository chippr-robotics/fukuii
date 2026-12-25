package com.chipprbots.ethereum.db.storage.pathstate

import java.nio.ByteBuffer

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.util.Random

import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.RawNodeRead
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

  val many: IndexedSeq[(Int, Int)] = (1 to 40).map(i => i -> (i + 7))

  /** Blocks that replace storage tries in every way: destroyed; destroyed and made again as it was, in one block and in
    * a later one; written before it is destroyed; made again and destroyed again.
    */
  val replacing: Seq[(String, Seq[Seq[Tx]])] = Seq(
    "destroyed" -> Seq(Seq(delete(bob)), Seq(account(dave, 8, 8))),
    "made again as it was, in the same block" -> Seq(
      Seq(delete(bob), slots(bob, manySlots*), account(dave, 9, 9)),
      Seq(slots(bob, 1 -> 1))
    ),
    "made again as it was, in the same block, and nothing else changed" -> Seq(
      Seq(delete(bob), slots(bob, manySlots*)),
      Seq(slots(bob, 1 -> 1))
    ),
    "made again as it was, in a later block" -> Seq(
      Seq(delete(bob)),
      Seq(account(dave, 1, 2)),
      Seq(slots(bob, manySlots*)),
      Seq(slots(bob, 3 -> 0))
    ),
    "made again otherwise" -> Seq(
      Seq(delete(bob), slots(bob, many*)),
      Seq(delete(bob)),
      Seq(slots(bob, manySlots.take(9)*))
    ),
    "written before it is destroyed" -> Seq(
      Seq(slots(bob, 1 -> 77, 2 -> 0, 900 -> 9), delete(bob)),
      Seq(account(dave, 5, 5))
    ),
    "written, destroyed, made again and written" -> Seq(
      Seq(slots(bob, 1 -> 77, 900 -> 9), delete(bob), slots(bob, many*), slots(bob, 1 -> 0, 2 -> 0, 5 -> 5)),
      Seq(slots(bob, manySlots*))
    ),
    "destroyed twice in one block" -> Seq(
      Seq(delete(bob), slots(bob, many*), delete(bob), slots(bob, 1 -> 1)),
      Seq(delete(bob), slots(carol, 1 -> 1))
    )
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

  def positionOf(code: ByteString): PositionKey =
    val (owner, path) = code.tail.splitAt(if code.head == 'u'.toByte then 32 else 0)
    PositionKey(Option.when(owner.nonEmpty)(owner), path.tail)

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

    /** @param recordsFrom
      *   as the offline import commits it: the height it needs changeset records from
      */
    def commitMade(block: Made, recordsFrom: Option[BigInt] = None): BlockRef =
      made(block.ref.hash) = block
      // the hash store has to have the state too
      make(block.parent, block.transactions).ref shouldBe block.ref
      state.commitCanonical(Some(staged(block)), block.ref, pointer(block.ref), recordsFrom) shouldBe
        a[CommitOutcome.Applied]
      block.ref

    /** Executed on the head and committed as the offline import commits it. */
    def imported(recordsFrom: BigInt, transactions: Tx*): BlockRef =
      commitMade(make(anchor, transactions), Some(recordsFrom))

    /** Executed on any block that is held, and kept as a layer. */
    def layer(parent: BlockRef, transactions: Tx*): BlockRef =
      val block = make(parent, transactions)
      state.commitOverlay(staged(block), block.ref) shouldBe a[OverlayOutcome.Kept]
      block.ref

    /** As a node of a consensus client takes up the next block: its layer is written, and nothing executed. */
    def promote(block: BlockRef): Unit =
      state.promote(block, pointer(block)) shouldBe a[CommitOutcome.Applied]

    /** @param between
      *   run before each batch of the move, with the state at rest on the block the batch starts from
      */
    def move(target: BlockRef, between: HeadMovePlan.Chunk => Unit = _ => ()): MoveOutcome =
      state.moveHead(
        target,
        hash =>
          if hash == first.hash then Some(HeadMovePlan.Link(first, ByteString(kec256("before".getBytes))))
          else made.get(hash).map(m => HeadMovePlan.Link(m.ref, m.parent.hash)),
        chunk =>
          between(chunk)
          pointer(chunk.head)
      )

    /** The blocks from the first to `tip`, the first left out. */
    def pathTo(tip: BlockRef): Vector[Made] =
      Iterator
        .iterate(made.get(tip.hash))(_.flatMap(m => made.get(m.parent.hash)))
        .takeWhile(_.isDefined)
        .flatten
        .toVector
        .reverse

    def refAt(height: BigInt): BlockRef =
      if height == first.number then first else pathTo(anchor).find(_.ref.number == height).get.ref

    /** The history serves the state of every block from its beginning to the head: '''each node of each state''', at
      * its position, as a hash store has it.
      *
      * @param step
      *   on a chain of thousands: every so many blocks, and the head
      */
    def servesEveryState(step: Int = 1): Unit =
      val now = held.live
      start.get shouldBe ArchiveStart.at(refAt(start.get.number))
      val refs = first +: pathTo(anchor).map(_.ref)
      for
        ref <- (refs.filter(ref => (ref.number - first.number) % step == 0) :+ refs.last).distinct
        if ref.number >= start.get.number
      do
        val height = ref.number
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

    /** `body` on the state of `ref`, as a JSON-RPC reader is given it. */
    def reading[A](ref: BlockRef)(body: MptStorage => A): A = ReadScope.run(body(state.readOnlyInScope(ref)))

    /** '''The oracle through the node's own readers''': at every height behind the head from the beginning of the
      * history, every position any state or any copy ever had gives the node the full copy of that height has there,
      * asked for by its hash; and '''none of the others''' it ever held, asked for by theirs (beacon, B4).
      */
    def isReadAsTheCopies(): Unit =
      val copies = straight(pathTo(anchor))._1.map((height, copy) => height -> copy.live)
      val versions: Map[ByteString, Set[ByteString]] =
        copies.flatMap(_._2).groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap
      copies.filter((height, _) => height >= start.get.number && height < anchor.number).foreach { (height, copy) =>
        ReadScope.run {
          val byTheHistory = state.readOnlyInScope(refAt(height))
          val doors = Seq(byTheHistory, state.readOnlyForPeer(refAt(height)))
          versions.foreach { (code, held) =>
            val position = positionOf(code)
            doors.foreach { door =>
              val trie = door.forOwner(position.owner)
              held.foreach { node =>
                val hash = ByteString(kec256(node.toArray))
                val answer = trie.rawNodesAt(Seq(position.path -> hash)).head match
                  // the records give a row whatever it hashes to, and whoever asks for one judges it; the history does not
                  case RawNodeRead.Bytes(bytes) if door == byTheHistory || ByteString(kec256(bytes)) == hash =>
                    Some(ByteString(bytes))
                  case _ => None
                val expected = copy.get(code).filter(_ == node)
                if answer != expected then
                  fail(s"block $height, ${position.show}: asked for $node, read $answer, and the copy has $expected")
                if expected.isDefined then ByteString(trie.getAt(position.path, hash.toArray).encode) shouldBe node
              }
            }
          }
        }
      }

    /** What `path` leaves on a fresh archive, committed in place one block after the other: a copy of each height, and
      * the whole of CF `v` at the end.
      */
    private def straight(path: Vector[Made]): (Vector[(BigInt, Families)], Family) =
      val other = new Net(settings.copy(maxBlocksPerMove = 256, observer = CommitObserver.Silent))
      val copies = (first.number -> other.held) +: path.map { block =>
        other.commitMade(block)
        block.ref.number -> other.held
      }
      (copies, other.records)

  /** Random blocks, some of them on forks, and moves of the head up, back and across.
    *
    * @param reads
    *   whether the oracle of the node's own readers is asked '''after each step, and between the batches of each
    *   move'''
    */
  def wander(net: Net, seed: Int, steps: Int, reads: Boolean = false): Unit =
    val random = new Random(seed)
    def tx(): Tx =
      val who = Seq(alice, bob, carol, dave, crowd(random.nextInt(crowd.size)))(random.nextInt(5))
      random.nextInt(6) match
        case 0 => delete(who)
        case 1 => account(who, random.nextInt(4), random.nextInt(4))
        case 2 => slots(who, manySlots.take(1 + random.nextInt(40))*)
        case _ => slots(who, Seq.fill(1 + random.nextInt(6))((1 + random.nextInt(45)) -> random.nextInt(3) * 5)*)
    def block(): Seq[Tx] = Seq.fill(1 + random.nextInt(3))(tx())
    def moves(target: BlockRef): Unit =
      val there = net.anchor == target
      val outcome = net.move(target, chunk => if reads && chunk.from != chunk.head then net.isReadAsTheCopies())
      if there then outcome shouldBe MoveOutcome.AlreadyThere else outcome shouldBe a[MoveOutcome.Moved]
      net.anchor shouldBe target
    for step <- 1 to steps do
      withClue(s"seed $seed, step $step: ") {
        random.nextInt(5) match
          case 0 | 1 => net.commit(block()*)
          case 2 =>
            val tip = Seq.fill(1 + random.nextInt(3))(block()).foldLeft(net.anchor)((on, txs) => net.layer(on, txs*))
            moves(tip)
          case 3 =>
            val behind = net.first +: net.pathTo(net.anchor).map(_.ref)
            val fork = behind(behind.size - 1 - random.nextInt(behind.size.min(5)))
            val tip = Seq.fill(1 + random.nextInt(4))(block()).foldLeft(fork)((on, txs) => net.layer(on, txs*))
            moves(tip)
          case _ =>
            val behind = net.first +: net.pathTo(net.anchor).map(_.ref)
            val tip = net.anchor
            moves(behind(behind.size - 1 - random.nextInt(behind.size.min(6))))
            if random.nextBoolean() then moves(tip)
        if step % 4 == 0 then net.isTheStraightChains()
        if reads then net.isReadAsTheCopies()
      }
    net.isTheStraightChains()
    net.servesEveryState()
