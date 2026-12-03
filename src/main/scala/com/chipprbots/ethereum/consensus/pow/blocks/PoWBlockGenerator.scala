package com.chipprbots.ethereum.consensus.pow.blocks

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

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
import com.chipprbots.ethereum.utils.BlockchainConfig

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
    with TimestampedBlockGenerator:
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
    * is, and not for the last `block-cache-size` blocks only (B-637).
    */
  def getPrepared(powHeaderHash: ByteString): Option[PendingBlock] =
    MiningMetrics.MinedBlockEvaluationTimer.record { () =>
      works.get.find(_.sealHash == powHeaderHash).map(_.block)
    }

  /** Keeps a block just prepared: in the generator's cache of the last `block-cache-size` blocks, with no state but
    * weakly the last one's ([[BlockGeneratorSkeleton.remember]], B-661); and the block alone, for as long as the work
    * on it can be taken, as work (see [[getPrepared]]).
    */
  protected def keep(prepared: PendingBlockAndState): Unit =
    remember(prepared)
    val header = prepared.pendingBlock.block.header
    val work = Work(PoWBlockGeneratorImpl.sealHash(header), header.number.value, prepared.pendingBlock)
    works.updateAndGet((kept: List[Work]) =>
      PoWBlockGeneratorImpl.pruned(
        work :: kept.filterNot(_.sealHash == work.sealHash),
        work.number,
        miningConfig.staleThreshold
      )
    )
    ()

  /** The ommers of `offered` a block on `parentHash` carries: each one in turn, kept where the ommers check import
    * makes passes with it and the ones kept before it, and left out where it fails (B-500). One invalid ommer cost the
    * block every other one before, a set with one already included two slots. core-geth's worker commits the uncles one
    * by one in the same way (`commitUncle`, miner/worker.go): one it refuses is skipped, and the next is tried.
    *
    * That is this node's own choice and no rule of the chain: where it does not hold the ancestors the ommers are
    * checked against (B-283), it takes none.
    */
  protected def validOmmers(parentHash: ByteString, blockNumber: BigInt, offered: Ommers)(implicit
      blockchainConfig: BlockchainConfig
  ): Ommers =
    try
      offered.foldLeft(emptyX) { (kept, ommer) =>
        val withIt = kept :+ ommer
        validators.ommersValidator.validate(parentHash, blockNumber, withIt, blockchainReader) match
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

      val ommers = validOmmers(parentHash.value, blockNumber.value, x)

      val prepared = prepareBlock(
        evmCodeStorage,
        parent,
        transactions,
        beneficiary,
        blockNumber.value,
        blockPreparator,
        ommers,
        initialWorldStateBeforeExecution,
        Some(PoWBlockGeneratorImpl.workTimestamp(clockSecond, timestamp, pHeader))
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
  final private[blocks] case class Work(sealHash: ByteString, number: BigInt, block: PendingBlock)

  /** The most blocks kept as work, whatever their numbers: a bound on memory and no part of the stale window. The works
    * of a window are one for each head and one more for each build for new transactions, at most one a second, so at 13
    * s a block and 7 blocks about a hundred and twenty; the bound is four times that.
    */
  final val MaxWorks: Int = 512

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

  /** `works` with the ones that have gone stale taken out: core-geth's remote sealer deletes a work once `number +
    * staleThreshold <= currentBlock.number`, where the current block is the latest work made. The latest work's own
    * number stays whatever the threshold is.
    */
  private[blocks] def pruned(works: List[Work], currentNumber: BigInt, staleThreshold: Int): List[Work] =
    works.filter(w => w.number >= currentNumber || w.number + staleThreshold > currentNumber).take(MaxWorks)
