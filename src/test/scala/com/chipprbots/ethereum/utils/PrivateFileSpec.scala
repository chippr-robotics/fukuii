package com.chipprbots.ethereum.utils

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

import scala.jdk.CollectionConverters.*

import org.apache.commons.io.FileUtils
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-1126: a file that holds a private key is its owner's alone, and is never left half-written. */
class PrivateFileSpec extends AnyFlatSpec with Matchers:

  private def withDir(test: Path => Any): Unit =
    val dir = Files.createTempDirectory("fukuii-private-file")
    try
      // The permission bits are only there to assert on a POSIX filesystem; elsewhere PrivateFile writes with the
      // defaults and says so once.
      assume(Files.getFileStore(dir).supportsFileAttributeView("posix"), "needs a POSIX filesystem")
      test(dir)
    finally FileUtils.deleteDirectory(dir.toFile)

  private def mode(path: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

  private def chmod(path: Path, perms: String): Unit =
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms))

  private def names(dir: Path): List[String] =
    val stream = Files.list(dir)
    try stream.iterator().asScala.map(_.getFileName.toString).toList.sorted
    finally stream.close()

  private def text(path: Path): String = new String(Files.readAllBytes(path), UTF_8)

  "PrivateFile.create" should "write the file for its owner only" taggedAs UnitTest in withDir { dir =>
    val file = dir.resolve("key")
    PrivateFile.create(file, "secret".getBytes(UTF_8))

    text(file) shouldBe "secret"
    mode(file) shouldBe "rw-------"
    names(dir) shouldBe List("key")
  }

  it should "refuse a name that is taken, and leave that file as it was" taggedAs UnitTest in withDir { dir =>
    val file = dir.resolve("key")
    PrivateFile.create(file, "first".getBytes(UTF_8))

    intercept[FileAlreadyExistsException](PrivateFile.create(file, "second".getBytes(UTF_8)))

    text(file) shouldBe "first"
    names(dir) shouldBe List("key")
  }

  it should "write through a symbolic link to a file that does not exist yet" taggedAs UnitTest in withDir { dir =>
    val target = Files.createDirectory(dir.resolve("volume")).resolve("node.key")
    val link = Files.createSymbolicLink(dir.resolve("node.key"), dir.relativize(target))

    PrivateFile.create(link, "secret".getBytes(UTF_8))

    Files.isSymbolicLink(link) shouldBe true
    text(target) shouldBe "secret"
    mode(target) shouldBe "rw-------"
    intercept[FileAlreadyExistsException](PrivateFile.create(link, "second".getBytes(UTF_8)))
    text(target) shouldBe "secret"
  }

  "PrivateFile.replace" should "replace the content and leave the file for its owner only" taggedAs UnitTest in withDir {
    dir =>
      val file = dir.resolve("key")
      Files.write(file, "old".getBytes(UTF_8))
      chmod(file, "rw-r--r--")

      PrivateFile.replace(file, "new".getBytes(UTF_8))

      text(file) shouldBe "new"
      mode(file) shouldBe "rw-------"
      names(dir) shouldBe List("key")
  }

  it should "replace the file a symbolic link points to, and keep the link" taggedAs UnitTest in withDir { dir =>
    val target = Files.createDirectory(dir.resolve("mounted")).resolve("key")
    Files.write(target, "old".getBytes(UTF_8))
    val link = Files.createSymbolicLink(dir.resolve("key"), target)

    PrivateFile.replace(link, "new".getBytes(UTF_8))

    Files.isSymbolicLink(link) shouldBe true
    text(target) shouldBe "new"
    mode(target) shouldBe "rw-------"
  }

  "PrivateFile.createDirectory" should "create the directory for its owner only" taggedAs UnitTest in withDir { dir =>
    val keystore = dir.resolve("data").resolve("keystore")
    PrivateFile.createDirectory(keystore)

    Files.isDirectory(keystore) shouldBe true
    mode(keystore) shouldBe "rwx------"
  }

  it should "leave an existing directory as it is" taggedAs UnitTest in withDir { dir =>
    val keystore = Files.createDirectory(dir.resolve("keystore"))
    chmod(keystore, "rwxr-xr-x")

    PrivateFile.createDirectory(keystore)

    mode(keystore) shouldBe "rwxr-xr-x"
  }

  "PrivateFile.restrict" should "take group and other access away and keep the owner's" taggedAs UnitTest in withDir {
    dir =>
      val file = dir.resolve("key")
      Files.write(file, "secret".getBytes(UTF_8))
      chmod(file, "rw-r--r--")

      PrivateFile.restrict(file, "The test key")

      mode(file) shouldBe "rw-------"
      text(file) shouldBe "secret"
  }

  it should "leave a read-only owner's file read-only" taggedAs UnitTest in withDir { dir =>
    val file = dir.resolve("key")
    Files.write(file, "secret".getBytes(UTF_8))
    chmod(file, "r--r-----")

    PrivateFile.restrict(file, "The test key")

    mode(file) shouldBe "r--------"
  }

  it should "leave the target of a symbolic link as it is" taggedAs UnitTest in withDir { dir =>
    val target = dir.resolve("mounted-secret")
    Files.write(target, "secret".getBytes(UTF_8))
    chmod(target, "rw-r--r--")
    val link = Files.createSymbolicLink(dir.resolve("key"), target)

    PrivateFile.restrict(link, "The test key")

    mode(target) shouldBe "rw-r--r--"
  }

  it should "not fail on a file that does not exist" taggedAs UnitTest in withDir { dir =>
    PrivateFile.restrict(dir.resolve("absent"), "The test key")
    names(dir) shouldBe Nil
  }
