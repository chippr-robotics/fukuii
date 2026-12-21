package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.*
import com.chipprbots.ethereum.testing.Tags.*

/** B-1080: archive pruning commits, per block, the trie nodes the block's final state root reaches, and nothing the
  * block wrote on the way there. Each case runs the same blocks twice, on the write-through store (`getBackingStorage`,
  * what archive staging did before) and on the staged store, persisting the world after every transaction as block
  * execution does, and holds the staged database to three things: the same roots, every node every committed root
  * reaches present, and no node that no committed root reaches.
  */
class ArchiveBlockReachabilitySpec extends AnyFlatSpec with Matchers:

  private type Tx = InMemoryWorldStateProxy => InMemoryWorldStateProxy

  private def addr(i: Int): Address = Address(10000L + i)
  private val coinbase = Address(0xc0bL)

  private def credit(a: Address, by: Int): Tx = w =>
    val account = w.getAccount(a).getOrElse(Account.empty())
    w.saveAccount(a, account.increaseBalance(UInt256(by.toLong)))

  private def bumpNonce(a: Address): Tx = w =>
    val account = w.getAccount(a).getOrElse(Account.empty())
    w.saveAccount(a, account.increaseNonce())

  private def store(a: Address, slots: Seq[(Int, Int)]): Tx = w =>
    val withAccount = if w.getAccount(a).isEmpty then w.saveAccount(a, Account.empty()) else w
    val storage = slots.foldLeft(withAccount.getStorage(a)) { case (s, (k, v)) => s.store(BigInt(k), BigInt(v)) }
    withAccount.saveStorage(a, storage)

  private def deploy(a: Address, code: String): Tx = w =>
    val withAccount = if w.getAccount(a).isEmpty then w.saveAccount(a, Account.empty().increaseNonce()) else w
    withAccount.saveCode(a, ByteString(code))

  private def destroy(a: Address): Tx = w => w.deleteAccount(a)

  /** One transaction: what it does, then the coinbase paid, as every transaction pays it. */
  private def tx(steps: Tx*): Tx = steps.foldLeft[Tx](identity)(_.andThen(_)).andThen(credit(coinbase, 21000))

  /** One store, as a node holds it: a database, its archive state storage and its code store. */
  private class Store(holdBytes: Long = ArchiveBlockBuffer.DefaultCapBytes):
    val dataSource: EphemDataSource = EphemDataSource()
    val nodes = new NodeStorage(dataSource)
    var state: ArchiveStateStorage = fresh()
    val code = new EvmCodeStorage(dataSource)

    /** A new state storage over the same database: a restart. */
    def fresh(): ArchiveStateStorage = new ArchiveStateStorage(nodes, StateNodeReads.Defaults, holdBytes)

    def world(storage: MptStorage, root: ByteString): InMemoryWorldStateProxy =
      InMemoryWorldStateProxy(
        code,
        storage,
        (_: BigInt) => None,
        UInt256.Zero,
        root,
        noEmptyAccounts = false,
        ethCompatibleStorage = true
      )

    /** The transactions over `storage`, each persisted: every root, the final one last. */
    def execute(storage: MptStorage, parent: ByteString, txs: Seq[Tx]): Seq[ByteString] =
      txs
        .scanLeft(world(storage, parent))((w, t) => InMemoryWorldStateProxy.persistState(t(w)))
        .drop(1)
        .map(_.stateRootHash)

    /** The block written straight through, as archive did before. */
    def direct(bn: Int, parent: ByteString, txs: Seq[Tx]): Seq[ByteString] =
      execute(state.getBackingStorage(bn), parent, txs)

    /** The block staged and committed, as `BlockExecution` commits it. */
    def staged(bn: Int, parent: ByteString, txs: Seq[Tx], handRoot: Boolean = true): Seq[ByteString] =
      val st = state.stageBlock(bn)
      val roots = execute(st.storage, parent, txs)
      if handRoot then st.stageStateRoot(roots.last)
      st.commitWith(bn, kec256(ByteString(s"block-$bn-${roots.last}")), None)
      roots

    /** The trie node keys the database holds. */
    def nodeKeys: Set[ByteString] =
      val ns = Namespaces.NodeNamespace.toArray
      dataSource.storage.keysIterator
        .map(_.array())
        .filter(k => k.length == ns.length + 32 && k.startsWith(ns))
        .map(k => ByteString(k.drop(ns.length)))
        .toSet

    /** Every node `root` reaches, walked through the storage tries of its accounts; fails on a node that is missing. */
    def reach(root: ByteString): Set[ByteString] =
      val seen = scala.collection.mutable.Set.empty[ByteString]
      def walkHash(hash: ByteString, accounts: Boolean): Unit =
        if !seen.contains(hash) then
          val encoded = nodes.get(hash)
          withClue(s"node ${hash.take(4)} under root ${root.take(4)}: ")(encoded shouldBe defined)
          kec256(ByteString(encoded.get)) shouldBe hash
          seen += hash
          walkNode(MptTraversals.decodeNode(encoded.get), accounts)
      def walkNode(node: MptNode, accounts: Boolean): Unit = node match
        case HashNode(h) => walkHash(ByteString(h), accounts)
        case b: BranchNode =>
          b.children.foreach(walkNode(_, accounts))
        case e: ExtensionNode => walkNode(e.next, accounts)
        case l: LeafNode =>
          if accounts then
            val account = Account(l.value).get
            if account.storageRoot != Account.EmptyStorageRootHash then
              walkHash(account.storageRoot.value, accounts = false)
        case NullNode => ()
      walkHash(root, accounts = true)
      seen.toSet

  /** A state of 60 accounts and four contracts with storage, staged on every store, so that each holds only what it
    * reaches.
    */
  private def genesis(stores: Store*): ByteString =
    genesisBy(stores)((s, txs) => s.staged(0, ByteString(MerklePatriciaTrie.EmptyRootHash), txs))

  /** [[genesis]] written straight through, intermediate versions included, on every store alike. */
  private def genesisDirect(stores: Store*): ByteString =
    genesisBy(stores)((s, txs) => s.direct(0, ByteString(MerklePatriciaTrie.EmptyRootHash), txs))

  private def genesisBy(stores: Seq[Store])(write: (Store, Seq[Tx]) => Seq[ByteString]): ByteString =
    val txs = Seq[Tx](w =>
      val accounts = (0 until 60).foldLeft(w)((acc, i) => credit(addr(i), 1000 + i)(acc))
      (0 until 4).foldLeft(accounts)((acc, c) => store(addr(100 + c), (1 to 30).map(s => s -> (s * 7 + c)))(acc))
    )
    stores.map(write(_, txs).last).distinct match
      case Seq(root) => root
      case roots     => fail(s"genesis roots differ: $roots")

  /** Twelve transactions on the same sender, coinbase and contract slots. */
  private val repeatedTouches: Seq[Tx] = (1 to 12).map { t =>
    tx(bumpNonce(addr(1)), credit(addr(2), t), store(addr(100), Seq(1 -> t, 2 -> (t * 3), 3 -> 0)))
  }

  /** DoS-style: one transaction touches 1,200 new accounts, then two ordinary ones. */
  private val dosBlock: Seq[Tx] =
    Seq(
      tx((0 until 1200).map(i => credit(addr(5000 + i), 1))*),
      tx(bumpNonce(addr(3))),
      tx(store(addr(101), Seq(5 -> 9)))
    )

  /** A contract created, written to and destroyed in one block, beside one that is created and kept. */
  private val createAndDestroy: Seq[Tx] =
    Seq(
      tx(deploy(addr(900), "short-lived"), store(addr(900), Seq(1 -> 1, 2 -> 2))),
      tx(store(addr(900), Seq(1 -> 5, 3 -> 3)), deploy(addr(901), "kept"), store(addr(901), Seq(1 -> 1))),
      tx(destroy(addr(900))),
      tx(store(addr(901), Seq(2 -> 2)))
    )

  private def assertClean(store: Store, roots: Seq[ByteString]): Unit =
    val reachable = roots.map(store.reach).reduce(_ ++ _)
    withClue("every node the staged database holds is reached by some committed root: ") {
      (store.nodeKeys -- reachable) shouldBe empty
    }

  "Archive staging" should "commit the same roots as write-through, and only the nodes its final roots reach" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val old = new Store
    val now = new Store
    val g = genesis(old, now)
    val blocks = Seq(repeatedTouches, dosBlock, createAndDestroy)
    val (oldRoots, nowRoots) =
      blocks.zipWithIndex.foldLeft((Seq(g), Seq(g))) { case ((o, n), (txs, i)) =>
        val oldBlock = old.direct(i + 1, o.last, txs)
        val nowBlock = now.staged(i + 1, n.last, txs)
        withClue(s"block ${i + 1}, every transaction's root: ")(nowBlock shouldBe oldBlock)
        (o :+ oldBlock.last, n :+ nowBlock.last)
      }
    nowRoots shouldBe oldRoots
    assertClean(now, nowRoots)
    // What the old store holds that the new one does not is what no committed root reaches.
    (now.nodeKeys -- old.nodeKeys) shouldBe empty
    (old.nodeKeys -- now.nodeKeys).intersect(nowRoots.map(old.reach).reduce(_ ++ _)) shouldBe empty
    withClue("per-transaction persists wrote intermediate versions the staged commit dropped: ") {
      (old.nodeKeys -- now.nodeKeys).size should be > 100
    }
    // The destroyed contract's storage trie is gone with it; the kept one's is whole.
    val last = now.world(now.state.getReadOnlyStorage, nowRoots.last)
    last.getAccount(addr(900)) shouldBe None
    last.getStorage(addr(901)).load(BigInt(2)) shouldBe BigInt(2)
  }

  it should "leave nothing of a discarded block, and commit its retry as a first run" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val now = new Store
    val g = genesis(now)
    val before = now.nodeKeys
    val st = now.state.stageBlock(1)
    val failed = now.execute(st.storage, g, repeatedTouches)
    st.discard()
    now.nodeKeys shouldBe before

    val retried = now.staged(1, g, repeatedTouches)
    retried shouldBe failed
    assertClean(now, Seq(g, retried.last))
  }

  it should "commit both branches of a fork, and go on after a restart" taggedAs (UnitTest, DatabaseTest) in {
    val old = new Store
    val now = new Store
    val g = genesis(old, now)
    val parent = now.staged(1, g, repeatedTouches).last
    old.direct(1, g, repeatedTouches)
    val branchA = Seq(tx(credit(addr(7), 5), store(addr(102), Seq(1 -> 1))))
    val branchB = Seq(tx(credit(addr(8), 6)), tx(store(addr(102), Seq(1 -> 2, 4 -> 4))))
    val a = now.staged(2, parent, branchA).last
    val b = now.staged(2, parent, branchB).last
    a should not be b
    old.direct(2, parent, branchA).last shouldBe a
    old.direct(2, parent, branchB).last shouldBe b

    now.state = now.fresh()
    val afterRestart = now.staged(3, b, createAndDestroy).last
    old.direct(3, b, createAndDestroy).last shouldBe afterRestart
    assertClean(now, Seq(g, parent, a, b, afterRestart))
  }

  it should "write what it holds at its cap and still commit a complete state" taggedAs (UnitTest, DatabaseTest) in {
    val old = new Store
    val capped = new Store(holdBytes = 16 * 1024)
    // Written straight through on both: a capped genesis spills intermediate versions a default one would not hold.
    val g = genesisDirect(old, capped)
    val oldRoots = Seq(repeatedTouches, dosBlock).zipWithIndex.scanLeft(g) { case (p, (txs, i)) =>
      old.direct(i + 1, p, txs).last
    }
    val spillsBefore = ArchiveWriteMetrics.spills
    val cappedRoots = Seq(repeatedTouches, dosBlock).zipWithIndex.scanLeft(g) { case (p, (txs, i)) =>
      capped.staged(i + 1, p, txs).last
    }
    cappedRoots shouldBe oldRoots
    ArchiveWriteMetrics.spills should be > spillsBefore
    cappedRoots.foreach(capped.reach) // each complete
    // A spill writes intermediate versions, as write-through did; never a node write-through did not.
    (capped.nodeKeys -- old.nodeKeys) shouldBe empty
  }

  it should "write every node it holds when no root is handed over" taggedAs (UnitTest, DatabaseTest) in {
    val old = new Store
    val now = new Store
    val g = genesis(old, now)
    old.direct(1, g, repeatedTouches)
    now.staged(1, g, repeatedTouches, handRoot = false)
    now.nodeKeys shouldBe old.nodeKeys
  }

  it should "write nothing for a block that leaves the state as it was" taggedAs (UnitTest, DatabaseTest) in {
    val now = new Store
    val g = genesis(now)
    val parent = now.staged(1, g, Seq[Tx](credit(addr(1), 5))).last
    val written = now.nodeKeys
    // A nonce up, then down again: the final root is the parent's, already on disk.
    val st = now.state.stageBlock(2)
    val upAndDown = Seq[Tx](
      w => w.saveAccount(addr(1), w.getAccount(addr(1)).get.increaseNonce()),
      w => w.saveAccount(addr(1), w.getAccount(addr(1)).get.copy(nonce = UInt256.Zero))
    )
    val roots = now.execute(st.storage, parent, upAndDown)
    roots.last shouldBe parent
    roots.head should not be parent
    st.stageStateRoot(roots.last)
    st.commitWith(2, kec256(ByteString("block-2")), None)
    now.nodeKeys shouldBe written
  }

  "An archive block buffer" should "refuse a root it neither holds nor finds on disk" taggedAs UnitTest in {
    val buffer = new ArchiveBlockBuffer(new NodeStorage(EphemDataSource()), ArchiveBlockBuffer.DefaultCapBytes)
    val storage = new SerializingMptStorage(buffer)
    MerklePatriciaTrie[ByteString, ByteString](storage).put(kec256(ByteString("k")), ByteString("v" * 40))
    an[IllegalStateException] should be thrownBy buffer.selection(Some(kec256(ByteString("elsewhere"))))
  }

  it should "write every node it holds when an account under the root does not decode" taggedAs UnitTest in {
    val buffer = new ArchiveBlockBuffer(new NodeStorage(EphemDataSource()), ArchiveBlockBuffer.DefaultCapBytes)
    val storage = new SerializingMptStorage(buffer)
    val empty = MerklePatriciaTrie[ByteString, ByteString](storage)
    val first = empty.put(kec256(ByteString("a")), ByteString("not an account " * 3))
    val root = ByteString(first.put(kec256(ByteString("b")), ByteString("nor this " * 5)).getRootHash)
    val selection = buffer.selection(Some(root))
    selection.undecodable shouldBe true
    selection.nodes.size shouldBe buffer.heldCount
  }

  it should "count what the old store would have written against what it writes" taggedAs UnitTest in {
    val buffer = new ArchiveBlockBuffer(new NodeStorage(EphemDataSource()), ArchiveBlockBuffer.DefaultCapBytes)
    val storage = new SerializingMptStorage(buffer)
    val accounts = (0 until 40).foldLeft(MerklePatriciaTrie[ByteString, Account](storage)) { (t, i) =>
      t.put(kec256(ByteString(s"account-$i")), Account(nonce = UInt256(i.toLong)))
    }
    val root = ByteString(accounts.getRootHash)
    val selection = buffer.selection(Some(root))
    selection.undecodable shouldBe false
    selection.emittedNodes should be > selection.writtenNodes
    selection.emittedBytes should be > selection.writtenBytes
    selection.nodes.map(_._1).toSet should contain(root)
  }
