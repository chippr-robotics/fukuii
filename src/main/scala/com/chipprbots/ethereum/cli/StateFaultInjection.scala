package com.chipprbots.ethereum.cli

import java.util.SplittableRandom

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.util.Try

import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.native.JsonMethods

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.pathstate.AnchorReach
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.PositionKey
import com.chipprbots.ethereum.db.storage.pathstate.StateLayout
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.mpt.BranchNode
import com.chipprbots.ethereum.mpt.ExtensionNode
import com.chipprbots.ethereum.mpt.HashNode
import com.chipprbots.ethereum.mpt.HexPrefix
import com.chipprbots.ethereum.mpt.LeafNode
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.mpt.MptTraversals

/** The engine of `fukuii cli state-fault-inject` (spec 018 T257, EG-5, B-600): puts known faults into the position rows
  * of a STOPPED node's unified state layout, records exactly what it did, and later checks that the background audit
  * (C5b) found and filled every one of them. The command line, with its refusals and the opening of RocksDB, is
  * [[StateFaultInjectCli]]; this holds what is testable without either.
  *
  * Three kinds of fault, each a number of positions chosen at random by a seeded generator, across depths (a walk down
  * from the anchor's root, taking a hashed child at random, for 1 to `maxDepth` steps) and across the account trie and
  * the storage tries (`storageShare` of the picks go to a contract's storage trie):
  *   - '''delete''': the row at the position is removed;
  *   - '''corrupt''': one byte of the row is flipped, so that it no longer hashes to what its parent names (it may
  *     still decode, as another node, or not: the manifest says which, since the audit handles them differently);
  *   - '''move''': the node's bytes are written at a sibling position that holds nothing, and the right row is removed.
  *
  * What is never touched: the anchor, every AppState row (a run that is asked to owe the audit pass clears the audit's
  * clean anchor and place, through [[AppStateStorage.oweAuditPass]], and nothing else), the account trie's own root row
  * (the audit does not count an absent root as a hole: it waits for it), and every block, header, body and receipt row.
  * Only rows of CF `t` and CF `u` are written, and all of a run's writes, with the audit debt, are ONE batch.
  *
  * Determinism: the same seed on the same rows gives the same faults and the same manifest apart from its timestamp.
  * The generator is `SplittableRandom`, whose algorithm is fixed by the JDK's specification.
  */
