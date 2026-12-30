package com.chipprbots.scalanet.discovery.ethereum.v5

import java.util.concurrent.atomic.LongAdder

/** Why the responder dropped a discv5 packet. `label` names the reason in logs and metrics. */
enum DropReason(val label: String):
  /** Over the limit for new challenges. */
  case ChallengeLimit extends DropReason("challenge-limit")

  /** Over the limit for handshakes. */
  case HandshakeLimit extends DropReason("handshake-limit")

  /** Over the limit for requests within a session. */
  case RequestLimit extends DropReason("request-limit")

  /** A handshake without an open challenge: never sent, answered already, or too late. */
  case NoChallenge extends DropReason("no-challenge")

  /** A handshake with no record of the node, or one that is too large, not signed by its key, or of another node. */
  case Record extends DropReason("record")

  /** A handshake whose id signature is not by the key in the node's record. */
  case Signature extends DropReason("signature")

  /** A handshake whose message cannot be decrypted with the agreed keys. */
  case Undecryptable extends DropReason("undecryptable")

  /** A challenge that answers no request of ours: made up, too late, a second one, or not from the node we asked. */
  case UnexpectedChallenge extends DropReason("unexpected-challenge")

  /** An answer to no request of ours that is still open, or more packets of one than we take. */
  case UnexpectedAnswer extends DropReason("unexpected-answer")

  /** A discv5 header followed by something that does not parse. */
  case Malformed extends DropReason("malformed")

/** What the discv5 responder did, counted since it was built. Safe to use from several threads. */
final class Discv5Counters:
  private val drops = DropReason.values.map(_ => new LongAdder)
  private val sent = new LongAdder
  private val finished = new LongAdder

  private[v5] def recordDrop(reason: DropReason): Unit = drops(reason.ordinal).increment()
  private[v5] def recordChallenge(): Unit = sent.increment()
  private[v5] def recordHandshake(): Unit = finished.increment()

  def dropped(reason: DropReason): Long = drops(reason.ordinal).sum()

  /** Challenges sent, repeats included. */
  def challengesSent: Long = sent.sum()

  /** Handshakes that ended in a session. */
  def handshakesFinished: Long = finished.sum()
