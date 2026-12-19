package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ByteStringUtils.*
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.PrecompiledContracts
import com.chipprbots.ethereum.vm.VM
import com.chipprbots.ethereum.vm.ValidationPrefixTracer

/** The public mempool's simulation of an EIP-8141 validation prefix against the chain head (EIP-8141 @ 2a8d5a46,
  * "Mempool": "Validation Trace Rules", "Acceptance Algorithm" steps 6 and 7, "Revalidation"; spec 033 T007 slice P5),
  * for a prefix that runs code: a sender with code, or a proof frame to a contract verifier.
  *
  * The frames run through the frame loop block import runs (`FrameTxExecutor.executePrefix`, the same `runFrames`),
  * stopped after the prefix's last frame, on a VM whose only addition is a [[ValidationPrefixTracer]]: the simulation
  * cannot run a frame differently from a block. The world is a scratch world over the head's state, read through
  * `BlockchainReader.scratchStateAt`, which nothing the simulation does is written to.
  *
  * go-ethereum's framepool (`core/txpool/framepool/simulate.go` `simulate`, hegota-devnet-0 @ 94a7e8fa) runs
  * `core.ApplyFramePrefix` the same way, with the same header choices: the head's number, timestamp and base fee, no
  * block hashes, and the zero address as coinbase.
  */
final class FramePrefixSimulator(reader: BlockchainReader, evmCodeStorage: EvmCodeStorage):

  private val runs = new java.util.concurrent.atomic.AtomicLong(0L)

  /** How many prefixes this simulator has run (go-ethereum framepool's `simulations` counter): read by the specs that
    * pin when the pool re-simulates.
    */
  def simulations: Long = runs.get()

  /** A scratch world over `head`'s state. BLOCKHASH is banned in a prefix, so no block hash is served. */
  def worldAt(head: BlockHeader)(using cfg: BlockchainConfig): InMemoryWorldStateProxy =
    InMemoryWorldStateProxy(
      evmCodeStorage = evmCodeStorage,
      mptStorage = reader.scratchStateAt(head),
      getBlockHashByNumber = _ => None,
      accountStartNonce = cfg.accountStartNonce,
      stateRootHash = head.stateRoot.value,
      noEmptyAccounts = EvmConfig.forBlock(head.number.value, head.unixTimestamp, cfg).noEmptyAccounts,
      ethCompatibleStorage = cfg.ethCompatibleStorage
    )

  /** [[FramePrefixSimulator.simulate]] at `head`, on a fresh scratch world. */
  def simulate(tx: FrameTransaction, prefix: FramePrefixSimulator.PrefixBounds, head: BlockHeader)(using
      BlockchainConfig
  ): Either[FramePrefixSimulator.Failure, FramePrefixSimulator.Dependencies] =
    runs.incrementAndGet()
    FramePrefixSimulator.simulate(tx, prefix, head, worldAt(head))

  /** Whether everything `deps` records reads the same at `head` as when it was recorded, under the same fork rules. */
  def unchangedAt(deps: FramePrefixSimulator.Dependencies, head: BlockHeader)(using cfg: BlockchainConfig): Boolean =
    FramePrefixSimulator.sameRules(deps.rules, EvmConfig.forBlock(head.number.value, head.unixTimestamp, cfg)) &&
      deps.unchangedIn(worldAt(head))

