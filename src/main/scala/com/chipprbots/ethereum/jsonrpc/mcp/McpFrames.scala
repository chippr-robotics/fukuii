package com.chipprbots.ethereum.jsonrpc.mcp

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameReceipt
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.FrameTxReceipt
import com.chipprbots.ethereum.jsonrpc.McpDependencies

/** The frames of a transaction of type 6 (EIP-8141) as the tools show them, in order (B-1302).
  *
  * @param receipt
  *   what each did and who paid; none where this node does not hold it
  * @param reasons
  *   why frames failed, by index, already fit to show: found by running the transaction again
  */
final private[mcp] case class McpFrames(
    tx: FrameTransaction,
    receipt: Option[FrameTxReceipt],
    reasons: Map[Int, String],
    asked: Boolean,
    deps: McpDependencies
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

  private def status(i: Int): String = ended(i) match
    case None                       => "status unknown"
    case Some(FrameReceipt.Success) => if undone(i) then "success, then undone with its batch" else "success"
    case Some(FrameReceipt.Skipped) => "skipped"
    case Some(_)                    => "failed"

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
      Some(s"${f.data.size} bytes of data${selector(f).fold("")(s => s", selector $s")}"),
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
    val known =
      if McpFrames.action(f, tx.sender).contains(TxAction.Deadline) then
        Some("the expiry verifier: the transaction has a deadline")
      else if target == FrameTransaction.Secp256k1Verifier then Some("the secp256k1 verifier")
      else if target == FrameTransaction.LeanSphincsVerifier then Some("the leanSPHINCS verifier")
      else if McpFrames.action(f, tx.sender).contains(TxAction.SetDelegate) then
        Some(
          s"the sender itself: where it had no code, this delegates it to ${Address(f.data.drop(4))} and ends its " +
            "key's use (EIP-7851)"
        )
      else if target == tx.sender then Some("the sender itself")
      else None
    known

  /** Who paid, and by which frame's approval, as far as the receipt and the flags tell. */
  private val approval: Option[String] = receipt.map { r =>
    val by = approvers match
      case Vector(i) => s", approved in frame $i"
      case Vector()  => ""
      case many      => s", approved in one of the frames ${many.mkString(", ")}"
    s"${r.payer}${if r.payer == tx.sender then " (the sender)" else ""}$by"
  }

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
      ("selector" -> selector(f)) ~
      ("logCount" -> result(i).map(_.logs.size)) ~
      ("mayApprove" -> mayApprove(f)) ~
      ("batchedWithNext" -> Option.when(f.isAtomicBatch)(true))

  def json: JObject = "frames" ->
    (("count" -> frames.size) ~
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
  def action(f: Frame, sender: Address): Option[TxAction] =
    if FrameTransaction.isExpiryVerifierFrame(f) then Some(TxAction.Deadline)
    else if f.mode == Frame.ModeSender && f.resolvedTarget(sender) == sender &&
      f.data.startsWith(FrameTransaction.SetDelegateSelector) &&
      f.data.size == FrameTransaction.SetDelegateDataLength
    then Some(TxAction.SetDelegate)
    else None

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

  private def selector(f: Frame): Option[String] =
    Option.when((f.mode == Frame.ModeSender || f.mode == Frame.ModeDefault) && f.data.size >= 4)(
      McpNodeReads.hex(f.data.take(4))
    )
