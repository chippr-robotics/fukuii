package com.chipprbots.ethereum.db.components

import java.nio.file.Paths

import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.db.dataSource.WriteBackDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BlockNumberMappingStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.StateLayoutGuard
import com.chipprbots.ethereum.utils.InstanceConfigProvider

trait RocksDbDataSourceComponent extends DataSourceComponent:
  self: InstanceConfigProvider =>

  /** Whether this process imports in bulk, so that its writes may be buffered ([[WriteBackDataSource]], B-1128). It
    * only makes that possible: nothing is buffered outside `WriteBackDataSource.buffered`.
    */
  protected def writesMayBeBuffered: Boolean = false

  override lazy val dataSource: DataSource =
    // B-1156: the guard, on a read-only open, before the open below changes anything
    StateLayoutGuard.checkBeforeOpening(Paths.get(instanceConfig.Db.RocksDb.path)) { db =>
      StateLayoutGuard.refusalOf(
        instanceConfig.statePathLive,
        new AppStateStorage(db),
        new BlockNumberMappingStorage(db)
      )
    }
    val rocks = RocksDbDataSource(instanceConfig.Db.RocksDb, Namespaces.nsSeq)
    val settings = instanceConfig.Db.writeBackBuffer
    if writesMayBeBuffered && settings.enabled then
      new WriteBackDataSource(rocks, settings.budget(Runtime.getRuntime.maxMemory), settings.maxAge)
    else rocks
