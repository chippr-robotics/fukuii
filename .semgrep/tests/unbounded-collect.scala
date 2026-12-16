// Fixture for .semgrep/rules/unbounded-collect.yml (spec 037). Not compiled: semgrep --test only parses it.
package fixture

class Host(store: Store, cap: Int):
  def accounts(request: RangeRequest): Seq[Account] =
    // ruleid: fukuii.unbounded-collect
    store.iterator.take(request.maxResults).toList

  def accountsClamped(request: RangeRequest): Seq[Account] =
    // ok: fukuii.unbounded-collect
    store.iterator.take(request.maxResults.min(cap)).toList

  def headers(start: BigInt, maxHeaders: BigInt): Seq[BigInt] =
    // ruleid: fukuii.unbounded-collect
    (start until maxHeaders).toList

  def pending(req: PendingRequest): Seq[Tx] =
    // ruleid: fukuii.unbounded-collect
    Iterator.continually(next()).take(req.limit).toList

  def page(req: PageRequest, all: Seq[Row]): Seq[Row] =
    // ok: fukuii.unbounded-collect
    all.take(25)
