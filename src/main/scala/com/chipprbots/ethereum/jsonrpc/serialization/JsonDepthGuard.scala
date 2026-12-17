package com.chipprbots.ethereum.jsonrpc.serialization

import java.nio.charset.StandardCharsets

import org.apache.pekko.util.ByteString

/** A bound on the nesting of untrusted JSON, checked before the recursive json4s parser (and the extraction after it)
  * runs. Every entry point that reads a request body, a frame or a header from a peer calls it first.
  *
  * The check is one linear scan that counts `[` and `{` outside JSON strings, honouring `\` escapes. It does not
  * validate the JSON: a malformed text is still the parser's to refuse; this only decides whether the parser may be
  * given the text.
  */
object JsonDepthGuard:

  /** The deepest nesting a request may have. A real JSON-RPC request nests a handful of levels (a batch, the request,
    * `params`, one object such as a call or a tracer config, its fields), so 512 leaves two orders of magnitude of
    * headroom. The parser recurses once per level, and 512 levels is well inside a default thread stack; go-ethereum's
    * encoding/json allows 10000, which the JVM's recursive json4s parser does not carry on a default stack.
    */
  val MaxDepth: Int = 512

  /** True when the nesting of `text` is at most `maxDepth` (brackets inside strings do not count). */
  def withinDepth(text: CharSequence, maxDepth: Int = MaxDepth): Boolean =
    var level = 0
    var inString = false
    var escaped = false
    var ok = true
    var i = 0
    val n = text.length
    while ok && i < n do
      val c = text.charAt(i)
      if inString then
        if escaped then escaped = false
        else if c == '\\' then escaped = true
        else if c == '"' then inString = false
      else
        c match
          case '"' => inString = true
          case '[' | '{' =>
            level += 1
            ok = level <= maxDepth
          case ']' | '}' => if level > 0 then level -= 1
          case _         => ()
      i += 1
    ok

  /** As [[withinDepth]], on UTF-8 bytes: every byte of a multi-byte character is above 0x7F, so the structural bytes
    * are found without decoding.
    */
  def withinDepth(bytes: Array[Byte]): Boolean = withinDepthBytes(bytes, 0, bytes.length)

  def withinDepth(bytes: ByteString): Boolean = withinDepth(bytes.toArray)

  private def withinDepthBytes(bytes: Array[Byte], from: Int, until: Int): Boolean =
    var level = 0
    var inString = false
    var escaped = false
    var ok = true
    var i = from
    while ok && i < until do
      val b = bytes(i)
      if inString then
        if escaped then escaped = false
        else if b == '\\' then escaped = true
        else if b == '"' then inString = false
      else if b == '"' then inString = true
      else if b == '[' || b == '{' then
        level += 1
        ok = level <= MaxDepth
      else if (b == ']' || b == '}') && level > 0 then level -= 1
      i += 1
    ok

  /** What the entity unmarshaller throws for a body past the bound: not an `IllegalArgumentException`, which pekko-http
    * turns into a validation rejection (a bare 400) rather than the malformed-content one the route answers as -32700.
    */
  final class TooDeepException extends RuntimeException(s"JSON nested deeper than $MaxDepth levels")

  /** The message of the refusal, for a log or an error body. */
  val Message: String = s"JSON nested deeper than $MaxDepth levels"

  /** UTF-8 text of `bytes`, or the refusal when too deep. */
  def decode(bytes: ByteString): Either[String, String] =
    if withinDepth(bytes) then Right(bytes.decodeString(StandardCharsets.UTF_8)) else Left(Message)
