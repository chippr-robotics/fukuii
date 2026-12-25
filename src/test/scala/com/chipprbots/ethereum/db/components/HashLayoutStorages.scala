package com.chipprbots.ethereum.db.components

/** [[Storages.DefaultStorages]] on the hash-keyed layout, which no node runs on: for the suites that build storages of
  * their own and test that store (its reference counts, its prune, the checkpoint formats read into it), until spec 018
  * C8b deletes it (T280).
  */
trait HashLayoutStorages extends Storages.DefaultStorages:
  dataSourcesComp: DataSourceComponent & Storages.PruningModeComponent =>

  override protected def statePathLive: Boolean = false
