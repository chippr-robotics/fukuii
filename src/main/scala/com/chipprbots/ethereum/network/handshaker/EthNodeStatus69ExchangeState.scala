package com.chipprbots.ethereum.network.handshaker

import cats.effect.SyncIO

import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.forkid.ForkIdValidationResult.Connect
import com.chipprbots.ethereum.forkid.ForkIdValidator
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.RemoteStatus
import com.chipprbots.ethereum.network.PeerChurnStats
import com.chipprbots.ethereum.network.p2p.Message
import com.chipprbots.ethereum.network.p2p.MessageSerializable
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.ETH69
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Disconnect

/** ETH/69 status exchange handler (EIP-7642).
  *
  * Key differences from ETH64-68:
  *   - Status message removes totalDifficulty field
  *   - Status message reorders fields: [version, networkId, genesis, forkId, earliestBlock, latestBlock,
  *     latestBlockHash]
  *   - ForkId validation is still performed
  *   - TD is recovered from local ChainWeightStorage via latestBlockHash when the peer's block is already in our chain;
  *     falls back to block-number proxy otherwise
  */
case class EthNodeStatus69ExchangeState(
    handshakerConfiguration: NetworkHandshakerConfiguration,
    negotiatedCapability: Capability,
    supportsSnap: Boolean = false,
    peerCapabilities: List[Capability] = List.empty,
    clientId: String = ""
) extends NodeStatusExchangeState[ETHPackets.Status69.Status69]:

  import ETHPackets.Status69.Status69.* // toBytes for createStatusMsg
  import handshakerConfiguration.*

  def applyResponseMessage: PartialFunction[Message, HandshakerState[PeerInfo]] = {
    // ETH69MessageDecoder path: ETHPackets.Status69 (Phase 2b)
    case status: ETHPackets.Status69.Status69 =>
      handleStatus69Fields(
        status.protocolVersion,
        status.networkId,
        status.genesisHash,
        status.forkId,
        status.earliestBlock,
        status.latestBlock,
        status.latestBlockHash
      )

    // Legacy path: ETH69.Status (old decoder, for backward compat until Phase 3 cap retirement)
    case legacy: ETH69.Status =>
      handleStatus69Fields(
        legacy.protocolVersion,
        legacy.networkId,
        legacy.genesisHash,
        legacy.forkId,
        legacy.earliestBlock,
        legacy.latestBlock,
        legacy.latestBlockHash
      )
  }

  private def handleStatus69Fields(
      protocolVersion: Int,
      networkId: Long,
      genesisHash: org.apache.pekko.util.ByteString,
      forkId: ForkId,
      earliestBlock: BigInt,
      latestBlock: BigInt,
      latestBlockHash: org.apache.pekko.util.ByteString
  ): HandshakerState[PeerInfo] =
    import ForkIdValidator.syncIoLogger
    log.debug(
      "ETH69_STATUS: Received - protocolVersion={}, networkId={}, genesis={}, forkId={}, earliest={}, latest={}, latestHash={}",
      protocolVersion,
      networkId,
      genesisHash,
      forkId,
      earliestBlock,
      latestBlock,
      latestBlockHash
    )

    val localGenesisHeader = blockchainReader.genesisHeader
    val localGenesisHash = localGenesisHeader.hash.value

    if networkId != peerConfiguration.networkId then
      log.debug(
        "ETH69_STATUS: NetworkId mismatch! Local: {}, Remote: {} - disconnecting",
        peerConfiguration.networkId,
        networkId
      )
      DisconnectedState[PeerInfo](Disconnect.Reasons.UselessPeer, wrongNetwork = true)
    else if genesisHash != localGenesisHash then
      log.debug(
        "ETH69_STATUS: Genesis hash mismatch! Local: {}, Remote: {} - disconnecting",
        localGenesisHash,
        genesisHash
      )
      DisconnectedState[PeerInfo](Disconnect.Reasons.UselessPeer, wrongNetwork = true)
    else if earliestBlock > latestBlock then
      // spec 018 C9, herald H2: go-ethereum refuses this Status (`eth/protocols/eth/handshake.go`,
      // errInvalidBlockRange), as fukuii already refuses such a BlockRangeUpdate (PeerActor)
      log.warn(
        "ETH69_STATUS: invalid block range earliest={} > latest={} - disconnecting",
        earliestBlock,
        latestBlock
      )
      DisconnectedState[PeerInfo](Disconnect.Reasons.BreachOfProtocol)
    else
      val localBestBlock = blockchainReader.getBestBlockNumber
      // A head timestamp of zero is DATA, not a missing value — see EthNodeStatus68ExchangeState's identical
      // comment. Only a genuinely missing header falls back to genesis, logged as the anomaly it is.
      val localBestTimestamp = blockchainReader
        .getBlockHeaderByNumber(localBestBlock)
        .map(_.unixTimestamp)
        .getOrElse {
          log.warn(
            "ETH69_STATUS: no stored header for best block {} — falling back to the genesis timestamp for the fork id.",
            localBestBlock
          )
          localGenesisHeader.unixTimestamp
        }
      (for validationResult <-
          ForkIdValidator.validatePeer[SyncIO](
            localGenesisHash,
            localGenesisHeader.unixTimestamp.toLong,
            blockchainConfig
          )(
            localBestBlock,
            localBestTimestamp.toLong,
            forkId
          )
      yield
        log.debug("ETH69_STATUS: ForkId validation result: {}", validationResult)
        validationResult match
          case Connect =>
            log.debug("ETH69_STATUS: ForkId validation passed - accepting peer")
            val (resolvedChainWeight, resolvedSource) = blockchainReader.resolveETH69ChainWeight(
              latestBlockHash,
              latestBlock,
              isPoWChain = blockchainConfig.terminalTotalDifficulty.isEmpty
            )
            log.debug(
              "ETH69_STATUS: TD resolved - totalDifficulty={}, latestBlock={}, source={}",
              resolvedChainWeight.totalDifficulty,
              latestBlock,
              resolvedSource
            )
            ConnectedState(
              PeerInfo.withForkAccepted(
                RemoteStatus(
                  negotiatedCapability,
                  networkId,
                  resolvedChainWeight,
                  latestBlockHash,
                  genesisHash,
                  supportsSnap,
                  peerCapabilities,
                  latestBlock = Some(latestBlock),
                  earliestBlock = Some(earliestBlock),
                  remoteClientId = clientId
                )
              )
            )
          case other =>
            PeerChurnStats.global.recordForkIdRejected()
            log.debug("ETH69_STATUS: ForkId validation failed: {} - disconnecting", other)
            DisconnectedState[PeerInfo](Disconnect.Reasons.UselessPeer)
      ).unsafeRunSync()

  override protected def createStatusMsg(): MessageSerializable =
    val bestBlockHeader = getBestBlockHeader()
    val bestBlockNumber = blockchainReader.getBestBlockNumber
    val genesisHeader = blockchainReader.genesisHeader
    val genesisHash = genesisHeader.hash.value

    // Compute ForkId from current block (same as ETH64-68). `bestBlockHeader` is a real header,
    // so a zero timestamp is the chain's actual genesis time, not a missing value — substituting
    // wall-clock here made every timestamp fork look passed and broke the status exchange on any
    // chain whose genesis declares timestamp 0.
    val forkId =
      ForkId.create(genesisHash, genesisHeader.unixTimestamp.toLong, blockchainConfig)(
        bestBlockNumber,
        bestBlockHeader.unixTimestamp.toLong
      )

    // ETH/69: no TD, use block range instead. Use ETHPackets.Status69.Status69 (canonical type).
    val status = ETHPackets.Status69.Status69(
      protocolVersion = negotiatedCapability.version,
      networkId = peerConfiguration.networkId,
      genesisHash = genesisHash,
      forkId = forkId,
      // spec 018 C9 d6/d8: what this node holds, read at send time; 0 only on a node that holds every block
      earliestBlock = appStateStorage.historyRange.current.advertisedEarliest(bestBlockNumber),
      latestBlock = bestBlockNumber,
      latestBlockHash = bestBlockHeader.hash.value
    )

    log.debug(
      "ETH69_STATUS: Sending - networkId={}, genesis={}, forkId={}, earliest={}, latest={}, latestHash={}",
      status.networkId,
      genesisHash,
      forkId,
      status.earliestBlock,
      status.latestBlock,
      bestBlockHeader.hash
    )

    status
