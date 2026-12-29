package com.chipprbots.ethereum

/** The child-JVM side of FatalErrorsSpec's startup cases (B-1054). It initialises the `App` and `Fukuii` objects, as
  * the JVM does before it calls either `main`, then runs what both mains run first, `FatalErrors.prepareProcess`, with
  * an exit that prints its code. A `READY` line says the process was let start.
  *
  * Arguments: none. The parent sets `-Dfukuii.evm.thread-stack-size` when a case needs it.
  */
object StartupProbe:

  def main(args: Array[String]): Unit =
    require(args.isEmpty, "StartupProbe takes no arguments")
    // what initialising either object does must leave IORuntime.global unused, or the mains cannot install their own
    val _ = Class.forName("com.chipprbots.ethereum.App$")
    val _ = Class.forName("com.chipprbots.ethereum.Fukuii$")
    FatalErrors.prepareProcess { code =>
      println(s"EXIT $code")
      System.out.flush()
      sys.exit(code)
    }
    println(s"INSTALLED ${FatalErrors.globalRuntimeInstalled}")
    println(s"SECOND ${FatalErrors.installGlobalRuntime()}")
    println("READY")
    System.out.flush()
    sys.exit(0)
