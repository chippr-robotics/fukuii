package com.chipprbots.ethereum.jsonrpc

/** What the logs of the running searches may hold together (B-1338). One account per search.
  *
  *   - Each search holds up to [[LogMemory.FreePerSearch]] without asking, so a small one is never refused.
  *   - What it holds above that comes out of one budget, shared by all of them.
  *   - When the budget has no room, ONE search at a time may go on without it, and is then bounded by the heap alone,
  *     as every search was before there was a budget: a search that fits the node today still does. Any other that
  *     needs more is refused.
  *
  * So the searches together hold at most what the largest one needs, plus the budget, plus the free part of each. A
  * `budget` of 0 refuses nothing.
  */
final private[jsonrpc] class LogMemory(budget: Long, freePerSearch: Long = LogMemory.FreePerSearch):
  private var shared = 0L
  private var unbounded: Option[Account] = None

  /** The bytes of the budget in use. */
  def inUse: Long = synchronized(shared)

  final class Account:
    private var held = 0L
    private var charged = 0L

    /** Counts `bytes` more for this search; false where there is no room for them. */
    def add(bytes: Long): Boolean = LogMemory.this.synchronized {
      held += bytes
      val more = (held - freePerSearch).max(0L) - charged
      if budget <= 0 || more <= 0 || unbounded.contains(this) then true
      else if shared + more <= budget then
        shared += more
        charged += more
        true
      else if unbounded.isEmpty then
        // what it had taken goes back: the others have the whole budget
        unbounded = Some(this)
        shared -= charged
        charged = 0L
        true
      else false
    }

    def close(): Unit = LogMemory.this.synchronized {
      shared -= charged
      charged = 0L
      held = 0L
      if unbounded.contains(this) then unbounded = None
    }

  def account(): Account = new Account

object LogMemory:
  val FreePerSearch: Long = 4L * 1024 * 1024

  /** The budget counts a search's logs while they are collected: an account closes when its scan returns, and the
    * answer being written after that is not counted. The figure per log is reasoned, not measured, and takes in what
    * the answer will need: the log object and its hashes (about 500 bytes), its JSON tree and its part of the response
    * text (about 1,000), for each topic the bytes and their hex form twice (about 200), and for the data its bytes,
    * their hex string and the response text, with the copy a growing buffer makes (about 6 bytes for each byte of
    * data).
    */
  def bytesOf(topics: Int, dataLength: Int): Long = 1500L + 200L * topics + 6L * dataLength
