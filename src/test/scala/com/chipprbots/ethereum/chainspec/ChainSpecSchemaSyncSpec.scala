package com.chipprbots.ethereum.chainspec

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths

import io.circe.Json
import io.circe.JsonObject
import io.circe.parser.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** The published JSON Schema of a ChainSpec entry (`specs/024-chain-registry/contracts/chainspec.schema.json`, FR-001)
  * and the [[ChainSpecSchema]] tables describe the same keys (research R-2): an outside tool that validates an entry
  * with the schema accepts and refuses what fukuii does.
  *
  * Leaf paths are read from nested `properties`; a `patternProperties` level is the `*` segment of a table pattern; a
  * property with no nested `properties` (a `$ref`, a `oneOf`, an array) is a leaf.
  */
class ChainSpecSchemaSyncSpec extends AnyFlatSpec with Matchers:

  private lazy val schema: JsonObject =
    val text =
      Files.readString(Paths.get("specs/024-chain-registry/contracts/chainspec.schema.json"), StandardCharsets.UTF_8)
    parse(text).flatMap(_.as[JsonObject]).fold(e => fail(s"schema does not parse: $e"), identity)

  private def obj(j: Json): JsonObject = j.asObject.getOrElse(JsonObject.empty)
  private def strings(j: Option[Json]): Set[String] =
    j.flatMap(_.asArray).map(_.flatMap(_.asString).toSet).getOrElse(Set.empty)

  /** Every leaf path below `node`, which describes an object. */
  private def leaves(node: JsonObject, prefix: String): Set[String] =
    val named = node("properties").map(obj).toSeq.flatMap(_.toIterable).flatMap { (k, v) =>
      child(obj(v), s"$prefix$k")
    }
    val patterned = node("patternProperties").map(obj).toSeq.flatMap(_.toIterable).flatMap { (_, v) =>
      child(obj(v), s"$prefix*")
    }
    (named ++ patterned).toSet

  private def child(node: JsonObject, path: String): Set[String] =
    val ref = node("$ref").flatMap(_.asString)
    val target = ref.filter(_.startsWith("#/$defs/")).flatMap(r => defs(r.stripPrefix("#/$defs/")))
    val resolved = target.getOrElse(node)
    if resolved.contains("properties") || resolved.contains("patternProperties") then leaves(resolved, s"$path.")
    else Set(path)

  private def defs(name: String): Option[JsonObject] = schema("$defs").map(obj).flatMap(_(name)).map(obj)

  /** Required leaf paths: a required key that is an object contributes its own required keys, recursively. */
  private def requiredLeaves(node: JsonObject, prefix: String): Set[String] =
    strings(node("required")).flatMap { k =>
      val prop = node("properties").map(obj).flatMap(_(k)).map(obj).getOrElse(JsonObject.empty)
      if prop.contains("properties") && prop.contains("required") then requiredLeaves(prop, s"$prefix$k.")
      else Set(s"$prefix$k")
    }

  private def branch(consensus: ConsensusType): JsonObject =
    schema("allOf")
      .flatMap(_.asArray)
      .toSeq
      .flatten
      .map(obj)
      .find { b =>
        b("if")
          .map(obj)
          .flatMap(_("properties"))
          .map(obj)
          .flatMap(_("consensus"))
          .map(obj)
          .flatMap(_("const"))
          .flatMap(_.asString)
          .contains(consensus.key)
      }
      .flatMap(_("then"))
      .map(obj)
      .getOrElse(fail(s"no allOf branch for ${consensus.key}"))

  "the schema" should "describe exactly the known keys" taggedAs UnitTest in {
    leaves(schema, "") shouldBe ChainSpecSchema.knownKeys
  }

  it should "refuse every key it does not describe, at every level" taggedAs UnitTest in {
    def closed(node: JsonObject, path: String): Unit =
      if node.contains("properties") || node.contains("patternProperties") then
        withClue(s"${if path.isEmpty then "<root>" else path}: ") {
          node("additionalProperties") shouldBe Some(Json.False)
        }
        node("properties").map(obj).toSeq.flatMap(_.toIterable).foreach((k, v) => closed(obj(v), s"$path.$k"))
        node("patternProperties").map(obj).toSeq.flatMap(_.toIterable).foreach((_, v) => closed(obj(v), s"$path.*"))
    closed(schema, "")
  }

  it should "require what every entry must declare" taggedAs UnitTest in {
    requiredLeaves(schema, "") shouldBe ChainSpecSchema.commonRequiredKeys
  }

  it should "list the consensus types the build implements, and the families" taggedAs UnitTest in {
    val props = schema("properties").map(obj).getOrElse(fail("no properties"))
    strings(props("consensus").map(obj).flatMap(_("enum"))) shouldBe ConsensusType.keys.toSet
    strings(props("network-type").map(obj).flatMap(_("enum"))) shouldBe Family.values.map(_.key).toSet
  }

  it should "add, per consensus type, the keys the tables add" taggedAs UnitTest in {
    ConsensusType.values.foreach { c =>
      val b = branch(c)
      val extra = strings(b("required")).flatMap { k =>
        // `mess` is required as an object whose own `required` names `enabled`.
        val nested = b("properties").map(obj).flatMap(_(k)).map(obj).map(n => strings(n("required")))
        nested.filter(_.nonEmpty).map(_.map(n => s"$k.$n")).getOrElse(Set(k))
      }
      withClue(s"${c.key}: ")(extra shouldBe ChainSpecSchema.requiredKeys(c) -- ChainSpecSchema.commonRequiredKeys)
    }
  }

  it should "forbid, per consensus type, the keys the tables forbid" taggedAs UnitTest in {
    def forbidden(b: JsonObject): Set[String] =
      b("not")
        .map(obj)
        .toSeq
        .flatMap { n =>
          n("anyOf").flatMap(_.asArray).map(_.map(obj).flatMap(a => strings(a("required")))).getOrElse(Nil) ++
            strings(n("required"))
        }
        .toSet
    // The schema forbids top-level keys; the tables list leaves. A forbidden object forbids every leaf below it.
    def expand(keys: Set[String]): Set[String] =
      ChainSpecSchema.knownKeys.filter(k => keys.exists(t => k == t || k.startsWith(s"$t.")))
    ConsensusType.values.foreach { c =>
      withClue(s"${c.key}: ")(expand(forbidden(branch(c))) shouldBe ChainSpecSchema.forbiddenKeys(c))
    }
  }
