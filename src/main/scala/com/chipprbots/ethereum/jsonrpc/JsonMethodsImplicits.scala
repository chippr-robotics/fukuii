package com.chipprbots.ethereum.jsonrpc

import java.time.Duration

import org.apache.pekko.util.ByteString

import scala.util.Try

import org.bouncycastle.util.encoders.Hex
import org.json4s.Formats
import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.jsonrpc.JsonRpcError.InvalidParams
import com.chipprbots.ethereum.jsonrpc.NetService.*
import com.chipprbots.ethereum.jsonrpc.PersonalService.*
import com.chipprbots.ethereum.jsonrpc.Web3Service.ClientVersionRequest
import com.chipprbots.ethereum.jsonrpc.Web3Service.ClientVersionResponse
import com.chipprbots.ethereum.jsonrpc.Web3Service.Sha3Request
import com.chipprbots.ethereum.jsonrpc.Web3Service.Sha3Response
import com.chipprbots.ethereum.jsonrpc.serialization.HexQuantityGuard
import com.chipprbots.ethereum.jsonrpc.serialization.JsonEncoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodCodec
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder.NoParamsMethodDecoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers
import com.chipprbots.ethereum.utils.BigIntExtensionMethods.*
import com.chipprbots.ethereum.utils.ByteUtils

