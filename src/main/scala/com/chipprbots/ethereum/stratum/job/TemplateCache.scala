package com.chipprbots.ethereum.stratum.job

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.util.Timeout

import cats.effect.IO
import cats.syntax.parallel.*

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.FiniteDuration

import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGeneratorImpl
import com.chipprbots.ethereum.consensus.pow.miners.SettledHeadBuild
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.jsonrpc.SyncingProbe
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Logger

/** What every template of one round on a head is built from: the pool's transactions and the ommers pool's ommers, read
  * once for the round so that every coinbase's template of it carries the same ones.
  */
final case class RoundInputs(transactions: Seq[SignedTransaction], ommers: Seq[BlockHeader])

/** A template built, and how long the build itself took (not the wait for a build thread). */
final case class BuiltTemplate(template: PendingBlock, buildNanos: Long)

/** Where the JobManager's templates come from (spec 031 R-01, R-03). The one production source is
  * [[GeneratorTemplateSource]]; a test gives its own.
  */
trait TemplateSource:

  /** What a round on `head` is built from, or why nothing is built: the node is syncing (B-649). */
  def inputs(head: Block): IO[Either[String, RoundInputs]]

  /** The template on `head` that pays `coinbase`, timestamped `at` (raised past the parent's, B-671), or why none was
    * built: the head moved off `head` first, or was moving for every try.
    */
  def build(head: Block, inputs: RoundInputs, coinbase: Address, at: Timestamp): IO[Either[String, BuiltTemplate]]

  /** The clock's second, by the generator's own clock: the timestamp of the templates on a head that has just come. */
  def clockSecond: Long

/** The node's templates (spec 031 R-01, R-03, proposer–import parity): each one is built by
  * [[PoWBlockGeneratorImpl.generateBlockAt]] on the head read settled ([[SettledHeadBuild]]), the call `eth_getWork`'s
  * pending block is built by (`PoWPendingSource.generate`), so a block sealed from it is the block import computes.
  *
  * `generator` is the JobManager's own instance ([[TemplateSource.siblingGenerator]]), not the node's: the node's keeps
  * each block it builds as work `eth_submitWork` takes and as the pending block, and the stratum templates must not
  * reach either (forge, S2 impact analysis).
  *
  * The builds run on `buildContext`, a fixed pool of a few threads, never the compute pool that import shares (B-660):
  * that pool is the bound on how many build at once.
  *
  * @param syncing
  *   the JobManager's own probe of the sync status: the node's keeps its answer for a second, and a read here would
  *   change what `eth_getWork` is answered within it
  */
final class GeneratorTemplateSource(
    blockchainReader: BlockchainReader,
    generator: PoWBlockGeneratorImpl,
    syncing: SyncingProbe,
    pendingTransactionsManager: ActorRef[PendingTransactionsManager.Command],
    getTransactionFromPoolTimeout: FiniteDuration,
    ommersPool: ActorRef[OmmersPool.Command],
    ommerPoolQueryTimeout: FiniteDuration,
    scheduler: Scheduler,
    buildContext: ExecutionContext,
    blockchainConfig: BlockchainConfig,
    nanoTime: () => Long = () => System.nanoTime()
) extends TemplateSource
    with Logger:

  private val settledHead =
    new SettledHeadBuild(blockchainReader, GeneratorTemplateSource.SettleWaitMillis, SettledHeadBuild.Builds)

  def clockSecond: Long = generator.blockTimestampProvider.getEpochSecond

  def inputs(head: Block): IO[Either[String, RoundInputs]] =
    syncing.isSyncing.flatMap {
      case true => IO.pure(Left(GeneratorTemplateSource.Syncing))
      case false =>
        (ommers(head.hash), transactions).parTupled.map { case (os, txs) => Right(RoundInputs(txs, os)) }
    }

  def build(head: Block, inputs: RoundInputs, coinbase: Address, at: Timestamp): IO[Either[String, BuiltTemplate]] =
    settledHead { parent =>
      if parent.hash != head.hash then
        IO.pure(
          Left(s"the head moved from block ${head.number} to block ${parent.number} (${parent.hash.toHexString})")
        )
      else
        IO {
          val start = nanoTime()
          val made = generator
            .generateBlockAt(parent, inputs.transactions, coinbase, inputs.ommers, None, at)(using blockchainConfig)
          Right(BuiltTemplate(made.pendingBlock, nanoTime() - start))
        }.evalOn(buildContext)
    }.map {
      case Left(why)               => Left(why)
      case Right((_, Left(why)))   => Left(why)
      case Right((_, Right(made))) => Right(made)
    }

  private def transactions: IO[Seq[SignedTransaction]] =
    IO.fromFuture(
      IO(
        pendingTransactionsManager.ask[PendingTransactionsManager.PendingTransactionsResponse](
          PendingTransactionsManager.GetPendingTransactionsReq(_)
        )(using Timeout(getTransactionFromPoolTimeout), scheduler)
      )
    ).map(_.pendingTransactions.map(_.stx.tx))
      .handleError { fault =>
        log.warn("Stratum template: the pool's transactions could not be read, building with none: {}", fault.toString)
        Nil
      }

  private def ommers(parent: BlockHash): IO[Seq[BlockHeader]] =
    IO.fromFuture(
      IO(
        ommersPool.ask[OmmersPool.Ommers](OmmersPool.GetOmmers(parent.value, _))(using
          Timeout(ommerPoolQueryTimeout),
          scheduler
        )
      )
    ).map(_.headers)
      .handleError { fault =>
        log.warn("Stratum template: the ommers could not be read, building with none: {}", fault.toString)
        Nil
      }

