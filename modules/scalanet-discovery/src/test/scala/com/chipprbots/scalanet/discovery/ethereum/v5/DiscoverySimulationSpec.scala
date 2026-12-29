package com.chipprbots.scalanet.discovery.ethereum.v5

import java.util.Base64

import scala.concurrent.duration.*
import scala.util.Random

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import ContactFixture.*
import DiscoveryService.{Environment, StartingPoints}
import FakeDiscoveryNetwork.Reaction

/** How long it takes to find the few nodes of our own chain in a network that all chains share (spec 041, T023), on
  * virtual time.
  *
  * The numbers decide question Q2 of the plan: whether a part of each bucket must be reserved for nodes of our own
  * chain, which the nodes of go-ethereum do not do. The rule, set before the first run: the reserve is needed if
  * without it
  *
  *   - finding 10 of 19 nodes takes more than 150 s in the median, half of what SC-001 allows, or more than 300 s ever;
  *   - finding both others of a chain of 3 takes more than 300 s ever.
  *
  * The second is the case (367 s at worst, against 17 s with the reserve), so [[NodeTable.addOurs]] exists.
  *
  * The model: every node knows up to 16 live nodes at each distance, chosen at random as in a network that has run for
  * long, and gives up to 16 of them per request, the first distance first. One node in ten is gone, and nobody knows
  * it. An answer takes 20 to 200 ms. The service is the real one; it looks up nodes as the dialler makes it do while it
  * wants peers: a second apart, and with doubled pauses while a lookup brings nothing new. With the reserve, nodes of
  * our chain that run fukuii know all others of it at each distance, up to half a bucket, and name them first.
  */
class DiscoverySimulationSpec extends AnyFlatSpec with Matchers:

  private val OurChain = 1

  /** @param others
    *   nodes of our chain beside us
    * @param withFukuii
    *   those of them that run fukuii, and so could have the reserve; the bootstrap node is the first of them
    */
  final private case class Shape(nodes: Int, others: Int, withFukuii: Int, bootstrapIsOurs: Boolean, wanted: Int)

  /** Lookups and time until `wanted` nodes of our chain were found, and until all of them were. */
  final private case class Outcome(lookups: Int, time: FiniteDuration, lookupsForAll: Int, timeForAll: FiniteDuration)

  /** The longest pause between lookups. */
  private val MaxPause = 64.seconds
  private val Seeds = 20

  private def simulate(shape: Shape, reserve: Boolean, seed: Int): Outcome =
    val random = new Random(seed)
    val network = new FakeDiscoveryNetwork(() => (20 + random.nextInt(180)).millis)
    val contacts = (1 to shape.nodes).toVector.map { n =>
      contact(
        idOf(BigInt(256, random)),
        s"${20 + n / 62500}.${n / 250 % 250}.${n % 250}.1",
        chain = Option.when(n <= shape.others)(OurChain)
      )
    }
    val ours = contacts.take(shape.others)
    // The nodes of our chain are there: the question is how to find them.
    val alive = ours ++ contacts.drop(shape.others).filter(_ => random.nextInt(10) > 0)
    val bootstrap = if shape.bootstrapIsOurs then ours.head else alive.last
    alive.zipWithIndex.foreach { case (node, n) =>
      val byDistance = random.shuffle(alive.filter(_ != node)).groupBy(c => NodeId.logDistance(node.id, c.id))
      val knows = byDistance.values.toVector.flatMap { bucket =>
        val reserved =
          if reserve && n < shape.withFukuii then
            bucket.filter(chainOf(_).contains(OurChain)).take(NodeTable.BucketSize / 2)
          else Vector.empty
        (reserved ++ bucket.filterNot(reserved.contains)).take(NodeTable.BucketSize)
      }
      network.join(node, knows)
    }
    contacts.filterNot(alive.contains).foreach(network.join(_).reaction = Reaction.Silent)
    val wanted = ours.map(_.id).toSet - bootstrap.id

    def search(service: DiscoveryService): IO[Outcome] =
      def loop(
          lookups: Int,
          seen: Set[NodeId],
          pause: FiniteDuration,
          enough: Option[(Int, FiniteDuration)]
      ): IO[Outcome] =
        for
          nodes <- service.lookup
          now <- IO.monotonic
          nowSeen = seen ++ nodes.map(_.id)
          all = nowSeen.intersect(wanted)
          nextPause = if nowSeen.size > seen.size then 1.second else (pause * 2).min(MaxPause)
          reached = enough.orElse(Option.when(all.size >= shape.wanted)((lookups + 1, now)))
          outcome <- reached match
            case Some((count, time)) if all == wanted => IO.pure(Outcome(count, time, lookups + 1, now))
            case _ if now > 1.day => IO.raiseError(new AssertionError(s"only ${all.size} found, seed $seed"))
            case _                => IO.sleep(nextPause) >> loop(lookups + 1, nowSeen, nextPause, reached)
        yield outcome
      loop(0, Set.empty, 1.second, None)

    val environment = Environment(ofOurChain = nodes => IO.pure(nodes.filter(chainOf(_).contains(OurChain))))
    val start = StartingPoints(Vector(bootstrap.copy(record = None)))
    val program =
      DiscoveryService(LocalId, network, start, environment, random = new Random(seed)).use(search)
    val controlSeed = Base64.getEncoder.encodeToString(seed.toString.getBytes)
    TestControl.executeEmbed(program, seed = Some(controlSeed)).unsafeRunSync()

  private def median[A: Ordering](values: Seq[A]): A = values.sorted.apply(values.size / 2)

  private def report(name: String, shape: Shape, reserve: Boolean, seeds: Int): Seq[Outcome] =
    val outcomes = (1 to seeds).map(simulate(shape, reserve, _))
    def show(lookups: Outcome => Int, time: Outcome => FiniteDuration) =
      s"${median(outcomes.map(lookups))} lookups, ${median(outcomes.map(time)).toSeconds} s " +
        s"(at most ${outcomes.map(lookups).max}, ${outcomes.map(time).max.toSeconds} s)"
    info(
      s"$name, ${if reserve then "with" else "without"} reserve: ${shape.wanted} found after " +
        s"${show(_.lookups, _.time)}; all after ${show(_.lookupsForAll, _.timeForAll)}"
    )
    outcomes

  behavior.of("A search for nodes of our own chain among 900")

  it should "find 10 of 19 well within 5 minutes without a reserve" in {
    val shape = Shape(nodes = 900, others = 19, withFukuii = 1, bootstrapIsOurs = false, wanted = 10)
    val outcomes = report("19 nodes", shape, reserve = false, seeds = Seeds)
    median(outcomes.map(_.time)) should be < 150.seconds
    outcomes.map(_.time).max should be < 300.seconds
  }

  it should "find both others of a chain of 3 within 5 minutes with a reserve only" in {
    // Mordor's case (SC-007): the bootstrap node is one of ours, and all of them run fukuii.
    val shape = Shape(nodes = 900, others = 3, withFukuii = 3, bootstrapIsOurs = true, wanted = 2)
    val without = report("3 nodes", shape, reserve = false, seeds = Seeds)
    val reserved = report("3 nodes", shape, reserve = true, seeds = Seeds)
    without.map(_.timeForAll).max should be > 300.seconds
    reserved.map(_.timeForAll).max should be < 60.seconds
  }
