package com.chipprbots.scalanet.discovery.ethereum.v4

import java.net.InetAddress

import cats.*
import cats.implicits.*

import com.chipprbots.scalanet.discovery.ethereum.Node
import com.chipprbots.scalanet.discovery.hash.Hash
import com.chipprbots.scalanet.kademlia.KBuckets
import com.chipprbots.scalanet.kademlia.TimeSet
import com.chipprbots.scalanet.peergroup.Addressable
import com.chipprbots.scalanet.peergroup.InetAddressOps.*
import scodec.bits.BitVector

case class KBucketsWithSubnetLimits[A: Addressable](
    table: KBuckets[BitVector],
    limits: KBucketsWithSubnetLimits.SubnetLimits,
    tableLevelCounts: KBucketsWithSubnetLimits.TableLevelCounts,
    bucketLevelCounts: KBucketsWithSubnetLimits.BucketLevelCounts,
    // The subnet under which each peer in the table was counted, by Kademlia ID. A peer can be removed under another
    // address than the one it was added with, for example the one in its node record.
    countedSubnets: Map[BitVector, InetAddress]
):
  import DiscoveryNetwork.Peer
  import KBucketsWithSubnetLimits.*

  def contains(peer: Peer[A]): Boolean =
    table.contains(peer.kademliaId.value)

  def touch(peer: Peer[A]): KBucketsWithSubnetLimits[A] =
    // Note that `KBuckets.touch` also adds, so if the the record
    // isn't in the table already then use `add` to maintain counts.
    if contains(peer) then copy(table = table.touch(peer.kademliaId.value)) else add(peer)

  /** Add the peer to the underlying K-table unless doing so would violate some limit. */
  def add(peer: Peer[A]): KBucketsWithSubnetLimits[A] =
    if contains(peer) then this
    else
      subnet(peer) match
        case None => copy(table = table.add(peer.kademliaId.value))
        case Some(ip) =>
          val idx = getBucket(peer)._1

          // Upsert the counts of the index and/or IP in the maps, so that we can check the limits on them.
          val tlc = incrementForTable(ip)
          val blc = incrementForBucket(idx, ip)

          val isOverAnyLimit =
            limits.isOverLimitForTable(tlc(ip)) ||
              limits.isOverLimitForBucket(blc(idx)(ip))

          if isOverAnyLimit then this
          else
            copy(
              table = table.add(peer.kademliaId.value),
              tableLevelCounts = tlc,
              bucketLevelCounts = blc,
              countedSubnets = countedSubnets.updated(peer.kademliaId.value, ip)
            )

  def remove(peer: Peer[A]): KBucketsWithSubnetLimits[A] =
    if !contains(peer) then this
    else
      val removed = table.remove(peer.kademliaId.value)
      countedSubnets.get(peer.kademliaId.value) match
        case None => copy(table = removed)
        case Some(ip) =>
          val idx = getBucket(peer)._1
          copy(
            table = removed,
            tableLevelCounts = decrementForTable(ip),
            bucketLevelCounts = decrementForBucket(idx, ip),
            countedSubnets = countedSubnets - peer.kademliaId.value
          )

  def closestNodes(targetKademliaId: Hash, n: Int): List[BitVector] =
    table.closestNodes(targetKademliaId.value, n)

  def getBucket(peer: Peer[A]): (Int, TimeSet[BitVector]) =
    table.getBucket(peer.kademliaId.value)

  /** The subnet the peer counts towards. None on the local network, where all nodes can share one subnet and which
    * nobody outside can fill: the limits do not apply there, as in go-ethereum.
    *
    * If a router or proxy in front of this node replaces the source address (SNAT, a UDP proxy such as Docker's), every
    * peer appears to be on the local network, so the limits apply to none of them.
    */
  private def subnet(peer: Peer[A]): Option[InetAddress] =
    val ip = Addressable[A].getAddress(peer.address).getAddress
    Option.when(!ip.isLAN)(ip.truncate(limits.prefixLength))

  /** Increase the table level count for the IP of a subnet. */
  private def incrementForTable(ip: InetAddress): TableLevelCounts =
    tableLevelCounts |+| Map(ip -> 1)

  /** Increase the bucket level count for the IP of a subnet. */
  private def incrementForBucket(idx: Int, ip: InetAddress): BucketLevelCounts =
    bucketLevelCounts |+| Map(idx -> Map(ip -> 1))

  /** Decrement the table level count for the IP of a subnet and remove the entry if it's zero. */
  private def decrementForTable(ip: InetAddress): TableLevelCounts =
    tableLevelCounts |+| Map(ip -> -1) match
      case counts if counts(ip) <= 0 => counts - ip
      case counts                    => counts

  /** Decrement the bucket level count for the IP of a subnet and remove the entry if it's zero for the subnet itself,
    * or the whole bucket.
    */
  private def decrementForBucket(idx: Int, ip: InetAddress): BucketLevelCounts =
    bucketLevelCounts |+| Map(idx -> Map(ip -> -1)) match
      case counts if counts(idx)(ip) <= 0 && counts(idx).size > 1 =>
        // The subnet count in the bucket is zero, but there are other subnets in the bucket,
        // so keep the bucket level count and just remove the subnet from it.
        counts.updated(idx, counts(idx) - ip)
      case counts if counts(idx)(ip) <= 0 =>
        // The subnet count is zero, and it's the only subnet in the bucket, so remove the bucket.
        counts - idx
      case counts =>
        counts

object KBucketsWithSubnetLimits:
  type SubnetCounts = Map[InetAddress, Int]
  type TableLevelCounts = SubnetCounts
  type BucketLevelCounts = Map[Int, SubnetCounts]

  case class SubnetLimits(
      // Number of leftmost bits of the IP address that counts as a subnet, serving as its ID.
      prefixLength: Int,
      // Limit of nodes from the same subnet within any given bucket in the K-table.
      forBucket: Int,
      // Limit of nodes from the same subnet across all buckets in the K-table.
      forTable: Int
  ):

    /** All limits can be disabled by setting the subnet prefix length to 0. */
    def isEnabled: Boolean = prefixLength > 0

    def isEnabledForBucket: Boolean =
      isEnabled && forBucket > 0

    def isEnabledForTable: Boolean =
      isEnabled && forTable > 0

    def isOverLimitForBucket(count: Int): Boolean =
      isEnabledForBucket && count > forBucket

    def isOverLimitForTable(count: Int): Boolean =
      isEnabledForTable && count > forTable

  object SubnetLimits:
    val Unlimited: SubnetLimits = SubnetLimits(0, 0, 0)

    def fromConfig(config: DiscoveryConfig): SubnetLimits =
      SubnetLimits(
        prefixLength = config.subnetLimitPrefixLength,
        forBucket = config.subnetLimitForBucket,
        forTable = config.subnetLimitForTable
      )

  def apply[A: Addressable](
      localId: Node.Id,
      limits: SubnetLimits
  ): KBucketsWithSubnetLimits[A] =
    KBucketsWithSubnetLimits[A](
      new KBuckets[BitVector](Node.kademliaId(localId).value, clock = java.time.Clock.systemUTC()),
      limits,
      tableLevelCounts = Map.empty[InetAddress, Int],
      bucketLevelCounts = Map.empty[Int, Map[InetAddress, Int]],
      countedSubnets = Map.empty[BitVector, InetAddress]
    )
