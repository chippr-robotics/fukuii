package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalatest.matchers.should.Matchers
import org.scalatest.prop.TableFor2
import org.scalatest.prop.TableFor3
import org.scalatest.prop.TableFor4
import org.scalatest.wordspec.AnyWordSpec
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.Mocks
import com.chipprbots.ethereum.Mocks.MockVM
import com.chipprbots.ethereum.Mocks.MockValidatorsAlwaysSucceed
import com.chipprbots.ethereum.Mocks.MockValidatorsFailOnSpecificBlockNumber
import com.chipprbots.ethereum.blockchain.sync.EphemOnTheHashLayout
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.validators.OmmersValidator
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValidator
import com.chipprbots.ethereum.consensus.validators.BlockValidator
import com.chipprbots.ethereum.consensus.validators.Validators
import com.chipprbots.ethereum.consensus.validators.std.StdBlockValidator
import com.chipprbots.ethereum.consensus.validators.std.StdBlockValidator.BlockError
import com.chipprbots.ethereum.consensus.validators.std.StdBlockValidator.BlockValid
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.DataSourceRangeDelete
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdate
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.db.storage.pruning.ArchivePruning
import com.chipprbots.ethereum.db.storage.pruning.BasicPruning
import com.chipprbots.ethereum.db.storage.pruning.PruningMode
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.BlockRewardCalculatorOps.*
import com.chipprbots.ethereum.mpt.LeafNode
import com.chipprbots.ethereum.nodebuilder.PruningConfigBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.ByteStringUtils.*
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.Hex
import com.chipprbots.ethereum.vm.OutOfGas

