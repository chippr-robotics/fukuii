package com.chipprbots.ethereum.jsonrpc.mcp

import java.time.Instant

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.consensus.engine.EngineCall
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.NetworkType

/** The blocks the consensus client last named safe and finalized, as `eth_getBlockByNumber` resolves those tags: none
  * before it has named one since the node started, or where the block is not here.
  */
final case class Checkpoints(safe: Option[BlockHeader] = None, finalized: Option[BlockHeader] = None)

/** What of the chain up to `head` is settled, and by whose word (B-1301): on proof of stake the consensus client's, on
  * proof of work nobody's.
  */
private[mcp] enum Finality:
  case ProofOfWork
  case ProofOfStake(checkpoints: Checkpoints, lastCall: Option[EngineCall], head: HeadView, now: Instant)

  def lines: List[String] = this match
    case ProofOfWork => List(s"Finality: ${Finality.NoneOnWork}")
    case ProofOfStake(blocks, call, head, now) =>
      def shown(block: Option[BlockHeader]): String = block.fold(Finality.NotNamed)(h =>
        s"${h.number}, ${Finality.behind(h, head)} blocks behind the head, hash ${McpNodeReads.hex(h.hash.value)}"
      )
      val spoke = call.fold("has not called since the node started")(c =>
        s"last spoke ${Show.ago(Instant.ofEpochMilli(c.atMs), now)} (engine_forkchoiceUpdated, answered ${c.status})"
      )
      List(
        s"Safe Block: ${shown(blocks.safe)}",
        s"Finalized Block: ${shown(blocks.finalized)}",
        s"Consensus Client: $spoke"
      )

  def text: String = lines.map(l => s"\n  $l").mkString

  def json: JObject = this match
    case ProofOfWork => ("kind" -> "none") ~ ("why" -> Finality.NoneOnWork)
    case ProofOfStake(blocks, call, head, now) =>
      def shown(block: Option[BlockHeader]): Option[JObject] =
        block.map(h => BlockJson.at(h) ~ ("blocksBehindHead" -> Exact.number(Finality.behind(h, head))))
      ("kind" -> "proof_of_stake") ~
        ("safe" -> shown(blocks.safe)) ~
        ("finalized" -> shown(blocks.finalized)) ~
        ("consensusClient" -> call.map { c =>
          val at = Instant.ofEpochMilli(c.atMs)
          ("lastForkchoiceUpdated" -> Show.time(at)) ~
            ("secondsAgo" -> java.time.Duration.between(at, now).toSeconds.max(0L)) ~
            ("status" -> c.status)
        })

  def notes: List[String] = this match
    case ProofOfWork => Nil
    case ProofOfStake(blocks, call, _, _) =>
      List(
        Option.when(call.isEmpty)(
          "The consensus client has not called since the node started: without it a proof-of-stake node does not move"
        ),
        Option.when(blocks.safe.isEmpty || blocks.finalized.isEmpty)(
          s"A safe or finalized block that is missing is ${Finality.NotNamed}"
        )
      ).flatten

private[mcp] object Finality:
  val NoneOnWork: String =
    "none, the chain is proof of work: it has no safe or finalized block, and a block only gets harder to replace " +
      "with each one after it"

  val NotNamed: String = "not known: the consensus client has named none since the node started, or it is not here"

  def apply(deps: McpDependencies, head: HeadView, now: Instant = Instant.now()): Finality =
    if staysOnWork(deps.blockchainConfig) then ProofOfWork
    else ProofOfStake(deps.facts.checkpoints(), deps.facts.lastForkchoice(), head, now)

  /** Whether the chain never leaves proof of work: Ethereum Classic, and a chain of Ethereum's rules whose
    * configuration has no merge. One that has a merge ahead is not told from a node that still syncs the blocks before
    * it.
    */
  private def staysOnWork(config: BlockchainConfig): Boolean =
    config.networkType == NetworkType.ETC ||
      (config.terminalTotalDifficulty.isEmpty && !config.isPostMerge(Long.MaxValue - 1, Timestamp(Long.MaxValue)))

  private def behind(h: BlockHeader, head: HeadView): BigInt = (head.number - h.number.value).max(0)

  /** The block `name` stands for where it is `safe` or `finalized`; None for any other name. */
  def named(deps: McpDependencies, name: String): Option[BlockHeader] =
    val tag = name.trim.toLowerCase
    val pick: Option[Checkpoints => Option[BlockHeader]] = tag match
      case "safe"      => Some(_.safe)
      case "finalized" => Some(_.finalized)
      case _           => None
    pick.map { of =>
      if staysOnWork(deps.blockchainConfig) then
        throw new McpToolError(
          McpErrorCode.InvalidInput,
          s"there is no $tag block: the chain is proof of work, and has none",
          Some("Ask for 'latest', or for a block some way below it by its number: the deeper, the harder to replace.")
        )
      of(deps.facts.checkpoints()).getOrElse(
        throw new McpToolError(
          McpErrorCode.NotSynced,
          s"the $tag block is ${Finality.NotNamed}",
          Some("Read mcp_sync_status for when the consensus client last spoke, and call again after it has.")
        )
      )
    }

  val schema: JValue = OutputSchema.nested(
    "What of the chain is settled",
    List("kind"),
    "kind" -> OutputSchema.text("proof_of_stake, or none on proof of work"),
    "why" -> OutputSchema.text("Why there is none"),
    "safe" -> checkpoint("The safe block, where the consensus client named one"),
    "finalized" -> checkpoint("The finalized block, likewise"),
    "consensusClient" -> OutputSchema.nested(
      "Its last engine_forkchoiceUpdated, if there was one since the start",
      Nil,
      "lastForkchoiceUpdated" -> OutputSchema.text("When"),
      "secondsAgo" -> OutputSchema.number("How long ago"),
      "status" -> OutputSchema.text("What the node answered")
    )
  )

  private def checkpoint(description: String): JValue = OutputSchema.nested(
    description,
    List("number", "hash"),
    "number" -> OutputSchema.number("Its number"),
    "hash" -> OutputSchema.text("Its hash"),
    "blocksBehindHead" -> OutputSchema.number("How far below the best block")
  )
