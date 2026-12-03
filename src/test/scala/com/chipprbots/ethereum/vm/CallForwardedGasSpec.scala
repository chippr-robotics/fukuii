package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import scala.collection.mutable.ArrayBuffer

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.Assembly.*

/** Spec 021 S4, RP-5 B1 (Critical) and forge-1 (T090's tests-first part): the gas a CALL forwards is fixed from the
  * memory size BEFORE the step expands its regions.
  *
  * `calcStartGas` recomputes the memory cost from `state.memory.size` inside `CallOp.exec`, and the 63/64 cap of the
  * forwarded gas depends on it (go-ethereum and core-geth fix `callGasTemp` before `mem.Resize`). On the immutable
  * `Memory` that size is the pre-step one by construction. With a mutable buffer, an expansion of the in region before
  * that line would make the memory term 0 and forward up to (memory cost - memory cost / 64) more gas.
  *
  * Each row: the caller has written nothing, then CALLs (or DELEGATECALLs) GasReporter, whose first opcode is GAS, with
  * an in region of 2,048 bytes (expansion cost 200 gas: over the 64 forge-1 asks for) and an out region disjoint from,
  * nested in, or equal to the in region. The reported gas is the forwarded gas less GAS's 2:
  *   - from EIP-150 (ETH Tangerine Whistle, ETC 2,500,000): the request is MaxValue, so the child gets the 63/64 cap of
  *     what is left after the access charge and the memory cost, both computed from the pre-step size;
  *   - ETC Frontier and Homestead and ETH Frontier (no cap, `gasCap` returns the request): a request of 50,000 arrives
  *     exactly, whatever the memory term (forge-1's non-regression rows).
  *
  * A pin, green on S3's tip and after; the values also land in `src/test/resources/spec021/call-forwarded-gas.txt`.
  */
// scalastyle:off magic.number
class CallForwardedGasSpec extends AnyFunSuite with Matchers:
  import MemoryRowHarness.*

  private val InSize = 0x800L
  private val StartGas: BigInt = 1_000_000

  private val regions: Seq[(String, Long, Long)] = Seq(
    ("disjoint", 0x1000L, 32L),
    ("nested", 0x100L, 32L),
    ("equal", 0L, InSize)
  )

  /** The call, then the reported gas (the first word of the out region) returned. */
  private def code(op: CallOp, outOffset: Long, outSize: Long, request: BigInt): ByteString =
    program(
      callOp(op, GasReporter, 0, InSize, outOffset, outSize, gas = request),
      Seq(POP),
      push4(outOffset) :+ MLOAD,
      push4(0x3000) :+ MSTORE,
      push4(32) ++ push4(0x3000) :+ RETURN
    )

  /** The pushes before the call: seven for CALL, six for DELEGATECALL, 3 gas each. */
  private def pushGas(op: CallOp): BigInt = if op == DELEGATECALL then 18 else 21

  private def expected(chain: Chain, op: CallOp, outOffset: Long, outSize: Long, request: BigInt): BigInt =
    val config = chain.config
    if config.subGasCapDivisor.isEmpty then request - 2
    else
      val st = PinHarness.state(config, chain.header, world = world(ByteString.empty))
      val access = OpCode.addressAccessCost(st, GasReporter)(_.G_call, _.G_cold_account_access, _.G_warm_storage_read)
      val memCost =
        config
          .calcMemCost(0, UInt256.Zero, UInt256(InSize))
          .max(config.calcMemCost(0, UInt256(outOffset), UInt256(outSize)))
      assert(memCost >= 64, s"$chain: the in region's expansion must cost at least 64 gas (forge-1), got $memCost")
      val left = StartGas - pushGas(op) - access - memCost
      request.min(config.gasCap(left)) - 2

  private val capped = Seq(EthTangerineWhistle, EthBerlin, EthOsaka, EtcPostEip150, EtcAtlantis, EtcMagneto, EtcOlympia)
  private val uncapped = Seq(EthFrontier, EtcFrontier, EtcHomestead)

  private val lines = ArrayBuffer.empty[String]

  test("B1: a CALL whose in region expands memory forwards the gas fixed from the pre-step size", VMTest) {
    for chain <- capped ++ uncapped; op <- Seq(CALL, DELEGATECALL) if chain.config.opCodeFor(op.code).isDefined do
      for (name, outOffset, outSize) <- regions do
        withClue(s"$chain $op $name: ") {
          val request = if chain.config.subGasCapDivisor.isDefined then pow2(256) - 1 else BigInt(50_000)
          val r = runFrame(chain, code(op, outOffset, outSize, request), gas = StartGas)
          r.error shouldBe None
          val reported = BigInt(1, r.returnData.toArray)
          reported shouldBe expected(chain, op, outOffset, outSize, request)
          lines += s"B1 $op $name @ $chain | child GAS = $reported"
        }
  }

  test("B1: the forwarded gas equals the golden captured on S3's tip", VMTest) {
    assert(lines.nonEmpty)
    PinHarness.assertGolden("spec021/call-forwarded-gas.txt", lines.mkString("", "\n", "\n"))
  }
