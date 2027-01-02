package com.chipprbots.ethereum.jsonrpc.mcp

import org.apache.pekko.util.ByteString

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.crypto.sha256
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.EvmConfig

/** A part of `get_block`'s answer, in both forms (B-1301). */
final private[mcp] case class BlockPart(lines: List[String], json: JObject, notes: List[String] = Nil):
  def text: String = lines.map(l => s"\n  $l").mkString

private[mcp] object BlockPart:
  private val Nothing = BlockPart(Nil, JObject())

  /** What the block burnt, what it paid out to validators, and what it asked of the consensus layer. */
  def money(h: BlockHeader, body: Option[BlockBody], deps: McpDependencies): BlockPart =
    val parts = List(fees(h, deps), withdrawals(h, body, deps), requests(h))
    BlockPart(parts.flatMap(_.lines), parts.map(_.json).reduce(_ ~ _), parts.flatMap(_.notes))

  def difficulty(h: BlockHeader, deps: McpDependencies): BlockPart =
    val total = McpNodeReads.totalDifficulty(deps, h)
    val json = ("difficulty" -> h.difficulty.toString) ~ ("totalDifficulty" -> total.map(_.toString))
    if deps.blockchainConfig.networkType == NetworkType.ETH && h.difficulty.value == 0 then
      val why = "none, the block is of proof of stake"
      BlockPart(List(s"Difficulty: $why"), json ~ ("proofOfStake" -> true) ~ ("difficultyIs" -> why))
    else
      BlockPart(List(s"Difficulty: ${h.difficulty}", s"Total Difficulty: ${total.fold("unknown")(_.toString)}"), json)

  /** Where the fees that no miner or proposer gets have gone. */
  private def fees(h: BlockHeader, deps: McpDependencies): BlockPart = h.baseFee match
    case None =>
      val why = "none, the block has no base fee: its miner gets the fees whole"
      BlockPart(List(s"Burnt Fees: $why"), "burntFees" -> (("totalWei" -> Exact.amount(0)) ~ ("why" -> why)))
    case Some(price) =>
      val paid = paidGas(h, deps)
      val base = paid.map(_ * price)
      val part = deps.blockchainConfig.networkType match
        case NetworkType.ETH => burnt(h, paid, base, deps)
        case NetworkType.ETC => treasury(price, paid, base, deps)
      part.copy(notes =
        List(
          Option.when(paid.isEmpty)(
            "The base fee in all is not known: this node does not hold the block's receipts, and from Amsterdam on its " +
              "gas used is not what the transactions paid for"
          ),
          paid
            .filter(_ != h.gasUsed.value)
            .map(gas =>
              s"The transactions paid for $gas gas in all. The block's gas used, ${h.gasUsed}, is another figure from " +
                "Amsterdam on (EIP-7778, EIP-8037)"
            )
        ).flatten
      )

  private def burnt(
      h: BlockHeader,
      gas: Option[BigInt],
      base: Option[BigInt],
      deps: McpDependencies
  ): BlockPart =
    val blobs = h.blobGasUsed.filter(_ > 0).map(_ * BlobGasUtils.blobBaseFeeOf(h, deps.blockchainConfig))
    val total = base.map(_ + blobs.getOrElse(BigInt(0)))
    val ofBase = base.fold("base fee unknown")(b => s"base fee $b wei, for ${gas.getOrElse(0)} gas")
    val ofBlobs = blobs.fold("no blobs")(b => s"blobs $b wei")
    BlockPart(
      List(s"Burnt Fees: ${total.fold("unknown")(t => s"$t wei (${RpcReads.amount(deps, t)})")}: $ofBase; $ofBlobs"),
      "burntFees" -> (("totalWei" -> total.map(Exact.amount)) ~
        ("total" -> total.map(RpcReads.amount(deps, _))) ~
        ("baseFeeWei" -> base.map(Exact.amount)) ~
        ("gasPaidFor" -> gas.map(Exact.number)) ~
        ("blobFeeWei" -> blobs.map(Exact.amount)))
    )

  /** ECIP-1111, as `BlockRewards` pays it: the base fee is credited to the treasury, and none is burnt. */
  private def treasury(
      price: BigInt,
      gas: Option[BigInt],
      base: Option[BigInt],
      deps: McpDependencies
  ): BlockPart =
    val told = Treasury(price, gas, base, deps)
    BlockPart(
      List(s"Burnt Fees: ${told.why}"),
      "burntFees" -> (("totalWei" -> Exact.amount(0)) ~
        ("why" -> told.why) ~
        ("treasury" -> told.to.map(_.toString)) ~
        ("toTreasuryWei" -> told.amount.map(Exact.amount)))
    )

  /** Where the base fee goes on Ethereum Classic: `price` for each of `gas`, `base` in all, as far as those are known.
    */
  final case class Treasury(to: Option[Address], amount: Option[BigInt], why: String)

  object Treasury:
    def apply(price: BigInt, gas: Option[BigInt], base: Option[BigInt], deps: McpDependencies): Treasury =
      val to = Some(deps.blockchainConfig.treasuryAddress).filterNot(TokenActivity.isZero)
      val amount = if price == 0 then Some(BigInt(0)) else base
      val how = amount match
        case Some(a) if a == 0 => "it is 0 here, so nothing is collected"
        case Some(a)           => s"$a wei (${RpcReads.amount(deps, a)}) for ${gas.getOrElse(0)} gas"
        case None              => "how much is unknown"
      val why = to match
        case Some(a) => s"none, this chain gives the base fee to its treasury $a (ECIP-1111): $how"
        // block import refuses any other base fee where no treasury is set (BlockRewards)
        case None => "none, the base fee is held at 0, and this chain has no treasury to give one to"
      Treasury(to, amount, why)

  /** The gas the block's transactions paid the base fee for. From Amsterdam on that is not the header's gas used:
    * EIP-7778 counts a block's gas before refunds, and EIP-8037 counts state gas apart and takes the larger of the two.
    */
  private def paidGas(h: BlockHeader, deps: McpDependencies): Option[BigInt] =
    val rules = EvmConfig.forBlock(h.number.value, h.unixTimestamp, deps.blockchainConfig)
    if h.gasUsed.value == 0 || !(rules.eip7778Enabled || rules.eip8037Enabled) then Some(h.gasUsed.value)
    else deps.blockchainReader.getReceiptsByHash(h.hash).flatMap(_.lastOption).map(_.cumulativeGasUsed)

  /** The most one block of Ethereum pays out (`MAX_WITHDRAWALS_PER_PAYLOAD`): a list that is cut is of a test chain. */
  private val MaxWithdrawals = 16
  private val WeiPerGwei = BigInt(1000000000)

  private def withdrawals(h: BlockHeader, body: Option[BlockBody], deps: McpDependencies): BlockPart =
    if h.withdrawalsRoot.isEmpty then Nothing
    else
      body.flatMap(_.withdrawals) match
        case None =>
          val why = "unknown, the block's body is not here"
          BlockPart(List(s"Withdrawals: $why"), "withdrawals" -> ("why" -> why))
        case Some(all) =>
          val shown = all.take(MaxWithdrawals)
          val total = all.map(_.amount).sum * WeiPerGwei
          val lines = shown.map(w =>
            s"  validator ${w.validatorIndex} to ${w.address}: ${RpcReads.amount(deps, w.amount * WeiPerGwei)}"
          )
          val sum = if all.isEmpty then "" else s", ${RpcReads.amount(deps, total)} in all"
          BlockPart(
            s"Withdrawals: ${all.size}$sum" :: lines.toList,
            "withdrawals" -> (("count" -> all.size) ~
              ("totalWei" -> Exact.amount(total)) ~
              ("listed" -> shown.map(w =>
                ("index" -> Exact.number(w.index)) ~
                  ("validator" -> Exact.number(w.validatorIndex)) ~
                  ("to" -> w.address.toString) ~
                  ("amountWei" -> Exact.amount(w.amount * WeiPerGwei))
              ))),
            Option
              .when(all.sizeIs > shown.size)(
                s"${all.size - shown.size} more withdrawals are not listed: eth_getBlockByNumber has all of them"
              )
              .toList
          )

  /** EIP-7685's hash of no requests at all. */
  private val NoRequests = ByteString(sha256(Array.emptyByteArray))

  /** The requests themselves are not stored: they go to the consensus client, and the header keeps their hash. */
  private def requests(h: BlockHeader): BlockPart = h.requestsHash.fold(Nothing) { hash =>
    val shown = McpNodeReads.hex(hash)
    val any = hash != NoRequests
    BlockPart(
      List(s"Consensus Layer Requests: ${if any then s"some, hash $shown" else "none"}"),
      "consensusRequests" -> (("any" -> any) ~ ("requestsHash" -> shown)),
      Option
        .when(any)(
          "The requests to the consensus layer (deposits, withdrawals or consolidations) are not stored here: the " +
            "header keeps their hash alone"
        )
        .toList
    )
  }
