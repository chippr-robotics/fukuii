package com.chipprbots.scalanet.discovery.ethereum.v4

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.Inspectors
import java.net.InetSocketAddress
import com.chipprbots.scalanet.discovery.ethereum.v4.KBucketsWithSubnetLimits.SubnetLimits
import com.chipprbots.scalanet.discovery.ethereum.Node
import com.chipprbots.scalanet.discovery.hash.Keccak256
import java.net.InetAddress
import com.chipprbots.scalanet.discovery.ethereum.v4.DiscoveryNetwork.Peer
import scodec.bits.BitVector
import com.chipprbots.scalanet.discovery.crypto.PublicKey

class KBucketsWithSubnetLimitsSpec extends AnyFlatSpec with Matchers with Inspectors:

  // For the tests I only care about the IP addresses; a 1-to-1 mapping is convenient.
  def fakeNodeId(address: InetAddress): Node.Id =
    PublicKey(Keccak256(BitVector(address.getAddress)).value)

  def makeNode(address: InetSocketAddress) =
    Node(fakeNodeId(address.getAddress), Node.Address(address.getAddress, address.getPort, address.getPort))

  def makePeer(address: InetAddress, port: Int = 30303) =
    Peer[InetSocketAddress](id = fakeNodeId(address), address = new InetSocketAddress(address, port))

  def makeIp(name: String) = InetAddress.getByName(name)

  val localNode = makeNode(new InetSocketAddress("127.0.0.1", 30303))
  val defaultLimits = SubnetLimits(prefixLength = 24, forBucket = 2, forTable = 10)

  trait Fixture:
    lazy val limits = defaultLimits
    lazy val ips: Vector[String] = Vector.empty
    lazy val peers = ips.map(ip => makePeer(makeIp(ip)))
    lazy val kBuckets = peers.foldLeft(KBucketsWithSubnetLimits(localNode.id, limits = limits))(_.add(_))

  behavior of "KBucketsWithSubnetLimits"

  it should "increment the count of the subnet after add" in new Fixture:
    override lazy val ips = Vector("5.67.8.9", "5.67.8.10", "5.67.1.2")
    val subnet = makeIp("5.67.8.0")
    val idx = kBuckets.getBucket(peers.head)._1
    kBuckets.tableLevelCounts(subnet) shouldBe 2
    kBuckets.tableLevelCounts.values should contain theSameElementsAs List(2, 1)
    kBuckets.bucketLevelCounts(idx)(subnet) shouldBe >=(1)

  it should "not increment the count if the peer is already in the table" in new Fixture:
    override lazy val ips = Vector("5.67.8.9", "5.67.8.9", "5.67.8.9")
    val subnet = makeIp("5.67.8.0")
    val idx = kBuckets.getBucket(peers.head)._1
    kBuckets.tableLevelCounts(subnet) shouldBe 1
    kBuckets.bucketLevelCounts(idx)(subnet) shouldBe 1

  it should "decrement the count after removal" in new Fixture:
    override lazy val ips = Vector("5.67.8.9", "5.67.8.10")

    val removed0 = kBuckets.remove(peers(0))
    removed0.tableLevelCounts.values.toList shouldBe List(1)
    removed0.bucketLevelCounts.values.toList shouldBe List(Map(makeIp("5.67.8.0") -> 1))

    val removed1 = removed0.remove(peers(1))
    removed1.tableLevelCounts shouldBe empty
    removed1.bucketLevelCounts shouldBe empty

  it should "not decrement if the peer is not in the table" in new Fixture:
    override lazy val ips = Vector("1.2.3.4")
    val _ = kBuckets.remove(makePeer(makeIp("1.2.3.5")))
    kBuckets.tableLevelCounts should not be empty
    kBuckets.bucketLevelCounts should not be empty

  it should "not add IP if it violates the limits" in new Fixture:
    override lazy val ips = Vector.range(0, defaultLimits.forTable + 1).map(i => s"5.6.7.$i")

    forAll(peers.take(defaultLimits.forBucket)) { peer =>
      kBuckets.contains(peer) shouldBe true
    }

    forAtLeast(1, peers) { peer =>
      kBuckets.contains(peer) shouldBe false
    }

    forAll(peers) { peer =>
      val (_, bucket) = kBuckets.getBucket(peer)
      bucket.size shouldBe <=(defaultLimits.forBucket)
    }

  it should "treat limits separately per subnet" in new Fixture:
    override lazy val ips = Vector.range(0, 256).map { i =>
      s"5.6.7.$i"
    } :+ "5.6.8.1"

    kBuckets.contains(peers.last) shouldBe true

  it should "take a peer from the subnet it was counted in, whatever address it is removed with" in new Fixture:
    override lazy val ips = Vector("5.6.7.1", "5.6.8.1", "192.168.1.1")
    val Vector(first, second, local) = peers: @unchecked
    def at(peer: Peer[InetSocketAddress], ip: String) =
      peer.copy(address = new InetSocketAddress(makeIp(ip), 30303))

    // Counted nowhere, so its public address must not be taken off the count of others.
    kBuckets.remove(at(local, "5.6.7.9")).tableLevelCounts shouldBe kBuckets.tableLevelCounts
    // Counted, so it must not stay in the count when it is removed with a local or another public address.
    kBuckets.remove(at(first, "192.168.1.9")).tableLevelCounts shouldBe Map(makeIp("5.6.8.0") -> 1)
    kBuckets.remove(at(first, "5.6.8.9")).tableLevelCounts shouldBe Map(makeIp("5.6.8.0") -> 1)

    // Added again from another subnet, it counts there.
    val moved = kBuckets.remove(at(first, "192.168.1.9")).add(at(first, "5.6.8.9"))
    moved.tableLevelCounts shouldBe Map(makeIp("5.6.8.0") -> 2)
    val emptied = List(first, second, local).foldLeft(moved)(_.remove(_))
    emptied.tableLevelCounts shouldBe empty
    emptied.bucketLevelCounts shouldBe empty
    emptied.countedSubnets shouldBe empty

  it should "add peers after removing previous ones" in new Fixture:
    override lazy val ips = Vector.range(0, 255).map(i => s"5.6.7.$i")

    kBuckets.tableLevelCounts.values.toList shouldBe List(defaultLimits.forTable)

    val peer = makePeer(makeIp("5.6.7.255"))
    kBuckets.add(peer).contains(peer) shouldBe false
    kBuckets.remove(peer).add(peer).contains(peer) shouldBe false
    kBuckets.remove(peers.head).add(peer).contains(peer) shouldBe true

  it should "not use limits if the prefix is 0" in new Fixture:
    override lazy val limits = defaultLimits.copy(prefixLength = 0)
    override lazy val ips = Vector.range(0, 256).map(i => s"5.6.7.$i")

    kBuckets.tableLevelCounts.values.toList shouldBe List(256)

  it should "not use limits if the table level limit is 0, but still apply the bucket limit" in new Fixture:
    override lazy val limits = defaultLimits.copy(forTable = 0)
    override lazy val ips = Vector.range(0, 256).map(i => s"5.6.7.$i")

    kBuckets.tableLevelCounts.values.toList.head shouldBe >(defaultLimits.forTable)
    forAll(peers) { peer =>
      val (i, _) = kBuckets.getBucket(peer)
      kBuckets.bucketLevelCounts(i).values.head shouldBe <=(defaultLimits.forBucket)
    }

  it should "not limit buckets if the bucket level limit is 0" in new Fixture:
    override lazy val limits = defaultLimits.copy(forBucket = 0)
    override lazy val ips = Vector.range(0, 256).map(i => s"5.6.7.$i")

    kBuckets.tableLevelCounts.values.toList shouldBe List(limits.forTable)
    forAtLeast(1, peers) { peer =>
      val (i, _) = kBuckets.getBucket(peer)
      kBuckets.bucketLevelCounts(i).values.head shouldBe >(defaultLimits.forBucket)
    }

  it should "not count or limit peers on the local network" in new Fixture:
    override lazy val ips = Vector.range(0, 64).flatMap(i => List(s"192.168.1.$i", s"10.0.0.$i"))

    forAll(peers)(peer => kBuckets.contains(peer) shouldBe true)
    kBuckets.tableLevelCounts shouldBe empty
    kBuckets.bucketLevelCounts shouldBe empty

    val emptied = peers.foldLeft(kBuckets)(_.remove(_))
    forAll(peers)(peer => emptied.contains(peer) shouldBe false)
    emptied.tableLevelCounts shouldBe empty
