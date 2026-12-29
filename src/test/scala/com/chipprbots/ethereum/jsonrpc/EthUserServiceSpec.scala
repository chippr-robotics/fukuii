package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.scalactic.TypeCheckedTripleEquals
import org.scalamock.scalatest.MockFactory
import org.scalatest.OptionValues
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.*
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.engine.ForkChoiceState
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.PathStateTestKit
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.jsonrpc.EthUserService.*
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.*

class EthUserServiceSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with ScalaFutures
    with OptionValues
    with MockFactory
    with NormalPatience
    with TypeCheckedTripleEquals:

  implicit val runtime: IORuntime = IORuntime.global

  it should "handle getCode request" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val address: Address = Address(ByteString(Hex.decode("abbb6bebfa05aa13e908eaa492bd7a8343760477")))
    // Code is stored under its own keccak hash, as every real writer stores it: since H3 a stored code entry that
    // does not hash to its key reads as missing code.
    val code: ByteString = ByteString("code code code")
    val codeHash: ByteString = ByteString(crypto.kec256(code.toArray[Byte]))
    storagesInstance.storages.evmCodeStorage.put(codeHash, code).commit()

    import MerklePatriciaTrie.defaultByteArraySerializable

    val mpt: MerklePatriciaTrie[Array[Byte], Account] =
      MerklePatriciaTrie[Array[Byte], Account](scratchState)
        .put(
          crypto.kec256(address.bytes.toArray[Byte]),
          Account(0, UInt256(0), Account.EmptyStorageRootHash, CodeHash(codeHash))
        )

    val newBlockHeader: BlockHeader = blockToRequest.header.copy(stateRoot = TrieRoot(ByteString(mpt.getRootHash)))
    val newblock: Block = blockToRequest.copy(header = newBlockHeader)
    holdState(newblock)

    val response: ServiceResponse[GetCodeResponse] = ethUserService.getCode(GetCodeRequest(address, BlockParam.Latest))

    response.unsafeRunSync() shouldEqual Right(GetCodeResponse(code))

  it should "handle getBalance request" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val address: Address = Address(ByteString(Hex.decode("abbb6bebfa05aa13e908eaa492bd7a8343760477")))

    import MerklePatriciaTrie.defaultByteArraySerializable

    val mpt: MerklePatriciaTrie[Array[Byte], Account] =
      MerklePatriciaTrie[Array[Byte], Account](scratchState)
        .put(
          crypto.kec256(address.bytes.toArray[Byte]),
          Account(0, UInt256(123), Account.EmptyStorageRootHash, CodeHash(ByteString("code hash")))
        )

    val newBlockHeader: BlockHeader = blockToRequest.header.copy(stateRoot = TrieRoot(ByteString(mpt.getRootHash)))
    val newblock: Block = blockToRequest.copy(header = newBlockHeader)
    holdState(newblock)

    val response: ServiceResponse[GetBalanceResponse] =
      ethUserService.getBalance(GetBalanceRequest(address, BlockParam.Latest))

    response.unsafeRunSync() shouldEqual Right(GetBalanceResponse(123))

  // Spec 018 Track C, C2b. The account was read by block NUMBER, through the canonical index, so a request by hash for
  // a side block was answered from the canonical block at that height. It is read by the header now.
  it should "answer a request by hash for a side block from that block's state, not the canonical block's" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val address: Address = Address(ByteString(Hex.decode("abbb6bebfa05aa13e908eaa492bd7a8343760477")))

    import MerklePatriciaTrie.defaultByteArraySerializable

    def stateWithBalance(balance: Int): TrieRoot = TrieRoot(
      ByteString(
        MerklePatriciaTrie[Array[Byte], Account](scratchState)
          .put(
            crypto.kec256(address.bytes.toArray[Byte]),
            Account(0, UInt256(balance), Account.EmptyStorageRootHash, CodeHash(ByteString("code hash")))
          )
          .getRootHash
      )
    )

    val canonical: Block = blockToRequest.copy(header = blockToRequest.header.copy(stateRoot = stateWithBalance(123)))
    val side: Block = blockToRequest.copy(
      header = blockToRequest.header.copy(stateRoot = stateWithBalance(456), extraData = ByteString("a side block"))
    )
    side.number shouldBe canonical.number
    side.hash should not be canonical.hash

    // both executed on their parent, whose state (an empty one) the disk holds, and each kept beside it, as payloads
    // are before a fork choice; the index of block numbers and the best block name the canonical one
    val parent: Block = blockToRequest.copy(header =
      blockToRequest.header.copy(
        number = blockToRequest.header.number - 1,
        stateRoot = TrieRoot(ByteString(MerklePatriciaTrie.EmptyRootHash))
      )
    )
    holdState(parent)
    val pathState: PathStateStorage = storagesInstance.storages.pathStateStorage.value
    def refOf(block: Block): BlockRef =
      BlockRef(block.hash.value, block.number.value, block.header.stateRoot.value)
    Seq(side, canonical).foreach { block =>
      val staged = pathState.stage(refOf(parent))
      PathStateTestKit.buildAgain(
        block.header.stateRoot.value.toArray,
        hash => scratchState.get(hash).encode,
        staged.storage.forOwner
      )
      pathState.commitOverlay(staged, refOf(block)) shouldBe a[PathStateStorage.OverlayOutcome.Kept]
      blockchainWriter.storeBlock(block).commit()
    }
    bestBlockIs(canonical.hash, canonical.number.value)
    blockchainReader.getBlockHeaderByNumber(canonical.number.value).map(_.hash) shouldBe Some(canonical.hash)

    def balanceAt(block: BlockParam): Either[JsonRpcError, GetBalanceResponse] =
      ethUserService.getBalance(GetBalanceRequest(address, block)).unsafeRunSync()

    balanceAt(BlockParam.WithHash(side.hash.value)) shouldEqual Right(GetBalanceResponse(456))
    balanceAt(BlockParam.WithHash(canonical.hash.value)) shouldEqual Right(GetBalanceResponse(123))
    balanceAt(BlockParam.WithNumber(canonical.number.value)) shouldEqual Right(GetBalanceResponse(123))
    balanceAt(BlockParam.Latest) shouldEqual Right(GetBalanceResponse(123))

    // B-484, EIP-1898 requireCanonical: geth's `-32000 hash is not currently canonical` for the side block; the
    // canonical block, and a side block without the flag, are answered
    val notCanonical: Left[JsonRpcError, Nothing] = Left(JsonRpcError(-32000, "hash is not currently canonical", None))
    balanceAt(BlockParam.WithHash(side.hash.value, requireCanonical = true)) shouldEqual notCanonical
    balanceAt(BlockParam.WithHash(side.hash.value, requireCanonical = false)) shouldEqual Right(GetBalanceResponse(456))
    balanceAt(BlockParam.WithHash(canonical.hash.value, requireCanonical = true)) shouldEqual
      Right(GetBalanceResponse(123))

    // the canonical block's state on the disk, as a fork choice puts it there: the side block's is on a fork then, is
    // said not to be held, and is not answered from the canonical block's
    bestBlockIs(parent.hash, parent.number.value)
    val best: BlockInfo = BlockInfo(canonical.hash.value, canonical.number.value)
    pathState.promote(refOf(canonical), Some(storagesInstance.storages.appStateStorage.putBestBlockInfo(best)))
    balanceAt(BlockParam.WithHash(canonical.hash.value)) shouldEqual Right(GetBalanceResponse(123))
    balanceAt(BlockParam.WithHash(side.hash.value)) shouldEqual Left(JsonRpcError.StateNotHeld)

  // B-485: geth's answer to a hash that names no block, as for a number (`-32000 header not found`, B-210)
  it should "answer a hash that names no block with geth's -32000 header for hash not found" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val address: Address = Address(ByteString(Hex.decode("abbb6bebfa05aa13e908eaa492bd7a8343760477")))
    blockchainWriter.storeBlock(blockToRequest).commit()
    bestBlockIs(blockToRequest.hash, blockToRequest.number.value)
    val unknown: ByteString = ByteString(Array.fill(32)(0x11.toByte))
    val notFound: Left[JsonRpcError, Nothing] = Left(JsonRpcError(-32000, "header for hash not found", None))
    for param <- Seq(BlockParam.WithHash(unknown), BlockParam.WithHash(unknown, requireCanonical = true)) do
      ethUserService.getBalance(GetBalanceRequest(address, param)).unsafeRunSync() shouldEqual notFound

  // B-489: NodeBuilder wired the consensus client's fork choice into EthBlocksService and EthProofService only, so
  // every other state read answered "not available" for "safe" and "finalized" on a PoS chain.
  it should "read getBalance at \"safe\" and \"finalized\" by the fork choice it is given" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val address: Address = Address(ByteString(Hex.decode("abbb6bebfa05aa13e908eaa492bd7a8343760477")))

    import MerklePatriciaTrie.defaultByteArraySerializable

    val mpt: MerklePatriciaTrie[Array[Byte], Account] =
      MerklePatriciaTrie[Array[Byte], Account](scratchState)
        .put(
          crypto.kec256(address.bytes.toArray[Byte]),
          Account(0, UInt256(123), Account.EmptyStorageRootHash, CodeHash(ByteString("code hash")))
        )
    val newblock: Block =
      blockToRequest.copy(header = blockToRequest.header.copy(stateRoot = TrieRoot(ByteString(mpt.getRootHash))))
    holdState(newblock)

    def balanceAt(service: EthUserService, tag: BlockParam): Either[JsonRpcError, GetBalanceResponse] =
      service.getBalance(GetBalanceRequest(address, tag)).unsafeRunSync()

    // no fork choice (a PoW chain): not available
    balanceAt(ethUserService, BlockParam.Safe) shouldEqual Left(JsonRpcError.InvalidParams("safe block not available"))
    balanceAt(ethUserService, BlockParam.Finalized) shouldEqual
      Left(JsonRpcError.InvalidParams("finalized block not available"))

    val forkChoice = new ForkChoiceManager(blockchainReader, blockchainWriter, blockchain)
    val head = newblock.hash.value
    forkChoice.applyForkChoiceState(ForkChoiceState(head, head, head)) shouldBe Right(())
    val withForkChoice = new EthUserService(
      blockchain,
      blockchainReader,
      mining,
      storagesInstance.storages.evmCodeStorage,
      this,
      Some(forkChoice)
    )
    balanceAt(withForkChoice, BlockParam.Safe) shouldEqual Right(GetBalanceResponse(123))
    balanceAt(withForkChoice, BlockParam.Finalized) shouldEqual Right(GetBalanceResponse(123))

  it should "handle MissingNodeException when getting balance" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val address: Address = Address(ByteString(Hex.decode("abbb6bebfa05aa13e908eaa492bd7a8343760477")))

    val newBlockHeader = blockToRequest.header
    val newblock: Block = blockToRequest.copy(header = newBlockHeader)
    blockchainWriter.storeBlock(newblock).commit()
    bestBlockIs(newblock.hash, newblock.header.number.value)

    val response: ServiceResponse[GetBalanceResponse] =
      ethUserService.getBalance(GetBalanceRequest(address, BlockParam.Latest))

    response.unsafeRunSync() shouldEqual Left(JsonRpcError.StateNotHeld)
  it should "handle getStorageAt request" taggedAs (UnitTest, RPCTest) in new TestSetup:

    val address: Address = Address(ByteString(Hex.decode("abbb6bebfa05aa13e908eaa492bd7a8343760477")))

    import MerklePatriciaTrie.defaultByteArraySerializable

    val storageMpt: MerklePatriciaTrie[BigInt, BigInt] =
      com.chipprbots.ethereum.domain.EthereumUInt256Mpt
        .storageMpt(
          ByteString(MerklePatriciaTrie.EmptyRootHash),
          scratchState
        )
        .put(UInt256(333), UInt256(123))

    val mpt: MerklePatriciaTrie[Array[Byte], Account] =
      MerklePatriciaTrie[Array[Byte], Account](scratchState)
        .put(
          crypto.kec256(address.bytes.toArray[Byte]),
          Account(0, UInt256(0), TrieRoot(ByteString(storageMpt.getRootHash)), CodeHash(ByteString("")))
        )

    val newBlockHeader: BlockHeader = blockToRequest.header.copy(stateRoot = TrieRoot(ByteString(mpt.getRootHash)))
    val newblock: Block = blockToRequest.copy(header = newBlockHeader)
    holdState(newblock)

    val response: ServiceResponse[GetStorageAtResponse] =
      ethUserService.getStorageAt(GetStorageAtRequest(address, 333, BlockParam.Latest))
    response.unsafeRunSync().map(v => UInt256(v.value)) shouldEqual Right(UInt256(123))

  it should "handle get transaction count request" taggedAs (UnitTest, RPCTest) in new TestSetup:
    val address: Address = Address(ByteString(Hex.decode("abbb6bebfa05aa13e908eaa492bd7a8343760477")))

    import MerklePatriciaTrie.defaultByteArraySerializable

    val mpt: MerklePatriciaTrie[Array[Byte], Account] =
      MerklePatriciaTrie[Array[Byte], Account](scratchState)
        .put(
          crypto.kec256(address.bytes.toArray[Byte]),
          Account(999, UInt256(0), Account.EmptyStorageRootHash, CodeHash(ByteString("")))
        )

    val newBlockHeader: BlockHeader = blockToRequest.header.copy(stateRoot = TrieRoot(ByteString(mpt.getRootHash)))
    val newblock: Block = blockToRequest.copy(header = newBlockHeader)
    holdState(newblock)

    val response: ServiceResponse[GetTransactionCountResponse] =
      ethUserService.getTransactionCount(GetTransactionCountRequest(address, BlockParam.Latest))

    response.unsafeRunSync() shouldEqual Right(GetTransactionCountResponse(BigInt(999)))

  it should "handle getStorageValues request for multiple addresses, resolving the block once" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val knownAddress: Address = Address(ByteString(Hex.decode("abbb6bebfa05aa13e908eaa492bd7a8343760477")))
    val unknownAddress: Address = Address(ByteString(Hex.decode("c1cadaffffffffffffffffffffffffffffffffff")))

    import MerklePatriciaTrie.defaultByteArraySerializable

    val storageMpt: MerklePatriciaTrie[BigInt, BigInt] =
      com.chipprbots.ethereum.domain.EthereumUInt256Mpt
        .storageMpt(
          ByteString(MerklePatriciaTrie.EmptyRootHash),
          scratchState
        )
        .put(UInt256(333), UInt256(123))

    val mpt: MerklePatriciaTrie[Array[Byte], Account] =
      MerklePatriciaTrie[Array[Byte], Account](scratchState)
        .put(
          crypto.kec256(knownAddress.bytes.toArray[Byte]),
          Account(0, UInt256(0), TrieRoot(ByteString(storageMpt.getRootHash)), CodeHash(ByteString("")))
        )

    val newBlockHeader: BlockHeader = blockToRequest.header.copy(stateRoot = TrieRoot(ByteString(mpt.getRootHash)))
    val newblock: Block = blockToRequest.copy(header = newBlockHeader)
    holdState(newblock)

    val request: GetStorageValuesRequest = GetStorageValuesRequest(
      Seq(
        StorageValuesEntry(knownAddress.toString, knownAddress, Seq(BigInt(333))),
        StorageValuesEntry(unknownAddress.toString, unknownAddress, Seq(BigInt(1)))
      ),
      BlockParam.Latest
    )

    val response: ServiceResponse[GetStorageValuesResponse] = ethUserService.getStorageValues(request)
    val result: Either[JsonRpcError, GetStorageValuesResponse] = response.unsafeRunSync()

    result.isRight shouldBe true
    val values: Map[String, Seq[ByteString]] = result.toOption.value.values
    UInt256(values(knownAddress.toString).head) shouldEqual UInt256(123)
    UInt256(values(unknownAddress.toString).head) shouldEqual UInt256(0)

  it should "handle getStorageValues request for an unknown account, returning zero rather than an error" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val unknownAddress: Address = Address(ByteString(Hex.decode("c1cadaffffffffffffffffffffffffffffffffff")))

    import MerklePatriciaTrie.defaultByteArraySerializable

    // An empty-but-resolvable account trie (rooted at a real, stored empty MPT — not the fixture's
    // unrelated mainnet stateRoot, which points at nodes this ephemeral test store never populated and
    // would surface as MissingNodeException instead of exercising the "no account" fallback path).
    val emptyMpt: MerklePatriciaTrie[Array[Byte], Account] =
      MerklePatriciaTrie[Array[Byte], Account](scratchState)

    val newBlockHeader: BlockHeader = blockToRequest.header.copy(stateRoot = TrieRoot(ByteString(emptyMpt.getRootHash)))
    val newblock: Block = blockToRequest.copy(header = newBlockHeader)
    holdState(newblock)

    val request: GetStorageValuesRequest = GetStorageValuesRequest(
      Seq(StorageValuesEntry(unknownAddress.toString, unknownAddress, Seq(BigInt(1)))),
      BlockParam.Latest
    )

    val response: ServiceResponse[GetStorageValuesResponse] = ethUserService.getStorageValues(request)
    val result: Either[JsonRpcError, GetStorageValuesResponse] = response.unsafeRunSync()

    result.isRight shouldBe true
    UInt256(result.toOption.value.values(unknownAddress.toString).head) shouldEqual UInt256(0)

  class TestSetup() extends EphemBlockchainTestSetup:
    lazy val ethUserService = new EthUserService(
      blockchain,
      blockchainReader,
      mining,
      storagesInstance.storages.evmCodeStorage,
      this
    )
    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
