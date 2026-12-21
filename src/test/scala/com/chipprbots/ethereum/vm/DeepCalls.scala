package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.Fixtures.Blocks as BlockFixtures
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.vm.MockWorldState.*

/** Executions as deep as the EVM allows, one per kind of frame (B-1054): a contract that enters itself, by CALL,
  * CALLCODE, DELEGATECALL or STATICCALL, or creates a contract with its own code as the init code, by CREATE or
  * CREATE2, until the frame at depth [[EvmConfig.MaxCallDepth]] is refused its next one. `CallPrecompile` also calls
  * SHA-256 (0x02) at every depth, so that the deepest frame runs a precompile. ETC Mystique rules (EIP-150's 63/64,
  * CREATE2 and STATICCALL), with gas enough for 1,025 frames.
  */
object DeepCalls:

  enum Kind(val code: String):
    // PUSH1 0 x5, ADDRESS, GAS, CALL, STOP
    case Call extends Kind("60006000600060006000305af100")
    // PUSH1 0 x5, ADDRESS, GAS, CALLCODE, STOP
    case CallCode extends Kind("60006000600060006000305af200")
    // PUSH1 0 x4, ADDRESS, GAS, DELEGATECALL, STOP
    case DelegateCall extends Kind("6000600060006000305af400")
    // PUSH1 0 x4, ADDRESS, GAS, STATICCALL, STOP
    case StaticCall extends Kind("6000600060006000305afa00")
    // CODESIZE, PUSH1 0, PUSH1 0, CODECOPY (its own code to memory 0), CODESIZE, PUSH1 0, PUSH1 0, CREATE, STOP
    case Create extends Kind("3860006000393860006000f000")
    // as Create, with a salt of 0 pushed first, and CREATE2
    case Create2 extends Kind("38600060003960003860006000f500")
    // STATICCALL SHA-256 (0x02) with 32 bytes in and out, POP, then as Call
    case CallPrecompile extends Kind("602060006020600060025afa5060006000600060006000305af100")

  val Owner: Address = Address(0xdee9)
  val Caller: Address = Address(0xca11)

  /** Gas for 1,025 frames under the 63/64 rule: each frame keeps a 64th of what it has, so the first needs about
    * 64^1025 / 63^1025 (about 10^7) times what the deepest uses.
    */
  val StartGas: BigInt = BigInt(10).pow(16)

  val config: EvmConfig = EvmConfig.MystiqueConfigBuilder(Fixtures.blockchainConfig)

  val header: BlockHeader =
    BlockFixtures.ValidBlock.header.copy(number = BlockNumber(Fixtures.MystiqueBlockNumber))

  def context(kind: Kind): PC =
    val code = ByteString(Hex.decode(kind.code))
    val world = MockWorldState()
      .saveAccount(Caller, Account(balance = UInt256(1000), nonce = 1))
      .saveAccount(Owner, Account(nonce = 1))
      .saveCode(Owner, code)
    ProgramContext(
      callerAddr = Caller,
      originAddr = Caller,
      recipientAddr = Some(Owner),
      gasPrice = 1,
      startGas = StartGas,
      inputData = ByteString.empty,
      value = UInt256.Zero,
      endowment = UInt256.Zero,
      doTransfer = false,
      blockHeader = header,
      callDepth = 0,
      world = world,
      initialAddressesToDelete = Set(),
      evmConfig = config,
      originalWorld = world,
      warmAddresses = Set(Caller, Owner),
      warmStorage = Set.empty
    )

  /** The deepest call depth at which an instruction ran. Written on the thread that runs the execution and read after
    * it has returned to the caller.
    */
  final class DepthTracer extends ExecutionTracer:
    @volatile var deepest: Int = -1
    override def onStepStart[W <: WorldStateProxy[W, S], S <: Storage[S]](
        opCode: OpCode,
        state: ProgramState[W, S]
    ): Unit =
      if state.env.callDepth > deepest then deepest = state.env.callDepth
    def getResult: org.json4s.JValue = org.json4s.JInt(deepest)

  /** `kind`, through [[VM.run]]: on an EVM thread. */
  def run(kind: Kind, tracer: DepthTracer): PR =
    new VM[MockWorldState, MockStorage](Some(tracer)).run(context(kind))

  /** `kind` on the calling thread's own stack, as [[VM.run]] ran before B-1054: for the measurement of what a stack
    * must hold.
    */
  def runHere(kind: Kind, tracer: Option[DepthTracer]): PR =
    new VM[MockWorldState, MockStorage](tracer).runTopLevel(context(kind))
