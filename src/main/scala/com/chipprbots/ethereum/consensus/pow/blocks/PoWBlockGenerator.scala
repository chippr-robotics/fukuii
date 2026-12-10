package com.chipprbots.ethereum.consensus.pow.blocks

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import com.chipprbots.ethereum.consensus.blocks.*
import com.chipprbots.ethereum.consensus.difficulty.DifficultyCalculator
import com.chipprbots.ethereum.consensus.mining.MiningConfig
import com.chipprbots.ethereum.consensus.mining.MiningMetrics
import com.chipprbots.ethereum.consensus.pow.validators.ValidatorsExecutor
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.BlockPreparator
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.transactions.ForkPoint
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Logger

/** Internal API, used for testing (especially mocks) */
trait PoWBlockGenerator extends TestBlockGenerator:
  type X = Ommers

  /** An empty `X` */
  def emptyX: Ommers

  def getPrepared(powHeaderHash: ByteString): Option[PendingBlock]

/** A generator that can build a block with the timestamp it is given, not the clock's (B-627): core-geth's
  * `newWorkLoop` reads the clock when the head moves and hands that `timestamp` to every recommit on the head, so the
  * block built again for new transactions has the same timestamp, and the same difficulty, as the first.
  *
  * Apart from `PoWBlockGenerator` so that the mocks of that trait, which the specs of the services are written over,
  * stay as they are; a source that finds a generator without it builds with the clock.
  */
trait TimestampedBlockGenerator:

  /** As `generateBlock` of the generator, with the header's timestamp `timestamp`. */
  def generateBlockAt(
      parent: Block,
      transactions: Seq[SignedTransaction],
      beneficiary: Address,
      x: Ommers,
      initialWorldStateBeforeExecution: Option[InMemoryWorldStateProxy],
      timestamp: Timestamp
  )(implicit blockchainConfig: BlockchainConfig): PendingBlockAndState

