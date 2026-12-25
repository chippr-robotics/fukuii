package com.chipprbots.ethereum.db.components

import java.nio.file.Paths

import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.db.dataSource.RocksDbReadOnly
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
    refuseBeforeOpening()
    val rocks = RocksDbDataSource(instanceConfig.Db.RocksDb, Namespaces.nsSeq)
    val settings = instanceConfig.Db.writeBackBuffer
    if writesMayBeBuffered && settings.enabled then
      new WriteBackDataSource(rocks, settings.budget(Runtime.getRuntime.maxMemory), settings.maxAge)
    else rocks

  /** [[StateLayoutGuard]] on the database opened read-only, so that one it refuses is left as it was, to the byte
    * (B-1156). The open below is not free of effect: it replays the log into new files and adds the column families
    * this build has and the database lacks, after which the version that wrote it no longer opens it.
    *
    * No database, or one that cannot be read, is left to that open, which makes it or says what is wrong with it.
    */
  private def refuseBeforeOpening(): Unit =
    val path = instanceConfig.Db.RocksDb.path
    RocksDbReadOnly.open(Paths.get(path)).foreach { db =>
      try
        StateLayoutGuard
          .refusalOf(instanceConfig.statePathLive, new AppStateStorage(db), new BlockNumberMappingStorage(db))
          .foreach { why =>
            throw new StateLayoutGuard.Refused(s"$why The database is $path; nothing in it was changed.")
          }
      finally db.close()
    }
