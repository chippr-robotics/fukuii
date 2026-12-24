package com.chipprbots.ethereum.db.storage.pathstate

import java.util.Arrays
import java.util.concurrent.atomic.AtomicLong

import com.chipprbots.ethereum.db.storage.DecodedNodeCache
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.utils.ByteBoundedLru
import com.chipprbots.ethereum.utils.StateReadCacheConfig

/** Verified, decoded trie nodes of the unified layout by '''position''' (B-1140): what the row at a position of CF `t`
  * or CF `u` held when this process last read it, and the hash it was verified against. A hit spares a read of
  * [[PathMptStorage]] the RocksDB get, the keccak of the row and its decode.
  *
  * '''What a hit means.''' The row at the position is, right now, the node with that hash. It holds because of three
  * rules:
  *   - '''Every in-place write evicts what it writes.''' A write of rows goes through the clock ([[StateMoveLog]]):
  *     `inFlight` evicts the positions of its move ([[StateMove.pre]] names every position its batch writes, the same
  *     invariant a view's reads rely on), and `inFlightBarrier` and `inFlightToNoState` clear the cache. The eviction
  *     happens after the epoch has turned odd and before the batch is written.
  *   - '''Only a read of the disk made at the view's own epoch is put''' ([[PathMptStorage]]): the epoch is checked
  *     after the read and again after the put, and an entry whose recheck fails is removed. So a reader that read a row
  *     just before a batch rewrote it either finds the epoch moved and removes its entry, or put it before the writer's
  *     eviction, which then removes it.
  *   - '''A hit is taken only on a view whose epoch has not moved''', and only where the view's layers and reverse
  *     index say nothing of the position: where the view would read the row as it is on disk now.
  *
  * '''What a hit can hide.''' A cached node can mask a row that is missing or damaged on disk until the entry is
  * evicted (a write of that row through the clock, a clear, a barrier, the LRU) or the node restarts: the answer is
  * still the node the parent names, by its hash, but no fault is raised for the row. A row can only be in that state if
  * something changed the disk outside this process's writers. So fault injection (`StateFaultInjection`, EG-5) must run
  * on a stopped node, and the check that follows it on a node started after it.
  *
  * The rows written without the clock are written while there is no anchor, so while no view exists: SNAP's ranges and
  * healing, a checkpoint import, the range deletes of a clear (data-model 7.4). Each of those ends in a hand-off, a
  * barrier that clears the cache, or follows a clear that did. A hit can disagree with the disk only when the disk was
  * changed outside this process's writers, which is corruption, and the answer is then still the node the parent names,
  * by its hash. That is why every reader whose purpose is to find what is on disk reads the rows directly: the audit
  * (`rawRowsAt`), the recovery scans ([[DirectRowMptStorage]]), a repair and a delete of a bad row (`AnchorReach`,
  * `readNoFill`), a presence probe (`rawNodesAt`, `holdsNodeAt`) and the hand-off's root check.
  *
  * '''Why the position and not the hash alone.''' A node's content is fixed by its hash, so for the bytes the hash
  * would do. But on this layout each trie has its rows of its own (`nodesSharedAcrossTries = false`): two accounts with
  * the same storage have the same nodes at two sets of rows. Keyed by hash, a node read under one owner would answer
  * for the other owner's row, which nobody read and which may be a hole (spec 022 V3). And an entry by position is
  * replaced in place when the row changes, and evicted by the position a write names.
  *
  * '''Memory and eviction.''' One process-wide budget (`state-read-caches.path-node-cache-bytes`), in two LRUs: 40% for
  * the account trie's nodes at depth 0 to 4 (69,905 positions at most), which every account lookup passes, kept decoded
  * and weighed as [[DecodedNodeCache.weigh]] does (8x the RLP and a header) plus the key and its entry; and the rest
  * for every other node, kept as the verified row's bytes and decoded on a hit ([[Entry]]). Random lookups, scans and
  * storage tries churn the second and never the first.
  *
  * '''The front.''' The account trie's depth 0 to 3 (4,369 positions) is not in an LRU at all but in an array of this
  * store's own, one slot per position, indexed by the path's nibbles (B-1142): every account lookup passes four of
  * them, and a map lookup each was the largest cost left on the read path. It is bounded by its slot count: at most
  * 4,369 branches of 532 bytes of RLP, about 21 MB at the cache's weights ([[FrontMaxBytes]]), and that bound is taken
  * out of the upper share of the budget, whether the slots are full or not. A budget whose upper share is smaller than
  * the bound has no front: those positions go to the upper LRU. A slot follows the rules of an entry: evicted by
  * position, emptied by a clear, put only by [[putChecked]]. The reserve is taken once from the shared budget; a node
  * has one store (tests, which build many, have one front each beside it).
  *
  * Thread-safe: each LRU is one monitor, held for a map operation; the front's slots are volatile.
  */
