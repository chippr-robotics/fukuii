package com.chipprbots.ethereum.jsonrpc.graphql

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.Future

import org.bouncycastle.util.encoders.Hex
import sangria.schema.Argument
import sangria.schema.Field
import sangria.schema.InputField
import sangria.schema.InputObjectType
import sangria.schema.ListInputType
import sangria.schema.ListType
import sangria.schema.ObjectType
import sangria.schema.OptionInputType
import sangria.schema.OptionType
import sangria.schema.Schema
import sangria.schema.fields

import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.MptStorageDecorator
import com.chipprbots.ethereum.db.storage.pathstate.StaleStateViewException
import com.chipprbots.ethereum.domain.AccessListItem
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlobTransaction
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockHeaderImplicits.BlockHeaderEnc
import com.chipprbots.ethereum.domain.FailureOutcome
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.GasPrice
import com.chipprbots.ethereum.domain.HashOutcome
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.SuccessOutcome
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.domain.TransactionWithAccessList
import com.chipprbots.ethereum.domain.TransactionWithDynamicFee
import com.chipprbots.ethereum.domain.TxLogEntry
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.domain.Withdrawal
import com.chipprbots.ethereum.domain.branch.Branch
import com.chipprbots.ethereum.jsonrpc.BlockParam
import com.chipprbots.ethereum.jsonrpc.EthInfoService
import com.chipprbots.ethereum.jsonrpc.HistoryGate
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.ResolveBlock
import com.chipprbots.ethereum.jsonrpc.ResolvedHeader
import com.chipprbots.ethereum.jsonrpc.StateRead
import com.chipprbots.ethereum.jsonrpc.TxArgs
import com.chipprbots.ethereum.jsonrpc.graphql.GraphQLScalars.*
import com.chipprbots.ethereum.jsonrpc.graphql.GraphQLTypes.*
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.mpt.NibblePath
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.PendingTransaction

/** Sangria schema implementing EIP-1767, adapted from geth's `graphql/schema.go`.
  *
  * Resolvers delegate to the existing JSON-RPC services (EthBlocksService, EthTxService, etc.) so we do not duplicate
  * block/state access logic. See `/src/main/resources/graphql/schema.graphql` for the canonical SDL this schema
  * matches.
  */
