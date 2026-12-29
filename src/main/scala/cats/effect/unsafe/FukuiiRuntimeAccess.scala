package cats.effect.unsafe

/** The parts of Cats Effect's own runtime handling that fukuii needs and that Cats Effect keeps to its own package
  * (B-1054). `IOApp` uses them; fukuii does not run as an `IOApp`, so it reaches them here. All are in Cats Effect
  * 3.6.3 (what `Dependencies.scala` asks for) and 3.7.0 (what the classpath resolves to); `FatalErrorsSpec` runs them
  * in a child JVM, so an upgrade that changes them fails a test.
  */
object FukuiiRuntimeAccess:

  /** Makes `runtime` the global runtime, as `IOApp.main` does with its own, if nothing has used `IORuntime.global` yet.
    * Whether it did.
    */
  def installGlobal(runtime: => IORuntime): Boolean = IORuntime.installGlobal(runtime)

  /** Forgets the global runtime, as the shutdown of the one Cats Effect makes does. */
  def resetGlobal(): Unit = IORuntime.resetGlobal()

  /** Whether Cats Effect has met a fatal error in a fiber, in this JVM: it then shuts every runtime down and rethrows
    * the error (or what a callback threw while it shut them down) on the thread the fiber ran on (`IOFiber`'s
    * `onFatalFailure`). Set once and never cleared.
    */
  def fatalFailureHandled: Boolean = IORuntime.globalFatalFailureHandled.get()
