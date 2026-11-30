package com.chipprbots.ethereum.rlp

import java.nio.ByteBuffer

import scala.annotation.switch
import scala.annotation.tailrec
import scala.collection.mutable

/** Recursive Length Prefix (RLP) encoding. <p> The purpose of RLP is to encode arbitrarily nested arrays of binary
  * data, and RLP is the main encoding method used to serialize objects in Ethereum. The only purpose of RLP is to
  * encode structure; encoding specific atomic data types (eg. strings, integers, floats) is left up to higher-order
  * protocols; in Ethereum the standard is that integers are represented in big endian binary form. If one wishes to use
  * RLP to encode a dictionary, the two suggested canonical forms are to either use &#91;&#91;k1,v1],[k2,v2]...] with
  * keys in lexicographic order or to use the higher-level Patricia Tree encoding as Ethereum does. <p> The RLP encoding
  * function takes in an item. An item is defined as follows: <p>
  *   - A string (ie. byte array) is an item - A list of items is an item <p> For example, an empty string is an item,
  *     as is the string containing the word "cat", a list containing any number of strings, as well as more complex
  *     data structures like ["cat",["puppy","cow"],"horse",[[]],"pig",[""],"sheep"]. Note that in the context of the
  *     rest of this article, "string" will be used as a synonym for "a certain number of bytes of binary data"; no
  *     special encodings are used and no knowledge about the content of the strings is implied. <p> See:
  *     https://github.com/ethereum/wiki/wiki/%5BEnglish%5D-RLP
  */

