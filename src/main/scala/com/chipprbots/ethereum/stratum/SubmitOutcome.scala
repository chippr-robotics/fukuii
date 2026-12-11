package com.chipprbots.ethereum.stratum

/** What became of submitted work (spec 031 `contracts/stratum.md`); `label` is its `stratum_shares_total` outcome.
  *
  * @param accepted
  *   answered `true` and credited: the session's error budgets start again, and its vardiff counts it
  */
enum SubmitOutcome(val label: String, val accepted: Boolean):

  /** It meets the network target and the import's seal check: the sealed block was handed to import, the first for its
    * parent. Also an accepted share.
    */
  case Block extends SubmitOutcome("accepted", true)

  /** A verified block on a parent another solution was already handed to import for: answered `true` and counted as a
    * share, not handed to import (one block per parent, forge's S4 decision).
    */
  case Sibling extends SubmitOutcome("accepted", true)

  /** It meets the session's share target and not the network target. */
  case Share extends SubmitOutcome("accepted", true)

  /** Its job is no longer taken (or was never issued): error 21. */
  case Stale extends SubmitOutcome("stale", false)

  /** Its (job, nonce) was submitted before: error 22. */
  case Duplicate extends SubmitOutcome("duplicate", false)

  /** Its result is above the share target the job was sent with: error 23. */
  case LowDifficulty extends SubmitOutcome("low_difficulty", false)

  /** Its mix digest is not the one its nonce gives, or the sealed header fails the import's check: error 23. */
  case Invalid extends SubmitOutcome("invalid", false)

  /** The checks waiting are at the queue's bound, or a throttled session submits faster than its cap: error 26. */
  case Busy extends SubmitOutcome("busy", false)

  /** An `eth_submitWork` whose params cannot be read: error -1, never verified (spec 031 S6). */
  case Malformed extends SubmitOutcome("malformed", false)
