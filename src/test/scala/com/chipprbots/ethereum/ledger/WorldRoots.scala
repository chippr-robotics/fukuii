package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

extension (world: InMemoryWorldStateProxy)
  /** The state root of `world` as it stands. A transaction leaves its world with the tries unhashed (B-1270), and
    * reading `stateRootHash` off one is an error.
    */
  def rootOnceSaved: ByteString = InMemoryWorldStateProxy.persistState(world).stateRootHash
