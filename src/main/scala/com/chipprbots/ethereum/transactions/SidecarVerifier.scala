package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.util.control.NonFatal

import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.network.PeerId

/** Verifies the KZG proofs of the blob transactions peers deliver, beside the transaction pool: the pool checks what is
  * cheap on its own thread, hands the sidecar over as a [[SidecarVerifier.Job]], and gets the verdict back as a
  * message.
  */
trait SidecarVerifier:
  /** Whether the proofs of `job`'s sidecar hold. The future fails if the verifier itself could not run the check, which
    * is no fault of the peer's. It always completes.
    */
  def verify(job: SidecarVerifier.Job): Future[SidecarVerifier.Verdict]

object SidecarVerifier:

  /** The most blobs held for verification, waiting or under way, across all peers: about six full blocks' worth, or 16
    * MiB.
    */
  val MaxBlobs: Int = 128

  /** The most of [[MaxBlobs]] one peer may take. */
  val MaxBlobsPerPeer: Int = 64

  /** The most of [[MaxBlobs]] that blobs asked for and not here yet may hold back from the other peers. */
  val MaxBlobsReserved: Int = 64

  /** The most blobs whose cells may be on the way from all peers together: twice what the queue holds. */
  val MaxCellBlobsOnTheWay: Int = 2 * MaxBlobs

  /** The other announcers remembered for a transaction held here, to be asked for it if this copy is no good. */
  val MaxAlternates: Int = 4

  /** One blob transaction to check.
    *
    * @param form
    *   its network form, sidecar and all
    * @param owner
    *   whose share of the queue it takes: the delivering peer's node, not its connection
    * @param head
    *   the timestamp of the head whose fork rules the check applies
    * @param fromCells
    *   its blobs came as cells (EIP-8070)
    * @param alternates
    *   other peers that announced it
    * @param cells
    *   where they came from several peers, by index: `form` is then without its blobs, which are joined or recovered
    *   here
    * @param evidence
    *   the cells peers gave of it that did not fit another's proofs, to be told from its blobs
    * @param sample
    *   the cells to keep of `cells`, where it is to be held in part: only the proofs of `cells` are then checked
    */
  final case class Job(
      stx: SignedTransactionWithSender,
      form: ByteString,
      blobs: Int,
      peer: PeerId,
      owner: String,
      head: Timestamp,
      fromCells: Boolean,
      alternates: Vector[PendingAnnouncements.Announcement],
      cells: Map[Int, BlobFetchPlanner.Given] = Map.empty,
      evidence: Map[PeerId, Set[CellDisputes.Evidence]] = Map.empty,
      sample: Option[scala.collection.immutable.BitSet] = None,
      ticket: Long = nextTicket()
  ):
    def hash: ByteString = stx.tx.hash.value

    /** Whether its blobs are to be recovered from other cells than the data cells: some twenty times the work of a
      * check.
      */
    def recovers: Boolean = sample.isEmpty && cells.nonEmpty && !BlobFetchPlanner.Data.forall(cells.contains)

  /** Tickets are drawn process-wide, so that a verdict from a pool's previous incarnation matches no job of the next.
    */
  private val ticketSource = new java.util.concurrent.atomic.AtomicLong(0L)
  private def nextTicket(): Long = ticketSource.incrementAndGet()

  enum Verdict:
    /** The proofs hold: `form` is the whole network form, and `liars` gave cells that are not its blobs'. */
    case Good(form: ByteString, liars: Set[PeerId])

    /** The cells to be held in part are right. */
    case InPart(held: BlobHolding.Sampled)

    /** Refused, for a fault of the job's peer where the rejection is one ([[TxAdmission.dropsPeer]]). */
    case Refused(why: TxAdmission.Rejection)

    /** The job's peer sent proofs that fit its own cells but not all the others': of no use, and nobody's proven fault.
      * It may have only a part of the cells itself, and not have been able to check the other proofs.
      *
      * @param wrong
      *   whose cells did not fit; none if they all did, and it is another proof that is bad
      */
    case Disputed(wrong: Map[PeerId, CellDisputes.Evidence])

  /** The verdict on `job`, where `check` is that on a whole sidecar. */
  def judge(job: Job)(check: BlobSidecar => Option[TxAdmission.Rejection]): Verdict =
    import TxAdmission.KzgFailure
    import TxAdmission.Rejection
    def parsed(form: ByteString): Either[String, BlobSidecar] =
      try BlobSidecar.fromNetworkForm(form.toArray)
      catch case NonFatal(e) => Left(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))

    def checked(form: ByteString): Verdict = parsed(form) match
      case Left(error) => Verdict.Refused(Rejection.SidecarFormat(error))
      case Right(sidecar) =>
        check(sidecar) match
          case Some(why) => Verdict.Refused(why)
          // that a peer lied cannot be told if this node cannot compute the cells
          case None => Verdict.Good(form, CellDisputes.liars(job.evidence, sidecar.blobs).getOrElse(Set.empty))

    def unavailable(cause: String): Verdict = Verdict.Refused(Rejection.KzgUnavailable(cause))

    /** Whose cells do not fit the proofs of `sidecar`, some of them being wrong for `cause`. */
    def blamed(sidecar: BlobSidecar, cause: String): Verdict =
      val byPeer = job.cells.groupMap(_._2.peer)((index, cell) => index -> cell.ofBlobs).transform((_, of) => of.toMap)
      val fits = byPeer.transform((_, of) => BlobCells.cellsVerified(of, sidecar.commitments, sidecar.proofs))
      fits.valuesIterator.collectFirst { case Left(KzgFailure.Unavailable(of)) => of } match
        case Some(of) => unavailable(of)
        case None =>
          val wrong = byPeer.filterNot((peer, _) => fits(peer) == Right(true))
          if wrong.contains(job.peer) then Verdict.Refused(Rejection.CellProofVerification(cause))
          else Verdict.Disputed(wrong.transform((_, of) => CellDisputes.Evidence.of(of)))

    /** The cells of several peers: first whether they are the commitments', which 64 of each blob settle for the whole
      * of it, and only then the costly part.
      */
    def joined(sidecar: BlobSidecar): Verdict =
      val cells = job.cells.transform((_, cell) => cell.ofBlobs)
      BlobCells.cellsVerified(cells, sidecar.commitments, sidecar.proofs) match
        case Left(KzgFailure.Unavailable(cause)) => unavailable(cause)
        case Left(KzgFailure.Invalid(cause))     => blamed(sidecar, cause)
        case Right(false)                        => blamed(sidecar, "invalid proof")
        case Right(true) if job.sample.isDefined =>
          Verdict.InPart(BlobHolding.Sampled(job.form, job.blobs, cells, job.sample.get))
        case Right(true) =>
          val whole = BlobCells.sidecarFromAnyCells(cells, job.blobs).map { (blobs, proofs) =>
            // recovery gives every proof: those of the body, for cells its sender may not have had, are not needed
            BlobCells.withBlobs(job.form, blobs, proofs)
          }
          whole match
            case Left(KzgFailure.Unavailable(cause)) => unavailable(cause)
            case Left(KzgFailure.Invalid(cause))     => unavailable(cause) // they are verified: not a peer's fault
            case Right(Left(error))                  => Verdict.Refused(Rejection.SidecarFormat(error))
            case Right(Right(form)) =>
              checked(form) match
                // the cells are right, so it is another of the proofs
                case Verdict.Refused(why) if TxAdmission.dropsPeer(why) => Verdict.Disputed(Map.empty)
                case verdict                                            => verdict

    if job.cells.isEmpty then checked(job.form)
    else
      parsed(job.form) match
        case Left(error)    => Verdict.Refused(Rejection.SidecarFormat(error))
        case Right(sidecar) => joined(sidecar)

  /** `check` on `ec`. */
  def onExecutor(ec: ExecutionContext)(check: Job => Verdict): SidecarVerifier =
    new SidecarVerifier:
      def verify(job: Job): Future[Verdict] =
        // not `Future.apply`, which leaves the future incomplete on a fatal throwable: the job's slot would never free
        val promise = Promise[Verdict]()
        val task: Runnable = () =>
          try promise.success(check(job))
          catch
            case NonFatal(e) => promise.tryFailure(e)
            case t: Throwable =>
              promise.tryFailure(t)
              throw t
        try ec.execute(task)
        catch case NonFatal(e) => promise.tryFailure(e)
        promise.future

  /** The pool's own executor: `threads` daemon threads, `fukuii-blob-verify-N`. */
  def newExecutor(threads: Int): java.util.concurrent.ExecutorService =
    val count = new java.util.concurrent.atomic.AtomicInteger(0)
    java.util.concurrent.Executors.newFixedThreadPool(
      threads,
      (r: Runnable) =>
        val thread = new Thread(r, s"fukuii-blob-verify-${count.incrementAndGet()}")
        thread.setDaemon(true)
        thread
    )

