package com.chipprbots.ethereum.admin

/** Where a process is in its life, as the admin surface reports it (spec 023 data-model §2).
  *
  * @param key
  *   the lower-case name in the health body's `lifecycle` field
  * @param code
  *   the value of the `fleet.lifecycle.state` gauge
  */
enum LifecycleState(val key: String, val code: Int):
  case Running extends LifecycleState("running", 0)
  case Draining extends LifecycleState("draining", 1)
  case Fenced extends LifecycleState("fenced", 2)
  case Stopping extends LifecycleState("stopping", 3)
