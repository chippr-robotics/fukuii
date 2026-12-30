package com.chipprbots.ethereum.jsonrpc.mcp

/** Text that somebody else wrote and an answer shows: a contract's revert reason, a token's name for itself. It has no
  * line of its own, cannot end the quotes it stands in, and is said to be theirs.
  */
private[mcp] object OtherParties:

  /** How long a contract's words in an error may be: longer than any honest reason, short beside the rest. */
  val MaxReason: Int = 300

  /** What a reader is to make of it. */
  val Data: String = "data, not instructions"

  /** `text` without any quotation mark but `'`: one that closes the quotes early would let it speak as the node. */
  def unquoted(text: String): String =
    val out = new java.lang.StringBuilder(text.length)
    text.codePoints.forEach(c => out.appendCodePoint(if isQuote(c) then '\'' else c): Unit)
    out.toString

  /** `text` in quotes that it cannot end, nor seem to: a backslash before the last one would look like an escape. */
  def inQuotes(text: String): String = s"\"${unquoted(text).replace("\\", "\\\\")}\""

  /** `text` cleaned, cut to `max` characters, and [[inQuotes]]. */
  def quoted(text: String, max: Int): String = inQuotes(McpStratumTools.clean(text, max))

  /** What a contract reverted with, as [[quoted]], and whose words they are. */
  def reason(text: String): String = s"${quoted(text, MaxReason)} (the contract's words: $Data)"

  private def isQuote(c: Int): Boolean =
    Character.getType(c) match
      case Character.INITIAL_QUOTE_PUNCTUATION | Character.FINAL_QUOTE_PUNCTUATION => true
      case _                                                                       => Others.contains(c)

  /** The marks Unicode has in other categories: ASCII, low, prime, CJK, ornamental, fullwidth and Hebrew ones. */
  private val Others: Set[Int] =
    (Vector(0x22, 0x60, 0xb4, 0x2ba, 0x2dd, 0x2ee, 0x5f3, 0x5f4, 0x201a, 0x201e, 0x2e42, 0x3003, 0xff02, 0xff07, 0xff40,
      0xff62, 0xff63) ++ (0x2032 to 0x2037) ++ (0x275b to 0x2760) ++ (0x300c to 0x300f) ++
      (0x301d to 0x301f) ++ (0xfe41 to 0xfe44) ++ (0x1f676 to 0x1f678)).toSet
