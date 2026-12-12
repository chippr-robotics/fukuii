package com.chipprbots.ethereum.consensus.pow

import java.util.concurrent.atomic.AtomicReference

import cats.effect.IO
import cats.effect.SyncIO
import cats.effect.std.Mutex

import com.chipprbots.ethereum.utils.FenceState
import com.chipprbots.ethereum.utils.Logger

/** The ETC mining side of the fence (spec 023 S5b-2, B-828; `s5b-fence-impact.md`, "ETC side"): the fence's step 1
  * stops the built-in miner and the stratum server, and the unfence starts again what ran.
  *
  * The two refusals that come first in step 1 are the fence signal's, and are up before [[quiesce]] runs: the PoW
  * pending source builds and serves nothing, and the import sink refuses a sealed block. So a round the miner has under
  * way, which `stopProtocol` does not cancel, or a share stratum is judging, ends in a block that is refused loudly,
  * never imported. Then, in this order:
  *   1. whether the miner was told to mine is recorded, and it is stopped (`mining.stopProtocol()`); 2. the stratum
  *      server is stopped (`stopStratumServer`): the JobManager has no pause, and a session left open could still hand
  *      in a solution.
  *
  * [[restore]], after the fence is lowered, starts the stratum server again (a new listener on the same JobManager) and
  * the miner, each only if it ran at the fence.
  *
  * Each part is gated on its own condition, given by the node builder: the miner where mining is enabled, stratum where
  * `fukuii.mining.stratum.enabled`. Never on the chain: `hive.conf` runs mocked PoW with an Engine API on one node.
  *
  * Nothing calls it before spec 023 S5b-4 (B-824), whose `LifecycleController.fence` and `unfence` do. Both are
  * idempotent, so a fence retried after a failure re-runs what is not done, and a part that fails keeps its record: a
  * miner whose stop or start throws is retried by the next quiesce or restore. They are serialised, each checking the
  * fence once it holds the lock: an unfence interleaved with a fence retried would otherwise record a miner it is about
  * to start as not mining, and leave it down.
  *
  * @param fence
  *   the node's fence; [[quiesce]] fails unless it is up, [[restore]] unless it is down
  * @param miner
  *   the built-in miner, where mining is enabled
  * @param stratum
  *   the stratum server, where stratum is enabled
  */
final class MiningQuiesce(
    fence: FenceState,
    miner: Option[MiningQuiesce.Miner],
    stratum: Option[MiningQuiesce.Stratum]
) extends Logger:

  // what ran when the fence stopped it: recorded once a fence, so that a fence retried does not record "stopped" for
  // what the first try stopped; cleared by the restore that starts it again
  private val minerRan = new AtomicReference[Option[Boolean]](None)
  private val stratumRan = new AtomicReference[Option[Boolean]](None)

  // one quiesce or restore at a time
  private val lock: Mutex[IO] = Mutex.in[SyncIO, IO].unsafeRunSync()

  /** Fence step 1, after the fence signal is up: the miner stopped (whether it was told to mine recorded first), then
    * the stratum server stopped. Fails, doing nothing, where the fence is not up: the refusals must come first.
    */
  def quiesce(): IO[MiningQuiesce.Quiesced] =
    lock.lock.surround(IO.defer {
      if !fence.isFenced then
        IO.raiseError(new IllegalStateException("mining is quiesced only after the fence is raised"))
      else
        for
          mined <- IO(miner.fold(false)(stopMiner))
          served <- stratum.fold(IO.pure(false))(stopStratum)
        yield MiningQuiesce.Quiesced(minerWasMining = mined, stratumWasServing = served)
    })

  /** The unfence, after the fence signal is down: the miner started again if it was mining at the fence, then the
    * stratum server bound again if it was serving. A stratum server that cannot bind fails the restore, with the miner
    * started and the stratum server still recorded, so that a retry binds it. Fails, doing nothing, where the fence is
    * still up: a block sealed then would be refused.
    */
  def restore(): IO[MiningQuiesce.Restored] =
    lock.lock.surround(IO.defer {
      if fence.isFenced then
        IO.raiseError(new IllegalStateException("mining is restored only after the fence is lowered"))
      else
        for
          mined <- IO(miner.fold(false)(startMiner))
          served <- stratum.fold(IO.pure(false))(startStratum)
        yield MiningQuiesce.Restored(minerStarted = mined, stratumStarted = served)
    })

  private def stopMiner(m: MiningQuiesce.Miner): Boolean =
    val ran = minerRan.updateAndGet(_.orElse(Some(m.started))).contains(true)
    // stopped whatever was recorded: a start sent just before the fence is stopped too, and a stop is idempotent
    m.stop()
    log.info(s"[FENCE] Built-in miner stopped (it was ${if ran then "mining" else "not mining"})")
    ran

  private def stopStratum(s: MiningQuiesce.Stratum): IO[Boolean] =
    IO.blocking {
      val ran = stratumRan.updateAndGet(_.orElse(Some(s.running))).contains(true)
      if s.running then
        s.stop()
        log.info("[FENCE] Stratum server stopped: its listeners are unbound and its sessions closed")
      ran
    }.onError { case e =>
      // the stop clears the server's record whatever happens, so the fence retried does not stop it again; the restore
      // still starts a new one, as it was serving at the fence
      IO(log.warn("[FENCE] Stratum server stop failed; the fence fails and can be retried", e))
    }

  // the record is cleared only once the start returns: a start that throws is retried by the next restore
  private def startMiner(m: MiningQuiesce.Miner): Boolean =
    minerRan.get match
      case Some(true) =>
        m.start()
        minerRan.set(None)
        log.info("[FENCE] Built-in miner started again: it was mining at the fence")
        true
      case _ =>
        minerRan.set(None)
        false

  private def startStratum(s: MiningQuiesce.Stratum): IO[Boolean] =
    IO.defer {
      stratumRan.get match
        case Some(true) if !s.running =>
          s.restart()
            .flatTap(_ => IO(log.info("[FENCE] Stratum server started again: it was serving at the fence")))
            .onError { case e =>
              IO(log.warn("[FENCE] Stratum server did not start again; the restore can be retried", e))
            }
            .flatTap(_ => IO(stratumRan.set(None)))
            .as(true)
        // not recorded as serving, or started meanwhile: nothing to start
        case _ => IO(stratumRan.set(None)).as(false)
    }

object MiningQuiesce:

  /** The built-in miner, as the fence sees it. */
  trait Miner:
    /** Whether it was last told to mine and not to stop since (`PoWMining.builtInMinerStarted`). */
    def started: Boolean

    /** `mining.stopProtocol()`: no new round; a round under way ends, and its block meets the import sink's refusal. */
    def stop(): Unit

    /** As `miner_start`: the miner told to mine, and the pending source told work serving began. */
    def start(): Unit

  /** The stratum server, as the fence sees it. */
  trait Stratum:
    /** Whether its listeners are bound. */
    def running: Boolean

    /** Unbinds the listeners and closes the sessions (`stopStratumServer`), bounded. Blocking. */
    def stop(): Unit

    /** A new server on the same JobManager and configuration, bound again; fails where a listener cannot bind. */
    def restart(): IO[Unit]

  /** What [[MiningQuiesce.quiesce]] found running, and stopped. */
  final case class Quiesced(minerWasMining: Boolean, stratumWasServing: Boolean)

  /** What [[MiningQuiesce.restore]] started again. */
  final case class Restored(minerStarted: Boolean, stratumStarted: Boolean)
