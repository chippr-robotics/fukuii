package com.chipprbots.ethereum.admin

/** What a JSON-RPC listener asks before it serves a request (spec 023 S5a, T067): whether the node takes new work, and
  * a count of the work in flight that a drain waits on.
  *
  * A listener calls [[enter]] when a request arrives; `true` means it is admitted and counted, and the listener must
  * call [[exit]] once the answer is written, whatever the outcome. `false` means refused, counted nothing, and the
  * listener answers [[RpcGate.DrainingMessage]].
  */
trait RpcGate:

  /** Whether new RPC work is taken now. */
  def accepting: Boolean

  /** Counts one request as in flight and says whether it is admitted; a refusal leaves the count as it was. */
  def enter(): Boolean

  /** Ends the count of one admitted request. */
  def exit(): Unit

object RpcGate:

  /** The gate of a listener not tied to a lifecycle (tests, the faucet): always open, counts nothing. */
  val Open: RpcGate = new RpcGate:
    def accepting: Boolean = true
    def enter(): Boolean = true
    def exit(): Unit = ()

  /** The JSON-RPC error code of a refusal while draining or stopping. */
  val DrainingCode: Int = -32000

  val DrainingMessage: String = "node is draining"

  /** The HTTP body of a refusal: a JSON-RPC error with no id, since the request is not read. */
  val DrainingBody: String =
    s"""{"jsonrpc":"2.0","error":{"code":$DrainingCode,"message":"$DrainingMessage"},"id":null}"""
