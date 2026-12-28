package com.chipprbots.ethereum.utils

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

/** The `state` section of the node configuration (`base/state.conf`).
  *
  * Read straight from the typesafe config, as [[StateReadCacheConfig]] is, so that the storage classes that ask do not
  * drag the whole node configuration into a unit test. A missing key is the default below.
  */
object StateLayoutConfig:

  /** The key of the guard the unified layout was developed behind (spec 018 Track C). It is shipped no more: unset, the
    * node runs on the unified layout, the only one it has. `false` is refused at start (`ConfigValidator`).
    */
  val PathLiveKey: String = "state.path-live"

  /** What a `fukuii` block says of the layout. `false` is for the specs' reference execution alone (T283). */
  def pathLiveIn(fukuii: Config): Boolean = !fukuii.hasPath(PathLiveKey) || fukuii.getBoolean(PathLiveKey)

  lazy val pathLive: Boolean =
    val root = ConfigFactory.load()
    !root.hasPath("fukuii") || pathLiveIn(root.getConfig("fukuii"))