trait JsonMethodsImplicits:
  implicit val formats: Formats = JsonSerializers.formats

  def encodeAsHex(input: ByteString): JString =
    JString(s"0x${Hex.toHexString(input.toArray[Byte])}")

  def encodeAsHex(input: Byte): JString =
    JString(s"0x${Hex.toHexString(Array(input))}")

  def encodeAsHex(input: BigInt): JString =
    JString(s"0x${input.toString(16)}")

  def decode(s: String): Array[Byte] =
    val stripped = s.replaceFirst("^0x", "")
    val normalized = if stripped.length % 2 == 1 then "0" + stripped else stripped
    Hex.decode(normalized)

  protected def extractAddress(input: String): Either[JsonRpcError, Address] =
    Try(Address(input)).toEither.left.map(_ => InvalidAddress)

  protected def extractDurationQuantity(input: JValue): Either[JsonRpcError, Duration] =
    // personal_unlockAccount's duration parameter is a plain decimal integer per
    // Parity/web3j convention, not a hex-encoded JSON-RPC QUANTITY. Accept
    // decimal JString (what the test and most clients send) as well as JInt.
    // Reserve the standard extractQuantity hex path for 0x-prefixed strings
    // only, so callers passing an actual hex duration still work.
    val quantity: Either[JsonRpcError, BigInt] = input match
      case JInt(n)                                                => Right(n)
      case JString(s) if s.startsWith("0x") || s.startsWith("0X") => extractQuantity(input)
      case JString(s) =>
        Try(BigInt(s)).toEither.left.map(_ => InvalidParams("Invalid method parameters"))
      case _ => Left(InvalidParams("Invalid method parameters"))
    quantity.flatMap(getDuration)

  private def getDuration(value: BigInt): Either[JsonRpcError, Duration] =
    Either.cond(
      value.isValidInt,
      Duration.ofSeconds(value.toInt),
      InvalidParams("Duration should be an number of seconds, less than 2^31 - 1")
    )

  protected def extractAddress(input: JString): Either[JsonRpcError, Address] =
    extractAddress(input.s)

  protected def extractBytes(input: String): Either[JsonRpcError, ByteString] =
    if !input.startsWith("0x") && !input.startsWith("0X") && input.nonEmpty then
      Left(InvalidParams(s"invalid argument: hex string without 0x prefix"))
    else Try(ByteString(decode(input))).toEither.left.map(_ => InvalidParams())

  protected def extractBytes(input: JString): Either[JsonRpcError, ByteString] =
    extractBytes(input.s)

  /** `input` as exactly `size` bytes. The refusal says the length found and does not repeat `input`, which is the
    * caller's and of any length (B-1212).
    */
  protected def extractBytes(input: String, size: Int): Either[JsonRpcError, ByteString] =
    extractBytes(input).flatMap { bytes =>
      if bytes.length == size then Right(bytes)
      else Left(InvalidParams(s"Invalid value, expected $size bytes, got ${bytes.length}"))
    }

  protected def extractHash(input: String): Either[JsonRpcError, ByteString] =
    extractBytes(input, 32)

  protected def extractQuantity(input: JValue): Either[JsonRpcError, BigInt] =
    input match
      case JInt(n) =>
        Right(n)

      case JString(s) if (s.startsWith("0x") || s.startsWith("0X")) && !HexQuantityGuard.withinBits(s) =>
        Left(InvalidParams(HexQuantityGuard.Message))

      case JString(s) if s.startsWith("0x") || s.startsWith("0X") =>
        Try(ByteUtils.bytesToBigInt(decode(s))).toEither.left.map(_ => InvalidParams())

      case JString(s) =>
        Left(InvalidParams(s"invalid argument: hex string without 0x prefix"))

      case _ =>
        Left(InvalidParams("could not extract quantity"))

  protected def optionalQuantity(input: JValue): Either[JsonRpcError, Option[BigInt]] =
    input match
      case JNothing => Right(None)
      case o        => extractQuantity(o).map(Some(_))

  protected def extractTx(input: Map[String, JValue]): Either[JsonRpcError, TransactionRequest] =
    def optionalQuantity(name: String): Either[JsonRpcError, Option[BigInt]] = input.get(name) match
      case Some(v) => extractQuantity(v).map(Some(_))
      case None    => Right(None)

    for
      from <- input.get("from") match
        case Some(JString(s)) if s.nonEmpty => extractAddress(s)
        case Some(_)                        => Left(InvalidAddress)
        case _                              => Left(InvalidParams("TX 'from' is required"))

      to <- input.get("to") match
        case Some(JString(s)) if s.nonEmpty => extractAddress(s).map(Option.apply)
        case Some(JString(_))               => extractAddress("0x0").map(Option.apply)
        case Some(_)                        => Left(InvalidAddress)
        case None                           => Right(None)

      value <- optionalQuantity("value")

      gas <- optionalQuantity("gas")

      gasPrice <- optionalQuantity("gasPrice")

      nonce <- optionalQuantity("nonce")

      data <- input.get("data") match
        case Some(JString(s)) => extractBytes(s).map(Some(_))
        case Some(_)          => Left(InvalidParams())
        case None             => Right(None)
    yield TransactionRequest(from, to, value, gas, gasPrice, nonce, data)

  protected def extractBlockParam(input: JValue): Either[JsonRpcError, BlockParam] =
    input match
      case JString("earliest")  => Right(BlockParam.Earliest)
      case JString("latest")    => Right(BlockParam.Latest)
      case JString("pending")   => Right(BlockParam.Pending)
      case JString("safe")      => Right(BlockParam.Safe)
      case JString("finalized") => Right(BlockParam.Finalized)
      // 32-byte hex string (0x + 64 hex chars) = block hash, not a number
      case JString(s) if s.startsWith("0x") && s.length == 66 =>
        extractBytes(JString(s))
          .map(hash => BlockParam.WithHash(hash))
          .left
          .map(_ => JsonRpcError.InvalidParams(s"Invalid default block param: $input"))
      case JObject(fields) =>
        // EIP-1898 object forms: {"blockNumber": "0x.."|tag} or {"blockHash": "0x.."[, "requireCanonical": bool]}
        val hashOpt = fields.collectFirst { case ("blockHash", v) => v }
        val numOpt = fields.collectFirst { case ("blockNumber", v) => v }
        (numOpt, hashOpt) match
          case (Some(_), Some(_)) =>
            Left(JsonRpcError.InvalidParams("cannot specify both BlockHash and BlockNumber, choose one or the other"))
          case (Some(num), None) =>
            num match
              // a number object must carry a block number or tag, never a 32-byte hash
              case JString(s) if s.startsWith("0x") && s.length == 66 =>
                Left(JsonRpcError.InvalidParams(s"Invalid default block param: $input"))
              case JString(_) | JInt(_) => extractBlockParam(num)
              case _                    => Left(JsonRpcError.InvalidParams(s"Invalid default block param: $input"))
          case (None, Some(JString(hash))) =>
            val requireCanonical = fields.collectFirst { case ("requireCanonical", v) => v } match
              case None | Some(JNull) => Right(false)
              case Some(JBool(b))     => Right(b)
              case Some(_)            => Left(JsonRpcError.InvalidParams("Invalid requireCanonical"))
            requireCanonical.flatMap { canonical =>
              extractBytes(JString(hash))
                .map(h => BlockParam.WithHash(h, canonical))
                .left
                .map(_ => JsonRpcError.InvalidParams(s"Invalid block hash"))
            }
          case _ =>
            Left(JsonRpcError.InvalidParams(s"Invalid default block param: $input"))
      case other =>
        extractQuantity(other)
          .map(BlockParam.WithNumber.apply)
          .left
          .map(_ => JsonRpcError.InvalidParams(s"Invalid default block param: $other"))

  def toEitherOpt[A, B](opt: Option[Either[A, B]]): Either[A, Option[B]] =
    opt.map(_.map(Some.apply)).getOrElse(Right(None))

  /** Params of a method taking one `TransactionArgs` (eth_sendTransaction, eth_signTransaction, eth_fillTransaction),
    * with go-ethereum's positional-argument errors (rpc/json.go parsePositionalArguments) and S1's strict decoder.
    */
  protected def txArgsParam(params: Option[JArray]): Either[JsonRpcError, TxArgs] =
    params.map(_.arr).getOrElse(Nil) match
      case Nil        => Left(InvalidParams("missing value for required argument 0"))
      case obj :: Nil => TxArgsJson.decodeForSend(obj, 0)
      case _          => Left(InvalidParams("too many arguments, want at most 1"))

  /** Params of a method taking `TransactionArgs` and a passphrase (personal_sendTransaction, personal_signTransaction).
    */
  protected def txArgsAndPassphraseParams(params: Option[JArray]): Either[JsonRpcError, (TxArgs, String)] =
    params.map(_.arr).getOrElse(Nil) match
      case Nil                               => Left(InvalidParams("missing value for required argument 0"))
      case _ :: Nil                          => Left(InvalidParams("missing value for required argument 1"))
      case obj :: JString(passphrase) :: Nil => TxArgsJson.decodeForSend(obj, 0).map(_ -> passphrase)
      case _ :: _ :: Nil =>
        Left(InvalidParams("invalid argument 1: json: cannot unmarshal non-string into Go value of type string"))
      case _ => Left(InvalidParams("too many arguments, want at most 2"))

