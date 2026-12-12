package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.implicits.*

import enumeratum.*
import mouse.all.*

import com.chipprbots.ethereum.consensus.mining.Mining
import com.chipprbots.ethereum.consensus.pow.miners.MockedMiner.MineBlocks
import com.chipprbots.ethereum.consensus.pow.miners.MockedMiner.MockedMinerResponse
import com.chipprbots.ethereum.consensus.pow.miners.MockedMiner.MockedMinerResponses
import com.chipprbots.ethereum.consensus.pow.miners.MockedMiner.MockedMinerResponses.*
import com.chipprbots.ethereum.jsonrpc.QAService.*
import com.chipprbots.ethereum.jsonrpc.QAService.MineBlocksResponse.MinerResponseType
import com.chipprbots.ethereum.utils.FenceState
import com.chipprbots.ethereum.utils.Logger

/** @param fence
  *   the node's fence (spec 023 S5b-2): while it is up `qa_mineBlocks` is refused with -32021
  */
class QAService(
    mining: Mining,
    fence: FenceState = FenceState.Never
) extends Logger:

  /** qa_mineBlocks that instructs mocked miner to mine given number of blocks
    *
    * @param req
    *   with requested block's data
    * @return
    *   nothing
    */
  def mineBlocks(req: MineBlocksRequest): ServiceResponse[MineBlocksResponse] =
    if fence.isFenced then
      // spec 023 S5b-2: nothing is mined while fenced; the import sink would refuse what was. Said at debug, as the
      // getWork refusal is: a client polling through a long fence would flood the log at WARN
      IO {
        log.debug("qa_mineBlocks refused: the node is fenced")
        Left(JsonRpcError.IngestFenced)
      }
    else
      mining
        .askMiner(MineBlocks(req.numBlocks, req.withTransactions, req.parentBlock))
        .map(_ |> (MineBlocksResponse(_)) |> (_.asRight))
        .handleError { throwable =>
          log.debug("Unable to mine requested blocks", throwable)
          Left(JsonRpcError.InternalError)
        }

object QAService:
  case class MineBlocksRequest(numBlocks: Int, withTransactions: Boolean, parentBlock: Option[ByteString] = None)
  case class MineBlocksResponse(responseType: MinerResponseType, message: Option[String])
  object MineBlocksResponse:
    def apply(minerResponse: MockedMinerResponse): MineBlocksResponse =
      MineBlocksResponse(MinerResponseType(minerResponse), extractMessage(minerResponse))

    private def extractMessage(response: MockedMinerResponse): Option[String] = response match
      case MinerIsWorking | MiningOrdered | MinerNotExist => None
      case MiningError(msg)                               => Some(msg)
      case MinerNotSupported(msg)                         => Some(msg.toString)

    sealed trait MinerResponseType extends EnumEntry
    object MinerResponseType extends Enum[MinerResponseType]:
      val values: IndexedSeq[MinerResponseType] = findValues

      case object MinerIsWorking extends MinerResponseType
      case object MiningOrdered extends MinerResponseType
      case object MinerNotExist extends MinerResponseType
      case object MiningError extends MinerResponseType
      case object MinerNotSupport extends MinerResponseType

      def apply(minerResponse: MockedMinerResponse): MinerResponseType = minerResponse match
        case MockedMinerResponses.MinerIsWorking       => MinerIsWorking
        case MockedMinerResponses.MiningOrdered        => MiningOrdered
        case MockedMinerResponses.MinerNotExist        => MinerNotExist
        case MockedMinerResponses.MiningError(_)       => MiningError
        case MockedMinerResponses.MinerNotSupported(_) => MinerNotSupport
