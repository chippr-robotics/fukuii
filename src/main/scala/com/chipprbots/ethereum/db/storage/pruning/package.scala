package com.chipprbots.ethereum.db.storage

package object pruning:

  enum PruningMode:
    case ArchivePruning
    case BasicPruning(history: Int)
    case InMemoryPruning(history: Int)

  export PruningMode.{ArchivePruning, BasicPruning, InMemoryPruning}
