package com.chipprbots.ethereum.db.dataSource

import com.chipprbots.ethereum.db.dataSource.DataSource.Key
import com.chipprbots.ethereum.db.dataSource.DataSource.Namespace
import com.chipprbots.ethereum.db.dataSource.DataSource.Value

sealed trait DataUpdate

/** This represent updates to be performed on the DataSource by deleting, updating and inserting new (key-value) pairs.
  *
  * @param namespace
  *   from which the (key-value) pairs will be removed and inserted.
  * @param toRemove
  *   which includes all the keys to be removed from the DataSource.
  * @param toUpsert
  *   which includes all the (key-value) pairs to be inserted into the DataSource. If a key is already in the DataSource
  *   its value will be updated.
  */
case class DataSourceUpdate(namespace: Namespace, toRemove: Seq[Key], toUpsert: Seq[(Key, Value)]) extends DataUpdate

/** This represent updates the DataSource by deleting, updating and inserting new (key-value) pairs. It assumes that
  * caller already properly serialized key and value. Useful when caller knows some pattern in data to avoid generic
  * serialization.
  *
  * @param toRemove
  *   which includes all the keys to be removed from the DataSource.
  * @param toUpsert
  *   which includes all the (key-value) pairs to be inserted into the DataSource. If a key is already in the DataSource
  *   its value will be updated.
  */
case class DataSourceUpdateOptimized(
    namespace: Namespace,
    toRemove: Seq[Array[Byte]],
    toUpsert: Seq[(Array[Byte], Array[Byte])]
) extends DataUpdate

/** Deletes every key in `[fromKey, untilKey)` (unsigned byte order) of `namespace`, in the batch it is part of: what
  * [[DataSource.deleteRange]] does in a write of its own. The updates of a batch apply in their order, so a key written
  * after this one in the same batch stays.
  *
  * One range tombstone in RocksDB, whatever the range holds. Ranges that overlap many times over make its reads of the
  * column family dear: a caller that deletes as it goes gives each range once, from where the last one ended.
  */
case class DataSourceRangeDelete(namespace: Namespace, fromKey: Array[Byte], untilKey: Array[Byte]) extends DataUpdate
