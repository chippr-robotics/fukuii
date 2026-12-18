package com.chipprbots.ethereum.jsonrpc.serialization

import java.io.IOException

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.StreamReadConstraints

/** Whether a text is one JSON value and nothing more (RFC 8259), checked before json4s parses it (B-1000).
  *
  * json4s's native parser reads texts that are not JSON: a lone `{` (as an empty object), a trailing comma in an array
  * or an object, an empty array element (`[1,,2]`). go-ethereum's encoding/json refuses each with -32700, and so does
  * every JSON-RPC transport here once this check has refused them. Jackson's streaming parser, already on the class
  * path, builds nothing: it reads the tokens and stops at the first error. Its leniencies (trailing commas, missing
  * values, NaN, single quotes, comments) are all off by default.
  *
  * The nesting is [[JsonDepthGuard]]'s to bound, and it runs first; the length of a string, a number or a name is not
  * bounded here, so that what was accepted before is accepted still, apart from the syntax.
  */
object JsonSyntax:

  private val factory: JsonFactory =
    JsonFactory
      .builder()
      .streamReadConstraints(
        StreamReadConstraints
          .builder()
          .maxNestingDepth(Int.MaxValue)
          .maxStringLength(Int.MaxValue)
          .maxNumberLength(Int.MaxValue)
          .maxNameLength(Int.MaxValue)
          .build()
      )
      .build()

  /** What an unmarshaller throws for a text that is not one JSON value: not an `IllegalArgumentException`, which Pekko
    * HTTP would answer 400 as a validation rejection, where a body that is not JSON is a -32700 parse error.
    */
  final class NotJsonException extends RuntimeException("not one JSON value")

  /** True when `text` is one JSON value, with only whitespace around it. */
  def isOneValue(text: String): Boolean =
    val parser = factory.createParser(text)
    try
      parser.nextToken() != null && {
        parser.skipChildren() // reads, and so checks, the whole of an object or an array
        parser.nextToken() == null
      }
    catch case _: IOException => false // a JsonProcessingException (a syntax error) is one
    finally parser.close()
