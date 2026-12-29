package com.chipprbots.ethereum.blockchain.sync.snap

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.utils.ByteStringUtils.toHex

/** Which contracts healing fetches nodes for: the counts, and that they stay bounded. */
class HealedOwnersSpec extends AnyFlatSpec with Matchers:

  private def owner(i: Int): ByteString = kec256(ByteString(s"owner-$i"))
  private val path = ByteString(0x00.toByte)

  "HealedOwners" should "count the storage nodes of each owner, and the account trie's apart" taggedAs UnitTest in {
    val owners = new HealedOwners()
    (1 to 3).foreach(i => (1 to i * 10).foreach(_ => owners.healed(Seq(owner(i), path))))
    (1 to 5).foreach(_ => owners.healed(Seq(path)))

    owners.top(2) shouldBe Seq(HealedOwners.Count(owner(3), 30, 0), HealedOwners.Count(owner(2), 20, 0))
    val line = owners.report().get
    line should include("5 account-trie node(s), 60 storage node(s)")
    line should include(s"${owner(3).toHex}=30 ${owner(2).toHex}=20 ${owner(1).toHex}=10")
    withClue("nothing new, no line: ")(owners.report() shouldBe None)
    owners.healed(Seq(path))
    owners.report().get should include("+1 in all")
  }

  it should "keep a heavy owner in sight among far more owners than it holds" taggedAs UnitTest in {
    val owners = new HealedOwners(capacity = 16)
    (1 to 1000).foreach { i =>
      owners.healed(Seq(owner(0), path))
      owners.healed(Seq(owner(i), path))
    }
    owners.top(1000) should have size 16
    val first = owners.top(1).head
    first.owner shouldBe owner(0)
    first.nodes should be >= 1000L
    (first.nodes - first.maxError) should be <= 1000L
  }
