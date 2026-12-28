package com.chipprbots.ethereum.utils

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemLoopException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** Files that hold a private key: the node key and the keystore's key files (B-1126).
  *
  * A file written here is readable and writable by its owner only (mode 0600), the mode go-ethereum gives its `nodekey`
  * and keystore files. It is written and synced under a temporary name in the same directory and then put in place, so
  * a crash never leaves a half-written key under the real name.
  *
  * A file that already exists and that its group or others can read is restricted to its owner by [[restrict]]. Unlike
  * the Engine API's JWT secret, which a consensus client run by another user may have to read, nothing else has a
  * reason to read a private key. A symbolic link is reported and left alone: its target may be a mounted secret that
  * this process must not change.
  *
  * On a filesystem with no POSIX permissions (Windows, FAT) the files are written with the directory's defaults and one
  * WARN says so.
  */
object PrivateFile extends Logger:

  private val OwnerOnly = PosixFilePermissions.fromString("rw-------")
  private val OwnerOnlyDirectory = PosixFilePermissions.fromString("rwx------")
  private val GroupAndOthers: Set[PosixFilePermission] = Set(
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.GROUP_WRITE,
    PosixFilePermission.GROUP_EXECUTE,
    PosixFilePermission.OTHERS_READ,
    PosixFilePermission.OTHERS_WRITE,
    PosixFilePermission.OTHERS_EXECUTE
  )
  private val nonPosixWarned = new AtomicBoolean(false)

  /** Creates `path` holding `bytes`, at mode 0600. Fails with [[FileAlreadyExistsException]] when the name is taken: an
    * existing key is never replaced by this method.
    */
  def create(path: Path, bytes: Array[Byte]): Unit =
    // A symbolic link to a file that does not exist yet (a key kept on another volume) is written through: the file
    // is created where the link points, and the link stays.
    val target = followLinks(path)
    val tmp = writeTemporary(target, bytes)
    try
      // Neither a link nor a plain move replaces an existing target.
      try Files.createLink(target, tmp)
      catch case e if isLinkUnsupported(e) => Files.move(tmp, target)
    finally Files.deleteIfExists(tmp)

  /** Replaces the content of `path` with `bytes`, at mode 0600, in one step where the filesystem can. Where `path` is a
    * symbolic link, the file it points to is replaced and the link stays.
    */
  def replace(path: Path, bytes: Array[Byte]): Unit =
    val target = followLinks(path)
    val tmp = writeTemporary(target, bytes)
    try
      try Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      catch case _: AtomicMoveNotSupportedException => Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
    finally Files.deleteIfExists(tmp)

  /** Creates `dir` if it is absent, at mode 0700. Missing parents get the defaults, and an existing directory is left
    * as it is.
    */
  def createDirectory(dir: Path): Unit =
    if !Files.isDirectory(dir) then
      val parent = parentOf(dir)
      Files.createDirectories(parent)
      try
        if supportsPosix(parent) then
          Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(OwnerOnlyDirectory))
        else Files.createDirectory(dir)
      catch case _: FileAlreadyExistsException if Files.isDirectory(dir) => ()

  /** Takes group and other access away from an existing file. `what` names the file in the log line, for example "the
    * node key file". Never throws: a file that cannot be restricted draws a WARN that says how to do it by hand.
    */
  def restrict(path: Path, what: String): Unit =
    try
      val widened = widenedBy(path)
      if widened.nonEmpty then
        val before = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))
        if Files.isSymbolicLink(path) then
          log.warn(
            s"$what $path is a symbolic link to a file its group or others can access ($before); " +
              "it is left as it is: restrict the file it points to"
          )
        else
          val kept = Files.getPosixFilePermissions(path).asScala.toSet.diff(widened)
          Files.setPosixFilePermissions(path, kept.asJava)
          log.info(s"$what $path was open to its group or to others ($before); it is now restricted to its owner")
    catch
      case NonFatal(e) =>
        log.warn(s"$what $path could not be restricted to its owner (${e.getMessage}); run `chmod 600 $path`")

  /** The group and other permissions set on `path`; empty where the filesystem has none. */
  private[utils] def widenedBy(path: Path): Set[PosixFilePermission] =
    if Files.exists(path) && supportsPosix(parentOf(path)) then
      Files.getPosixFilePermissions(path).asScala.toSet.intersect(GroupAndOthers)
    else Set.empty

  /** The file `path` names once its symbolic links are followed, whether or not that file exists. A chain longer than
    * the kernel's own limit is a loop.
    */
  private def followLinks(path: Path, hops: Int = 40): Path =
    if !Files.isSymbolicLink(path) then path
    else if hops == 0 then throw new FileSystemLoopException(path.toString)
    else followLinks(parentOf(path).resolve(Files.readSymbolicLink(path)).normalize(), hops - 1)

  private def writeTemporary(path: Path, bytes: Array[Byte]): Path =
    val parent = parentOf(path)
    val tmp =
      if supportsPosix(parent) then
        Files.createTempFile(parent, ".key-", ".tmp", PosixFilePermissions.asFileAttribute(OwnerOnly))
      else Files.createTempFile(parent, ".key-", ".tmp")
    try
      val channel = FileChannel.open(tmp, StandardOpenOption.WRITE)
      try
        val buffer = ByteBuffer.wrap(bytes)
        while buffer.hasRemaining do channel.write(buffer)
        channel.force(true)
      finally channel.close()
      tmp
    catch
      case e: IOException =>
        Files.deleteIfExists(tmp)
        throw e

  private def parentOf(path: Path): Path =
    Option(path.toAbsolutePath.getParent).getOrElse(Paths.get("."))

  /** A failure of `createLink` that means the filesystem cannot make hard links, as opposed to "the name exists". */
  private def isLinkUnsupported(e: Throwable): Boolean =
    e match
      case _: FileAlreadyExistsException                                         => false
      case _: UnsupportedOperationException | _: AtomicMoveNotSupportedException => true
      case _: java.nio.file.FileSystemException                                  => true
      case _                                                                     => false

  /** True on a filesystem with POSIX permissions; warns once, when not, that key files cannot be restricted there. */
  private def supportsPosix(dir: Path): Boolean =
    val posix = Files.getFileStore(dir).supportsFileAttributeView("posix")
    if !posix && nonPosixWarned.compareAndSet(false, true) then
      log.warn(
        s"The filesystem of $dir has no POSIX permissions: private key files there cannot be restricted to their " +
          "owner by fukuii; protect the directory with the operating system's own access control"
      )
    posix
