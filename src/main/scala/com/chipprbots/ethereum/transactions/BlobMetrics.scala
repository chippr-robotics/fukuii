package com.chipprbots.ethereum.transactions

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder

import io.micrometer.core.instrument.FunctionCounter
import io.micrometer.core.instrument.Gauge

import com.chipprbots.ethereum.metrics.Metrics
import com.chipprbots.ethereum.network.NodeClientType

/** What the pool holds of blobs, what peers sent of them, and who was disconnected over them (B-1319). It observes and
  * decides nothing. Written by the pool's actor, read by the metrics endpoint.
  *
  * An instance, not an object, so that a test counts its own pool's.
  */
final class BlobMetrics:
  import BlobMetrics.*

  private val txs = Held.values.map(_ -> new AtomicLong).toMap
  private val bytes = Held.values.map(_ -> new AtomicLong).toMap
  private val evictedTxs = new LongAdder
  private val evictedBytes = new LongAdder
  private val received = Form.values.map(_ -> new LongAdder).toMap
  private val taken = Holding.values.map(_ -> new LongAdder).toMap
  private val completedTxs = new LongAdder
  private val dropped =
    (for over <- Over.values; client <- Clients yield (over, client) -> new LongAdder).toMap

  /** What is held now: how many transactions, and the bytes they count. */
  def holds(held: Held, transactions: Int, size: Long): Unit =
    txs(held).set(transactions.toLong)
    bytes(held).set(size)

  /** A blob transaction was pushed out of the pool to make room for others, with its `size` bytes. */
  def evicted(size: Long): Unit =
    evictedTxs.increment()
    evictedBytes.add(size)

  /** A peer sent `size` bytes, whether they were of use or not. */
  def received(form: Form, size: Long): Unit = received(form).add(size)

  /** A blob transaction from a peer was pooled. */
  def taken(held: BlobHolding): Unit =
    taken(if held.fullForm.isDefined then Holding.Full else Holding.Sampled).increment()

  /** A blob transaction held in part was made whole with what peers sent. */
  def completed(): Unit = completedTxs.increment()

  /** The pool had a peer disconnected over blob data. `client` is the peer's own text. */
  def peerDropped(over: Over, client: String): Unit = dropped((over, clientLabel(client))).increment()

  def snapshot: Snapshot =
    Snapshot(
      transactions = txs.transform((_, n) => n.get),
      bytes = bytes.transform((_, n) => n.get),
      evicted = evictedTxs.sum(),
      evictedBytes = evictedBytes.sum(),
      received = received.transform((_, n) => n.sum()),
      taken = taken.transform((_, n) => n.sum()),
      completed = completedTxs.sum(),
      dropped = dropped.collect { case (key, n) if n.sum() > 0 => key -> n.sum() }
    )

  /** Exports what is counted here through `metrics`, all of it from the start, at zero. */
  def register(metrics: Metrics): Unit =
    def gauge(name: String, held: Held, value: AtomicLong, description: String): Unit =
      val _ = Gauge
        .builder(s"${metrics.metricsPrefix}.$name", value, (n: AtomicLong) => n.get.toDouble)
        .description(description)
        .tag("held", held.label)
        .strongReference(true)
        .register(metrics.registry)
    def counter(name: String, value: LongAdder, description: String, tags: String*): Unit =
      val _ = FunctionCounter
        .builder(s"${metrics.metricsPrefix}.$name", value, (n: LongAdder) => n.sum().toDouble)
        .description(description)
        .tags(tags*)
        .register(metrics.registry)

    txs.foreach((held, n) => gauge("blobpool.transactions", held, n, "Blob transactions held"))
    bytes.foreach((held, n) => gauge("blobpool.bytes", held, n, "Bytes the blob transactions held count"))
    counter("blobpool.evicted", evictedTxs, "Blob transactions pushed out to make room")
    counter("blobpool.evicted.bytes", evictedBytes, "Bytes of the blob transactions pushed out to make room")
    received.foreach((form, n) =>
      counter("blobpool.received.bytes", n, "Bytes of blob data peers sent, of use or not", "form", form.label)
    )
    taken.foreach((holding, n) =>
      counter("blobpool.taken", n, "Blob transactions from peers pooled", "holding", holding.label)
    )
    counter("blobpool.completed", completedTxs, "Blob transactions held in part made whole with what peers sent")
    dropped.foreach { case ((over, client), n) =>
      counter("blobpool.peers.dropped", n, "Peers disconnected over blob data", "over", over.label, "client", client)
    }

object BlobMetrics:

  /** Where blobs are held: for pooled transactions, or for those included in a block that is not final. */
  enum Held(val label: String):
    case Pooled extends Held("pooled")
    case Included extends Held("included")

  /** What a peer sent: a transaction with its blobs, one without them (eth/72), cells for a transaction to be held
    * whole, or cells for one to be held in part.
    */
  enum Form(val label: String):
    case Whole extends Form("whole")
    case Body extends Form("body")
    case Cells extends Form("cells")
    case Sample extends Form("sample")

  enum Holding(val label: String):
    case Full extends Holding("full")
    case Sampled extends Holding("sampled")

  /** What a peer was disconnected over. */
  enum Over(val label: String):
    case Cells extends Over("cells")
    case Sidecar extends Over("sidecar")

  private val Ethrex = "ethrex"
  private val OtherClient = "other"

  /** The labels a client is counted under: a fixed set, since a client's name is the peer's own text. */
  val Clients: Seq[String] =
    import NodeClientType.*
    Seq(CoreGeth, Geth, Besu, Nethermind, Erigon, Reth, Fukuii).map(_.name) ++ Seq(Ethrex, OtherClient)

  def clientLabel(client: String): String = NodeClientType.recognize(client) match
    case NodeClientType.Other(raw) => if raw.toLowerCase.startsWith(Ethrex) then Ethrex else OtherClient
    case known                     => known.name

  /** A client's own text as it may be logged: printable ASCII, and not too much of it. */
  def printable(client: String): String =
    client.iterator.filter(c => c >= ' ' && c <= '~').take(MaxClientChars).mkString

  private val MaxClientChars = 80

  final case class Snapshot(
      transactions: Map[Held, Long],
      bytes: Map[Held, Long],
      evicted: Long,
      evictedBytes: Long,
      received: Map[Form, Long],
      taken: Map[Holding, Long],
      completed: Long,
      dropped: Map[(Over, String), Long]
  )

  /** The node's own pool's. Last: it is made from what is above. */
  val Node: BlobMetrics = new BlobMetrics
