package com.chipprbots.ethereum.jsonrpc.mcp

import org.json4s.JsonAST.*

/** What the text of an answer explains and its structure does not: a client may show either alone. */
private[mcp] object AnswerProse:

  /** The prose of `text`, three words or more in a row, that no value of `json` has. `labels` are the text's words for
    * what the structure has as a field.
    */
  def unexplained(text: String, json: JValue, labels: Set[String]): List[String] =
    def strings(v: JValue): List[String] = v match
      case JString(s)  => List(s.toLowerCase)
      case JArray(vs)  => vs.flatMap(strings)
      case JObject(fs) => fs.flatMap((_, f) => strings(f))
      case _           => Nil
    val told = strings(json)
    """(?<!\w)[A-Za-z][A-Za-z']*(?:,? [A-Za-z][A-Za-z']*){2,}""".r
      .findAllIn(text)
      .toList
      .filterNot(p => labels.contains(p) || told.exists(_.contains(p.toLowerCase)))
