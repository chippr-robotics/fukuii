package com.chipprbots.ethereum.network.discovery

import org.apache.pekko.util.ByteString

import cats.effect.SyncIO

import scala.util.Try

import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.KeyValueTag
import scodec.bits.ByteVector

import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.forkid.ForkId.*
import com.chipprbots.ethereum.forkid.ForkIdValidationResult
import com.chipprbots.ethereum.forkid.ForkIdValidationResult.Connect
import com.chipprbots.ethereum.forkid.ForkIdValidator
import com.chipprbots.ethereum.rlp.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** ENR-based forkId filter (EIP-2124). Rejects peers on incompatible chains before TCP is dialed by reading the `eth`
  * ENR key. Network-aware: derives fork ID from the runtime genesis hash and the selected network's fork schedule
  * (works correctly on ETC mainnet, Mordor, etc.).
  *
  * No `eth` key in peer ENR → accept (pre-EIP-2124 node; ETH Status decides). Incompatible forkHash → reject (removed
  * from routing table, TCP never dialed). Ambiguous cases (peer ahead or behind on same chain) → accept; ETH Status
  * does the authoritative check.
  *
  * Delegates to [[ForkIdValidator.validatePeer]] for the full three-pass EIP-2124 algorithm (same-state, remote-subset,
  * remote-superset) — consistent with the ETH Status handshaker.
  */
class ForkIdTag(
    genesisHash: () => ByteString,
    genesisTimestamp: () => Long,
    blockchainConfig: BlockchainConfig,
    currentBestBlock: () => BigInt,
    currentBestBlockTimestamp: () => Long
) extends KeyValueTag:

  private val ethKey: ByteVector = EthereumNodeRecord.Keys.key("eth")

  /** What decides whether a record is of our chain. */
  val rule: EthEntryRule =
    new EthEntryRule(genesisHash, genesisTimestamp, blockchainConfig, currentBestBlock, currentBestBlockTimestamp)

  override def toAttr: Option[(ByteVector, ByteVector)] =
    // Must use the (head, headTimestamp) overload, not the 1-arg `create(head)` convenience (which fixes
    // headTimestamp at 0). A timestamp-fork chain advertised with headTimestamp=0 emits the pre-genesis-era
    // checksum forever — on Platåberget, the bare genesis id with next=1787212224 — which every up-to-date
    // peer's discv4/ENR filter then rejects as stale. See WI-13 / issue #1429.
    val forkId =
      ForkId.create(genesisHash(), genesisTimestamp(), blockchainConfig)(
        currentBestBlock(),
        currentBestBlockTimestamp()
      )
    Some(ethKey -> ForkIdTag.encodeEthEntry(forkId))

  override def toFilter: KeyValueTag.EnrFilter = enr => rule.check(enr.content.attrs.get(ethKey).map(_.toArray))

/** Whether a node's record is of a chain and fork we can sync with, going by its `eth` entry. One rule for all records,
  * from discv4 and from DNS:
  *
  *   - no `eth` entry: accepted, the node may be older than EIP-2124 and the ETH Status decides;
  *   - an entry that cannot be decoded: rejected, as in go-ethereum's node filter;
  *   - else what [[ForkIdValidator]] says of the fork id.
  */
class EthEntryRule(
    genesisHash: () => ByteString,
    genesisTimestamp: () => Long,
    blockchainConfig: BlockchainConfig,
    currentBestBlock: () => BigInt,
    currentBestBlockTimestamp: () => Long
):
  def accepts(remoteForkId: ForkId): Boolean = validate(remoteForkId) == Connect

  /** `Left` says why the record is rejected. */
  def check(ethEntry: Option[Array[Byte]]): Either[String, Unit] = ethEntry match
    case None => Right(())
    case Some(bytes) =>
      for
        remoteForkId <- Try(ForkIdTag.decodeEthEntry(bytes)).toEither.left
          .map(e => s"ENR eth key: cannot decode ForkId: ${e.getMessage}")
        result = validate(remoteForkId)
        _ <- Either.cond(result == Connect, (), s"ENR fork ID incompatible ($result): $remoteForkId")
      yield ()

  private def validate(remoteForkId: ForkId): ForkIdValidationResult =
    import ForkIdValidator.syncIoLogger
    ForkIdValidator
      .validatePeer[SyncIO](genesisHash(), genesisTimestamp(), blockchainConfig)(
        currentBestBlock(),
        currentBestBlockTimestamp(),
        remoteForkId
      )
      .unsafeRunSync()

object ForkIdTag:

  /** The ENR `eth` entry: `[[fork-hash, fork-next], ...rest]` (devp2p enr-entries/eth.md; go-ethereum's `enrEntry` is
    * `{ForkID; Rest []rlp.RawValue "tail"}`). The fork ID sits inside an outer list. fukuii used to write the bare
    * `[fork-hash, fork-next]`, which go-ethereum's `n.Load(&entry)` cannot decode, so its node filter never offered a
    * fukuii node as a dial candidate.
    */
  def encodeEthEntry(forkId: ForkId): ByteVector = ByteVector(encode(RLPList(forkId.toRLPEncodable)))

  /** Reads an `eth` entry in the standard form, ignoring any fields after the fork ID. Also reads the bare fork ID
    * fukuii wrote before, so that fork-ID filtering between fukuii nodes keeps working across a mixed upgrade. Throws
    * on anything else; callers decide whether that rejects the record.
    */
  def decodeEthEntry(bytes: Array[Byte]): ForkId =
    rawDecode(bytes) match
      case RLPList(forkId: RLPList, _*)             => decode[ForkId](forkId)
      case bare @ RLPList(_: RLPValue, _: RLPValue) => decode[ForkId](bare)
      case other                                    => throw new RuntimeException(s"not an eth ENR entry: $other")
