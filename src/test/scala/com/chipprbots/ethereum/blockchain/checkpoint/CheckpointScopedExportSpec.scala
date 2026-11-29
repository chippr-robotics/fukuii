package com.chipprbots.ethereum.blockchain.checkpoint

import java.nio.file.Files
import java.nio.file.Path

import org.apache.pekko.util.ByteString

import scala.compiletime.uninitialized

import org.scalatest.BeforeAndAfterEach
import org.scalatest.EitherValues
import org.scalatest.OptionValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.checkpoint.CheckpointExporter.ExportError
import com.chipprbots.ethereum.blockchain.checkpoint.CheckpointExporter.ExportResult
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.FinalizedBlock
import com.chipprbots.ethereum.db.storage.pathstate.LayerChains
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage.CommitOutcome
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage.CommitSettings
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit.*
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.mpt.PositionTestKit.RawTrieWalk
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** B-596: a proof-of-stake node on the path layout exports its finalized block, which the head has left behind.
  *
  * The state of a block behind the one the disk holds is handed out only inside a `ReadScope`; the exporter read it
  * with none, so `StateNotHeld` was the answer for the finalized block and `AboveFinalized` for the head. The exporter
  * now reads the state and walks it inside one scope. Here the disk holds block 8, block 3 is finalized, and the store
  * is reopened on the same data before each export, as a stopped node is.
  */
