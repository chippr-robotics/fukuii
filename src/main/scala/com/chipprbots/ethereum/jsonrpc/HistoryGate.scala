package com.chipprbots.ethereum.jsonrpc

import com.chipprbots.ethereum.db.storage.history.HistoryRange

/** The RPC layer's view of the history the node holds (spec 018 C9, decision 7). `BlockchainReader` does not consult
  * it: consensus readers need rows outside it (ommer validation, state recovery, the Engine API's executed check).
  *
  * The order is cutoff first (Cd-C1, V-N2): a block below the cutoff answers 4444 "pruned history unavailable" whether
  * its rows still exist or not, so a row the prune has not reached yet never flips between answered and 4444. Above the
  * cutoff and not held (the gap), single-block methods keep their null and `eth_feeHistory` its prefix (conduit B3);
  * the range methods (`eth_getLogs`, `eth_getFilterLogs`, `eth_getFilterChanges`, `trace_filter`, GraphQL `logs`) are
  * refused whole and up front, in O(1), whatever the filter, where they used to come back short.
  */
object HistoryGate:

  /** `Left(4444)` when block `number` is below the cutoff. */
  def cutoffFirst(range: HistoryRange, number: BigInt): Either[JsonRpcError, Unit] =
    if number < range.cutoff then Left(JsonRpcError.PrunedHistory) else Right(())

  /** A range `[from, to]`: `Left(4444)` when `from` is below the cutoff (refused whole, not clipped: go-ethereum
    * `eth/filters/api.go:484`, `:539`), else `Left(-32000 "block body not found")` when it reaches a block above the
    * cutoff that is not held. An empty range (`from > to`) reaches nothing.
    */
  def checkRange(range: HistoryRange, from: BigInt, to: BigInt): Either[JsonRpcError, Unit] =
    if from <= to && from < range.cutoff then Left(JsonRpcError.PrunedHistory)
    else if range.rangeReachesGap(from, to) then Left(JsonRpcError.BlockBodyNotFound)
    else Right(())