object FramePrefixSimulator:

  /** What the simulation needs of the classified prefix (`transactions.FramePoolAdmission.Prefix`): its last frame, its
    * expiry verifier frame, the payer it must end with, and its `deploy` frame (slice P6).
    */
  final case class PrefixBounds(end: Int, expiryFrame: Option[Int], payer: Address, deployFrame: Option[Int] = None)

  /** Why a prefix is refused. */
  enum Failure:
    /** A trace rule broken (go-ethereum `ErrTraceViolation`): the pool's policy, not the transaction's validity. */
    case Trace(rule: String)

    /** The prefix makes the transaction invalid at the head, or ends without the approvals its shape requires. */
    case Invalid(reason: String)

  /** The account fields a prefix's outcome depends on (go-ethereum framepool `accountFields`). */
  final case class Fields(nonce: Boolean, balance: Boolean, code: Boolean):
    def |(o: Fields): Fields = Fields(nonce || o.nonce, balance || o.balance, code || o.code)

  object Fields:
    val Code: Fields = Fields(nonce = false, balance = false, code = true)
    val All: Fields = Fields(nonce = true, balance = true, code = true)

  /** EIP-8151 @ 78597b80 "Public Mempool": "Only the outcome of the account code check matters. This section calls it
    * the address's code class: permitted (empty code or an EIP-7702 delegation indicator) or rejected (any other code,
    * including an ECDSA-disabled delegation `0xef0101 || delegate_address` of EIP-7851)". Moving between empty code and
    * a delegation, or between two delegations, does not change the class.
    */
  enum CodeClass:
    case Permitted, Rejected

  object CodeClass:
    /** The precompile's own test of the raw code ("Account Code Check": empty, or exactly 23 bytes `0xef0100 ‖
      * address`), as `vm.PrecompiledContracts.EllipticCurveRecovery` applies it; an absent account has empty code.
      */
    def of(code: ByteString): CodeClass =
      if code.isEmpty || SetCodeTransaction.isDelegation(code) then Permitted else Rejected

  /** One recovery an ECRECOVER call of the prefix made under EIP-8151, which read `signer`'s code ("Signer
    * Dependencies"; counted by "Pending Transaction Limit").
    *
    * @param frame
    *   the prefix frame the call was made in: a `pay` frame's recoveries are counted per paymaster
    * @param overSigHash
    *   the digest passed to ECRECOVER is the transaction's canonical signature hash (`compute_sig_hash(tx)`): the reserved
    *   share; any other digest counts against the smaller one
    */
  final case class SignerRead(signer: Address, frame: Int, overSigHash: Boolean)

  /** The prefix's state dependency set, with the values it read ("Acceptance Algorithm" step 7, "Revalidation"):
    *
    * @param accounts
    *   each account the prefix depends on, the fields it depends on, and the account as the head held it
    * @param senderSlots
    *   the sender's storage slots the prefix read, with their values at the head
    * @param always
    *   the prefix depends on state not named here: it is simulated again at every head. Since slice P7 only a fail-safe
    *   that a prefix which passes cannot reach (a prefix frame whose own target is ECRECOVER, see [[dependencies]])
    * @param rules
    *   the fork rules it ran under: a head under other rules (a fork boundary) simulates it again
    * @param signers
    *   EIP-8151 "Signer Dependencies": each address whose raw code an ECRECOVER call of the prefix read, other than
    *   `tx.sender` (whose code is in `accounts` already), with its code class at the head. Kept apart from `accounts`,
    *   as the EIP asks of a node that skips revalidation when the class holds: an address that is also a call target
    *   keeps its code hash tracked there
    * @param signerReads
    *   the same recoveries, each with its frame and digest, for the pending limit per recovered address
    */
  final case class Dependencies(
      sender: Address,
      accounts: Map[Address, (Fields, Option[Account])],
      senderSlots: Map[BigInt, BigInt],
      always: Boolean,
      rules: EvmConfig,
      signers: Map[Address, CodeClass] = Map.empty,
      signerReads: Set[SignerRead] = Set.empty
  ):

    /** Whether `world` holds what this set recorded: every tracked field of every account, every slot, and the code
      * class of every signer ("A node should revalidate a transaction when the code class of one of its signer
      * dependencies at the new head differs from the recorded class. This applies in either direction ... A block that
      * touches the address but leaves its class unchanged does not require revalidation"). A prefix whose inputs are
      * unchanged runs the same: its trace rules leave it no other input but the transaction, and ECRECOVER's result
      * depends on the recovered address's class alone (a vouch adds no dependency: the vouch storage starts empty with
      * the transaction, so every vouch follows from the transaction and the code already tracked).
      */
    def unchangedIn(world: InMemoryWorldStateProxy): Boolean =
      !always &&
        accounts.forall { case (address, (fields, recorded)) =>
          val now = world.getAccount(address)
          (!fields.nonce || now.map(_.nonce) == recorded.map(_.nonce)) &&
          (!fields.balance || now.map(_.balance) == recorded.map(_.balance)) &&
          (!fields.code || now.map(_.codeHash) == recorded.map(_.codeHash))
        } && {
          lazy val storage = world.getStorage(sender)
          senderSlots.forall { case (slot, value) => storage.load(slot) == value }
        } && signers.forall { case (address, recorded) => CodeClass.of(world.getCode(address)) == recorded }

  /** Whether two heads run under the same fork rules. `EvmConfig` is a case class, but each fork's `FeeSchedule` is an
    * instance built per call that compares by reference; the schedule is a fork's own class, so it is compared by its
    * class and the rest of the config by value.
    */
  def sameRules(a: EvmConfig, b: EvmConfig): Boolean =
    a.feeSchedule.getClass == b.feeSchedule.getClass && a.copy(feeSchedule = b.feeSchedule) == b

  /** Run frames `0 to prefix.end` of `tx` on `world0` (the head's state) under `head`'s rules, and judge them:
    *
    *   1. a trace rule broken anywhere in the prefix (the tracer's first) refuses it, whatever the frames did;
    *   1. a frame that makes the transaction invalid (a VERIFY frame that reverts or halts, a proof frame whose claim
    *      does not hold) refuses it ("a frame in the validation prefix reverts");
    *   1. the prefix must end with the sender's execution approval and payment approved by `prefix.payer` ("a
    *      self_verify, only_verify, or pay frame exits without its required APPROVE");
    *   1. with a `deploy` frame (slice P6): the sender has no code at the head, the factory is not a delegated account
    *      (framepool's rule, stricter than the EIP: one authorization could re-delegate a shared factory and make every
    *      pending deploy through it re-simulate), and the prefix leaves code at the sender ("if a deploy frame is
    *      present, its execution does not result in non-empty code being installed at tx.sender"). A deploy frame that
    *      reverts or halts rolls its creation back, so this also refuses "a frame in the validation prefix reverts" for
    *      it; the VERIFY frames after it are static and cannot install code.
    *
    * The declared gas of the prefix is already within `MAX_VERIFY_GAS` (`FramePoolAdmission.classify`), and each frame
    * runs within its own limit, so the work here is bounded by it.
    */
  def simulate(
      tx: FrameTransaction,
      prefix: PrefixBounds,
      head: BlockHeader,
      world0: InMemoryWorldStateProxy
  )(using cfg: BlockchainConfig): Either[Failure, Dependencies] =
    val config = EvmConfig.forBlock(head.number.value, head.unixTimestamp, cfg)
    val sender = tx.sender
    val deployRefusal: Option[Failure] = prefix.deployFrame.flatMap { i =>
      if world0.getCode(sender).nonEmpty then Some(Failure.Trace("deploy sender already has code"))
      else
        val factory = tx.frames(i).resolvedTarget(sender)
        Option.when(SetCodeTransaction.isAnyDelegation(world0.getCode(factory)))(
          Failure.Trace("delegated deploy factory")
        )
    }
    deployRefusal match
      case Some(refused) => Left(refused)
      case None =>
        val precompiles = PrecompiledContracts.getContracts(config, head).keySet
        val tracer = new ValidationPrefixTracer(sender, tx.frames, prefix.expiryFrame, precompiles, prefix.deployFrame)
        val vm: VMImpl = new VM[InMemoryWorldStateProxy, InMemoryWorldStateProxyStorage](Some(tracer))
        // framepool `simulate`: the block context's coinbase is the zero address (COINBASE is banned; the address is
        // only warmed, as a block's coinbase is)
        val header = head.copy(beneficiary = ByteString(new Array[Byte](Address.Length)))
        val outcome = FrameTxExecutor.executePrefix(vm, tx, header, world0, prefix.end)
        tracer.violation match
          case Some(rule) => Left(Failure.Trace(rule))
          case None =>
            outcome match
              case Left(why)                     => Left(Failure.Invalid(why))
              case Right(o) if !o.senderApproved => Left(Failure.Invalid("the prefix did not approve execution"))
              case Right(o) if !o.payer.contains(prefix.payer) =>
                Left(Failure.Invalid(s"the prefix did not approve payment by ${prefix.payer}"))
              case Right(o) if prefix.deployFrame.isDefined && o.world.getCode(sender).isEmpty =>
                Left(Failure.Trace("deploy installed no sender code"))
              case Right(_) => Right(dependencies(tx, prefix, world0, tracer, config))

  /** The address an ECRECOVER call recovered, if recovery succeeded: its 32-byte output when it returned one, or, when
    * it returned nothing (a recovery that failed, or one the code check rejected without a vouch), the precompile's own
    * recovery of the input run again. Only an empty output costs a second recovery.
    */
  private def recovered(call: ValidationPrefixTracer.EcRecoverCall): Option[Address] =
    if call.output.length == 32 then Some(Address(call.output))
    else
      PrecompiledContracts.EllipticCurveRecovery
        .exec(call.input)
        .filter(_.length == 32)
        .map(Address(_))

  /** The dependency set of a prefix that passed, read from `world0` (the head's state, which the run did not change):
    * the sender's nonce, balance and code; the payer's balance and code; the code of every prefix frame's target and of
    * the delegate a target's indicator names; the code the trace read; the emptiness of an account whose code hash was
    * read without code; the sender's slots. framepool `simulate` builds the same set.
    *
    * Under EIP-8151, the signers too (slice P7): every address an ECRECOVER call of the prefix recovered, but
    * `tx.sender` ("its code is already a dependency of the transaction, so recovering it adds no signer dependency"),
    * with its code class read from `world0`. The prefix can change no code but the sender's (CREATE and CREATE2 only of
    * the sender, in the deploy frame; SETSELFDELEGATE banned), so the class the call read is the head's. The set is
    * complete, by every way a prefix reaches ECRECOVER:
    *   - a CALL, CALLCODE, DELEGATECALL or STATICCALL to `0x01` from a prefix frame's code or any contract it calls, at
    *     any depth: each is a sub-call, seen by the tracer ([[ValidationPrefixTracer.ecRecoverCalls]]);
    *   - a proof frame's pure context: a STATICCALL to ECRECOVER halts there under EIP-8151 (EIP-8141 "Pure Context"),
    *     and a proof frame whose target is a precompile does not hold its claim (`FrameTxExecutor.proof`): either way
    *     the prefix fails;
    *   - a prefix frame whose own target is `0x01` (the precompile run at depth 0, no sub-call): it never runs APPROVE,
    *     so a `self_verify`, `only_verify` or `pay` frame there leaves the prefix unapproved, and a `deploy` frame
    *     there installs no code at the sender; such a prefix fails. Were one to pass, `always` keeps it re-simulated at
    *     every head (the fail-safe);
    *   - `SECP256K1_VERIFIER` claims are not ECRECOVER: a protocol verifier is evaluated natively and reads no state
    *     (EIP-8141 "Protocol Verifiers"; "Claims at SECP256K1_VERIFIER are not affected" by EIP-7851 and EIP-8151).
    *
    * Without EIP-8151 ECRECOVER reads no code, and no signer is recorded.
    */
  private def dependencies(
      tx: FrameTransaction,
      prefix: PrefixBounds,
      world0: InMemoryWorldStateProxy,
      tracer: ValidationPrefixTracer,
      config: EvmConfig
  ): Dependencies =
    val sender = tx.sender
    val targets = (0 to prefix.end).map(i => tx.frames(i).resolvedTarget(sender))
    val delegates = targets.flatMap(t => config.delegationTarget(world0.getCode(t)).toSeq)
    val fields: Seq[(Address, Fields)] =
      Seq(sender -> Fields.All, prefix.payer -> Fields(nonce = false, balance = true, code = true)) ++
        (targets ++ delegates ++ tracer.codeDependencies).map(_ -> Fields.Code) ++
        tracer.nonceDependencies.map(_ -> Fields(nonce = true, balance = false, code = false)) ++
        tracer.emptinessDependencies.map(_ -> Fields.All)
    val merged = fields.groupMapReduce(_._1)(_._2)(_ | _)
    val storage = world0.getStorage(sender)
    val signerReads: Set[SignerRead] =
      if !config.eip8151Enabled then Set.empty
      else
        lazy val sigHash = FrameTransaction.signatureHash(tx)
        tracer.ecRecoverCalls.iterator.flatMap { call =>
          recovered(call).filter(_ != sender).map { signer =>
            SignerRead(signer, call.frame, call.input.padToByteString(32, 0.toByte).take(32) == sigHash)
          }
        }.toSet
    Dependencies(
      sender,
      merged.map { case (address, f) => address -> (f, world0.getAccount(address)) },
      tracer.slotDependencies.iterator.map(_.toBigInt).map(slot => slot -> storage.load(slot)).toMap,
      always = config.eip8151Enabled && targets.contains(ValidationPrefixTracer.EcRecover),
      rules = config,
      signers = signerReads.iterator.map(_.signer).map(a => a -> CodeClass.of(world0.getCode(a))).toMap,
      signerReads = signerReads
    )

  /** Whether the prefix of `tx`, from a sender that has code or not (`senderHasCode`), runs code the pool must
    * simulate: the sender's own code (a delegation indicator's delegate included), or a proof frame to a verifier that
    * is not a protocol verifier. Otherwise every frame of it is protocol-defined, and direct evaluation decides
    * (EIP-8141 "Direct Evaluation of Protocol-Defined Frames"). A prefix with a `deploy` or `pay` frame is simulated
    * whatever this says (`transactions.FramePoolAdmission.runsCode`, slice P6).
    */
  def runsCode(tx: FrameTransaction, senderHasCode: Boolean): Boolean =
    senderHasCode || tx.frames.iterator
      .takeWhile(_.isProof)
      .exists(f => !FrameTransaction.ProtocolVerifiers(f.resolvedTarget(tx.sender)))
