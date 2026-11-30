package com.chipprbots.ethereum.domain

import com.chipprbots.ethereum.rlp.*
import com.chipprbots.ethereum.utils.ByteUtils

/** EIP-4895: Beacon chain push withdrawals as operations.
  *
  * @param index
  *   monotonically increasing index
  * @param validatorIndex
  *   index of the validator on the beacon chain
  * @param address
  *   target address for the withdrawn ether
  * @param amount
  *   amount of ether given in Gwei (NOT Wei)
  */
case class Withdrawal(
    index: BigInt,
    validatorIndex: BigInt,
    address: Address,
    amount: BigInt
)

object Withdrawal:

  implicit class WithdrawalEnc(val w: Withdrawal) extends RLPSerializable:
    override def toRLPEncodable: RLPEncodeable =
      RLPList(
        RLPValue(ByteUtils.bigIntToUnsignedByteArray(w.index)),
        RLPValue(ByteUtils.bigIntToUnsignedByteArray(w.validatorIndex)),
        RLPValue(w.address.bytes.toArray),
        RLPValue(ByteUtils.bigIntToUnsignedByteArray(w.amount))
      )

  extension (rlpEncodeable: RLPEncodeable)
    def toWithdrawal: Withdrawal =
      rlpEncodeable match
        case RLPList(index, validatorIndex, address, amount) =>
          Withdrawal(
            index = CanonicalInt.decode(index, "withdrawal index", CanonicalInt.Uint64Bytes),
            validatorIndex = CanonicalInt.decode(validatorIndex, "withdrawal validatorIndex", CanonicalInt.Uint64Bytes),
            address = decodeAddress(address),
            amount = CanonicalInt.decode(amount, "withdrawal amount", CanonicalInt.Uint64Bytes)
          )
        case _ => throw new RuntimeException("Cannot decode Withdrawal")

  extension (bytes: Array[Byte]) def toWithdrawal: Withdrawal = rawDecode(bytes).toWithdrawal

  /** A withdrawal decodes as go-ethereum's types.Withdrawal: index, validator index and amount are uint64 (no leading
    * zero byte, at most 8 bytes) and the address is exactly 20 bytes (common.Address).
    */
  private def decodeAddress(item: RLPEncodeable): Address =
    item match
      case RLPValue(bytes) if bytes.length == Address.Length => Address(bytes)
      case RLPValue(bytes) =>
        RLPException.decodeError(
          "withdrawal address",
          s"must be ${Address.Length} bytes, got ${bytes.length}",
          List(item)
        )
      case other => RLPException.decodeError("withdrawal address", "expected a byte string", List(other))
