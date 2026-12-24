# Feature Specification: Build and Simulate Frame Transactions over JSON-RPC

**Feature Branch**: `claude/adoring-hawking-1ub68q`, into `hegota-devnet-1`

**Created**: 2026-12-24

**Status**: Active (2026-12-24). Implemented for `hegota-devnet-1`; both execution-apis proposals are open pull requests, so the wire format can still change.

**In flight**: `claude/adoring-hawking-1ub68q` (B-1151, B-1152)

**Input**: User description: "Take up the spec and implementation. Aligning to the execution-apis for build/fill and
simulate seems like the best strategy. This will be important once the fork gets closer. I agree with keeping it in the
devnets for now."

## Context

fukuii executes, pools, gossips and serves EIP-8141 frame transactions, but offers no way to make one. An account that
moves off ECDSA, a miner's payout account included, needs the pieces between "the frames I want" and a raw transaction:
the nonce, the gas limits of each frame, the fee budget, and a check that the result would be accepted. The coinbase
address signs nothing when a block is made; spending what it earned is where the transaction has to be built.

Other clients put the build and the check in the node and keep the signing out of it. This spec does the same, on the
two proposals they follow.

| What | Source | Pin |
| --- | --- | --- |
| `eth_fillTransaction` with `frames` | execution-apis PR #907 | `a268a20` |
| `eth_simulateFrameTransaction` | execution-apis PR #894 | `e76658d` |

Reth's and Nethermind's implementations were read for the points the schemas leave open.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - Fill a frame transaction (Priority: P1)

A wallet sends the frames it wants, each proof frame holding only its claim. The node returns the unsigned transaction
with every other field set. The wallet proves the claims with its own key, fills the proofs in and submits.

**Why this priority**: without it every wallet reimplements two-dimensional gas estimation for frames.

**Independent Test**: fill a transaction, prove it with a real key, and execute it in a block.

**Acceptance Scenarios**:

1. **Given** a claim-only secp256k1 proof frame, a self-verify frame and a call, **When** the request is filled and the
   proof added, **Then** a block executes it and every frame succeeds.
2. **Given** that transaction, **When** any limit the node found is lowered by one, **Then** it no longer succeeds.
3. **Given** a claim-only leanSPHINCS proof frame, **Then** the fee budget covers the 6,772 proof bytes still to come.
4. **Given** a request that already carries a proof and omits any field, **Then** it is refused: the proof's signature
   hash covers every field.
5. **Given** a frame that reverts at any gas, **Then** the error is code 3 with the revert data.

### User Story 2 - Simulate a frame transaction (Priority: P1)

A wallet or a paymaster service sends a raw frame transaction and learns whether the mempool's validation prefix
passes, who pays, and what each frame would do, without submitting it.

**Why this priority**: the public mempool refuses a frame transaction for reasons that a dry run of its calls does not
show (trace rules, the prefix's shape, the claims).

**Independent Test**: compare the verdict with the pool's admission, and the execution with a block's.

**Acceptance Scenarios**:

1. **Given** a valid transaction, **Then** the answer has its shape, payer, gas and one result per frame.
2. **Given** a transaction the pool would refuse, **Then** `valid` is false with the pool's reason.
3. **Given** a frame after the prefix that reverts, **Then** `valid` is true and `executionStatus` is `reverted`.
4. **Given** a block whose state the node does not hold, **Then** the answer is an error, never `valid: false`.

### Edge Cases

- A frame whose outcome depends on the base fee or the payer's balance passes the gas probes, which run at no price,
  and is caught by the final run at the block's own fees.
- A call may hold back 1/64 of its gas, and state gas can be given back later in a frame: the limit found is the least
  that succeeds, not what was used.
- Another transaction may change the state between fill and inclusion. The limits are exact for the head's state; a
  wallet that wants headroom raises them before it signs.
- A blob-carrying frame transaction is simulated without its sidecar, which the canonical envelope does not hold.

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: `eth_fillTransaction` MUST accept `frames`, `maxFee` and `nonceKeys` as PR #907 defines them, and refuse
  (-32602) an unknown key in a frame, an empty `frames`, a non-empty `nonceKeys`, and any field of another type.
- **FR-002**: Omitted fields MUST be filled: `chainId`, `nonce` (the pool's next), `maxPriorityFeePerGas` (the oracle's),
  each frame's `executionGas` and `stateGas`, and `maxFee`. A given value MUST be kept, an explicit zero included.
- **FR-003**: Gas limits MUST be found by the frame loop block import runs, taking as proven only the proof frames
  whose proof is a placeholder: absent for a protocol verifier, zero bytes for a contract verifier with a given
  `executionGas`. Block import, block building and the pool MUST never assume a proof.
- **FR-004**: When a limit was omitted, the finished transaction MUST be run once at the block's fees, and refused
  unless every frame succeeds and one approves payment.
- **FR-005**: The search MUST be bounded: in probes, in total gas, and by the RPC gas cap.
- **FR-006**: A request that carries a proof MUST be complete, or be refused.
- **FR-007**: The answer MUST be `{tx}` in the form of `Transaction8141Unsigned`, each proof frame's data as given, with
  no `raw`: the envelope without its proofs is another transaction's.
- **FR-008**: `eth_simulateFrameTransaction` MUST take the canonical envelope and an optional block, and answer
  `FrameSimulationResult`. Its verdict MUST come from the pool's own rules and its execution from block execution.
- **FR-009**: It MUST answer -32001 at a block before the fork and -32602 for an envelope that is not a well-formed
  frame transaction.
- **FR-010**: Every other method that takes transaction arguments MUST refuse frame fields, never ignore them.
- **FR-011**: Neither method may write to a store, the pool or the keystore, or handle a private key.
- **FR-012**: ETC MUST refuse type 0x06 on both methods until its own profile exists (spec 034, B-761).

### Out of scope

- Signing: no key, secp256k1 or post-quantum, is used for a frame transaction (the owner's decision, B-1121).
- `frames` in `eth_call` and `eth_estimateGas`, which no proposal defines.
- Release branches. The work stays on the devnet branch and is implemented again when the fork graduates.

## Success Criteria *(mandatory)*

- **SC-001**: For every transaction in the spec's test set, the filled limits succeed in a block and one less fails.
- **SC-002**: The simulation's verdict equals the pool's for every transaction in the test set.
- **SC-003**: The frame execution and fixture suites pass unchanged.

## Assumptions

- Both proposals may change before they merge. The pins above are what is implemented; a change is a new backlog item.
