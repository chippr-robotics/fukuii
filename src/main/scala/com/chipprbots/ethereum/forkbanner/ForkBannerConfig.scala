package com.chipprbots.ethereum.forkbanner

import java.time.Duration

import com.typesafe.config.Config

/** `fukuii.fork-banner` (spec 036 FR-004, FR-013).
  *
  * @param enabled
  *   detect crossings at all: the banner, the catch-up lines, the countdown and the record the TUI reads
  * @param art
  *   draw the banner's art; off, the banner is its facts alone (FR-013)
  * @param liveWindow
  *   how far a crossing block's timestamp may be from the wall clock for the crossing to be live (FR-004)
  * @param countdown
  *   log the countdown lines before a fork (US4)
  * @param tuiEvent
  *   the TUI presents a live crossing as an event (FR-010, FR-013); the Chain view lists crossings either way
  * @param jsonOutput
  *   `logging.json-output`: the banner's facts go out as structured fields, without the art (FR-006)
  */
final case class ForkBannerConfig(
    enabled: Boolean = true,
    art: Boolean = true,
    liveWindow: Duration = ForkBannerConfig.DefaultLiveWindow,
    countdown: Boolean = true,
    tuiEvent: Boolean = true,
    jsonOutput: Boolean = false
)

object ForkBannerConfig:
  val DefaultLiveWindow: Duration = Duration.ofMinutes(5)

  /** From the `fukuii` section and the root configuration (for `logging.json-output`); a missing key keeps its default.
    */
  def load(fukuii: Config, root: Config): ForkBannerConfig =
    val defaults = ForkBannerConfig()
    val c =
      if fukuii.hasPath("fork-banner") then fukuii.getConfig("fork-banner")
      else com.typesafe.config.ConfigFactory.empty()
    def bool(key: String, default: Boolean) = if c.hasPath(key) then c.getBoolean(key) else default
    val window = if c.hasPath("live-window") then c.getDuration("live-window") else defaults.liveWindow
    require(!window.isNegative && !window.isZero, s"fukuii.fork-banner.live-window must be positive, not $window")
    ForkBannerConfig(
      enabled = bool("enabled", defaults.enabled),
      art = bool("art", defaults.art),
      liveWindow = window,
      countdown = bool("countdown", defaults.countdown),
      tuiEvent = bool("tui-event", defaults.tuiEvent),
      jsonOutput = root.hasPath("logging.json-output") && root.getBoolean("logging.json-output")
    )
