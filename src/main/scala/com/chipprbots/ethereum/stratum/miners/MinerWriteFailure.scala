package com.chipprbots.ethereum.stratum.miners

/** Why a write to a managed miner did not do all that was asked (B-1288).
  *
  * @param kind
  *   what it leaves behind, for a program: never read from `message`, which holds the miner's own words
  * @param message
  *   what an operator is told
  */
final case class MinerWriteFailure(kind: MinerWriteFailure.Kind, message: String):
  private[miners] def of(name: String): MinerWriteFailure = copy(message = s"$name: $message")

object MinerWriteFailure:
  enum Kind:
    /** No miner has that name. */
    case NotManaged

    /** The miner has not answered a poll yet. Nothing was sent. */
    case NotPolled

    /** Another write to it runs. Nothing was sent. */
    case InFlight

    /** The miner, or the poll that held it, was not done in time, or it could not be reached. Nothing was sent. */
    case OutOfTime

    /** Refused here, for another reason. Nothing was sent. */
    case NotSent

    /** The miner refused the command. Nothing changed. */
    case Refused

    /** One command was carried out and a later step was not: the miner has changed. */
    case Partial

    /** A command may have been carried out: its reply was lost. */
    case Unknown

  /** Whether the command that failed so may still have been carried out. */
  private[miners] def lost(f: CgminerFailure): Boolean = f match
    case _: CgminerFailure.Refused => false
    case _                         => f.sent

  /** The kind of a write that ended in `f`, where `changed` says whether an earlier command of it was carried out. */
  private[miners] def kindOf(f: CgminerFailure, changed: Boolean): Kind =
    if lost(f) then Kind.Unknown
    else if changed then Kind.Partial
    else
      f match
        case _: CgminerFailure.Refused                                => Kind.Refused
        case _: CgminerFailure.Unreachable | _: CgminerFailure.NoTime => Kind.OutOfTime
        case _                                                        => Kind.NotSent

  /** The failure of a write that sent nothing, since what it reads first could not be read. */
  private[miners] def unread(f: CgminerFailure, message: String): MinerWriteFailure =
    val kind = f match
      case _: CgminerFailure.Unreachable | _: CgminerFailure.NoTime | _: CgminerFailure.TimedOut |
          _: CgminerFailure.Dropped =>
        Kind.OutOfTime
      case _ => Kind.NotSent
    MinerWriteFailure(kind, message)
