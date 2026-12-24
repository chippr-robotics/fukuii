package com.chipprbots.ethereum.db.storage

import com.chipprbots.ethereum.db.dataSource.DataSource

/** Whether the rows of CF `t` and CF `u` may be written directly ([[PathNodeStorage]]'s upserts and removals: SNAP,
  * healing, a checkpoint's rows), apart from the batches of `PathStateStorage` (spec 018 data-model 15.3, B-1149).
  *
  * They may not on '''an archive that holds a state''': its history reads the live row for every height since a
  * position last changed, so a row written there with no history row changes the past. Such a writer runs only while
  * the datadir has no anchor; this holds it to that. The store of the state says when there is one.
  *
  * One for a data source, in memory: a sync writes a row for each trie node, and a read of the anchor for each would be
  * paid by every one of them. A process that opens a datadir without its state store is not held to it.
  */
final private[db] class DirectRowWrites:
  private val lock = new java.util.concurrent.locks.ReentrantReadWriteLock
  @volatile private var refused = false

  /** Once this returns, no direct write is under way that began before it. */
  def refuse(refused: Boolean): Unit =
    lock.writeLock().lock()
    try this.refused = refused
    finally lock.writeLock().unlock()

  /** Asked as an update is made, so that a writer that buffers fails where it made it. What holds is [[write]]. */
  @throws[IllegalStateException]("on an archive that holds a state")
  def check(): Unit =
    if refused then
      throw new IllegalStateException(
        "A row of the state was to be written directly into an archive that holds a state: its history would be wrong " +
          "for every block since that row last changed. Nothing was written"
      )

  /** Runs `body`, which writes rows, whenever they were made: a writer may have held them over a hand-off. */
  @throws[IllegalStateException]("on an archive that holds a state: `body` was not run")
  def write(body: => Unit): Unit =
    lock.readLock().lock()
    try
      check()
      body
    finally lock.readLock().unlock()

private[db] object DirectRowWrites:
  // by identity: no data source defines an equality of its own
  private val ofSources = new java.util.WeakHashMap[DataSource, DirectRowWrites]

  def of(dataSource: DataSource): DirectRowWrites =
    ofSources.synchronized(ofSources.computeIfAbsent(dataSource, _ => new DirectRowWrites))
