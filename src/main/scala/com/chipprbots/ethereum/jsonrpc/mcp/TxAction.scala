package com.chipprbots.ethereum.jsonrpc.mcp

import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.Transaction

/** What a transaction asks for that its type does not say, by the names `find_transactions` takes (B-1306). It is read
  * from the transaction alone, without its receipt: whether it took effect is for `get_transaction` to say.
  */
private[mcp] enum TxAction(val name: String, val what: String):
  case CreateContract extends TxAction("create_contract", "creates a contract")
  case Delegate extends TxAction("delegate", "carries EIP-7702 authorizations")
  // the actions of a frame, which McpFrames.action tells
  case SetDelegate
      extends TxAction("set_delegate", "a frame has the sender run another's code and ends its key's use (EIP-7851)")
  case Deadline extends TxAction("deadline", "a frame has the transaction expire")

private[mcp] object TxAction:
  /** `create_contract (creates a contract), ...`. */
  val All: String = values.map(a => s"${a.name} (${a.what})").mkString(", ")

  def named(name: String): Option[TxAction] = values.find(_.name == name)

  /** By the readings `get_transaction` shows a transaction by. */
  def of(tx: Transaction): Vector[TxAction] = tx match
    case f: FrameTransaction => f.frames.flatMap(McpFrames.action(_, f.sender)).distinct
    case _ =>
      Vector(
        Option.when(tx.isContractInit)(CreateContract),
        Option.when(McpNodeReads.authorizations(tx).nonEmpty)(Delegate)
      ).flatten
