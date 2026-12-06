package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.ConcurrentHashMap

import org.apache.pekko.util.ByteString

import scala.annotation.unused

import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.MptStorageDecorator
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.mpt.NibblePath

/** A world of its own over the state of the pending block, for one execution that commits nothing: `eth_call`,
  * `eth_estimateGas`, `eth_createAccessList` and the trace calls (B-662).
  *
  * The pending block's world is the one the node keeps for as long as the block is the pending one, and every reader of
  * `pending` is given that same world. An execution persists the worlds it makes (`BlockPreparator.executeTransaction`
  * persists after each transaction, and a call is one), and what it persists goes to the world's storage: on the
  * unified layout the layer of the view the build was made on, which then holds every node every call ever wrote for as
  * long as the block is kept; on the hash layout the build's buffer, which is shared and is not thread-safe, so that
  * two calls at once wrote into one map. Over this storage the call reads what the pending block's world holds, the
  * state of the head and what the build wrote, and writes only into a map of its own, which goes with the call.
  *
  * Nothing it answers differs: the same root, the same nodes (read), the same code (the code the build deployed is in
  * the pending world and nowhere else, B-230).
  */
object PendingScratch:

  /** A storage over `base` that the caller alone writes to: reads fall through to `base`, which is never written. For a
    * caller that builds its own world over the pending block's state (eth_simulateV1, B-675).
    */
  def storageOver(base: MptStorage): MptStorage =
    new Storage(base, new ConcurrentHashMap[ByteString, Array[Byte]]())

  /** A world over `pending`'s state: its root, its code and its rules, with a storage the call writes to alone. */
  def over(pending: InMemoryWorldStateProxy): InMemoryWorldStateProxy =
    InMemoryWorldStateProxy(
      evmCodeStorage = pending.evmCodeStorage,
      mptStorage = storageOver(pending.stateStorage),
      getBlockHashByNumber = pending.getBlockByNumber,
      accountStartNonce = pending.accountStartNonce,
      stateRootHash = pending.stateRootHash,
      noEmptyAccounts = pending.noEmptyAccountsCond,
      ethCompatibleStorage = pending.ethCompatibleStorage,
      flatSlotStorage = pending.flatSlotStorage
    ).withDeployedCode(pending.deployedCode)

  /** The nodes the call wrote, by hash (content-addressed: a node is the same whichever trie holds it, and whichever
    * version of the world), over `underlying`, which it never writes. A read finds what the call wrote first, and then
    * asks `underlying` for the node, where its trie places it (a position store reads by position, as it does for the
    * pending world itself: `forOwner` and `getAt` reach it). A removal is ignored, as every execution that commits
    * nothing ignores it: an older world of the call may still be read (the access list of a block reads a world after
    * the next one persisted), and nothing is ever persisted anywhere.
    */
  final private[jsonrpc] class Storage(
      protected val underlying: MptStorage,
      written: ConcurrentHashMap[ByteString, Array[Byte]]
  ) extends MptStorageDecorator:

    override protected def decorate(scoped: MptStorage): MptStorage = new Storage(scoped, written)

    override protected def read(hash: Array[Byte], path: NibblePath | Null): MptNode =
      Option(written.get(ByteString.fromArrayUnsafe(hash))) match
        case Some(encoded) => MptStorage.decodeNode(encoded, hash)
        case None          => super.read(hash, path)

    override protected def update(
        newRoot: Option[MptNode],
        @unused removals: MptStorageDecorator.Removals
    ): Option[MptNode] =
      val (collapsed, toUpsert) = MptStorage.collapseNode(newRoot)
      toUpsert.foreach((hash, encoded) => written.put(hash, encoded))
      collapsed

    // nothing of the call is written to the pending world's storage, whatever the trie asks
    override def persist(): Unit = ()

    override def resetOwner(@unused owner: ByteString): Unit = ()

    /** How many nodes the call has written: for a test. */
    private[jsonrpc] def writtenCount: Int = written.size()