private[rlp] object RLP:

  /** Reason for threshold according to Vitalik Buterin:
    *   - 56 bytes maximizes the benefit of both options
    *   - if we went with 60 then we would have only had 4 slots for long strings so RLP would not have been able to
    *     store objects above 4gb
    *   - if we went with 48 then RLP would be fine for 2^128 space, but that's way too much
    *   - so 56 and 2^64 space seems like the right place to put the cutoff
    *   - also, that's where Bitcoin's varint does the cutof
    */
  private val SizeThreshold: Int = 56

  /** Allow for content up to size of 2&#94;64 bytes *
    */
  private val MaxItemLength: Double = Math.pow(256, 8)

  /** Maximum nesting depth accepted by [[rawDecode]].
    *
    * Decoding a list recurses one JVM stack frame per level of nesting, and nothing else bounds that depth: a peer can
    * send up to [[com.chipprbots.ethereum.network.rlpx.MessageCodec.MaxDecompressedLength]] (16 MB) of a byte such as
    * `0xc1`, which is millions of nested single-element lists. That overflows the call stack, and a
    * `StackOverflowError` is a `VirtualMachineError`, which `scala.util.Try` (and `scala.util.control.NonFatal`) does
    * NOT catch, so it escapes every decode call site and, with Pekko's default `jvm-exit-on-fatal-error = on`, takes
    * the whole node down.
    *
    * The cap turns that into an ordinary [[RLPException]], which the decode call sites already handle by dropping the
    * message or the peer. 64 is far above every structure fukuii decodes — the deepest block RLP across the entire
    * execution-spec Amsterdam corpus (72,613 blocks) is 4 deep, and an EIP-7928 block access list is 6 — and far below
    * the ~1,000-level overflow threshold on the node's 1 MB (`-Xss1M`) dispatcher stack.
    */
  private[rlp] val MaxNestingDepth: Int = 64

  /** RLP encoding rules are defined as follows: */

  /*
   * For a single byte whose value is in the [0x00, 0x7f] range, that byte is
   * its own RLP encoding.
   */

  /** [0x80] If a string is 0-55 bytes long, the RLP encoding consists of a single byte with value 0x80 plus the length
    * of the string followed by the string. The range of the first byte is thus [0x80, 0xb7].
    */
  private val OffsetShortItem: Int = 0x80

  /** [0xb7] If a string is more than 55 bytes long, the RLP encoding consists of a single byte with value 0xb7 plus the
    * length of the length of the string in binary form, followed by the length of the string, followed by the string.
    * For example, a length-1024 string would be encoded as \xb9\x04\x00 followed by the string. The range of the first
    * byte is thus [0xb8, 0xbf].
    */
  private val OffsetLongItem: Int = 0xb7

  /** [0xc0] If the total payload of a list (i.e. the combined length of all its items) is 0-55 bytes long, the RLP
    * encoding consists of a single byte with value 0xc0 plus the length of the list followed by the concatenation of
    * the RLP encodings of the items. The range of the first byte is thus [0xc0, 0xf7].
    */
  private val OffsetShortList: Int = 0xc0

  /** [0xf7] If the total payload of a list is more than 55 bytes long, the RLP encoding consists of a single byte with
    * value 0xf7 plus the length of the length of the list in binary form, followed by the length of the list, followed
    * by the concatenation of the RLP encodings of the items. The range of the first byte is thus [0xf8, 0xff].
    */
  private val OffsetLongList = 0xf7

  /** This functions decodes an RLP encoded Array[Byte] without converting it to any specific type. This method should
    * be faster (as no conversions are done)
    *
    * @param data
    *   RLP Encoded instance to be decoded
    * @return
    *   A RLPEncodeable
    * @throws RLPException
    *   if there is any error
    */
  private[rlp] def rawDecode(data: Array[Byte]): RLPEncodeable = decodeWithPos(data, 0, 0)._1

  /** As [[rawDecode]], but the input must hold exactly one item: bytes after it are an error, as go-ethereum's
    * `rlp.DecodeBytes` refuses them (ErrMoreThanOneValue). [[rawDecode]] ignores them, as `rlp.NewStream` does for a
    * p2p message, an EIP-8 handshake body or a discovery packet, so use this one where go-ethereum decodes a byte slice
    * with `DecodeBytes`: a transaction, a typed-transaction or typed-receipt payload.
    *
    * @throws RLPException
    *   if the input is not exactly one canonically encoded item
    */
  private[rlp] def rawDecodeExact(data: Array[Byte]): RLPEncodeable =
    val (item, end) = decodeWithPos(data, 0, 0)
    if end != data.length then
      throw RLPException(s"input contains more than one value (${data.length - end} bytes after the first item)")
    item

  /** This function encodes an RLPEncodeable instance
    *
    * @param input
    *   RLP Instance to be encoded
    * @return
    *   A byte array with item encoded
    */
  private[rlp] def encode(input: RLPEncodeable): Array[Byte] =
    input match
      case list: RLPList =>
        // Spec 007 US3 / T020 (FR-010-gated): build the concatenated item payload in a single
        // sized buffer instead of `foldLeft(Array())(_ ++ _)`, which reallocated and recopied the
        // whole accumulator per item (O(n^2) in list size). Byte-identical: items are encoded in
        // the same order and the same `encodeLength(payloadLen, OffsetShortList) ++ payload` prefix
        // is applied. Two passes: encode each item once (cached), sum lengths, then arraycopy.
        val encodedItems = list.items.map(encode)
        var contentLen = 0
        encodedItems.foreach(contentLen += _.length)
        val header = encodeLength(contentLen, OffsetShortList)
        val out = new Array[Byte](header.length + contentLen)
        System.arraycopy(header, 0, out, 0, header.length)
        var pos = header.length
        encodedItems.foreach { item =>
          System.arraycopy(item, 0, out, pos, item.length)
          pos += item.length
        }
        out
      case value: RLPValue =>
        val inputAsBytes = value.bytes
        if inputAsBytes.length == 1 && (inputAsBytes(0) & 0xff) < 0x80 then inputAsBytes
        else encodeLength(inputAsBytes.length, OffsetShortItem) ++ inputAsBytes
      case PrefixedRLPEncodable(prefix, prefixedRLPEncodeable) =>
        prefix +: encode(prefixedRLPEncodeable)

  /** This function transform a byte into byte array
    *
    * @param singleByte
    *   to encode
    * @return
    *   encoded bytes
    */
  private[rlp] def byteToByteArray(singleByte: Byte): Array[Byte] =
    if (singleByte & 0xff) == 0 then Array.empty[Byte]
    else Array[Byte](singleByte)

  /** This function converts a short value to a big endian byte array of minimal length
    *
    * @param singleShort
    *   value to encode
    * @return
    *   encoded bytes
    */
  private[rlp] def shortToBigEndianMinLength(singleShort: Short): Array[Byte] =
    if (singleShort & 0xff) == singleShort then byteToByteArray(singleShort.toByte)
    else Array[Byte]((singleShort >> 8 & 0xff).toByte, (singleShort >> 0 & 0xff).toByte)

  /** This function converts an int value to a big endian byte array of minimal length
    *
    * @param singleInt
    *   value to encode
    * @return
    *   encoded bytes
    */
  private[rlp] def intToBigEndianMinLength(singleInt: Int): Array[Byte] =
    if singleInt == (singleInt & 0xff) then byteToByteArray(singleInt.toByte)
    else if singleInt == (singleInt & 0xffff) then shortToBigEndianMinLength(singleInt.toShort)
    else if singleInt == (singleInt & 0xffffff) then
      Array[Byte]((singleInt >>> 16).toByte, (singleInt >>> 8).toByte, singleInt.toByte)
    else Array[Byte]((singleInt >>> 24).toByte, (singleInt >>> 16).toByte, (singleInt >>> 8).toByte, singleInt.toByte)

  /** This function converts from a big endian byte array of minimal length to an int value
    *
    * @param bytes
    *   encoded bytes
    * @return
    *   Int value
    * @throws RLPException
    *   If the value cannot be converted to a valid int
    */
  private[rlp] def bigEndianMinLengthToInt(bytes: Array[Byte]): Int =
    bigEndianMinLengthToInt(bytes, 0, bytes.length)

  /** Read a big-endian int from `data` at `offset` with `len` bytes, without allocating a slice. */
  private[rlp] def bigEndianMinLengthToInt(data: Array[Byte], offset: Int, len: Int): Int =
    (len: @switch) match
      case 0 => 0: Short
      case 1 => data(offset) & 0xff
      case 2 => ((data(offset) & 0xff) << 8) + (data(offset + 1) & 0xff)
      case 3 => ((data(offset) & 0xff) << 16) + ((data(offset + 1) & 0xff) << 8) + (data(offset + 2) & 0xff)
      case Integer.BYTES =>
        ((data(offset) & 0xff) << 24) + ((data(offset + 1) & 0xff) << 16) +
          ((data(offset + 2) & 0xff) << 8) + (data(offset + 3) & 0xff)
      case _ => throw RLPException("Bytes don't represent an int")

  /** Converts a int value into a byte array.
    *
    * @param value
    *   \- int value to convert
    * @return
    *   value with leading byte that are zeroes striped
    */
  private def intToBytesNoLeadZeroes(value: Int): Array[Byte] =
    ByteBuffer.allocate(Integer.BYTES).putInt(value).array().dropWhile(_ == (0: Byte))

  /** Integer limitation goes up to 2&#94;31-1 so length can never be bigger than MAX_ITEM_LENGTH
    */
  private def encodeLength(length: Int, offset: Int): Array[Byte] =
    if length < SizeThreshold then Array((length + offset).toByte)
    else if length < MaxItemLength && length > 0xff then
      val binaryLength: Array[Byte] = intToBytesNoLeadZeroes(length)
      (binaryLength.length + offset + SizeThreshold - 1).toByte +: binaryLength
    else if length < MaxItemLength && length <= 0xff then Array((1 + offset + SizeThreshold - 1).toByte, length.toByte)
    else throw RLPException("Input too long")

  /** This function calculates, based on RLP definition, the bounds of a single value.
    *
    * Only the canonical encoding of an item is accepted, with go-ethereum's rules (rlp/decode.go `Stream.readKind` and
    * the byte-string reads, rlp/raw.go `readKind`; core-geth's rlp package is the same code):
    *   - a single byte below 0x80 is its own encoding, so `81 00`..`81 7f` is an error (ErrCanonSize);
    *   - a string or list of fewer than 56 bytes has a short-form header, so a long-form header for one is an error,
    *     and so is a long-form length with a leading zero byte (ErrCanonSize);
    *   - an item may not run past the end of the input (ErrValueTooLarge). Running past the end of the enclosing list
    *     (ErrElemTooLarge) is checked by the list decoder.
    *
    * @param data
    *   An Array[Byte] containing the RLP item to be searched
    * @param pos
    *   Initial position to start searching
    * @return
    *   Item Bounds description
    * @throws RLPException
    *   if the item at `pos` is not canonically encoded or does not fit in `data`
    * @see
    *   [[com.chipprbots.ethereum.rlp.ItemBounds]]
    */
  private[rlp] def getItemBounds(data: Array[Byte], pos: Int): ItemBounds =
    if data.isEmpty then throw RLPException("Empty Data")
    else if pos < 0 || pos >= data.length then throw RLPException(ValueTooLarge)
    else
      val prefix: Int = data(pos) & 0xff
      if prefix == OffsetShortItem then ItemBounds(start = pos, end = pos, isList = false, isEmpty = true)
      else if prefix < OffsetShortItem then ItemBounds(start = pos, end = pos, isList = false)
      else if prefix <= OffsetLongItem then
        val length = prefix - OffsetShortItem
        if length == 1 && pos + 1 < data.length && (data(pos + 1) & 0xff) < OffsetShortItem then
          throw RLPException(s"$NonCanonicalSize: a byte below 0x80 must be encoded as itself")
        boundsWithin(data, pos + 1, length, isList = false)
      else if prefix < OffsetShortList then
        val lengthOfLength = prefix - OffsetLongItem
        boundsWithin(data, pos + 1 + lengthOfLength, longFormLength(data, pos, lengthOfLength), isList = false)
      else if prefix <= OffsetLongList then
        val length = prefix - OffsetShortList
        boundsWithin(data, pos + 1, length, isList = true)
      else
        val lengthOfLength = prefix - OffsetLongList
        boundsWithin(data, pos + 1 + lengthOfLength, longFormLength(data, pos, lengthOfLength), isList = true)

  private val NonCanonicalSize = "non-canonical size information"
  private val ValueTooLarge = "value size exceeds available input length"

  /** The bounds of a payload of `length` bytes starting at `start`, which must end within `data` (ErrValueTooLarge). */
  private def boundsWithin(data: Array[Byte], start: Int, length: Int, isList: Boolean): ItemBounds =
    if length > data.length - start then throw RLPException(ValueTooLarge)
    else ItemBounds(start = start, end = start + length - 1, isList = isList)

  /** The payload length of a long-form header at `pos` whose length takes `lengthOfLength` (1 to 8) bytes. The length
    * must be minimal, with no leading zero byte, and at least 56, below which the short form is the encoding
    * (ErrCanonSize). A length of more than four bytes is at least 2^32, beyond any input.
    */
  private def longFormLength(data: Array[Byte], pos: Int, lengthOfLength: Int): Int =
    if lengthOfLength >= data.length - pos then throw RLPException(ValueTooLarge)
    else if data(pos + 1) == 0 then throw RLPException(s"$NonCanonicalSize: leading zero byte in the length")
    else if lengthOfLength > Integer.BYTES then throw RLPException(ValueTooLarge)
    else
      var length = 0L
      var i = 1
      while i <= lengthOfLength do
        length = (length << 8) | (data(pos + i) & 0xff)
        i += 1
      if length < SizeThreshold then throw RLPException(s"$NonCanonicalSize: a length below 56 in the long form")
      else if length > Int.MaxValue then throw RLPException(ValueTooLarge)
      else length.toInt

  private def decodeWithPos(data: Array[Byte], pos: Int, depth: Int): (RLPEncodeable, Int) =
    if data.isEmpty then throw RLPException("data is too short")
    else
      getItemBounds(data, pos) match
        case ItemBounds(start, end, false, isEmpty) =>
          RLPValue(if isEmpty then Array.empty[Byte] else data.slice(start, end + 1)) -> (end + 1)
        case ItemBounds(start, end, true, _) =>
          if depth >= MaxNestingDepth then throw RLPException(s"RLP nesting depth exceeds maximum of $MaxNestingDepth")
          val items = decodeListRecursive(data, start, end + 1, Vector.newBuilder[RLPEncodeable], depth + 1)
          RLPList(items*) -> (end + 1)

  /** Decodes the items of a list, in order, into a `Vector` (#1675). Callers index decoded lists (`items(i)` in the
    * header, trie-node and transaction decoders) and walk them head/tail (`+:` extractors); a `Vector` makes both
    * effectively constant-time, where the immutable `Queue` this used to build made each `items(i)` O(i). Not an
    * `ArraySeq`: its `tail` copies, so the head/tail walks would become quadratic instead.
    *
    * The list's payload ends at `listEnd` (exclusive). An item that runs past it is an error (go-ethereum
    * ErrElemTooLarge), not the start of a read into whatever follows the list.
    */
  @tailrec
  private def decodeListRecursive(
      data: Array[Byte],
      pos: Int,
      listEnd: Int,
      acum: mutable.Builder[RLPEncodeable, Vector[RLPEncodeable]],
      depth: Int
  ): Vector[RLPEncodeable] =
    if pos == listEnd then acum.result()
    else
      val (decoded, decodedEnd) = decodeWithPos(data, pos, depth)
      if decodedEnd > listEnd then throw RLPException("element is larger than containing list")
      acum += decoded
      decodeListRecursive(data, decodedEnd, listEnd, acum, depth)

private case class ItemBounds(start: Int, end: Int, isList: Boolean, isEmpty: Boolean = false)
