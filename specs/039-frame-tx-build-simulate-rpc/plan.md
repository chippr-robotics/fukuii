# Implementation Plan: Build and Simulate Frame Transactions over JSON-RPC

**Spec**: [spec.md](./spec.md) | **Branch**: `claude/adoring-hawking-1ub68q` into `hegota-devnet-1`

## Summary

One frame loop, three callers. `FrameTxExecutor.runFrames` runs a block's frames, the pool's prefix and now a dry run.
Fill and simulate are thin layers over it, so gas and verdicts cannot drift from consensus.

## Constitution check

- **Consensus**: `runFrames` gains one parameter, `assumeProof`, with no default. Import, block building and the pool
  pass `NeverAssume`; only `dryRun` takes another value. Reviewed by watchword (design) and beacon (code).
- **Determinism, tests**: no sleeps; limits are checked by running the result in a block.
- **Chains**: ETH from Bogotá. ETC refuses at the type gate.

## Structure

| File | Role |
| --- | --- |
| `ledger/FrameTxExecutor.scala` | `assumeProof`, `dryRun` |
| `ledger/FrameGasEstimator.scala` | finds the omitted limits; the final check at real fees |
| `ledger/FrameTxSimulation.scala` | the pool's verdict, then block execution on a scratch world |
| `jsonrpc/FrameRequest.scala` | one requested frame; what its proof is (awaited, empty, present) |
| `jsonrpc/FrameTxFill.scala` | defaults and order of the fill |
| `jsonrpc/FrameTxJson.scala` | the two answers |
| `jsonrpc/TxArgs.scala`, `TxArgsJson.scala` | the new fields, and their refusal elsewhere |

## Decisions

1. **Least limits, not used gas.** The limit is found by bisection in frame order: each frame is probed last, with the
   earlier limits already settled. A frame's own receipt is the lower bound.
2. **Probes run free, then priced.** Base fee and tip are 0 and the budget is the largest, because the budget depends
   on the gas being searched for. The final run uses the block's fees. Frames can read the fees, so if the free search
   or the final run fails, the search runs once more at the block's fees; the first error is the one reported.
3. **Default budget.** `maxFee` is the transaction's gas, proofs included, at twice the head's base fee plus the tip,
   and twice the blob base fee for blobs: the headroom the other types' caps get.
4. **A contract verifier needs its gas given** when its proof is a placeholder. Its gas depends on the proof.
5. **Simulate reports pool rules as violations and block rules as execution errors.** PR #894 calls `valid` the
   mempool's prefix verdict. A budget under the block's requirement leaves the prefix valid.
6. **Least, but the same effect.** A frame can succeed while a call inside it runs out of gas unseen. A lower limit is
   accepted only if the frame uses as much state gas and emits as many logs as it did with ample gas. A swallowed call
   that does neither can still be starved, as in `eth_estimateGas`.
7. **Bounds.** 512 probes and 250M gas for each search, shared equally between the frames still to resolve. Probes are
   observed by the frame loop, not by a VM tracer, which copies the stack at every opcode.
