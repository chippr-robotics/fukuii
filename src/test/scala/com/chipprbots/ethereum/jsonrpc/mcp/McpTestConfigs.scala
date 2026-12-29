package com.chipprbots.ethereum.jsonrpc.mcp

import com.chipprbots.ethereum.domain.ChainId
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ForkBlockNumbers
import com.chipprbots.ethereum.utils.ForkTimestamps
import com.chipprbots.ethereum.utils.MonetaryPolicyConfig
import com.chipprbots.ethereum.utils.NetworkType

/** One chain of each family for the MCP specs. */
object McpTestConfigs:

  val etc: BlockchainConfig = BlockchainConfig(
    chainId = ChainId(61),
    networkId = 1,
    maxCodeSize = None,
    // the forks that change the reward on Ethereum, which Ethereum Classic does not have
    forkBlockNumbers = ForkBlockNumbers.Empty.copy(
      byzantiumBlockNumber = BigInt(Long.MaxValue),
      constantinopleBlockNumber = BigInt(Long.MaxValue)
    ),
    customGenesisFileOpt = None,
    customGenesisJsonOpt = None,
    accountStartNonce = UInt256.Zero,
    monetaryPolicyConfig =
      MonetaryPolicyConfig(5000000, 0.2, BigInt("5000000000000000000"), BigInt("4000000000000000000")),
    daoForkConfig = None,
    bootstrapNodes = Set(),
    ethCompatibleStorage = true
  )

  val eth: BlockchainConfig = etc.copy(
    chainId = ChainId(11155111),
    networkId = 11155111,
    networkType = NetworkType.ETH,
    forkTimestamps = ForkTimestamps(shanghaiTimestamp = Some(1000), cancunTimestamp = Some(9000000000L))
  )
