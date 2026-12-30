package com.chipprbots.scalanet.discovery.ethereum

import java.net.InetAddress

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class AddressLimitsSpec extends AnyFlatSpec with Matchers:

  private val limits = AddressLimits(perAddress = 2, perNetwork = 4, perProvider = 16)

  /** How many of these have room, each counted if it has. */
  private def taken(hosts: Seq[String]): Int =
    val all = hosts.map(InetAddress.getByName)
    all
      .foldLeft((0, limits.empty)) { case ((n, tally), ip) =>
        if tally.hasRoom(ip) then (n + 1, tally.add(ip)) else (n, tally)
      }
      ._1

  behavior.of("AddressLimits")

  it should "hold an address and its network to their shares" in {
    taken(Seq.fill(9)("5.6.7.8")) shouldBe 2
    taken((1 to 9).map(n => s"5.6.7.$n")) shouldBe 4
    taken((1 to 9).map(n => s"5.6.$n.7")) shouldBe 9
  }

  it should "count an IPv6 /64 as an address and a /48 as a network" in {
    taken((1 to 9).map(n => s"2a01:4f8:1:1::$n")) shouldBe 2
    taken((1 to 9).map(n => s"2a01:4f8:1:$n::1")) shouldBe 4
    taken((1 to 9).map(n => s"2a01:4f8:$n::1")) shouldBe 9
  }

  it should "count an IPv6 /32 as a provider" in {
    taken((1 to 99).map(n => s"2a01:4f8:$n::1")) shouldBe 16
    taken((1 to 99).map(n => s"2a01:$n::1")) shouldBe 99
    // The same leading bytes as an IPv4 address.
    val wide = (1 to 16).map(n => InetAddress.getByName(s"102:304:$n::1")).foldLeft(limits.empty)(_.add(_))
    wide.hasRoom(InetAddress.getByName("102:304:99::1")) shouldBe false
    wide.hasRoom(InetAddress.getByName("1.2.3.4")) shouldBe true
  }

  it should "not limit the local network" in {
    List("127.0.0.1", "192.168.1.1", "10.1.2.3", "::1", "fd00::1").foreach { host =>
      withClue(host)(taken(Seq.fill(9)(host)) shouldBe 9)
    }
    limits.empty.add(InetAddress.getLoopbackAddress).counts shouldBe empty
  }

  it should "make room again, and keep nothing about an address that is gone" in {
    val ip = InetAddress.getByName("5.6.7.8")
    val full = limits.empty.add(ip).add(ip)
    full.hasRoom(ip) shouldBe false
    full.remove(ip).hasRoom(ip) shouldBe true
    full.remove(ip).remove(ip).counts shouldBe empty
  }