final class PathNodeCache private (private val segments: PathNodeCache.Segments, owner: Long):
  import PathNodeCache.*

  /** Bumped by every [[clear]]: a key carries the era in force when the key was made, so a clear leaves the shared LRUs
    * to drop what was kept before it. The era is read at the put, not at the read: an entry put after a clear by a read
    * that began before it lands under the new era. What removes that entry is the epoch recheck of [[putChecked]],
    * which holds because [[clear]] is only called by the clock with the epoch already made odd (`inFlightBarrier`,
    * `inFlightToNoState`), so the reader's view has moved by the time it rechecks.
    */
  private val era = new AtomicLong

  private def keyOf(position: PositionKey): Key = Key(owner, era.get, position)

  private val front = new java.util.concurrent.atomic.AtomicReferenceArray[Entry](FrontSlots)

  private def fromFront(slot: Int, hash: Array[Byte]): MptNode | Null =
    val held = front.get(slot)
    if held != null && Arrays.equals(held.hash, hash) then
      stats.hits.incrementAndGet()
      held.nodeFor()
    else
      stats.misses.incrementAndGet()
      null

  /** [[get]] for a read of the account trie at `path`, without making its position: only the front answers it, and null
    * means "not there" (the caller reads the row as it would on a miss). For a path below the front, null.
    */
  private[pathstate] def getAccountAt(path: com.chipprbots.ethereum.mpt.NibblePath, hash: Array[Byte]): MptNode | Null =
    val slot = if segments.front then frontSlotOf(path) else -1
    if slot < 0 then null
    else
      val held = front.get(slot)
      if held != null && Arrays.equals(held.hash, hash) then
        stats.hits.incrementAndGet()
        held.nodeFor()
      else null

  private def segmentOf(position: PositionKey): ByteBoundedLru[Key, Entry] =
    if position.owner.isEmpty && depthOf(position) <= UpperDepth then segments.upper else segments.lower

  /** The node at `position`, if it is cached and is the node `hash` names; else null. */
  private[pathstate] def get(position: PositionKey, hash: Array[Byte]): MptNode | Null =
    val slot = slotOf(position)
    if slot >= 0 then fromFront(slot, hash)
    else
      val held = segmentOf(position).getOrNull(keyOf(position))
      if held != null && Arrays.equals(held.hash, hash) then
        stats.hits.incrementAndGet()
        held.nodeFor()
      else
        stats.misses.incrementAndGet()
        null

  /** Keeps `node`, read from the row at `position` and verified against `hash`. The caller has checked that the read
    * was of the disk at its view's epoch, and checks it again after this returns ([[PathMptStorage]]).
    */
  private[pathstate] def put(position: PositionKey, hash: Array[Byte], node: MptNode): Unit =
    val slot = slotOf(position)
    if slot >= 0 then front.set(slot, new Entry(hash.clone(), node, null))
    else
      val segment = segmentOf(position)
      val entry =
        if segment eq segments.upper then new Entry(hash.clone(), node, null)
        else new Entry(hash.clone(), null, node.cachedRlpEncoded.getOrElse(node.encode))
      segment.put(keyOf(position), entry)
    stats.puts.incrementAndGet()

  /** [[put]], for a read of the rows made through a view: only while `unmoved` (the view's epoch is the clock's) holds
    * before the put, and removed again when it no longer holds after it. A batch that turned the epoch odd before the
    * put evicted before the entry was there, and the recheck removes it; one that turns it after the recheck finds the
    * entry and evicts it.
    */
  private[pathstate] def putChecked(
      position: PositionKey,
      hash: Array[Byte],
      node: MptNode,
      unmoved: () => Boolean
  ): Unit =
    if unmoved() then
      put(position, hash, node)
      if !unmoved() then remove(position)

  /** Forgets what is kept for `position`: its row is being written, or a read of it was made across a write. */
  private[pathstate] def remove(position: PositionKey): Unit =
    val slot = slotOf(position)
    if slot >= 0 then front.set(slot, null) else segmentOf(position).remove(keyOf(position))

  /** [[remove]] for each of `positions`: the rows a batch is about to write. */
  private[pathstate] def evict(positions: Iterable[PositionKey]): Unit =
    var n = 0L
    positions.foreach { position =>
      remove(position)
      n += 1
    }
    stats.invalidated.addAndGet(n)

  /** Forgets everything kept for this store: every row may change, or none is held. */
  private[pathstate] def clear(): Unit =
    era.incrementAndGet()
    var i = 0
    while i < FrontSlots do
      front.set(i, null)
      i += 1
    stats.clears.incrementAndGet()

  /** The bytes and entries the front holds, at the cache's weights. */
  private[pathstate] def frontUsage: (Long, Long) =
    var bytes = 0L
    var entries = 0L
    var i = 0
    while i < FrontSlots do
      val held = front.get(i)
      if held != null then
        bytes += weigh(held)
        entries += 1
      i += 1
    (bytes, entries)

  /** Whether `position` falls in the protected upper part ([[UpperDepth]]); for tests. */
  private[pathstate] def isUpper(position: PositionKey): Boolean =
    slotOf(position) >= 0 || (segmentOf(position) eq segments.upper)

  /** Whether `position` is in the front; for tests. */
  private[pathstate] def isFront(position: PositionKey): Boolean = slotOf(position) >= 0

  /** The front's slot of `position`, or -1: also when this cache has no front. */
  private def slotOf(position: PositionKey): Int = if segments.front then frontSlotOf(position) else -1

