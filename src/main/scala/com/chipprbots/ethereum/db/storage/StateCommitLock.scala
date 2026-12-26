package com.chipprbots.ethereum.db.storage

/** The state's commit lock: one for the process, as it was when the reference-counted state store owned it (spec 018
  * C8b).
  *
  * '''Order.''' The head's lock ([[com.chipprbots.ethereum.domain.CanonicalHeadLock]]), then the chain insert lock,
  * then this one; [[pathstate.StateLock]] is inside it. A thread that holds this one and asks for the head's lock is
  * told so (B-511), and an import started by a thread that holds it stays on that thread (B-1092).
  *
  * '''Who takes it.''' [[EvmCodeStorage.deleteBadCode]]: two deletes, and what each looks at from the head before it
  * deletes, are one after the other. A block's commit on the unified layout is under [[pathstate.StateLock]] and does
  * not take this one, so a delete of code reads the code again just before it deletes. Nor does the code of a block
  * committed apart ([[pathstate.PathStagedBlock.commitApart]]): it is written on its own, before the block's layer is
  * kept, under no lock at all.
  */
object StateCommitLock:

  private[storage] val lock = new Object

  /** Whether this thread holds the lock: the head's lock is taken before it, never inside it (B-511). */
  private[ethereum] def heldByCurrentThread: Boolean = Thread.holdsLock(lock)
