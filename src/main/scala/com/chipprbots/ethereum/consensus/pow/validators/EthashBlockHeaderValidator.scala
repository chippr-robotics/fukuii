package com.chipprbots.ethereum.consensus.pow
package validators

import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderDifficultyError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.utils.BlockchainConfig

/** A block header validator for Ethash.
  */
object EthashBlockHeaderValidator:

  /** The light caches of the seal check: the process's one provider, shared with the pool (spec 031 S1). It holds two
    * epochs, as the validator's own cache did, and keys them by epoch and seed (see [[EthashCacheProvider]]).
    */
  private[pow] val cacheProvider: EthashCacheProvider = EthashCacheProvider.shared

  /** Validates [[com.chipprbots.ethereum.domain.BlockHeader.nonce]] and
    * [[com.chipprbots.ethereum.domain.BlockHeader.mixHash]] are correct based on validations stated in section 4.4.4 of
    * http://paper.gavwood.com/
    *
    * @param blockHeader
    *   BlockHeader to validate.
    * @return
    *   BlockHeaderValid if valid, HeaderDifficultyError for a difficulty of 0 or below (core-geth `verifySeal` refuses
    *   it before it hashes: `errInvalidDifficulty`, B-164), or HeaderPoWError otherwise
    */
  def validateHeader(
      blockHeader: BlockHeader
  )(implicit blockchainConfig: BlockchainConfig): Either[BlockHeaderError, BlockHeaderValid] =
    if blockHeader.difficulty.value.signum <= 0 then Left(HeaderDifficultyError)
    else validateSeal(blockHeader)

  /** The seal: from the cell [[EthashSealPrewarm]] made for this header if there is one (computed ahead on the
    * verification pool, or here if no worker has started it), else checked here as always. Either way by
    * [[EthashSeal.check]] against the cache of the header's epoch: the same result, at the same point of the header's
    * validation (B-1049).
    */
  private def validateSeal(
      blockHeader: BlockHeader
  )(implicit blockchainConfig: BlockchainConfig): Either[BlockHeaderError, BlockHeaderValid] =
    EthashSealPrewarm.shared.take(blockHeader).getOrElse(EthashSeal.check(blockHeader, cacheOf(blockHeader)))

  // The light cache of the header's epoch, built here if it is not held.
  private def cacheOf(blockHeader: BlockHeader)(implicit blockchainConfig: BlockchainConfig): EthashLightCache =
    cacheProvider.forBlock(blockHeader.number.toLong, blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong)
