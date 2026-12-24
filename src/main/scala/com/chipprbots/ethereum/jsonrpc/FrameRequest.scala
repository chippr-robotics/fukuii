package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.ledger.FrameGasEstimator
import com.chipprbots.ethereum.vm.ProtocolVerifiers
import com.chipprbots.ethereum.vm.ProtocolVerifiers.Verifier

/** One frame of a transaction request (execution-apis PR-907 @ a268a205 `FrameRequest`, spec 039): "Omitted flags and
  * value default to zero, target to the transaction sender, and data to empty bytes. Explicit zero limits remain zero",
  * and an omitted gas limit is the node's to find. `mode` and `flags` hold a uint64's bits, as [[Frame]]'s do.
  */
final case class FrameRequest(
    mode: Long,
    flags: Long = 0,
    target: Option[Address] = None,
    executionGas: Option[BigInt] = None,
    stateGas: Option[BigInt] = None,
    value: BigInt = 0,
    data: ByteString = ByteString.empty
):
  import FrameRequest.*

  def isProof: Boolean = mode == Frame.ModeProof

  /** Limits a frame may not have are not omitted but zero: no state gas in a proof or an expiry verifier frame. */
  def omitted: FrameGasEstimator.Omitted =
    val stateless = isProof || FrameTransaction.isExpiryVerifierFrame(toFrame)
    FrameGasEstimator.Omitted(executionGas.isEmpty, stateGas.isEmpty && !stateless)

  /** The frame as it stands, an omitted limit 0. */
  def toFrame: Frame =
    Frame(mode, flags, target, executionGas.getOrElse(0), stateGas.getOrElse(0), value, data)

  /** What the proof of this proof frame is, for a transaction from `sender`; an error for data that no verifier takes.
    *
    * A protocol verifier's claim and proof have one length each, so its data is the claim alone (the proof is awaited)
    * or both. "A contract verifier proof that is not yet known may be carried as zero bytes of its final length."
    */
  def proof(sender: Address): Either[String, Proof] =
    FrameTransaction.claimLengthOrError(data).flatMap { end =>
      ProtocolVerifiers.forAddress(target.getOrElse(sender)) match
        case None =>
          val carried = data.drop(end)
          Right(
            if carried.isEmpty then Proof.Empty else if carried.forall(_ == 0) then Proof.Awaited(0) else Proof.Present
          )
        case Some(verifier) =>
          val (keyAndMsg, inputSize) = verifier match
            case Verifier.Secp256k1   => (32, ProtocolVerifiers.Secp256k1InputSize)
            case Verifier.LeanSphincs => (40, ProtocolVerifiers.LeanSphincsInputSize)
          if data(0) != keyAndMsg || data(1) != keyAndMsg then
            Left(s"the verifier takes a claim of a $keyAndMsg-byte key and a $keyAndMsg-byte msg")
          else if data.length == end then Right(Proof.Awaited(inputSize - end))
          else if data.length == inputSize then Right(Proof.Present)
          else Left(s"the proof is ${data.length - end} bytes, not ${inputSize - end}")
    }

object FrameRequest:

  enum Proof:
    /** Not made yet: `missing` bytes are to come. */
    case Awaited(missing: Int)

    /** None, and none to come: a contract verifier that decides on the claim alone. */
    case Empty

    /** Made, over a signature hash that every field of the transaction goes into. */
    case Present
