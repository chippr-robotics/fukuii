package com.chipprbots.ethereum.probe

import java.util.Random

/** eth/68, eth/69 and snap/1 message cases (spec 037 T048): after a good Hello and Status, every message the node's
  * decoders know, each with truncated RLP, over-deep nesting, counts far past the protocol limits, odd request ids,
  * type confusion, trailing bytes, non-canonical RLP and, for the response types, requests that were never made.
  *
  * The expected outcome of every case is what `NodeModel.predict` says the node's own decoders and `processMessage`
  * make of the bytes: a message that does not decode is a BreachOfProtocol disconnect, an unknown code is skipped, and
  * everything else is delivered and the connection stays. What the probe adds is the other side of that: a payload that
  * decodes must never take the connection or the node down, however large its counts.
  *
  * eth/70 and eth/71 are not negotiated by a node on the default capability set (`NetworkProtocolConfig`: eth68, eth69,
  * snap1), so their message shapes are sent on an eth/69 connection, where the node reads them as whatever their code
  * is there.
  */
object EthSnapCases:
  import Bytes.*

  type Gen = Random => Array[Byte]

  private def hash(r: Random): Array[Byte] = stringOf(Bytes.random(r, 32))
  private val zero32: Array[Byte] = stringOf(new Array[Byte](32))

  private def items(n: Int, one: => Array[Byte]): Array[Byte] =
    val out = new java.io.ByteArrayOutputStream()
    var i = 0
    while i < n do
      out.write(one)
      i += 1
    listOf(out.toByteArray)

  private val empty: Array[Byte] = listOf(Array.emptyByteArray)
  private val big64 = (BigInt(1) << 64) - 1
  private val big256 = (BigInt(1) << 256) - 1

  /** A message: its canonical code, a builder from (encoded request id, repeat count, rng) to a payload, and the
    * field-level cases only it has.
    */
  final case class Msg(
      name: String,
      canonical: Int,
      hasRequestId: Boolean,
      isResponse: Boolean,
      build: (Array[Byte], Int, Random) => Array[Byte],
      special: Seq[(String, Gen)] = Nil
  )

  val messages: Seq[Msg] = Seq(
    Msg("NewBlockHashes", 0x11, false, false, (_, n, r) => listOf(items(n, listOf(hash(r) ++ uint(5))))),
    Msg("Transactions", 0x12, false, false, (_, _, _) => empty),
    Msg(
      "GetBlockHeaders",
      0x13,
      true,
      false,
      (id, _, _) => listOf(id ++ listOf(uint(1) ++ uint(10) ++ uint(0) ++ uint(0))),
      Seq(
        "maxHeaders-2pow63" -> { _ =>
          listOf(uint(1) ++ listOf(uint(1) ++ uint(BigInt(1) << 63) ++ uint(0) ++ uint(0)))
        },
        "maxHeaders-2pow64m1" -> { _ => listOf(uint(1) ++ listOf(uint(1) ++ uint(big64) ++ uint(0) ++ uint(0))) },
        "maxHeaders-2pow256m1" -> { _ => listOf(uint(1) ++ listOf(uint(1) ++ uint(big256) ++ uint(0) ++ uint(0))) },
        "skip-2pow256m1" -> { _ => listOf(uint(1) ++ listOf(uint(1) ++ uint(10) ++ uint(big256) ++ uint(0))) },
        "block-2pow256m1" -> { _ => listOf(uint(1) ++ listOf(uint(big256) ++ uint(10) ++ uint(0) ++ uint(0))) },
        "by-hash-reverse-huge" -> { _ => listOf(uint(1) ++ listOf(zero32 ++ uint(big64) ++ uint(big64) ++ uint(1))) },
        "reverse-flag-2" -> { _ => listOf(uint(1) ++ listOf(uint(1) ++ uint(10) ++ uint(0) ++ uint(2))) },
        "origin-33-bytes" -> { _ =>
          listOf(uint(1) ++ listOf(stringOf(new Array[Byte](33)) ++ uint(10) ++ uint(0) ++ uint(0)))
        }
      )
    ),
    Msg("BlockHeaders", 0x14, true, true, (id, _, _) => listOf(id ++ empty)),
    Msg("GetBlockBodies", 0x15, true, false, (id, n, r) => listOf(id ++ items(n, hash(r)))),
    Msg("BlockBodies", 0x16, true, true, (id, _, _) => listOf(id ++ empty)),
    Msg("NewBlock", 0x17, false, false, (_, _, _) => listOf(empty ++ uint(1))),
    Msg(
      "NewPooledTransactionHashes",
      0x18,
      false,
      false,
      (_, n, r) => listOf(stringOf(Array.fill(n)(2.toByte)) ++ items(n, uint(100)) ++ items(n, hash(r))),
      Seq(
        "length-mismatch" -> { r => listOf(stringOf(Array[Byte](2, 2)) ++ items(1, uint(100)) ++ items(3, hash(r))) },
        "sizes-2pow64" -> { r => listOf(stringOf(Array[Byte](2)) ++ items(1, uint(big64 + 1)) ++ items(1, hash(r))) },
        "types-as-list" -> { r => listOf(items(1, uint(2)) ++ items(1, uint(100)) ++ items(1, hash(r))) }
      )
    ),
    Msg("GetPooledTransactions", 0x19, true, false, (id, n, r) => listOf(id ++ items(n, hash(r)))),
    Msg("PooledTransactions", 0x1a, true, true, (id, _, _) => listOf(id ++ empty)),
    Msg("GetReceipts", 0x1f, true, false, (id, n, r) => listOf(id ++ items(n, hash(r)))),
    Msg("Receipts", 0x20, true, true, (id, _, _) => listOf(id ++ empty)),
    Msg(
      "BlockRangeUpdate",
      0x21,
      false,
      false,
      (_, _, r) => listOf(uint(0) ++ uint(5) ++ hash(r)),
      Seq(
        "earliest-after-latest" -> { r => listOf(uint(9) ++ uint(5) ++ hash(r)) },
        "zero-hash" -> { _ => listOf(uint(0) ++ uint(5) ++ zero32) },
        "numbers-2pow64" -> { r => listOf(uint(big64 + 1) ++ uint(big64 + 2) ++ hash(r)) }
      )
    ),
    // snap/1: relative codes 0..7 after the eth range (canonical 0x30..0x37, translated per negotiated eth version)
    Msg(
      "GetAccountRange",
      0x30,
      true,
      false,
      (id, _, r) => listOf(id ++ hash(r) ++ hash(r) ++ hash(r) ++ uint(1000)),
      Seq(
        "bytes-2pow64m1" -> { r => listOf(uint(1) ++ hash(r) ++ hash(r) ++ hash(r) ++ uint(big64)) },
        "bytes-2pow256m1" -> { r => listOf(uint(1) ++ hash(r) ++ hash(r) ++ hash(r) ++ uint(big256)) },
        "origin-after-limit" -> { r =>
          listOf(uint(1) ++ hash(r) ++ stringOf(Array.fill(32)(0xff.toByte)) ++ zero32 ++ uint(1000))
        },
        "limit-33-bytes" -> { r =>
          listOf(uint(1) ++ hash(r) ++ hash(r) ++ stringOf(new Array[Byte](33)) ++ uint(1000))
        }
      )
    ),
    Msg("AccountRange", 0x31, true, true, (id, _, _) => listOf(id ++ empty ++ empty)),
    Msg(
      "GetStorageRanges",
      0x32,
      true,
      false,
      (id, n, r) => listOf(id ++ hash(r) ++ items(n, hash(r)) ++ hash(r) ++ hash(r) ++ uint(1000)),
      Seq("bytes-2pow256m1" -> { r =>
        listOf(uint(1) ++ hash(r) ++ items(1, hash(r)) ++ hash(r) ++ hash(r) ++ uint(big256))
      })
    ),
    Msg("StorageRanges", 0x33, true, true, (id, _, _) => listOf(id ++ empty ++ empty)),
    Msg(
      "GetByteCodes",
      0x34,
      true,
      false,
      (id, n, r) => listOf(id ++ items(n, hash(r)) ++ uint(1000)),
      Seq("bytes-2pow256m1" -> { r => listOf(uint(1) ++ items(1, hash(r)) ++ uint(big256)) })
    ),
    Msg("ByteCodes", 0x35, true, true, (id, _, _) => listOf(id ++ empty)),
    Msg(
      "GetTrieNodes",
      0x36,
      true,
      false,
      (id, n, r) => listOf(id ++ hash(r) ++ items(n, items(1, stringOf(Bytes.random(r, 4)))) ++ uint(1000)),
      Seq(
        "one-set-100k-paths" -> { r =>
          listOf(uint(1) ++ hash(r) ++ listOf(items(100000, stringOf(Bytes.random(r, 2)))) ++ uint(1000))
        },
        "bytes-2pow256m1" -> { r =>
          listOf(uint(1) ++ hash(r) ++ items(1, items(1, stringOf(Array[Byte](1)))) ++ uint(big256))
        }
      )
    ),
    Msg("TrieNodes", 0x37, true, true, (id, _, _) => listOf(id ++ empty))
  )

  /** Request ids a decoder meets: the extremes of what a uint64 holds, and what it must refuse. */
  private val requestIds: Seq[(String, Array[Byte])] = Seq(
    "reqid-zero" -> uint(0),
    "reqid-2pow64m1" -> uint(big64),
    "reqid-2pow64" -> uint(big64 + 1),
    "reqid-2pow256m1" -> uint(big256),
    "reqid-40-bytes" -> stringOf(Array.fill(40)(0xff.toByte)),
    "reqid-leading-zero" -> Array(0x82.toByte, 0x00, 0x01),
    "reqid-is-list" -> empty,
    "reqid-is-nested-list" -> listOf(empty)
  )

  /** The mutations of one message: name and generator (the generator runs inside the case, on the case's own rng). */
  private def mutations(m: Msg): Seq[(String, Gen)] =
    def base(r: Random): Array[Byte] = m.build(uint(1), 1, r)
    val common: Seq[(String, Gen)] = Seq(
      "valid" -> base,
      "truncated-half" -> { r =>
        val b = base(r)
        b.take(math.max(1, b.length / 2))
      },
      "truncated-last-byte" -> { r => base(r).dropRight(1) },
      "single-byte" -> { r => base(r).take(1) },
      "empty-payload" -> { _ => Array.emptyByteArray },
      "deep-100" -> { _ => nestedLists(100) },
      "deep-100000" -> { _ => nestedLists(100000) },
      "type-confusion-string" -> { r => stringOf(Bytes.random(r, 20)) },
      "type-confusion-list-of-string" -> { r => listOf(stringOf(Bytes.random(r, 32))) },
      "type-confusion-list-of-lists" -> { _ => listOf(listOf(empty)) },
      "trailing-bytes" -> { r => base(r) ++ Bytes.random(r, 8) },
      "non-canonical-list-length" -> { r =>
        val b = base(r)
        Array(0xf8.toByte, math.min(b.length - 1, 55).toByte) ++ b.drop(1)
      },
      "random-bytes" -> { r => Bytes.random(r, 1 + r.nextInt(200)) },
      "huge-list-length-prefix" -> { _ => Array.fill[Byte](9)(0xff.toByte) :+ 0x00.toByte }
    )
    val counted: Seq[(String, Gen)] =
      if m.build(uint(1), 2, new Random(1)).length != m.build(uint(1), 1, new Random(1)).length then
        Seq("count-100k" -> { r => m.build(uint(1), 100000, r) })
      else Nil
    val ids: Seq[(String, Gen)] =
      if m.hasRequestId then requestIds.map { case (n, id) => n -> { (r: Random) => m.build(id, 1, r) } }
      else Nil
    val unsolicited: Seq[(String, Gen)] =
      if m.isResponse then Seq("unsolicited-valid" -> { r => m.build(uint(BigInt(r.nextLong() >>> 1)), 1, r) }) else Nil
    common ++ counted ++ ids ++ unsolicited ++ m.special

  /** Other-version shapes and unknown codes: name, wire code, generator. */
  private val odd: Seq[(String, Int, Gen)] = Seq(
    ("eth70-GetReceipts-shape", 0x1f, r => listOf(uint(1) ++ uint(0) ++ items(1, hash(r)))),
    ("eth70-Receipts-shape", 0x20, _ => listOf(uint(1) ++ uint(0) ++ empty)),
    ("eth71-GetBlockAccessLists-shape", 0x22, r => listOf(uint(1) ++ items(1, hash(r)))),
    ("eth71-BlockAccessLists-shape", 0x23, _ => listOf(uint(1) ++ empty)),
    ("eth72-GetCells-shape", 0x24, r => listOf(uint(1) ++ items(1, hash(r)) ++ stringOf(new Array[Byte](16)))),
    ("snap2-GetAccessLists-shape", 0x38, r => listOf(uint(1) ++ hash(r) ++ items(1, hash(r)) ++ uint(1000))),
    ("unknown-0x2c", 0x2c, _ => empty),
    ("unknown-0x3a", 0x3a, _ => empty),
    ("unknown-0x7f", 0x7f, r => Bytes.random(r, 32)),
    ("unknown-0xff", 0xff, r => Bytes.random(r, 32)),
    ("unknown-0x1000", 0x1000, r => Bytes.random(r, 32)),
    ("reserved-0x0f", 0x0f, _ => empty),
    ("hello-after-hello", 0x00, _ => empty),
    ("status-after-status-garbage", 0x10, r => Bytes.random(r, 40)),
    ("disconnect-bad-reason", 0x01, _ => listOf(stringOf(Array.fill(40)(1.toByte)))),
    ("pong-unsolicited", 0x03, _ => empty),
    ("ping-with-body", 0x02, r => listOf(stringOf(Bytes.random(r, 100))))
  )

  /** One case: `canonicalOrWire` is a canonical code (translated per the round's eth version) unless `literal`. */
  private def caseOf(id: String, code: Int, literal: Boolean, gen: Gen): ProbeCase =
    ProbeCase(
      s"eth-snap/$id",
      "eth-snap",
      Expect.Open,
      env =>
        val eth = env.eth
        val snap = env.target.snap
        val payload = gen(env.rng)
        val wire = if literal then code else NodeModel.wireCode(code, eth, snap)
        val expected = NodeModel.predict(wire, payload, eth, snap)
        val r = CaseKit.withPeer(env, eth) { s =>
          s.sendWire(wire, payload)
          Array[Byte]((wire >> 8).toByte, wire.toByte) ++ payload
        }
        r.copy(expected = Some(if literal && code == 0x01 then Expect.ClosedOrHeld else expected))
    )

  def all: Seq[ProbeCase] =
    val perMessage = messages.flatMap(m =>
      mutations(m).map { case (name, gen) => caseOf(s"${m.name}/$name", m.canonical, false, gen) }
    )
    val oddOnes = odd.map { case (name, code, gen) => caseOf(s"odd/$name", code, true, gen) }
    perMessage ++ oddOnes
