package com.chipprbots.scalanet.discovery.ethereum

import scala.concurrent.duration.*

/** How long to wait between two lookups while the node wants peers. */
object LookupPause:

  /** The longest pause. */
  val Max: FiniteDuration = 64.seconds

  /** Up to here the pause grows while lookups find nodes nobody has seen, if only for the search itself. It is short
    * enough to find a small chain among many strangers (measured with `DiscoverySimulation`).
    */
  val MaxWhileSearching: FiniteDuration = 4.seconds

  /** What a lookup brought, the best that applies. */
  enum Yield:
    /** A node to dial that is new. */
    case Candidate

    /** Nodes of other chains that are new: the search gets on. */
    case Strangers

    /** Nothing new, or nothing that we want more of. */
    case Nothing

  /** The pause after a lookup that brought this: `min` after a new node to dial, else longer than before, or as long.
    */
  def next(
      current: FiniteDuration,
      brought: Yield,
      min: FiniteDuration,
      max: FiniteDuration = Max
  ): FiniteDuration =
    val longer = (current * 2).max(min).min(max)
    brought match
      case Yield.Candidate => min
      case Yield.Strangers => longer.min(current.max(MaxWhileSearching))
      case Yield.Nothing   => longer
