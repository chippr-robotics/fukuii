package com.chipprbots.ethereum.transactions

import java.util.concurrent.TimeUnit

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Timer

import com.chipprbots.ethereum.metrics.MetricsContainer

/** How transactions enter the chain's ingest (spec 023 FR-010, SC-006): how long the ingest's admission of a locally
  * submitted transaction takes, and what became of each transaction a non-ingest role was asked to forward.
  *
  * Recording changes nothing that is decided: each method is called once the answer is known. Initialised at node start
  * (`StdNode.startMetricsClient`), before any request (TL3); a builder that does not start a node touches it first on
  * its first admission or forward.
  */
object TxIngressMetrics extends MetricsContainer:

  private def admission(outcome: String): Timer =
    Timer
      .builder(s"${metrics.metricsPrefix}.txpool.admission.duration")
      .description("One local admission by the ingest: decoding, validation at the head and the pool (spec 023 SC-006)")
      .tag("outcome", outcome)
      .publishPercentileHistogram()
      .register(metrics.registry)

  private val admitted: Timer = admission("admitted")
  private val refused: Timer = admission("refused")

  /** One `eth_sendRawTransaction` admission, from the call to the pool's answer; `accepted` when the pool took it. */
  def admissionTook(nanos: Long, accepted: Boolean): Unit =
    (if accepted then admitted else refused).record(nanos, TimeUnit.NANOSECONDS)

  private def forwarded(outcome: String): Counter =
    Counter
      .builder(s"${metrics.metricsPrefix}.txforward.requests")
      .description("Transactions a non-ingest role was asked to forward to its ingest, by outcome (spec 023 FR-010)")
      .tag("outcome", outcome)
      .register(metrics.registry)

  /** The ingest answered (a result or an error of its own). */
  val Answered: Counter = forwarded("answered")

  /** The bucket was empty: -32022, nothing sent. */
  val Capped: Counter = forwarded("capped")

  /** The ingest could not be reached, did not answer in time, or answered something that is not JSON-RPC. */
  val Failed: Counter = forwarded("failed")
