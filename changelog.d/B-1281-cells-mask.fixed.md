- **A `Cells` reply may hold fewer cells than were asked for (B-1281).** On eth/72 a peer that lacks some of the cells
  says so by clearing their bits in its reply's mask, as devp2p allows. fukuii now keeps such a peer and asks another
  provider for the transaction. A cell that was not asked for, or a count that does not match the mask, still drops the
  peer.
