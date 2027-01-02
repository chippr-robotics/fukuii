package com.chipprbots.ethereum

object KeyTool:

  def main(args: Array[String]): Unit =
    vm.EvmThreadSettings.checkOrExit() // as the node does, before anything else (B-1057)
    sun.security.tools.keytool.Main.main(args)
