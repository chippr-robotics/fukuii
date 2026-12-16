// Fixture for .semgrep/rules/alloc-from-untrusted-length.yml (spec 037). Not compiled: semgrep --test only parses it.
package fixture

object Handlers:
  def headers(msg: GetBlockHeaders): Seq[Int] =
    // ruleid: fukuii.alloc-from-untrusted-length
    val n = msg.maxHeaders.toInt
    // ok: fukuii.alloc-from-untrusted-length
    val m = msg.maxHeaders.min(MaxHeadersPerMessage).toInt
    Seq.empty

  def accounts(responseBytes: BigInt): Array[Byte] =
    // ruleid: fukuii.alloc-from-untrusted-length
    new Array[Byte](responseBytes.toInt)

  def clamped(responseBytes: BigInt): Array[Byte] =
    val cap = responseBytes.min(BigInt(2 * 1024 * 1024)).max(BigInt(0))
    // ok: fukuii.alloc-from-untrusted-length
    new Array[Byte](cap.intValue)

  def bans(req: PoolBansRequest): Seq[Ban] =
    // ruleid: fukuii.alloc-from-untrusted-length
    (0 until req.limit).map(i => ban(i))

  def fill(req: SomeRequest): Seq[Int] =
    // ruleid: fukuii.alloc-from-untrusted-length
    Seq.fill(req.num)(0)

  def multiplicity(edges: List[Edge], parent: Edge): Int =
    // ok: fukuii.alloc-from-untrusted-length
    val have = edges.count(_ == parent)
    List.fill(have)(parent).size

  def pickled(buffer: java.nio.ByteBuffer): Array[Byte] =
    // ok: fukuii.alloc-from-untrusted-length
    Array.ofDim[Byte](buffer.limit())
