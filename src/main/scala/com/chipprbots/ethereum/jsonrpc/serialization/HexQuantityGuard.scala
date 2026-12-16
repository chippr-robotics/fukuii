package com.chipprbots.ethereum.jsonrpc.serialization

/** A bound on the length of a hex quantity read from a request, checked before it is converted to a number: the
  * conversion of a long hex string costs more than linear time in its length, so a request could make the node spend
  * seconds on one string. go-ethereum's hexutil refuses the same input ("hex number > 256 bits").
  */
object HexQuantityGuard:

  /** The most hex digits of a quantity: 64 digits are 256 bits, the widest value the protocol carries. */
  val MaxDigits: Int = 64

  /** The most digits of a decimal quantity read as a number: 2^256 has 78, 80 leaves a little room for a sign. */
  val MaxDecimalDigits: Int = 80

  /** The message of the refusal, as go-ethereum words it. */
  val Message: String = "hex number > 256 bits"

  /** True when `hex` (with or without its `0x` or `0X` prefix) has at most [[MaxDigits]] digits. */
  def withinBits(hex: String): Boolean =
    val prefix = if hex.startsWith("0x") || hex.startsWith("0X") then 2 else 0
    hex.length - prefix <= MaxDigits

  /** `digits` (no prefix) as a quantity; an empty string is zero, as the Engine API reads it. A string past the bound
    * is a `NumberFormatException`, as a string that is not hex is.
    */
  def parseDigits(digits: String): BigInt =
    if digits.length > MaxDigits then throw new NumberFormatException(Message)
    else if digits.isEmpty then BigInt(0)
    else BigInt(digits, 16)
