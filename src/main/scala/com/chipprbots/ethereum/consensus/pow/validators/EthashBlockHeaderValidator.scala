package com.chipprbots.ethereum.consensus.pow
package validators

import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderDifficultyError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderPoWError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.crypto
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

  private def validateSeal(
      blockHeader: BlockHeader
  )(implicit blockchainConfig: BlockchainConfig): Either[BlockHeaderError, BlockHeaderValid] =
    import EthashUtils.*

    val powCacheData =
      cacheProvider.forBlock(blockHeader.number.toLong, blockchainConfig.forkBlockNumbers.ecip1099BlockNumber.toLong)

    val proofOfWork = hashimotoLight(
      crypto.kec256(BlockHeader.getEncodedWithoutNonce(blockHeader)),
      blockHeader.nonce.toArray[Byte],
      powCacheData.dagSize,
      powCacheData.cache
    )

    if proofOfWork.mixHash == blockHeader.mixHash.value && checkDifficulty(blockHeader.difficulty.value, proofOfWork)
    then Right(BlockHeaderValid)
    else Left(HeaderPoWError)
