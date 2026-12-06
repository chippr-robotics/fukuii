package com.chipprbots.ethereum.vm

import org.scalacheck.Gen
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*

/** The word stack (spec 021 S3; data-model §5, contracts/word-stack.md §1–§3) against a model: the Vector-backed
  * `Stack` it ultimately replaces, held immutably, top at the end.
  *
  *   - W08: `equals`, `hashCode` and `toString` (and `toSeq`, `size`, every accessor) match the model over random
  *     operation sequences that run past both ends of the stack.
  *   - W09: growth from the 16-word initial capacity to 1,024 words, and the overflow at `maxSize`.
  *   - W10: the lenient behaviour of before: pop of an empty stack gives `Zero`, a push onto a full one is ignored.
  *   - W02: DUP then mutating the copy leaves the source unchanged; W03: DUP16, SWAP16 and EIP-8024's depths.
  *   - beacon 6: a `toSeq`, `peek` or `snapshot()` result is unchanged by later mutation of the stack.
  *   - the EIP-8037 checkpoint: rollback restores exactly the words and the size.
  */
class StackSpec extends AnyFunSuite with Matchers with ScalaCheckPropertyChecks:

  private val uint256Gen: Gen[UInt256] = Generators.getUInt256Gen()

  /** The model: the Vector-backed Stack, verbatim in its semantics, returning new values. */
  final class VectorStack(val underlying: Vector[UInt256], val maxSize: Int):
    def pop(): (UInt256, VectorStack) = underlying.lastOption match
      case Some(word) => (word, VectorStack(underlying.dropRight(1), maxSize))
      case None       => (UInt256.Zero, this)
    def drop(n: Int): VectorStack =
      if n >= 0 && n <= underlying.length then VectorStack(underlying.dropRight(n), maxSize) else this
    def push(word: UInt256): VectorStack =
      val updated = underlying :+ word
      if updated.length <= maxSize then VectorStack(updated, maxSize) else this
    def push(words: Seq[UInt256]): VectorStack =
      val updated = underlying ++ words
      if updated.length > maxSize then this else VectorStack(updated, maxSize)
    def dup(i: Int): VectorStack =
      val j = underlying.length - i - 1
      if i < 0 || i >= underlying.length || underlying.length >= maxSize then this
      else VectorStack(underlying :+ underlying(j), maxSize)
    def swap(i: Int): VectorStack =
      val j = underlying.length - i - 1
      if i <= 0 || i >= underlying.length then this
      else VectorStack(underlying.updated(j, underlying.last).init :+ underlying(j), maxSize)
    def exchange(i: Int, j: Int): VectorStack =
      val n = underlying.length
      if i < 0 || j <= i || j >= n then this
      else
        val (a, b) = (n - 1 - i, n - 1 - j)
        VectorStack(underlying.updated(a, underlying(b)).updated(b, underlying(a)), maxSize)
    def size: Int = underlying.size
    def toSeq: Seq[UInt256] = underlying.reverse
    def peek(i: Int): UInt256 = if i >= 0 && i < size then toSeq(i) else UInt256.Zero
    override def hashCode(): Int = underlying.hashCode
    override def toString: String = underlying.reverse.mkString("Stack(", ",", ")")

  sealed private trait Op
  private case object Pop extends Op
  final private case class Drop(n: Int) extends Op
  final private case class Push(word: UInt256) extends Op
  final private case class PushAll(words: List[UInt256]) extends Op
  final private case class Dup(i: Int) extends Op
  final private case class Swap(i: Int) extends Op
  final private case class Exchange(i: Int, j: Int) extends Op

  private def assertMatches(stack: Stack, model: VectorStack): Unit =
    stack.toSeq shouldEqual model.toSeq
    stack.size shouldEqual model.size
    stack.maxSize shouldEqual model.maxSize
    stack.hashCode shouldEqual model.hashCode
    stack.toString shouldEqual model.toString
    for i <- -1 to model.size do
      val w = model.peek(i)
      stack.peek(i) shouldEqual w
      stack.isZeroAt(i) shouldEqual w.isZero
      stack.int31At(i) shouldEqual w.toInt
      stack.isValidIntAt(i) shouldEqual w.isValidInt
      stack.byteSizeAt(i) shouldEqual w.byteSize
      stack.addressAt(i) shouldEqual Address(w)

  test("W08 behaves exactly as the Vector model over random operation sequences", UnitTest, VMTest) {
    // indices and counts run past both ends of the stack, and the capacity is small enough to be hit
    val opGen: Gen[Op] = Gen.oneOf(
      Gen.const(Pop),
      Gen.choose(-2, 20).map(Drop(_)),
      uint256Gen.map(Push(_)),
      Generators.getListGen(0, 6, uint256Gen).map(PushAll(_)),
      Gen.choose(-2, 20).map(Dup(_)),
      Gen.choose(-2, 20).map(Swap(_)),
      for i <- Gen.choose(-2, 20); j <- Gen.choose(-2, 20) yield Exchange(i, j)
    )
    val caseGen = for
      maxSize <- Gen.choose(0, 40)
      ops <- Gen.listOfN(60, opGen)
    yield (maxSize, ops)

    forAll(caseGen, minSuccessful(2000)) { case (maxSize, ops) =>
      val stack = Stack.empty(maxSize)
      ops.foldLeft(VectorStack(Vector.empty, maxSize)) { (model, op) =>
        val next = op match
          case Pop =>
            val (w, m) = model.pop()
            stack.pop() shouldEqual w
            m
          case Drop(n) =>
            stack.drop(n)
            model.drop(n)
          case Push(word) =>
            stack.push(word)
            model.push(word)
          case PushAll(words) =>
            stack.push(words)
            model.push(words)
          case Dup(i) =>
            stack.dup(i)
            model.dup(i)
          case Swap(i) =>
            stack.swap(i)
            model.swap(i)
          case Exchange(i, j) =>
            stack.exchange(i, j)
            model.exchange(i, j)
        assertMatches(stack, next)
        next
      }
    }
  }

  test("W08 equals is value equality over the live words, ignoring maxSize and dropped words", UnitTest, VMTest) {
    forAll(Generators.getListGen(0, 30, uint256Gen), uint256Gen) { (words, extra) =>
      val a = Stack.of(words*)
      val b = Stack.empty(64)
      b.push(words)
      a shouldEqual b
      a.hashCode shouldEqual b.hashCode
      // a word pushed and dropped again leaves garbage beyond the top that equality must not see
      b.push(extra)
      b.drop(1)
      a shouldEqual b
      if words.nonEmpty then
        b.drop(1)
        b.push(extra)
        (a == b) shouldBe (words.last == extra)
    }
  }

  test("W09 growth from 16 words to 1,024, and the overflow at maxSize", UnitTest, VMTest) {
    val stack = Stack.empty()
    var model = VectorStack(Vector.empty, Stack.DefaultMaxSize)
    for i <- 1 to Stack.DefaultMaxSize do
      val w = UInt256(BigInt(i) << (i % 200))
      stack.push(w)
      model = model.push(w)
      if Set(15, 16, 17, 32, 33, 64, 65, 512, 513, 1023, 1024)(i) then assertMatches(stack, model)
    stack.size shouldBe 1024
    // a push onto a full stack is ignored (W10), and so is a dup
    stack.push(UInt256.MaxValue)
    stack.dup(0)
    assertMatches(stack, model)
    // and it drains back to empty, every word intact
    for i <- Stack.DefaultMaxSize to 1 by -1 do stack.pop() shouldBe UInt256(BigInt(i) << (i % 200))
    stack.size shouldBe 0
  }

  test("W09 a small maxSize caps the capacity; maxSize 0 holds nothing", UnitTest, VMTest) {
    val small = Stack.empty(3)
    (1 to 5).foreach(i => small.push(UInt256(i)))
    small.toSeq shouldBe Seq(UInt256(3), UInt256(2), UInt256(1))
    val none = Stack.empty(0)
    none.push(UInt256.One)
    none.size shouldBe 0
    none.pop() shouldBe UInt256.Zero
  }

  test("W10 lenient as before: pop of an empty stack gives Zero and changes nothing", UnitTest, VMTest) {
    val stack = Stack.empty()
    stack.pop() shouldBe UInt256.Zero
    stack.size shouldBe 0
    stack.drop(1)
    stack.size shouldBe 0
    stack.peek(0) shouldBe UInt256.Zero
    stack.isZeroAt(5) shouldBe true
  }

  test("W02 DUP then mutating the copy leaves the source unchanged", UnitTest, VMTest) {
    forAll(Generators.getListGen(1, 20, uint256Gen), Gen.choose(0, 19)) { (words, k) =>
      val stack = Stack.of(words*)
      val i = k % words.size
      val source = stack.peek(i)
      stack.dup(i)
      stack.peek(0) shouldBe source
      // overwrite the copy with an in-place kernel (NOT): the source slot keeps its word
      stack.notInPlace()
      stack.peek(0) shouldBe ~source
      stack.peek(i + 1) shouldBe source
      stack.drop(1)
      stack.toSeq shouldBe words.reverse
    }
  }

  test("W03 DUP16, SWAP16, and DUPN, SWAPN and EXCHANGE at the depths EIP-8024 allows", UnitTest, VMTest) {
    val words = (1 to 300).map(i => UInt256(BigInt(i) << 100))
    def model = VectorStack(words.toVector, Stack.DefaultMaxSize)
    def fresh = Stack.of(words*)
    for i <- Seq(15, 16, 17, 234) do // DUP16 is dup(15); DUPN n = 17..235 is dup(n - 1)
      val s = fresh
      s.dup(i)
      assertMatches(s, model.dup(i))
    for i <- Seq(16, 17, 235) do // SWAP16 is swap(16); SWAPN n = 17..235 is swap(n)
      val s = fresh
      s.swap(i)
      assertMatches(s, model.swap(i))
    for (n, m) <- Seq((1, 2), (1, 28), (14, 15), (9, 16)) do // EXCHANGE: 1 <= n < m <= 29
      val s = fresh
      s.exchange(n, m)
      assertMatches(s, model.exchange(n, m))
  }

  test("beacon 6: toSeq, peek and snapshot are unchanged by later mutation of the stack", UnitTest, VMTest) {
    forAll(Generators.getListGen(1, 20, uint256Gen), uint256Gen) { (words, other) =>
      val stack = Stack.of(words*)
      val seq = stack.toSeq
      val top = stack.peek(0)
      val snap = stack.snapshot()
      val expected = words.reverse
      stack.drop(1)
      stack.push(other)
      stack.dup(0)
      stack.swap(1)
      seq shouldBe expected
      top shouldBe words.last
      snap.toSeq shouldBe expected
      // and the snapshot is a stack of its own: mutating it leaves the original alone
      val now = stack.toSeq
      snap.push(UInt256.MaxValue)
      snap.drop(3)
      stack.toSeq shouldBe now
    }
  }

  test("the EIP-8037 checkpoint: rollback restores exactly the operands and the size", UnitTest, VMTest) {
    forAll(Generators.getListGen(2, 20, uint256Gen), Gen.choose(1, 7), uint256Gen) { (words, n, pushed) =>
      val stack = Stack.of(words*)
      val before = stack.toSeq
      val delta = math.min(n, words.size)
      stack.checkpoint(delta)
      stack.drop(delta) // exec consumes its operands...
      stack.push(pushed) // ...and pushes a result
      stack.rollback()
      stack.toSeq shouldBe before
      // a second rollback without a new checkpoint changes nothing
      stack.push(pushed)
      stack.rollback()
      stack.toSeq shouldBe (pushed +: before)
    }
  }

  test("Stack.of takes the words bottom first, as push(Seq) does", UnitTest, VMTest) {
    Stack.of(UInt256(1), UInt256(2), UInt256(3)).toSeq shouldBe Seq(UInt256(3), UInt256(2), UInt256(1))
    Stack.of().size shouldBe 0
    Stack.of(UInt256(7)).maxSize shouldBe Stack.DefaultMaxSize
  }
