package com.chipprbots.ethereum.jsonrpc

import com.chipprbots.ethereum.domain.CanonicalHeadLock
import com.chipprbots.ethereum.ledger.ChainInsertLock
import com.chipprbots.ethereum.utils.FenceState
import com.chipprbots.ethereum.utils.Logger

/** A chain write of the test namespaces (`testing_commitBlockV1`, `test_rewindToBlock`), under the locks the fence's
  * step 5 passes (spec 023 S5b-4, beacon W2): the head's lock, then [[ChainInsertLock]] shared, as an operator's chain
  * import takes them, and the fence looked at again inside them. A request that passed the -32021 gate before the
  * fence's step 1 then either writes before the barrier (which waits for it), or finds the fence up and writes nothing.
  *
  * `body` must run on the calling thread: both locks are the thread's. A node with no fence wired
  * ([[FenceState.Never]]) runs it as before, with no lock.
  */
private[jsonrpc] object FencedChainWrite extends Logger:

  def apply[A](fence: FenceState, what: => String)(body: => Either[JsonRpcError, A]): Either[JsonRpcError, A] =
    if fence eq FenceState.Never then body
    else
      CanonicalHeadLock.held(what) {
        ChainInsertLock.shared {
          if fence.isFenced then
            log.debug(s"$what refused: the node is fenced")
            Left(JsonRpcError.IngestFenced)
          else body
        }
      }
