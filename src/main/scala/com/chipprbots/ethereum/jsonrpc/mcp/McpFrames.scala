package com.chipprbots.ethereum.jsonrpc.mcp

import org.apache.pekko.util.ByteString

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameReceipt
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.FrameTxReceipt
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.FrameDefaultCode

/** The frames of a transaction of type 6 (EIP-8141) as the tools show them, in order (B-1302).
  *
  * @param receipt
  *   what each did and who paid; none where this node does not hold it
  * @param reasons
  *   why frames failed, by index, already fit to show: found by running the transaction again
  * @param rules
  *   those of the transaction's block
  */
final private[mcp] case class McpFrames(
    tx: FrameTransaction,
    receipt: Option[FrameTxReceipt],
    reasons: Map[Int, String],
    asked: Boolean,
    deps: McpDependencies,
    rules: EvmConfig
):
  import McpFrames.*

  private val frames = tx.frames
  private def result(i: Int): Option[FrameReceipt] = receipt.flatMap(_.frames.lift(i))
  private def ended(i: Int): Option[Int] = result(i).map(_.status)
  private def hasFailed(i: Int): Boolean = ended(i).contains(FrameReceipt.Failure)
  private def ok(i: Int): Boolean = ended(i).contains(FrameReceipt.Success)

  /** The frames whose effects did not stay: one that failed or was skipped, and all of an atomic batch with one such,
    * those that had succeeded too, whose receipts still say success.
    */
  private val undone: Set[Int] =
    if receipt.isEmpty then Set.empty
    else batches(frames).filterNot(_.forall(ok)).flatten.toSet

  /** The frames that can have approved payment: only the payer's own frame can, with the flag for it. */
  private val approvers: Vector[Int] = receipt.toVector.flatMap { r =>
    frames.indices.filter { i =>
      ok(i) && !undone(i) && (frames(i).approveScope & Frame.ApprovePayment) != 0 &&
      frames(i).resolvedTarget(tx.sender) == r.payer
    }
  }

  private val shown: Vector[Int] =
    val all = frames.indices.toVector
    if asked then all
    else
      val (first, rest) = all.splitAt(FramesShown)
      // those that failed before those that were skipped for it
      val (failed, others) = rest.filter(i => receipt.isDefined && !ok(i)).partition(hasFailed)
      (first ++ (failed ++ others).take(MoreFailedShown)).sorted

  private lazy val signatureHash = FrameTransaction.signatureHash40(tx)
  private val operations = shown.flatMap(i => operation(frames(i), tx.sender, rules).map(i -> _)).toMap
  private val claims = shown.flatMap(i => claim(frames(i), tx.sender, signatureHash).map(i -> _)).toMap

  /** Whether keys and messages are cut, so that the answer of a transaction with many of them still fits. */
  private val cut = operations.size + claims.size > LongFieldsShown
  private def field(b: ByteString): String =
    if cut && b.size > CutTo then s"${McpNodeReads.hex(b.take(CutTo))}... (${b.size} bytes)" else McpNodeReads.hex(b)

  private def keyText(k: FrameKey): String = k.address.fold(s"the key ${field(k.key)}")(a => s"the key of address $a")
  private def keyJson(k: FrameKey): JObject =
    ("key" -> Option.when(k.address.isEmpty)(field(k.key))) ~ ("keyAddress" -> k.address.map(_.toString))

  /** What the frame asks for, not that it got it: what code the sender had is not known here, so a success is not one
    * of the operation.
    */
  private def operationText(i: Int, o: Operation): String =
    s"asks for ${o.action.hyphened}" + (o match
      case d: Operation.SetDelegate =>
        d.refusal.fold(s", to run the code of ${d.to} and end the use of its key (EIP-7851)") { why =>
          s" to ${d.to}, which the default code refuses with a revert, changing nothing: $why" +
            // the one case in which the receipt tells
            (if ok(i) then ". The frame succeeded, so the sender had other code, and that ran" else "")
        }
      case Operation.SetKey(k) =>
        val verifier = FrameKey.verifierName(k.verifier).fold("")(n => s" ($n)")
        s", to make ${keyText(k)} under the verifier ${k.verifier}$verifier its only key"
      case v: Operation.Vouch =>
        if v.withdraws then
          s", to withdraw its vouch for the ecrecover input of hash ${field(v.key)} (value 0, EIP-8565)"
        else
          s", to give its vouch for the ecrecover input of hash ${field(v.key)}, of value ${field(v.value)} (EIP-8565)"
    )

  private def operationJson(o: Operation): JObject = ("name" -> o.action.hyphened) ~ (o match
    case d: Operation.SetDelegate => ("delegate" -> d.to.toString) ~ ("refusedBecause" -> d.refusal)
    case Operation.SetKey(k) =>
      ("verifier" -> k.verifier.toString) ~ ("verifierIs" -> FrameKey.verifierName(k.verifier)) ~ keyJson(k)
    case v: Operation.Vouch =>
      ("inputHash" -> field(v.key)) ~ ("value" -> field(v.value)) ~ ("withdraws" -> v.withdraws)
  )

  private def claimText(c: Claim): String =
    val what = if c.signsThis then "this transaction" else s"the message ${field(c.message)}"
    s"proves that ${keyText(c.key)} signed $what, by a proof of ${c.proofBytes} bytes"

  private def claimJson(c: Claim): JObject =
    keyJson(c.key) ~ ("signsThisTransaction" -> c.signsThis) ~
      ("message" -> Option.unless(c.signsThis)(field(c.message))) ~ ("messageBytes" -> c.message.size) ~
      ("proofBytes" -> c.proofBytes)

  private def status(i: Int): String = ended(i) match
    case None                       => "status unknown"
    case Some(FrameReceipt.Success) => if undone(i) then "success, then undone with its batch" else "success"
    case Some(FrameReceipt.Skipped) => "skipped"
    case Some(_)                    => "failed"

  /** Four bytes that may name a function: not the first of an operation's data, unless that has the length of a call.
    */
  private def selector(i: Int): Option[String] =
    val f = frames(i)
    Option.when(
      (f.mode == Frame.ModeSender || f.mode == Frame.ModeDefault) && f.data.size >= 4 &&
        (!operations.contains(i) || f.data.size % 32 == 4)
    )(McpNodeReads.hex(f.data.take(4)))

  private def line(i: Int): String =
    val f = frames(i)
    val target = f.resolvedTarget(tx.sender)
    val gas = result(i).fold(s"gas limit ${f.executionLimit}, state gas limit ${f.stateLimit}")(r =>
      s"gas ${r.executionGasUsed} of ${f.executionLimit}, state gas ${r.stateGasUsed} of ${f.stateLimit}"
    )
    val parts = List(
      Some(s"${modeName(f.mode)} to $target${named(f, target).fold("")(n => s" ($n)")}: ${status(i)}"),
      Some(gas),
      Option.when(f.value > 0)(s"value ${RpcReads.amount(deps, f.value)}"),
      Some(s"${f.data.size} bytes of data${selector(i).fold("")(s => s", selector $s")}"),
      operations.get(i).map(operationText(i, _)),
      claims.get(i).map(claimText),
      result(i).map(r => s"${r.logs.size} logs"),
      mayApprove(f).map(what => s"may approve $what"),
      Option.when(f.isAtomicBatch)("in one batch with the next"),
      Option.when(hasFailed(i))(
        reasons.get(i).fold("why is not known")(why => s"failed of: $why")
      )
    ).flatten
    s"\n    $i ${parts.mkString(", ")}"

  /** What a frame is for, where the protocol says so by its target or data. */
  private def named(f: Frame, target: Address): Option[String] =
    if action(f, tx.sender, rules).exists(_.action == TxAction.Deadline) then
      Some("the expiry verifier: the transaction has a deadline")
    else if target == tx.sender then Some("the sender itself")
    else FrameKey.verifierName(target)

  /** Who paid, and by which frame's approval, as far as the receipt and the flags tell. */
  private val approval: Option[String] = receipt.map { r =>
    val by = approvers match
      case Vector(i) => s", approved in frame $i"
      case Vector()  => ""
      case many      => s", approved in one of the frames ${many.mkString(", ")}"
    s"${r.payer}${if r.payer == tx.sender then " (the sender)" else ""}$by"
  }

  /** What a claim that signs the transaction is over, where one is shown. */
  private val signedHash: Option[String] =
    Option.when(claims.valuesIterator.exists(_.signsThis))(McpNodeReads.hex(signatureHash))

  /** What is left of a transaction with a frame that failed. */
  private val stayed: Option[String] = Option.when(undone.nonEmpty) {
    val list = undone.toVector.sorted
    val kept = frames.size - list.size
    s"nothing of frame${if list.sizeIs > 1 then "s" else ""} ${list.mkString(", ")}; " +
      s"what the other $kept did, the fee and the sender's nonce stay"
  }

  def text: String =
    val counts = receipt.fold("")(r =>
      List(FrameReceipt.Success -> "succeeded", FrameReceipt.Failure -> "failed", FrameReceipt.Skipped -> "skipped")
        .map((s, word) => r.frames.count(_.status == s) -> word)
        .collect { case (n, word) if n > 0 => s"$n $word" }
        .mkString(" (", ", ", ")")
    )
    s"\n  Frames: ${frames.size}, run in this order$counts${shown.map(line).mkString}" +
      signedHash.fold("")(h => s"\n  Signature Hash: $h") +
      approval.fold("")(a => s"\n  Payment: by $a") +
      stayed.fold("")(s => s"\n  What Stayed: $s")

  private def entry(i: Int): JObject =
    val f = frames(i)
    val target = f.resolvedTarget(tx.sender)
    ("index" -> i) ~
      ("mode" -> modeName(f.mode)) ~
      ("target" -> target.toString) ~
      ("targetIs" -> named(f, target)) ~
      ("status" -> ended(i).map {
        case FrameReceipt.Success => "success"
        case FrameReceipt.Skipped => "skipped"
        case _                    => "failed"
      }) ~
      ("effectsStayed" -> receipt.map(_ => !undone(i))) ~
      ("reason" -> reasons.get(i).filter(_ => hasFailed(i))) ~
      ("gasLimit" -> Exact.number(f.executionLimit)) ~
      ("gasUsed" -> result(i).map(r => Exact.number(r.executionGasUsed))) ~
      ("stateGasLimit" -> Exact.number(f.stateLimit)) ~
      ("stateGasUsed" -> result(i).map(r => Exact.number(r.stateGasUsed))) ~
      ("valueWei" -> Option.when(f.value > 0)(Exact.amount(f.value))) ~
      ("dataBytes" -> f.data.size) ~
      ("selector" -> selector(i)) ~
      ("operation" -> operations.get(i).map(operationJson)) ~
      ("claim" -> claims.get(i).map(claimJson)) ~
      ("logCount" -> result(i).map(_.logs.size)) ~
      ("mayApprove" -> mayApprove(f)) ~
      ("batchedWithNext" -> Option.when(f.isAtomicBatch)(true))

  def json: JObject = "frames" ->
    (("count" -> frames.size) ~
      ("signatureHash" -> signedHash) ~
      ("listed" -> shown.map(entry)) ~
      ("paymentApprovedInFrame" -> (approvers match
        case Vector(i) => Some(i)
        case _         => None
      )) ~
      ("undone" -> Option.when(receipt.isDefined)(undone.toVector.sorted)))

  private def failedLeft: String =
    val n = frames.indices.count(hasFailed) - shown.count(hasFailed)
    if n > 0 then s", of which $n failed" else ""

  def notes: List[String] = List(
    Option.when(shown.size < frames.size)(
      s"${frames.size - shown.size} more frames are not listed$failedLeft: access_list=true shows all of them"
    ),
    Option.when(operations.nonEmpty)(
      "Set-delegate, set-key and vouch (EIP-8141) are told by a frame's data, and hold where the sender had no code or " +
        "was a keyed account when the frame ran. Where it had other code, that code ran instead, and the frame's " +
        "success says nothing of the operation"
    ),
    Option.when(operations.valuesIterator.exists(_.action == TxAction.Vouch))(
      "A vouch lasts to the end of its transaction: to withdraw one takes back what was given earlier in it"
    ),
    signedHash.map(_ =>
      "A proof of this transaction is over its signature hash: all 40 bytes, or the first 32, which are the " +
        "transaction's hash"
    ),
    Option.when(cut)(
      s"Keys and messages are cut to their first $CutTo bytes, since more than $LongFieldsShown of the frames shown " +
        "have some: eth_getTransactionByHash gives them whole"
    ),
    Option.when(undone.nonEmpty)(
      "A frame that fails undoes itself alone, and one of an atomic batch the whole batch. The status 'failed' of a " +
        "frame transaction means that at least one frame did not succeed, not that nothing happened"
    ),
    Option.when(receipt.isDefined && approvers.nonEmpty)(
      "The approving frame is told by the frames' flags and targets: the receipt names the payer alone"
    )
  ).flatten

