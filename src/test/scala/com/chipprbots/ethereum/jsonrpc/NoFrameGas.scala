package com.chipprbots.ethereum.jsonrpc

import cats.effect.IO

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.ledger.FrameGasEstimator

/** For the specs that stub [[TxGasEstimator]] and fill no frame transaction. */
trait NoFrameGas extends FrameGas:
  private def unexpected[A]: IO[A] = IO.raiseError(new IllegalStateException("no frame transaction is filled here"))
  def frameGas(request: FrameGasEstimator.Request, head: BlockHeader): IO[Either[JsonRpcError, FrameTransaction]] =
    unexpected
  def frameCheck(tx: FrameTransaction, awaited: Set[Int], head: BlockHeader): IO[Either[JsonRpcError, Unit]] =
    unexpected