class CheckpointScopedExportSpec
    extends AnyWordSpec
    with Matchers
    with EitherValues
    with OptionValues
    with BeforeAndAfterEach
    with LayerChains:

  private val Blocks = 8
  private val Finalized = 3
  private val ReachHops = 3
  private val IndexCap = 200L
  private val GenesisDifficulty = BigInt(131072)

  "The exporter on the path layout" should {

    "export the finalized block of a proof-of-stake node whose head is behind the disk's state, from a reopened store, and the importer takes it" taggedAs UnitTest in new PosRig:
      // the premise: outside a scope the finalized block's state is not handed out
      a[StateUnavailable] should be thrownBy reader.stateAt(headerOf(Finalized))
      // no block named: the finalized block, as the command line takes it, and never the head
      val chosen: BigInt = CheckpointExporter.defaultBlock(reader, Some(BigInt(0)), finalized(), best = Blocks).value
      chosen shouldBe BigInt(Finalized)
      val archive: Path = tmpRoot.resolve("finalized.checkpoint")
      val exported: ExportResult = exporter().exportArchive(chosen, archive).value
      exported.blockNumber shouldBe BigInt(Finalized)
      exported.nodesExported should be > 0L

      val target = getNewStorages
      val importer = new CheckpointImporter(
        BlockchainWriter(target.storages),
        target.storages.stateStorage,
        target.storages.evmCodeStorage,
        target.storages.appStateStorage,
        CheckpointImporter.Trust(
          BigInt(1),
          headerOf(0).hash.value,
          GenesisDifficulty,
          Some(BigInt(0)),
          Some(headerOf(Finalized).hash.value)
        )
      )
      importer.importFromFile(archive).value.nodesImported shouldBe exported.nodesExported
      val root: ByteString = headerOf(Finalized).stateRoot.value
      // every position of the state, trie by trie, equals the one the source's state has
      val backing: MptStorage = target.storages.stateStorage.getBackingStorage(0)
      RawTrieWalk.statePositions(root.toArray, hash => backing.get(hash).encode) shouldBe chain.hashed.positions(root)

    "keep the finality rule: the head is above the finalized block, and a finalized block that is not canonical is refused" taggedAs UnitTest in new PosRig:
      exporter().exportArchive(BigInt(Blocks), tmpRoot.resolve("head.checkpoint")).left.value shouldBe
        CheckpointExporter.AboveFinalized(Blocks, Finalized)
      val other: ByteString = ByteString(Array.fill[Byte](32)(0x7f))
      exporter(Some(FinalizedBlock(Finalized, other)))
        .exportArchive(BigInt(Finalized), tmpRoot.resolve("forged.checkpoint"))
        .left
        .value shouldBe CheckpointExporter.FinalizedNotCanonical(Finalized, other)
      CheckpointExporter.defaultBlock(reader, Some(BigInt(0)), None, best = Blocks).left.value shouldBe
        CheckpointExporter.FinalizedUnknown(Blocks)
      Files.exists(tmpRoot.resolve("head.checkpoint")) shouldBe false
      Files.exists(tmpRoot.resolve("forged.checkpoint")) shouldBe false

    "refuse a finalized block further behind than the records reach, say how far, and leave no file" taggedAs UnitTest in new ShortReach:
      val archive: Path = tmpRoot.resolve("too-far.checkpoint")
      val refused: ExportError = exporter().exportArchive(BigInt(Finalized), archive).left.value
      refused shouldBe a[CheckpointExporter.StateNotHeld]
      val detail: String = refused.asInstanceOf[CheckpointExporter.StateNotHeld].detail
      detail should include(s"block $Finalized is ${Blocks - Finalized} blocks behind the state the disk holds")
      detail should include(s"(block $Blocks)")
      detail should include(s"followed at most $ReachHops blocks back")
      (detail should not).include("need")
      Files.exists(archive) shouldBe false

    "name the byte cap, and not the records' reach, when the reverse index would hold more than it may, and leave no file" taggedAs UnitTest in new ByteCap:
      val archive: Path = tmpRoot.resolve("too-big.checkpoint")
      val refused: ExportError = exporter().exportArchive(BigInt(Finalized), archive).left.value
      val detail: String = refused.asInstanceOf[CheckpointExporter.StateNotHeld].detail
      detail should include(s"block $Finalized is ${Blocks - Finalized} blocks behind the state the disk holds")
      detail should include(s"rebuilding block $Finalized's state needs at least")
      detail should include(s"the limit is $IndexCap bytes")
      (detail should not).include("followed at most")
      Files.exists(archive) shouldBe false

    "run the checkpoint command with a raised reverse index bound, and change nothing else of the settings" taggedAs UnitTest in {
      val GiB = 1024L * 1024 * 1024
      val node = CommitSettings()
      CheckpointCli.exportIndexBytesCap(8 * GiB) shouldBe 2 * GiB
      CheckpointCli.exportIndexBytesCap(4 * GiB) shouldBe GiB
      val raised = CheckpointCli.exportCommitSettings(node, 4 * GiB)
      raised.maxReverseIndexBytes shouldBe GiB
      raised.copy(maxReverseIndexBytes = node.maxReverseIndexBytes) shouldBe node
      // a small heap never lowers the node's own bound
      CheckpointCli.exportCommitSettings(node, GiB / 8).maxReverseIndexBytes shouldBe node.maxReverseIndexBytes
    }

    "export a finalized block within the records' reach with the same reach" taggedAs UnitTest in new ShortReachNear:
      exporter().exportArchive(BigInt(Blocks - 2), tmpRoot.resolve("near.checkpoint")).value.blockNumber shouldBe
        BigInt(Blocks - 2)

    "export a block behind the head of a proof-of-work chain, within the records' reach" taggedAs UnitTest in new PowRig:
      val best: BigInt = CheckpointExporter.defaultBlock(reader, None, None, best = Blocks).value
      best shouldBe BigInt(Blocks)
      exporter().exportArchive(best, tmpRoot.resolve("best.checkpoint")).value.blockNumber shouldBe BigInt(Blocks)
      val behind: ExportResult = exporter().exportArchive(BigInt(4), tmpRoot.resolve("behind.checkpoint")).value
      behind.blockNumber shouldBe BigInt(4)
      behind.nodesExported should be > 0L
  }

  private class PosRig extends Rig(proofOfStake = true)
  private class PowRig extends Rig(proofOfStake = false)
  private class ShortReach extends Rig(proofOfStake = true, hops = ReachHops)
  private class ByteCap extends Rig(proofOfStake = true, indexBytes = IndexCap)
  private class ShortReachNear extends Rig(proofOfStake = true, hops = ReachHops, finalizedAt = Blocks - 2)

  /** The disk holds block 8 of a chain of eight blocks; a node that is stopped and started is a new store over the same
    * data. Blocks 2 to 8 are committed under their headers' own hashes, so that the production door
    * (`BlockchainReader.stateAt`) finds them; block 1 is the position store's first state, under a hash of its own.
    */
  private class Rig(
      proofOfStake: Boolean,
      hops: Int = 1024,
      finalizedAt: Int = Finalized,
      indexBytes: Long = 64L * 1024 * 1024
  ) extends EphemBlockchainTestSetup:
    val settings: CommitSettings = CommitSettings(maxReverseHops = hops, maxReverseIndexBytes = indexBytes)
    val chain = new Chain(settings)
    val storages = getNewStorages
    val writer: BlockchainWriter = BlockchainWriter(storages.storages)

    private val template = Fixtures.Blocks.Block3125369.header
    private def headerOn(parent: Option[BlockHeader], number: Int, root: ByteString): BlockHeader =
      template.copy(
        parentHash = parent.map(_.hash).getOrElse(BlockHash(ByteString(new Array[Byte](32)))),
        number = BlockNumber(number),
        difficulty = Difficulty(if number == 0 || !proofOfStake then GenesisDifficulty else BigInt(0)),
        stateRoot = TrieRoot(root)
      )

    // block 0, block 1 on the first state, then blocks 2..8 each staged on its parent, executed on both stores and
    // committed in place, as the node does
    val headers: Vector[BlockHeader] =
      val genesis = headerOn(None, 0, template.stateRoot.value)
      val one = headerOn(Some(genesis), 1, chain.first.stateRoot)
      val (built, _) = (2 to Blocks).foldLeft((Vector(genesis, one), chain.first)) { case ((done, parentRef), n) =>
        val txs: Seq[Tx] = Seq(slots(alice, (n - 1) -> n, (n + 39) -> (n - 1)), account(dave, n - 1, n - 1))
        def run(start: World): World =
          txs.foldLeft(start)((world, tx) => InMemoryWorldStateProxy.persistState(tx(world)))
        val staged = chain.state.stage(parentRef)
        val root = run(chain.hashed.world(parentRef.stateRoot)).stateRootHash
        run(worldOver(staged.storage, parentRef.stateRoot, chain.hashed.codes)).stateRootHash shouldBe root
        val header = headerOn(Some(done.last), n, root)
        val ref = BlockRef(header.hash.value, n, root)
        chain.state.commitCanonical(Some(staged), ref, chain.pointer(ref)) match
          case CommitOutcome.Applied(_) => (done :+ header, ref)
          case other                    => fail(s"block $n was not applied: $other")
      }
      built
    headers.foreach(h => writer.storeBlockHeader(h).commit())
    headers.scanLeft(BigInt(0))(_ + _.difficulty.value).tail.zip(headers).foreach { (td, h) =>
      writer.storeChainWeight(h.hash, ChainWeight.totalDifficultyOnly(td)).commit()
    }

    // the stopped node: nothing of the first store is kept but the data
    val state: PathStateStorage =
      new PathStateStorage(new PathNodeStorage(chain.source), new AppStateStorage(chain.source), 8, settings)
    state.anchor.value.hash shouldBe headers.last.hash.value

    def headerOf(number: Int): BlockHeader = headers(number)

    val reader: BlockchainReader =
      val s = storages.storages
      new BlockchainReader(
        s.blockHeadersStorage,
        s.blockBodiesStorage,
        s.blockNumberMappingStorage,
        s.stateStorage,
        s.receiptStorage,
        s.appStateStorage,
        s.chainWeightStorage,
        s.blockAccessListStorage,
        Some(state)
      )

    def finalized(): Option[FinalizedBlock] =
      Some(FinalizedBlock(finalizedAt, headerOf(finalizedAt).hash.value))

    def exporter(named: Option[FinalizedBlock] = finalized()): CheckpointExporter =
      new CheckpointExporter(
        chain.hashed.codes,
        reader,
        chainId = 1L,
        terminalTotalDifficulty = Option.when(proofOfStake)(BigInt(0)),
        finalizedBlock = () => named
      )

  private var tmpRoot: Path = uninitialized

  override def beforeEach(): Unit =
    tmpRoot = Files.createTempDirectory("checkpoint-scoped-export-spec")

  override def afterEach(): Unit =
    import scala.jdk.CollectionConverters.*
    val walk = Files.walk(tmpRoot)
    try walk.iterator.asScala.toSeq.reverse.foreach(p => Files.deleteIfExists(p))
    finally walk.close()
