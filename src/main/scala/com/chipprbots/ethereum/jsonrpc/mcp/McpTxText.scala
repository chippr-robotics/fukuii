package com.chipprbots.ethereum.jsonrpc.mcp

import org.apache.pekko.util.ByteString

import cats.effect.IO

import scala.annotation.tailrec
import scala.concurrent.duration.*

import org.json4s.JsonAST.JObject
import org.json4s.JsonDSL.*
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.domain.AccessListItem
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.FrameReceipt
import com.chipprbots.ethereum.domain.SetCodeAuthorization
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.jsonrpc.TxFailure
import com.chipprbots.ethereum.ledger.AuthorizationReplay

/** How the tools write a mined transaction (B-1279): its line in a block, its lists, and why it failed. */
private[mcp] object McpTxText:

  private val log = LoggerFactory.getLogger("com.chipprbots.ethereum.jsonrpc.mcp.McpTxText")

  /** What the answer shows unasked: the selector and four arguments of the input, and so many entries of a list. */
  private val InputShown = 132
  private val EntriesShown = 5

  /** What it shows on request, at most. */
  val MaxInput: Int = 8192
  val MaxLines: Int = 200
  val MaxAuthorizations: Int = 30

  /** One line of a block's transactions. */
  def line(t: McpNodeReads.TxView, deps: McpDependencies): String =
    val to = t.frames.fold(recipient(t))(f => s"runs ${McpFrames.summary(f)}")
    val used = t.gasUsed.fold("gas unknown")(g => s"$g gas")
    val fee = t.payment.fee.fold("fee unknown")(f => s"fee ${RpcReads.amount(deps, f)}")
    s"${t.index} ${McpNodeReads.hex(t.hash)}: from ${t.from.fold("unknown")(_.toString)} $to, " +
      s"type ${t.payment.kind}, ${status(t)}, $used, $fee${sponsor(t).fold("")(a => s", paid by $a")}"

  /** Who paid the fee, where that is known and is not the sender. Only a frame transaction can have such a payer. */
  def sponsor(t: McpNodeReads.TxView): Option[Address] = t.payment.payer.filterNot(t.from.contains)

  /** What a list means that names no payer in most lines; none for a list without frame transactions. */
  def payersNote(listed: Seq[McpNodeReads.TxView]): Option[String] =
    Option.when(listed.exists(_.frames.isDefined)) {
      val others = if listed.exists(sponsor(_).isDefined) then "Every other fee" else "Every fee"
      val unknown =
        if listed.exists(t => t.frames.isDefined && t.payment.payer.isEmpty) then
          ", but who paid for a frame transaction whose fee is unknown is not known"
        else ""
      s"$others listed was paid by the transaction's sender$unknown"
    }

  private def recipient(t: McpNodeReads.TxView): String = t.created match
    case Some(a) if t.creates => s"creates $a"
    case _                    => s"to ${t.to.fold(if t.creates then "a new contract" else "none")(_.toString)}"

  /** [[line]], with exact values. */
  def lineJson(t: McpNodeReads.TxView): JObject =
    ("index" -> t.index) ~
      ("hash" -> McpNodeReads.hex(t.hash)) ~
      ("from" -> t.from.map(_.toString)) ~
      ("to" -> t.to.map(_.toString)) ~
      ("creates" -> t.created.filter(_ => t.creates).map(_.toString)) ~
      ("frameCount" -> t.frames.map(_.frames.size)) ~
      ("status" -> statusName(t)) ~
      endedJson(t) ~
      ("gasUsed" -> t.gasUsed.map(Exact.number)) ~
      ("feeWei" -> t.payment.fee.map(Exact.amount)) ~
      ("feePayer" -> t.payment.payer.map(_.toString))

  def statusName(t: McpNodeReads.TxView): String = t.succeeded match
    case Some(true)                  => "success"
    case Some(false)                 => "failed"
    case None if t.gasUsed.isDefined => "not_recorded"
    case None                        => "unknown"

  /** A mined transaction with exact values, but for its input, its lists and its logs. */
  def json(t: McpNodeReads.TxView, failure: Option[Failure], deps: McpDependencies): JObject =
    val p = t.payment
    ("state" -> "mined") ~
      ("hash" -> McpNodeReads.hex(t.hash)) ~
      ("at" -> (BlockJson.at(t.header) ~ ("time" -> BlockJson.time(t.header)))) ~
      ("index" -> t.index) ~
      ("type" -> p.kind) ~
      ("status" -> statusName(t)) ~
      endedJson(t) ~
      ("failure" -> failure.map(_.json)) ~
      ("from" -> t.from.map(_.toString)) ~
      ("to" -> t.to.map(_.toString)) ~
      ("createdContract" -> t.created.filterNot(_ => t.succeeded.contains(false)).map(_.toString)) ~
      ("valueWei" -> Exact.amount(t.value)) ~
      ("value" -> Option.when(t.value > 0)(RpcReads.amount(deps, t.value))) ~
      ("nonce" -> Exact.number(t.nonce)) ~
      ("gasLimit" -> Exact.number(t.gasLimit)) ~
      ("intrinsicGas" -> t.intrinsicGas.map(Exact.number)) ~
      ("gasUsed" -> t.gasUsed.map(Exact.number)) ~
      ("effectiveGasPriceWei" -> Exact.amount(p.price)) ~
      ("maxFeePerGasWei" -> p.maxFee.map(Exact.amount)) ~
      ("maxPriorityFeePerGasWei" -> p.maxTip.map(Exact.amount)) ~
      ("maxTotalFeeWei" -> p.maxTotal.map(Exact.amount)) ~
      ("blobs" -> Option.when(p.blobs > 0)(p.blobs)) ~
      ("blobGasPriceWei" -> p.blobPrice.map(Exact.amount)) ~
      ("feeWei" -> p.fee.map(Exact.amount)) ~
      ("fee" -> p.fee.map(RpcReads.amount(deps, _))) ~
      ("feePayer" -> p.payer.map(_.toString)) ~
      McpTxFees.parts(t, deps).json ~
      McpTxFees.floor(t, deps).json

  /** What an answer shows of the input: its beginning, or [[MaxInput]] bytes from `from` on where it is `asked` for. */
  final case class Input(t: McpNodeReads.TxView, asked: Boolean, from: Int):
    private val shown = t.input.slice(from, from.min(t.inputBytes) + (if asked then MaxInput else InputShown))
    private val next = from + shown.size
    private val more = next < t.inputBytes

    def text: String =
      val at = if from > 0 then s"from byte $from: " else ""
      if t.inputBytes == 0 then "0 bytes" else s"${t.inputBytes} bytes, $at${McpNodeReads.hex(shown)}"

    def json: JObject =
      ("inputBytes" -> t.inputBytes) ~
        ("input" -> Option.when(shown.nonEmpty)(McpNodeReads.hex(shown))) ~
        ("inputOffset" -> Option.when(from > 0)(from)) ~
        ("nextInputOffset" -> Option.when(asked && more)(next))

    def note: Option[String] =
      if from > 0 && shown.isEmpty then Some(s"The input has no byte $from")
      else if !more then None
      else if asked then
        Some(
          s"The input is cut after byte ${next - 1} of ${t.inputBytes}: call again with input_offset=$next for the next"
        )
      else Some(s"The input is cut to its first $InputShown bytes: input=true shows more")

  /** What an answer shows of the access list and of the EIP-7702 authorizations: a few entries, or most where `asked`.
    */
  final case class Lists(
      t: McpNodeReads.TxView,
      asked: Boolean,
      deps: McpDependencies,
      outcomes: Option[Either[String, Vector[AuthorizationReplay.Seen]]] = None
  ):
    private val keyCount = t.accessList.map(_.storageKeys.size).sum

    /** The entries shown, each with the keys shown. An entry counts as one, and so does each key. */
    private val entries: List[(AccessListItem, List[String])] =
      if !asked then t.accessList.take(EntriesShown).map(_ -> Nil)
      else
        @tailrec def go(
            left: Int,
            rest: List[AccessListItem],
            done: List[(AccessListItem, List[String])]
        ): List[(AccessListItem, List[String])] = rest match
          case e :: more if left > 0 =>
            val keys = e.storageKeys.take(left - 1).map(k => f"0x${k.value.bigInteger}%064x")
            go(left - 1 - keys.size, more, (e, keys) :: done)
          case _ => done.reverse
        go(MaxLines, t.accessList, Nil)
    private val left = t.accessList.size - entries.size
    private val keysLeft = if asked then keyCount - entries.map(_._2.size).sum else 0

    private val signed = t.authorizations
      .take(if asked then MaxAuthorizations else EntriesShown)
      .map(a => a -> deps.rpc.authority(a).map(_.toString))
    private val seen: Vector[AuthorizationReplay.Seen] = outcomes.flatMap(_.toOption).getOrElse(Vector.empty)
    // what each did, as far as it is known, beside it
    private val did = signed.zipWithIndex.map((_, i) => seen.lift(i))
    private val applied = seen.count(_.stands)
    private val signedLeft = t.authorizations.size - signed.size

    def text: String =
      val access =
        if t.accessList.isEmpty then ""
        else
          s"\n  Access List: ${t.accessList.size} entries, $keyCount keys" + entries.map { (e, keys) =>
            s"\n    ${e.address}: ${e.storageKeys.size} keys${keys.map(k => s"\n      $k").mkString}"
          }.mkString
      val authorizations =
        if t.authorizations.isEmpty then ""
        else
          val how = if seen.isEmpty then "" else s", $applied applied"
          s"\n  Authorizations: ${t.authorizations.size}$how" + signed
            .zip(did)
            .map { case ((a, signer), outcome) =>
              val chain = if a.chainId == 0 then "any chain" else s"chain ${a.chainId}"
              val what =
                if a.address == Address(0) then "runs no other's code any more" else s"runs the code of ${a.address}"
              s"\n    ${signer.getOrElse("a signer that does not count")} $what " +
                s"(nonce ${a.nonce}, $chain)${outcome.fold("")(o => s": ${told(o, a)}")}"
            }
            .mkString
      access + authorizations

    def json: JObject =
      ("accessList" -> Option.when(t.accessList.nonEmpty)(
        ("entryCount" -> t.accessList.size) ~
          ("keyCount" -> keyCount) ~
          ("entries" -> entries.map((e, keys) =>
            ("address" -> e.address.toString) ~ ("keyCount" -> e.storageKeys.size) ~
              ("keys" -> Some(keys).filter(_.nonEmpty))
          ))
      )) ~
        ("authorizations" -> Option.when(t.authorizations.nonEmpty)(
          ("count" -> t.authorizations.size) ~
            ("appliedCount" -> Option.when(seen.nonEmpty)(applied)) ~
            ("entries" -> signed.zip(did).map { case ((a, signer), outcome) =>
              ("signer" -> signer) ~
                ("runsCodeOf" -> a.address.toString) ~
                ("nonce" -> Exact.number(a.nonce)) ~
                ("chainId" -> Exact.number(a.chainId)) ~
                ("applied" -> outcome.map(_.stands)) ~
                ("whyNot" -> outcome.filterNot(_.stands).map(whyNot(_, a)))
            })
        ))

    def notes: List[String] =
      val rest = List(
        Option.when(left > 0)(s"$left more entries of the access list"),
        Option.when(keysLeft > 0)(s"$keysLeft more of its keys"),
        Option.when(!asked && keyCount > 0)("the access list's keys"),
        Option.when(signedLeft > 0)(s"$signedLeft more authorizations")
      ).flatten
      val how =
        if asked then "eth_getTransactionByHash has them all"
        else s"access_list=true shows up to $MaxLines entries and keys, and $MaxAuthorizations authorizations"
      List(
        Option.when(rest.nonEmpty)(s"Left out: ${rest.mkString(", ")}. $how"),
        Option.when(signed.exists(_._2.isEmpty))(
          "An authorization without a signer has a signature, a chain or a nonce that does not count, and does nothing"
        ),
        Option.when(signed.exists(_._1.chainId == 0))("An authorization of chain 0 holds on any chain"),
        outcomes
          .filter(_ => t.authorizations.nonEmpty)
          .map(
            _.fold(
              why => s"Whether each authorization applied is not known, since $why",
              _ =>
                "Whether an authorization applied was found by running the transaction again on the state it ran on. " +
                  "One that applied stays, also where the transaction failed after it"
            )
          )
      ).flatten

  private def told(o: AuthorizationReplay.Seen, a: SetCodeAuthorization): String =
    if o.stands then "applied" else s"not applied, ${whyNot(o, a)}"

  /** Why an authorization that did not apply did not, in the order the rules are asked (EIP-7702, EIP-7851). */
  private def whyNot(o: AuthorizationReplay.Seen, a: SetCodeAuthorization): String =
    if o.accepted then "the gas ran out before the transaction's first call, which undid it"
    else if o.authority.isEmpty then "no valid signer"
    else if SetCodeTransaction.isEcdsaDisabledDelegation(o.code) then "the signer's key was disabled (EIP-7851)"
    else if o.code.nonEmpty && !SetCodeTransaction.isDelegation(o.code) then "the signer has code of its own"
    else if o.nonce != a.nonce then s"the signer's nonce was ${o.nonce}"
    else "the rules of its block refused it"

  /** What the authorizations did, or why that is not known; None for a transaction without any. `left` is what the
    * lookup of its failure left of the time both have.
    */
  def authorizations(
      t: McpNodeReads.TxView,
      deps: McpDependencies,
      left: FiniteDuration
  ): IO[Option[Either[String, Vector[AuthorizationReplay.Seen]]]] =
    if t.authorizations.isEmpty then IO.none
    else if left <= Duration.Zero then IO.pure(Some(Left(TxFailure.GaveUp)))
    else
      deps.rpc
        .authorizationsOf(t.hash, left.min(McpRpc.AuthorizationsDeadline))
        .handleErrorWith(e =>
          IO(log.warn("Replay of the authorizations of {} for get_transaction failed", McpNodeReads.hex(t.hash), e))
            .as(Left(JsonRpcError.LogicError("running it again failed, see mcp_recent_logs")))
        )
        .map(r => Some(r.left.map(refused)))

  /** Why a transaction could not be run again. */
  private def refused(e: JsonRpcError): String =
    if e.message.startsWith(JsonRpcError.NodeNotFound.message) then "this node no longer holds the state it ran on"
    else McpStratumTools.clean(e.message, 200)

  def status(t: McpNodeReads.TxView): String = t.succeeded match
    case Some(true)                  => "success"
    case Some(false)                 => s"failed${ended(t).fold("")(e => s" (${e.text})")}"
    case None if t.gasUsed.isDefined => "status not recorded"
    case None                        => "status unknown"

  /** How many of its frames did not succeed, of a frame transaction with one such: it counts as failed as a whole. */
  final private case class Ended(failed: Int, skipped: Int, all: Int):
    def text: String = s"$failed of $all frames failed${if skipped > 0 then s", $skipped skipped" else ""}"

  private def ended(t: McpNodeReads.TxView): Option[Ended] =
    t.frameReceipt
      .map(r =>
        Ended(
          r.frames.count(_.status == FrameReceipt.Failure),
          r.frames.count(_.status == FrameReceipt.Skipped),
          r.frames.size
        )
      )
      .filter(e => e.failed + e.skipped > 0)

  private def endedJson(t: McpNodeReads.TxView): JObject =
    ("framesFailed" -> ended(t).map(_.failed)) ~ ("framesSkipped" -> ended(t).map(_.skipped).filter(_ > 0))

  /** Why there is no status. */
  def statusNote(t: McpNodeReads.TxView): Option[String] = t.succeeded match
    case Some(_) => None
    case None if t.gasUsed.isDefined =>
      Some("A status that is not recorded is of a block before EIP-658, whose receipts do not say it")
    case None => Some("An unknown status, gas or fee means that this node does not hold the receipt")

  /** Why a transaction failed, in both forms. */
  final case class Failure(text: String, json: JObject, notes: List[String], frames: Map[Int, String] = Map.empty)

  /** The characters of a frame's reason that its line shows, and those that the reasons of all frames share. */
  private val FrameReason = 300
  private val FrameReasons = 6000

  /** Why each frame failed, shortened so that a transaction of many such frames still fits an answer. */
  private def frameReasons(frames: Vector[(Int, String)]): Map[Int, String] =
    val room = FrameReason.min(FrameReasons / frames.size.max(1))
    frames.map { (i, why) =>
      val told = words(why)
      i -> s"\"${if told.length > room then told.take(room) + "..." else told}\""
    }.toMap

  /** Found by running it again, or why that could not be done. */
  def failure(t: McpNodeReads.TxView, deps: McpDependencies): IO[Failure] =
    deps.rpc
      .failureOf(t.hash)
      .handleErrorWith(e =>
        IO(log.warn("Replay of the failed transaction {} for get_transaction failed", McpNodeReads.hex(t.hash), e))
          .as(Left(JsonRpcError.LogicError("running it again failed, see mcp_recent_logs")))
      )
      .map {
        case Right(f) =>
          val why = cause(f, t, deps)
          Failure(
            s"\n  Failure: $why${inner(f)}",
            ("known" -> true) ~
              ("kind" -> f.kind.toString) ~
              ("cause" -> why) ~
              ("innerCall" -> f.inner.map(c =>
                ("opCode" -> c.opCode) ~
                  ("to" -> c.to.toString) ~
                  ("depth" -> c.depth) ~
                  ("gas" -> Exact.number(c.gas)) ~
                  ("error" -> innerError(c)) ~
                  ("isTheCause" -> f.passedOn)
              )),
            List(
              Some("The cause was found by running the transaction again on the state it ran on"),
              Option.when(f.inner.isDefined && !f.passedOn)(
                "The call inside it failed too, which need not be why the transaction did"
              ),
              Option.when(f.reason.isDefined || f.frames.nonEmpty || f.inner.exists(_.reason.isDefined))(
                s"What a contract reverted with is its own words: ${OtherParties.Data}"
              )
            ).flatten,
            frameReasons(f.frames)
          )
        case Left(e) =>
          val why = refused(e)
          val likely = guess(t) + (if spent(t) then gasLeft(t, deps) else "")
          Failure(
            s"\n  Failure: not known, since $why. $likely",
            ("known" -> false) ~ ("why" -> why) ~ ("likely" -> likely),
            Nil
          )
      }

  private def cause(f: TxFailure, t: McpNodeReads.TxView, deps: McpDependencies): String = f.kind match
    case TxFailure.Kind.OutOfGas =>
      val precompile =
        if !f.toPrecompile then ""
        else " No code ran: its recipient is a precompiled contract, and what was left did not pay for this input."
      s"${McpStratumTools.clean(f.error)}.${gasLeft(t, deps)}$precompile"
    case TxFailure.Kind.Reverted => s"the contract reverted${reverted(f.reason, f.returned)}"
    case TxFailure.Kind.Precompile =>
      s"its recipient, a precompiled contract, refused the input: ${McpStratumTools.clean(f.error)}"
    case TxFailure.Kind.Collision =>
      s"${McpStratumTools.clean(f.error)} (it has code or a nonce), so the init code was not run"
    case TxFailure.Kind.Invalid => s"an invalid operation: ${McpStratumTools.clean(f.error)}"
    case TxFailure.Kind.Frames  =>
      // the replay names a skipped frame beside those that failed: it is no cause
      val skipped = t.frameReceipt.fold(Set.empty[Int])(r =>
        r.frames.indices.filter(i => r.frames(i).status == FrameReceipt.Skipped).toSet
      )
      f.frames
        .map(_._1)
        .filterNot(skipped)
        .mkString(
          "of its frames these failed: ",
          ", ",
          s". Why is told at each (the contract's words: ${OtherParties.Data})"
        )

  private def reverted(reason: Option[String], returned: ByteString): String = reason match
    case Some(text)               => s" with the reason ${quoted(text)}"
    case None if returned.isEmpty => " without a reason"
    case None =>
      s" with an error of its own, selector ${McpNodeReads.hex(returned.take(4))}, data ${McpNodeReads.hex(returned)}" +
        (if returned.size == TxFailure.MaxReturned then "..." else "")

  private def inner(f: TxFailure): String = f.inner.fold("") { c =>
    val how =
      if f.passedOn then "It Passed On What This Call Reverted With"
      else "A Call Inside It Failed Too, Which Need Not Be Why"
    s"\n  $how: ${c.opCode} to ${c.to}, at depth ${c.depth} with ${c.gas} gas: ${innerError(c)}"
  }

  private def innerError(c: TxFailure.Call): String =
    c.reason.fold(McpStratumTools.clean(c.error, 200))(r => s"reverted with the reason ${quoted(r)}")

  /** A contract's own words: a line of their own cannot be made of them, and the reader is told whose they are. */
  private def quoted(text: String): String = s"\"${words(text)}\" (the contract's words: ${OtherParties.Data})"

  private def words(text: String): String =
    OtherParties.unquoted(LogText.clean(McpStratumTools.clean(text, LogText.MaxChars)))

  private def spent(t: McpNodeReads.TxView): Boolean = t.payment.maxTotal.isEmpty && t.gasUsed.contains(t.gasLimit)

  /** What the transaction had to run with, which needs no replay: with little or nothing left that is the answer. */
  private def gasLeft(t: McpNodeReads.TxView, deps: McpDependencies): String = t.intrinsicGas.fold("") { i =>
    val taken = s" Of its gas limit ${t.gasLimit}, $i was the intrinsic gas"
    // from Amsterdam more is charged before the first instruction (EIP-2780, EIP-8037)
    if deps.blockchainConfig.isAmsterdamTimestamp(t.header.unixTimestamp) then
      s"$taken; charges for its authorizations, for new state and for a delegated recipient come out of the rest."
    else s"$taken, which left ${(t.gasLimit - i).max(0)} to run with."
  }

  /** What the receipt alone tells of a failure: how much gas it used. */
  private def guess(t: McpNodeReads.TxView): String =
    if t.payment.maxTotal.isDefined then "At least one of its frames did not succeed: see its frames"
    else if spent(t) then "It used its whole gas limit, so it ran out of gas or came to an invalid operation."
    else "It had gas left over, so most likely the contract reverted. call_contract may show why, at the block before"
