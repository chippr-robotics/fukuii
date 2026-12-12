package com.chipprbots.ethereum.utils

import java.util.concurrent.atomic.AtomicBoolean

/** Whether the node is fenced (spec 023, the ingest fence of `contracts/admin-api.md`): the read side, which the
  * subsystems that refuse work while fenced are given. They read it; only the lifecycle raises and lowers it
  * ([[FenceSignal]]).
  *
  * In `utils`, beside [[Role]], so that consensus, sync, mining and RPC code read it without a dependency on `admin/`.
  */
trait FenceState:

  /** True from the fence's first step until the unfence lifts the gates. Safe to read from any thread. */
  def isFenced: Boolean

object FenceState:

  /** A node that is never fenced: the default of a component built outside a node (a test). */
  val Never: FenceState = new FenceState:
    def isFenced: Boolean = false

/** The node's one fence signal (spec 023 S5b-2, B-828), built once by the node builder and handed to every consumer:
  *   - the import sink (`BlockImporter`) refuses a sealed block, loudly (counted under `reason=fenced`), and never
  *     keeps it;
  *   - the PoW pending block source builds and serves nothing (`eth_getWork` answers "no mining work available yet",
  *     the built-in miner finds no template, no recommit or notify push is made);
  *   - `eth_submitWork`, `miner_start`, `qa_mineBlocks`, `admin_stratumDrain` and `admin_stratumResume` answer -32021
  *     "ingest is fenced" (`JsonRpcError.IngestFenced`).
  *
  * Raised at the fence's step 1, before the miner and stratum are stopped (`MiningQuiesce`), and lowered at the unfence
  * before they are restored. Nothing raises it before spec 023 S5b-4 (B-824), which wires `LifecycleController.fence`
  * and `unfence` to it.
  */
final class FenceSignal extends FenceState:
  private val fenced = new AtomicBoolean(false)

  def isFenced: Boolean = fenced.get()

  /** Raises the fence; true where it was down. */
  def raise(): Boolean = fenced.compareAndSet(false, true)

  /** Lowers the fence; true where it was up. */
  def lower(): Boolean = fenced.compareAndSet(true, false)
