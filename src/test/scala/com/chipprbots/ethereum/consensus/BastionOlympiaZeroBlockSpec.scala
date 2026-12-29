package com.chipprbots.ethereum.consensus

import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList
import cats.effect.unsafe.IORuntime

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.data.GenesisAccount
import com.chipprbots.ethereum.blockchain.data.GenesisData
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImportResult
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImportedToTop
import com.chipprbots.ethereum.blockchain.sync.regular.ChainReorganised
import com.chipprbots.ethereum.consensus.mining.OmmerAncestor
import com.chipprbots.ethereum.consensus.pow.blocks.OmmersSeqEnc
import com.chipprbots.ethereum.consensus.pow.validators.OmmersValidator.OmmersError.OmmersHeaderError
import com.chipprbots.ethereum.consensus.pow.validators.OmmersValidator.OmmersValid
import com.chipprbots.ethereum.consensus.pow.validators.StdOmmersValidator
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderExtraFieldsError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.consensus.validators.DifficultyAgnosticValidator
import com.chipprbots.ethereum.consensus.validators.std.StdBlockValidator
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostShanghai
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.vm.EvmConfig

/** Spec 032 slice 4, T044 (forge § 1, spec Q6): Bastion and Olympia Zero activated by timestamp on a proof-of-work
  * chain, at the block level.
  *
  *   - Two sibling blocks at one height, on either side of the activation time T, are each validated and executed under
  *     their own (number, timestamp): the pre-T one without the base fee field and without Bastion's opcodes, the T one
  *     with both.
  *   - A heavier branch crossing T replaces a lighter one that does not: the reorganisation re-executes the winning
  *     branch's blocks under its rules, so the state is the post-T state.
  *   - The ommer rule (Q6): an ommer is validated under its own (number, timestamp) against its own parent, never under
  *     the rules of the block that includes it. A pre-T ommer in a post-T block has no base fee field; a pre-T ommer
  *     with one is refused.
  *
  * Then ECIPs PR #592's cases 7, 8 and 10 executed: under Zero the miner receives each transaction's whole effective
  * price, the sender pays it, and with no treasury configured the block processes and no other balance changes.
  */
