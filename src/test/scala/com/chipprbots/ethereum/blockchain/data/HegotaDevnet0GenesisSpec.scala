package com.chipprbots.ethereum.blockchain.data

import org.apache.pekko.util.ByteString

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.NetworkType

/** hegota-devnet-0, ethPandaOps' Hegotá devnet (B-929, spec 033 T009), built from the SHIPPED configuration.
  *
  * Ground truth, all independent of this implementation:
  *   - genesis hash / state root: block 0 of the live network (2026-12-14), which a fukuii node on this entry also
  *     followed from genesis past block 3,600
  *   - chain id 0x2a0f1895 and the fork schedule: ethpandaops/hegota-devnets
  *     network-configs/devnet-0/metadata/genesis.json (chainId 705632405, every fork through amsterdamTime at 0,
  *     bogotaTime 1797254880)
  *
  * As for Platåberget (`PlatabergetGenesisSpec`), the bundled genesis re-encodes the upstream decimal `timestamp`
  * ("1797247140") as hex, which `GenesisDataLoader.prepareHeader` reads; only the hash assertion notices a wrong one.
  */
class HegotaDevnet0GenesisSpec extends AnyFlatSpec with Matchers:

  private val GenesisHash = "5007c225d6a8656c8d3e01ec3cfa9823490b8df1f5e3835999162d7bfc48a758"
  private val GenesisStateRoot = "521310995605c725cf216e82688b18207629eec940f529cbb8a7b154b5ef8695"
  private val GenesisTimestamp = 1797247140L // 2026-12-14 11:19:00 UTC
  private val BogotaTimestamp = 1797254880L // 2026-12-14 13:28:00 UTC

  /** Loaded the way the application loads it (see ChainConfigMatrixSpec): `blockchains.conf` mounted at `fukuii`, so
    * the chain file's `include required(...)` of the genesis JSON resolves exactly as at runtime.
    */
  private lazy val shippedRoot: TypesafeConfig =
    ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()

  private lazy val hegota: BlockchainConfig =
    BlockchainConfig.fromRawConfig(shippedRoot.getConfig("fukuii.blockchains.hegota-devnet-0"))

  private class Env extends EphemBlockchainTestSetup

  "the shipped hegota-devnet-0 chain config" should "carry the published chain and network ids" taggedAs (UnitTest) in {
    hegota.chainId shouldBe ChainId(BigInt(705632405))
    hegota.networkId shouldBe 705632405L
    hegota.networkType shouldBe NetworkType.ETH
    hegota.terminalTotalDifficulty shouldBe Some(BigInt(0))
  }

  it should "activate every fork through Amsterdam at genesis and Bogota at its published timestamp" taggedAs (
    UnitTest
  ) in {
    val ft = hegota.forkTimestamps
    Seq(
      ft.shanghaiTimestamp,
      ft.cancunTimestamp,
      ft.pragueTimestamp,
      ft.osakaTimestamp,
      ft.bpo1Timestamp,
      ft.bpo2Timestamp,
      ft.amsterdamTimestamp
    )
      .foreach(_ shouldBe Some(0L))
    ft.bogotaTimestamp shouldBe Some(BogotaTimestamp)
    hegota.isAmsterdamTimestamp(Timestamp(GenesisTimestamp)) shouldBe true
    hegota.isBogotaTimestamp(Timestamp(GenesisTimestamp)) shouldBe false
    hegota.isBogotaTimestamp(Timestamp(BogotaTimestamp - 1)) shouldBe false
    hegota.isBogotaTimestamp(Timestamp(BogotaTimestamp)) shouldBe true
    hegota.forkBlockNumbers.londonBlockNumber shouldBe BigInt(0)
    hegota.depositContractAddress shouldBe Some(Address("0x00000000219ab540356cBB839Cbe05303d7705Fa"))
  }

  "GenesisDataLoader" should "build the live hegota-devnet-0 genesis block from the shipped genesis" taggedAs (
    UnitTest
  ) in {
    val env = new Env
    new GenesisDataLoader(
      env.blockchainReader,
      env.blockchainWriter,
      env.storagesInstance.storages.evmCodeStorage,
      env.storagesInstance.storages.stateStorage
    ).loadGenesisData()(using hegota)

    val header = env.blockchainReader.getBlockHeaderByNumber(0).getOrElse(fail("no genesis header was written"))

    // State first: a state-root mismatch means the alloc was read wrongly; a hash mismatch with a matching state root
    // means a header field (shape, timestamp, nonce, base fee, requests hash) is wrong.
    header.stateRoot.value shouldBe ByteString(Hex.decode(GenesisStateRoot))
    header.unixTimestamp shouldBe Timestamp(GenesisTimestamp)
    header.gasLimit shouldBe GasAmount(BigInt("bebc200", 16)) // 200,000,000
    header.nonce shouldBe ByteString(Hex.decode("0000000000001234"))
    header.hash.value shouldBe ByteString(Hex.decode(GenesisHash))
  }
