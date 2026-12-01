package com.chipprbots.ethereum.db.storage.history

/** A loop a test drives until the store reaches a state, with a bound: a prune, a compaction or an un-indexer that does
  * not advance (a cursor not written, a marker not moved) fails the test where it stands, and does not hang the suite.
  */
object BoundedLoop:
  val MaxSteps: Int = 20000

  def whileDo(cond: => Boolean)(body: => Unit): Unit =
    var steps = 0
    while cond do
      steps += 1
      if steps > MaxSteps then
        throw new AssertionError(s"the loop did not end in $MaxSteps steps: the work does not advance")
      body
