package com.chipprbots.ethereum.vm

import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.spi.ToolProvider

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** Spec 039 FR-005 and FR-007 (contracts/live-pc-gas.md §2, §4), checked on what the compiler produced.
  *
  * `ProgramState.pc` and `ProgramState.gas` are `var`s so that an instruction which only changes the stack can advance
  * them without building a new state. Scala cannot give a `var` a narrower setter than getter, so nothing in the
  * language stops any code from assigning them. This spec does:
  *   - no class other than `ProgramState` refers to either setter (`gas_=`, `pc_=`): a class file that calls one has
  *     its name in its constant pool;
  *   - inside `ProgramState`, only the constructor, the two setters and the three in-place mutators write either field;
  *   - only the instructions FR-004 lists call a mutator, and the ones that step in place after an effect of their own
  *     (`InPlaceStepOp`) are exactly the ones named here;
  *   - no tracer, and no class nested in one, has a field that holds a `ProgramState`: `nextState` may be the live
  *     state, valid during the hook only.
  */
class LivePcGasRatchetSpec extends AnyFunSuite with Matchers:

  private val setters = Seq("gas_$eq", "pc_$eq")
  private val mainClasses: Path =
    Paths.get(classOf[ProgramState[?, ?]].getProtectionDomain.getCodeSource.getLocation.toURI)
  private val programStateClass = "com/chipprbots/ethereum/vm/ProgramState.class"

  private def classFiles: Seq[Path] =
    val stream = Files.walk(mainClasses)
    try stream.iterator().asScala.filter(p => p.toString.endsWith(".class")).toList
    finally stream.close()

  /** Whether the class file has `name` as a whole UTF-8 constant: tag 1, a two-byte length, then the bytes. */
  private def hasUtf8Constant(bytes: Array[Byte], name: String): Boolean =
    val needle = Array[Byte](1, (name.length >> 8).toByte, name.length.toByte) ++ name.getBytes(StandardCharsets.UTF_8)
    bytes.indexOfSlice(needle) >= 0

  test("the compiled classes are a directory this spec can read", UnitTest, VMTest) {
    Files.isDirectory(mainClasses) shouldBe true
    Files.isRegularFile(mainClasses.resolve(programStateClass)) shouldBe true
    // The detector sees what it looks for: ProgramState itself declares both setters.
    val own = Files.readAllBytes(mainClasses.resolve(programStateClass))
    setters.foreach(s => withClue(s)(hasUtf8Constant(own, s) shouldBe true))
  }

  test("no class but ProgramState refers to the pc or gas setter", UnitTest, VMTest) {
    val offenders = for
      file <- classFiles
      if mainClasses.relativize(file).toString.replace('\\', '/') != programStateClass
      bytes = Files.readAllBytes(file)
      setter <- setters
      if hasUtf8Constant(bytes, setter)
    yield s"${mainClasses.relativize(file)} refers to $setter"
    withClue(
      "pc and gas are assigned only by ProgramState.advanceInPlace, advanceInPlaceConst and jumpInPlace (spec 039 contracts/live-pc-gas.md §2); " +
        "a class with a `var gas` or `var pc` of its own also lands here and needs another name: "
    )(offenders shouldBe empty)
  }

  test(
    "inside ProgramState only the constructor, the setters and the three mutators write pc or gas",
    UnitTest,
    VMTest
  ) {
    val javap = ToolProvider.findFirst("javap")
    if javap.isEmpty && sys.env.contains("CI") then fail("CI's JVM has no javap: this check needs a JDK")
    assume(javap.isPresent, "javap is not available in this JVM (a JRE): the check runs on a JDK, as CI's is")
    val out = new StringWriter
    val err = new StringWriter
    val rc = javap.get.run(
      new PrintWriter(out),
      new PrintWriter(err),
      "-c",
      "-p",
      mainClasses.resolve(programStateClass).toString
    )
    withClue(err.toString)(rc shouldBe 0)

    val write = """(putfield\s.*//\s*Field (gas|pc):)|(invoke\w+\s.*//\s*Method (gas|pc)_\$eq:)""".r
    val writers = scala.collection.mutable.LinkedHashSet.empty[String]
    var method = ""
    for line <- out.toString.linesIterator do
      // A member's header is indented two spaces and ends in `;`; its instructions are indented further.
      if line.startsWith("  ") && !line.startsWith("   ") && line.trim.endsWith(";") then method = line.trim
      else if write.findFirstIn(line).isDefined then writers += method

    def named(header: String): String =
      val beforeArgs = header.takeWhile(_ != '(')
      beforeArgs.substring(beforeArgs.lastIndexOf(' ') + 1)
    val names = writers.map(named).toSet
    val allowed = Set(
      "com.chipprbots.ethereum.vm.ProgramState",
      "gas_$eq",
      "pc_$eq",
      "advanceInPlace",
      "jumpInPlace",
      "advanceInPlaceConst"
    )
    withClue(s"methods that write pc or gas: ${writers.mkString("; ")}: ")((names -- allowed) shouldBe empty)
    // The detector found the writes it is there to find.
    names should contain("advanceInPlace")
    names should contain("jumpInPlace")
    names should contain("advanceInPlaceConst")
  }

  test(
    "only the stack-only, step-in-place and immediate stack instructions, JUMP and JUMPI advance in place",
    UnitTest,
    VMTest
  ) {
    // Spec 039 S3 added `advanceInPlaceConst`; its only caller is `StackOnlyOp.execConstGas`. `OpCode.execute`
    // calls that, never a mutator, so `OpCode` is not in the set below.
    val mutators = Seq("advanceInPlace", "jumpInPlace", "advanceInPlaceConst")
    val callers = (for
      file <- classFiles
      bytes = Files.readAllBytes(file)
      if mutators.exists(hasUtf8Constant(bytes, _))
    yield mainClasses
      .relativize(file)
      .toString
      .replace('\\', '/')
      .stripPrefix("com/chipprbots/ethereum/vm/")
      .stripSuffix(".class")).toSet
    // FR-004. A new caller is a new in-place instruction: it needs the rules of contracts/live-pc-gas.md §3 and §5,
    // rows in InPlaceInstructionSpec, and a review by beacon and forge.
    callers shouldBe Set("ProgramState", "StackOnlyOp", "JUMP$", "JUMPI$", "ImmediateStackOp", "InPlaceStepOp")
    // and the 64-bit one is StackOnlyOp's alone: JUMP, JUMPI and the immediate instructions pay through the BigInt path
    val constCallers = classFiles
      .filter(file => hasUtf8Constant(Files.readAllBytes(file), "advanceInPlaceConst"))
      .map(_.getFileName.toString.stripSuffix(".class"))
      .toSet
    constCallers shouldBe Set("ProgramState", "StackOnlyOp")
  }

  test("the instructions that step in place after an effect are exactly the reviewed ones", UnitTest, VMTest) {
    // The scan above sees the trait that calls the mutator, not who mixes it in. A new name here needs the rules of
    // contracts/live-pc-gas.md §5b, rows in InPlaceInstructionSpec, and a review by beacon and forge.
    val loader = getClass.getClassLoader
    val vmClasses = classFiles
      .map(mainClasses.relativize(_).toString.replace('\\', '/').stripSuffix(".class"))
      .filter(_.startsWith("com/chipprbots/ethereum/vm/"))
      .map(n => Class.forName(n.replace('/', '.'), false, loader))
    val concrete = vmClasses
      .filter(c => classOf[InPlaceStepOp].isAssignableFrom(c) && !java.lang.reflect.Modifier.isAbstract(c.getModifiers))
    // Whatever the operands: only SSTORE has a state-gas charge or a slot to attribute one to (§5b).
    concrete
      .filter(_.getDeclaredMethods.exists(m => m.getName == "stateGasDelta" || m.getName == "stateGasSlot"))
      .map(_.getSimpleName) shouldBe Seq("SSTORE$")
    val implementers = concrete
      .map(_.getName.split('.').last)
      .toSet
    implementers shouldBe Set(
      // memory, and what is read into the stack or memory
      "SHA3$",
      "CALLDATALOAD$",
      "CALLDATACOPY$",
      "CODECOPY$",
      "RETURNDATACOPY$",
      "MLOAD$",
      "MSTORE$",
      "MSTORE8$",
      "MCOPY$",
      "BLOCKHASH$",
      "SELFBALANCE$",
      "BASEFEE$",
      "BLOBHASH$",
      "BLOBBASEFEE$",
      "TLOAD$",
      // the warm sets
      "BALANCE$",
      "EXTCODEHASH$",
      "EXTCODESIZE$",
      "EXTCODECOPY$",
      "SLOAD$",
      // storage, transient storage, logs
      "SSTORE$",
      "TSTORE$",
      "LOG0$",
      "LOG1$",
      "LOG2$",
      "LOG3$",
      "LOG4$"
    )
  }

  test("no tracer has a field that holds a ProgramState", UnitTest, VMTest) {
    val loader = getClass.getClassLoader
    val tracerType = classOf[ExecutionTracer]
    val marker = "com/chipprbots/ethereum/vm/ExecutionTracer"
    val tracers = for
      file <- classFiles
      if hasUtf8Constant(Files.readAllBytes(file), marker)
      name = mainClasses.relativize(file).toString.replace('\\', '/').stripSuffix(".class").replace('/', '.')
      cls = Class.forName(name, false, loader)
      if tracerType.isAssignableFrom(cls) && cls != tracerType
    yield cls
    (tracers.map(_.getSimpleName) should contain).allOf("StructLogTracer", "CallTracer", "VmTracer", "PrestateTracer")
    // A tracer's own nested classes and companion as well (`VmTracer$VmOp`): a state kept in a record a tracer keeps
    // is a state kept. A state captured by a closure is not a field and is not seen here.
    val nested = for
      tracer <- tracers
      file <- classFiles
      name = mainClasses.relativize(file).toString.replace('\\', '/').stripSuffix(".class").replace('/', '.')
      if name.startsWith(tracer.getName + "$")
    yield Class.forName(name, false, loader)
    val holders = for
      cls <- (tracers ++ nested).distinct
      field <- cls.getDeclaredFields.toSeq
      if field.getGenericType.getTypeName.contains("ProgramState")
    yield s"${cls.getName}.${field.getName}: ${field.getGenericType.getTypeName}"
    withClue("a tracer reads what it needs inside the hook (spec 039 contracts/live-pc-gas.md §4): ")(
      holders shouldBe empty
    )
  }
