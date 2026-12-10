package com.chipprbots.ethereum.chainspec

import cats.data.NonEmptyList

/** A named reason a chain registry or one of its entries is refused (spec 024 data-model §6, contracts/errors.md).
  *
  * Errors are values: the validator collects every one it finds rather than stopping at the first, and each renders as
  * one line, `[<Name>] <message>`, that names the field or file it is about. Tests match the `[<Name>]` prefix and the
  * named field, never the whole line.
  *
  * Slice 2 holds the registry-load, selection and entry errors. The profile-derivation errors arrive with slice 4 and
  * the datadir errors with slice 5, where something raises them.
  */
sealed trait ChainSpecError extends Product:
  /** The error's name, as it appears between brackets: the case's own name. */
  def name: String = productPrefix

  def message: String

  final def render: String = s"[$name] $message"

object ChainSpecError:

  // ---- registry load -------------------------------------------------------------------------------------------

  /** A registry directory is configured but is not a directory. Today the loader only warns. */
  final case class RegistryDirectoryMissing(configKey: String, path: String) extends ChainSpecError:
    def message: String =
      s"$configKey '$path' does not exist or is not a directory (fukuii.blockchains.$configKey)"

  /** An entry file is not HOCON. Today the loader logs it and drops the chain. */
  final case class EntryParseError(source: ChainSpecSource, hoconMessage: String) extends ChainSpecError:
    def message: String = s"${source.render}: cannot parse HOCON: $hoconMessage"

  /** A file's name, before `-chain.conf`, is not a usable chain key. */
  final case class ReservedChainKey(source: ChainSpecSource, key: String) extends ChainSpecError:
    def message: String =
      s"${source.render}: '$key' is a launcher command or modifier, so a chain under that key could not be started by name; " +
        "rename the file <key>-chain.conf"

  final case class InvalidChainKey(source: ChainSpecSource, key: String) extends ChainSpecError:
    def message: String =
      s"${source.render}: '$key' is not a chain key (lower case letters, digits and '-', starting with a letter, " +
        s"at most ${ChainSpec.MaxKeyLength} characters); rename the file <key>-chain.conf"

  /** A file that wraps its entry as `blockchains.<key> { ... }` names a different chain than its file name. */
  final case class ChainKeyFileNameMismatch(source: ChainSpecSource, fileKey: String, innerKey: String)
      extends ChainSpecError:
    def message: String = s"${source.render}: file name says chain '$fileKey' but the entry is keyed '$innerKey'"

  /** The same chain key from two sources. Shadowing a built-in with an operator entry is allowed only with
    * `fukuii.blockchains.registry.allow-shadow`; every other pair is always refused.
    */
  final case class ChainKeyCollision(chainKey: String, first: ChainSpecSource, second: ChainSpecSource)
      extends ChainSpecError:
    def message: String =
      val hint = (first, second) match
        case (_: ChainSpecSource.BuiltIn, _: ChainSpecSource.Operator) =>
          "; remove one, or set fukuii.blockchains.registry.allow-shadow = true (development only)"
        case _ => "; remove one"
      s"chain '$chainKey' is defined twice: ${first.render} and ${second.render}$hint"

  /** A setting of the registry itself (`fukuii.blockchains.registry.*`) has a value of the wrong type. */
  final case class RegistrySettingInvalid(key: String, detail: String) extends ChainSpecError:
    def message: String = s"fukuii.blockchains.$key: $detail"

  // ---- selection -----------------------------------------------------------------------------------------------

  final case class UnknownChainKey(chainKey: String, known: Seq[String]) extends ChainSpecError:
    def message: String =
      s"'$chainKey' is not a chain in the registry (known: ${known.sorted.mkString(", ")}). An unrecognised " +
        "launcher word is read as a chain key; run 'fukuii chains list' or 'fukuii --help'."

  // ---- entry validation ----------------------------------------------------------------------------------------

  final case class UnknownField(source: ChainSpecSource, path: String, consensus: Option[ConsensusType])
      extends ChainSpecError:
    def message: String =
      val forConsensus = consensus.fold("")(c => s" for consensus ${c.key}")
      s"${source.render}: unknown field '$path'$forConsensus; see specs/024-chain-registry/contracts/chainspec.schema.json"

  /** A key a release retired; `fromRawConfig` refuses it too, but without saying what replaced it. */
  final case class RetiredField(source: ChainSpecSource, path: String, replacement: String) extends ChainSpecError:
    def message: String = s"${source.render}: '$path' is retired; use $replacement"

  final case class DeploymentKeyInChainSpec(source: ChainSpecSource, path: String) extends ChainSpecError:
    def message: String =
      s"${source.render}: '$path' is a deployment key (ports, datadir, RPC, peers, mining, sync other than " +
        "do-snap-sync) and must live in the profile, not in the ChainSpec"

  final case class MissingRequiredField(source: ChainSpecSource, path: String, consensus: Option[ConsensusType])
      extends ChainSpecError:
    def message: String =
      val forConsensus = consensus.fold("required of every entry")(c => s"required for consensus ${c.key}")
      s"${source.render}: required field '$path' is missing ($forConsensus)"

  final case class UnknownConsensusType(source: ChainSpecSource, value: String) extends ChainSpecError:
    def message: String =
      s"""${source.render}: consensus = "$value" is not provided by this build; supported: """ +
        ConsensusType.keys.mkString(", ")

  final case class FamilyConsensusMismatch(source: ChainSpecSource, family: String, consensus: ConsensusType)
      extends ChainSpecError:
    def message: String =
      val rule = ConsensusType.values.map(c => s"${c.key} => ${c.family.key}").mkString(", ")
      s"""${source.render}: network-type = "$family" disagrees with consensus = "${consensus.key}" ($rule)"""

  /** An ETH-family key (a timestamp fork, the merge, the deposit contract, the blob schedule) on an `ethash-pow` entry.
    * ETC's own forks after Spiral may be timestamp-activated (`etc-fork-N-timestamp`); those are not this.
    */
  final case class TimestampForkOnBlockDispatchChain(source: ChainSpecSource, key: String) extends ChainSpecError:
    def message: String =
      s"${source.render}: '$key' is an ETH-family key (timestamp forks, the merge, blobs); consensus ethash-pow " +
        "schedules its forks by block number, or by etc-fork-N-timestamp"

  final case class MessBlockMissing(source: ChainSpecSource) extends ChainSpecError:
    def message: String =
      s"${source.render}: ETC-family entry must declare mess { enabled = <bool> } (ECIP-1100 stays off unless " +
        "enabled = true)"

  final case class MessBlockOnEngineApiChain(source: ChainSpecSource) extends ChainSpecError:
    def message: String = s"${source.render}: 'mess' is ETC-family only; remove the block from this engine-api entry"

  final case class GenesisFileUnreadable(source: ChainSpecSource, genesis: String, cause: String)
      extends ChainSpecError:
    def message: String = s"${source.render}: genesis $genesis cannot be read: $cause"

  final case class GenesisMismatch(source: ChainSpecSource, declared: String, computed: String, genesis: String)
      extends ChainSpecError:
    def message: String =
      s"${source.render}: genesis-hash $declared does not match the genesis built from $genesis ($computed)"

  /** A value `BlockchainConfig.fromRawConfig` refuses: an unordered ETH fork, a negative total difficulty, a malformed
    * history cutoff or blob schedule, a value of the wrong type. The validator does not repeat those checks; it reports
    * the loader's own message.
    */
  final case class InvalidChainParameter(source: ChainSpecSource, detail: String) extends ChainSpecError:
    def message: String = s"${source.render}: $detail"

/** Thrown where a caller cannot return the errors: the `BlockchainsConfig` adapter. The message holds every rendered
  * error, one per line. `errors` is transient: a source holds a `java.nio.file.Path`, which is not serializable, and an
  * exception that cannot be serialized breaks sbt's channel to a forked test JVM. A deserialized copy keeps the
  * message.
  */
final class ChainSpecLoadException(@transient val errors: NonEmptyList[ChainSpecError])
    extends IllegalArgumentException(
      s"the chain registry refused ${errors.size} problem(s):\n" + errors.toList.map(_.render).mkString("\n")
    )
