package com.chipprbots.ethereum.jsonrpc

import cats.effect.unsafe.IORuntime

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.blocks.BlockTimestampProvider
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.blocks.TestBlockGenerator
import com.chipprbots.ethereum.crypto.*
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.EthSimulateService.*
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.*

/** B-675: eth_simulateV1 on `pending` runs on the pending block's world, under a storage of its own that keeps its
  * writes out of the pending block's (B-458). That storage read by hash alone: right on the hash layout, where a node
  * is found by its hash, and wrong on the unified layout, where the nodes of the head's state that the build did not
  * write are found by their position, and a read by hash alone finds none of them ("State node doesn't exist").
  *
  * The pending block here is a block of no transactions on the one-account test genesis: its build writes the miner's
  * account and the nodes above it, and the account of the sender, which it did not touch, is where the head's state has
  * it. A simulation from that account reads it, on both layouts.
  */
class EthSimulatePendingLayoutsSpec extends AnyFlatSpec with Matchers:

  implicit val runtime: IORuntime = IORuntime.global

  private val keyPair: AsymmetricCipherKeyPair =
    keyPairFromPrvKey(BigInt(1, Hex.decode("f3202185c84325302d43887e90a2e23e7bc058d0450bb58ef2f7585765d7d48b")))
  private val sender: Address = Address(keyPair)
  private val miner = Address(0xc0ffee)
  private val recipient = Address(0xbeef)

  final private class Clock extends BlockTimestampProvider:
    @volatile var now: Long = 0L
    override def getEpochSecond: Long = now

  final private class Node(guard: Boolean) extends EphemBlockchainTestSetup:
    implicit override lazy val blockchainConfig: BlockchainConfig = BlockchainConfig(
      forkBlockNumbers = ForkBlockNumbers.Empty.copy(
        homesteadBlockNumber = 1150000,
        eip155BlockNumber = 0,
        difficultyBombPauseBlockNumber = 3000000,
        difficultyBombContinueBlockNumber = 5000000,
        difficultyBombRemovalBlockNumber = 5900000
      ),
      chainId = ChainId(0x3d),
      networkId = 1,
      customGenesisFileOpt = Some("test-genesis.json"),
      customGenesisJsonOpt = None,
      monetaryPolicyConfig =
        MonetaryPolicyConfig(5000000, 0.2, 5000000000000000000L, 3000000000000000000L, 2000000000000000000L),
      maxCodeSize = None,
      accountStartNonce = UInt256.Zero,
      daoForkConfig = None,
      bootstrapNodes = Set(),
      ethCompatibleStorage = true
    )
    private val source = EphemDataSource()
    private trait Shared extends EphemDataSourceComponent:
      override val dataSource: EphemDataSource = source
    override lazy val storagesInstance
        : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
      new Shared with LocalPruningConfigBuilder with Storages.DefaultStorages with TestInstanceConfigProvider:
        override protected def statePathLive: Boolean = guard

    GenesisDataLoader.over(blockchainReader, blockchainWriter, storagesInstance.storages).loadGenesisData()

    val clock = new Clock
    lazy val generator: TestBlockGenerator = mining.blockGenerator.withBlockTimestampProvider(clock)

    /** The pending block: a block of no transactions on the head, as the PoW source builds it, with its world. */
    lazy val built: PendingBlockAndState =
      val head = blockchainReader.getBestBlock.get
      clock.now = head.header.unixTimestamp.toLong + 15
      generator.generateBlock(head, Nil, miner, (Nil: Seq[BlockHeader]).asInstanceOf[generator.X], None)

    lazy val simulate: EthSimulateService = new EthSimulateService(
      blockchain,
      blockchainReader,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      mining,
      blockchainConfig,
      pendingSource = FixedPendingSource(built)
    )

  for guard <- Seq(false, true) do
    val layout = if guard then "the unified layout" else "the hash store"
    s"eth_simulateV1 on pending on $layout" should
      "run from an account the pending build did not touch, and write nothing into the pending world (B-675)" taggedAs (
        UnitTest,
        RPCTest
      ) in {
        val node = new Node(guard)
        val pending = node.built
        // the build paid the miner and left the sender's account where the head's state has it
        pending.worldState.getAccount(miner) shouldBe defined
        pending.worldState.getAccount(sender) shouldBe defined

        val call = TxArgs(from = Some(sender), to = Some(recipient), value = Some(BigInt(1)))
        def run() = node.simulate
          .ethSimulate(EthSimulateRequest(Seq(BlockStateCall(calls = Some(Seq(call)))), blockTag = BlockParam.Pending))
          .unsafeRunSync()
        val answered = run().fold(err => fail(s"eth_simulateV1 on pending: $err"), identity)
        val simulated = answered.blocks.head
        simulated.calls.map(_.status) shouldBe Seq(BigInt(1))
        simulated.header.parentHash shouldBe pending.pendingBlock.block.header.hash

        // the simulated block's state is the simulation's own: none of its nodes reached the pending world's storage
        a[MissingNodeException] should be thrownBy
          pending.worldState.stateStorage.get(simulated.header.stateRoot.value.toArray)
        // and a second simulation answers the same
        run().map(_.blocks.head.header.stateRoot) shouldBe Right(simulated.header.stateRoot)
      }