// SCALA 3 MIGRATION: Fixed by having test class extend MockFactory, which satisfies inner trait self-type constraints
// scalastyle:off magic.number
class BlockExecutionSpec
    extends AnyWordSpec
    with Matchers
    with ScalaCheckPropertyChecks
    with org.scalamock.scalatest.MockFactory:

  "BlockExecution" should {

    "correctly run executeBlocks" when {

      "two blocks with txs (that first one has invalid tx)" taggedAs (UnitTest, StateTest) in new BlockchainSetup:
        val invalidStx: SignedTransaction = SignedTransaction(validTx, ECDSASignature(1, 2, 3))
        val block1BodyWithTxs: BlockBody = validBlockBodyWithNoTxs.copy(transactionList = Seq(invalidStx))
        val block1: Block = Block(validBlockHeader, block1BodyWithTxs)
        val block2BodyWithTxs: BlockBody =
          validBlockBodyWithNoTxs.copy(transactionList = Seq(validStxSignedByOrigin))
        val block2: Block = Block(
          validBlockHeader.copy(parentHash = validBlockHeader.hash, number = validBlockHeader.number + 1),
          block2BodyWithTxs
        )

        override lazy val vm = new MockVM(c =>
          createResult(
            context = c,
            gasUsed = UInt256(defaultGasLimit),
            gasLimit = UInt256(defaultGasLimit),
            gasRefund = UInt256.Zero,
            logs = defaultLogs,
            addressesToDelete = defaultAddressesToDelete
          )
        )

        val mockValidators = new MockValidatorsFailOnSpecificBlockNumber(block1.header.number.value)
        val newMining: TestMining = mining.withVM(vm).withValidators(mockValidators)
        override lazy val blockValidation =
          new BlockValidation(newMining, blockchainReader, BlockQueue(blockchainReader, syncConfig))
        override lazy val blockExecution =
          new BlockExecution(
            blockchain,
            blockchainReader,
            blockchainWriter,
            blockchainStorages.evmCodeStorage,
            newMining.blockPreparator,
            blockValidation
          )

        val (blocks, error) = blockExecution.executeAndValidateBlocks(List(block1, block2), defaultChainWeight)

        // No block should be executed if first one has invalid transactions
        blocks.isEmpty shouldBe true
        error.isDefined shouldBe true

      "two blocks with txs (that last one has invalid tx)" taggedAs (UnitTest, StateTest) in new BlockchainSetup:
        val invalidStx: SignedTransaction = SignedTransaction(validTx, ECDSASignature(1, 2, 3))
        val block1BodyWithTxs: BlockBody =
          validBlockBodyWithNoTxs.copy(transactionList = Seq(validStxSignedByOrigin))
        val block2BodyWithTxs: BlockBody = validBlockBodyWithNoTxs.copy(transactionList = Seq(invalidStx))

        val mockVm = new MockVM(c =>
          createResult(
            context = c,
            gasUsed = UInt256(0),
            gasLimit = UInt256(defaultGasLimit),
            gasRefund = UInt256.Zero,
            logs = defaultLogs,
            addressesToDelete = defaultAddressesToDelete
          )
        )
        val block1: Block =
          withItsStateRoot(Block(validBlockHeader, block1BodyWithTxs), mining.withVM(mockVm).blockPreparator)
        val block2: Block = Block(
          block1.header.copy(parentHash = block1.header.hash, number = block1.header.number + 1),
          block2BodyWithTxs
        )
        val mockValidators = new MockValidatorsFailOnSpecificBlockNumber(block2.header.number.value)
        val newMining: TestMining = mining.withVM(mockVm).withValidators(mockValidators)
        override lazy val blockValidation =
          new BlockValidation(newMining, blockchainReader, BlockQueue(blockchainReader, syncConfig))
        override lazy val blockExecution =
          new BlockExecution(
            blockchain,
            blockchainReader,
            blockchainWriter,
            blockchainStorages.evmCodeStorage,
            newMining.blockPreparator,
            blockValidation
          )

        val (blocks, error) = blockExecution.executeAndValidateBlocks(List(block1, block2), defaultChainWeight)

        // Only first block should be executed
        blocks.size shouldBe 1
        blocks.head.block shouldBe block1
        error.isDefined shouldBe true

      "executing a long branch where the last block is invalid" taggedAs (UnitTest, StateTest) in new BlockchainSetup:
        val mockVm = new MockVM(c =>
          createResult(
            context = c,
            gasUsed = UInt256(0),
            gasLimit = UInt256(defaultGasLimit),
            gasRefund = UInt256.Zero,
            logs = defaultLogs,
            addressesToDelete = defaultAddressesToDelete
          )
        )
        val chain: List[Block] = BlockHelpers.generateChain(
          10,
          validBlockParentBlock,
          withItsStateRoot(_, mining.withVM(mockVm).blockPreparator)
        )
        val mockValidators = new MockValidatorsFailOnSpecificBlockNumber(chain.last.number.value)
        val newMining: TestMining = mining.withVM(mockVm).withValidators(mockValidators)
        override lazy val blockValidation =
          new BlockValidation(newMining, blockchainReader, BlockQueue(blockchainReader, syncConfig))
        override lazy val blockExecution =
          new BlockExecution(
            blockchain,
            blockchainReader,
            blockchainWriter,
            blockchainStorages.evmCodeStorage,
            newMining.blockPreparator,
            blockValidation
          )

        val (blocks, error) = blockExecution.executeAndValidateBlocks(chain, defaultChainWeight)

        // All blocks but the last should be executed, and they should be returned in incremental order
        blocks.map(_.block) shouldBe chain.init
        error.isDefined shouldBe true

    }

    "correctly run executeBlockTransactions" when {
      "block without txs" taggedAs (UnitTest, StateTest) in new BlockExecutionTestSetup:
        val block: Block = Block(validBlockHeader, validBlockBodyWithNoTxs)

        val txsExecResult: Either[BlockExecutionError, BlockResult] =
          blockExecution.executeBlockTransactions(block, initialWorld)

        txsExecResult.isRight shouldBe true

        val BlockResult(_, resultingGasUsed, _, resultingReceipts, _, _) = txsExecResult.toOption.get
        resultingGasUsed shouldBe 0
        resultingReceipts shouldBe Nil

      "block with one tx (that produces OutOfGas)" taggedAs (UnitTest, StateTest) in new BlockchainSetup:

        val blockBodyWithTxs: BlockBody = validBlockBodyWithNoTxs.copy(transactionList = Seq(validStxSignedByOrigin))
        val block: Block = Block(validBlockHeader, blockBodyWithTxs)

        val mockVm = new MockVM(c =>
          createResult(
            context = c,
            gasUsed = UInt256(defaultGasLimit),
            gasLimit = UInt256(defaultGasLimit),
            gasRefund = UInt256.Zero,
            logs = defaultLogs,
            addressesToDelete = defaultAddressesToDelete,
            error = Some(OutOfGas)
          )
        )

        val newMining: TestMining = mining.withVM(mockVm)

        override lazy val blockValidation =
          new BlockValidation(newMining, blockchainReader, BlockQueue(blockchainReader, syncConfig))
        override lazy val blockExecution =
          new BlockExecution(
            blockchain,
            blockchainReader,
            blockchainWriter,
            blockchainStorages.evmCodeStorage,
            newMining.blockPreparator,
            blockValidation
          )

        val txsExecResult: Either[BlockExecutionError, BlockResult] =
          blockExecution.executeBlockTransactions(block, initialWorld)

        txsExecResult.isRight shouldBe true
        val BlockResult(resultingWorldState, resultingGasUsed, _, resultingReceipts, _, _) = txsExecResult.toOption.get

        val transaction: Transaction = validStxSignedByOrigin.tx
        // Check valid world
        val minerPaymentForTxs: UInt256 = UInt256(transaction.gasLimit.value * transaction.gasPrice.value)
        val changes: Seq[(Address, IncreaseNonce.type | UpdateBalance)] = Seq(
          originAddress -> IncreaseNonce,
          originAddress -> UpdateBalance(-minerPaymentForTxs), // Origin payment for tx execution and nonce increase
          minerAddress -> UpdateBalance(minerPaymentForTxs) // Miner reward for tx execution
        )
        val expectedStateRoot: ByteString = applyChanges(validBlockParentHeader.stateRoot.value, changes)
        expectedStateRoot shouldBe InMemoryWorldStateProxy.persistState(resultingWorldState).stateRootHash

        // Check valid gasUsed
        resultingGasUsed shouldBe transaction.gasLimit.value

        // Check valid receipts
        resultingReceipts.size shouldBe 1
        val LegacyReceipt(rootHashReceipt, gasUsedReceipt, logsBloomFilterReceipt, logsReceipt) =
          resultingReceipts.head: @unchecked
        rootHashReceipt shouldBe HashOutcome(expectedStateRoot)
        gasUsedReceipt shouldBe resultingGasUsed
        logsBloomFilterReceipt shouldBe BloomFilter(com.chipprbots.ethereum.ledger.BloomFilter.create(Nil))
        logsReceipt shouldBe Nil

      "block with one tx (that produces no errors)" taggedAs (UnitTest, StateTest) in new BlockchainSetup:

        val table: TableFor4[BigInt, Seq[TxLogEntry], Set[Address], Boolean] =
          Table[BigInt, Seq[TxLogEntry], Set[Address], Boolean](
            ("gasLimit/gasUsed", "logs", "addressesToDelete", "txValidAccordingToValidators"),
            (defaultGasLimit, Nil, Set.empty, true),
            (defaultGasLimit.div(2), Nil, defaultAddressesToDelete, true),
            (2 * defaultGasLimit, defaultLogs, Set.empty, true),
            (defaultGasLimit, defaultLogs, defaultAddressesToDelete, true),
            (defaultGasLimit, defaultLogs, defaultAddressesToDelete, false)
          )

        forAll(table) { (gasLimit, logs, addressesToDelete, txValidAccordingToValidators) =>
          val tx = validTx.copy(gasLimit = GasAmount(gasLimit))
          val stx = SignedTransactionWithSender(
            SignedTransaction.sign(tx, originKeyPair, Some(blockchainConfig.chainId.value)),
            Address(originKeyPair)
          )

          val blockHeader: BlockHeader = validBlockHeader.copy(gasLimit = GasAmount(gasLimit))
          val blockBodyWithTxs: BlockBody = validBlockBodyWithNoTxs.copy(transactionList = Seq(stx.tx))
          val block = Block(blockHeader, blockBodyWithTxs)

          val mockValidators =
            if txValidAccordingToValidators then Mocks.MockValidatorsAlwaysSucceed else Mocks.MockValidatorsAlwaysFail
          val mockVm = new MockVM(c =>
            createResult(
              context = c,
              gasUsed = UInt256(gasLimit),
              gasLimit = UInt256(gasLimit),
              gasRefund = UInt256.Zero,
              logs = logs,
              addressesToDelete = addressesToDelete
            )
          )

          val newConsensus = mining.withValidators(mockValidators).withVM(mockVm)
          val blockValidation =
            new BlockValidation(newConsensus, blockchainReader, BlockQueue(blockchainReader, syncConfig))
          val blockExecution =
            new BlockExecution(
              blockchain,
              blockchainReader,
              blockchainWriter,
              blockchainStorages.evmCodeStorage,
              newConsensus.blockPreparator,
              blockValidation
            )

          val txsExecResult = blockExecution.executeBlockTransactions(block, initialWorld)

          txsExecResult.isRight shouldBe txValidAccordingToValidators
          if txsExecResult.isRight then
            val BlockResult(resultingWorldState, resultingGasUsed, _, resultingReceipts, _, _) =
              txsExecResult.toOption.get

            val transaction = stx.tx.tx
            // Check valid world
            val minerPaymentForTxs = UInt256(transaction.gasLimit.value * transaction.gasPrice.value)
            val changes = Seq(
              originAddress -> IncreaseNonce,
              originAddress -> UpdateBalance(-minerPaymentForTxs), // Origin payment for tx execution and nonce increase
              minerAddress -> UpdateBalance(minerPaymentForTxs) // Miner reward for tx execution
            ) ++ addressesToDelete.map(address => address -> DeleteAccount) // Delete all accounts to be deleted
            val expectedStateRoot = applyChanges(validBlockParentHeader.stateRoot.value, changes)
            expectedStateRoot shouldBe InMemoryWorldStateProxy.persistState(resultingWorldState).stateRootHash

            // Check valid gasUsed
            resultingGasUsed shouldBe stx.tx.tx.gasLimit.value

            // Check valid receipts
            resultingReceipts.size shouldBe 1
            val LegacyReceipt(rootHashReceipt, gasUsedReceipt, logsBloomFilterReceipt, logsReceipt) =
              resultingReceipts.head: @unchecked
            rootHashReceipt shouldBe HashOutcome(expectedStateRoot)
            gasUsedReceipt shouldBe resultingGasUsed
            logsBloomFilterReceipt shouldBe BloomFilter(com.chipprbots.ethereum.ledger.BloomFilter.create(logs))
            logsReceipt shouldBe logs
        }

      "last one wasn't executed correctly" taggedAs (UnitTest, StateTest) in new BlockExecutionTestSetup:
        val invalidStx: SignedTransaction = SignedTransaction(validTx, ECDSASignature(1, 2, 3))
        val blockBodyWithTxs: BlockBody =
          validBlockBodyWithNoTxs.copy(transactionList = Seq(validStxSignedByOrigin, invalidStx))
        val block: Block = Block(validBlockHeader, blockBodyWithTxs)

        val txsExecResult: Either[BlockExecutionError, BlockResult] =
          blockExecution.executeBlockTransactions(block, initialWorld)

        txsExecResult.isLeft shouldBe true

      "first one wasn't executed correctly" taggedAs (UnitTest, StateTest) in new BlockExecutionTestSetup:
        val invalidStx: SignedTransaction = SignedTransaction(validTx, ECDSASignature(1, 2, 3))
        val blockBodyWithTxs: BlockBody =
          validBlockBodyWithNoTxs.copy(transactionList = Seq(invalidStx, validStxSignedByOrigin))
        val block: Block = Block(validBlockHeader, blockBodyWithTxs)

        val txsExecResult: Either[BlockExecutionError, BlockResult] =
          blockExecution.executeBlockTransactions(block, initialWorld)

        txsExecResult.isLeft shouldBe true
    }

    // migrated from old LedgerSpec

    "correctly run executeBlock for a valid block without txs" taggedAs (UnitTest, StateTest) in new BlockchainSetup:

      val table: TableFor2[Int, BigInt] = Table[Int, BigInt](
        ("ommersSize", "ommersBlockDifference"),
        (0, 0),
        (2, 5),
        (1, 3)
      )

      override lazy val vm: VMImpl = new MockVM(c =>
        createResult(
          context = c,
          gasUsed = UInt256(defaultGasLimit),
          gasLimit = UInt256(defaultGasLimit),
          gasRefund = UInt256.Zero,
          logs = defaultLogs,
          addressesToDelete = defaultAddressesToDelete,
          error = Some(OutOfGas)
        )
      )

      forAll(table) { (ommersSize, ommersBlockDifference) =>
        val ommersAddresses = (0 until ommersSize).map(i => Address(i.toByte +: Hex.decode("10")))

        val blockReward =
          mining.blockPreparator.blockRewardCalculator.calculateMiningReward(validBlockHeader.number.value, ommersSize)

        val changes = Seq(
          minerAddress -> UpdateBalance(UInt256(blockReward))
        ) ++ ommersAddresses.map { ommerAddress =>
          val ommerReward = mining.blockPreparator.blockRewardCalculator.calculateOmmerRewardForInclusion(
            validBlockHeader.number.value,
            validBlockHeader.number.value - ommersBlockDifference
          )
          ommerAddress -> UpdateBalance(UInt256(ommerReward))
        }

        val expectedStateRoot = applyChanges(validBlockParentHeader.stateRoot.value, changes)

        val blockHeader: BlockHeader = validBlockHeader.copy(stateRoot = TrieRoot(expectedStateRoot))
        val blockBodyWithOmmers = validBlockBodyWithNoTxs.copy(
          uncleNodesList = ommersAddresses.map(ommerAddress =>
            defaultBlockHeader.copy(
              number = BlockNumber(blockHeader.number.value - ommersBlockDifference),
              beneficiary = ommerAddress.bytes
            )
          )
        )
        val block = Block(blockHeader, blockBodyWithOmmers)

        val blockExecResult = blockExecution.executeAndValidateBlock(block)
        assert(blockExecResult.isRight)
      }

    // H3 case (c): a stored node that decodes under the wrong hash was read as it was. A corrupt account leaf gave a
    // wrong balance, an honest block then failed its state root, and the importer blamed its peer (InvalidateBlocksFrom;
    // over the Engine API, INVALID). Read keccak first, the leaf is a missing node: the import deletes it and fetches it.
    "fail a block that reads a corrupt stored account leaf as a missing node, not a state-root mismatch (H3)" taggedAs (
      UnitTest,
      StateTest
    ) in new BlockchainSetup:
      override lazy val vm: VMImpl = new MockVM(c =>
        createResult(
          context = c,
          gasUsed = UInt256(defaultGasLimit),
          gasLimit = UInt256(defaultGasLimit),
          gasRefund = UInt256.Zero
        )
      )

      val blockReward: BigInt =
        mining.blockPreparator.blockRewardCalculator.calculateMiningReward(validBlockHeader.number.value, 0)
      // The state root the honest block carries, worked out before anything is corrupted.
      val expectedStateRoot: ByteString =
        applyChanges(validBlockParentHeader.stateRoot.value, Seq(minerAddress -> UpdateBalance(UInt256(blockReward))))
      val block: Block = Block(validBlockHeader.copy(stateRoot = TrieRoot(expectedStateRoot)), validBlockBodyWithNoTxs)

      // The miner's account leaf under the parent's root, found by its balance (the only account holding it), and the
      // position of its row: the nibbles above it.
      val trie: MptStorage = scratchState
      def leaves(hash: ByteString, at: Array[Byte]): Seq[(ByteString, Array[Byte], LeafNode)] =
        import com.chipprbots.ethereum.mpt.{BranchNode, ExtensionNode, HashNode}
        trie.get(hash.toArray) match
          case leaf: LeafNode => Seq((hash, at, leaf))
          case branch: BranchNode =>
            branch.children.toSeq.zipWithIndex.collect { case (h: HashNode, i) =>
              leaves(ByteString(h.hashNode), at :+ i.toByte)
            }.flatten
          case ext: ExtensionNode =>
            ext.next match
              case h: HashNode => leaves(ByteString(h.hashNode), at ++ ext.sharedKey)
              case _           => Nil
          case _ => Nil
      val (leafHash, leafPosition, minerLeaf) = leaves(validBlockParentHeader.stateRoot.value, Array.emptyByteArray)
        .find { case (_, _, leaf) => Account(leaf.value).toOption.exists(_.balance == initialMinerBalance) }
        .getOrElse(fail("no account leaf holds the miner's balance"))

      // Stored again with one more wei: a valid leaf, in the row of another.
      val minerAccount: Account = Account(minerLeaf.value).get
      val corruptLeaf: LeafNode = LeafNode(
        minerLeaf.key,
        ByteString(Account.accountSerializer.toBytes(minerAccount.copy(balance = minerAccount.balance + 1)))
      )
      new PathNodeStorage(storagesInstance.dataSource)
        .writeAccountNode(leafPosition, com.chipprbots.ethereum.mpt.MptTraversals.encodeNode(corruptLeaf))

      blockExecution.executeAndValidateBlock(block) match
        case Left(
              BlockExecutionError.MPTError(missing: com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException)
            ) =>
          missing.hash shouldBe leafHash
        case other => fail(s"expected the corrupt leaf as a missing node, got $other")

    "fail to run executeBlock if a block is invalid before executing it" taggedAs (
      UnitTest,
      StateTest
    ) in new BlockchainSetup:
      object validatorsOnlyFailsBlockValidator extends Mocks.MockValidatorsAlwaysSucceed:
        override val blockValidator: BlockValidator = Mocks.MockValidatorsAlwaysFail.blockValidator

      object validatorsOnlyFailsBlockHeaderValidator extends Mocks.MockValidatorsAlwaysSucceed:
        override val blockHeaderValidator: BlockHeaderValidator = Mocks.MockValidatorsAlwaysFail.blockHeaderValidator

      object validatorsOnlyFailsOmmersValidator extends Mocks.MockValidatorsAlwaysSucceed:
        override val ommersValidator: OmmersValidator = Mocks.MockValidatorsAlwaysFail.ommersValidator

      val seqFailingValidators: Seq[MockValidatorsAlwaysSucceed] = Seq(
        validatorsOnlyFailsBlockHeaderValidator,
        validatorsOnlyFailsBlockValidator,
        validatorsOnlyFailsOmmersValidator
      )

      override lazy val vm: VMImpl = new MockVM(c =>
        createResult(
          context = c,
          gasUsed = UInt256(defaultGasLimit),
          gasLimit = UInt256(defaultGasLimit),
          gasRefund = UInt256.Zero,
          logs = defaultLogs,
          addressesToDelete = defaultAddressesToDelete,
          error = Some(OutOfGas)
        )
      )

      val blockReward: BigInt =
        mining.blockPreparator.blockRewardCalculator.calculateMiningReward(validBlockHeader.number.value, 0)

      val changes: Seq[(Address, UpdateBalance)] = Seq(
        minerAddress -> UpdateBalance(UInt256(blockReward)) // Paying miner for block processing
      )
      val expectedStateRoot: ByteString = applyChanges(validBlockParentHeader.stateRoot.value, changes)
      val blockHeader: BlockHeader = validBlockHeader.copy(stateRoot = TrieRoot(expectedStateRoot))
      val block: Block = Block(blockHeader, validBlockBodyWithNoTxs)

      assert(seqFailingValidators.forall { validators =>
        mkBlockExecution(validators = validators).executeAndValidateBlock(block) match
          case Left(_: BlockExecutionError.ValidationBeforeExecError) => true
          case _                                                      => false
      })

    "fail to run executeBlock if a block is invalid after executing it" taggedAs (
      UnitTest,
      StateTest
    ) in new BlockchainSetup:

      object validatorsFailsBlockValidatorWithReceipts extends Mocks.MockValidatorsAlwaysSucceed:
        override val blockValidator: BlockValidator = new BlockValidator:
          override def validateHeaderAndBody(
              blockHeader: BlockHeader,
              blockBody: BlockBody
          ): Either[BlockError, BlockValid] =
            Right(StdBlockValidator.BlockValid)
          override def validateBlockAndReceipts(
              blockHeader: BlockHeader,
              receipts: Seq[Receipt]
          ): Either[BlockError, BlockValid] =
            Left(StdBlockValidator.BlockTransactionsHashError)

      override lazy val vm: VMImpl = new MockVM(c =>
        createResult(
          context = c,
          gasUsed = UInt256(defaultGasLimit),
          gasLimit = UInt256(defaultGasLimit),
          gasRefund = UInt256.Zero,
          logs = defaultLogs,
          addressesToDelete = defaultAddressesToDelete,
          error = Some(OutOfGas)
        )
      )

      val blockReward: BigInt =
        mining.blockPreparator.blockRewardCalculator.calculateMiningReward(validBlockHeader.number.value, 0)

      val changes: Seq[(Address, UpdateBalance)] =
        Seq(minerAddress -> UpdateBalance(UInt256(blockReward))) // Paying miner for block processing
      val correctStateRoot: ByteString = applyChanges(validBlockParentHeader.stateRoot.value, changes)

      val correctGasUsed: BigInt = 0
      val incorrectStateRoot: ByteString =
        concatByteStrings(((correctStateRoot.head + 1) & 0xff).toByte, correctStateRoot.tail)
      val table: TableFor3[ByteString, BigInt, Validators] = Table[ByteString, BigInt, Validators](
        ("stateRootHash", "cumulativeGasUsedBlock", "validators"),
        (correctStateRoot, correctGasUsed + 1, new Mocks.MockValidatorsAlwaysSucceed),
        (incorrectStateRoot, correctGasUsed, new Mocks.MockValidatorsAlwaysSucceed),
        (correctStateRoot, correctGasUsed, validatorsFailsBlockValidatorWithReceipts)
      )

      forAll(table) { (stateRootHash, cumulativeGasUsedBlock, validators) =>
        val blockExecution = mkBlockExecution(validators = validators)
        val blockHeader: BlockHeader =
          validBlockHeader.copy(gasUsed = GasAmount(cumulativeGasUsedBlock), stateRoot = TrieRoot(stateRootHash))
        val block = Block(blockHeader, validBlockBodyWithNoTxs)

        val blockExecResult = blockExecution.executeAndValidateBlock(block)

        assert(blockExecResult match
          case Left(_: BlockExecutionError.ValidationAfterExecError) => true
          case _                                                     => false
        )
      }

    "correctly run a block with more than one tx" taggedAs (UnitTest, StateTest) in new BlockchainSetup:
      val table: TableFor4[Address, Address, Address, Address] = Table[Address, Address, Address, Address](
        ("origin1Address", "receiver1Address", "origin2Address", "receiver2Address"),
        (originAddress, minerAddress, receiverAddress, minerAddress),
        (originAddress, receiverAddress, receiverAddress, originAddress),
        (originAddress, receiverAddress, originAddress, minerAddress),
        (originAddress, originAddress, originAddress, originAddress)
      )

      override lazy val vm: VMImpl = new MockVM(c =>
        createResult(
          context = c,
          gasUsed = UInt256(defaultGasLimit),
          gasLimit = UInt256(defaultGasLimit),
          gasRefund = UInt256.Zero
        )
      )

      forAll(table) { (origin1Address, receiver1Address, origin2Address, receiver2Address) =>
        def keyPair(address: Address): AsymmetricCipherKeyPair =
          if address == originAddress then originKeyPair else receiverKeyPair

        val tx1 = validTx.copy(
          value = 100,
          receivingAddress = Some(receiver1Address),
          gasLimit = GasAmount(defaultGasLimit.toBigInt)
        )
        val tx2 = validTx.copy(
          value = 50,
          receivingAddress = Some(receiver2Address),
          gasLimit = GasAmount(defaultGasLimit.toBigInt * 2),
          nonce = validTx.nonce + (if origin1Address == origin2Address then 1 else 0)
        )
        val keyPair1 = keyPair(origin1Address)
        val keyPair2 = keyPair(origin2Address)

        val st1 = SignedTransaction.sign(tx1, keyPair1, Some(blockchainConfig.chainId.value))
        val st2 = SignedTransaction.sign(tx2, keyPair2, Some(blockchainConfig.chainId.value))

        val stx1 = SignedTransactionWithSender(st1, Address(keyPair1))
        val stx2 = SignedTransactionWithSender(st2, Address(keyPair2))

        val validBlockBodyWithTxs: BlockBody = validBlockBodyWithNoTxs.copy(transactionList = Seq(stx1.tx, stx2.tx))
        val block = Block(validBlockHeader, validBlockBodyWithTxs)

        val txsExecResult = blockExecution.executeBlockTransactions(block, initialWorld)

        assert(txsExecResult.isRight)
        val BlockResult(resultingWorldState, resultingGasUsed, _, resultingReceipts, _, _) = txsExecResult.toOption.get
        val transaction1 = stx1.tx.tx
        val transaction2 = stx2.tx.tx
        // Check valid gasUsed
        resultingGasUsed shouldBe (transaction1.gasLimit + transaction2.gasLimit).value

        // Check valid receipts
        resultingReceipts.size shouldBe 2
        val Seq(receipt1, receipt2) = resultingReceipts

        // Check receipt1
        val minerPaymentForTx1 = UInt256(transaction1.gasLimit.value * transaction1.gasPrice.value)
        val changesTx1 = Seq(
          origin1Address -> IncreaseNonce,
          origin1Address -> UpdateBalance(-minerPaymentForTx1), // Origin payment for tx execution and nonce increase
          minerAddress -> UpdateBalance(minerPaymentForTx1) // Miner reward for tx execution
        )
        val expectedStateRootTx1 = applyChanges(validBlockParentHeader.stateRoot.value, changesTx1)

        val LegacyReceipt(rootHashReceipt1, gasUsedReceipt1, logsBloomFilterReceipt1, logsReceipt1) =
          receipt1: @unchecked
        rootHashReceipt1 shouldBe HashOutcome(expectedStateRootTx1)
        gasUsedReceipt1 shouldBe stx1.tx.tx.gasLimit.value
        logsBloomFilterReceipt1 shouldBe BloomFilter(com.chipprbots.ethereum.ledger.BloomFilter.create(Nil))
        logsReceipt1 shouldBe Nil

        // Check receipt2
        val minerPaymentForTx2 = UInt256(transaction2.gasLimit.value * transaction2.gasPrice.value)
        val changesTx2 = Seq(
          origin2Address -> IncreaseNonce,
          origin2Address -> UpdateBalance(-minerPaymentForTx2), // Origin payment for tx execution and nonce increase
          minerAddress -> UpdateBalance(minerPaymentForTx2) // Miner reward for tx execution
        )
        val expectedStateRootTx2 = applyChanges(expectedStateRootTx1, changesTx2)

        val LegacyReceipt(rootHashReceipt2, gasUsedReceipt2, logsBloomFilterReceipt2, logsReceipt2) =
          receipt2: @unchecked
        rootHashReceipt2 shouldBe HashOutcome(expectedStateRootTx2)
        gasUsedReceipt2 shouldBe (transaction1.gasLimit + transaction2.gasLimit).value
        logsBloomFilterReceipt2 shouldBe BloomFilter(com.chipprbots.ethereum.ledger.BloomFilter.create(Nil))
        logsReceipt2 shouldBe Nil

        // Check world
        InMemoryWorldStateProxy.persistState(resultingWorldState).stateRootHash shouldBe expectedStateRootTx2

        val blockReward: BigInt =
          mining.blockPreparator.blockRewardCalculator.calculateMiningReward(block.header.number.value, 0)
        val changes = Seq(
          minerAddress -> UpdateBalance(UInt256(blockReward))
        )
        val blockExpectedStateRoot = applyChanges(expectedStateRootTx2, changes)

        val blockWithCorrectStateAndGasUsed = block.copy(
          header = block.header.copy(stateRoot = TrieRoot(blockExpectedStateRoot), gasUsed = GasAmount(gasUsedReceipt2))
        )
        assert(blockExecution.executeAndValidateBlock(blockWithCorrectStateAndGasUsed).isRight)
      }

    "executeForProposer" should {

      "not persist state changes to the backing MPT storage" taggedAs UnitTest in new BlockExecutionTestSetup:
        // Regression: Engine API forkchoiceUpdated payload-build path used to commit tx effects to
        // RocksDB. A subsequent newPayload for a tampered sibling block would then fail with
        // NONCE_MISMATCH_TOO_LOW instead of the expected stateRoot/receiptsRoot mismatch.
        // executeForProposer must run against read-only MPT storage so no writes reach the DB.

        val validBlockBodyWithTxs: BlockBody = validBlockBodyWithNoTxs.copy(
          transactionList = Seq(validStxSignedByOrigin)
        )
        val block: Block = Block(validBlockHeader, validBlockBodyWithTxs)

        val nonceBefore: BigInt = readOnceAtParent.getAccount(originAddress).map(_.nonce.toBigInt).getOrElse(BigInt(-1))

        val result: Either[BlockExecutionError, BlockResult] = blockExecution.executeForProposer(block)
        assert(result.isRight, s"executeForProposer failed: $result")

        // Origin nonce must be unchanged in committed state — proposer build is ephemeral.
        val nonceAfter: BigInt = readOnceAtParent.getAccount(originAddress).map(_.nonce.toBigInt).getOrElse(BigInt(-1))

        nonceAfter shouldBe nonceBefore

      "be idempotent — calling twice with the same block produces the same stateRoot" taggedAs UnitTest in
        new BlockExecutionTestSetup:
          // If state leaked between calls, the second executeForProposer would see a post-tx nonce
          // and return a different stateRoot (or fail outright with NONCE_MISMATCH_TOO_LOW).
          val validBlockBodyWithTxs: BlockBody = validBlockBodyWithNoTxs.copy(
            transactionList = Seq(validStxSignedByOrigin)
          )
          val block: Block = Block(validBlockHeader, validBlockBodyWithTxs)

          val firstResult: Either[BlockExecutionError, BlockResult] = blockExecution.executeForProposer(block)
          val secondResult: Either[BlockExecutionError, BlockResult] = blockExecution.executeForProposer(block)

          assert(firstResult.isRight && secondResult.isRight)
          firstResult.toOption.get.worldState.stateRootHash shouldBe
            secondResult.toOption.get.worldState.stateRootHash

    }

    // B-230: the code a block deploys reaches the code store only when its state is committed, never from a block that
    // fails, nor from a proposer's build. Persisting a world wrote it to disk at once, before.
    "write the code a block deploys" should {

      "write it when the block is committed, readable by a store opened afresh" taggedAs (
        UnitTest,
        StateTest
      ) in new DeployedCodeSetup(failAfterExecution = false):
        val (blocks, error) = blockExecution.executeAndValidateBlocks(List(block), defaultChainWeight)
        error shouldBe None
        blocks.map(_.block) shouldBe List(block)
        blockchainStorages.evmCodeStorage.get(codeHash) shouldBe Some(code)
        // a second storage over the same data source, with none of the first one's caches: a restart
        new com.chipprbots.ethereum.db.storage.EvmCodeStorage(blockchainStorages.evmCodeStorage.dataSource)
          .getForExecution(codeHash) shouldBe Some(code)

      "not write it for a block that fails validation after execution" taggedAs (
        UnitTest,
        StateTest
      ) in new DeployedCodeSetup(failAfterExecution = true):
        val (blocks, error) = blockExecution.executeAndValidateBlocks(List(block), defaultChainWeight)
        blocks shouldBe Nil
        error.isDefined shouldBe true
        blockchainStorages.evmCodeStorage.get(codeHash) shouldBe None

      "not write it for a proposer's build, whose world holds it" taggedAs (
        UnitTest,
        StateTest
      ) in new DeployedCodeSetup(failAfterExecution = false):
        val built: Either[BlockExecutionError, BlockResult] = blockExecution.executeForProposer(block)
        built.map(_.worldState.deployedCode.get(codeHash)) shouldBe Right(Some(code))
        blockchainStorages.evmCodeStorage.get(codeHash) shouldBe None

      "write it through executeBlockNoValidation, whose caller keeps the state it wrote through" taggedAs (
        UnitTest,
        StateTest
        // it writes the hash-keyed store straight through; the unified layout refuses it (`ImportOnPositionsSpec`)
      ) in new DeployedCodeSetup(failAfterExecution = false) with EphemOnTheHashLayout:
        blockExecution.executeBlockNoValidation(block).isRight shouldBe true
        blockchainStorages.evmCodeStorage.get(codeHash) shouldBe Some(code)

      // B-454: in the SAME batch as the state that refers to it, in both pruning modes. Through the importer's commit
      // with its block, which makes it the head, on the unified layout. The Engine API's commit apart from the block writes the state in a batch
      // on the hash-keyed layout only, so those cases run there and go with it: on the unified layout that state is a
      // forward layer in memory, and `PathStagedBlockSpec` pins that the code is written alone, before it.
      Seq[(String, PruningMode)]("archive" -> ArchivePruning, "basic pruning" -> BasicPruning(2)).foreach {
        case (modeName, pruning) =>
          s"write it in the batch that commits the imported block, its records and its state ($modeName)" taggedAs (
            UnitTest,
            StateTest
          ) in new DeployedCodeBatchSetup(pruning, onPositions = true):
            val (blocks, error) =
              blockExecution.executeAndValidateBlocks(List(block), defaultChainWeight, adoptEachBlock = true)
            error shouldBe None
            blocks.map(_.block) shouldBe List(block)
            val withCode: mutable.Buffer[Set[IndexedSeq[Byte]]] =
              recorder.batches.filter(_.contains(Namespaces.CodeNamespace))
            withCode should have size 1
            withCode.head should contain(Namespaces.HeaderNamespace)
            withCode.head should contain(Namespaces.StateTriePathNamespace)
            blockchainStorages.evmCodeStorage.get(codeHash) shouldBe Some(code)

          s"write none of it when the batch that commits the imported block is lost ($modeName)" taggedAs (
            UnitTest,
            StateTest
          ) in new DeployedCodeBatchSetup(pruning, onPositions = true):
            recorder.refuse = _.contains(Namespaces.HeaderNamespace)
            a[RecordingDataSource.Refused] should be thrownBy
              blockExecution.executeAndValidateBlocks(List(block), defaultChainWeight, adoptEachBlock = true)
            blockchainStorages.evmCodeStorage.get(codeHash) shouldBe None
            blockchainReader.getBlockHeaderByHash(block.header.hash) shouldBe None

          s"write it in the batch that commits the block's state apart from the block ($modeName)" taggedAs (
            UnitTest,
            StateTest
          ) in new DeployedCodeBatchSetup(pruning, onPositions = false):
            blockExecution.executeAndValidateBlock(block).isRight shouldBe true
            val withCode: mutable.Buffer[Set[IndexedSeq[Byte]]] =
              recorder.batches.filter(_.contains(Namespaces.CodeNamespace))
            withCode should have size 1
            if pruning != ArchivePruning then withCode.head should contain(Namespaces.NodeNamespace)
            blockchainStorages.evmCodeStorage.get(codeHash) shouldBe Some(code)
      }

      "write none of it when the batch that commits the block's state apart from the block is lost" taggedAs (
        UnitTest,
        StateTest
      ) in new DeployedCodeBatchSetup(BasicPruning(2), onPositions = false):
        // the trie nodes are staged until the commit: a batch with a node in it is the commit
        recorder.refuse = _.contains(Namespaces.NodeNamespace)
        a[RecordingDataSource.Refused] should be thrownBy blockExecution.executeAndValidateBlock(block)
        blockchainStorages.evmCodeStorage.get(codeHash) shouldBe None
    }

    "EIP-4895 withdrawal processing" should {

      "credit the withdrawal amount exactly once per block" taggedAs UnitTest in new BlockExecutionTestSetup:
        // Regression: processWithdrawals used to run twice — once inside BlockPreparator.payBlockReward
        // for post-merge blocks, and again in BlockExecution.executeBlock after payBlockReward
        // returned. Every withdrawal credited 2× Gwei → 2× Wei, state root diverged, and the
        // ethereum/engine-withdrawals hive suite stuck at 1/35. Check exactly-once semantics by
        // calling payBlockReward (which for post-merge must be a no-op) and confirming the
        // withdrawal recipient's balance has not changed under it.
        val recipient: Address = Address(ByteString(Array.fill[Byte](20)(0x42.toByte)))
        val withdrawal: Withdrawal = com.chipprbots.ethereum.domain.Withdrawal(
          index = BigInt(0),
          validatorIndex = BigInt(0),
          address = recipient,
          amount = BigInt(1) // 1 Gwei
        )

        // Build a post-merge header (difficulty=0, baseFee set → isPoS = true)
        val poSHeader: BlockHeader = validBlockParentHeader.copy(
          parentHash = validBlockParentHeader.hash,
          number = validBlockParentHeader.number + 1,
          difficulty = Difficulty.Zero,
          extraFields = com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostShanghai(
            baseFee = BigInt(1000000000),
            withdrawalsRoot = com.chipprbots.ethereum.domain.BlockHeader.EmptyMpt
          )
        )
        val block: Block = Block(
          poSHeader,
          BlockBody(transactionList = Nil, uncleNodesList = Nil, withdrawals = Some(Seq(withdrawal)))
        )

        val world = readOnceAtParent
        val balanceBefore: BigInt = world.getAccount(recipient).map(_.balance.toBigInt).getOrElse(BigInt(0))

        // payBlockReward on a post-merge block must now be a no-op — withdrawals are applied
        // by BlockExecution after payBlockReward returns.
        val worldAfter: InMemoryWorldStateProxy = mining.blockPreparator.payBlockReward(block, world)
        val balanceAfterReward: BigInt =
          worldAfter.getAccount(recipient).map(_.balance.toBigInt).getOrElse(BigInt(0))

        balanceAfterReward shouldBe balanceBefore

    }

  }

  trait BlockExecutionTestSetup extends BlockchainSetup:

    /** Read-only view of the account trie rooted at the parent block's stateRoot. */
    def readOnceAtParent: InMemoryWorldStateProxy =
      InMemoryWorldStateProxy(
        evmCodeStorage = blockchainStorages.evmCodeStorage,
        mptStorage = blockchainReader.stateAt(validBlockParentHeader),
        getBlockHashByNumber = (n: BigInt) => blockchainReader.getBlockHeaderByNumber(n).map(_.hash.value),
        accountStartNonce = blockchainConfig.accountStartNonce,
        stateRootHash = validBlockParentHeader.stateRoot.value,
        noEmptyAccounts = false,
        ethCompatibleStorage = true
      )

    override lazy val blockValidation =
      new BlockValidation(mining, blockchainReader, BlockQueue(blockchainReader, syncConfig))
    override lazy val blockExecution =
      new BlockExecution(
        blockchain,
        blockchainReader,
        blockchainWriter,
        blockchainStorages.evmCodeStorage,
        mining.blockPreparator,
        blockValidation
      )

  /** [[DeployedCodeSetup]] over a data source that records the namespaces of each batch, and can lose one whole. */
  class DeployedCodeBatchSetup(pruning: PruningMode, onPositions: Boolean)
      extends DeployedCodeSetup(failAfterExecution = false):
    trait Recording extends EphemDataSourceComponent:
      override val dataSource: RecordingDataSource = new RecordingDataSource
    trait Pruning extends PruningConfigBuilder with com.chipprbots.ethereum.TestInstanceConfigProvider:
      override val pruningMode: PruningMode = pruning
    override lazy val storagesInstance
        : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
      new Recording
        with LocalPruningConfigBuilder
        with Pruning
        with Storages.DefaultStorages
        with com.chipprbots.ethereum.TestInstanceConfigProvider:
        override protected def statePathLive: Boolean = onPositions
        override protected def stateConfig: StateConfig =
          val config = StateConfig(Config.config)
          val mode = if pruning == ArchivePruning then StateConfig.Mode.Archive else StateConfig.Mode.Basic
          config.copy(pruning = config.pruning.copy(mode = mode))
    storagesInstance.storages.appStateStorage.markRefCountsExact().commit() // #1692: a fresh datadir
    def recorder: RecordingDataSource = storagesInstance.dataSource.asInstanceOf[RecordingDataSource]
    recorder.batches.clear() // the setup's own writes are not the block's

  /** One block of one transaction whose (mocked) execution deploys `code` at `deployed`. */
  class DeployedCodeSetup(failAfterExecution: Boolean) extends BlockchainSetup:
    val code: ByteString = ByteString(Hex.decode("60016000556002600155"))
    val codeHash: ByteString = com.chipprbots.ethereum.crypto.kec256(code)
    val deployed: Address = Address(0xc0de)

    override lazy val vm: MockVM = new MockVM(c =>
      createResult(
        context = c.copy(world = c.world.newEmptyAccount(deployed).saveCode(deployed, code)),
        gasUsed = UInt256(0),
        gasLimit = UInt256(defaultGasLimit),
        gasRefund = UInt256.Zero
      )
    )
    // the mocked execution reaches no header's roots: the check after execution is the test's to answer
    private val validators = new Mocks.MockValidatorsAlwaysSucceed:
      override def validateBlockAfterExecution(
          block: Block,
          stateRootHash: ByteString,
          receipts: Seq[Receipt],
          gasUsed: BigInt
      )(implicit
          blockchainConfig: com.chipprbots.ethereum.utils.BlockchainConfig
      ): Either[BlockExecutionError, BlockExecutionSuccess] =
        if failAfterExecution then Left(BlockExecutionError.ValidationAfterExecError("state root"))
        else Right(BlockExecutionSuccess)
    private val codeMining: TestMining = mining.withVM(vm).withValidators(validators)
    override lazy val blockValidation =
      new BlockValidation(codeMining, blockchainReader, BlockQueue(blockchainReader, syncConfig))
    override lazy val blockExecution =
      new BlockExecution(
        blockchain,
        blockchainReader,
        blockchainWriter,
        blockchainStorages.evmCodeStorage,
        codeMining.blockPreparator,
        blockValidation
      )
    val block: Block = withItsStateRoot(
      Block(validBlockHeader, validBlockBodyWithNoTxs.copy(transactionList = Seq(validStxSignedByOrigin))),
      codeMining.blockPreparator
    )

/** An in-memory data source that records the namespaces each batch writes, and loses whole the batches `refuse` names:
  * a kill at that write.
  */
class RecordingDataSource extends EphemDataSource(Map.empty):
  val batches: mutable.Buffer[Set[IndexedSeq[Byte]]] = mutable.Buffer.empty
  @volatile var refuse: Set[IndexedSeq[Byte]] => Boolean = _ => false
  override def update(dataSourceUpdates: Seq[DataUpdate]): Unit =
    val namespaces = dataSourceUpdates.map {
      case DataSourceUpdate(namespace, _, _)          => namespace
      case DataSourceUpdateOptimized(namespace, _, _) => namespace
      case DataSourceRangeDelete(namespace, _, _)     => namespace
    }.toSet
    if refuse(namespaces) then throw new RecordingDataSource.Refused
    synchronized(batches += namespaces)
    super.update(dataSourceUpdates)

object RecordingDataSource:
  final class Refused extends RuntimeException("simulated kill: the batch is lost whole")