object GeneratorTemplateSource:

  /** How long a build waits for a move of the head to end, as the pending block's does (`PoWPendingSource`). */
  val SettleWaitMillis: Long = 1000L

  /** Why no template is built: the node is syncing (B-649). */
  val Syncing: String = "the node is syncing"

object TemplateSource:

  /** The JobManager's own generator: a new [[PoWBlockGeneratorImpl]] with the node generator's inputs (its EVM code
    * storage, validators, reader, mining config, block preparator, difficulty calculator and clock), so it builds the
    * same block by the same code, and keeps what it builds in caches of its own. Only the plain proof-of-work generator
    * has one: the restricted generator signs its blocks and would lose its key here, and a mock is no generator.
    */
  def siblingGenerator(nodeGenerator: PoWBlockGenerator): Either[String, PoWBlockGeneratorImpl] =
    nodeGenerator match
      case generator: PoWBlockGeneratorImpl if generator.getClass == classOf[PoWBlockGeneratorImpl] =>
        Right(generator.withBlockTimestampProvider(generator.blockTimestampProvider))
      case other =>
        Left(s"stratum templates need the proof-of-work block generator, and this node has ${other.getClass.getName}")

/** The templates of the current head, by coinbase (spec 031 R-03): built lazily, the first request for a coinbase
  * builds it and later ones share it, and at most `maxCoinbases` distinct solo coinbases are served on one head. The
  * pool coinbase is not counted. A new head forgets them all.
  *
  * Owned by the JobManager and touched on its thread only.
  */
final class TemplateCache(val maxCoinbases: Int):
  import TemplateCache.*
  require(maxCoinbases >= 0, "a cap of no fewer than 0 coinbases")

  private var headHash: Option[BlockHash] = None
  private val entries = mutable.LinkedHashMap.empty[Address, Entry]

  /** The head the templates are for, if any. */
  def head: Option[BlockHash] = headHash

  /** A new head: every template of the last one is forgotten, and the cap counts afresh. */
  def reset(head: BlockHash): Unit =
    headHash = Some(head)
    entries.clear()

  /** How many distinct solo coinbases this head has served or is building for. */
  def soloCoinbases: Int = entries.count { case (_, entry) => !entry.pool }

  /** What a request for `coinbase`'s template on this head comes to. A coinbase new to the head is let in (and to be
    * built) while the cap allows it; `pool` marks the pool coinbase, which the cap does not count.
    */
  def request(coinbase: Address, pool: Boolean): Request =
    entries.get(coinbase) match
      case Some(Entry(_, Some(job), _)) => Request.Ready(job)
      case Some(Entry(_, None, true))   => Request.Building
      case Some(entry @ Entry(_, None, _)) =>
        entries.update(coinbase, entry.copy(building = true))
        Request.Build
      case None if pool || soloCoinbases < maxCoinbases =>
        entries.update(coinbase, Entry(pool, None, building = true))
        Request.Build
      case None => Request.Refused(capReached(maxCoinbases))

  /** Whether a build for `coinbase` may begin again (a recommit): it has a template and no build under way. */
  def rebuild(coinbase: Address): Boolean =
    entries.get(coinbase) match
      case Some(entry @ Entry(_, Some(_), false)) =>
        entries.update(coinbase, entry.copy(building = true))
        true
      case _ => false

  /** Whether `coinbase` has had no job yet on this head: its next job is the clean one. */
  def firstFor(coinbase: Address): Boolean = entries.get(coinbase).forall(_.latest.isEmpty)

  /** The build for `coinbase` made `job`. */
  def built(coinbase: Address, job: Job): Unit =
    entries.get(coinbase).foreach(entry => entries.update(coinbase, entry.copy(latest = Some(job), building = false)))

  /** The build for `coinbase` made nothing: a later request builds again. */
  def failed(coinbase: Address): Unit =
    entries.get(coinbase).foreach(entry => entries.update(coinbase, entry.copy(building = false)))

  /** The coinbases of this head, in the order they came. */
  def coinbases: Seq[Address] = entries.keys.toSeq

  /** The latest job of `coinbase` on this head. */
  def latest(coinbase: Address): Option[Job] = entries.get(coinbase).flatMap(_.latest)

object TemplateCache:

  final private case class Entry(pool: Boolean, latest: Option[Job], building: Boolean)

  /** The reason a coinbase is refused at the cap. */
  def capReached(max: Int): String =
    s"this node serves at most $max solo coinbases per block; try again on the next block or another node"

  enum Request:
    /** The coinbase has a template on this head: share it. */
    case Ready(job: Job)

    /** Its build is under way: its job comes when the build ends. */
    case Building

    /** It is to be built now. */
    case Build

    /** The cap is reached: refused. */
    case Refused(reason: String)
