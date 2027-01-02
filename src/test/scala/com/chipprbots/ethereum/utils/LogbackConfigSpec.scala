package com.chipprbots.ethereum.utils

import scala.jdk.CollectionConverters.*

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.core.ConsoleAppender
import ch.qos.logback.core.status.Status
import net.logstash.logback.encoder.LogstashEncoder
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.ShippedLogback
import com.chipprbots.ethereum.testing.Tags.*

/** The shipped `logback.xml` (B-264). Any WARN or ERROR while logback reads it makes logback print its whole
  * configuration status, about 150 lines, on every start; and the console appender's encoder follows
  * `logging.json-output`.
  */
class LogbackConfigSpec extends AnyFlatSpec with Matchers:

  private def configured(json: Boolean)(check: LoggerContext => Unit): Unit =
    ShippedLogback.read(json, level = "INFO")(check)

  private def problems(context: LoggerContext): Seq[String] =
    context.getStatusManager.getCopyOfStatusList.asScala.toSeq.filter(_.getLevel >= Status.WARN).map(_.getMessage)

  private def consoleEncoder(context: LoggerContext): Any =
    context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).getAppender("CONSOLE") match
      case console: ConsoleAppender[?] => console.getEncoder
      case other                       => fail(s"the root logger's CONSOLE appender is $other")

  "logback.xml" should "keep the disk guard's warnings whatever the root level is" taggedAs UnitTest in {
    configured(json = false) { context =>
      context.getLogger("com.chipprbots.ethereum.db.DiskGuard$").getLevel shouldBe ch.qos.logback.classic.Level.INFO
    }
  }

  it should "be read with no warning and write plain text by default" taggedAs UnitTest in {
    configured(json = false) { context =>
      problems(context) shouldBe empty
      consoleEncoder(context) shouldBe a[PatternLayoutEncoder]
    }
  }

  it should "be read with no warning and write JSON when logging.json-output is true" taggedAs UnitTest in {
    configured(json = true) { context =>
      problems(context) shouldBe empty
      consoleEncoder(context) shouldBe a[LogstashEncoder]
    }
  }
