package com.chipprbots.ethereum.chainspec

import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList

import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters.*
import scala.util.Try

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigObject
import com.typesafe.config.ConfigValueType

import com.chipprbots.ethereum.chainspec.ChainSpecError.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Validates one registry entry and builds its [[ChainSpec]] (spec 024 data-model §2 invariants 1–5).
  *
  * Errors are collected, not short-circuited: an entry with three faults reports three. The key checks (unknown,
  * retired, deployment, required and forbidden keys, consensus and family) all run first, from the tables in
  * [[ChainSpecSchema]]. Only an entry that passes them reaches `BlockchainConfig.fromRawConfig`, unchanged, whose own
  * refusals become [[ChainSpecError.InvalidChainParameter]]; then the declared genesis hash is checked against the
  * genesis the entry names.
  */
object ChainSpecValidator:

  def validate(
      chainKey: String,
      source: ChainSpecSource,
      entry: TypesafeConfig
  ): Either[NonEmptyList[ChainSpecError], ChainSpec] =
    val errors = ListBuffer.empty[ChainSpecError]
    val consensus = readConsensus(source, entry, errors)
    val keys = leaves(entry.root())

    keys.foreach { (path, isNull) =>
      ChainSpecSchema.RetiredKeys.get(path) match
        case Some(replacement)                             => errors += RetiredField(source, path, replacement)
        case None if ChainSpecSchema.isDeploymentKey(path) => errors += DeploymentKeyInChainSpec(source, path)
        case None =>
          val known = if isNull then ChainSpecSchema.isKnownNull(path) else ChainSpecSchema.isKnown(path)
          if !known then errors += UnknownField(source, path, consensus)
    }

    val required = consensus.fold(ChainSpecSchema.commonRequiredKeys)(ChainSpecSchema.requiredKeys) - "consensus"
    required.toSeq.sorted.filterNot(entry.hasPathOrNull).foreach {
      case "mess.enabled" => errors += MessBlockMissing(source)
      case path           => errors += MissingRequiredField(source, path, consensus)
    }

    consensus.foreach {
      case c @ ConsensusType.EthashPow =>
        keys.map(_._1).filter(ChainSpecSchema.forbiddenKeys(c).contains).foreach { key =>
          errors += TimestampForkOnBlockDispatchChain(source, key)
        }
      case ConsensusType.EngineApi =>
        if entry.hasPathOrNull("mess") then errors += MessBlockOnEngineApiChain(source)
    }

    consensus match
      case Some(c) if errors.isEmpty => build(chainKey, source, entry, c)
      case _ => Left(NonEmptyList.fromListUnsafe(errors.toList)) // no consensus means an error was recorded

  /** `consensus`, which every other check depends on. A missing or unknown value is an error, and the per-consensus
    * checks are then skipped rather than guessed.
    */
  private def readConsensus(
      source: ChainSpecSource,
      entry: TypesafeConfig,
      errors: ListBuffer[ChainSpecError]
  ): Option[ConsensusType] =
    if !entry.hasPath("consensus") then
      errors += MissingRequiredField(source, "consensus", None)
      None
    else
      val value = scalar(entry, "consensus")
      ConsensusType.fromKey(value) match
        case None =>
          errors += UnknownConsensusType(source, value)
          None
        case Some(c) =>
          if entry.hasPath("network-type") then
            val family = scalar(entry, "network-type")
            if !Family.fromKey(family.toLowerCase).contains(c.family) then
              errors += FamilyConsensusMismatch(source, family, c)
          Some(c)

  /** Every leaf of an entry as a dotted path, with whether it is set to `null` (absent from `entrySet`). An embedded
    * genesis is the one leaf `custom-genesis-file`; its JSON keys are not the entry's.
    */
  private[chainspec] def leaves(obj: ConfigObject, prefix: String = ""): Seq[(String, Boolean)] =
    obj.asScala.toSeq.sortBy(_._1).flatMap { (key, value) =>
      val path = prefix + key
      value.valueType match
        case ConfigValueType.NULL => Seq(path -> true)
        // A numerically indexed object (`drain-list.0 = ...`, as -D properties write a list; hive's fukuii.sh does)
        // is a list to Typesafe Config's getList, so it is one leaf here too.
        case ConfigValueType.OBJECT if isIndexedList(value.asInstanceOf[ConfigObject]) => Seq(path -> false)
        case ConfigValueType.OBJECT if path != GenesisKey => leaves(value.asInstanceOf[ConfigObject], s"$path.")
        case _                                            => Seq(path -> false)
    }

  private def isIndexedList(obj: ConfigObject): Boolean =
    !obj.isEmpty && obj.keySet.asScala.forall(k => k.nonEmpty && k.forall(_.isDigit))

  private val GenesisKey = "custom-genesis-file"

  /** A value as written, for a message: a scalar's text, or what kind of value stands where a scalar belongs. */
  private def scalar(entry: TypesafeConfig, path: String): String =
    val value = entry.getValue(path)
    value.valueType match
      case ConfigValueType.OBJECT | ConfigValueType.LIST => s"<${value.valueType.name.toLowerCase}>"
      case _                                             => value.unwrapped.toString

  /** The steps that need a structurally valid entry: the loader's own parse, the genesis check, the optional fields. */
  private def build(
      chainKey: String,
      source: ChainSpecSource,
      entry: TypesafeConfig,
      consensus: ConsensusType
  ): Either[NonEmptyList[ChainSpecError], ChainSpec] =
    def invalid(detail: String) = NonEmptyList.one(InvalidChainParameter(source, detail))
    def attempt[A](what: String)(a: => A) =
      Try(a).toEither.left.map(e => invalid(s"$what: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}"))

    for
      blockchainConfig <- attempt("refused by the chain config loader")(BlockchainConfig.fromRawConfig(entry))
      genesis = genesisRef(entry)
      declared <- declaredGenesisHash(source, entry)
      _ <- checkGenesis(source, blockchainConfig, genesis, declared)
      snap <- attempt("sync.do-snap-sync")(entry.getBoolean("sync.do-snap-sync"))
      profiles <- attempt("resources")(resourceProfiles(entry))
    yield ChainSpec(chainKey, source, consensus, genesis, declared, snap, profiles, blockchainConfig)

  private def genesisRef(entry: TypesafeConfig): GenesisRef =
    if !entry.hasPath(GenesisKey) then GenesisRef.Default
    else if entry.getValue(GenesisKey).valueType == ConfigValueType.OBJECT then GenesisRef.Inline
    else GenesisRef.File(entry.getString(GenesisKey))

  private def declaredGenesisHash(
      source: ChainSpecSource,
      entry: TypesafeConfig
  ): Either[NonEmptyList[ChainSpecError], Option[ByteString]] =
    if !entry.hasPath("genesis-hash") then Right(None)
    else
      val raw = scalar(entry, "genesis-hash")
      GenesisHash
        .parse(raw)
        .map(Some(_))
        .toRight(NonEmptyList.one(InvalidChainParameter(source, s"genesis-hash '$raw' is not 0x and 64 hex digits")))

  /** A declared hash is checked; an undeclared one is not computed (the default genesis is 0.7 MB of allocations). */
  private def checkGenesis(
      source: ChainSpecSource,
      config: BlockchainConfig,
      genesis: GenesisRef,
      declared: Option[ByteString]
  ): Either[NonEmptyList[ChainSpecError], Unit] =
    declared match
      case None => Right(())
      case Some(expected) =>
        GenesisHash.of(config) match
          case Left(failure) =>
            Left(NonEmptyList.one(GenesisFileUnreadable(source, genesis.render, failure.describe)))
          case Right(computed) if computed != expected =>
            Left(
              NonEmptyList.one(
                GenesisMismatch(source, GenesisHash.render(expected), GenesisHash.render(computed), genesis.render)
              )
            )
          case Right(_) => Right(())

  private def resourceProfiles(entry: TypesafeConfig): Map[String, ResourceProfile] =
    if !entry.hasPath("resources") then Map.empty
    else
      val resources = entry.getConfig("resources")
      ChainSpecSchema.Roles
        .filter(resources.hasPath)
        .map { role =>
          val r = resources.getConfig(role)
          def bytes(key: String) = Option.when(r.hasPath(key))(r.getBytes(key).longValue)
          val retention = Option.when(r.hasPath("retention-window-blocks"))(r.getInt("retention-window-blocks"))
          retention.filter(_ <= 0).foreach { n =>
            throw new IllegalArgumentException(s"$role.retention-window-blocks must be positive, not $n")
          }
          role -> ResourceProfile(bytes("heap-hint"), bytes("engine-memory-budget"), retention)
        }
        .toMap
