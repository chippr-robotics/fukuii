package com.chipprbots.ethereum.db.dataSource

import cats.effect.IO

import scala.concurrent.duration.*

import fs2.Stream

import com.chipprbots.ethereum.db.dataSource.DataSource.*
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource.IterationError

/** The in-memory source a test node must have by its type, with a [[WriteBackDataSource]] in front of what it stores
  * in: `rocks`, or its own `storage` map. It buffers from [[begin]] on, and with no end to it a test can lose what is
  * buffered, as a crash does.
  */
class BufferedEphemDataSource(maxBytes: Long, rocks: Option[RocksDbDataSource] = None) extends EphemDataSource(Map()):

  /** This source as it is without the buffer. */
  private object Own extends EphemDataSource(Map()):
    override def get(namespace: Namespace, key: Key): Option[Value] = outer.getOwn(namespace, key)
    override def update(updates: Seq[DataUpdate]): Unit = outer.updateOwn(updates)
    override def deleteRange(namespace: Namespace, from: Array[Byte], until: Array[Byte]): Unit =
      outer.deleteRangeOwn(namespace, from, until)
    override def scanRange(
        namespace: Namespace,
        from: Array[Byte],
        until: Array[Byte]
    ): Iterator[(Array[Byte], Array[Byte])] = outer.scanRangeOwn(namespace, from, until)
    override def iterate(): Stream[IO, Either[IterationError, (Array[Byte], Array[Byte])]] = outer.iterateOwn()
    override def iterate(namespace: Namespace): Stream[IO, Either[IterationError, (Array[Byte], Array[Byte])]] =
      outer.iterateOwn(namespace)
  private def outer: BufferedEphemDataSource = this
  private def getOwn(namespace: Namespace, key: Key) = super.get(namespace, key)
  private def updateOwn(updates: Seq[DataUpdate]): Unit = super.update(updates)
  private def deleteRangeOwn(namespace: Namespace, from: Array[Byte], until: Array[Byte]): Unit =
    super.deleteRange(namespace, from, until)
  private def scanRangeOwn(namespace: Namespace, from: Array[Byte], until: Array[Byte]) =
    super.scanRange(namespace, from, until)
  private def iterateOwn() = super.iterate()
  private def iterateOwn(namespace: Namespace) = super.iterate(namespace)

  val buffer: WriteBackDataSource = new WriteBackDataSource(rocks.getOrElse(Own), maxBytes, 1.day)

  def begin(): this.type =
    buffer.begin()
    this

  def end(): Unit = buffer.end()

  override def get(namespace: Namespace, key: Key): Option[Value] = buffer.get(namespace, key)
  override def getOptimized(namespace: Namespace, key: Array[Byte]): Option[Array[Byte]] =
    buffer.getOptimized(namespace, key)
  override def multiGetOptimized(namespace: Namespace, keys: Seq[Array[Byte]]): Seq[Option[Array[Byte]]] =
    buffer.multiGetOptimized(namespace, keys)
  override def deleteRange(namespace: Namespace, from: Array[Byte], until: Array[Byte]): Unit =
    buffer.deleteRange(namespace, from, until)
  override def scanRange(
      namespace: Namespace,
      from: Array[Byte],
      until: Array[Byte]
  ): Iterator[(Array[Byte], Array[Byte])] = buffer.scanRange(namespace, from, until)
  override def scanRangeLimit(
      namespace: Namespace,
      from: Array[Byte],
      until: Array[Byte],
      limit: Int
  ): Iterator[(Array[Byte], Array[Byte])] = buffer.scanRangeLimit(namespace, from, until, limit)
  override def update(updates: Seq[DataUpdate]): Unit = buffer.update(updates)
  override def updateSync(updates: Seq[DataUpdate]): Unit = buffer.updateSync(updates)
  override def iterate(): Stream[IO, Either[IterationError, (Array[Byte], Array[Byte])]] = buffer.iterate()

  /** An in-memory source's keys keep their namespace, and its users strip it. */
  override def iterate(namespace: Namespace): Stream[IO, Either[IterationError, (Array[Byte], Array[Byte])]] =
    if rocks.isEmpty then buffer.iterate(namespace)
    else buffer.iterate(namespace).map(_.map((key, value) => (namespace.toArray ++ key, value)))