class PoWBlockGeneratorImpl(
    evmCodeStorage: EvmCodeStorage,
    validators: ValidatorsExecutor,
    blockchainReader: BlockchainReader,
    miningConfig: MiningConfig,
    val blockPreparator: BlockPreparator,
    difficultyCalc: DifficultyCalculator,
    blockTimestampProvider: BlockTimestampProvider = DefaultBlockTimestampProvider
) extends BlockGeneratorSkeleton(
      miningConfig,
      difficultyCalc,
      blockTimestampProvider
    )
    with PoWBlockGenerator
    with TimestampedBlockGenerator
    with Logger:
  import PoWBlockGeneratorImpl.Work

  // The blocks prepared for work, newest first, each with the hash `eth_submitWork` names it by: core-geth's `works`
  // map of the remote sealer, which holds blocks only (no state) and is cut by block number, not by count (B-637).
  private val works: AtomicReference[List[Work]] = new AtomicReference(Nil)

  protected def newBlockBody(transactions: Seq[SignedTransaction], x: Ommers): BlockBody =
    BlockBody(transactions, x)

  protected def prepareHeader(
      blockNumber: BigInt,
      parent: Block,
      beneficiary: Address,
      blockTimestamp: Timestamp,
      x: Ommers
  )(implicit blockchainConfig: BlockchainConfig): BlockHeader =
    defaultPrepareHeader(blockNumber, parent, beneficiary, blockTimestamp, x)

  /** An empty `X` */
  def emptyX: Ommers = Nil

  /** The block prepared for `powHeaderHash`, left where it is. core-geth's `remoteSealer.submitWork` reads
    * `works[sealhash]` without deleting it, and prunes the works only when they go stale; a submit whose seal fails no
    * longer takes the work from the miner still solving it (B-625). A block is kept for as long as work on it can still
    * be taken: until the work being made is `stale-threshold` blocks above it, however many recommits and rebuilds that
    * is, and not for the last `block-cache-size` blocks only (B-637). The bounds on how many are kept are
    * [[PoWBlockGeneratorImpl.MaxWorksPerNumber]] for each block number, which only a head that has stood for ten
    * minutes reaches, and [[PoWBlockGeneratorImpl.maxWorks]] in all, which only a chain whose blocks have been slower
    * than a minute for the whole window reaches, and then a WARN says so (B-679). None is kept for a block that pays
    * the zero address (B-678).
    */
  def getPrepared(powHeaderHash: ByteString): Option[PendingBlock] =
    MiningMetrics.MinedBlockEvaluationTimer.record { () =>
      works.get.find(_.sealHash == powHeaderHash).map(_.block)
    }

  /** Keeps a block just prepared: in the generator's cache of the last `block-cache-size` blocks, with no state but
    * weakly the last one's ([[BlockGeneratorSkeleton.remember]], B-661); and the block alone, for as long as the work
    * on it can be taken, as work (see [[getPrepared]]).
    *
    * A block that pays the zero address is kept in neither (B-678): it is the pending block of a node with no
    * etherbase, built for the readers of `pending`, and its work is never given out nor taken (`eth_getWork` refuses to
    * give work with no etherbase, and `eth_submitWork` refuses a solution for such a block). Kept, each refresh of it
    * would be a work that cannot be submitted and a block in the cache that no one mines, and would push out the blocks
    * that are.
    */
  protected def keep(prepared: PendingBlockAndState): Unit =
    val header = prepared.pendingBlock.block.header
    if header.beneficiary != PoWBlockGeneratorImpl.ZeroCoinbase then
      remember(prepared)
      val work = Work(PoWBlockGeneratorImpl.sealHash(header), header.number.value, prepared.pendingBlock)
      // whether the total bound was applied by the prune that was kept: `updateAndGet` runs the function again if
      // another thread's update came between, and the last run is the one whose result is kept
      var backstopped = false
      works.updateAndGet { (kept: List[Work]) =>
        val pruning = PoWBlockGeneratorImpl.prune(
          work :: kept.filterNot(_.sealHash == work.sealHash),
          work.number,
          miningConfig.staleThreshold
        )
        backstopped = pruning.backstopped
        pruning.works
      }
      noteBackstop(backstopped, work.number)

  // said when the total bound of the works begins to bite, and not at each build while it does (a build every 500 ms)
  private val backstopWarned = new AtomicBoolean(false)

  private def noteBackstop(backstopped: Boolean, number: BigInt): Unit =
    if !backstopped then backstopWarned.set(false)
    else if backstopWarned.compareAndSet(false, true) then
      log.warn(
        "The works kept for eth_submitWork passed {} (block {}, stale-threshold {}): blocks are coming far more " +
          "slowly than every {}, and the oldest works of the blocks below are let go, down to {} each",
        PoWBlockGeneratorImpl.maxWorks(miningConfig.staleThreshold),
        number,
        miningConfig.staleThreshold,
        PoWBlockGeneratorImpl.RealisticBlockInterval,
        PoWBlockGeneratorImpl.WorksPerOlderNumber
      )

  /** The ommers of `offered` a block on `parentHash` carries: each one in turn, kept where the ommers check import
    * makes passes with it and the ones kept before it, and left out where it fails (B-500). One invalid ommer cost the
    * block every other one before, a set with one already included two slots. core-geth's worker commits the uncles one
    * by one in the same way (`commitUncle`, miner/worker.go): one it refuses is skipped, and the next is tried.
    *
    * That is this node's own choice and no rule of the chain: where it does not hold the ancestors the ommers are
    * checked against (B-283), it takes none.
    *
    * `at` is the template's own (number, timestamp), chosen before this runs (spec 032 FR-005, B-706). The check is
    * import's, with import's inputs: the including block's parent hash and number (`ValidatorsExecutor`). Each ommer is
    * judged under its own (number, timestamp) against its own parent (spec Q6, zero-base-fee ECIP rule 9), so a
    * timestamp activation moves which offered ommers are kept by their own timestamps, never the template's; import's
    * ommers rule reads no timestamp of the including block. A rule that comes to read one goes into `OmmersValidator`,
    * which this calls.
    */
  protected def validOmmers(parentHash: ByteString, at: ForkPoint, offered: Ommers)(implicit
      blockchainConfig: BlockchainConfig
  ): Ommers =
    try
      offered.foldLeft(emptyX) { (kept, ommer) =>
        val withIt = kept :+ ommer
        validators.ommersValidator.validate(parentHash, at.number, withIt, blockchainReader) match
          case Left(_)  => kept
          case Right(_) => withIt
      }
    catch case _: com.chipprbots.ethereum.db.storage.pathstate.AncestorNotStored => emptyX

  def generateBlock(
      parent: Block,
      transactions: Seq[SignedTransaction],
      beneficiary: Address,
      x: Ommers,
      initialWorldStateBeforeExecution: Option[InMemoryWorldStateProxy]
  )(implicit blockchainConfig: BlockchainConfig): PendingBlockAndState =
    generate(parent, transactions, beneficiary, x, initialWorldStateBeforeExecution, None)

  def generateBlockAt(
      parent: Block,
      transactions: Seq[SignedTransaction],
      beneficiary: Address,
      x: Ommers,
      initialWorldStateBeforeExecution: Option[InMemoryWorldStateProxy],
      timestamp: Timestamp
  )(implicit blockchainConfig: BlockchainConfig): PendingBlockAndState =
    generate(parent, transactions, beneficiary, x, initialWorldStateBeforeExecution, Some(timestamp))

  /** The one way a block is generated: with the clock's timestamp, or the one given, raised to one second past the
    * parent's where it is not past it ([[PoWBlockGeneratorImpl.workTimestamp]], B-671).
    */
  protected def generate(
      parent: Block,
      transactions: Seq[SignedTransaction],
      beneficiary: Address,
      x: Ommers,
      initialWorldStateBeforeExecution: Option[InMemoryWorldStateProxy],
      timestamp: Option[Timestamp]
  )(implicit blockchainConfig: BlockchainConfig): PendingBlockAndState = MiningMetrics.PoWBlockGeneratorTiming.record {
    () =>
      val pHeader = parent.header
      val blockNumber = pHeader.number + 1
      val parentHash = pHeader.hash
      // The timestamp before any gate (spec 032 FR-005): a fork may activate by timestamp, and the header, the
      // transactions and the execution are all judged at this block's (number, timestamp).
      val blockTimestamp = PoWBlockGeneratorImpl.workTimestamp(clockSecond, timestamp, pHeader)

      val ommers = validOmmers(parentHash.value, ForkPoint(blockNumber.value, blockTimestamp), x)

      val prepared = prepareBlock(
        evmCodeStorage,
        parent,
        transactions,
        beneficiary,
        blockNumber.value,
        blockPreparator,
        ommers,
        initialWorldStateBeforeExecution,
        Some(blockTimestamp)
      )

      keep(prepared)

      prepared
  }

  def withBlockTimestampProvider(blockTimestampProvider: BlockTimestampProvider): PoWBlockGeneratorImpl =
    new PoWBlockGeneratorImpl(
      evmCodeStorage,
      validators,
      blockchainReader,
      miningConfig,
      blockPreparator,
      difficultyCalc,
      blockTimestampProvider
    )

