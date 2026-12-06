package com.chipprbots.ethereum.blockchain.sync

import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo

/** Whether a peer is further on than this node's head, as core-geth's chain syncer asks it before it downloads
  * (`eth/sync.go` `nextSyncOp`: a peer with more total difficulty). A peer is ahead when it claims a higher block, or
  * when its total difficulty is known (above zero) and heavier than the head's. A head with no stored weight is judged
  * by blocks alone. Used by SNAP's give-up of its wait for peers (B-656) and the unified layout's snap-peer
  * precondition (B-664).
  */
object PeerAhead:

  def of(info: PeerInfo, headNumber: BigInt, headWeight: Option[ChainWeight]): Boolean =
    info.maxBlockNumber > headNumber ||
      (info.chainWeight.totalDifficulty.value > 0 && headWeight.exists(info.chainWeight > _))
