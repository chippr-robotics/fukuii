package com.chipprbots.ethereum.ledger

import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.transactions.ForkPoint
import com.chipprbots.ethereum.transactions.FramePoolAdmission
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.vm.VM

/** eth_simulateFrameTransaction (execution-apis PR-894; spec 039): the mempool's own verdict on a frame transaction's
  * validation prefix, and, when it passes, what a block at the same header would do with the frames.
  *
  * The prefix goes through the pool's rules in the pool's order ([[FramePoolAdmission]]: shape and `MAX_VERIFY_GAS`,
  * claims, state, simulation), the frames through the frame loop block import runs ([[FrameTxExecutor.execute]]). Every
  * run is on a scratch world; nothing is written, and the pool is not touched.
  */
object FrameTxSimulation:

  /** execution-apis PR-894 `FrameSimulationResult.prefixShape`, by its names on the wire. Proof frames and an expiry
    * verifier frame do not change the shape.
    */
  enum PrefixShape:
    case SelfVerify, DeploySelfVerify, OnlyVerifyPay, DeployOnlyVerifyPay

  object PrefixShape:
    def of(p: FramePoolAdmission.Prefix): PrefixShape = (p.deployFrame.isDefined, p.payFrame.isDefined) match
      case (false, false) => SelfVerify
      case (true, false)  => DeploySelfVerify
      case (false, true)  => OnlyVerifyPay
      case (true, true)   => DeployOnlyVerifyPay

  /** @param gasUsed
    *   what the block accounts for: the larger of the execution and the state total (EIP-8037)
    */
  final case class Executed(gasUsed: BigInt, frames: Vector[FrameReceipt]):
    def succeeded: Boolean = frames.forall(_.status == FrameReceipt.Success)

  enum Verdict:
    /** The prefix does not pass; `shape` is empty when it is not a recognised one. */
    case Refused(violation: String, shape: Option[PrefixShape])

    /** The prefix passes; `execution` is why the frames could not run, or what they did. */
    case Passed(shape: PrefixShape, payer: Address, execution: Either[String, Executed])

  /** @param tx
    *   satisfies [[FrameTransaction.staticViolation]], at a header where type 0x06 is active
    * @param world
    *   a fresh scratch world over the block's state, for each run
    * @param gasCap
    *   the RPC gas cap, 0 for none: a transaction above it is judged, but its frames are not run
    */
  def simulate(
      preparator: BlockPreparator,
      tx: FrameTransaction,
      header: BlockHeader,
      world: () => InMemoryWorldStateProxy,
      gasCap: BigInt
  )(using cfg: BlockchainConfig): Verdict =
    val at = ForkPoint.admission(header)
    if tx.chainId != cfg.chainId.value then
      Verdict.Refused(s"chainId does not match node's (have=${tx.chainId}, want=${cfg.chainId.value})", None)
    else
      // blobs: their sidecar is not in the canonical envelope and not part of the frame rules, so it is not judged
      FramePoolAdmission.preClaimAdmission(tx, at, sidecarVerified = true) match
        case Left(rejection) => Verdict.Refused(rejection.message, None)
        case Right(prefix) =>
          val shape = PrefixShape.of(prefix)
          val state = world()
          val account = state.getAccount(tx.sender).getOrElse(Account.empty(cfg.accountStartNonce))
          val refusal = FramePoolAdmission
            .claimRejection(tx, FramePoolAdmission.claimRules(at).warmAccess)
            .orElse(FramePoolAdmission.stateRejection(tx, account, header, state.getAccount(_)))
            .orElse(prefixRefusal(tx, prefix, account, header, world))
          refusal match
            case Some(rejection) => Verdict.Refused(rejection.message, Some(shape))
            case None => Verdict.Passed(shape, prefix.payer, execute(preparator, tx, account, header, world(), gasCap))

  private def prefixRefusal(
      tx: FrameTransaction,
      prefix: FramePoolAdmission.Prefix,
      account: Account,
      header: BlockHeader,
      world: () => InMemoryWorldStateProxy
  )(using BlockchainConfig): Option[Rejection] =
    if !FramePoolAdmission.runsCode(tx, account) then None
    else
      FramePoolAdmission
        .simulated(
          FramePrefixSimulator.simulate(tx, FramePoolAdmission.bounds(prefix), header, world())
        )
        .left
        .toOption

  private def execute(
      preparator: BlockPreparator,
      tx: FrameTransaction,
      account: Account,
      header: BlockHeader,
      world: InMemoryWorldStateProxy,
      gasCap: BigInt
  )(using BlockchainConfig): Either[String, Executed] =
    val gas = FrameTransaction.maxGas(tx)
    if gasCap > 0 && gas > gasCap then Left(s"the transaction's gas $gas exceeds the gas cap $gasCap")
    else
      // what a block checks before it runs the frames: the blob count, the fee budget, the block's gas
      StdSignedTransactionValidator
        .validate(SignedTransaction(tx), account, header, 0, 0)
        .left
        .map(_.toString)
        .flatMap { _ =>
          val vm: VMImpl = new VM[InMemoryWorldStateProxy, InMemoryWorldStateProxyStorage](None)
          FrameTxExecutor
            .execute(preparator, vm, tx, header, world, None)
            .map(o => Executed(o.result.executionGasUsed.max(o.result.stateGasUsed), o.frames))
        }
