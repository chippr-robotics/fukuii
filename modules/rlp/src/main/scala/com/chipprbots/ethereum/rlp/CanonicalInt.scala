package com.chipprbots.ethereum.rlp

/** Integer fields of consensus objects (transactions, block headers, withdrawals), decoded as go-ethereum's rlp package
  * decodes them (core-geth's is the same code):
  *   - a leading zero byte is not canonical (ErrCanonInt). That covers the single byte `00` as well: zero is the empty
  *     string `80`;
  *   - a value wider than its Go type is an error: `uint64` (rlp `Stream.uint`, errUintOverflow) takes at most 8 bytes,
  *     `uint256.Int` (rlp `ReadUint256`) at most 32, and `*big.Int` (rlp `decodeBigInt`) has no limit at decode;
  *   - a list is not an integer (ErrExpectedString).
  *
  * A single byte below 0x80 written as a one-byte string (`81 05`, ErrCanonSize) is refused by the reader before it
  * gets here.
  *
  * These rules are kept out of the shared `bigIntEncDec` / `longEncDec` codecs on purpose: those also read
  * fukuii-internal values, devp2p handshake and discovery fields, where go-ethereum's types differ.
  */
object CanonicalInt:

  /** go-ethereum `uint64`. */
  val Uint64Bytes: Int = 8

  /** holiman/uint256 `uint256.Int`. */
  val Uint256Bytes: Int = 32

  /** go-ethereum `*big.Int`: no width limit when decoding. */
  val Unbounded: Int = Int.MaxValue

  /** The integer in `item`, which must be a byte string of at most `maxBytes` bytes with no leading zero byte.
    *
    * @throws RLPException
    *   naming `field` if it is not
    */
  def decode(item: RLPEncodeable, field: => String, maxBytes: Int): BigInt =
    item match
      case RLPValue(bytes) => decodeBytes(bytes, field, maxBytes)
      case other           => RLPException.decodeError(field, "expected a byte string, got a list", List(other))

  /** As [[decode]], for the bytes of a byte string already taken out of its item. */
  def decodeBytes(bytes: Array[Byte], field: => String, maxBytes: Int): BigInt =
    if bytes.length > maxBytes then
      RLPException.decodeError(field, s"integer of ${bytes.length} bytes is wider than $maxBytes bytes")
    else if bytes.isEmpty then BigInt(0)
    else if bytes(0) == 0 then RLPException.decodeError(field, "non-canonical integer: leading zero byte")
    else BigInt(1, bytes)
