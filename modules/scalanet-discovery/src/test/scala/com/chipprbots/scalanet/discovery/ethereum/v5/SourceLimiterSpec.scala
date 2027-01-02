package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scodec.bits.ByteVector

class SourceLimiterSpec extends AnyFlatSpec with Matchers:
  import SourceLimiter.Rate

  private def ip(address: String): InetAddress = InetAddress.getByName(address)

  private class Fixture(rate: Rate = Rate(1, burst = 2), slots: Int = 4096):
    // A clock that starts below zero, as System.nanoTime may. The fixed key keeps the networks below in slots apart.
    val clock = new AtomicLong(-5_000_000_000L)
    val limiter = new SourceLimiter(rate, slots, nanoTime = () => clock.get, hashKey = ByteVector.low(16))
    def allowed(source: String, times: Int): Int = (1 to times).count(_ => limiter.tryAcquire(ip(source)))

  behavior.of("SourceLimiter")

  it should "count the addresses of a /24 together and leave other networks their share" in new Fixture:
    allowed("192.0.2.1", 1) + allowed("192.0.2.200", 9) shouldBe 2
    allowed("198.51.100.1", 10) shouldBe 2

  it should "count the addresses of an IPv6 /64 together" in new Fixture:
    allowed("2001:db8:0:1::1", 1) + allowed("2001:db8:0:1:ffff::2", 9) shouldBe 2
    allowed("2001:db8:0:2::1", 10) shouldBe 2

  it should "give an IPv6 /48 four times the share of a /64" in new Fixture:
    (1 to 100).map(n => allowed(s"2001:db8:1:$n::1", 10)).sum shouldBe 8
    allowed("2001:db8:2:1::1", 10) shouldBe 2

  it should "refill at its rate, up to the burst" in new Fixture:
    allowed("192.0.2.1", 10) shouldBe 2
    clock.addAndGet(1.second.toNanos)
    allowed("192.0.2.1", 10) shouldBe 1
    clock.addAndGet(1.hour.toNanos)
    allowed("192.0.2.1", 10) shouldBe 2

  it should "not give a network its share back because many others came" in new Fixture:
    allowed("192.0.2.1", 10) shouldBe 2
    for a <- 0 to 19; b <- 0 to 255 do limiter.tryAcquire(ip(s"10.$a.$b.1"))
    allowed("192.0.2.1", 10) shouldBe 0

  it should "assign networks to slots by its key" in:
    def sharesASlot(key: Int): Boolean =
      val limiter = new SourceLimiter(Rate(1, burst = 1), slots = 2, () => 0L, ByteVector.fromInt(key))
      limiter.tryAcquire(ip("192.0.2.1")) && !limiter.tryAcquire(ip("198.51.100.1"))
    (1 to 64).map(sharesASlot).distinct should have size 2
