package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Address

/** What the EIP-7702 authorizations of a mined transaction did, in order, as `StxLedger.replayAuthorizations` found
  * (B-1302). For reading only: execution makes none of these.
  *
  * @param result
  *   the transaction's own result, by which a caller tells whether the replay ran as import did
  */
final case class AuthorizationReplay(seen: Vector[AuthorizationReplay.Seen], result: TxResult)

object AuthorizationReplay:

  /** @param authority
    *   who signed it; none where the chain, the nonce's bound or the signature does not count
    * @param nonce
    *   the authority's nonce, and `code` its code, just before this one's turn
    * @param accepted
    *   whether it was valid then
    * @param stands
    *   whether it also stayed: all are undone where the gas ran out before the transaction's first call
    */
  final case class Seen(authority: Option[Address], nonce: BigInt, code: ByteString, accepted: Boolean, stands: Boolean)
