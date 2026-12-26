package com.chipprbots.ethereum.blockchain.sync.regular

import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.RepairOutcome
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.jsonrpc.CallErrors
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingCodeException
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation

/** Contract code missing from the disk, met while a heavier side branch is executed beside the head (B-1219): it is
  * fetched by its hash as a node of the state is by its position ([[SideBranchHoleSpec]], whose chain, node and oracle
  * these are), and code the branch deployed itself never is.
  */
class SideBranchCodeSpec extends AnyFlatSpec with Matchers:
  import SideBranchHoleSpec.*

  "A heavier side branch that meets missing code" should "ask for it by its hash, move nothing, and be adopted once it is written" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    lose(ReaderCode)
    asksFor(node.evaluate(side), ReaderCode, chain(2))
    node.bestHash shouldBe chain.last.hash
    side.foreach(block => node.blockQueue.isQueued(block.hash) shouldBe true)
    node.feed.refusedWeight shouldBe None
    node.codes.repairCode(hashOf(ReaderCode), ReaderCode) shouldBe RepairOutcome.Written
    node.evaluate(side) shouldBe a[ChainReorganised]
    node.holds(oracle, side.last)

  it should "do so whichever way it loads the code of the account" taggedAs (UnitTest, ConsensusTest) in new Case(
    waspFromBlockOne = true
  ):
    Seq(LoadsSizeOf, LoadsCodeOf, LoadsHashOf, CallsIt, Delegated).foreach { by =>
      val branch = oracle.side(chain(2), Seq(5000), _ => Does.Calls(by.at))
      lose(ReaderCode)
      asksFor(node.evaluate(branch), ReaderCode, chain(2))
      node.bestHash shouldBe chain.last.hash
      node.codes.repairCode(hashOf(ReaderCode), ReaderCode) shouldBe RepairOutcome.Written
    }
    // the code that says where the account delegates to is code as well
    val delegated: List[Block] = oracle.side(chain(2), Seq(5000), _ => Does.Calls(Delegated.at))
    lose(Delegated.code)
    asksFor(node.evaluate(delegated), Delegated.code, chain(2))
    node.codes.repairCode(Delegated.codeHash, Delegated.code) shouldBe RepairOutcome.Written
    node.evaluate(delegated) shouldBe a[ChainReorganised]
    node.holds(oracle, delegated.last)

  it should "read code an earlier block of it deployed, and ask by the state the failing block stands on" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    val branch: List[Block] = deploying
    lose(ReaderCode)
    // the first deploys, the second calls what it deployed, and only the third needs what is missing
    asksFor(node.evaluate(branch), ReaderCode, branch(1))
    branch(1).header.stateRoot should not be chain(2).header.stateRoot
    node.codes.repairCode(hashOf(ReaderCode), ReaderCode) shouldBe RepairOutcome.Written
    node.evaluate(branch) shouldBe a[ChainReorganised]
    node.holds(oracle, branch.last)

  it should "read code deployed by a side block kept as a forward layer" taggedAs (UnitTest, ConsensusTest) in new Case:
    val branch: List[Block] = deploying
    node.evaluate(List(branch.head, oracle.invalidChild(branch.head))) shouldBe a[BlockImportFailed]
    node.keepsALayerOf(branch.head) shouldBe true
    node.bestHash shouldBe chain.last.hash
    node.evaluate(branch.tail) shouldBe a[ChainReorganised]
    node.holds(oracle, branch.last)

  it should "ask for it where the side blocks it stands on meet it, executed again after a restart" taggedAs (
    UnitTest,
    ConsensusTest
  ) in new Case:
    val branch: List[Block] =
      oracle.side(chain(2), Seq(1000, 1000, 5000), at => if at == 0 then Does.LeavesItAlone else Does.Reads)
    node.evaluate(branch.take(2) :+ oracle.invalidChild(branch(1))) shouldBe a[BlockImportFailed]
    val restarted = new Node(node.source)
    restarted.codes.remove(hashOf(ReaderCode)).commit()
    asksFor(restarted.evaluate(List(branch.last)), ReaderCode, branch.head)
    restarted.codes.repairCode(hashOf(ReaderCode), ReaderCode) shouldBe RepairOutcome.Written
    restarted.evaluate(List(branch.last)) shouldBe a[ChainReorganised]
    restarted.holds(oracle, branch.last)

  "The importer" should "fetch the code, store it, and adopt the branch with one fetch" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    // absent, and there with bytes that are not it
    Seq(None, Some(ByteString(0x00))).foreach { stored =>
      val at = new Node(EphemDataSource())
      at.evaluate(chain) shouldBe a[BlockImportedToTop]
      at.codes.remove(hashOf(ReaderCode)).commit()
      stored.foreach(at.codes.put(hashOf(ReaderCode), _).commit())
      at.running { importer =>
        importer ! picked(side)
        val asked = asksForTheCode(at)
        asked.stateRoot shouldBe Some(chain(2).header.stateRoot.value)
        at.bestHash shouldBe chain.last.hash
        asked.replyTo ! BlockFetcher.FetchedStateNode(List(ReaderCode))
        at.fetcher.awaitCond(at.bestHash == side.last.hash, 15.seconds)
        at.pathState.clock.awaitRest()
        at.codes.get(hashOf(ReaderCode)) shouldBe Some(ReaderCode)
        at.holds(oracle, side.last)
        at.feed.refusedWeight shouldBe None
        at.fetcher.receiveWhile(500.millis, 100.millis) { case m => m }.collect { case m: BlockFetcher.FetchStateNode =>
          m
        } shouldBe Nil
      }
    }

  it should "write no bytes that are not the code, and take the code when it comes" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    lose(ReaderCode)
    node.running { importer =>
      side.foreach(node.queued(importer, _))
      val asked = asksForTheCode(node)
      node.settled(importer)
      val wrong = ByteString("not the code".getBytes)
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(wrong))
      node.settled(importer)
      node.codes.get(hashOf(wrong)) shouldBe None
      node.codes.get(hashOf(ReaderCode)) shouldBe None
      node.bestHash shouldBe chain.last.hash
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(ReaderCode))
      node.fetcher.awaitCond(node.bestHash == side.last.hash, 15.seconds)
    }

  it should "take announced and mined blocks onto the head while the code is fetched" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    lose(ReaderCode)
    node.running { importer =>
      importer ! picked(side)
      val asked = asksForTheCode(node)
      val announced = oracle.beside(chain.last)
      node.becomesTheHead(importer, announced)
      val mined = oracle.beside(announced)
      node.fetcher.awaitCond({ importer ! BlockImporter.MinedBlock(mined); node.bestHash == mined.hash }, 10.seconds)
      node.feed.refusedWeight shouldBe None
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(ReaderCode))
      node.fetcher.awaitCond(node.bestHash == side.last.hash, 15.seconds)
      node.pathState.clock.awaitRest()
      node.holds(oracle, side.last)
    }

  it should "fetch at once code a block on the head misses, in the place of what a side branch waits for" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    lose(ReaderCode)
    lose(CallsIt.code)
    node.running { importer =>
      side.foreach(node.queued(importer, _))
      val beside = asksForTheCode(node)
      node.settled(importer)
      val next = oracle.side(chain.last, Seq(1000), _ => Does.Calls(CallsIt.at))
      node.codes.put(hashOf(ReaderCode), ReaderCode).commit()
      importer ! picked(next)
      val asked = node.asked()
      asked.hash shouldBe CallsIt.codeHash
      asked.stateRoot shouldBe Some(chain.last.header.stateRoot.value)
      beside.replyTo ! new BlockFetcher.NoStateNode(beside.hash)
      asked.replyTo ! BlockFetcher.FetchedStateNode(List(CallsIt.code))
      node.fetcher.awaitCond(node.bestHash == next.last.hash, 15.seconds)
      node.feed.refusedWeight shouldBe None
    }

  it should "tell the escalation, and not try the branch, when the code could not be stored" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    val storesNone: Node = new Node(EphemDataSource()):
      override protected def importersCode: EvmCodeStorage = new EvmCodeStorage(source):
        override def repairCode(hash: ByteString, code: ByteString): RepairOutcome =
          throw new IllegalStateException("no write, by the test")
    storesNone.evaluate(chain) shouldBe a[BlockImportedToTop]
    storesNone.codes.remove(hashOf(ReaderCode)).commit()
    storesNone.running { importer =>
      side.foreach(storesNone.queued(importer, _))
      asksForTheCode(storesNone).replyTo ! BlockFetcher.FetchedStateNode(List(ReaderCode))
      storesNone.fetcher.awaitCond(storesNone.feed.refusedWeight.isDefined, 10.seconds)
      storesNone.codes.get(hashOf(ReaderCode)) shouldBe None
      storesNone.settled(importer)
      storesNone.bestHash shouldBe chain.last.hash
    }

  it should "have the state given up once the branch has grown by 64 blocks and no peer serves the code" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    lose(ReaderCode)
    node.running { importer =>
      side.foreach(node.queued(importer, _))
      asksForTheCode(node).replyTo ! BlockFetcher.FetchedStateNode(Nil)
      node.fetcher.awaitCond(node.feed.refusedWeight.isDefined, 10.seconds)
      node.escalated shouldBe empty
      val grown = oracle.extend(side.last, 64)
      grown.foreach { block =>
        node.queued(importer, block)
        node.asked().replyTo ! BlockFetcher.FetchedStateNode(Nil)
      }
      importer ! BlockImporter.ImportNewBlock(grown.last, PeerId("peer"))
      node.fetcher.fishForMessage(20.seconds) {
        case m: BlockFetcher.FetchStateNode =>
          m.replyTo ! BlockFetcher.FetchedStateNode(Nil)
          false
        case _ => node.escalated.nonEmpty
      }: Unit
      node.escalated.toList shouldBe List(EscalationKind.LocalFault)
      node.bestHash shouldBe chain.last.hash
    }

  it should "tell the escalation and ask nobody when missing nodes are not to be fetched" taggedAs (
    UnitTest,
    SyncTest
  ) in new Case:
    val fetchesNone = new Node(EphemDataSource(), redownloads = false)
    fetchesNone.evaluate(chain) shouldBe a[BlockImportedToTop]
    fetchesNone.codes.remove(hashOf(ReaderCode)).commit()
    fetchesNone.running { importer =>
      importer ! picked(side)
      fetchesNone.fetcher.awaitCond(fetchesNone.feed.refusedWeight.isDefined, 10.seconds)
      fetchesNone.fetcher.receiveWhile(500.millis, 100.millis) { case m => m }.collect {
        case m: BlockFetcher.FetchStateNode => m
      } shouldBe Nil
      fetchesNone.bestHash shouldBe chain.last.hash
    }

  /** The chain and the branch of [[SideBranchHoleSpec]]; on ETC with Wasp from block 1, where EIP-7702 is, if asked. */
  private class Case(waspFromBlockOne: Boolean = false):
    // every fork through Spiral at genesis
    private lazy val wasp: BlockchainConfig =
      Config.blockchains
        .blockchains("etc")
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
        .copy(
          daoForkConfig = None,
          etcForkSchedule = EtcForkSchedule(Some(ForkActivation.AtBlock(1))),
          treasuryAddress = Address(0)
        )
    val oracle: Oracle = if waspFromBlockOne then new Oracle(wasp, HefPostOlympia(0)) else new Oracle
    val chain: List[Block] = oracle.extend(oracle.genesis, 6)
    lazy val side: List[Block] = oracle.side(chain(2), Seq(1000, 1000, 5000))
    val node: Node = if waspFromBlockOne then new Node(EphemDataSource(), rules = wasp) else new Node(EphemDataSource())
    node.evaluate(chain) shouldBe a[BlockImportedToTop]

    /** A branch whose first block deploys a contract, whose second calls it and whose third calls the reader. */
    def deploying: List[Block] =
      val deployed = CallErrors.createAddress(SenderAddress, chain(2).number.value)
      node.codes.get(hashOf(DeployedCode)) shouldBe None
      oracle.side(
        chain(2),
        Seq(1000, 1000, 5000),
        at => Seq(Does.Deploys, Does.Calls(deployed), Does.Reads)(at)
      )

    def hashOf(code: ByteString): ByteString = ByteString(kec256(code.toArray))
    def lose(code: ByteString): Unit = node.codes.remove(hashOf(code)).commit()

    def asksFor(answer: BlockImportResult, code: ByteString, executedOn: Block): Unit = answer match
      case beside: MissingNodeBesideTheHead =>
        beside.reason shouldBe a[MissingCodeException]
        beside.reason.hash shouldBe hashOf(code)
        beside.stateRoot shouldBe Some(executedOn.header.stateRoot.value)
      case other => fail(s"the code is not asked for: $other")

    def asksForTheCode(of: Node): BlockFetcher.FetchStateNode =
      val asked = of.asked()
      asked.hash shouldBe hashOf(ReaderCode)
      asked.isByteCode shouldBe true
      asked.paths shouldBe None
      asked

    def picked(blocks: List[Block]): BlockImporter.Command =
      BlockImporter.FetcherResponse(BlockFetcher.PickedBlocks(NonEmptyList.fromListUnsafe(blocks)))
