package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.collection.mutable.HashMap
import scala.collection.mutable.HashSet
import scala.collection.mutable.LinkedHashMap
import scala.util.Random

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.GasPrice
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** The ranking kept as transactions come and go, against one made anew from the same pool (B-1344). */
class PoolRankingSpec extends AnyFlatSpec with Matchers:

  private class Pooled(readsState: Boolean):
    val txs: LinkedHashMap[ByteString, (Address, Transaction)] =
      mutable.LinkedHashMap.empty[ByteString, (Address, Transaction)]
    val bytes: HashMap[ByteString, Int] = mutable.HashMap.empty[ByteString, Int]
    val local: HashSet[ByteString] = mutable.HashSet.empty[ByteString]
    val index = new PoolSenderIndex
    var funds: Map[Address, BlobEviction.Funds] = Map.empty
    def anew(): PoolRanking = new PoolRanking(index.entriesFrom, funds.get(_), readsState, limit = 30)
    val kept: PoolRanking = anew()

    def add(sender: Address, hash: ByteString, tx: Transaction, length: Int, isLocal: Boolean): Unit =
      // one past the share is as any other from then on
      if isLocal && local.toSeq.map(slots).sum + PoolRanking.slotsFor(length) <= 15 then local += hash
      bytes += hash -> length
      txs += hash -> (sender, tx)
      index.add(sender, hash, tx)
      kept.add(sender, hash, length, isLocal)

    def remove(hash: ByteString): Unit =
      local -= hash
      txs.remove(hash).foreach { (sender, _) =>
        index.remove(sender, hash)
        kept.remove(sender, hash)
      }

    def slots(hash: ByteString): Int = PoolRanking.slotsFor(bytes(hash))

    def recomputed: PoolRanking =
      val fresh = anew()
      txs.foreach { case (hash, (sender, _)) => fresh.add(sender, hash, bytes(hash), local(hash)) }
      fresh

  for readsState <- Seq(true, false) do
    "the pool's ranking" should s"evict what a ranking made anew evicts (accounts read: $readsState)" taggedAs UnitTest in {
      val random = new Random(1344)
      val pool = new Pooled(readsState)
      val senders = (1 to 12).map(Address(_))
      var next = 0
      var base = BigInt(10)
      var (refused, made) = (0, 0)
      (1 to 4000).foreach { _ =>
        val sender = senders(random.nextInt(senders.size))
        random.nextInt(12) match
          case 0 if pool.txs.nonEmpty => pool.remove(pool.txs.keysIterator.drop(random.nextInt(pool.txs.size)).next())
          case 1 =>
            pool.funds += sender -> BlobEviction.Funds(random.nextInt(4), BigInt(21_000) * random.nextInt(200))
            pool.kept.accountRead(sender)
          case 2 => base = BigInt(random.nextInt(20))
          case _ =>
            next += 1
            val hash = ByteString(s"tx$next")
            val tx = LegacyTransaction(
              random.nextInt(24),
              GasPrice(random.nextInt(30)),
              GasAmount(21_000),
              Some(Address(1)),
              0,
              ByteString.empty
            )
            // sometimes one of another sender leaves for it already
            val leaving = Option
              .when(random.nextInt(4) == 0)(pool.txs.find(_._2._1 != sender))
              .flatten
              .map { case (h, (from, _)) => from -> Set(h) }
              .toMap
            val length = if random.nextInt(4) == 0 then random.nextInt(128 * 1024) + 1 else 110
            val (isLocal, account) = (random.nextInt(3) == 0, pool.funds.get(sender))
            val room = pool.kept.roomFor(sender, hash, tx, length, isLocal, account, leaving, base)
            room shouldBe pool.recomputed.roomFor(sender, hash, tx, length, isLocal, account, leaving, base)
            room match
              case None => refused += 1
              case Some(out) =>
                if out.nonEmpty then made += 1
                out.toSet should have size out.size.toLong
                // no sender is left with a gap it did not have: what goes of one is its last
                out.groupBy(pool.txs(_)._1).filterNot(_._1 == sender).foreach { (from, gone) =>
                  val left =
                    pool.index.entriesFrom(from).filterNot((h, _) => gone.contains(h) || leaving.values.exists(_(h)))
                  val first = gone.map(pool.txs(_)._2.nonce).min
                  left.forall(_._2.nonce <= first) shouldBe true
                }
                (out ++ leaving.values.flatten ++ pool.index.allAt(sender, tx.nonce, hash)).foreach(pool.remove)
                pool.add(sender, hash, tx, length, isLocal)
                pool.kept.size should be <= 30
        pool.kept.size shouldBe pool.txs.keysIterator.map(pool.slots).sum
      }
      refused.min(made) should be > 100 // both were met
    }