object GraphQLSchema:

  // Guard: we don't want a caller to request billions of blocks in one query.
  val MaxBlocksPerRange: Int = 1024
  // Guard: query depth limit (matches geth/graphql/service.go:33).
  val MaxQueryDepth: Int = 20

  implicit private val ioRuntime: IORuntime = IORuntime.global

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private def rlpEncodeHeader(h: BlockHeader): ByteString =
    ByteString(rlp.encode(BlockHeaderEnc(h).toRLPEncodable))

  private def rlpEncodeBlock(b: Block): ByteString =
    import com.chipprbots.ethereum.domain.Block.BlockEnc
    ByteString(rlp.encode(BlockEnc(b).toRLPEncodable))

  private def rlpEncodeReceipt(r: Receipt): ByteString =
    import com.chipprbots.ethereum.blockchain.sync.codec.ReceiptCodecs.*
    ByteString(r.toBytes)

  private def rlpEncodeTransaction(stx: SignedTransaction): ByteString =
    import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.SignedTransactionEnc
    ByteString(SignedTransactionEnc(stx).toBytes)

  /** Compute the CREATE-contract address for a sender + nonce. Matches
    * [[com.chipprbots.ethereum.jsonrpc.TransactionReceiptResponse]]'s formula.
    */
  private def createContractAddress(sender: Address, nonce: BigInt): Address =
    import com.chipprbots.ethereum.rlp.RLPImplicitConversions.toEncodeable
    import com.chipprbots.ethereum.rlp.RLPImplicits.byteStringEncDec
    import com.chipprbots.ethereum.rlp.UInt256RLPImplicits.*
    val hash = kec256(
      rlp.encode(RLPList(toEncodeable(sender.bytes), UInt256(nonce).toRLPEncodable))
    )
    Address(hash)

  private def txType(tx: Transaction): Long = tx match
    case _: LegacyTransaction         => 0L
    case _: TransactionWithAccessList => 1L
    case _: TransactionWithDynamicFee => 2L
    case _: BlobTransaction           => 3L
    case _: SetCodeTransaction        => 4L
    case _: FrameTransaction          => 6L

  private def txAccessList(tx: Transaction): Option[List[AccessListItem]] = tx match
    case t: TransactionWithAccessList => Some(t.accessList)
    case t: TransactionWithDynamicFee => Some(t.accessList)
    case t: BlobTransaction           => Some(t.accessList)
    case t: SetCodeTransaction        => Some(t.accessList)
    case _: LegacyTransaction         => None
    case _: FrameTransaction          => None // EIP-8141: no access list

  private def txBlobVersionedHashes(tx: Transaction): Option[List[ByteString]] = tx match
    case t: BlobTransaction => Some(t.blobVersionedHashes.map(_.value))
    case _                  => None

  private def txMaxFeePerGas(tx: Transaction): Option[BigInt] = tx match
    case t: TransactionWithDynamicFee => Some(t.maxFeePerGas)
    case t: BlobTransaction           => Some(t.maxFeePerGas)
    case t: SetCodeTransaction        => Some(t.maxFeePerGas)
    case _                            => None

  private def txMaxPriorityFeePerGas(tx: Transaction): Option[BigInt] = tx match
    case t: TransactionWithDynamicFee => Some(t.maxPriorityFeePerGas)
    case t: BlobTransaction           => Some(t.maxPriorityFeePerGas)
    case t: SetCodeTransaction        => Some(t.maxPriorityFeePerGas)
    case _                            => None

  private def txMaxFeePerBlobGas(tx: Transaction): Option[BigInt] = tx match
    case t: BlobTransaction => Some(t.maxFeePerBlobGas)
    case _                  => None

  /** geth `Transaction.EffectiveTip`: the gas price itself in a block without a base fee, otherwise
    * `tx.EffectiveGasTip(baseFee)` = min(tip, feeCap - baseFee) for the fee-market types and gasPrice - baseFee for the
    * others.
    */
  private def effectiveTip(tx: Transaction, baseFee: Option[BigInt]): BigInt =
    baseFee match
      case None => tx.gasPrice.value
      case Some(bf) =>
        txMaxPriorityFeePerGas(tx) match
          case Some(tip) => tip.min(tx.gasPrice.value - bf).max(BigInt(0))
          case None      => tx.gasPrice.value - bf

  /** The price a mined transaction paid per gas, as geth's `Transaction.EffectiveGasPrice` and `GasPrice` resolvers
    * compute it for a block that has a base fee: min(feeCap, baseFee + tip) for the fee-market types, the gas price for
    * the others. Without a base fee (pre-London/pre-Olympia Zero block, or a pending transaction) it is the fee cap,
    * which `tx.gasPrice` is for every type. A blob-carrying frame transaction's price (EIP-8141 GASPRICE) reads the
    * block's blob base fee, as `TransactionReceiptResponse` does.
    */
  private def paidGasPrice(
      tx: Transaction,
      header: Option[BlockHeader],
      config: com.chipprbots.ethereum.utils.BlockchainConfig
  ): BigInt =
    header.flatMap(h => h.baseFee.map(h -> _)) match
      case Some((h, bf)) => Transaction.effectiveGasPrice(tx, Some(bf), BlobGasUtils.blobBaseFeeOf(h, config))
      case None          => tx.gasPrice.value

  /** The yParity of a typed transaction's signature; geth's `Transaction.YParity` is null for a legacy one. */
  private def txYParity(stx: SignedTransaction): Option[BigInt] = stx.tx match
    case _: LegacyTransaction => None
    case _                    => stx.ecdsaSignature.map(_.v)

  /** `null` for pre-Byzantium receipts (which store a state root instead of a status byte — see EIP-658). Hive test 30
    * expects `status: null` for a Frontier-era transaction.
    */
  private def txStatus(r: Receipt): Option[Long] =
    r.postTransactionStateHash match
      case SuccessOutcome => Some(1L)
      case FailureOutcome => Some(0L)
      case HashOutcome(_) => None

  /** The receipt of a transaction, with where it stands among its block's receipts: none for a transaction that is not
    * mined, as go-ethereum's `Transaction.getReceipt` answers nil for a pending one (graphql.go:450-461, `block ==
    * nil`). A mined transaction whose block's receipts are not held is an error of the field, as go-ethereum's is where
    * `GetReceipts` gives none and `receipts[t.index]` fails (graphql.go:460, B-674), and never a null, which says the
    * transaction has no receipt.
    */
  private def receiptBundle(ctx: GraphQLContext, gtx: GTransaction): Option[GReceiptBundle] =
    gtx.blockInfo.map { info =>
      val header = info.block.header
      val receipts = ctx.blockchainReader.getReceiptsByHash(header.hash).getOrElse(throw receiptsNotFound(header))
      val receipt = receipts.lift(info.txIndex).getOrElse(throw receiptsNotFound(header))
      val gasUsed =
        if info.txIndex == 0 then receipt.cumulativeGasUsed
        else receipt.cumulativeGasUsed - receipts(info.txIndex - 1).cumulativeGasUsed
      val baseLogIndex = receipts.take(info.txIndex).map(_.logs.size).sum
      GReceiptBundle(info.block, info.txIndex, receipt, gasUsed, receipt.cumulativeGasUsed, baseLogIndex)
    }

  /** The block's receipts are not held, or do not reach the transaction: in the words go-ethereum's filter system uses
    * for the logs it cannot read of a block (`cachedLogElem`: "failed to get logs for block #N (0xabcdef…123456)", the
    * hash cut to its first and last three bytes, as `Hash.TerminalString` does).
    */
  private def receiptsNotFound(header: BlockHeader): GraphQLUserError =
    val hash = Hex.toHexString(header.hash.value.toArray[Byte])
    GraphQLUserError(
      s"failed to get receipts for block #${header.number.value} (0x${hash.take(6)}…${hash.takeRight(6)})"
    )

  /** The block at `number` on `branch`, or none where the branch has no block at that height: go-ethereum's `Blocks`
    * resolver finds the header (`block.resolveHeader`, graphql.go:1376) and takes a height with none to be the end of
    * the chain. A header whose body is not held is an error and not a block left out (B-673).
    */
  private def blockAtHeight(ctx: GraphQLContext, branch: Branch, number: BigInt): Option[Block] =
    ctx.blockchainReader
      .getHashByBlockNumber(branch, number)
      .flatMap(hash => ctx.blockchainReader.getBlockHeaderByHash(hash))
      .map { header =>
        ctx.blockchainReader
          .getBlockBodyByHash(header.hash)
          .map(body => Block(header, body))
          .getOrElse(throw GraphQLDataFetchingError.blockBodyNotFound("blocks"))
      }

  private def worldStateAt(ctx: GraphQLContext, blockNumber: BigInt): Option[InMemoryWorldStateProxy] =
    ctx.blockchainReader.getBlockByNumber(ctx.blockchainReader.getBestBranch, blockNumber).map { b =>
      InMemoryWorldStateProxy(
        ctx.evmCodeStorage,
        ctx.blockchainReader.stateAt(b.header),
        (n: BigInt) => ctx.blockchainReader.getBlockHeaderByNumber(n).map(_.hash.value),
        ctx.blockchainConfig.accountStartNonce,
        b.header.stateRoot.value,
        noEmptyAccounts = false,
        ethCompatibleStorage = ctx.blockchainConfig.ethCompatibleStorage
      )
    }

  /** What `Pending.transactions` and `Pending.transactionCount` list (B-689): the pool's transaction with the lowest
    * nonce of each sender, in nonce order, whether or not it can be included next from the sender's account nonce at
    * the head. Neither reads the pending block: `transactionCount` is the length of that list and `transactions` is the
    * list.
    *
    * This matches hive's `35_graphql_pending` fixture (it comes from Besu): its sender's nonce at the head is 34, its
    * one pooled transaction has nonce 50, and the fixture counts that transaction. go-ethereum does not: its `Pending`
    * resolvers read `GetPoolTransactions`, the pool's executable set (per sender the run of consecutive nonces from the
    * account's nonce at the head), so a nonce-gapped ("queued") transaction is not listed and it answers a count of 0
    * and no transactions for that input (it fails test 35 that way, in hive.ethpandaops.io's runs of Geth
    * v1.17.11-unstable). The view here is the fixture's by the user's decision (B-689), over the go-ethereum one that
    * B-669 had given it.
    *
    * An error of the pool is an error of the field, as go-ethereum returns it, and not an empty list or a count of 0
    * (B-668).
    */
  private def poolTransactions(ctx: GraphQLContext): IO[Seq[PendingTransaction]] =
    ctx.ethTxService
      .ethPendingTransactions(com.chipprbots.ethereum.jsonrpc.EthTxService.EthPendingTransactionsRequest())
      .flatMap {
        case Right(resp) => IO.pure(lowestNoncePerSender(resp.pendingTransactions))
        case Left(error) => IO.raiseError(GraphQLUserError(error.message))
      }

  /** `pooled` cut to the transaction with the lowest nonce of each sender, ordered by nonce (senders with the same
    * lowest nonce in the order the pool lists them first).
    */
  private def lowestNoncePerSender(pooled: Seq[PendingTransaction]): Seq[PendingTransaction] =
    val bySender: Map[Address, Seq[PendingTransaction]] = pooled.groupBy(_.stx.senderAddress)
    pooled
      .map(_.stx.senderAddress)
      .distinct
      .map(sender => bySender(sender).minBy(_.stx.tx.tx.nonce))
      .sortBy(_.stx.tx.tx.nonce)

  /** A service's answer as the value of a field, or its error as an error of the field (B-670): for a resolver whose
    * go-ethereum counterpart returns the error of the backend it asks. Not for a not-found, which a service answers
    * with an empty `Right` and a field with null.
    */
  private def orRaise[A](answer: IO[Either[JsonRpcError, A]]): IO[A] =
    answer.flatMap {
      case Right(value) => IO.pure(value)
      case Left(error)  => IO.raiseError(GraphQLUserError(error.message))
    }

  /** A message call's gas estimate as the value of a field: the estimate, or the error go-ethereum's `DoEstimateGas`
    * returns, as an error of the field (B-668). Never 0 for an estimate that failed: a gas of 0 for a message that was
    * refused is a wrong answer.
    */
  private def estimatedGas(estimate: IO[Either[JsonRpcError, EthInfoService.EstimateGasResponse]]): IO[Long] =
    executing(estimate).flatMap {
      case Right(response) => IO.pure(response.gas.toLong)
      case Left(error)     => IO.raiseError(GraphQLUserError(error.message))
    }

  private def logMatches(
      log: TxLogEntry,
      addresses: Seq[ByteString],
      topics: Seq[Seq[ByteString]]
  ): Boolean =
    val addrOk = addresses.isEmpty || addresses.exists(_ == log.loggerAddress.bytes)
    val topicsOk = topics.isEmpty || {
      topics.zipWithIndex.forall { case (allowed, idx) =>
        allowed.isEmpty || log.logTopics.lift(idx).exists(t => allowed.exists(_ == t))
      }
    }
    addrOk && topicsOk

  // Build a GBlock wrapper, fetching total difficulty if available.
  private def buildGBlock(ctx: GraphQLContext, block: Block): GBlock =
    val td = ctx.blockchainReader.getChainWeightByHash(block.header.hash).map(_.totalDifficulty.value)
    GBlock(block, td)

  // ---------------------------------------------------------------------------
  // Input types
  // ---------------------------------------------------------------------------

  val CallDataInputType: InputObjectType[Map[String, Any]] = InputObjectType[Map[String, Any]](
    name = "CallData",
    fields = List(
      InputField("from", OptionInputType(AddressType)),
      InputField("to", OptionInputType(AddressType)),
      InputField("gas", OptionInputType(LongType)),
      InputField("gasPrice", OptionInputType(BigIntType)),
      InputField("maxFeePerGas", OptionInputType(BigIntType)),
      InputField("maxPriorityFeePerGas", OptionInputType(BigIntType)),
      InputField("value", OptionInputType(BigIntType)),
      InputField("data", OptionInputType(BytesType))
    )
  )

  val BlockFilterCriteriaInputType: InputObjectType[Map[String, Any]] = InputObjectType[Map[String, Any]](
    name = "BlockFilterCriteria",
    fields = List(
      InputField("addresses", OptionInputType(ListInputType(AddressType))),
      InputField("topics", OptionInputType(ListInputType(ListInputType(Bytes32Type))))
    )
  )

  val FilterCriteriaInputType: InputObjectType[Map[String, Any]] = InputObjectType[Map[String, Any]](
    name = "FilterCriteria",
    fields = List(
      InputField("fromBlock", OptionInputType(LongType)),
      InputField("toBlock", OptionInputType(LongType)),
      InputField("addresses", OptionInputType(ListInputType(AddressType))),
      InputField("topics", OptionInputType(ListInputType(ListInputType(Bytes32Type))))
    )
  )

  // Common arguments — explicit result types needed for Scala 3 FromInput derivation.
  private val BlockNumberArg: Argument[Option[Long]] = Argument("block", OptionInputType(LongType))
  private val NumberArg: Argument[Option[Long]] = Argument("number", OptionInputType(LongType))
  private val HashArg: Argument[Option[ByteString]] = Argument("hash", OptionInputType(Bytes32Type))
  private val AddressArg: Argument[ByteString] = Argument("address", AddressType)
  private val SlotArg: Argument[ByteString] = Argument("slot", Bytes32Type)
  private val IndexArg: Argument[Long] = Argument("index", LongType)
  private val FromArg: Argument[Option[Long]] = Argument("from", OptionInputType(LongType))
  private val ToArg: Argument[Option[Long]] = Argument("to", OptionInputType(LongType))
  private val CallDataArg: Argument[Map[String, Any]] = Argument("data", CallDataInputType)
  private val BlockFilterArg: Argument[Map[String, Any]] = Argument("filter", BlockFilterCriteriaInputType)
  private val FilterArg: Argument[Map[String, Any]] = Argument("filter", FilterCriteriaInputType)
  private val TxHashArg: Argument[ByteString] = Argument("hash", Bytes32Type)
  private val RawDataArg: Argument[ByteString] = Argument("data", BytesType)

  /** A CallData input (EIP-1767) as [[TxArgs]], executed by the same message-call path as eth_call: go-ethereum's
    * GraphQL resolvers call `ethapi.DoCall` / `DoEstimateGas` with the same TransactionArgs. maxFeePerGas and
    * maxPriorityFeePerGas therefore price the call as geth does (min(maxFee, baseFee + tip)) instead of being folded
    * into gasPrice, and gasPrice together with either is refused, as geth's CallDefaults refuses it.
    */
  private def toTxArgs(m: Map[String, Any]): TxArgs =
    val toRaw = m.get("to").flatMap(asOption[ByteString])
    val data = m.get("data").flatMap(asOption[ByteString])
    // When the caller omits `to` AND provides no payload, treat the call as a zero-value
    // no-op transfer to the zero address — that's what geth returns for hive's
    // `pending.estimateGas(data: {})` test (expected 0x5208 = 21000, the plain-transfer
    // intrinsic gas cost). Only trigger contract-creation semantics when the caller
    // actually supplied initcode via `data`.
    val to =
      if toRaw.isEmpty && data.forall(_.isEmpty) then Some(Address(0))
      else toRaw.map(Address(_))
    TxArgs(
      from = m.get("from").flatMap(asOption[ByteString]).map(Address(_)),
      to = to,
      gas = m.get("gas").flatMap(asOption[Long]).map(g => GasAmount(BigInt(g))),
      gasPrice = m.get("gasPrice").flatMap(asOption[BigInt]).map(GasPrice(_)),
      maxFeePerGas = m.get("maxFeePerGas").flatMap(asOption[BigInt]),
      maxPriorityFeePerGas = m.get("maxPriorityFeePerGas").flatMap(asOption[BigInt]),
      value = m.get("value").flatMap(asOption[BigInt]),
      data = data
    )

  /** A `call` field's result from the message call and the estimate of the same message.
    *
    * A frame that failed (a revert, out of gas, any VM error) has `status` 0, as geth's `result.Failed()` sets it, with
    * the frame's output and the gas it used, as geth's `result.ReturnData` and `result.UsedGas`: a revert reason
    * reaches the client. One difference: geth's `UsedGas` is never below the calldata floor (EIP-7623 / EIP-7976) and
    * this is the gas execution took. A successful frame keeps the estimate of the same message as `gasUsed`, and the
    * gas the frame took when that estimate cannot be made (geth has no estimate here: its `UsedGas` is the frame's, and
    * it never answers 0 for a frame that ran). A refusal before the frame ran (a pre-check failure, a block that is not
    * there) is an error of the field, as `DoCall` returns it (B-670), and not a null.
    *
    * A pre-Homestead creation that cannot pay its code deposit is failed too, as go-ethereum's `ErrCodeStoreOutOfGas`
    * makes it there: status 0 with the frame's output and gas.
    */
  private def callResult(
      call: Either[JsonRpcError, StxLedger.CallOutcome],
      gas: Either[JsonRpcError, EthInfoService.EstimateGasResponse]
  ): Option[GCallResult] =
    (call.map(o => (o.txResult, o.txResult.vmError.isDefined || o.codeDepositShortfall)), gas) match
      case (Left(error), _)                 => throw GraphQLUserError(error.message)
      case (Right((r, true)), _)            => Some(GCallResult(r.vmReturnData, r.gasUsed.toLong, 0L))
      case (Right((r, false)), Right(resp)) => Some(GCallResult(r.vmReturnData, resp.gas.toLong, 1L))
      case (Right((r, false)), Left(_))     => Some(GCallResult(r.vmReturnData, r.gasUsed.toLong, 1L))

  // cast: dynamic GraphQL argument map returns Any; callers supply the expected type A
  private def asOption[A](v: Any): Option[A] = v match
    case null    => None
    case None    => None
    case Some(x) => Some(x.asInstanceOf[A])
    case other   => Some(other.asInstanceOf[A])

  // ---------------------------------------------------------------------------
  // CallResult / AccessTuple / Withdrawal
  // ---------------------------------------------------------------------------

  val CallResultType: ObjectType[GraphQLContext, GCallResult] = ObjectType(
    "CallResult",
    fields[GraphQLContext, GCallResult](
      Field("data", BytesType, resolve = _.value.data),
      Field("gasUsed", LongType, resolve = _.value.gasUsed),
      Field("status", LongType, resolve = _.value.status)
    )
  )

  val AccessTupleType: ObjectType[GraphQLContext, AccessListItem] = ObjectType(
    "AccessTuple",
    fields[GraphQLContext, AccessListItem](
      Field("address", AddressType, resolve = _.value.address.bytes),
      Field(
        "storageKeys",
        ListType(Bytes32Type),
        resolve = _.value.storageKeys.map { n =>
          // Left-pad BigInt key to 32 bytes.
          val bytes = com.chipprbots.ethereum.utils.ByteUtils.bigIntToUnsignedByteArray(n.value)
          val padded =
            if bytes.length >= 32 then bytes.takeRight(32)
            else Array.fill[Byte](32 - bytes.length)(0) ++ bytes
          ByteString(padded)
        }
      )
    )
  )

  val WithdrawalType: ObjectType[GraphQLContext, Withdrawal] = ObjectType(
    "Withdrawal",
    fields[GraphQLContext, Withdrawal](
      Field("index", LongType, resolve = _.value.index.toLong),
      Field("validator", LongType, resolve = _.value.validatorIndex.toLong),
      Field("address", AddressType, resolve = _.value.address.bytes),
      Field("amount", BigIntType, resolve = _.value.amount)
    )
  )

  val SyncStateType: ObjectType[GraphQLContext, GSyncState] = ObjectType(
    "SyncState",
    fields[GraphQLContext, GSyncState](
      Field("startingBlock", LongType, resolve = _.value.startingBlock),
      Field("currentBlock", LongType, resolve = _.value.currentBlock),
      Field("highestBlock", LongType, resolve = _.value.highestBlock)
    )
  )

  // ---------------------------------------------------------------------------
  // Account
  // ---------------------------------------------------------------------------

  lazy val AccountType: ObjectType[GraphQLContext, GAccount] = ObjectType(
    "Account",
    () =>
      fields[GraphQLContext, GAccount](
        Field("address", AddressType, resolve = _.value.address),
        Field(
          "balance",
          BigIntType,
          resolve = c => resolveAccount(c.ctx, c.value).map(_.balance.toBigInt).getOrElse(BigInt(0))
        ),
        Field(
          "transactionCount",
          LongType,
          resolve = c =>
            if c.value.pending then
              // go-ethereum graphql.go Account.TransactionCount: the pool nonce (GetPoolNonce) under pending
              c.ctx.ethTxService
                .poolNonceAtHead(Address(c.value.address))
                .flatMap {
                  case Right(nonce) => cats.effect.IO.pure(nonce.toLong)
                  case Left(error)  => cats.effect.IO.raiseError(GraphQLUserError(error.message))
                }
                .unsafeToFuture()
            else
              Future.successful(
                resolveAccount(c.ctx, c.value)
                  .map(_.nonce.toBigInt.toLong)
                  .getOrElse(0L)
              )
        ),
        Field(
          "code",
          BytesType,
          resolve = c =>
            if c.value.pending then
              // the code the pending block's build deployed is in its world and nowhere else (B-230)
              val (_, world) = pendingBlockOf(c.ctx)
              try world.getCode(Address(c.value.address))
              catch case _: StaleStateViewException => throw pendingGone(c.ctx, world)
            else
              stateRead {
                worldStateAt(c.ctx, c.value.blockNumber)
                  .map(_.getCode(Address(c.value.address)))
                  .getOrElse(ByteString.empty)
              }
        ),
        Field(
          "storage",
          Bytes32Type,
          arguments = List(SlotArg),
          resolve = c =>
            val slotBytes = c.arg(SlotArg)
            val slotBigInt = BigInt(1, slotBytes.toArray[Byte])
            stateRead(resolveAccountIn(c.ctx, c.value) match
              case Some((state, acct)) =>
                val v = c.ctx.blockchain.getAccountStorageAt(
                  state,
                  Address(c.value.address),
                  acct.storageRoot.value,
                  slotBigInt,
                  c.ctx.blockchainConfig.ethCompatibleStorage
                )
                // EIP-1767: Bytes32 — pad to 32 bytes.
                val arr = v.toArray[Byte]
                val padded =
                  if arr.length >= 32 then arr.takeRight(32)
                  else Array.fill[Byte](32 - arr.length)(0) ++ arr
                ByteString(padded)
              case None =>
                ByteString(new Array[Byte](32))
            )
        )
      )
  )

  private def resolveAccount(
      ctx: GraphQLContext,
      account: GAccount
  ): Option[com.chipprbots.ethereum.domain.Account] =
    stateRead(resolveAccountIn(ctx, account).map(_._2))

  /** The pending block `Pending.account` reads, with its world: the block and state `eth_getBalance` and the other
    * state methods read at `pending` (B-624), go-ethereum's `StateAndHeaderByNumberOrHash` under the pending block
    * number. An error of the field when there is none ("pending state is not available"), as go-ethereum's resolvers
    * answer, and never the head's state, which would give an account of the block before it.
    */
  private def pendingBlockOf(ctx: GraphQLContext): (BlockHeader, InMemoryWorldStateProxy) =
    ctx.ethBlocksService.resolveHeader(BlockParam.Pending) match
      case Right(ResolvedHeader(header, Some(world))) => (header, world)
      case Right(_)    => throw GraphQLUserError(ResolveBlock.PendingNotAvailable.message)
      case Left(error) => throw GraphQLUserError(error.message)

  /** The account of `account` in its block's state, with that state: the block `account` names, or the pending block's,
    * in its own world, which holds nodes its build wrote and no store has (B-646).
    */
  private def resolveAccountIn(
      ctx: GraphQLContext,
      account: GAccount
  ): Option[(MptStorage, com.chipprbots.ethereum.domain.Account)] =
    if account.pending then
      val (header, world) = pendingBlockOf(ctx)
      // read through the view the build was made on, which may have gone stale: that is "pending state is not
      // available", for the account and for the storage read from the same state (B-659)
      val state = new PendingReads(world.stateStorage, ctx, world)
      ctx.blockchainReader
        .accountIn(state, header, Address(account.address))
        .map(found => (state, found))
    else resolveAccountIn(ctx, account.address, account.blockNumber)

  /** What a field is answered when the state of the pending block it reads has gone stale: an error of the field,
    * "pending state is not available", as go-ethereum's resolvers answer a node with no pending state; and the source
    * lets the block go, so that the next field is given another or none (B-659). It is no state that moved, which
    * [[stateRead]] would ask for again on the same stale world.
    */
  private def pendingGone(ctx: GraphQLContext, world: InMemoryWorldStateProxy): GraphQLUserError =
    ctx.ethBlocksService.pendingSource.discard(world)
    GraphQLUserError(ResolveBlock.PendingNotAvailable.message)

  /** The state storage of the pending block's world, for a field that reads through it: a view gone stale ends the read
    * with [[pendingGone]].
    */
  final private class PendingReads(
      protected val underlying: MptStorage,
      ctx: GraphQLContext,
      world: InMemoryWorldStateProxy
  ) extends MptStorageDecorator:
    override protected def decorate(scoped: MptStorage): MptStorage = new PendingReads(scoped, ctx, world)
    override protected def read(hash: Array[Byte], path: NibblePath | Null): MptNode =
      try super.read(hash, path)
      catch case _: StaleStateViewException => throw pendingGone(ctx, world)

  /** A field's read of a block's state: in one scope of reads (the state of a block behind the head is handed out in no
    * other way), run again on a fresh state when the state moved under it, and, when it cannot be read, an error of the
    * field in the words a JSON-RPC caller is told. Everything that reads through the state is done inside it.
    */
  /** A field that executes on a block's state through a service (`call`, `estimateGas`): run again from the start when
    * the state moved under it, and, when the state cannot be read, an error of the field in the words a JSON-RPC caller
    * is told. Never the value a field gives for an error of the call itself: a gas estimate of 0 for a state that was
    * not read would be a wrong answer.
    */
  private def executing[A](run: IO[Either[JsonRpcError, A]]): IO[Either[JsonRpcError, A]] =
    StateRead.request(run).flatMap {
      // `Pending.call` with no pending block is an error of the field too: go-ethereum's `DoCall` returns it (B-646),
      // and a field that answers null for it, as it does for a refused message, would tell a caller nothing
      case Left(error) if StateRead.isStateError(error) || error == ResolveBlock.PendingNotAvailable =>
        IO.raiseError(GraphQLUserError(error.message))
      case answered => IO.pure(answered)
    }

  private def stateRead[A](read: => A): A =
    try StateRead.attempting(read).fold(error => throw GraphQLUserError(error.message), identity)
    catch
      // A node of the trie that is not in the store (JSON-RPC answers it as `NodeNotFound`): an error of the field, never
      // "no account", which would report a zero balance, a zero nonce and an empty storage for an account that has them.
      case missing: MissingNodeException =>
        throw GraphQLUserError(s"missing trie node ${Hex.toHexString(missing.hash.toArray)}")

  /** The account at `address` in the state of the canonical block `blockNumber`, with that state: its storage is read
    * from the state the account was read from. `None` when there is no such block or no such account.
    */
  private def resolveAccountIn(
      ctx: GraphQLContext,
      address: ByteString,
      blockNumber: BigInt
  ): Option[(MptStorage, com.chipprbots.ethereum.domain.Account)] =
    // A state that is not held, a node that is missing, or a state that moved under the read is NOT caught here:
    // answering it with no account would report a zero balance for an account that has one. It surfaces, through
    // [[stateRead]], as an error of the field, as it does for `code`.
    // the canonical block at that height, as geth resolves a number: none above the best block, where a block imported
    // and not yet the head may be stored by its number (B-210)
    for
      hash <- ctx.blockchainReader.getHashByBlockNumber(ctx.blockchainReader.getBestBranch, blockNumber)
      header <- ctx.blockchainReader.getBlockHeaderByHash(hash)
      state = ctx.blockchainReader.stateAt(header)
      account <- ctx.blockchainReader.accountIn(state, header, Address(address))
    yield (state, account)

  // ---------------------------------------------------------------------------
  // Log
  // ---------------------------------------------------------------------------

  lazy val LogType: ObjectType[GraphQLContext, GLog] = ObjectType(
    "Log",
    () =>
      fields[GraphQLContext, GLog](
        Field("index", LongType, resolve = _.value.logIndex.toLong),
        Field(
          "account",
          AccountType,
          arguments = List(BlockNumberArg),
          resolve = c =>
            val blockNum = c.arg(BlockNumberArg) match
              case Some(n) => BigInt(n)
              case None =>
                c.value.parent.blockInfo
                  .map(_.block.header.number.value)
                  .getOrElse(c.ctx.blockchainReader.getBestBlockNumber)
            GAccount(c.value.log.loggerAddress.bytes, blockNum)
        ),
        Field("topics", ListType(Bytes32Type), resolve = _.value.log.logTopics),
        Field("data", BytesType, resolve = _.value.log.data),
        Field("transaction", TransactionType, resolve = _.value.parent)
      )
  )

  // ---------------------------------------------------------------------------
  // Transaction
  // ---------------------------------------------------------------------------

  lazy val TransactionType: ObjectType[GraphQLContext, GTransaction] = ObjectType(
    "Transaction",
    () =>
      fields[GraphQLContext, GTransaction](
        Field("hash", Bytes32Type, resolve = _.value.stx.hash.value),
        Field("nonce", LongType, resolve = _.value.stx.tx.nonce.toLong),
        Field("index", OptionType(LongType), resolve = _.value.blockInfo.map(_.txIndex.toLong)),
        Field(
          "from",
          AccountType,
          arguments = List(BlockNumberArg),
          resolve = c =>
            val blockNum = c.arg(BlockNumberArg) match
              case Some(n) => BigInt(n)
              case None =>
                c.value.blockInfo.map(_.block.header.number.value).getOrElse(c.ctx.blockchainReader.getBestBlockNumber)
            val sender = SignedTransaction.getSender(c.value.stx)(using c.ctx.blockchainConfig).getOrElse(Address(0))
            GAccount(sender.bytes, blockNum)
        ),
        Field(
          "to",
          OptionType(AccountType),
          arguments = List(BlockNumberArg),
          resolve = c =>
            c.value.stx.tx.receivingAddress.map { addr =>
              val blockNum = c.arg(BlockNumberArg) match
                case Some(n) => BigInt(n)
                case None =>
                  c.value.blockInfo
                    .map(_.block.header.number.value)
                    .getOrElse(c.ctx.blockchainReader.getBestBlockNumber)
              GAccount(addr.bytes, blockNum)
            }
        ),
        Field("value", BigIntType, resolve = _.value.stx.tx.value),
        // geth: a mined fee-market tx reports what it paid, min(feeCap, baseFee + tip); a pending one its fee cap.
        Field(
          "gasPrice",
          BigIntType,
          resolve = c => paidGasPrice(c.value.stx.tx, c.value.blockInfo.map(_.block.header), c.ctx.blockchainConfig)
        ),
        Field("maxFeePerGas", OptionType(BigIntType), resolve = c => txMaxFeePerGas(c.value.stx.tx)),
        Field("maxPriorityFeePerGas", OptionType(BigIntType), resolve = c => txMaxPriorityFeePerGas(c.value.stx.tx)),
        Field("maxFeePerBlobGas", OptionType(BigIntType), resolve = c => txMaxFeePerBlobGas(c.value.stx.tx)),
        Field(
          "effectiveTip",
          OptionType(BigIntType),
          resolve = c => c.value.blockInfo.map(bi => effectiveTip(c.value.stx.tx, bi.block.header.baseFee))
        ),
        Field("gas", LongType, resolve = _.value.stx.tx.gasLimit.toLong),
        Field("inputData", BytesType, resolve = _.value.stx.tx.payload),
        Field("block", OptionType(BlockType), resolve = c => c.value.blockInfo.map(bi => buildGBlock(c.ctx, bi.block))),
        Field(
          "status",
          OptionType(LongType),
          resolve = c => receiptBundle(c.ctx, c.value).flatMap(rb => txStatus(rb.receipt))
        ),
        Field(
          "gasUsed",
          OptionType(LongType),
          resolve = c => receiptBundle(c.ctx, c.value).map(_.gasUsedByTx.toLong)
        ),
        Field(
          "cumulativeGasUsed",
          OptionType(LongType),
          resolve = c => receiptBundle(c.ctx, c.value).map(_.cumulativeGasUsed.toLong)
        ),
        Field(
          "effectiveGasPrice",
          OptionType(BigIntType),
          resolve = c =>
            c.value.blockInfo.map(bi => paidGasPrice(c.value.stx.tx, Some(bi.block.header), c.ctx.blockchainConfig))
        ),
        Field(
          "blobGasUsed",
          OptionType(LongType),
          // geth reads both blob fields from the receipt: null for a non-blob or not yet mined transaction.
          resolve = c =>
            c.value.stx.tx match
              case bt: BlobTransaction if receiptBundle(c.ctx, c.value).isDefined =>
                Some((BigInt(bt.blobVersionedHashes.size) * BlobGasUtils.GAS_PER_BLOB).toLong)
              case _ => None
        ),
        Field(
          "blobGasPrice",
          OptionType(BigIntType),
          resolve = c =>
            c.value.stx.tx match
              case _: BlobTransaction =>
                for
                  rb <- receiptBundle(c.ctx, c.value)
                  ebg <- rb.block.header.excessBlobGas
                yield BlobGasUtils.getBlobGasPrice(ebg, rb.block.header.unixTimestamp, c.ctx.blockchainConfig)
              case _ => None
        ),
        Field(
          "createdContract",
          OptionType(AccountType),
          arguments = List(BlockNumberArg),
          // go-ethereum reads the receipt first (`getReceipt`, graphql.go:527-531): a mined transaction whose receipts
          // are not held is an error here too, though the address is worked out from the sender and the nonce (B-674)
          resolve = c =>
            receiptBundle(c.ctx, c.value).flatMap { rb =>
              if c.value.stx.tx.isContractInit then
                SignedTransaction.getSender(c.value.stx)(using c.ctx.blockchainConfig).map { sender =>
                  val createdAddress = createContractAddress(sender, c.value.stx.tx.nonce)
                  val blockNum = c.arg(BlockNumberArg).map(BigInt(_)).getOrElse(rb.block.header.number.value)
                  GAccount(createdAddress.bytes, blockNum)
                }
              else None
            }
        ),
        Field(
          "logs",
          OptionType(ListType(LogType)),
          resolve = c =>
            receiptBundle(c.ctx, c.value).map { rb =>
              rb.receipt.logs.zipWithIndex.map { case (log, i) =>
                GLog(c.value, rb.baseLogIndex + i, log)
              }
            }
        ),
        // A frame transaction (EIP-8141) has no ECDSA signature: r, s and v read 0, keeping the non-null schema.
        Field("r", BigIntType, resolve = _.value.stx.ecdsaSignature.fold(BigInt(0))(_.r)),
        Field("s", BigIntType, resolve = _.value.stx.ecdsaSignature.fold(BigInt(0))(_.s)),
        Field("v", BigIntType, resolve = _.value.stx.ecdsaSignature.fold(BigInt(0))(_.v)),
        Field("yParity", OptionType(BigIntType), resolve = c => txYParity(c.value.stx)),
        Field("type", OptionType(LongType), resolve = c => Some(txType(c.value.stx.tx))),
        // geth builds the list from tx.AccessList(), which is empty (not null) for a legacy transaction.
        Field(
          "accessList",
          OptionType(ListType(AccessTupleType)),
          resolve = c => Some(txAccessList(c.value.stx.tx).getOrElse(Nil))
        ),
        Field("raw", BytesType, resolve = c => rlpEncodeTransaction(c.value.stx)),
        Field(
          "rawReceipt",
          BytesType,
          resolve =
            c => receiptBundle(c.ctx, c.value).map(rb => rlpEncodeReceipt(rb.receipt)).getOrElse(ByteString.empty)
        ),
        Field(
          "blobVersionedHashes",
          OptionType(ListType(Bytes32Type)),
          resolve = c => txBlobVersionedHashes(c.value.stx.tx)
        )
      )
  )

  // ---------------------------------------------------------------------------
  // Block
  // ---------------------------------------------------------------------------

  lazy val BlockType: ObjectType[GraphQLContext, GBlock] = ObjectType(
    "Block",
    () =>
      fields[GraphQLContext, GBlock](
        Field("number", LongType, resolve = _.value.number.toLong),
        Field("hash", Bytes32Type, resolve = _.value.hash),
        Field(
          "parent",
          OptionType(BlockType),
          resolve =
            c => c.ctx.blockchainReader.getBlockByHash(c.value.header.parentHash).map(b => buildGBlock(c.ctx, b))
        ),
        Field("nonce", BytesType, resolve = _.value.header.nonce),
        Field("transactionsRoot", Bytes32Type, resolve = _.value.header.transactionsRoot.value),
        Field(
          "transactionCount",
          OptionType(LongType),
          resolve = c => Some(c.value.block.body.transactionList.size.toLong)
        ),
        Field("stateRoot", Bytes32Type, resolve = _.value.header.stateRoot.value),
        Field("receiptsRoot", Bytes32Type, resolve = _.value.header.receiptsRoot.value),
        Field(
          "miner",
          AccountType,
          arguments = List(BlockNumberArg),
          resolve =
            c => GAccount(c.value.header.beneficiary, c.arg(BlockNumberArg).map(BigInt(_)).getOrElse(c.value.number))
        ),
        Field("extraData", BytesType, resolve = _.value.header.extraData),
        Field("gasLimit", LongType, resolve = _.value.header.gasLimit.toLong),
        Field("gasUsed", LongType, resolve = _.value.header.gasUsed.toLong),
        Field("baseFeePerGas", OptionType(BigIntType), resolve = _.value.header.baseFee),
        Field(
          "nextBaseFeePerGas",
          OptionType(BigIntType),
          resolve = c =>
            c.value.header.baseFee.map { _ =>
              // Best-effort: fetch next block's baseFee if known; otherwise use current.
              c.ctx.blockchainReader
                .getBlockHeaderByNumber(c.value.number + 1)
                .flatMap(_.baseFee)
                .orElse(c.value.header.baseFee)
                .get
            }
        ),
        Field("timestamp", LongType, resolve = _.value.header.unixTimestamp.toLong),
        Field("logsBloom", BytesType, resolve = _.value.header.logsBloom.value),
        Field("mixHash", Bytes32Type, resolve = _.value.header.mixHash.value),
        Field("difficulty", BigIntType, resolve = _.value.header.difficulty.value),
        Field(
          "totalDifficulty",
          BigIntType,
          resolve = c => c.value.totalDifficulty.getOrElse(c.value.header.difficulty.value)
        ),
        Field(
          "ommerCount",
          OptionType(LongType),
          resolve = c => Some(c.value.block.body.uncleNodesList.size.toLong)
        ),
        Field(
          "ommers",
          OptionType(ListType(OptionType(BlockType))),
          resolve = c =>
            Some(c.value.block.body.uncleNodesList.map { uncleHeader =>
              // Uncle blocks don't have a body stored; wrap the header in a Block with an empty body.
              val emptyBody = com.chipprbots.ethereum.domain.BlockBody.empty
              Some(GBlock(Block(uncleHeader, emptyBody), None))
            })
        ),
        Field(
          "ommerAt",
          OptionType(BlockType),
          arguments = List(IndexArg),
          resolve = c =>
            val idx = c.arg(IndexArg).toInt
            val uncles = c.value.block.body.uncleNodesList
            if idx >= 0 && idx < uncles.size then
              val emptyBody = com.chipprbots.ethereum.domain.BlockBody.empty
              Some(GBlock(Block(uncles(idx), emptyBody), None))
            else None
        ),
        Field("ommerHash", Bytes32Type, resolve = _.value.header.ommersHash.value),
        Field(
          "transactions",
          OptionType(ListType(TransactionType)),
          resolve = c =>
            Some(c.value.block.body.transactionList.zipWithIndex.map { case (stx, i) =>
              GTransaction(stx, Some(GTxBlockInfo(c.value.block, i)))
            })
        ),
        Field(
          "transactionAt",
          OptionType(TransactionType),
          arguments = List(IndexArg),
          resolve = c =>
            val idx = c.arg(IndexArg).toInt
            val txs = c.value.block.body.transactionList
            if idx >= 0 && idx < txs.size then Some(GTransaction(txs(idx), Some(GTxBlockInfo(c.value.block, idx))))
            else None
        ),
        Field(
          "logs",
          ListType(LogType),
          arguments = List(BlockFilterArg),
          resolve = c =>
            val filter = c.arg(BlockFilterArg)
            val addresses: Seq[ByteString] =
              filter.get("addresses").flatMap(asOption[Vector[ByteString]]).getOrElse(Vector.empty)
            val topics: Seq[Seq[ByteString]] =
              filter
                .get("topics")
                .flatMap(asOption[Vector[Vector[ByteString]]])
                .getOrElse(Vector.empty)
                .map(_.toSeq)
            val txs = c.value.block.body.transactionList
            // A block with transactions and no stored receipts is not held whole: an error, not an empty list (spec 018
            // C9 d7, conduit C5). With no transactions there is nothing to read (an uncle is built with an empty body).
            val receipts =
              if txs.isEmpty then Seq.empty
              else
                c.ctx.blockchainReader
                  .getReceiptsByHash(BlockHash(c.value.hash))
                  .getOrElse(throw GraphQLDataFetchingError.blockBodyNotFound("block/logs"))
            val out = scala.collection.mutable.ArrayBuffer.empty[GLog]
            var baseLogIndex = 0
            receipts.zipWithIndex.foreach { case (r, txIdx) =>
              val stxOpt = txs.lift(txIdx)
              r.logs.zipWithIndex.foreach { case (log, lIdx) =>
                if logMatches(log, addresses, topics) then
                  stxOpt.foreach { stx =>
                    out += GLog(
                      GTransaction(stx, Some(GTxBlockInfo(c.value.block, txIdx))),
                      baseLogIndex + lIdx,
                      log
                    )
                  }
              }
              baseLogIndex += r.logs.size
            }
            out.toSeq
        ),
        Field(
          "account",
          AccountType,
          arguments = List(AddressArg),
          resolve = c => GAccount(c.arg(AddressArg), c.value.number)
        ),
        Field(
          "call",
          OptionType(CallResultType),
          arguments = List(CallDataArg),
          resolve = c =>
            val callTx = toTxArgs(c.arg(CallDataArg))
            val req = EthInfoService.CallRequest(callTx, BlockParam.WithNumber(c.value.number))
            val io = executing(c.ctx.ethInfoService.callOutcome(req))
            val estGasIo = executing(c.ctx.ethInfoService.estimateGas(req))
            val fut: Future[Option[GCallResult]] = (for
              callE <- io
              gasE <- estGasIo
            yield callResult(callE, gasE)).unsafeToFuture()
            fut
        ),
        Field(
          "estimateGas",
          LongType,
          arguments = List(CallDataArg),
          resolve = c =>
            val callTx = toTxArgs(c.arg(CallDataArg))
            val req = EthInfoService.CallRequest(callTx, BlockParam.WithNumber(c.value.number))
            estimatedGas(c.ctx.ethInfoService.estimateGas(req)).unsafeToFuture()
        ),
        Field("rawHeader", BytesType, resolve = c => rlpEncodeHeader(c.value.header)),
        Field("raw", BytesType, resolve = c => rlpEncodeBlock(c.value.block)),
        Field("withdrawalsRoot", OptionType(Bytes32Type), resolve = _.value.header.withdrawalsRoot),
        Field(
          "withdrawals",
          OptionType(ListType(WithdrawalType)),
          resolve = c => c.value.block.body.withdrawals
        ),
        Field("blobGasUsed", OptionType(LongType), resolve = _.value.header.blobGasUsed.map(_.toLong)),
        Field("excessBlobGas", OptionType(LongType), resolve = _.value.header.excessBlobGas.map(_.toLong)),
        // Amsterdam (EIP-7843 / EIP-7928), named as geth's graphql schema: null on pre-Amsterdam headers.
        Field("slotNumber", OptionType(LongType), resolve = _.value.header.slotNumber.map(_.toLong)),
        Field("blockAccessListHash", OptionType(Bytes32Type), resolve = _.value.header.blockAccessListHash)
      )
  )

  // ---------------------------------------------------------------------------
  // Pending
  // ---------------------------------------------------------------------------

  lazy val PendingType: ObjectType[GraphQLContext, GPending.type] = ObjectType(
    "Pending",
    () =>
      fields[GraphQLContext, GPending.type](
        // go-ethereum's `Pending.TransactionCount` and `Pending.Transactions` read the pool, not the pending block, and
        // return its error: see `poolTransactions` (B-668), which also says where this node's list differs from
        // go-ethereum's (B-689)
        Field(
          "transactionCount",
          LongType,
          resolve = c => poolTransactions(c.ctx).map(_.size.toLong).unsafeToFuture()
        ),
        Field(
          "transactions",
          OptionType(ListType(TransactionType)),
          resolve = c =>
            poolTransactions(c.ctx)
              .map(txs => Option(txs.map(p => GTransaction(p.stx.tx, None))))
              .unsafeToFuture()
        ),
        Field(
          "account",
          AccountType,
          arguments = List(AddressArg),
          // read from the pending block's state, as go-ethereum's `Pending.Account` does
          // (`StateAndHeaderByNumberOrHash` under the pending block number): `balance`, `code` and `storage` are those
          // of the pending state, or an error when there is none. `transactionCount` is the pool's nonce, and needs no
          // pending block. The block number is the head's, and is not read: a pending account reads the pending state
          // (B-646).
          resolve = c => GAccount(c.arg(AddressArg), c.ctx.blockchainReader.getBestBlockNumber, pending = true)
        ),
        Field(
          "call",
          OptionType(CallResultType),
          arguments = List(CallDataArg),
          resolve = c =>
            val callTx = toTxArgs(c.arg(CallDataArg))
            val req = EthInfoService.CallRequest(callTx, BlockParam.Pending)
            val fut = (for
              callE <- executing(c.ctx.ethInfoService.callOutcome(req))
              gasE <- executing(c.ctx.ethInfoService.estimateGas(req))
            yield callResult(callE, gasE)).unsafeToFuture()
            fut
        ),
        Field(
          "estimateGas",
          LongType,
          arguments = List(CallDataArg),
          resolve = c =>
            val callTx = toTxArgs(c.arg(CallDataArg))
            // go-ethereum's `Pending.EstimateGas` (core-geth's too) estimates on the LATEST block, not the pending one:
            // `DoEstimateGas(.., latestBlockNr, ..)` (B-646). So it answers when there is no pending block, where
            // `call` and `account` answer an error, and it was a silent 0 here when the source had none.
            val req = EthInfoService.CallRequest(callTx, BlockParam.Latest)
            estimatedGas(c.ctx.ethInfoService.estimateGas(req)).unsafeToFuture()
        )
      )
  )

  // ---------------------------------------------------------------------------
  // Top-level Query
  // ---------------------------------------------------------------------------

  val QueryType: ObjectType[GraphQLContext, Unit] = ObjectType(
    "Query",
    fields[GraphQLContext, Unit](
      Field(
        "block",
        OptionType(BlockType),
        arguments = List(NumberArg, HashArg),
        resolve = c =>
          val reader = c.ctx.blockchainReader
          (c.arg(NumberArg), c.arg(HashArg)) match
            case (Some(_), Some(_)) =>
              // Hive test 18 (wrongParams): both `number` and `hash` provided — Invalid params.
              throw GraphQLDataFetchingError.invalidParams("block")
            case (Some(n), None) =>
              val bn = BigInt(n)
              // spec 018 C9 d7 (Cd-C10): cutoff first, 4444 below the history cutoff
              if bn >= 0 && bn < reader.historyRange.current.cutoff then
                throw GraphQLDataFetchingError.prunedHistory("block")
              // Prefer the canonical-branch path (checks the tip), but fall back to the raw
              // number→hash index so blocks stored beyond the best-block pointer (e.g. a
              // post-Cancun block in the hive graphql fixture, which we deliberately don't
              // advance the head into) remain queryable by number.
              val blockOpt = reader
                .getBlockByNumber(reader.getBestBranch, bn)
                .orElse {
                  for
                    header <- reader.getBlockHeaderByNumber(bn)
                    body <- reader.getBlockBodyByHash(header.hash)
                  yield Block(header, body)
                }
              blockOpt match
                case Some(b) => Some(buildGBlock(c.ctx, b))
                case None    =>
                  // Hive test 17: numeric block that doesn't exist yields "Block number N was not found".
                  throw GraphQLDataFetchingError.notFound("block", s"Block number $bn was not found")
            case (None, Some(h)) =>
              reader
                .getBlockHeaderByHash(BlockHash(h))
                .filter(_.number.value < reader.historyRange.current.cutoff)
                .foreach(_ => throw GraphQLDataFetchingError.prunedHistory("block"))
              reader.getBlockByHash(BlockHash(h)) match
                case Some(b) => Some(buildGBlock(c.ctx, b))
                case None =>
                  val hex = "0x" + h.toArray.map("%02x".format(_)).mkString
                  throw GraphQLDataFetchingError.notFound("block", s"Block hash $hex was not found")
            case (None, None) =>
              reader.getBestBlock.map(b => buildGBlock(c.ctx, b))
      ),
      Field(
        "blocks",
        ListType(BlockType),
        arguments = List(FromArg, ToArg),
        // go-ethereum's `Resolver.Blocks` (graphql.go:1348-1389): `from` is required, `to` is the head's number when
        // left out, and the blocks run from `from` to the first height that has none ("Blocks after must be
        // non-existent too, break", :1379-1382); a block in the middle is never skipped (B-673)
        resolve = c =>
          val reader = c.ctx.blockchainReader
          val from = c
            .arg(FromArg)
            .map(BigInt(_))
            .getOrElse(throw GraphQLUserError("from block number must be specified"))
          val to = c.arg(ToArg).map(BigInt(_)).getOrElse(reader.getBestBlockNumber)
          // Hive test 43 (byWrongRange): `to < from` is Invalid params, not an empty list.
          if to < from then throw GraphQLDataFetchingError.invalidParams("blocks")
          // spec 018 C9 d7: a range from below the history cutoff is refused whole, as eth_getLogs's
          if from < reader.historyRange.current.cutoff then throw GraphQLDataFetchingError.prunedHistory("blocks")
          val branch = reader.getBestBranch
          // one more than the limit is read, to tell a range that is too long from one that is just as long
          val found: List[Block] = Iterator
            .iterate(from)(_ + 1)
            .takeWhile(_ <= to)
            .map(number => blockAtHeight(c.ctx, branch, number))
            .takeWhile(_.isDefined)
            .flatten
            .take(MaxBlocksPerRange + 1)
            .toList
          // refused, never cut short: every block of the answer is read in full
          if found.size > MaxBlocksPerRange then throw GraphQLDataFetchingError.rangeTooLong("blocks")
          found.map(b => buildGBlock(c.ctx, b))
      ),
      Field("pending", PendingType, resolve = _ => GPending),
      Field(
        "transaction",
        OptionType(TransactionType),
        arguments = List(TxHashArg),
        resolve = c =>
          val hash = c.arg(TxHashArg)
          // go-ethereum's `Resolver.Transaction` answers nil for a transaction it does not have, and has no other
          // answer: a service that fails is an error of the field here, never "not found" (B-670)
          val fut: Future[Option[GTransaction]] = orRaise(
            c.ctx.ethTxService
              .getTransactionByHash(com.chipprbots.ethereum.jsonrpc.EthTxService.GetTransactionByHashRequest(hash))
          ).flatMap[Option[GTransaction]] { resp =>
            resp.txResponse match
              case None => cats.effect.IO.pure(None)
              case Some(tr) =>
                (tr.blockHash, tr.transactionIndex) match
                  case (Some(bh), Some(idx)) =>
                    cats.effect.IO.pure(
                      c.ctx.blockchainReader.getBlockByHash(BlockHash(bh)).flatMap { b =>
                        b.body.transactionList.lift(idx.toInt).map { stx =>
                          GTransaction(stx, Some(GTxBlockInfo(b, idx.toInt)))
                        }
                      }
                    )
                  case _ =>
                    // Pending tx — compose getRawTransactionByHash in IO before the edge
                    c.ctx.blockchainReader.getBestBlock match
                      case None => cats.effect.IO.pure(None)
                      case Some(_) =>
                        orRaise(
                          c.ctx.ethTxService
                            .getRawTransactionByHash(
                              com.chipprbots.ethereum.jsonrpc.EthTxService.GetTransactionByHashRequest(hash)
                            )
                        ).map(r => r.transactionResponse.map(stx => GTransaction(stx, None)))
          }.unsafeToFuture()
          fut
      ),
      Field(
        "logs",
        ListType(LogType),
        arguments = List(FilterArg),
        resolve = c =>
          val m = c.arg(FilterArg)
          val fromBlock = m.get("fromBlock").flatMap(asOption[Long]).map(BigInt(_))
          val toBlock = m.get("toBlock").flatMap(asOption[Long]).map(BigInt(_))
          val addrs: Seq[ByteString] =
            m.get("addresses").flatMap(asOption[Vector[ByteString]]).getOrElse(Vector.empty)
          val topics: Seq[Seq[ByteString]] =
            m.get("topics")
              .flatMap(asOption[Vector[Vector[ByteString]]])
              .getOrElse(Vector.empty)
              .map(_.toSeq)
          val reader = c.ctx.blockchainReader
          val best = reader.getBestBlockNumber
          val from = fromBlock.getOrElse(best)
          val to = toBlock.getOrElse(best)
          val out = scala.collection.mutable.ArrayBuffer.empty[GLog]
          // The range ends at the best block: above it there is no block yet, which is no hole.
          val last = to.min(best)
          // spec 018 C9 d7: checked up front, whatever the filter: below the cutoff 4444, a block of the range that is
          // not held -32000; never skipped and never an empty list
          HistoryGate
            .checkRange(reader.historyRange.current, from, last)
            .left
            .foreach {
              case e if e == JsonRpcError.PrunedHistory => throw GraphQLDataFetchingError.prunedHistory("logs")
              case _                                    => throw GraphQLDataFetchingError.blockBodyNotFound("logs")
            }
          // A range longer than MaxBlocksPerRange is refused, never cut short: every block's body and receipts are read
          // here. go-ethereum's words and code for a range over its limit (`--rpc.rangelimit`, eth/filters/filter.go).
          if last - from + 1 > MaxBlocksPerRange then throw GraphQLDataFetchingError.rangeTooLong("logs")
          if to >= from then
            val maxBlocks = (last - from + 1).max(0).toInt
            (0 until maxBlocks).foreach { i =>
              val block = reader
                .getBlockByNumber(reader.getBestBranch, from + i)
                .getOrElse(throw GraphQLDataFetchingError.blockBodyNotFound("logs"))
              val txs = block.body.transactionList
              val receipts =
                if txs.isEmpty then Seq.empty
                else
                  reader
                    .getReceiptsByHash(block.header.hash)
                    .getOrElse(throw GraphQLDataFetchingError.blockBodyNotFound("logs"))
              var baseLogIndex = 0
              receipts.zipWithIndex.foreach { case (r, txIdx) =>
                val stxOpt = txs.lift(txIdx)
                r.logs.zipWithIndex.foreach { case (log, lIdx) =>
                  if logMatches(log, addrs, topics) then
                    stxOpt.foreach { stx =>
                      out += GLog(
                        GTransaction(stx, Some(GTxBlockInfo(block, txIdx))),
                        baseLogIndex + lIdx,
                        log
                      )
                    }
                }
                baseLogIndex += r.logs.size
              }
            }
          out.toSeq
      ),
      Field(
        "gasPrice",
        BigIntType,
        // Shares EthTxService.suggestGasPrice() (GasPriceOracle) with eth_gasPrice (tip + baseFee, matches
        // go-ethereum's graphql.go Resolver.GasPrice). hive's graphql simulator fixture
        // 07_eth_gasPrice.json is a known-stale expectation predating that chain's EIP-1559
        // extension -- see .claude/agent-protocols/devp2p-hive-tool-interop-quirks.md before
        // "fixing" this to match it.
        // B-670: go-ethereum returns the error of `SuggestGasTipCap`; a gas price of 0 for a failed one is wrong
        resolve = c =>
          orRaise(
            c.ctx.ethTxService.getGetGasPrice(com.chipprbots.ethereum.jsonrpc.EthTxService.GetGasPriceRequest())
          ).map(_.price).unsafeToFuture()
      ),
      Field(
        "maxPriorityFeePerGas",
        BigIntType,
        // go-ethereum's `Resolver.MaxPriorityFeePerGas` returns the error of `SuggestGasTipCap` too (B-670)
        resolve = c =>
          orRaise(
            c.ctx.ethBlocksService
              .maxPriorityFeePerGas(com.chipprbots.ethereum.jsonrpc.EthBlocksService.MaxPriorityFeePerGasRequest())
          ).map(_.maxPriorityFeePerGas).unsafeToFuture()
      ),
      Field(
        "syncing",
        OptionType(SyncStateType),
        // go-ethereum's `Resolver.Syncing` has no error: null is "not syncing". Here a sync that has stopped is an
        // error of `eth_syncing` (B-319: neither syncing nor synced), and null would say the node is at the head
        // (B-670)
        resolve = c =>
          orRaise(
            c.ctx.ethInfoService.syncing(com.chipprbots.ethereum.jsonrpc.EthInfoService.SyncingRequest())
          ).map { resp =>
            resp.syncStatus.map(s => GSyncState(s.startingBlock.toLong, s.currentBlock.toLong, s.highestBlock.toLong))
          }.unsafeToFuture()
      ),
      Field(
        "chainID",
        BigIntType,
        // go-ethereum's `Resolver.ChainID` has no error path; none of ours answers one (B-670)
        resolve = c =>
          orRaise(
            c.ctx.ethInfoService.chainId(com.chipprbots.ethereum.jsonrpc.EthInfoService.ChainIdRequest())
          ).map(_.value).unsafeToFuture()
      )
    )
  )

  // ---------------------------------------------------------------------------
  // Top-level Mutation
  // ---------------------------------------------------------------------------

  val MutationType: ObjectType[GraphQLContext, Unit] = ObjectType(
    "Mutation",
    fields[GraphQLContext, Unit](
      Field(
        "sendRawTransaction",
        Bytes32Type,
        arguments = List(RawDataArg),
        resolve = c =>
          import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*

          val raw = c.arg(RawDataArg)
          // Parse and classify errors locally so hive sees the right errorCode / message: decode and
          // signature errors are Invalid params (-32602), a stale nonce is Nonce too low (-32001).
          // EthTxService then applies pool admission (TxAdmission.validateLocal, #1629 S0); any
          // refusal there is the error of the field, with its own words and code (B-670).
          val parsed = scala.util.Try(raw.toArray.toSignedTransactionWithSidecar).toOption
          parsed match
            case None =>
              throw GraphQLDataFetchingError.invalidParams("sendRawTransaction")
            case Some((stx, _)) =>
              val senderOpt = SignedTransaction.getSender(stx)(using c.ctx.blockchainConfig)
              if senderOpt.isEmpty then throw GraphQLDataFetchingError.invalidParams("sendRawTransaction")

              val sender = senderOpt.get
              val reader = c.ctx.blockchainReader
              val bestNum = reader.getBestBlockNumber
              // in a scope of reads (spec 018, B-238): the disk may have moved past the best block read above. The start
              // nonce is for an account that is not in the state; a state that cannot be read (a missing trie node, a
              // state not held) is an error of the field from stateRead, never the start nonce (B-442).
              val currentNonce =
                stateRead(
                  reader
                    .getBlockHeaderByNumber(bestNum)
                    .flatMap(head => reader.accountAt(head, sender))
                    .map(_.nonce.toBigInt)
                    .getOrElse(c.ctx.blockchainConfig.accountStartNonce.toBigInt)
                )

              if stx.tx.nonce < currentNonce then throw GraphQLDataFetchingError.nonceTooLow("sendRawTransaction")

              // Forward to the pool via the existing service. A failure path from EthTxService (e.g. EIP-3860
              // initcode-too-large, a pool refusal) is the error of the field, with its own words and code.
              // Then synchronise: the service sends `AddOrOverrideTransaction` via `tell`, so
              // the returned hash doesn't guarantee the tx is in the cache yet. hive runs
              // tests in parallel — `pending.transactions` queried by a concurrent test may
              // miss a just-submitted tx. Follow the `tell` with an `askFor` on the same
              // actor; Pekko processes messages in order, so the Get reply confirms the Add
              // has been committed.
              // Forward to the pool via the existing service, then synchronise. The service
              // sends `AddOrOverrideTransaction` via `tell`, so the returned hash alone
              // doesn't guarantee the tx is in the cache yet. hive runs tests in parallel —
              // `pending.transactions` from a concurrent test may miss a just-submitted tx.
              // Follow up with an `askFor` on the same actor; Pekko processes messages in
              // arrival order, so the Get reply confirms the Add has been committed.
              import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps.*
              import com.chipprbots.ethereum.transactions.PendingTransactionsManager
              given askTimeout: org.apache.pekko.util.Timeout =
                org.apache.pekko.util.Timeout(scala.concurrent.duration.DurationInt(5).seconds)
              given askScheduler: org.apache.pekko.actor.typed.Scheduler =
                c.ctx.ethTxService.scheduler

              val req = com.chipprbots.ethereum.jsonrpc.EthTxService.SendRawTransactionRequest(raw)
              val io = c.ctx.ethTxService
                .sendRawTransaction(req)
                .flatMap {
                  case Right(resp) =>
                    c.ctx.ethTxService.pendingTransactionsManager
                      .askForTyped[PendingTransactionsManager.PendingTransactionsResponse](
                        PendingTransactionsManager.GetPendingTransactionsReq(_)
                      )
                      .map(_ => resp.transactionHash)
                      .handleError(_ => resp.transactionHash)
                  // go-ethereum's `SendRawTransaction` returns the error of `SubmitTransaction` as it is: its words and
                  // its code, where this answered "Invalid params" whatever the pool had refused (B-670)
                  case Left(error) =>
                    cats.effect.IO.raiseError(GraphQLDataFetchingError.fromJsonRpc("sendRawTransaction", error))
                }
              io.unsafeToFuture()
      )
    )
  )

  // ---------------------------------------------------------------------------
  // Schema
  // ---------------------------------------------------------------------------

  val schema: Schema[GraphQLContext, Unit] = Schema(
    query = QueryType,
    mutation = Some(MutationType),
    additionalTypes = List(AccessTupleType, WithdrawalType, SyncStateType, CallResultType)
  )

