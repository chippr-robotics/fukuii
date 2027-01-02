package com.chipprbots.ethereum.faucet

import com.chipprbots.ethereum.faucet.jsonrpc.FaucetServer
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.vm.EvmThreadSettings

object Faucet extends Logger:

  def main(args: Array[String]): Unit =
    EvmThreadSettings.checkOrExit() // as the node does, before anything else (B-1057)
    (new FaucetServer).start()
