package com.chipprbots.ethereum.blockchain.sync

import com.chipprbots.ethereum.TestInstanceConfigProvider
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages

/** [[EphemBlockchainTestSetup]] on the state layout `pathLive` names (`fukuii.state.path-live`): the `statePathLive`
  * override GenesisCommitSpec, ImportOnPositionsSpec and EthProofPositionStoreSpec use, as one mix-in for the fixtures
  * of spec 018 C9a, whose tests run under both values (tasks.md T312).
  */
trait EphemOnLayout extends EphemBlockchainTestSetup:

  /** False: the hash layout. True: the unified, position-keyed layout. */
  def pathLive: Boolean

  override lazy val storagesInstance: EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
    val guard = pathLive
    new EphemDataSourceComponent
      with LocalPruningConfigBuilder
      with Storages.DefaultStorages
      with TestInstanceConfigProvider:
      override protected def statePathLive: Boolean = guard

  // The fixture is on the layout it names: its storages have the position store exactly on the unified layout, which
  // is what the node's reader takes for "the state is held in place" (BlockchainReader.holdsStateInPlace).
  assert(
    storagesInstance.storages.pathStateStorage.isDefined == pathLive,
    s"the fixture asked for ${EphemOnLayout.name(pathLive)} and is not on it"
  )

object EphemOnLayout:

  /** Both values, the hash layout first. */
  val Both: Seq[Boolean] = Seq(false, true)

  /** How a test names its layout: appended to each test's name, so a run counts each layout's cases. */
  def name(pathLive: Boolean): String = if pathLive then "[unified layout]" else "[hash layout]"
