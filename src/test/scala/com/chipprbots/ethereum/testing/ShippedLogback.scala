package com.chipprbots.ethereum.testing

import java.nio.file.Files

import scala.jdk.CollectionConverters.*

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import com.typesafe.config.ConfigFactory

/** The `logback.xml` the node ships with, which the tests themselves do not run under. */
object ShippedLogback:

  private val keys = Seq("logging.json-output", "logging.logs-dir", "logging.logs-level", "logging.logs-file")

  /** Reads the shipped file into a fresh context, with the four `logging.*` keys it asks for set as system properties
    * (and put back afterwards), so the test's own configuration does not decide them. One at a time, as these
    * properties are the JVM's. `level` is the root level; the node's default is ERROR.
    */
  def read[A](json: Boolean = false, level: String = "ERROR")(use: LoggerContext => A): A = synchronized {
    val logsDir = Files.createTempDirectory("shipped-logback")
    val prior = keys.map(k => k -> Option(System.getProperty(k)))
    val values =
      Map(
        "logging.json-output" -> json.toString,
        "logging.logs-dir" -> logsDir.toString,
        "logging.logs-level" -> level,
        "logging.logs-file" -> "spec"
      )
    values.foreach { case (k, v) => System.setProperty(k, v) }
    ConfigFactory.invalidateCaches()
    val context = new LoggerContext()
    try
      val configurator = new JoranConfigurator()
      configurator.setContext(context)
      val shipped = getClass.getResource("/logback.xml")
      require(shipped != null, "no logback.xml on the classpath")
      configurator.doConfigure(shipped)
      use(context)
    finally
      context.stop()
      prior.foreach {
        case (k, Some(v)) => System.setProperty(k, v)
        case (k, None)    => System.clearProperty(k)
      }
      ConfigFactory.invalidateCaches()
      Files.list(logsDir).iterator().asScala.foreach(Files.delete)
      Files.delete(logsDir)
  }

  /** Those of `events` that a node with the shipped file and its default level writes. The levels are read from the
    * file for the name each event was really logged under.
    */
  def shown(events: List[ILoggingEvent]): List[ILoggingEvent] =
    read()(context => events.filter(e => context.getLogger(e.getLoggerName).isEnabledFor(e.getLevel)))