object StateFaultInjection:

  enum Kind(val label: String):
    case Delete extends Kind("delete")
    case Corrupt extends Kind("corrupt")
    case Move extends Kind("move")

  object Kind:
    def parse(label: String): Option[Kind] = Kind.values.find(_.label == label)

  /** How many faults of each kind. */
  final case class Counts(delete: Int, corrupt: Int, move: Int):
    def total: Int = delete + corrupt + move
    def of(kind: Kind): Int = kind match
      case Kind.Delete  => delete
      case Kind.Corrupt => corrupt
      case Kind.Move    => move

  /** What a run is asked for. `maxDepth` bounds the steps of a pick's walk (and so the depth of a fault, in hashed
    * nodes below its trie's root); `storageShare` is the share of picks that go to a storage trie, from 0 to 1.
    */
  final case class Settings(seed: Long, counts: Counts, maxDepth: Int = 8, storageShare: Double = 0.4)

  /** One fault that was injected. `originalHash` is what the anchor's tries name at the position, and what a repair
    * must write back; `wrong` is where a moved node was put; `injectedHash` and `injectedDecodes` describe a corrupt
    * row.
    */
  final case class Fault(
      kind: Kind,
      position: PositionKey,
      nibbleDepth: Int,
      originalHash: ByteString,
      originalLength: Int,
      wrong: Option[PositionKey],
      injectedHash: Option[ByteString],
      injectedDecodes: Option[Boolean]
  )

  /** The faults, and every row write that makes them: a position is written once, `None` removing its row. */
  final case class Plan(faults: Seq[Fault], writes: Seq[(PositionKey, Option[ByteString])])

  /** What a run recorded: enough to find each fault again and to say what it was. `status` is `planned` until the batch
    * has been committed, so a manifest left by a run that died says that.
    */
  final case class Manifest(
      status: String,
      network: String,
      seed: Long,
      createdAt: String,
      anchor: BlockRef,
      counts: Counts,
      maxDepth: Int,
      storageShare: Double,
      oweAudit: Boolean,
      faults: Seq[Fault]
  )

  final class FaultInjectionException(message: String) extends RuntimeException(message)

  /** Most random descents into the account trie that look for a contract before a run gives up. */
  val MaxContractProbes: Int = 5000

  /** Most picks tried for one fault (a pick can land on a position another fault holds, on a dead end, or on a position
    * with no free sibling) before a run gives up.
    */
  val MaxPicksPerFault: Int = 2000

  val MaxFaultsPerKind: Int = 100000

  // ---- the state, read -----------------------------------------------------------------------------------------------

  final private case class Loaded(
      owner: Option[ByteString],
      path: Array[Byte],
      hash: ByteString,
      bytes: Array[Byte],
      node: MptNode
  ):
    def position: PositionKey = positionOf(owner, path)

  private def positionOf(owner: Option[ByteString], path: Array[Byte]): PositionKey =
    PositionKey(owner, ByteString(HexPrefix.encode(path, isLeaf = false)))

  private def hashesTo(hash: ByteString, encoded: Array[Byte]): Boolean =
    java.util.Arrays.equals(kec256(encoded), hash.toArray)

  private def decodes(encoded: Array[Byte]): Boolean = Try(MptTraversals.decodeNode(encoded)).isSuccess

  private def loadNode(
      rows: PathNodeStorage,
      owner: Option[ByteString],
      path: Array[Byte],
      hash: ByteString
  ): Option[Loaded] =
    rows
      .readNoFill(positionOf(owner, path))
      .filter(hashesTo(hash, _))
      .flatMap(bytes => Try(MptTraversals.decodeNode(bytes)).toOption.map(Loaded(owner, path, hash, bytes, _)))

  /** The children a node names by hash, with their paths: a child embedded in its node has no row of its own. */
  private def hashedChildren(of: Loaded): Seq[(Array[Byte], ByteString)] = of.node match
    case branch: BranchNode =>
      branch.children.toSeq.zipWithIndex.collect { case (HashNode(hash), i) =>
        (of.path :+ i.toByte, ByteString(hash))
      }
    case extension: ExtensionNode =>
      extension.next match
        case HashNode(hash) => Seq((of.path ++ extension.sharedKey.toArray, ByteString(hash)))
        case _              => Nil
    case _ => Nil

  // ---- choosing ------------------------------------------------------------------------------------------------------

  /** The faults of `settings` and their writes, chosen from the rows of the anchor's tries. Reads only. */
  def plan(rows: PathNodeStorage, anchor: BlockRef, settings: Settings): Plan =
    val counts = settings.counts
    if counts.total <= 0 then throw new FaultInjectionException("nothing was asked for: every count is zero")
    if !Kind.values.forall(k => counts.of(k) >= 0 && counts.of(k) <= MaxFaultsPerKind) then
      throw new FaultInjectionException(s"a count is out of range (0 to $MaxFaultsPerKind)")
    if settings.maxDepth < 1 then throw new FaultInjectionException("maxDepth must be at least 1")
    if settings.storageShare < 0.0 || settings.storageShare > 1.0 then
      throw new FaultInjectionException("storageShare must be within 0 and 1")
    val rng = new SplittableRandom(settings.seed)
    val root = loadNode(rows, None, Array.empty, anchor.stateRoot).getOrElse(
      throw new FaultInjectionException(
        s"the account trie's root row (${Hex.toHexString(anchor.stateRoot.toArray)}) of the anchor ${anchor.show} is " +
          "absent or does not hash to the anchor's root: this datadir is not sound enough to be a fault baseline"
      )
    )
    if hashedChildren(root).isEmpty then
      throw new FaultInjectionException("the account trie has no node below its root: too small to inject into")

    val touched = mutable.HashSet.empty[PositionKey] // every position a fault reads from or writes to
    val faults = Vector.newBuilder[Fault]
    val writes = Vector.newBuilder[(PositionKey, Option[ByteString])]

    /** A random walk of up to `steps` hashed hops down from `start`; `None` where a row on the way cannot be read. */
    def descend(start: Loaded, steps: Int): Option[Loaded] =
      var current = start
      var left = steps
      var dead = false
      while left > 0 && !dead do
        val kids = hashedChildren(current)
        if kids.isEmpty then left = 0
        else
          val (path, hash) = kids(rng.nextInt(kids.size))
          loadNode(rows, current.owner, path, hash) match
            case Some(next) =>
              current = next
              left -= 1
            case None => dead = true
      Option.when(!dead)(current)

    /** The storage trie's root of a contract found by random descents of the account trie. */
    def contractStorageRoot(): Loaded =
      @scala.annotation.tailrec
      def probe(left: Int): Loaded =
        if left == 0 then
          throw new FaultInjectionException(
            s"no contract with storage was found in $MaxContractProbes random descents of the account trie: run with " +
              "--storage-share 0 on a state that has none"
          )
        else
          var current = root
          var dead = false
          var leaf = Option.empty[(Array[Byte], LeafNode)]
          while !dead && leaf.isEmpty do
            current.node match
              case l: LeafNode => leaf = Some((current.path ++ l.key.toArray, l))
              case _ =>
                val kids = hashedChildren(current)
                if kids.isEmpty then dead = true
                else
                  val (path, hash) = kids(rng.nextInt(kids.size))
                  loadNode(rows, None, path, hash) match
                    case Some(next) => current = next
                    case None       => dead = true
          val found = leaf.flatMap { case (fullPath, l) =>
            Option.when(fullPath.length == 64)(fullPath).flatMap { full =>
              Account(l.value).toOption
                .filter(_.storageRoot != Account.EmptyStorageRootHash)
                .flatMap { account =>
                  val owner = Some(ByteString(HexPrefix.nibblesToBytes(full)))
                  loadNode(rows, owner, Array.empty, account.storageRoot.value)
                }
            }
          }
          found match
            case Some(storageRoot) => storageRoot
            case None              => probe(left - 1)
      probe(MaxContractProbes)

    def pick(): Option[Loaded] =
      if rng.nextDouble() < settings.storageShare then
        descend(contractStorageRoot(), rng.nextInt(settings.maxDepth + 1))
      else descend(root, 1 + rng.nextInt(settings.maxDepth))

    /** The nibble values 0 to 15 in an order the generator chose. */
    def shuffledNibbles(): Seq[Int] =
      val values = Array.tabulate(16)(identity)
      for i <- 15 to 1 by -1 do
        val j = rng.nextInt(i + 1)
        val t = values(i)
        values(i) = values(j)
        values(j) = t
      values.toSeq

    /** A position next to `target`'s that holds nothing and that no fault holds: the last nibble changed. */
    def freeSibling(target: Loaded): Option[PositionKey] =
      val last = target.path.lastOption.map(_.toInt)
      shuffledNibbles().iterator
        .filterNot(last.contains)
        .map { v =>
          val path = if target.path.isEmpty then Array(v.toByte) else target.path.init :+ v.toByte
          positionOf(target.owner, path)
        }
        .find(p => !touched.contains(p) && rows.readNoFill(p).isEmpty)

    def pickFresh(kind: Kind): (Loaded, Option[PositionKey]) =
      @scala.annotation.tailrec
      def attempt(left: Int): (Loaded, Option[PositionKey]) =
        if left == 0 then
          throw new FaultInjectionException(
            s"no position for a ${kind.label} fault was found in $MaxPicksPerFault picks: the state is too small for " +
              "the counts asked, or too damaged already"
          )
        else
          pick().filterNot(l => touched.contains(l.position)) match
            case None => attempt(left - 1)
            case Some(target) =>
              if kind == Kind.Move then
                freeSibling(target) match
                  case Some(wrong) => (target, Some(wrong))
                  case None        => attempt(left - 1)
              else (target, None)
      attempt(MaxPicksPerFault)

    for kind <- Kind.values.toSeq; _ <- 0 until counts.of(kind) do
      val (target, wrong) = pickFresh(kind)
      val position = target.position
      touched += position
      wrong.foreach(touched += _)
      val depth = target.path.length
      kind match
        case Kind.Delete =>
          writes += (position -> None)
          faults += Fault(kind, position, depth, target.hash, target.bytes.length, None, None, None)
        case Kind.Corrupt =>
          val at = rng.nextInt(target.bytes.length)
          val mask = 1 + rng.nextInt(255)
          val bytes = target.bytes.clone()
          bytes(at) = (bytes(at) ^ mask).toByte
          writes += (position -> Some(ByteString(bytes)))
          faults += Fault(
            kind,
            position,
            depth,
            target.hash,
            target.bytes.length,
            None,
            Some(ByteString(kec256(bytes))),
            Some(decodes(bytes))
          )
        case Kind.Move =>
          val to = wrong.getOrElse(throw new FaultInjectionException("a move without a place to move to"))
          writes += (position -> None)
          writes += (to -> Some(ByteString(target.bytes)))
          faults += Fault(kind, position, depth, target.hash, target.bytes.length, wrong, None, None)
    Plan(faults.result(), writes.result())

  /** Commits a plan: all its rows in one batch, with the audit debt when `oweAudit` in the same batch. */
  def apply(
      dataSource: DataSource,
      rows: PathNodeStorage,
      appState: AppStateStorage,
      plan: Plan,
      oweAudit: Boolean
  ): Unit =
    val rowWrites: Array[DataUpdate] = rows.rowUpdates(plan.writes).toArray[DataUpdate]
    val batch = DataSourceBatchUpdate(dataSource, rowWrites)
    (if oweAudit then batch.and(appState.oweAuditPass()) else batch).commitSync()

  /** Why a datadir cannot take the injection, if it cannot: the unified layout must be live, with an anchor. */
  def pathLiveProblem(appState: AppStateStorage): Option[String] =
    com.chipprbots.ethereum.db.storage.DatabaseFormat.refusalOf(appState).orElse(layoutProblem(appState))

  private def layoutProblem(appState: AppStateStorage): Option[String] =
    appState.getStateLayout() match
      case Some(StateLayout.PathLive2) =>
        if appState.getStateAnchor().isEmpty then Some("the unified layout is marked live but holds no anchor")
        else None
      case Some(other) => Some(s"the state layout is '$other', not '${StateLayout.PathLive2}'")
      case None        => Some("the datadir has no unified (path-live) state layout: it is on the hash layout")

  // ---- the manifest --------------------------------------------------------------------------------------------------

  private def hex(bytes: ByteString): String = Hex.toHexString(bytes.toArray)
  private def unhex(text: String): ByteString = ByteString(Hex.decode(text))
  private def nibbleText(path: Array[Byte]): String = path.map(n => "%x".format(n & 0xf)).mkString

  private def positionJson(position: PositionKey): JValue =
    JObject(
      "cf" -> JString(if position.owner.isEmpty then "t" else "u"),
      "owner" -> position.owner.fold[JValue](JNull)(o => JString(hex(o))),
      "hp" -> JString(hex(position.hp)),
      "path" -> JString(nibbleText(HexPrefix.decode(position.hp.toArray)._1))
    )

  private def positionOfJson(json: JValue): PositionKey =
    val owner = (json \ "owner") match
      case JString(o) => Some(unhex(o))
      case _          => None
    PositionKey(owner, unhex(textOf(json, "hp")))

  private def textOf(json: JValue, name: String): String = (json \ name) match
    case JString(s) => s
    case other      => throw new FaultInjectionException(s"manifest: '$name' is not a string (got $other)")

  private def numberOf(json: JValue, name: String): Long = (json \ name) match
    // nosemgrep: fukuii.bigint-from-untrusted (the operator's own manifest, not peer or RPC input)
    case JInt(n)  => n.toLong
    case JLong(n) => n
    case other    => throw new FaultInjectionException(s"manifest: '$name' is not an integer (got $other)")

  def toJson(manifest: Manifest): String =
    val faults: List[JValue] = manifest.faults.toList.map { f =>
      JObject(
        "kind" -> JString(f.kind.label),
        "position" -> positionJson(f.position),
        "depth" -> JInt(f.nibbleDepth),
        "originalHash" -> JString(hex(f.originalHash)),
        "originalLength" -> JInt(f.originalLength),
        "wrongPosition" -> f.wrong.fold[JValue](JNull)(positionJson),
        "injectedHash" -> f.injectedHash.fold[JValue](JNull)(h => JString(hex(h))),
        "injectedDecodes" -> f.injectedDecodes.fold[JValue](JNull)(b => JBool(b))
      )
    }
    val json = JObject(
      "tool" -> JString("fukuii cli state-fault-inject"),
      "format" -> JInt(1),
      "status" -> JString(manifest.status),
      "network" -> JString(manifest.network),
      "seed" -> JLong(manifest.seed),
      "createdAt" -> JString(manifest.createdAt),
      "anchor" -> JObject(
        "number" -> JString(manifest.anchor.number.toString),
        "hash" -> JString(hex(manifest.anchor.hash)),
        "stateRoot" -> JString(hex(manifest.anchor.stateRoot))
      ),
      "counts" -> JObject(
        "delete" -> JInt(manifest.counts.delete),
        "corrupt" -> JInt(manifest.counts.corrupt),
        "move" -> JInt(manifest.counts.move)
      ),
      "maxDepth" -> JInt(manifest.maxDepth),
      "storageShare" -> JDouble(manifest.storageShare),
      "oweAudit" -> JBool(manifest.oweAudit),
      "faults" -> JArray(faults)
    )
    JsonMethods.pretty(JsonMethods.render(json)) + "\n"

  def fromJson(text: String): Manifest =
    val json =
      try JsonMethods.parse(text)
      catch case e: Exception => throw new FaultInjectionException(s"the manifest is not JSON: ${e.getMessage}")
    if numberOf(json, "format") != 1L then
      throw new FaultInjectionException(s"manifest format ${numberOf(json, "format")} is not one this build reads")
    val anchorJson = json \ "anchor"
    val countsJson = json \ "counts"
    val faults = (json \ "faults") match
      case JArray(items) =>
        items.map { f =>
          val kind = Kind
            .parse(textOf(f, "kind"))
            .getOrElse(throw new FaultInjectionException(s"manifest: unknown fault kind in $f"))
          val wrong = (f \ "wrongPosition") match
            case JNull | JNothing => None
            case other            => Some(positionOfJson(other))
          val injectedHash = (f \ "injectedHash") match
            case JString(h) => Some(unhex(h))
            case _          => None
          val injectedDecodes = (f \ "injectedDecodes") match
            case JBool(b) => Some(b)
            case _        => None
          Fault(
            kind,
            positionOfJson(f \ "position"),
            numberOf(f, "depth").toInt,
            unhex(textOf(f, "originalHash")),
            numberOf(f, "originalLength").toInt,
            wrong,
            injectedHash,
            injectedDecodes
          )
        }
      case _ => throw new FaultInjectionException("manifest: 'faults' is not a list")
    val share = (json \ "storageShare") match
      case JDouble(d) => d
      case JInt(n)    => n.toDouble
      case _          => 0.0
    Manifest(
      status = textOf(json, "status"),
      network = textOf(json, "network"),
      seed = numberOf(json, "seed"),
      createdAt = textOf(json, "createdAt"),
      anchor = BlockRef(
        unhex(textOf(anchorJson, "hash")),
        BigInt(textOf(anchorJson, "number")),
        unhex(textOf(anchorJson, "stateRoot"))
      ),
      counts = Counts(
        numberOf(countsJson, "delete").toInt,
        numberOf(countsJson, "corrupt").toInt,
        numberOf(countsJson, "move").toInt
      ),
      maxDepth = numberOf(json, "maxDepth").toInt,
      storageShare = share,
      oweAudit = (json \ "oweAudit") == JBool(true),
      faults = faults
    )

  // ---- verifying -----------------------------------------------------------------------------------------------------

  /** What a position holds after the audit, judged against the anchor's tries as they stand now. */
  enum Outcome:

    /** The row hashes to the node that was there before the fault. */
    case Restored

    /** The row is the node the anchor's tries name there now, and the state has moved on since the fault: another node
      * than the original, and a right one.
      */
    case RestoredNewer

    /** The anchor has moved and its tries no longer have a stored node at the position. */
    case NoLongerReached

    /** The position is still a fault. */
    case Unrepaired(why: String)

    def ok: Boolean = this match
      case Unrepaired(_) => false
      case _             => true

  final case class Verdict(fault: Fault, outcome: Outcome)

  /** What the root walk found. `problems` is the first few; `problemCount` all of them. */
  final case class WalkReport(
      nodes: Long,
      accountTrieNodes: Long,
      storageTries: Long,
      problemCount: Long,
      problems: Seq[String]
  ):
    def complete: Boolean = problemCount == 0L

  final case class VerifyReport(
      manifest: Manifest,
      anchorNow: BlockRef,
      verdicts: Seq[Verdict],
      walk: Option[WalkReport],
      strayRows: Int,
      auditCleanAnchor: Option[String]
  ):
    def anchorMoved: Boolean = anchorNow != manifest.anchor
    def unrepaired: Seq[Verdict] = verdicts.filterNot(_.outcome.ok)

    /** The manifest says the faults went in, every one is gone, and the walk, when it ran, found nothing. */
    def passed: Boolean = unrepaired.isEmpty && walk.forall(_.complete) && manifest.status == "applied"

    /** Faults of the kind, and how many of them are repaired. */
    def perKind(kind: Kind): (Int, Int) =
      val ofKind = verdicts.filter(_.fault.kind == kind)
      (ofKind.size, ofKind.count(_.outcome.ok))

  val MaxProblemsListed: Int = 50

  /** Checks a stopped node's rows against a manifest: each injected position, then (when `walk`) the whole of the
    * anchor's tries. `progress` is told the node count every `progressEvery` nodes of the walk.
    */
  def verify(
      rows: PathNodeStorage,
      appState: AppStateStorage,
      manifest: Manifest,
      walk: Boolean,
      progress: Long => Unit = _ => (),
      progressEvery: Long = 1000000L
  ): VerifyReport =
    val anchor = appState.getStateAnchor().getOrElse(throw new FaultInjectionException("the datadir has no anchor"))
    val moved = anchor != manifest.anchor
    val read: PositionKey => Option[Array[Byte]] = rows.readNoFill

    def judge(fault: Fault): Outcome =
      AnchorReach.reach(anchor.stateRoot, fault.position, read) match
        case AnchorReach.Reach.Names(expected) =>
          read(fault.position) match
            case None => Outcome.Unrepaired("the row is absent")
            case Some(bytes) if !hashesTo(expected, bytes) =>
              Outcome.Unrepaired("the row does not hash to what its parent names")
            case Some(_) if expected == fault.originalHash => Outcome.Restored
            case Some(_) if moved                          => Outcome.RestoredNewer
            case Some(_) =>
              Outcome.Unrepaired("the row is a sound node that is not the original, and the anchor did not move")
        case AnchorReach.Reach.Nowhere =>
          if moved then Outcome.NoLongerReached
          else Outcome.Unrepaired("the anchor's tries do not reach the position, though the anchor has not moved")
        case AnchorReach.Reach.Unreadable(at) =>
          Outcome.Unrepaired(
            if at == fault.position then "the row is absent or unsound" else s"a row above it is unsound: ${at.show}"
          )

    val verdicts = manifest.faults.map(f => Verdict(f, judge(f)))
    val strays = manifest.faults.count(f =>
      f.kind == Kind.Move && f.wrong.exists(w => read(w).exists(bytes => hashesTo(f.originalHash, bytes)))
    )
    VerifyReport(
      manifest,
      anchor,
      verdicts,
      Option.when(walk)(rootWalk(rows, anchor, progress, progressEvery)),
      strays,
      appState.getSnapAuditCleanAnchor()
    )

  /** Reads every node the anchor's tries name, each row checked against the hash its parent holds: the account trie,
    * then the storage trie of every account that has one. A row that is absent, does not hash, or does not decode is a
    * problem, and nothing below it is read. Code is not read.
    */
  def rootWalk(
      rows: PathNodeStorage,
      anchor: BlockRef,
      progress: Long => Unit = _ => (),
      progressEvery: Long = 1000000L
  ): WalkReport =
    final case class Frame(owner: Option[ByteString], path: Array[Byte], hash: ByteString)
    val stack = mutable.ArrayBuffer.empty[Frame]
    val problems = Vector.newBuilder[String]
    var problemCount = 0L
    var nodes = 0L
    var accountNodes = 0L
    var storageTries = 0L

    def problem(text: String): Unit =
      problemCount += 1
      if problemCount <= MaxProblemsListed then problems += text

    if anchor.stateRoot != ByteString(MerklePatriciaTrie.EmptyRootHash) then
      stack += Frame(None, Array.empty, anchor.stateRoot)
    while stack.nonEmpty do
      val frame = stack.remove(stack.size - 1)
      val position = positionOf(frame.owner, frame.path)
      rows.readNoFill(position) match
        case None => problem(s"absent: ${position.show}")
        case Some(bytes) if !hashesTo(frame.hash, bytes) =>
          problem(s"does not hash to what its parent names: ${position.show}")
        case Some(bytes) =>
          Try(MptTraversals.decodeNode(bytes)).toOption match
            case None => problem(s"does not decode: ${position.show}")
            case Some(node) =>
              nodes += 1
              if frame.owner.isEmpty then accountNodes += 1
              if nodes % progressEvery == 0 then progress(nodes)
              val loaded = Loaded(frame.owner, frame.path, frame.hash, bytes, node)
              hashedChildren(loaded).foreach((path, hash) => stack += Frame(frame.owner, path, hash))
              node match
                case leaf: LeafNode if frame.owner.isEmpty =>
                  Account(leaf.value).toOption
                    .filter(_.storageRoot != Account.EmptyStorageRootHash)
                    .foreach { account =>
                      storageTries += 1
                      val owner = ByteString(HexPrefix.nibblesToBytes(frame.path ++ leaf.key.toArray))
                      stack += Frame(Some(owner), Array.empty, account.storageRoot.value)
                    }
                case _ => ()
    WalkReport(nodes, accountNodes, storageTries, problemCount, problems.result())
