package com.chipprbots.ethereum.chainspec

import java.io.File

import cats.data.NonEmptyList

import scala.collection.immutable.SortedMap
import scala.jdk.CollectionConverters.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigParseOptions
import com.typesafe.config.ConfigValueType

import com.chipprbots.ethereum.chainspec.ChainSpecError.*
import com.chipprbots.ethereum.utils.BlockchainsConfig

/** Every chain this node can run, each a validated [[ChainSpec]] (spec 024 FR-001, data-model §8).
  *
  * @param warnings
  *   notices that do not stop the node: a built-in shadowed with `allow-shadow`, an operator or managed entry that
  *   declares no `genesis-hash`
  * @param customChainsDir
  *   `custom-chains-dir` as configured, for the not-found message of [[BlockchainsConfig]]
  */
final case class ChainRegistry(
    specs: SortedMap[String, ChainSpec],
    warnings: List[String],
    customChainsDir: Option[String]
):
  def keys: Seq[String] = specs.keys.toSeq

  def spec(chainKey: String): Either[UnknownChainKey, ChainSpec] =
    specs.get(chainKey).toRight(UnknownChainKey(chainKey, keys))

  /** The view the node reads today (`InstanceConfig.blockchains`): one `BlockchainConfig` per key. */
  def toBlockchainsConfig(network: String): BlockchainsConfig =
    val selected = specs.get(network)
    BlockchainsConfig(
      network,
      specs.view.mapValues(_.blockchainConfig).toMap,
      customChainsDir,
      consensus = selected.map(_.consensus),
      defaultSnapSync = selected.map(_.defaultSnapSync),
      fromRegistry = true
    )