/** The blob transactions waiting for [[SidecarVerifier]] or under way there: at most `parallelism` under way, at most
  * `maxBlobs` blobs held in all and `maxBlobsPerPeer` for one peer, one check per transaction hash, and the peers
  * taking turns. Plain mutable state owned by one actor (the pool).
  */
final class SidecarQueue(
    parallelism: Int,
    maxBlobs: Int = SidecarVerifier.MaxBlobs,
    maxBlobsPerPeer: Int = SidecarVerifier.MaxBlobsPerPeer
):
  import SidecarVerifier.Job
  import SidecarVerifier.MaxAlternates

  require(parallelism > 0, "parallelism must be positive")

  /** By owner, each owner's jobs in arrival order; the first owner's turn is next. */
  private val waiting = mutable.LinkedHashMap.empty[String, Vector[Job]]
  private val running = mutable.HashMap.empty[ByteString, Job]
  private val held = mutable.HashSet.empty[ByteString]
  private val blobsByOwner = mutable.HashMap.empty[String, Int]
  private var blobsHeld: Int = 0

  /** Whether `hash` is waiting or under way. */
  def holds(hash: ByteString): Boolean = held.contains(hash)

  /** Blobs waiting or under way. */
  def blobs: Int = blobsHeld

  /** Whether `count` more blobs of `owner` fit, beside `reserved` in all and `reservedForOwner` of its own. */
  def hasRoom(owner: String, count: Int, reserved: Int = 0, reservedForOwner: Int = 0): Boolean =
    blobsHeld + reserved + count <= maxBlobs &&
      blobsByOwner.getOrElse(owner, 0) + reservedForOwner + count <= maxBlobsPerPeer

  /** Take `job` if it fits and its hash is not held; whether it was taken. */
  def offer(job: Job): Boolean =
    val taken = !holds(job.hash) && hasRoom(job.owner, job.blobs)
    if taken then
      waiting.update(job.owner, waiting.getOrElse(job.owner, Vector.empty) :+ job)
      held += job.hash
      blobsHeld += job.blobs
      blobsByOwner.update(job.owner, blobsByOwner.getOrElse(job.owner, 0) + job.blobs)
    taken

  /** The next job to start, now under way: the oldest that can start of the first owner, in turn, that has one. A job
    * waits while another of its sender's is under way, so that a sender's transactions are done in the order they were
    * offered in. None while `parallelism` are under way.
    */
  def next(): Option[Job] =
    if running.size >= parallelism then None
    else
      val busy = running.valuesIterator.map(_.stx.senderAddress).toSet
      // one recovery at a time, so that the other threads go on with the rest
      val recovering = running.valuesIterator.exists(_.recovers)
      waiting.iterator
        .flatMap { case (owner, jobs) =>
          jobs.find(j => !busy(j.stx.senderAddress) && !(recovering && j.recovers)).map(owner -> _)
        }
        .nextOption()
        .map { case (owner, job) =>
          val left = waiting(owner).filterNot(_.hash == job.hash)
          waiting -= owner
          if left.nonEmpty then waiting.update(owner, left)
          running.update(job.hash, job)
          job
        }

  /** `job` came back: it is no longer held. The job as it is now, with the alternates added meanwhile; None if it is
    * not under way here.
    */
  def finish(job: Job): Option[Job] =
    running.get(job.hash).filter(_.ticket == job.ticket).map { now =>
      running -= job.hash
      release(now)
      now
    }

  /** Remember another announcer of the held transaction `hash`. */
  def addAlternate(hash: ByteString, a: PendingAnnouncements.Announcement): Unit =
    def added(job: Job): Job =
      if a.peerId == job.peer || job.alternates.sizeIs >= MaxAlternates || job.alternates.exists(_.peerId == a.peerId)
      then job
      else job.copy(alternates = job.alternates :+ a)
    running.get(hash) match
      case Some(job) => running.update(hash, added(job))
      case None if holds(hash) =>
        waiting.find(_._2.exists(_.hash == hash)).foreach { case (owner, jobs) =>
          waiting.update(owner, jobs.map(j => if j.hash == hash then added(j) else j))
        }
      case None => ()

  /** Give up the jobs `peer` delivered that have not started, and return them. */
  def dropWaiting(peer: PeerId): Vector[Job] =
    waiting.keysIterator.toVector.flatMap { owner =>
      val (dropped, kept) = waiting(owner).partition(_.peer == peer)
      if kept.isEmpty then waiting -= owner else waiting.update(owner, kept)
      dropped.foreach(release)
      dropped
    }

  /** Give up every job. The verdict on one under way is then no longer known here ([[finish]]). */
  def clear(): Unit =
    waiting.clear()
    running.clear()
    held.clear()
    blobsByOwner.clear()
    blobsHeld = 0

  private def release(job: Job): Unit =
    held -= job.hash
    blobsHeld -= job.blobs
    val left = blobsByOwner.getOrElse(job.owner, 0) - job.blobs
    if left > 0 then blobsByOwner.update(job.owner, left) else blobsByOwner -= job.owner
