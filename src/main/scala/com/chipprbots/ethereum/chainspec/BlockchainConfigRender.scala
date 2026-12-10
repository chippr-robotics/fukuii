package com.chipprbots.ethereum.chainspec

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.Duration

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.DaoForkConfig

/** The canonical text form of a [[BlockchainConfig]] (spec 024 research R-7): one `path = value` line per leaf field,
  * in declaration order, so a committed rendering shows any change to a chain's configuration as a one-line diff.
  *
  * The walk is generic over case classes ([[Product]] with field names), so a field added to `BlockchainConfig` or to
  * one of its parts appears in the rendering without a change here; the golden test then fails until its fixtures are
  * regenerated, which is the point. Collections whose order means nothing (sets, maps) are sorted, sequences keep their
  * order, and each element is its own line (`path[] = ...` in a set, `path[i] = ...` in a sequence). `ByteString` and
  * `Address` are `0x` hex, `BigInt` and `UInt256` decimal, `Option` is `none` or the value under the same path, and
  * durations are whole milliseconds.
  *
  * [[DaoForkConfig]] is a trait implemented by an anonymous class, so neither the generic walk nor `==` sees its
  * fields: it is rendered member by member.
  */
object BlockchainConfigRender:

  /** Strings longer than this (an embedded genesis JSON) are rendered as their length and SHA-256: a change still moves
    * the line, and the genesis content itself is checked by its hash elsewhere.
    */
  private val LongString = 200

  /** A string as a JSON-style quoted literal: quotes, backslashes and control characters escaped, so every value stays
    * on its own line and no string can render the same as two list entries.
    */
  private[chainspec] def quote(s: String): String =
    val b = new StringBuilder("\"")
    s.foreach {
      case '"'          => b ++= "\\\""
      case '\\'         => b ++= "\\\\"
      case '\n'         => b ++= "\\n"
      case '\r'         => b ++= "\\r"
      case '\t'         => b ++= "\\t"
      case c if c < ' ' => b ++= f"\\u${c.toInt}%04x"
      case c            => b += c
    }
    b += '"'
    b.result()

  def canonical(config: BlockchainConfig): String =
    val out = List.newBuilder[String]
    render("", config, out)
    out.result().mkString("", "\n", "\n")

  private def render(path: String, value: Any, out: collection.mutable.Growable[String]): Unit =
    value match
      case None        => out += s"$path = none"
      case Some(inner) => render(path, inner, out)
      case dao: DaoForkConfig =>
        render(s"$path.forkBlockNumber", dao.forkBlockNumber, out)
        render(s"$path.forkBlockHash", dao.forkBlockHash, out)
        render(s"$path.blockExtraData", dao.blockExtraData, out)
        render(s"$path.range", dao.range, out)
        render(s"$path.refundContract", dao.refundContract, out)
        render(s"$path.drainList", dao.drainList, out)
        render(s"$path.includeOnForkIdList", dao.includeOnForkIdList, out)
      case m: collection.Map[?, ?] =>
        if m.isEmpty then out += s"$path = {}"
        else m.toSeq.map((k, v) => (leaf(k), v)).sortBy(_._1).foreach((k, v) => render(s"$path[$k]", v, out))
      case s: collection.Set[?] =>
        if s.isEmpty then out += s"$path = []"
        else s.toSeq.map(element).sorted.foreach(e => out += s"$path[] = $e")
      case s: collection.Seq[?] if !value.isInstanceOf[ByteString] =>
        if s.isEmpty then out += s"$path = []"
        else s.zipWithIndex.foreach((e, i) => out += s"$path[$i] = ${element(e)}")
      case p: Product if p.productArity > 0 && !isLeaf(p) =>
        // An enum case with fields (ForkActivation.AtBlock vs AtTimestamp) names its case, which the fields alone
        // would not always tell apart.
        if p.isInstanceOf[scala.reflect.Enum] then out += s"$path = ${p.productPrefix}"
        p.productElementNames.zip(p.productIterator).foreach { (name, v) =>
          render(if path.isEmpty then name else s"$path.$name", v, out)
        }
      case other => out += s"$path = ${leaf(other)}"

  /** A collection element: a leaf, or a case class written on one line with its fields named. */
  private def element(value: Any): String = value match
    case p: Product if p.productArity > 0 && !isLeaf(p) =>
      p.productElementNames
        .zip(p.productIterator)
        .map((n, v) => s"$n=${element(v)}")
        .mkString(s"${p.productPrefix}(", ", ", ")")
    case None        => "none"
    case Some(inner) => element(inner)
    case other       => leaf(other)

  private def isLeaf(p: Product): Boolean = p match
    case _: ByteString | _: Duration => true
    case _                           => false

  private def leaf(value: Any): String = value match
    case b: ByteString => "0x" + Hex.toHexString(b.toArray)
    case a: Address    => a.toString
    case u: UInt256    => u.toBigInt.toString
    case d: Duration   => s"${d.toMillis}ms"
    case s: String if s.length > LongString =>
      val digest = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"))
      s"sha256:${Hex.toHexString(digest)} (${s.length} chars)"
    case s: String => quote(s)
    case other     => String.valueOf(other)