/** User-facing error thrown from resolvers. Sangria renders these without the stack trace and exposes the message to
  * the GraphQL client.
  */
final case class GraphQLUserError(msg: String) extends Exception(msg) with sangria.execution.UserFacingError

/** DataFetchingException emitted in the geth-compatible format hive testcases expect.
  *
  * The constructed `message` matches graphql-java's format: `Exception while fetching data (/<path>) : <reason>`. The
  * `errorCode` and `errorMessage` optional fields map to `extensions.errorCode` / `extensions.errorMessage` per the
  * JSON-RPC error convention. See `src/test/resources/graphql-errors.md` for the expected shapes.
  */
final case class GraphQLDataFetchingError(
    fieldPath: String,
    reason: String,
    errorCode: Option[Int] = None,
    errorMessage: Option[String] = None
) extends Exception(s"Exception while fetching data (/$fieldPath) : $reason")
    with sangria.execution.UserFacingError:

  /** Convenience: the full "Exception while fetching data (...)" message. */
  def message: String = getMessage

object GraphQLDataFetchingError:

  /** JSON-RPC error codes that hive testcases expect to flow through `extensions.errorCode`. */
  object Codes:
    val InvalidParams: Int = -32602
    val NonceTooLow: Int = -32001

  /** "Invalid params" — EIP-1474 / JSON-RPC -32602. Used when the query mixes incompatible args (e.g. both `number` and
    * `hash` on `block`) or when a numeric arg is out of range.
    */
  def invalidParams(fieldPath: String): GraphQLDataFetchingError =
    GraphQLDataFetchingError(
      fieldPath,
      reason = "Invalid params",
      errorCode = Some(Codes.InvalidParams),
      errorMessage = Some("Invalid params")
    )

  /** Object not found — plain DataFetchingException (no `errorCode`). Hive's test 15 (byHashInvalid) expects exactly
    * this shape for unknown block hashes.
    */
  def notFound(fieldPath: String, reason: String): GraphQLDataFetchingError =
    GraphQLDataFetchingError(fieldPath, reason, errorCode = None, errorMessage = None)

  /** -32000 "block body not found" (spec 018 C9 d7): a `logs` range reaches a block whose body or receipts are not
    * held, as `eth_getLogs` answers it ([[com.chipprbots.ethereum.jsonrpc.JsonRpcError.BlockBodyNotFound]]).
    */
  def blockBodyNotFound(fieldPath: String): GraphQLDataFetchingError =
    val e = JsonRpcError.BlockBodyNotFound
    GraphQLDataFetchingError(fieldPath, e.message, errorCode = Some(e.code), errorMessage = Some(e.message))

  /** 4444 "pruned history unavailable" (spec 018 C9 d7, Cd-C10): a block, or a range starting, below the history
    * cutoff, as JSON-RPC answers it ([[com.chipprbots.ethereum.jsonrpc.JsonRpcError.PrunedHistory]]).
    */
  def prunedHistory(fieldPath: String): GraphQLDataFetchingError =
    val e = JsonRpcError.PrunedHistory
    GraphQLDataFetchingError(fieldPath, e.message, errorCode = Some(e.code), errorMessage = Some(e.message))

  /** -32602 "exceed maximum block range N": a root `logs` or `blocks` range longer than
    * [[GraphQLSchema.MaxBlocksPerRange]], in go-ethereum's words for its range limit (`invalidParamsErr("exceed maximum
    * block range %d")`). Refused, where the range used to be cut short unsaid.
    */
  def rangeTooLong(fieldPath: String): GraphQLDataFetchingError =
    val message = s"exceed maximum block range ${GraphQLSchema.MaxBlocksPerRange}"
    GraphQLDataFetchingError(fieldPath, message, errorCode = Some(Codes.InvalidParams), errorMessage = Some(message))

  /** A JSON-RPC error of a service as the error of a field, with its message and its code (B-670): for a resolver whose
    * go-ethereum counterpart returns the error of the call it makes (`sendRawTransaction`'s `SubmitTransaction`).
    */
  def fromJsonRpc(fieldPath: String, error: JsonRpcError): GraphQLDataFetchingError =
    GraphQLDataFetchingError(fieldPath, error.message, errorCode = Some(error.code), errorMessage = Some(error.message))

  /** "Nonce too low" — EIP-1474 -32001. Used by `sendRawTransaction` when the account nonce has already been consumed.
    */
  def nonceTooLow(fieldPath: String): GraphQLDataFetchingError =
    GraphQLDataFetchingError(
      fieldPath,
      reason = "Nonce too low",
      errorCode = Some(Codes.NonceTooLow),
      errorMessage = Some("Nonce too low")
    )
