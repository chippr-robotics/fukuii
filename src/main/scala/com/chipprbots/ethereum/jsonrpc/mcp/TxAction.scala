package com.chipprbots.ethereum.jsonrpc.mcp

import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.vm.EvmConfig

/** What a transaction asks for that its type does not say, by the names `find_transactions` takes (B-1306). It is read
  * from the transaction alone, without its receipt: whether it took effect is for `get_transaction` to say.
  *
  * @param condition
  *   what must be so for the transaction to ask for it at all, where the transaction does not tell
  */
private[mcp] enum TxAction(val name: String, val what: String, val condition: Option[String] = None):
  case CreateContract
      extends TxAction(
        "create_contract",
        "is itself a contract creation: contracts that other contracts or frames make are not found"
      )
  case Delegate extends TxAction("delegate", "carries EIP-7702 authorizations")
  // the actions of a frame, which McpFrames.action tells
  case SetDelegate
      extends TxAction(
        "set_delegate",
        "a frame that, only where the sender had no code, has it run another's code and ends its key's use (EIP-7851)",
        Some("only where the sender had no code, else an ordinary call to itself")
      )
  case Deadline extends TxAction("deadline", "a frame has the transaction expire")

  /** The name, with the condition where there is one. */
  def asked: String = name + condition.fold("")(c => s" ($c)")

private[mcp] object TxAction:
  /** `create_contract (creates a contract), ...`. */
  val All: String = values.map(a => s"${a.name} (${a.what})").mkString(", ")

  def named(name: String): Option[TxAction] = values.find(_.name == name)

  /** By the readings `get_transaction` shows a transaction by, and the rules of its block. */
  def of(tx: Transaction, rules: EvmConfig): Vector[TxAction] = tx match
    case f: FrameTransaction => f.frames.flatMap(McpFrames.action(_, f.sender, rules)).distinct
    case _ =>
      Vector(
        Option.when(tx.isContractInit)(CreateContract),
        Option.when(McpNodeReads.authorizations(tx).nonEmpty)(Delegate)
      ).flatten