private[mcp] object McpFrames:
  /** The first frames, shown unasked, and how many of the later ones that did not succeed. */
  val FramesShown: Int = 16
  val MoreFailedShown: Int = 16

  def modeName(mode: Long): String = mode match
    case Frame.ModeDefault => "DEFAULT"
    case Frame.ModeVerify  => "VERIFY"
    case Frame.ModeSender  => "SENDER"
    case Frame.ModeProof   => "PROOF"
    case other             => s"mode ${Frame.unsigned(other)}"

  /** What `f` asks of the protocol: the one place that tells it, for the frame's line and for `find_transactions`. */
  def action(f: Frame, sender: Address, rules: EvmConfig): Option[TxAction.Asked] =
    if FrameTransaction.isExpiryVerifierFrame(f) then Some(TxAction.Asked(TxAction.Deadline))
    else operation(f, sender, rules).map(_.asked)

  /** `6 frames (2 VERIFY, 4 SENDER)`. */
  def summary(tx: FrameTransaction): String =
    val modes = tx.frames.map(f => modeName(f.mode))
    val counts = modes.distinct.map(m => s"${modes.count(_ == m)} $m")
    s"${tx.frames.size} frames${if counts.isEmpty then "" else counts.mkString(" (", ", ", ")")}"

  /** The indices of each atomic batch: frames with the flag, to the first one without. A frame of none is alone. */
  private[mcp] def batches(frames: Vector[Frame]): Vector[Vector[Int]] =
    frames.indices.foldLeft(Vector.empty[Vector[Int]]) { (done, i) =>
      if i > 0 && frames(i - 1).isAtomicBatch then done.init :+ (done.last :+ i) else done :+ Vector(i)
    }

  private def mayApprove(f: Frame): Option[String] = f.approveScope match
    case Frame.ApprovePayment             => Some("payment")
    case Frame.ApproveExecution           => Some("execution")
    case Frame.ApproveExecutionAndPayment => Some("execution and payment")
    case _                                => None

  /** The operations and claims whose keys and messages are shown whole, and what is shown of each where there are more.
    */
  val LongFieldsShown: Int = 16
  val CutTo: Int = 8

  /** What a frame from the sender to itself asks of the protocol's default code (EIP-8141 "Default code"). */
  enum Operation(val action: TxAction):
    case SetDelegate(to: Address) extends Operation(TxAction.SetDelegate)
    case SetKey(key: FrameKey) extends Operation(TxAction.SetKey)

    /** `key` is the hash of the ecrecover input the vouch is for (EIP-8565). */
    case Vouch(key: ByteString, value: ByteString) extends Operation(TxAction.Vouch)

    /** What the name leaves open, for the line of a transaction. */
    def asked: TxAction.Asked = TxAction.Asked(
      action,
      this match
        case d: SetDelegate => d.refusal.map(_ => s"to ${d.to}, which the default code refuses")
        case _: SetKey      => None
        case v: Vouch       => Some(if v.withdraws then "to withdraw one" else "to give one")
    )

  extension (d: Operation.SetDelegate)
    /** Why [[FrameDefaultCode]] reverts such a frame whoever signed, before anything is charged or written. */
    def refusal: Option[String] =
      if d.to == Address(0) then Some("the zero address is no delegate")
      else if d.to == FrameDefaultCode.DefaultAccount then
        Some("it is the default account, which only set-key gives an account")
      else None

  extension (v: Operation.Vouch)
    /** A value of 0 is no vouch: `ecrecover` asks for one that is not 0. */
    def withdraws: Boolean = v.value.forall(_ == 0)

  /** The operation `f` asks for, by the rules of [[FrameDefaultCode]]; none where its data does not have the length of
    * it, with which it only reverts. What code the sender had then is not known here.
    */
  def operation(f: Frame, sender: Address, rules: EvmConfig): Option[Operation] =
    val data = f.data
    val header = 1 + Address.Length
    if f.mode != Frame.ModeSender || f.resolvedTarget(sender) != sender then None
    else
      FrameDefaultCode.senderOperation(rules, data).flatMap {
        case FrameDefaultCode.Operation.SetDelegate =>
          Option.when(data.size == FrameDefaultCode.SetDelegateDataLength)(Operation.SetDelegate(Address(data.drop(1))))
        case FrameDefaultCode.Operation.SetKey =>
          Option.when(FrameKey.isKeyLength(data.size - header))(
            Operation.SetKey(FrameKey(Address(data.slice(1, header)), data.drop(header)))
          )
        case FrameDefaultCode.Operation.Vouch =>
          Option.when(data.size == FrameDefaultCode.VouchDataLength)(
            Operation.Vouch(data.slice(1, 33), data.drop(33))
          )
        case FrameDefaultCode.Operation.Verify => None
      }

  /** What a PROOF frame proves: that `key` signed `message`. */
  final case class Claim(key: FrameKey, message: ByteString, signsThis: Boolean, proofBytes: Int)

  def claim(f: Frame, sender: Address, signatureHash: => ByteString): Option[Claim] =
    if !f.isProof then None
    else
      FrameTransaction.resolveClaim(f.data, signatureHash).map { resolved =>
        val keyEnd = FrameTransaction.ClaimLengthsSize + (resolved(0) & 0xff)
        val message = resolved.drop(keyEnd)
        Claim(
          FrameKey(f.resolvedTarget(sender), resolved.slice(FrameTransaction.ClaimLengthsSize, keyEnd)),
          message,
          // the zeros that stand for it were replaced
          signsThis = message != f.data.slice(keyEnd, resolved.size),
          proofBytes = f.data.size - resolved.size
        )
      }
