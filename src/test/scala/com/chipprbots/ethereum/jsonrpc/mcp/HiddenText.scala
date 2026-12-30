package com.chipprbots.ethereum.jsonrpc.mcp

import org.scalatest.matchers.should.Matchers

/** Text with characters that are not drawn: a right-to-left override, a zero-width space, a tag character and an
  * unassigned place beside the tags, a variation selector, the grapheme joiner, a Hangul filler, a line separator and an
  * escape sequence.
  */
object HiddenText extends Matchers:
  private val hidden: List[Int] = List(0x202e, 0x200b, 0xe0041, 0xe0002, 0xfe0f, 0x034f, 0x3164, 0x2028, 0x1b)

  /** Each of them, between two words. */
  object In:
    def apply(word: String): String = hidden.map(cp => s"$word${Character.toString(cp)}").mkString + word

  def noneIn(shown: String): Unit = shown.codePoints.toArray.toSet.intersect(hidden.toSet) shouldBe empty: Unit