object JsonMethodsImplicits extends JsonMethodsImplicits:

  given web3_sha3: (JsonMethodDecoder[Sha3Request] & JsonEncoder[Sha3Response]) =
    new JsonMethodDecoder[Sha3Request] with JsonEncoder[Sha3Response]:
      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, Sha3Request] =
        params match
          case Some(JArray((input: JString) :: Nil)) => extractBytes(input).map(Sha3Request.apply)
          case _                                     => Left(InvalidParams())

      override def encodeJson(t: Sha3Response): JValue = encodeAsHex(t.data)

  given web3_clientVersion: (NoParamsMethodDecoder[ClientVersionRequest] & JsonEncoder[ClientVersionResponse]) =
    new NoParamsMethodDecoder(ClientVersionRequest()) with JsonEncoder[ClientVersionResponse]:
      override def encodeJson(t: ClientVersionResponse): JValue = t.value

  given net_version: (NoParamsMethodDecoder[VersionRequest] & JsonEncoder[VersionResponse]) =
    new NoParamsMethodDecoder(VersionRequest()) with JsonEncoder[VersionResponse]:
      override def encodeJson(t: VersionResponse): JValue = t.value

  given net_listening: (NoParamsMethodDecoder[ListeningRequest] & JsonEncoder[ListeningResponse]) =
    new NoParamsMethodDecoder(ListeningRequest()) with JsonEncoder[ListeningResponse]:
      override def encodeJson(t: ListeningResponse): JValue = t.value

  given net_peerCount: (NoParamsMethodDecoder[PeerCountRequest] & JsonEncoder[PeerCountResponse]) =
    new NoParamsMethodDecoder(PeerCountRequest()) with JsonEncoder[PeerCountResponse]:
      override def encodeJson(t: PeerCountResponse): JValue = encodeAsHex(t.value)

  given net_nodeInfo: (NoParamsMethodDecoder[NodeInfoRequest] & JsonEncoder[NodeInfoResponse]) =
    new NoParamsMethodDecoder(NodeInfoRequest()) with JsonEncoder[NodeInfoResponse]:
      override def encodeJson(t: NodeInfoResponse): JValue =
        JObject(
          "id" -> JString(t.id),
          "enode" -> t.enode.map(JString.apply).getOrElse(JNull),
          "listenAddr" -> t.listenAddr.map(JString.apply).getOrElse(JNull),
          "listening" -> JBool(t.listening)
        )

  // Enhanced peer management codecs
  given net_listPeers: (NoParamsMethodDecoder[ListPeersRequest] & JsonEncoder[ListPeersResponse]) =
    new NoParamsMethodDecoder(ListPeersRequest()) with JsonEncoder[ListPeersResponse]:
      override def encodeJson(t: ListPeersResponse): JValue =
        JArray(t.peers.map { peerInfo =>
          JObject(
            "id" -> JString(peerInfo.id),
            "remoteAddress" -> JString(peerInfo.remoteAddress),
            "nodeId" -> (peerInfo.nodeId match
              case Some(nodeId) => JString(nodeId)
              case None         => JNull
            ),
            "incomingConnection" -> JBool(peerInfo.incomingConnection),
            "status" -> JString(peerInfo.status)
          )
        })

  given net_disconnectPeer: (JsonMethodDecoder[DisconnectPeerRequest] & JsonEncoder[DisconnectPeerResponse]) =
    new JsonMethodDecoder[DisconnectPeerRequest] with JsonEncoder[DisconnectPeerResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, DisconnectPeerRequest] =
        params match
          case Some(JArray(JString(peerId) :: _)) =>
            Right(DisconnectPeerRequest(peerId))
          case _ =>
            Left(InvalidParams())

      def encodeJson(t: DisconnectPeerResponse): JValue =
        JBool(t.success)

  given net_connectToPeer: (JsonMethodDecoder[ConnectToPeerRequest] & JsonEncoder[ConnectToPeerResponse]) =
    new JsonMethodDecoder[ConnectToPeerRequest] with JsonEncoder[ConnectToPeerResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, ConnectToPeerRequest] =
        params match
          case Some(JArray(JString(uri) :: _)) =>
            Right(ConnectToPeerRequest(uri))
          case _ =>
            Left(InvalidParams())

      def encodeJson(t: ConnectToPeerResponse): JValue =
        JBool(t.success)

  // Blacklist management codecs
  given net_listBlacklistedPeers
      : (NoParamsMethodDecoder[ListBlacklistedPeersRequest] & JsonEncoder[ListBlacklistedPeersResponse]) =
    new NoParamsMethodDecoder(ListBlacklistedPeersRequest()) with JsonEncoder[ListBlacklistedPeersResponse]:
      override def encodeJson(t: ListBlacklistedPeersResponse): JValue =
        JArray(t.blacklistedPeers.map { entry =>
          JObject(
            "id" -> JString(entry.id),
            "reason" -> JString(entry.reason),
            "addedAt" -> JInt(entry.addedAt)
          )
        })

  given net_addToBlacklist: (JsonMethodDecoder[AddToBlacklistRequest] & JsonEncoder[AddToBlacklistResponse]) =
    new JsonMethodDecoder[AddToBlacklistRequest] with JsonEncoder[AddToBlacklistResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, AddToBlacklistRequest] =
        params match
          case Some(JArray(JString(address) :: JInt(duration) :: JString(reason) :: _)) =>
            Right(AddToBlacklistRequest(address, Some(duration.toLong), reason))
          case Some(JArray(JString(address) :: JNull :: JString(reason) :: _)) =>
            Right(AddToBlacklistRequest(address, None, reason))
          case _ =>
            Left(InvalidParams())

      def encodeJson(t: AddToBlacklistResponse): JValue =
        JBool(t.added)

  given net_removeFromBlacklist
      : (JsonMethodDecoder[RemoveFromBlacklistRequest] & JsonEncoder[RemoveFromBlacklistResponse]) =
    new JsonMethodDecoder[RemoveFromBlacklistRequest] with JsonEncoder[RemoveFromBlacklistResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, RemoveFromBlacklistRequest] =
        params match
          case Some(JArray(JString(address) :: _)) =>
            Right(RemoveFromBlacklistRequest(address))
          case _ =>
            Left(InvalidParams())

      def encodeJson(t: RemoveFromBlacklistResponse): JValue =
        JBool(t.removed)

  given personal_importRawKey: (JsonMethodDecoder[ImportRawKeyRequest] & JsonEncoder[ImportRawKeyResponse]) =
    new JsonMethodDecoder[ImportRawKeyRequest] with JsonEncoder[ImportRawKeyResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, ImportRawKeyRequest] =
        params match
          case Some(JArray(JString(key) :: JString(passphrase) :: _)) =>
            // personal_importRawKey accepts the private key as plain hex per
            // Parity / web3j / geth convention (the `0x` prefix is optional,
            // unlike general JSON-RPC DATA values). `decode` itself strips the
            // prefix if present, so this wrapper just bypasses the
            // "requires 0x" guard in extractBytes.
            Try(ByteString(decode(key))).toEither.left
              .map(_ => InvalidParams())
              .map(ImportRawKeyRequest(_, passphrase))
          case _ =>
            Left(InvalidParams())

      def encodeJson(t: ImportRawKeyResponse): JValue =
        JString(t.address.toString)

  given personal_newAccount: (JsonMethodDecoder[NewAccountRequest] & JsonEncoder[NewAccountResponse]) =
    new JsonMethodDecoder[NewAccountRequest] with JsonEncoder[NewAccountResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, NewAccountRequest] =
        params match
          case Some(JArray(JString(passphrase) :: _)) =>
            Right(NewAccountRequest(passphrase))
          case _ =>
            Left(InvalidParams())

      def encodeJson(t: NewAccountResponse): JValue =
        JString(t.address.toString)

  given personal_listAccounts: (NoParamsMethodDecoder[ListAccountsRequest] & JsonEncoder[ListAccountsResponse]) =
    new NoParamsMethodDecoder(
      ListAccountsRequest()
    ) with JsonEncoder[ListAccountsResponse]:
      def encodeJson(t: ListAccountsResponse): JValue =
        JArray(t.addresses.map(a => JString(a.toString)))

  given personal_sendTransaction
      : JsonMethodCodec[SendTransactionWithPassphraseRequest, SendTransactionWithPassphraseResponse] =
    new JsonMethodCodec[SendTransactionWithPassphraseRequest, SendTransactionWithPassphraseResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, SendTransactionWithPassphraseRequest] =
        txArgsAndPassphraseParams(params).map(SendTransactionWithPassphraseRequest.apply.tupled)

      def encodeJson(t: SendTransactionWithPassphraseResponse): JValue =
        encodeAsHex(t.txHash)

  given personal_signTransaction: JsonMethodCodec[SignTransactionRequest, SignTransactionResponse] =
    new JsonMethodCodec[SignTransactionRequest, SignTransactionResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, SignTransactionRequest] =
        txArgsAndPassphraseParams(params).map((args, passphrase) => SignTransactionRequest(args, Some(passphrase)))

      def encodeJson(t: SignTransactionResponse): JValue = SignTransactionResult.encode(t.result)

  given personal_sign: JsonMethodCodec[SignRequest, SignResponse] =
    new JsonMethodCodec[SignRequest, SignResponse]:
      override def encodeJson(t: SignResponse): JValue =
        import t.signature.*
        encodeAsHex(ByteString(r.toUnsignedByteArray ++ s.toUnsignedByteArray ++ v.toUnsignedByteArray))

      override def decodeJson(params: Option[JArray]): Either[JsonRpcError, SignRequest] =
        params match
          case Some(JArray(JString(message) :: JString(addr) :: JString(passphase) :: _)) =>
            for
              message <- extractBytes(message)
              address <- extractAddress(addr)
            yield SignRequest(message, address, Some(passphase))
          case _ =>
            Left(InvalidParams())

  given personal_ecRecover: JsonMethodCodec[EcRecoverRequest, EcRecoverResponse] =
    new JsonMethodCodec[EcRecoverRequest, EcRecoverResponse]:

      def decodeJson(params: Option[JArray]): Either[JsonRpcError, EcRecoverRequest] =
        params match
          case Some(JArray(JString(message) :: JString(signature) :: _)) =>
            val decoded = for
              msg <- extractBytes(message)
              sig <- extractBytes(signature, ECDSASignature.EncodedLength)
            yield (msg, sig)

            decoded.flatMap { case (msg, sig) =>
              val r = sig.take(ECDSASignature.RLength)
              val s = sig.drop(ECDSASignature.RLength).take(ECDSASignature.SLength)
              val v = sig.last

              if ECDSASignature.allowedPointSigns.contains(v) then Right(EcRecoverRequest(msg, ECDSASignature(r, s, v)))
              else Left(InvalidParams("invalid point sign v, allowed values are 27 and 28"))
            }
          case _ =>
            Left(InvalidParams())

      def encodeJson(t: EcRecoverResponse): JValue =
        encodeAsHex(t.address.bytes)

  given personal_unlockAccount: JsonMethodCodec[UnlockAccountRequest, UnlockAccountResponse] =
    new JsonMethodCodec[UnlockAccountRequest, UnlockAccountResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, UnlockAccountRequest] =
        params match
          case Some(JArray(JString(addr) :: JString(passphrase) :: JNull :: _)) =>
            extractAddress(addr).map(UnlockAccountRequest(_, passphrase, None))
          case Some(JArray(JString(addr) :: JString(passphrase) :: duration :: _)) =>
            for
              addr <- extractAddress(addr)
              duration <- extractDurationQuantity(duration)
            yield UnlockAccountRequest(addr, passphrase, Some(duration))
          case Some(JArray(JString(addr) :: JString(passphrase) :: _)) =>
            extractAddress(addr).map(UnlockAccountRequest(_, passphrase, None))
          case _ =>
            Left(InvalidParams())

      def encodeJson(t: UnlockAccountResponse): JValue =
        JBool(t.result)

  given personal_lockAccount: JsonMethodCodec[LockAccountRequest, LockAccountResponse] =
    new JsonMethodCodec[LockAccountRequest, LockAccountResponse]:
      def decodeJson(params: Option[JArray]): Either[JsonRpcError, LockAccountRequest] =
        params match
          case Some(JArray(JString(addr) :: _)) =>
            extractAddress(addr).map(LockAccountRequest.apply)
          case _ =>
            Left(InvalidParams())

      def encodeJson(t: LockAccountResponse): JValue =
        JBool(t.result)
