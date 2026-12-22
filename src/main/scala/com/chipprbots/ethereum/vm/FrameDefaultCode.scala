package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.StorageKey
import com.chipprbots.ethereum.domain.UInt256

/** EIP-8141's protocol default code (execution-specs `forks/bogota/vm/frame_interpreter.py` at
  * tests-hegota-devnet@v1.0.0): what a frame runs at a target that has no code, or that is a _keyed account_
  * ([[isKeyed]]). It is evaluated natively; no account holds it.
  *
  * Its key is the account's own address under the secp256k1 verifier, or, for a keyed account, `verifier (20) || k (1)
  * \|| key (k)` in the account's storage from [[KeySlot]] on, padded right to whole words. The key's words are read and
  * written by the `SLOAD` and `SSTORE` instructions themselves, with their checks, charges, refunds, block-access-list
  * entries and tracer hooks. So the pool's `ValidationPrefixTracer` records a keyed sender's slots as dependencies, and
  * refuses a keyed paymaster as it refuses any paymaster that reads its own storage. `StructLogTracer` lists no step of
  * a program without code, so a struct log does not show these.
  */
object FrameDefaultCode:

  enum Operation:
    /** VERIFY mode: `APPROVE` with the frame's scope. */
    case Verify

    /** SENDER mode at the sender, by the first byte of the frame's data. */
    case SetDelegate, SetKey, Vouch

  /** `DEFAULT_ACCOUNT`: the delegate a keyed account's indicator names. */
  val DefaultAccount: Address = Address(0x8141)

  /** The whole code of a keyed account: `0xef0101 || DEFAULT_ACCOUNT`. */
  val KeyedIndicator: ByteString = SetCodeTransaction.addressToEcdsaDisabledDelegation(DefaultAccount)

  /** `KEY_SLOT`: the first storage slot of a keyed account's key. */
  val KeySlot: UInt256 = UInt256(
    BigInt("4cf110af0614b7abfdf5bfd60516d2af6541bc1d8bea938b4179b8d8c495c500", 16)
  )

  val SetDelegateSelector: Byte = 0x00
  val SetKeySelector: Byte = 0x01
  val VouchSelector: Byte = 0x02

  /** Selector and delegate. */
  val SetDelegateDataLength: Int = 21

  /** Selector, vouch key and value. */
  val VouchDataLength: Int = 65

  /** Selector and verifier; the new key follows. */
  private val SetKeyHeaderLength: Int = 21

  /** `verifier || k`. */
  private val StoredHeaderLength: Int = Address.Length + 1

  /** Why a state-gas charge halts the frame, as a tracer is told. */
  val OutOfStateGas: FrameHalt = FrameHalt("out of state gas")

  /** Whether `code` makes its account keyed. A frame, a proof frame excepted, does not follow its indicator. */
  def isKeyed(config: EvmConfig, code: ByteString): Boolean = config.eip7851Enabled && code == KeyedIndicator

  /** The operation a SENDER frame at the sender asks for; `None` runs no code and succeeds. */
  def senderOperation(config: EvmConfig, data: ByteString): Option[Operation] =
    data.headOption.collect {
      case SetDelegateSelector if config.eip7851Enabled => Operation.SetDelegate
      case SetKeySelector if config.eip7851Enabled      => Operation.SetKey
      case VouchSelector if config.eip8565Enabled       => Operation.Vouch
    }

  /** Run `operation` for the frame `context` describes, whose recipient is the frame's resolved target. A revert keeps
    * the gas charged so far; any other error is a halt.
    */
  def run[W <: WorldStateProxy[W, S], S <: Storage[S]](
      vm: VM[W, S],
      context: ProgramContext[W, S],
      operation: Operation
  ): ProgramResult[W, S] =
    val target = context.recipientAddr.getOrElse(throw new IllegalArgumentException("default code without a target"))
    val ftx = context.frameTx.getOrElse(throw new IllegalArgumentException("default code outside a frame transaction"))
    val state = ProgramState(vm, context, ExecEnv(context, ByteString.empty, target))
    new Run[W, S](vm, ftx, target).apply(operation, state).fold(identity, identity).toResult

  /** One run. A `Left` is the state the frame failed in, its error set. */
  final private class Run[W <: WorldStateProxy[W, S], S <: Storage[S]](
      vm: VM[W, S],
      ftx: FrameTxEnv,
      account: Address
  ):
    private type PS = ProgramState[W, S]
    private type Step[A] = Either[PS, A]

    def apply(operation: Operation, state: PS): Step[PS] = operation match
      case Operation.Verify      => verify(state)
      case Operation.SetDelegate => setDelegate(state)
      case Operation.SetKey      => setKey(state)
      case Operation.Vouch       => vouch(state)

    private val data: ByteString = ftx.frame.data

    private def revert(state: PS): Step[Nothing] = Left(state.withError(RevertOccurs))
    private def require(state: PS)(condition: Boolean): Step[Unit] = if condition then Right(()) else revert(state)

    private def chargeGas(state: PS, amount: BigInt): Step[PS] =
      if amount > state.gas then Left(state.withError(OutOfGas)) else Right(state.spendGas(amount))

    private def chargeStateGas(state: PS, amount: BigInt): Step[PS] =
      if state.cannotFundStateGas(amount, state.gas) then Left(state.withError(OutOfStateGas))
      else Right(state.chargeFrameStateGas(amount, None))

    /** One storage instruction on the operands already on the stack, with the hooks `VM.exec` fires around a step. */
    private def execute(op: OpCode, state: PS): Step[PS] =
      val tracers = vm.tracer.toList ++ state.env.tracer
      tracers.foreach(_.onStepStart(op, state))
      val before = if tracers.isEmpty then state else state.withStack(state.stack.snapshot())
      val after = op.execute(state)
      tracers.foreach(_.onStep(op, before, after))
      Either.cond(after.error.isEmpty, after, after)

    private def readKeyWord(state: PS, index: Int): Step[(PS, ByteString)] =
      state.stack.push(KeySlot + UInt256(index))
      execute(SLOAD, state).map(s => (s, s.stack.pop().bytes))

    private def writeKeyWord(state: PS, index: Int, word: ByteString): Step[PS] =
      state.stack.push(UInt256(word))
      state.stack.push(KeySlot + UInt256(index))
      execute(SSTORE, state)

    private def isKeyedNow(state: PS): Boolean = isKeyed(state.config, state.world.getCode(account))

    /** `account_key`: the verifier and the key that authenticate the account, `None` when a keyed account's stored
      * length is not a claim key's.
      */
    private def accountKey(state: PS): Step[(PS, Option[(Address, ByteString)])] =
      if !isKeyedNow(state) then
        Right((state, Some((FrameTransaction.Secp256k1Verifier, FrameTransaction.addressKey(account)))))
      else
        for
          first <- readKeyWord(state, 0)
          second <- readKeyWord(first._1, 1)
          head = first._2 ++ second._2
          length = head(StoredHeaderLength - 1) & 0xff
          end = StoredHeaderLength + length
          key <-
            if !validKeyLength(length) then Right((second._1, None))
            else
              val stored: Step[(PS, ByteString)] =
                if end <= head.length then Right((second._1, head))
                else readKeyWord(second._1, 2).map((s, third) => (s, head ++ third))
              stored.map((s, all) => (s, Some((Address(all.take(Address.Length)), all.slice(StoredHeaderLength, end)))))
        yield key

    private def validKeyLength(length: Int): Boolean =
      length >= FrameTransaction.MinClaimFieldLength && length <= FrameTransaction.MaxClaimFieldLength

    private def proves(verifier: Address, key: ByteString): Boolean =
      FrameTransaction.provesKey(ftx.claims, verifier, key, ftx.sigHash40)

    /** `proves_account_key`, the revert included: the state after the key's reads. */
    private def proveAccountKey(state: PS): Step[PS] =
      accountKey(state).flatMap { (read, key) =>
        if key.exists((verifier, k) => proves(verifier, k)) then Right(read) else revert(read)
      }

    /** The indicator, written at once and not pending: a later frame of the transaction already runs the delegate. The
      * account's code hash is set now and not at persist, for `isAccountDead` reads it.
      */
    private def writeIndicator(state: PS, delegate: Address): PS =
      val indicator = SetCodeTransaction.addressToEcdsaDisabledDelegation(delegate)
      val current = state.world.getAccount(account).getOrElse(state.world.getEmptyAccount)
      state.withWorld(
        state.world.saveAccount(account, current.withCode(CodeHash(kec256(indicator)))).saveCode(account, indicator)
      )

    /** What writing an indicator costs: the account if it does not exist, the write, and the indicator's bytes if the
      * account had no code.
      */
    private def chargeIndicator(state: PS): Step[PS] =
      for
        created <-
          if state.world.isAccountDead(account) then chargeStateGas(state, FrameTransaction.NewAccountStateGas)
          else Right(state)
        written <- chargeGas(created, AmsterdamGas.AccountWrite)
        paid <- if isKeyedNow(state) then Right(written) else chargeStateGas(written, AmsterdamGas.GasAuthBase)
      yield paid

    private def verify(state: PS): Step[PS] =
      val scope = ftx.frame.flags & Frame.ApproveScopeMask
      for
        _ <- require(state)(scope != Frame.ApproveNone && data.isEmpty)
        proven <- proveAccountKey(state)
        approved <- FrameApproval.approve(
          proven.world,
          ftx,
          proven.frameJournal,
          account,
          UInt256(scope),
          proven.stateGasReservoir
        ) match
          case FrameApproval.Outcome.Approved(world, journal, left) =>
            Right(proven.withWorld(world).copy(frameJournal = journal, stateGasReservoir = left))
          case FrameApproval.Outcome.Reverted      => revert(proven)
          case FrameApproval.Outcome.OutOfStateGas => Left(proven.withError(OutOfStateGas))
          case FrameApproval.Outcome.NonceOverflow => Left(proven.withError(FrameApproval.NonceOverflowHalt))
      yield approved

    private def setDelegate(state: PS): Step[PS] =
      for
        _ <- require(state)(data.length == SetDelegateDataLength)
        delegate = Address(data.drop(1))
        _ <- require(state)(delegate != Address(0) && delegate != DefaultAccount)
        proven <- proveAccountKey(state)
        paid <- chargeIndicator(proven)
      yield writeIndicator(paid, delegate)

    private def setKey(state: PS): Step[PS] =
      val keyLength = data.length - SetKeyHeaderLength
      for
        _ <- require(state)(validKeyLength(keyLength))
        proven <- proveAccountKey(state)
        verifier = data.slice(1, SetKeyHeaderLength)
        key = data.drop(SetKeyHeaderLength)
        _ <- require(proven)(proves(Address(verifier), key))
        keyed <-
          if isKeyedNow(proven) then Right(proven)
          else chargeIndicator(proven).map(writeIndicator(_, DefaultAccount))
        // A word the new key does not use is neither read nor cleared.
        words = (verifier ++ ByteString(keyLength.toByte) ++ key).grouped(UInt256.Size).map { word =>
          word ++ ByteString(new Array[Byte](UInt256.Size - word.length))
        }
        stored <- words.zipWithIndex.foldLeft[Step[PS]](Right(keyed)) { case (s, (word, index)) =>
          s.flatMap(writeKeyWord(_, index, word))
        }
      yield stored

    private def vouch(state: PS): Step[PS] =
      for
        _ <- require(state)(data.length == VouchDataLength)
        proven <- proveAccountKey(state)
        paid <- chargeGas(proven, VouchOpCode.Gas)
      yield
        val key = StorageKey(UInt256(data.slice(1, 33)).toBigInt)
        paid.copy(vouchStorage = paid.vouchStorage.updated((account, key), UInt256(data.drop(33)).toBigInt))
