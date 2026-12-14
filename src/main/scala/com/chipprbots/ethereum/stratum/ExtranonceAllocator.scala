package com.chipprbots.ethereum.stratum

import org.apache.pekko.util.ByteString

/** The extranonces of the node's EthereumStratum/1.0.0 sessions (spec 031 S5, research R-09): each live session holds
  * one, `bytes` long (`extranonce-bytes`, 2 or 3), and no two live sessions hold the same, so their nonce spaces never
  * overlap where they mine the same job (two sessions of one login share its jobs).
  *
  * Bounded: 65,536 values at 2 bytes, 16,777,216 at 3. A session gives its value back when it ends ([[release]]), and a
  * value given back is handed out again once the cursor comes round to it: the allocator walks forward from the last
  * value it gave, so a value just let go is the last to be reused. With every value held, [[allocate]] is None: the
  * subscribe is refused and the connection closed. `max-connections` may be far above 65,536; a node that expects more
  * than 65,536 ES1 sessions at once sets `extranonce-bytes = 3`.
  *
  * One instance per node, shared by every listener's connections. Thread-safe: connections allocate and release on
  * their own stream threads.
  */
final class ExtranonceAllocator(val bytes: Int):
  require(bytes == 2 || bytes == 3, s"an extranonce is 2 or 3 bytes, was $bytes")

  /** How many values there are. */
  val capacity: Int = 1 << (8 * bytes)

  private val held = new java.util.BitSet(capacity)
  private var cursor = 0
  private var count = 0

  /** A value no live session holds, now held; None where every value is held. */
  def allocate(): Option[ByteString] = synchronized {
    val after = held.nextClearBit(cursor)
    val free = if after < capacity then after else held.nextClearBit(0)
    Option.when(free < capacity) {
      held.set(free)
      count += 1
      cursor = (free + 1) % capacity
      encode(free)
    }
  }

  /** Gives `extranonce` back. A value not held (released twice, or never given) is ignored. */
  def release(extranonce: ByteString): Unit = synchronized {
    if extranonce.length == bytes then
      val value = decode(extranonce)
      if held.get(value) then
        held.clear(value)
        count -= 1
  }

  /** The values held now. */
  def inUse: Int = synchronized(count)

  private def encode(value: Int): ByteString =
    ByteString((0 until bytes).map(i => (value >>> (8 * (bytes - 1 - i))).toByte).toArray)

  private def decode(extranonce: ByteString): Int = extranonce.foldLeft(0)((acc, b) => (acc << 8) | (b & 0xff))