object PathNodeCache:

  /** The account trie's deepest level that is kept in the upper part: depth 0 to 4, 1 + 16 + 256 + 4,096 + 65,536 =
    * 69,905 positions at most.
    */
  val UpperDepth: Int = 4

  /** The account trie's deepest level that is kept in the front ([[PathNodeCache]]): depth 0 to 3. */
  val FrontDepth: Int = 3

  /** Where each depth's slots begin: 16^0 + ... + 16^(d-1). */
  private val FrontBase: Array[Int] = Array(0, 1, 17, 273, 4369)
  val FrontSlots: Int = FrontBase(FrontDepth + 1)

  /** The most the front can hold, beside the budget: every slot a full branch (532 bytes of RLP) at the cache's
    * weights, about 21 MB.
    */
  val FrontMaxBytes: Long = FrontSlots.toLong * (532L * 8 + 160 + EntryOverhead)

  /** The front's slot of an account-trie path, or -1. */
  private[pathstate] def frontSlotOf(path: com.chipprbots.ethereum.mpt.NibblePath): Int =
    val n = path.length
    if n > FrontDepth then -1
    else
      var value = 0
      var i = 0
      while i < n do
        value = (value << 4) | (path(i) & 0xf)
        i += 1
      FrontBase(n) + value

  /** The front's slot of a position, or -1: from its hex-prefix path, without decoding it to nibbles. */
  private[pathstate] def frontSlotOf(position: PositionKey): Int =
    if position.owner.isDefined then -1
    else
      val n = depthOf(position)
      if n > FrontDepth then -1
      else
        val hp = position.hp
        // an odd path's first nibble is the low half of the first byte; then two nibbles a byte
        var value = if n % 2 == 1 then hp(0) & 0xf else 0
        var i = 1
        while i < hp.length do
          value = (value << 8) | (hp(i) & 0xff)
          i += 1
        FrontBase(n) + value

  /** The upper part's share of the budget (B-1142). ETH mainnet's account trie at block 2,331,337 has 4,369 full
    * branches at depth 0 to 3 and 65,528 rows at depth 4 (248 bytes of RLP on average): about 182 MB decoded at these
    * weights, which 40% of the default 512 MiB holds. On today's mainnet depth 4 is full branches (about 310 MB) and
    * the upper part keeps what it can of it, by LRU.
    */
  val UpperShare: Double = 0.4

  /** What a key and its entry cost beyond the node: the key's object and array (a tag, an owner, a path: up to 66
    * bytes), the 32-byte hash and its array, the LRU's map entry and soft reference.
    */
  val EntryOverhead: Long = 320L

  /** The same for an entry of the lower part, which keeps the verified row's bytes and no decoded node: the bytes'
    * array header, the entry, and the rest as [[EntryOverhead]] without the decoded node's share.
    */
  val RawOverhead: Long = 256L

  private[pathstate] def weigh(entry: Entry): Long =
    val node = entry.node
    if node != null then DecodedNodeCache.weigh(node) + EntryOverhead
    else entry.raw.nn.length.toLong + RawOverhead

  /** The number of nibbles of a position's path, from its hex-prefix encoding (as a non-leaf). */
  private[pathstate] def depthOf(position: PositionKey): Int =
    val hp = position.hp
    if hp.isEmpty then 0 else (hp.length - 1) * 2 + ((hp(0) >> 4) & 1)

  /** A node verified against `hash`: decoded (`node`) in the upper part, where every account lookup passes and a decode
    * on every hit would cost more than it saves; as the row's bytes (`raw`) in the lower part, decoded on a hit
    * (B-1142). A deep node is mostly a leaf of about 100 bytes, which decoded weighs about 1.3 KB here and as bytes
    * about 360: depth 5 of the account trie at block 2,331,337 (469,700 rows) is about 610 MB decoded and 170 MB as
    * bytes. A hit on bytes still spares the RocksDB read and the keccak: the bytes were verified when they were put.
    */
  final private[pathstate] class Entry(val hash: Array[Byte], val node: MptNode | Null, val raw: Array[Byte] | Null):
    def nodeFor(): MptNode =
      val decoded = node
      if decoded != null then decoded else MptStorage.decodeNode(raw.nn, hash)

  /** The position, as one array: a tag for the trie's kind, the owner for a storage trie, then the hex-prefix path. The
    * tag keeps a path of the account trie from ever equalling an owner and a path.
    */
  final private[pathstate] class Key(val owner: Long, val era: Long, val bytes: Array[Byte]):
    // A mixing hash of the bytes, seeded by the owner and the era. `Arrays.hashCode` (31 * h + b) of a path of 1 to 4
    // bytes spreads over a few thousand values: positions of the account trie's upper levels collided into the same
    // bins of the LRU's map, which turned them into trees that a non-Comparable key searches linearly (B-1142).
    private val hashed: Int =
      scala.util.hashing.MurmurHash3.bytesHash(bytes, java.lang.Long.hashCode(owner * 31 + era))
    override def hashCode: Int = hashed
    override def equals(that: Any): Boolean = that match // java.lang.Object.equals signature is fixed by the JVM
      case k: Key =>
        (k eq this) || (k.hashed == hashed && k.owner == owner && k.era == era && Arrays.equals(k.bytes, bytes))
      case _ => false

  private[pathstate] object Key:
    def apply(owner: Long, era: Long, position: PositionKey): Key =
      val hp = position.hp
      val bytes = position.owner match
        case None =>
          val a = new Array[Byte](1 + hp.length)
          hp.copyToArray(a, 1)
          a
        case Some(trie) =>
          val a = new Array[Byte](1 + trie.length + hp.length)
          a(0) = 1
          trie.copyToArray(a, 1)
          hp.copyToArray(a, 1 + trie.length)
          a
      new Key(owner, era, bytes)

  /** The two LRUs, and whether the upper share keeps the front's reserve ([[FrontMaxBytes]]) for it. */
  final private[pathstate] class Segments(
      val upper: ByteBoundedLru[Key, Entry],
      val lower: ByteBoundedLru[Key, Entry],
      val front: Boolean
  ):
    def maxBytes: Long = upper.maxBytes + lower.maxBytes + (if front then FrontMaxBytes else 0L)
    def sizeBytes: Long = upper.sizeBytes + lower.sizeBytes
    def entries: Long = upper.entries.toLong + lower.entries
    def evictions: Long = upper.evictions + lower.evictions

  private def segments(maxBytes: Long, strong: Boolean): Segments =
    val upper = (maxBytes * UpperShare).toLong
    val front = maxBytes > 0 && upper >= FrontMaxBytes
    new Segments(
      new ByteBoundedLru[Key, Entry](if front then upper - FrontMaxBytes else upper, weigh, strong),
      new ByteBoundedLru[Key, Entry](maxBytes - upper, weigh, strong),
      front
    )

  /** What every cache of the process has done since it started: what the metrics read (`db.state.node-cache.*`). */
  final class Stats:
    val hits = new AtomicLong
    val misses = new AtomicLong
    val puts = new AtomicLong
    val invalidated = new AtomicLong
    val clears = new AtomicLong

  val stats: Stats = new Stats

  private val owners = new AtomicLong

  /** One budget for the whole process, so that it bounds the heap however many stores there are (a test builds
    * hundreds).
    */
  private lazy val shared: Segments =
    segments(StateReadCacheConfig.pathNodeCacheBytes, StateReadCacheConfig.pathNodeCacheStrong)

  /** The bytes, entries and evictions of the process-wide budget, for the metrics. */
  def sharedBytes: Long = shared.sizeBytes
  def sharedEntries: Long = shared.entries
  def sharedEvictions: Long = shared.evictions

  /** A cache for one [[PathStateStorage]] on the process-wide budget; `None` when that budget is 0. Two stores never
    * see each other's entries: each has an owner of its own.
    */
  def forStorage(): Option[PathNodeCache] =
    Option.when(shared.maxBytes > 0)(new PathNodeCache(shared, owners.incrementAndGet()))

  /** A cache with a budget of its own, for a test that measures it. */
  private[pathstate] def withOwnBudget(maxBytes: Long, strong: Boolean = true): PathNodeCache =
    new PathNodeCache(segments(maxBytes, strong), owners.incrementAndGet())

  /** The bytes and entries a cache made by [[withOwnBudget]] holds, and its evictions; for tests. */
  private[pathstate] def usage(cache: PathNodeCache): (Long, Long, Long) =
    val (frontBytes, frontEntries) = cache.frontUsage
    (cache.segments.sizeBytes + frontBytes, cache.segments.entries + frontEntries, cache.segments.evictions)
