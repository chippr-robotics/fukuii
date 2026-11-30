package com.chipprbots.ethereum.jsonrpc

import com.chipprbots.ethereum.db.storage.history.HistoryRange

/** The RPC layer's view of the history the node holds (spec 018 C9, decision 7). `BlockchainReader` does not consult
  * it: consensus readers need rows outside it.
  *
  * This part answers the range methods (`eth_getLogs`, `eth_getFilterLogs`, `eth_getFilterChanges`, `trace_filter`,
  * GraphQL `logs`): a range that reaches the gap, the blocks above the cutoff that are not held yet, is refused whole
  * and up front, in O(1), whatever the filter, where it used to come back short. Single-block methods keep their null
  * in the gap and `eth_feeHistory` its prefix (conduit B3); the cutoff's own answer (4444) comes with the policy.
  */
object HistoryGate:

  /** `Left(-32000 "block body not found")` when `[from, to]` reaches a block above the cutoff that is not held. */
  def checkRange(range: HistoryRange, from: BigInt, to: BigInt): Either[JsonRpcError, Unit] =
    if range.rangeReachesGap(from, to) then Left(JsonRpcError.BlockBodyNotFound) else Right(())
