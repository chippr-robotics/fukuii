package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.ConcurrentLinkedQueue

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.Http
import org.apache.pekko.http.scaladsl.server.Directives.as
import org.apache.pekko.http.scaladsl.server.Directives.complete
import org.apache.pekko.http.scaladsl.server.Directives.entity
import org.apache.pekko.http.scaladsl.server.Directives.post

import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** An HTTP endpoint that records what is posted to it: a `mining.notify-urls` entry of a node under test, as
  * `WorkNotifierSpec` makes one. The bodies are core-geth's work arrays,
  * `["0xSealhash","0xSeed","0xTarget","0xNumber"]`.
  */
final class NotifyEndpoint private (binding: Http.ServerBinding, val received: ConcurrentLinkedQueue[String]):

  def url: String = s"http://127.0.0.1:${binding.localAddress.getPort}"

  /** How many works have been posted to it. */
  def posts: Int = received.size()

  /** The bodies posted, the first first. */
  def bodies: List[String] = received.asScala.toList

  def stop(): Unit =
    val _ = Await.result(binding.unbind(), 5.seconds)

object NotifyEndpoint:

  def start()(using system: ActorSystem): NotifyEndpoint =
    val received = new ConcurrentLinkedQueue[String]()
    val route = post {
      entity(as[String]) { body =>
        received.add(body)
        complete("ok")
      }
    }
    val binding = Await.result(Http().newServerAt("127.0.0.1", 0).bind(route), 5.seconds)
    new NotifyEndpoint(binding, received)
