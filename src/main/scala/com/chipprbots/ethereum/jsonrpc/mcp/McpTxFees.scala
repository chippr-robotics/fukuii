package com.chipprbots.ethereum.jsonrpc.mcp

import org.json4s.JsonAST.JObject
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.FrameTxReceipt
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.EvmConfig

/** Where the fee of a mined transaction went, and why it paid for more gas than it used (B-1306). */
private[mcp] object McpTxFees:
  private val Nothing = BlockPart(Nil, JObject())

  /** The parts of the fee, which add up to it. A block without a base fee has one part, which its miner gets. */
  def parts(t: McpNodeReads.TxView, deps: McpDependencies): BlockPart =
    val split = for
      price <- t.header.baseFee
      gas <- t.gasUsed
      fee <- t.payment.fee
      base = gas * price
      blobs = t.payment.blobFee.getOrElse(BigInt(0))
      priority = fee - base - blobs
      // a transaction that pays less than the base fee is in no valid block
      if priority >= 0
    yield (price, gas, base, priority)
    split.fold(Nothing) { (price, gas, base, priority) =>
      def shown(wei: BigInt) = s"$wei wei (${RpcReads.amount(deps, wei)})"
      val to = Address(t.header.beneficiary)
      val blobs = t.payment.blobFee
      val burnt = deps.blockchainConfig.networkType match
        // BlockPreparator pays the miner the price above the base fee, and nobody the rest; blobs are charged as well
        case NetworkType.ETH =>
          val total = base + blobs.getOrElse(BigInt(0))
          BlockPart(
            List(s"Burnt Fees: ${shown(total)}, the base fee${blobs.fold("")(_ => " and the blob fee")}"),
            ("burntWei" -> Exact.amount(total)) ~
              ("burntIs" -> s"the base fee${blobs.fold("")(_ => " and the blob fee")}")
          )
        case NetworkType.ETC =>
          val treasury = BlockPart.Treasury(price, Some(gas), Some(base), deps)
          BlockPart(
            List(s"Burnt Fees: ${treasury.why}"),
            ("burntWei" -> Exact.amount(0)) ~
              ("burntIs" -> treasury.why) ~
              ("treasury" -> treasury.to.map(_.toString)) ~
              ("toTreasuryWei" -> treasury.amount.map(Exact.amount))
          )
      BlockPart(
        List(
          Some(s"Base Fee: ${shown(base)}, at $price wei per gas"),
          Some(s"Priority Fee: ${shown(priority)}, to $to"),
          blobs.map(b => s"Blob Fee: ${shown(b)}")
        ).flatten ++ burnt.lines,
        "feeParts" -> (("baseFeePerGasWei" -> Exact.amount(price)) ~
          ("baseFeeWei" -> Exact.amount(base)) ~
          ("priorityFeeWei" -> Exact.amount(priority)) ~
          ("priorityFeeTo" -> to.toString) ~
          ("blobFeeWei" -> blobs.map(Exact.amount)) ~
          burnt.json)
      )
    }

  /** Why the gas used is more than what ran and the intrinsic gas come to: the least a transaction pays for its
    * calldata. A frame's receipt says what the frame used; of another transaction only the sum is known, and that the
    * floor was the higher of the two where the sum is the floor itself.
    */
  def floor(t: McpNodeReads.TxView, deps: McpDependencies): BlockPart =
    val told = for
      floor <- t.calldataFloor
      intrinsic <- t.intrinsicGas
      used <- t.gasUsed
      why <- t.frameReceipt match
        case Some(r) => ofFrames(r, t.frames.exists(_.frames.exists(_.isProof)), floor, intrinsic, used)
        case None    => ofCall(floor, intrinsic, used, deps, t)
    yield (floor, why)
    told.fold(Nothing) { case (floor, (before, why)) =>
      BlockPart(
        List(s"Calldata Floor: $why"),
        "calldataFloor" -> (("gas" -> Exact.number(floor)) ~
          ("usedBeforeRefunds" -> before.map(Exact.number)) ~
          ("why" -> why))
      )
    }

  /** As `FrameTxExecutor` settles: the floor is held against all but the state gas, after refunds. A proof frame counts
    * with the whole of its gas limit, and the bytes of a proof for a protocol verifier cost less than the others do.
    */
  private def ofFrames(
      r: FrameTxReceipt,
      proofs: Boolean,
      floor: BigInt,
      intrinsic: BigInt,
      used: BigInt
  ): Option[(Option[BigInt], String)] =
    val state = r.frames.map(_.stateGasUsed).sum
    val before = intrinsic + r.frames.map(_.executionGasUsed).sum
    Option.when(used - state == floor && before != floor) {
      val beside = if state > 0 then s", beside the state gas of $state" else ""
      val how =
        if before < floor then s"less than the $floor its frames' bytes cost at least (EIP-8141), which it paid instead"
        else s"and refunds cannot take that below the $floor its frames' bytes cost at least (EIP-8141)"
      val whole = if proofs then " (a proof frame its whole gas limit)" else ""
      Some(before) ->
        s"the intrinsic gas and what the frames used$whole are $before before refunds, $how$beside"
    }

  private def ofCall(
      floor: BigInt,
      intrinsic: BigInt,
      used: BigInt,
      deps: McpDependencies,
      t: McpNodeReads.TxView
  ): Option[(Option[BigInt], String)] =
    // where the two are the same, as for a plain transfer, the floor says nothing the intrinsic gas does not
    Option.when(used == floor && intrinsic != floor) {
      val rules = EvmConfig.forBlock(t.header.number.value, t.header.unixTimestamp, deps.blockchainConfig)
      val eip = if rules.eip7976Enabled then "EIP-7976" else "EIP-7623"
      None -> (s"the gas used is the $floor the calldata costs at least ($eip): the intrinsic gas of $intrinsic and " +
        "what ran came to no more after refunds")
    }
