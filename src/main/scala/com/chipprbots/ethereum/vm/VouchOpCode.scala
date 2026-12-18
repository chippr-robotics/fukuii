package com.chipprbots.ethereum.vm

import com.chipprbots.ethereum.domain.StorageKey

object VouchOpCode:

  /** EIP-8565 `VOUCH_OPCODE`. Tentative in the EIP ("The number is tentative and may change to avoid a collision");
    * every use reads this constant, so a renumbering is one edit here.
    */
  val Code: Int = 0xa5

  /** EIP-8565 `VOUCH_GAS`, a flat 100 on every fork that has the instruction (not the fee schedule's warm read). */
  val Gas: BigInt = BigInt(100)

/** VOUCH (EIP-8565, ETH Bogotá): `key, value`. Sets the vouch storage of the executing account at `key` to `value`,
  * which the ECRECOVER precompile reads (`EllipticCurveRecovery`). Pops `key` from the top of the stack, then `value`,
  * like TSTORE.
  *
  *   - Gas is [[VouchOpCode.Gas]], charged by `OpCode.execute` before `exec`; a static context halts (`availableInContext`,
  *     asked before the stack checks), and so does a stack of fewer than two items. The EIP says the order of the three
  *     checks is not observable, because each halt consumes all the call's gas.
  *   - The executing account is `ownAddress`, as for SSTORE and TSTORE: the calling account under DELEGATECALL and
  *     CALLCODE, the account being created in init code, the delegating account under an EIP-7702 delegation.
  *   - A zero `value` clears the vouch. No refund. Any account may execute it.
  *   - It accesses no state: nothing joins `accessedAddresses` or `accessedStorageKeys`, and no block access list
  *     record is made (the instruction reads no account).
  *
  * The vouch storage is journaled like transient storage (a call that reverts or halts hands nothing back) but lasts
  * across the frames of an EIP-8141 frame transaction (`FrameTxExecutor`, whose failed frames and unrolled atomic
  * batches restore it with the rest of the journal).
  */
case object VOUCH extends OpCode(VouchOpCode.Code, 2, 0, _ => VouchOpCode.Gas):

  protected def varGas[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): BigInt = OpCode.NoGas

  protected def exec[S <: Storage[S], W <: WorldStateProxy[W, S]](state: ProgramState[W, S]): ProgramState[W, S] =
    val key = state.stack.pop()
    val value = state.stack.pop()
    val updated = state.vouchStorage.updated((state.ownAddress, StorageKey(key.toBigInt)), value.toBigInt)
    state.copy(vouchStorage = updated).step()

  override protected[vm] def availableInContext[S <: Storage[S], W <: WorldStateProxy[W, S]](
      state: ProgramState[W, S]
  ): Boolean = !state.staticCtx