object PoWBlockGeneratorImpl:

  /** A block prepared for work, with the hash of its header without the seal and its number. */
  final private[consensus] case class Work(sealHash: ByteString, number: BigInt, block: PendingBlock)

  /** The coinbase of a block built while the node has no etherbase: the zero address. Work for such a block is never
    * given out nor taken (B-678), and the generator keeps none ([[PoWBlockGeneratorImpl.keep]]).
    */
  val ZeroCoinbase: ByteString = ByteString(new Array[Byte](Address.Length))

  /** The shortest time between two builds of the work for one head that a node makes: the pending block's refresh for
    * the readers of `pending` while no miner works on it, 500 ms (`PoWPendingSource.PendingRefreshGap`); a recommit
    * while work is served is not under 1 s (`PoWPendingSource.MinRecommitInterval`).
    */
  val ShortestBuildGap: FiniteDuration = 500.millis

  /** The longest the interval between two blocks of a chain is taken to be, for sizing [[MaxWorksPerNumber]]: ten
    * minutes, many times the 13 s of ETC and Mordor, and a chain slower than that has all but lost its miners.
    */
  val SlowestBlockInterval: FiniteDuration = 10.minutes

  /** The most works kept for one block number: a safety bound on memory that cannot bite within the stale window of a
    * chain whose blocks come at least every [[SlowestBlockInterval]] (B-679).
    *
    * core-geth's remote sealer prunes its works by block number alone, with no count bound, and it makes one work for
    * each task it seals: at most one a recommit interval, which is not under 1 s, and none while no miner is served.
    * This node makes work for a head more often than that: a refresh of the pending block every 500 ms while no miner
    * works on it (a block the generator cannot tell from work), and a recommit every second or two while one does, each
    * for a new batch of transactions. So a head that no one solves would grow its works with every second it stands,
    * and a bound is wanted. A bound on the count of all the works, which this was (512), is reached inside the window
    * of a slow chain: seven blocks of 74 recommits make it, and the oldest numbers, still inside the window, lost their
    * works. This bound is on the works of one number, so it takes the work of no other number: that many builds at the
    * [[ShortestBuildGap]] in a [[SlowestBlockInterval]], and the one for the head. A number built more often has stood
    * for longer than that, and its newest works are kept.
    */
  val MaxWorksPerNumber: Int = (SlowestBlockInterval / ShortestBuildGap).toInt + 1

  /** The block interval a chain with miners keeps, for sizing what an older number holds ([[WorksPerOlderNumber]]): a
    * minute, four times the 13 s of ETC and Mordor.
    */
  val RealisticBlockInterval: FiniteDuration = 1.minute

  /** What a number below the head is held to when the works are over [[maxWorks]] (B-679): the builds of a
    * [[RealisticBlockInterval]] at the [[ShortestBuildGap]], and the one for the head, of its newest. A miner has left
    * the work of a number once the head is above it, and a late solution is for one of the last templates it held.
    */
  val WorksPerOlderNumber: Int = (RealisticBlockInterval / ShortestBuildGap).toInt + 1

  /** The most works kept in all, whatever the numbers, for a stale window of `staleThreshold` blocks: the head's own
    * number, as far as [[MaxWorksPerNumber]] allows it, and each other number of the window at what a chain that keeps
    * its [[RealisticBlockInterval]] makes of it. That is 2048 at the default threshold of 7, where core-geth's `works`
    * map, bounded only by number, holds one work for each recommit of each number, 8 or 14 for each at ETC's 13 s.
    *
    * It is a backstop, and bites only on a chain whose blocks have come far more slowly than that for the whole window,
    * and then it takes the oldest numbers' excess first, to [[WorksPerOlderNumber]] works for each, and never any of
    * the head's number beyond [[MaxWorksPerNumber]] (see [[prune]]). The window is the operator's
    * (`mining.stale-threshold`) and so is what the works come to for a larger one.
    */
  def maxWorks(staleThreshold: Int): Int = MaxWorksPerNumber + staleThreshold.max(0) * WorksPerOlderNumber

  /** The timestamp of a block built on `parent` (B-671): the one given (a recommit keeps the first build's on its head,
    * B-627), else the clock's second, and in either case at least one second past the parent's. core-geth's
    * `prepareWork` (miner/worker.go): `if parent.Time() >= timestamp { timestamp = parent.Time() + 1 }`. Block import
    * refuses a header whose timestamp is not above its parent's (`BlockHeaderValidatorSkeleton.validateTimestamp`,
    * `HeaderTimestampError`), so a block built with the clock's second on a parent of the same second (a block mined in
    * the second this node imported it, or a clock behind the network's) could never be imported, here or by any peer:
    * the work on it was lost. The difficulty is computed from this timestamp, so it is the one the block is judged by.
    */
  def workTimestamp(clockSecond: Long, kept: Option[Timestamp], parent: BlockHeader): Timestamp =
    kept.getOrElse(Timestamp(clockSecond)).max(parent.unixTimestamp + 1L)

  /** The hash `eth_getWork` names a block's work by, and `eth_submitWork` finds it by (core-geth's `SealHash`). */
  def sealHash(header: BlockHeader): ByteString = ByteString(kec256(BlockHeader.getEncodedWithoutNonce(header)))

  /** The works kept, and whether [[maxWorks]] had to be applied to keep them (B-679). */
  final private[consensus] case class Pruned(works: List[Work], backstopped: Boolean)

  /** [[prune]], the works only. */
  private[consensus] def pruned(works: List[Work], currentNumber: BigInt, staleThreshold: Int): List[Work] =
    prune(works, currentNumber, staleThreshold).works

  /** `works` (newest first) with the ones that have gone stale taken out: core-geth's remote sealer deletes a work once
    * `number + staleThreshold <= currentBlock.number`, where the current block is the latest work made. The latest
    * work's own number stays whatever the threshold is. Beyond that (B-679):
    *   - the works of a number beyond [[MaxWorksPerNumber]] are taken out, the oldest of them;
    *   - and if the works are still more than [[maxWorks]], which only a chain stalled for the whole window comes to,
    *     the excess is taken out of the numbers other than `currentNumber`, the oldest number first, from its oldest
    *     works, down to [[WorksPerOlderNumber]] each; and if that is not enough (numbers above the head, left by a
    *     reorg), down to none. The works of `currentNumber` are not touched by it, and they are never more than
    *     [[MaxWorksPerNumber]], which is not above [[maxWorks]].
    */
  private[consensus] def prune(works: List[Work], currentNumber: BigInt, staleThreshold: Int): Pruned =
    val perNumber = scala.collection.mutable.HashMap.empty[BigInt, Int]
    val bounded = works
      .filter(w => w.number >= currentNumber || w.number + staleThreshold > currentNumber)
      .filter { w =>
        val seen = perNumber.getOrElse(w.number, 0) + 1
        perNumber.update(w.number, seen)
        seen <= MaxWorksPerNumber
      }
    val excess = bounded.size - maxWorks(staleThreshold)
    if excess <= 0 then Pruned(bounded, backstopped = false)
    else Pruned(withoutExcess(bounded, currentNumber, excess), backstopped = true)

  // takes `excess` works out of `works` (newest first), as `prune` says: the oldest number's first, its oldest first
  private def withoutExcess(works: List[Work], currentNumber: BigInt, excess: Int): List[Work] =
    val held: Map[BigInt, Int] = works.groupMapReduce(_.number)(_ => 1)(_ + _)
    val older: List[BigInt] = held.keys.filter(_ != currentNumber).toList.sorted
    // each number of the oldest first down to the floor of an older number, then down to none
    val steps: List[(BigInt, Int)] = List(WorksPerOlderNumber, 0).flatMap(floor => older.map(number => (number, floor)))
    val (_, dropped) = steps.foldLeft((excess, Map.empty[BigInt, Int])) { case ((left, drops), (number, floor)) =>
      if left <= 0 then (left, drops)
      else
        val took = (held(number) - drops.getOrElse(number, 0) - floor).max(0).min(left)
        (left - took, drops.updated(number, drops.getOrElse(number, 0) + took))
    }
    val seen = scala.collection.mutable.HashMap.empty[BigInt, Int]
    works.filter { w =>
      val index = seen.getOrElse(w.number, 0) + 1
      seen.update(w.number, index)
      index <= held(w.number) - dropped.getOrElse(w.number, 0)
    }