class BastionOlympiaZeroBlockSpec extends AnyFlatSpec with Matchers:
  import BastionOlympiaZeroBlockSpec.*

  "Siblings straddling a timestamp activation" should "each be validated and executed under their own rules" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given config: BlockchainConfig = byTimestamp
    val parent = header(4, T - 20, HefEmpty)
    val before = header(5, T - 1, HefEmpty).copy(parentHash = parent.hash)
    val at = header(5, T, HefPostOlympia(0)).copy(parentHash = parent.hash)

    DifficultyAgnosticValidator.validate(before, parent) shouldBe Right(BlockHeaderValid)
    DifficultyAgnosticValidator.validate(at, parent) shouldBe Right(BlockHeaderValid)
    // each refuses the other's shape: the rule is the block's own timestamp, not its height
    DifficultyAgnosticValidator
      .validate(before.copy(extraFields = HefPostOlympia(0)), parent)
      .left
      .toOption
      .get shouldBe
      a[HeaderExtraFieldsError]
    DifficultyAgnosticValidator.validate(at.copy(extraFields = HefEmpty), parent).left.toOption.get shouldBe
      a[HeaderExtraFieldsError]

    val evmBefore = EvmConfig.forBlock(before.number.value, before.unixTimestamp, config)
    val evmAt = EvmConfig.forBlock(at.number.value, at.unixTimestamp, config)
    (evmBefore.eip1153Enabled, evmBefore.eip3198Enabled, evmBefore.eip2537Enabled) shouldBe (false, false, false)
    // EIP-3198 and EIP-2537 are deferred by the Wasp Meta draft (B-924): off on both sides
    (evmAt.eip1153Enabled, evmAt.eip3198Enabled, evmAt.eip2537Enabled) shouldBe (true, false, false)
  }

  "A heavier branch crossing a timestamp activation" should "replace one that does not, re-executed under its rules" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val oracle = new Host(byTimestamp)
    val node = new Host(byTimestamp)
    // lighter: eight blocks 15 s apart, all well before T
    val lighter = oracle.extend(oracle.genesis, 8, difficulty = 1000, spacing = 15, tag = 0x0a)
    node.importAll(lighter) shouldBe a[BlockImportedToTop]
    lighter.forall(_.header.extraFields == HefEmpty) shouldBe true
    node.recorded(lighter.last, 5) shouldBe 0 // TSTORE is an invalid opcode before Bastion: the call failed

    // heavier: from lighter's block 4, block 5 at T and on, heavier: blocks 5..8 straddle T against lighter's 5..8
    val heavier = oracle.extend(lighter(3), 4, difficulty = 2000, spacing = 0, tag = 0x0b, firstTimestamp = Some(T))
    heavier.head.number shouldBe lighter(4).number
    heavier.head.header.unixTimestamp shouldBe Timestamp(T)
    heavier.forall(_.header.extraFields == HefPostOlympia(0)) shouldBe true
    // the sibling at height 5, while it is of the node's chain: the state of a block the head left is not read
    node.recorded(lighter(4), 5) shouldBe 0
    node.importAll(heavier) shouldBe a[ChainReorganised]
    node.head.hash shouldBe heavier.last.hash
    (5 to 8).foreach(k => node.recorded(heavier.last, k) shouldBe k) // re-executed with Bastion's TSTORE / TLOAD
    // and the two siblings at height 5 differ in exactly the fork's effect (the other's, above)
    node.recorded(heavier.head, 5) shouldBe 5
  }

  "An ommer across a timestamp activation" should "be validated under its own (number, timestamp) (spec Q6)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = byTimestamp
    // blocks 0..4 before T, 20 s apart; block 5 on either side of T: the ommer at T - 1, the canonical one at T
    val below: List[BlockHeader] = (0 to 4).foldLeft(List.empty[BlockHeader]) { (made, k) =>
      val h = header(k, T - 20 * (5 - k), HefEmpty)
      made :+ made.lastOption.fold(h)(p => h.copy(parentHash = p.hash))
    }
    val parent = below.last
    val ommer = header(5, T - 1, HefEmpty).copy(parentHash = parent.hash, extraData = ByteString("ommer".getBytes))
    val five = header(5, T, HefPostOlympia(0)).copy(parentHash = parent.hash)
    val headers = (below ++ Seq(ommer, five)).map(h => h.hash.value -> h).toMap
    val ancestors: com.chipprbots.ethereum.consensus.mining.GetNBlocksBack =
      (_, n) => (five :: below.reverse).take(n).map(OmmerAncestor(_, Some(Nil)))
    val validator = new StdOmmersValidator(DifficultyAgnosticValidator)
    def validateIn(o: BlockHeader) = validator.validate(five.hash.value, 6, Seq(o), headers.get, ancestors)

    // block 6 is past T; its pre-T ommer carries no base fee field, as its own rules want
    validateIn(ommer) shouldBe Right(OmmersValid)
    // the including block's rules are not the ommer's: a pre-T ommer with the field is refused
    validateIn(ommer.copy(extraFields = HefPostOlympia(0))).left.toOption.get shouldBe a[OmmersHeaderError]
  }

  "A block under Olympia Zero (PR #592 cases 7, 8 and 10)" should "pay each transaction's whole effective price to the miner, with no treasury" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val oracle = new Host(zeroAtOne)
    oracle.blockchainConfig.treasuryAddress shouldBe Address(0)
    val parent = oracle.genesis
    val block = sealCases7And8(oracle)
    val fees = (Gwei * 2 + Gwei) * 21000
    def balance(at: Block, who: Address): BigInt =
      oracle.accountIn(at, who).map(_.balance.toBigInt).getOrElse(BigInt(0))
    balance(block, Sender) shouldBe balance(parent, Sender) - fees
    balance(block, Miner) shouldBe balance(parent, Miner) + fees + EraZeroReward
    oracle.accountIn(block, Payee) shouldBe None
    oracle.accountIn(block, Address(0)) shouldBe None
  }

  // ECIP rule 5 with the vault address fukuii ships (blockchains.conf `fukuii.olympia.treasury-address`, read by
  // etc-chain.conf's `treasury-address`): "an implementation that carries an ECIP-1111 vault address MUST NOT create an
  // empty account at it", and no account is credited or touched for the base fee.
  it should "create no account at the shipped treasury address, and leave a funded one's balance and nonce alone (rule 5)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    zeroAtOneShippedTreasury.treasuryAddress shouldBe ShippedTreasury
    ShippedTreasury shouldBe Address(Hex.decode("d6165F3aF4281037bce810621F62B43077Fb0e37"))

    // absent at the fork block's parent: still absent after it
    val absent = new Host(zeroAtOneShippedTreasury)
    absent.accountIn(absent.genesis, ShippedTreasury) shouldBe None
    val block = sealCases7And8(absent)
    absent.accountIn(block, ShippedTreasury) shouldBe None
    val fees = (Gwei * 2 + Gwei) * 21000
    def balanceIn(host: Host, at: Block, who: Address): BigInt =
      host.accountIn(at, who).map(_.balance.toBigInt).getOrElse(BigInt(0))
    balanceIn(absent, block, Miner) shouldBe balanceIn(absent, absent.genesis, Miner) + fees + EraZeroReward

    // present, with a balance and a nonce: neither moves, and its storage and code stay as they were
    val funded = new Host(
      zeroAtOneShippedTreasury,
      Map(
        Hex.toHexString(ShippedTreasury.bytes.toArray) ->
          GenesisAccount(None, UInt256(BigInt(123_456_789)), None, Some(UInt256(7)), None)
      )
    )
    val before = funded.accountIn(funded.genesis, ShippedTreasury).get
    before.balance shouldBe UInt256(BigInt(123_456_789))
    before.nonce shouldBe UInt256(BigInt(7))
    val fundedBlock = sealCases7And8(funded)
    funded.accountIn(fundedBlock, ShippedTreasury) shouldBe Some(before)
  }

  /** ECIPs PR #592 cases 7 and 8 sealed in one block at Zero's fork block on `oracle`'s genesis. */
  private def sealCases7And8(oracle: Host): Block =
    val parent = oracle.genesis
    val txs = Seq(
      // case 7: maxFeePerGas 10 gwei, maxPriorityFeePerGas 2 gwei
      SignedTransaction.sign(
        TransactionWithDynamicFee(
          ChainId,
          0,
          Gwei * 2,
          Gwei * 10,
          GasAmount(21000),
          Some(Payee),
          0,
          ByteString.empty,
          Nil
        ),
        BastionOlympiaZeroMatrixSpec.SenderKeyPair,
        Some(ChainId)
      ),
      // case 8: legacy at 1 gwei
      SignedTransaction.sign(
        LegacyTransaction(1, GasPrice(Gwei), GasAmount(21000), Payee, 0, ByteString.empty),
        BastionOlympiaZeroMatrixSpec.SenderKeyPair,
        Some(ChainId)
      )
    )
    val block = oracle.seal(parent, difficulty = 1000, timestamp = parent.header.unixTimestamp.toLong + 15, 0x07, txs)
    block.header.extraFields shouldBe HefPostOlympia(0)
    block.header.gasUsed shouldBe GasAmount(42000)
    oracle.importAll(List(block)) shouldBe a[BlockImportedToTop]
    block

  "A heavier branch from before a timestamp activation" should "replace one across it, dropping Bastion's effects" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // The reverse of the reorg above (forge review N6): the node first follows a branch that crosses T, then a heavier
    // sibling branch that stays before T; the state it ends on must hold none of what Bastion's TSTORE / TLOAD wrote.
    val oracle = new Host(byTimestamp)
    val node = new Host(byTimestamp)
    val common = oracle.extend(oracle.genesis, 4, difficulty = 1000, spacing = 15, tag = 0x0c)
    val across = oracle.extend(common.last, 4, difficulty = 1000, spacing = 0, tag = 0x0d, firstTimestamp = Some(T))
    node.importAll(common ++ across) shouldBe a[BlockImportedToTop]
    across.forall(_.header.extraFields == HefPostOlympia(0)) shouldBe true
    (5 to 8).foreach(k => node.recorded(node.head, k) shouldBe k)

    val before = oracle.extend(common.last, 4, difficulty = 2000, spacing = 15, tag = 0x0e)
    before.forall(b => b.header.unixTimestamp.toLong < T && b.header.extraFields == HefEmpty) shouldBe true
    node.importAll(before) shouldBe a[ChainReorganised]
    node.head.hash shouldBe before.last.hash
    (5 to 8).foreach(k => node.recorded(node.head, k) shouldBe 0)
    node.head.header.stateRoot should not be across.last.header.stateRoot
  }

  "Withdrawals in an ETC block body" should "credit nothing, even under Olympia Zero's fee market (review C1)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val oracle = new Host(zeroAtOne)
    val parent = oracle.genesis
    val template = header(1, parent.header.unixTimestamp.toLong + 15, HefPostOlympia(0)).copy(
      parentHash = parent.hash,
      stateRoot = parent.header.stateRoot,
      beneficiary = Miner.bytes
    )
    def rootOf(body: BlockBody, fields: BlockHeader.HeaderExtraFields): ByteString =
      given BlockchainConfig = oracle.blockchainConfig
      oracle.sealer
        .executeBlockNoValidation(Block(template.copy(extraFields = fields), body))
        .toOption
        .get
        ._3
    val withdrawals = Seq(Withdrawal(0, 0, Payee, Gwei)) // 1 ETC, in gwei
    val root = StdBlockValidator.computeWithdrawalsRoot(withdrawals)
    val plain = rootOf(BlockBody(Nil, Nil), HefPostOlympia(0))
    rootOf(BlockBody(Nil, Nil, Some(withdrawals)), HefPostOlympia(0)) shouldBe plain
    rootOf(BlockBody(Nil, Nil, Some(withdrawals)), HefPostShanghai(0, root)) shouldBe plain
  }

