package com.chipprbots.ethereum.jsonrpc.conformance

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*

import cats.effect.unsafe.IORuntime

import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.native.JsonMethods.*
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EphemOnTheHashLayout
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.jsonrpc.BlockParam
import com.chipprbots.ethereum.jsonrpc.DebugTracingService
import com.chipprbots.ethereum.jsonrpc.EthProofService
import com.chipprbots.ethereum.jsonrpc.EthSimulateJsonMethodsImplicits
import com.chipprbots.ethereum.jsonrpc.EthSimulateService
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.PendingSource
import com.chipprbots.ethereum.jsonrpc.ProofService.GetProofRequest
import com.chipprbots.ethereum.jsonrpc.ProofService.ProofAccount
import com.chipprbots.ethereum.jsonrpc.ProofService.StorageProofKey
import com.chipprbots.ethereum.jsonrpc.TraceService
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.ledger.HeaderTrustingBlockExecution
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** The execution-apis test chain of hive's rpc-compat simulator ([[RpcCompatNode]]) imported twice from its genesis, on
  * a hash store and on the unified layout, and what asks both the same: the JSON-RPC controller, and the services it is
  * not given.
  */
private[conformance] trait RpcReadersCompared extends Matchers:
  self: ScalaTestWithActorTestKit =>

  private given ActorSystem = system.toClassic
  private given ActorTestKit = testKit
  private given IORuntime = IORuntime.global

  private class Over(source: EphemDataSource) extends EphemDataSourceComponent:
    override val dataSource: EphemDataSource = source

  protected lazy val onHashes: RpcCompatNode =
    val node = new RpcCompatNode with EphemOnTheHashLayout
    node.importChain()
    node
  protected lazy val head: Block = onHashes.blockchainReader.getBestBlock.get

  /** The state's configuration on the unified layout. */
  protected def tuned(config: StateConfig): StateConfig = config

  /** Imports the chain on the unified layout: each block executed on the head and committed in place. */
  protected def importing(node: RpcCompatNode, execution: BlockExecution)(using BlockchainConfig): Unit =
    RpcCompatNode.blocks.foreach { block =>
      val weight = node.blockchainReader.getChainWeightByHash(block.header.parentHash).getOrElse(ChainWeight.zero)
      execution.executeAndValidateBlocks(List(block), weight, adoptEachBlock = true) match
        case (_, Some(error)) => throw new IllegalStateException(s"block ${block.header.number} not imported: $error")
        case _                => ()
    }

  protected lazy val onPositions: RpcCompatNode =
    val (node, execution) = unified(EphemDataSource(), tuned)
    importing(node, execution)(using node.blockchainConfig)
    node

  /** A node on the unified layout over `source`, started as the node starts, and what it imports blocks with. */
  protected def unified(
      source: EphemDataSource,
      configured: StateConfig => StateConfig
  ): (RpcCompatNode, BlockExecution) =
    val node = new RpcCompatNode:
      override lazy val storagesInstance
          : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
        new Over(source) with LocalPruningConfigBuilder with Storages.DefaultStorages with TestInstanceConfigProvider:
          override protected def statePathLive: Boolean = true
          override protected def stateConfig: StateConfig = configured(StateConfig(Config.config))
    // as the node imports on the unified layout: the genesis committed as rows, then every block executed on a
    // staged layer and committed in place with its record
    given BlockchainConfig = node.blockchainConfig
    // before the genesis, as a node starts: nothing where the state has no history
    node.storagesInstance.storages.pathStateStorage.foreach(_.settleHistory(drop = false))
    GenesisDataLoader
      .over(node.blockchainReader, node.blockchainWriter, node.storagesInstance.storages)
      .loadGenesisData()
    val execution = new HeaderTrustingBlockExecution(
      node.blockchain,
      node.blockchainReader,
      node.blockchainWriter,
      node.storagesInstance.storages.evmCodeStorage,
      node.mining.blockPreparator,
      new BlockValidation(node.mining, node.blockchainReader, node.blockQueue)
    )
    (node, execution)

  protected def state: PathStateStorage = onPositions.storagesInstance.storages.pathStateStorage.get

  protected def ask(node: RpcCompatNode, method: String, params: JValue*): JValue =
    val request = JsonRpcRequest("2.0", method, Some(JArray(params.toList)), Some(JInt(1)))
    RpcCompatVectors.wire(node.controller.handleRequest(request).unsafeRunSync())

  protected def hex(n: BigInt): JString = JString("0x" + n.toString(16))

  protected lazy val accounts: Seq[String] =
    (parse(RpcCompatNode.resource("genesis.json")) \ "alloc")
      .asInstanceOf[JObject]
      .obj
      .map("0x" + _._1.stripPrefix("0x"))

  protected def bothAnswer(method: String, params: JValue*): JValue =
    val fromPositions = ask(onPositions, method, params*)
    withClue(s"$method ${compact(render(JArray(params.toList)))}: ") {
      fromPositions shouldBe ask(onHashes, method, params*)
    }
    fromPositions

  /** The blocks behind the head that are asked about: one back, two, eight, and deeper. */
  protected lazy val behind: Seq[BigInt] =
    Seq(1, 2, 8, 20, 40).map(head.header.number.value - _).filter(_ > 0)

  protected def proofService(node: RpcCompatNode): EthProofService =
    new EthProofService(
      node.blockchain,
      node.blockchainReader,
      PendingSource.Unavailable,
      node.blockchainConfig.ethCompatibleStorage
    )

  protected def proof(
      node: RpcCompatNode,
      address: String,
      slots: Seq[Int],
      at: BlockParam
  ): Either[JsonRpcError, ProofAccount] =
    proofService(node)
      .getProof(
        GetProofRequest(
          Address(Hex.decode(address.stripPrefix("0x"))),
          slots.map(slot => StorageProofKey(BigInt(slot))),
          at
        )
      )
      .unsafeRunSync()
      .map(_.proofAccount)

  // The node's controller has no tracing service, so the services are built over each node and asked directly. A block
  // is traced on its PARENT's state: tracing the head itself is a read behind the head.
  protected def debug(node: RpcCompatNode): DebugTracingService =
    new DebugTracingService(
      node.blockchain,
      node.blockchainReader,
      node.mining,
      node.stxLedger,
      node.storagesInstance.storages.transactionMappingStorage,
      chainConfig = node.blockchainConfig
    )

  protected def traces(node: RpcCompatNode): TraceService =
    new TraceService(
      node.blockchain,
      node.blockchainReader,
      node.mining,
      node.stxLedger,
      node.storagesInstance.storages.transactionMappingStorage,
      chainConfig = node.blockchainConfig
    )

  protected lazy val traced: Seq[Block] = RpcCompatNode.blocks.filter(_.body.transactionList.nonEmpty).takeRight(6)

  protected def graphql(node: RpcCompatNode, query: String): io.circe.Json =
    node.graphQL.execute(query, None, None).unsafeRunSync()._2

  protected def simulate(node: RpcCompatNode, payload: String, at: JValue): Either[JsonRpcError, JValue] =
    val service = new EthSimulateService(
      node.blockchain,
      node.blockchainReader,
      node.storagesInstance.storages.evmCodeStorage,
      node.mining.blockPreparator,
      node.mining,
      node.blockchainConfig
    )
    for
      request <- EthSimulateJsonMethodsImplicits.eth_simulateV1.decodeJson(Some(JArray(List(parse(payload), at))))
      response <- service.ethSimulate(request).unsafeRunSync()
    yield EthSimulateJsonMethodsImplicits.eth_simulateV1.encodeJson(response)
