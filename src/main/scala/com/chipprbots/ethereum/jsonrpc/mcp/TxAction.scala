package com.chipprbots.ethereum.jsonrpc.mcp

import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.vm.EvmConfig

/** What a transaction asks for that its type does not say, by the names `find_transactions` takes (B-1306). It is read
  * from the transaction alone, without its receipt: whether it took effect is for `get_transaction` to say.
  *
  * @param ofDefaultCode
  *   whether it is an operation of the protocol's default code (EIP-8141), which runs only where the sender had no code
  *   or was a keyed account when the frame ran: with other code, that ran instead. The transaction does not tell
  */
private[mcp] enum TxAction(val name: String, val what: String, val ofDefaultCode: Boolean = false):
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
        "a frame that has the sender run another's code and ends its key's use, EIP-7851",
        true
      )
  case SetKey extends TxAction("set_key", "a frame that makes a key the sender's only one, EIP-8141", true)
  case Vouch extends TxAction("vouch", "a frame that gives or withdraws a vouch for a signature, EIP-8565", true)
  case Deadline extends TxAction("deadline", "a frame has the transaction expire")

  /** As the line of a frame has it: `set-delegate`. */
  def hyphened: String = name.replace('_', '-')

private[mcp] object TxAction:
  /** One a transaction asks for, with what the name leaves open. */
  final case class Asked(action: TxAction, detail: Option[String] = None):
    def text: String = action.name + detail.fold("")(d => s" ($d)")

  /** What the actions of the default code depend on. */
  val Condition: String = "only where the sender had no code or was a keyed account"

  /** `create_contract (is itself a contract creation...), ...`. */
  val All: String =
    val (conditional, others) = values.toList.partition(_.ofDefaultCode)
    def list(actions: List[TxAction]) = actions.map(a => s"${a.name} (${a.what})").mkString(", ")
    s"${list(others)}, and, $Condition, ${list(conditional)}"

  /** By its name, or as the line of a frame has it. */
  def named(name: String): Option[TxAction] = values.find(a => a.name == name || a.hyphened == name)

  /** By the readings `get_transaction` shows a transaction by, and the rules of its block. */
  def of(tx: Transaction, rules: EvmConfig): Vector[Asked] = tx match
    case f: FrameTransaction => f.frames.flatMap(McpFrames.action(_, f.sender, rules)).distinct
    case _ =>
      Vector(
        Option.when(tx.isContractInit)(Asked(CreateContract)),
        Option.when(McpNodeReads.authorizations(tx).nonEmpty)(Asked(Delegate))
      ).flatten