object BastionOlympiaZeroBlockSpec:

  val Gwei: BigInt = BigInt(1_000_000_000)
  val GenesisTime: Long = 1_000_000L
  val T: Long = GenesisTime + 10_000L
  val EraZeroReward: BigInt = BigInt(5) * BigInt(10).pow(18)

  val Sender: Address = Address(BastionOlympiaZeroMatrixSpec.SenderKeyPair)
  val Miner: Address = Address(0x6d696e)
  val Payee: Address = Address(0xbeef)

  /** `storage[NUMBER] := TLOAD(TSTORE(0, NUMBER))`: writes only where EIP-1153 is on. */
  val Recorder: Address = Address(0x7ec0)
  val RecorderCode: ByteString = ByteString(Hex.decode("43" + "6000" + "5d" + "6000" + "5c" + "43" + "55" + "00"))

  /** ETC mainnet's rules with every fork through Spiral at genesis and no DAO block, Olympia unscheduled, as shipped.
    */
  private val etcAtGenesis: BlockchainConfig =
    val etc = com.chipprbots.ethereum.utils.Config.blockchains.blockchains("etc")
    etc
      .withUpdatedForkBlocks(
        _.copy(
          homesteadBlockNumber = 0,
          eip150BlockNumber = 0,
          eip155BlockNumber = 0,
          eip160BlockNumber = 0,
          difficultyBombPauseBlockNumber = 0,
          difficultyBombContinueBlockNumber = 0,
          difficultyBombRemovalBlockNumber = 0,
          atlantisBlockNumber = 0,
          aghartaBlockNumber = 0,
          phoenixBlockNumber = 0,
          magnetoBlockNumber = 0,
          mystiqueBlockNumber = 0,
          spiralBlockNumber = 0
        )
      )
      .copy(daoForkConfig = None)

  val ChainId: BigInt = etcAtGenesis.chainId.value

  /** Wasp at T. */
  val byTimestamp: BlockchainConfig = withSchedule(
    EtcForkSchedule(Some(ForkActivation.AtTimestamp(T)))
  )

  /** Wasp at block 1, with no treasury address: ECIPs PR #592 case 10. */
  val zeroAtOne: BlockchainConfig =
    withSchedule(EtcForkSchedule(Some(ForkActivation.AtBlock(1)))).copy(treasuryAddress = Address(0))

  /** The vault address ETC mainnet's conf carries (etc-chain.conf `treasury-address`). */
  val ShippedTreasury: Address = etcAtGenesis.treasuryAddress

  /** Wasp at block 1, with the shipped treasury address left in place: ECIP rule 5. */
  val zeroAtOneShippedTreasury: BlockchainConfig =
    withSchedule(EtcForkSchedule(Some(ForkActivation.AtBlock(1))))

  private def withSchedule(schedule: EtcForkSchedule): BlockchainConfig =
    EtcForkSchedule.validate(schedule, etcAtGenesis.networkType)
    etcAtGenesis.copy(etcForkSchedule = schedule)

  def header(n: BigInt, ts: Long, fields: BlockHeader.HeaderExtraFields): BlockHeader =
    com.chipprbots.ethereum.Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(n),
      unixTimestamp = Timestamp(ts),
      gasLimit = GasAmount(8_000_000),
      gasUsed = GasAmount.Zero,
      difficulty = Difficulty.Zero,
      extraData = ByteString("bastion-zero".getBytes),
      extraFields = fields
    )

  /** An in-memory node on `config`, with real execution: it seals blocks by executing them, and imports blocks through
    * ConsensusAdapter as block import does.
    */
  final class Host(config: BlockchainConfig, extraAlloc: Map[String, GenesisAccount] = Map.empty)
      extends EphemBlockchainTestSetup:
    implicit val runtime: IORuntime = IORuntime.global
    implicit override lazy val blockchainConfig: BlockchainConfig = config

    val genesis: Block =
      GenesisDataLoader
        .over(blockchainReader, blockchainWriter, storagesInstance.storages)
        .loadGenesisData(
          GenesisData(
            nonce = ByteString(new Array[Byte](8)),
            mixHash = None,
            difficulty = "0x3e8",
            extraData = ByteString.empty,
            gasLimit = "0x7a1200",
            coinbase = ByteString(new Array[Byte](20)),
            timestamp = "0x" + GenesisTime.toHexString,
            alloc = Map(
              Hex.toHexString(Sender.bytes.toArray) ->
                GenesisAccount(None, UInt256(BigInt(10).pow(20)), None, None, None),
              Hex.toHexString(Recorder.bytes.toArray) ->
                GenesisAccount(None, UInt256.Zero, Some(RecorderCode), None, None)
            ) ++ extraAlloc
          )
        )
        .get
      scratchTheHeldState()
      blockchainReader.getBlockByNumber(blockchainReader.getBestBranch, 0).get

    /** `count` blocks on `parent`, `spacing` seconds apart (from `firstTimestamp` where given), each calling the
      * recorder with the sender's next nonce, stored by hash.
      */
    def extend(
        parent: Block,
        count: Int,
        difficulty: BigInt,
        spacing: Long,
        tag: Int,
        firstTimestamp: Option[Long] = None
    ): List[Block] =
      (1 to count).toList.foldLeft(List.empty[Block]) { (made, k) =>
        val p = made.lastOption.getOrElse(parent)
        val ts =
          if k == 1 then firstTimestamp.getOrElse(p.header.unixTimestamp.toLong + 15)
          else p.header.unixTimestamp.toLong + spacing.max(1)
        made :+ seal(p, difficulty, ts, tag, Seq(callRecorder(p.number.value)))
      }

    /** `parent`'s child at `timestamp`, executed: its header carries the state root, gas used and the base fee field
      * that block's own (number, timestamp) asks for.
      */
    def seal(parent: Block, difficulty: BigInt, timestamp: Long, tag: Int, txs: Seq[SignedTransaction]): Block =
      val number = parent.number.value + 1
      val fields =
        if blockchainConfig.isFeeMarketActive(number, Timestamp(timestamp)) then HefPostOlympia(0) else HefEmpty
      val template = parent.header.copy(
        parentHash = parent.hash,
        ommersHash = BlockHash(ByteString(kec256(Seq.empty[BlockHeader].toBytes: Array[Byte]))),
        number = BlockNumber(number),
        difficulty = Difficulty(difficulty),
        unixTimestamp = Timestamp(timestamp),
        extraData = ByteString(Array[Byte](tag.toByte)),
        beneficiary = Miner.bytes,
        gasLimit = GasAmount(8_000_000),
        gasUsed = GasAmount.Zero,
        extraFields = fields
      )
      val block = Block(template, BlockBody(txs, Nil))
      sealer.executeBlockNoValidation(block) match
        case Right((_, gasUsed, stateRoot)) =>
          val sealed_ =
            block.copy(header = template.copy(stateRoot = TrieRoot(stateRoot), gasUsed = GasAmount(gasUsed)))
          blockchainWriter.storeBlockByHashOnly(sealed_).commit()
          sealed_
        case Left(error) => throw new IllegalStateException(s"could not seal block $number: $error")

    def importAll(blocks: List[Block]): BlockImportResult =
      consensusAdapter.evaluateBranch(NonEmptyList.fromListUnsafe(blocks)).unsafeRunSync()

    def head: Block = blockchainReader.getBestBlock.get

    /** The account `who` in `at`'s state, a block of this node's chain. */
    def accountIn(at: Block, who: Address): Option[Account] = ReadScope.run(blockchainReader.accountAt(at.header, who))

    /** What the recorder holds at slot `k` in `at`'s state. */
    def recorded(at: Block, k: Int): BigInt = ReadScope.run:
      blockchainReader
        .accountAt(at.header, Recorder)
        .map(account =>
          blockchain.getAccountStorageAt(
            blockchainReader.stateAt(at.header),
            Recorder,
            account.storageRoot.value,
            k,
            ethCompatibleStorage = true
          )
        )
        .map(bytes => BigInt(1, bytes.toArray))
        .getOrElse(BigInt(0))

  private def callRecorder(nonce: BigInt): SignedTransaction =
    SignedTransaction.sign(
      LegacyTransaction(nonce, GasPrice(1), GasAmount(100000), Recorder, 0, ByteString.empty),
      BastionOlympiaZeroMatrixSpec.SenderKeyPair,
      Some(ChainId)
    )