object ChainRegistry:

  val CustomChainsDirKey = "custom-chains-dir"
  val ManagedChainsDirKey = "managed-chains-dir"
  val FileSuffix = "-chain.conf"

  /** Keys under `fukuii.blockchains` that are settings of the registry, not chains. */
  val SettingKeys: Set[String] = Set("network", CustomChainsDirKey, ManagedChainsDirKey, "registry")

  /** One entry as the registry saw it: valid, or with every error found in it. A key defined twice has one report per
    * definition: the one kept, and the refused one carrying the [[ChainSpecError.ChainKeyCollision]].
    *
    * @param shadows
    *   an operator entry kept over the built-in of the same key (`registry.allow-shadow`)
    */
  final case class EntryReport(
      chainKey: String,
      source: ChainSpecSource,
      result: Either[NonEmptyList[ChainSpecError], ChainSpec],
      shadows: Boolean = false
  ):
    def errors: List[ChainSpecError] = result.left.toOption.fold(Nil)(_.toList)

  /** Everything a load found, entry by entry, for `fukuii chains list|validate`. [[ChainRegistry.load]] is its summary.
    *
    * @param registryErrors
    *   errors of no one entry: a registry setting, a missing directory
    */
  final case class Report(
      entries: Seq[EntryReport],
      registryErrors: Seq[ChainSpecError],
      warnings: List[String],
      customChainsDir: Option[String]
  ):
    def errors: Seq[ChainSpecError] = registryErrors ++ entries.flatMap(_.errors)

    def registry: Either[NonEmptyList[ChainSpecError], ChainRegistry] =
      NonEmptyList.fromList(errors.toList) match
        case Some(errs) => Left(errs)
        case None =>
          val specs = entries.collect { case EntryReport(key, _, Right(spec), _) => key -> spec }
          Right(ChainRegistry(SortedMap.from(specs), warnings, customChainsDir))

  /** Loads the registry from `fukuii.blockchains`: the built-ins (its object-valued keys), then the managed directory,
    * then the operator's. A key defined twice is refused, except an operator entry over a built-in when
    * `registry.allow-shadow` is set, which wins with a warning. Every entry is validated; all the errors of all the
    * entries are returned together.
    */
  def load(blockchains: TypesafeConfig): Either[NonEmptyList[ChainSpecError], ChainRegistry] =
    report(blockchains).registry

  /** Whether the node loads its chains through the registry: yes, unless `registry.enabled = false` opts out (kept for
    * one release after the registry became the default, spec 024 slice 3).
    */
  def enabled(blockchains: TypesafeConfig): Boolean =
    !blockchains.hasPath("registry.enabled") || Try(blockchains.getBoolean("registry.enabled")).getOrElse(true)

  def report(blockchains: TypesafeConfig): Report =
    val (allowShadow, shadowErrors) =
      Try(blockchains.hasPath("registry.allow-shadow") && blockchains.getBoolean("registry.allow-shadow")) match
        case Success(b) => (b, Nil)
        case Failure(e) => (false, List(RegistrySettingInvalid("registry.allow-shadow", e.getMessage)))
    // A malformed `registry.enabled` selects the registry (`enabled`), which then refuses to start on it.
    val enabledErrors =
      Try(!blockchains.hasPath("registry.enabled") || { blockchains.getBoolean("registry.enabled"); true }) match
        case Success(_) => Nil
        case Failure(e) => List(RegistrySettingInvalid("registry.enabled", e.getMessage))
    val settingErrors = shadowErrors ++ enabledErrors

    val builtIn: Seq[Candidate] =
      blockchains
        .root()
        .asScala
        .toSeq
        .collect {
          case (key, value) if value.valueType == ConfigValueType.OBJECT && !SettingKeys.contains(key) =>
            Candidate(key, ChainSpecSource.BuiltIn(builtInOrigin(key, value)), Right(blockchains.getConfig(key)))
        }
        .sortBy(_.key)

    val managed = scan(blockchains, ManagedChainsDirKey, ChainSpecSource.Managed(_))
    val operator = scan(blockchains, CustomChainsDirKey, ChainSpecSource.Operator(_))

    val dirErrors = managed.left.toSeq ++ operator.left.toSeq
    val candidates = builtIn ++ managed.getOrElse(Nil) ++ operator.getOrElse(Nil)

    val (chosen, refused, warnings) = resolve(candidates, allowShadow)
    val kept = chosen.map { (c, shadows) =>
      EntryReport(c.key, c.source, c.entry.flatMap(e => validateContained(c.key, c.source, e)), shadows)
    }
    val entries = (kept ++ refused).sortBy(_.chainKey)
    val genesisWarnings = kept.collect {
      case EntryReport(_, source, Right(spec), _)
          if !source.isInstanceOf[ChainSpecSource.BuiltIn] && spec.declaredGenesisHash.isEmpty =>
        s"${source.render}: no genesis-hash declared; the registry cannot check the genesis file against the entry"
    }
    Report(
      entries,
      settingErrors ++ dirErrors,
      warnings ++ genesisWarnings,
      Option.when(blockchains.hasPath(CustomChainsDirKey))(blockchains.getString(CustomChainsDirKey))
    )

  /** Where a built-in's value comes from, for messages: its chain file when the entry includes one (the shipped `etc {
    * include required("chains/etc-chain.conf") }`), else HOCON's own description of the origin.
    */
  private def builtInOrigin(key: String, value: com.typesafe.config.ConfigValue): String =
    val resource = s"conf/base/chains/$key$FileSuffix"
    if Option(getClass.getClassLoader.getResource(resource)).isDefined then s"classpath:$resource"
    else value.origin.description

  /** The validator, with any exception it did not foresee (an unresolved `${...}` substitution in an operator file, a
    * value of a type no check expected) kept as an error of that entry, so one file cannot hide the others' problems.
    */
  private def validateContained(
      key: String,
      source: ChainSpecSource,
      entry: TypesafeConfig
  ): Either[NonEmptyList[ChainSpecError], ChainSpec] =
    Try(ChainSpecValidator.validate(key, source, entry)) match
      case Success(result) => result
      case Failure(e) =>
        Left(NonEmptyList.one(InvalidChainParameter(source, Option(e.getMessage).getOrElse(e.getClass.getSimpleName))))

  /** One entry before validation. `entry` is `Left` when the file could not be read as an entry at all. */
  final private case class Candidate(
      key: String,
      source: ChainSpecSource,
      entry: Either[NonEmptyList[ChainSpecError], TypesafeConfig]
  )

  /** Keeps one candidate per key, in order, each with whether it shadows a built-in; the others are refused. */
  private def resolve(
      candidates: Seq[Candidate],
      allowShadow: Boolean
  ): (Seq[(Candidate, Boolean)], Seq[EntryReport], List[String]) =
    val chosen = scala.collection.mutable.LinkedHashMap.empty[String, (Candidate, Boolean)]
    val refused = Seq.newBuilder[EntryReport]
    val warnings = List.newBuilder[String]
    candidates.foreach { c =>
      chosen.get(c.key) match
        case None => chosen(c.key) = (c, false)
        case Some((first, _)) =>
          (first.source, c.source) match
            case (_: ChainSpecSource.BuiltIn, _: ChainSpecSource.Operator) if allowShadow =>
              warnings += s"chain '${c.key}': ${c.source.render} shadows ${first.source.render} " +
                "(fukuii.blockchains.registry.allow-shadow)"
              chosen(c.key) = (c, true)
            case _ =>
              refused += EntryReport(
                c.key,
                c.source,
                Left(NonEmptyList.one(ChainKeyCollision(c.key, first.source, c.source)))
              )
    }
    (chosen.values.toSeq, refused.result(), warnings.result())

  /** The `*-chain.conf` files of the directory at `configKey`, in file-name order. Unset is no directory; set but
    * missing is an error.
    */
  private def scan(
      blockchains: TypesafeConfig,
      configKey: String,
      sourceOf: java.nio.file.Path => ChainSpecSource
  ): Either[ChainSpecError, Seq[Candidate]] =
    if !blockchains.hasPath(configKey) then Right(Nil)
    else
      val dirName = blockchains.getString(configKey)
      val dir = new File(dirName)
      if !dir.isDirectory then Left(RegistryDirectoryMissing(configKey, dirName))
      else
        val files = Option(dir.listFiles()).toSeq.flatten
          .filter(f => f.isFile && f.getName.endsWith(FileSuffix))
          .sortBy(_.getName)
        Right(files.map(f => readFile(f, sourceOf(f.getAbsoluteFile.toPath))))

  /** Parses one entry file. The entry is the file's body, as today's operator files are written, or a body wrapped as
    * `blockchains.<key> { ... }`, whose key must then be the file's.
    */
  private def readFile(file: File, source: ChainSpecSource): Candidate =
    val key = file.getName.stripSuffix(FileSuffix)
    val entry =
      if !ChainSpec.isValidKey(key) then Left(NonEmptyList.one(InvalidChainKey(source, key)))
      else if ChainSpec.ReservedKeys.contains(key) then Left(NonEmptyList.one(ReservedChainKey(source, key)))
      else
        Try(ConfigFactory.parseFile(file, ConfigParseOptions.defaults.setAllowMissing(false))).toEither.left
          .map(e => NonEmptyList.one(EntryParseError(source, e.getMessage)))
          .flatMap(unwrap(key, source, _))
    Candidate(key, source, entry)

  private def unwrap(
      key: String,
      source: ChainSpecSource,
      parsed: TypesafeConfig
  ): Either[NonEmptyList[ChainSpecError], TypesafeConfig] =
    val root = parsed.root()
    val wrapped = root.keySet.asScala.toSet == Set("blockchains") &&
      root.get("blockchains").valueType == ConfigValueType.OBJECT
    if !wrapped then Right(parsed)
    else
      parsed.getConfig("blockchains").root().keySet.asScala.toList match
        case `key` :: Nil => Right(parsed.getConfig(s"blockchains.$key"))
        case inner =>
          val keyed = if inner.isEmpty then "(no chain)" else inner.sorted.mkString(", ")
          Left(NonEmptyList.one(ChainKeyFileNameMismatch(source, key, keyed)))
