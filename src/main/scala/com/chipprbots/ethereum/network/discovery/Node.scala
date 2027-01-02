package com.chipprbots.ethereum.network.discovery

import java.net.*
import java.util.Base64

import org.apache.pekko.util.ByteString

import scala.util.Failure
import scala.util.Success
import scala.util.Try

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.network
import com.chipprbots.ethereum.network.discovery.codecs.RLPCodecs
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.utils.Logger

case class Node(id: ByteString, addr: InetAddress, tcpPort: Int, udpPort: Int):

  lazy val udpSocketAddress = new InetSocketAddress(addr, udpPort)
  lazy val tcpSocketAddress = new InetSocketAddress(addr, tcpPort)

  def toUri: URI =
    val host = network.getHostName(addr)
    new URI(s"enode://${Hex.toHexString(id.toArray[Byte])}@$host:$tcpPort?discport=$udpPort")

object Node:

  // If there is no udp port specified or it is malformed use tcp as default
  private def getUdpPort(uri: URI, default: Int): Int =
    Option(uri.getQuery).fold(default) { query =>
      Try {
        val params = query.split("=")
        if params(0) == "discport" then params(1).toInt
        else default
      } match
        case Success(udpPort) => udpPort
        case Failure(_)       => default
    }

  def fromUri(uri: URI): Node =
    val nodeId = ByteString(Hex.decode(uri.getUserInfo))
    val address = InetAddress.getByName(uri.getHost)
    val tcpPort = uri.getPort
    Node(nodeId, address, tcpPort, getUdpPort(uri, tcpPort))

object NodeParser extends Logger:
  val NodeScheme = "enode"
  val NodeIdSize = 64

  type Error = String

  private def validateTcpAddress(uri: URI): Either[Error, URI] =
    val hostOpt = Option(uri.getHost)
    val port = uri.getPort

    hostOpt match
      case None =>
        Left(s"No defined host for uri $uri")

      case Some(_) if port == -1 =>
        Left(s"No defined port for uri $uri")

      case Some(host) =>
        // Docker Compose service DNS entries can race container startup. For static nodes like
        // enode://...@coregeth:30304, allow a short retry window so we don't permanently drop
        // the node during initial boot.
        def resolveWithRetry(attemptsLeft: Int): Either[Error, Unit] =
          Try(InetAddress.getByName(host)) match
            case Success(_) => Right(())
            case Failure(_: UnknownHostException) if attemptsLeft > 0 =>
              Thread.sleep(100L)
              resolveWithRetry(attemptsLeft - 1)
            case Failure(t) =>
              Left(s"Error resolving host '$host' for uri $uri: ${t.getMessage}")

        resolveWithRetry(attemptsLeft = 20).map(_ => uri)

  private def validateScheme(uri: URI): Either[Error, URI] =
    val scheme = Option(uri.getScheme).toRight(s"No defined scheme for uri $uri")

    scheme.flatMap { scheme =>
      Either.cond(uri.getScheme == NodeScheme, uri, s"Invalid node scheme $scheme, it should be $NodeScheme")
    }

  private def validateNodeId(uri: URI): Either[Error, URI] =
    val nodeId = Try(ByteString(Hex.decode(uri.getUserInfo))) match
      case Success(id) => Right(id)
      case Failure(_)  => Left(s"Malformed nodeId for URI ${uri.toString}")

    nodeId.flatMap(nodeId =>
      Either.cond(nodeId.size == NodeIdSize, uri, s"Invalid node scheme $nodeId size, it should be $NodeScheme")
    )

  private def validateUri(uriString: String): Either[Error, URI] =
    Try(new URI(uriString)) match
      case Success(nUri) => Right(nUri)
      case Failure(_)    => Left(s"Malformed URI for node $uriString")

  private def validateNodeUri(node: String): Either[Set[Error], URI] =
    import com.chipprbots.ethereum.utils.ValidationUtils.*

    val uri = validateUri(node)
    uri match
      case Left(error) => Left(Set(error))
      case Right(nUri) =>
        val valScheme = validateScheme(nUri)
        val valNodeId = validateNodeId(nUri)
        val valTcpAddress = validateTcpAddress(nUri)
        combineValidations(nUri, valScheme, valNodeId, valTcpAddress)

  /** Parse a node string, for it to be valid it should have the format: "enode://[128 char (64bytes) hex string]@[IPv4
    * address | '['IPv6 address']' ]:[port]"
    *
    * @param node
    *   to be parsed
    * @return
    *   the parsed node, or the errors detected during parsing
    */
  def parseNode(node: String): Either[Set[Error], Node] =
    validateNodeUri(node).map(uri => Node.fromUri(uri))

  /** Parses a set of nodes, logging the invalid ones and returning the valid ones
    *
    * @param unParsedNodes,
    *   nodes to be parsed
    * @return
    *   set of parsed and valid nodes
    */
  def parseNodes(unParsedNodes: Set[String]): Set[Node] = unParsedNodes.foldLeft[Set[Node]](Set.empty) {
    case (parsedNodes, nodeString) =>
      val maybeNode = NodeParser.parseNode(nodeString)
      maybeNode match
        case Right(node) => parsedNodes + node
        case Left(errors) =>
          log.warn(s"Unable to parse node: $nodeString due to: $errors")
          parsedNodes
  }

  /** Whether this names a node by its signed record (EIP-778) and not as `enode://`. */
  def isRecord(node: String): Boolean = node.startsWith(Eip1459.EnrPrefix)

  /** Parse a bootstrap node, written as `enode://` or as `enr:`. A record must be signed by its key and have an IP
    * address with a UDP port; its TCP port is optional.
    */
  def parseBootstrapNode(node: String): Either[Set[Error], BootstrapNode] =
    if isRecord(node) then parseRecord(node).left.map(Set(_))
    else parseNode(node).flatMap(BootstrapNode.fromNode(_).left.map(Set(_)))

  private def parseRecord(text: String): Either[Error, BootstrapNode] =
    val body = text.stripPrefix(Eip1459.EnrPrefix)
    for
      _ <- Either.cond(body.length <= Eip1459.MaxEnrTextLength, (), "a record has at most 300 bytes")
      _ <- Eip1459.verifyEnr(text)
      record <- Try(rlp.decode(Base64.getUrlDecoder.decode(body))(using RLPCodecs.enrRLPCodec)).toEither.left
        .map(e => s"the record does not parse: ${e.getMessage}")
      node <- BootstrapNode.fromCheckedRecord(record)
    yield node

  /** Parses bootstrap nodes. Those that cannot be used are named in the log and left out. */
  def parseBootstrapNodes(nodes: Set[String]): Set[BootstrapNode] = nodes.flatMap { node =>
    parseBootstrapNode(node) match
      case Right(parsed) => Some(parsed)
      case Left(errors) =>
        log.warn(s"Unable to use bootstrap node: $node due to: ${errors.mkString("; ")}")
        None
  }

  /** The nodes among these that discv5 can start from. The others are named in the log. They may still be dialled:
    * `discport=0` is how an `enode://` says that a node takes no part in discovery.
    */
  def toBootstrapNodes(nodes: Set[Node]): Set[BootstrapNode] = nodes.flatMap { node =>
    BootstrapNode.fromNode(node) match
      case Right(bootstrapNode) => Some(bootstrapNode)
      case Left(reason) =>
        log.info(s"Not starting discv5 from node: ${node.toUri} due to: $reason. Discv4 may still use it.")
        None
  }
