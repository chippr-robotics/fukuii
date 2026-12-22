package com.chipprbots.ethereum.db.storage.pathstate

import com.chipprbots.ethereum.db.dataSource.BufferedEphemDataSource
import com.chipprbots.ethereum.db.dataSource.EphemDataSource

/** Every move of the head [[HeadMoveSpec]] makes, forks and pruning among them, on chains whose writes go through a
  * write-back buffer (B-1128) small enough that a move meets rows and records that were flushed and ones that were not.
  */
class BufferedHeadMoveSpec extends HeadMoveSpec:
  override protected def newSource(): EphemDataSource = new BufferedEphemDataSource(maxBytes = 4000L).begin()
