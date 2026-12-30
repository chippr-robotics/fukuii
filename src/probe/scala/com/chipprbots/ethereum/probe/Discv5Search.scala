package com.chipprbots.ethereum.probe

import java.security.SecureRandom
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.ExitCode
import cats.effect.IO
import cats.effect.IOApp
import cats.effect.Resource
import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import com.chipprbots.scalanet.discovery.ethereum.RejectReason
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueFactory
import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.db.storage.KnownNodesStorage
import com.chipprbots.ethereum.network.discovery.DiscoveryConfig
import com.chipprbots.ethereum.network.discovery.DiscoveryServiceBuilder
import com.chipprbots.ethereum.network.discovery.DiscoveryStatus
import com.chipprbots.ethereum.network.discovery.ForkIdTag
import com.chipprbots.ethereum.network.discovery.PeerDiscoveryManager
import com.chipprbots.ethereum.network.discovery.PeerDiscoveryManager.*
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.NodeStatus
import com.chipprbots.ethereum.utils.ServerStatus

/** fukuii's search for peers over discv5 alone, wired as in the node but without the rest of it, for
  * `scripts/discv5-interop/run.py`. It is a node of Ethereum mainnet at the genesis block.
  *
  * Arguments: address to bind, port, bootstrap node, an empty directory. Prints a line `@@ candidate=ID other-chain=N`
  * for each node it would dial, where N counts the nodes of other chains it found so far, and one without a candidate
  * when there is none for a while. Ends with its input.
  */
object Discv5Search extends IOApp:

  private object Builder extends DiscoveryServiceBuilder

  private val MainnetGenesis =
    ByteString(Hex.decode("d4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3"))

  override def run(args: List[String]): IO[ExitCode] = args match
    case List(host, port, bootnode, datadir) =>
      val status = DiscoveryStatus()
      manager(config(host, port.toInt, bootnode, datadir), status)
        .use(system => IO.race(candidates(system, status).foreverM, untilInputEnds))
        .as(ExitCode.Success)
    case _ => IO.consoleForIO.errorln("usage: HOST PORT BOOTNODE DATADIR").as(ExitCode(2))

  private def config(host: String, port: Int, bootnode: String, datadir: String): DiscoveryConfig =
    val settings = ConfigFactory
      .parseString("""network.discovery {
        discovery-enabled = true, discv4-enabled = false, discv5-enabled = true, reuse-known-nodes = false
      }""")
      .withValue("datadir", ConfigValueFactory.fromAnyRef(datadir))
      .withFallback(Config.config)
    DiscoveryConfig(settings, Set(bootnode), useBootstrapNodes = true)
      .copy(host = Some(host), interface = host, port = port)

  private def manager(config: DiscoveryConfig, status: DiscoveryStatus): Resource[IO, ActorSystem[Command]] =
    given IORuntime = runtime
    val holder = new AtomicReference(
      NodeStatus(crypto.generateKeyPair(new SecureRandom), ServerStatus.NotListening, ServerStatus.NotListening)
    )
    val chain = new ForkIdTag(
      () => MainnetGenesis,
      () => 0L,
      Config.blockchains.blockchains("eth"),
      () => BigInt(0),
      () => 0L
    )
    // Not used, as reuse-known-nodes is off.
    val storage = null.asInstanceOf[KnownNodesStorage]
    val service =
      Builder.discoveryServiceResource(config, config.port, holder, storage, forkIdTag = Some(chain), status = status)
    val behavior =
      PeerDiscoveryManager(ByteString(holder.get.nodeId), config, storage, service, status = status)
    Resource
      .make(IO(ActorSystem(behavior, "search"))) { system =>
        IO(system.terminate()) >> IO.fromFuture(IO(system.whenTerminated)).void
      }
      .evalTap(system => IO(system ! Start))

  /** Ask for a node to dial, as the peer manager does, and print it. */
  private def candidates(system: ActorSystem[Command], status: DiscoveryStatus): IO[Unit] =
    given ActorSystem[Command] = system
    // As the peer manager has it: longer than the request waits for a node, which would be lost otherwise.
    given Timeout = 15.seconds
    def otherChain = s"other-chain=${status.v5Nodes.rejected(RejectReason.ForkId)}"
    IO.fromFuture(IO(system.ask[RandomNodeInfo](GetRandomNodeInfoReq(_)))).attempt.flatMap {
      case Right(info) =>
        val id = Hex.toHexString(info.node.id.toArray)
        IO.println(s"@@ candidate=$id $otherChain")
      // There is none yet.
      case Left(_: TimeoutException) => IO.println(s"@@ $otherChain")
      case Left(other)               => IO.raiseError(other)
    }

  /** On a thread of its own, as reading the input cannot be interrupted and must not hold up the end of the program. */
  private def untilInputEnds: IO[Unit] = IO.async { done =>
    IO {
      val reader = new Thread(
        () =>
          while scala.io.StdIn.readLine() != null do ()
          done(Right(()))
        ,
        "input"
      )
      reader.setDaemon(true)
      reader.start()
      Some(IO.unit)
    }
  }
