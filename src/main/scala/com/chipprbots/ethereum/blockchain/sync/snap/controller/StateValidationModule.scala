package com.chipprbots.ethereum.blockchain.sync.snap.controller

import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.*
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.utils.ByteStringUtils.toHex

private[snap] trait StateValidationState:
  var healingValidatedRoot: Option[TrieRoot]

private[snap] trait ValidationApi:
  def validateState(): Unit

/** State validation (spec 016 M2, research.md R6 "Validation"): the step between healing and finalisation. Healing's
  * decision for the current root is the validation (spec 022 T052): the walks of the account and storage tries that
  * stood here read the hash store, which SNAP does not write, and no route reached them. They went with spec 018 C8b
  * (T281).
  */
private[snap] trait StateValidationModule extends ValidationApi:
  self: StateValidationState & SnapSharedState & SnapControllerEnv =>

  def validateState(): Unit =
    if !snapSyncConfig.stateValidationEnabled then
      ctx.log.info("State validation disabled, skipping...")
      ctx.self ! StateValidationComplete
    else
      (stateRoot, pivotBlock) match
        case (Some(expectedRoot), Some(_)) if healingValidatedRoot.contains(expectedRoot) =>
          // #1188: healing has just reported this root complete. Only honoured when the captured root *equals* the
          // current `stateRoot`, so any pivot refresh or restart invalidates the signal.
          ctx.log.info(
            s"Skipping state validation — healing reported the account+storage trie complete at " +
              s"${expectedRoot.value.take(8).toHex} (clean signal)"
          )
          // Consume the signal so a re-entry doesn't reuse a stale positive.
          healingValidatedRoot = None
          ctx.self ! StateValidationComplete
        case (Some(expectedRoot), Some(_)) =>
          // healing's clean exit, the only caller, sets the signal for this root first
          ctx.log.error(
            s"State validation asked for ${expectedRoot.value.take(8).toHex}, which healing did not report complete — " +
              "cannot complete sync"
          )
        case _ =>
          ctx.log.error("Missing state root or pivot block for validation — cannot complete sync")
