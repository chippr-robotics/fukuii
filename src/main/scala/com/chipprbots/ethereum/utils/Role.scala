package com.chipprbots.ethereum.utils

/** What one fukuii process does for its chain (spec 023 DC-1: one process, one chain, one role).
  *
  * `ingest` is the single writer of canonical state and the single-node profile: every invocation without `--role` is
  * one. `replica` and `archive` follow an ingest by its change records (spec 026); `sim` executes calls over a
  * follower's state. A role's start plan and served methods are spec 023 contracts/role-matrix.md.
  *
  * @param key
  *   the wire form: `--role <key>`, `fukuii.role`, the datadir record and the per-role resource profiles of a chain
  *   entry (spec 024 FR-007)
  */
enum Role(val key: String, val isFollower: Boolean):
  case Ingest extends Role("ingest", false)
  case Replica extends Role("replica", true)
  case Archive extends Role("archive", true)
  case Sim extends Role("sim", false)

object Role:

  /** Every key, in declaration order. */
  val keys: Seq[String] = values.toSeq.map(_.key)

  /** The role named by `s`, case and surrounding whitespace ignored; otherwise a message naming every key. */
  def fromString(s: String): Either[String, Role] =
    values
      .find(_.key == s.trim.toLowerCase)
      .toRight(s"unknown role '$s'; expected one of ${keys.mkString(", ")}")

  /** The refusal when a datadir recorded for one role is opened by a process of another (spec 023 data-model §4): a
    * follower's store is not an ingest store, and the reverse.
    */
  def datadirOwnedByOtherRole(recorded: String, requested: Role): String =
    s"[DatadirOwnedByOtherRole] this datadir was made for role '$recorded', and this process runs role " +
      s"'${requested.key}'. Start a '${requested.key}' process on its own datadir (fukuii.datadir), or start this one " +
      s"with --role $recorded."
