package com.chipprbots.ethereum.utils

object VersionInfo:

  /** Produce a node name that get sent in `WireProtocol.Hello.clientId` according to Ethereum conventions.
    *
    * Check out examples on https://etcnodes.org
    *
    * e.g.
    *   - fukuii/v3.0-cd5ae33/linux-amd64/ubuntu-openjdk64bitservervm-java-11.0.9
    *   - besu/v20.10.0/linux-x86_64/oracle_openjdk-java-11
    *   - coregeth/v1.11.8-stable-305b5089/linux-amd64/go1.14.4
    *
    * Apparently ethstats expects either 4 parts or 5:
    *   - client/version/os/compiler
    *   - client/identity/version/os/compiler
    */
  def nodeName(maybeIdentity: Option[String] = None): String =
    val app =
      val name = BuildInfo.name
      val id = maybeIdentity.map("/" + _).getOrElse("")
      s"$name$id"
    val version = versionPart(BuildInfo.version, BuildInfo.gitHeadCommit)
    val os =
      val name = norm(prop("os.name"))
      val arch = norm(prop("os.arch"))
      s"$name-$arch"
    val vm =
      val vendor = norm(prop("java.vendor"))
      val vmName = norm(prop("java.vm.name"))
      val version = prop("java.version")
      s"$vendor-$vmName-java-$version"
    s"$app/$version/$os/$vm"

  /** What `fukuii --version` prints: `fukuii 1.0.12-489f79dc`. */
  def program: String = s"${BuildInfo.name} ${versionPart(BuildInfo.version, BuildInfo.gitHeadCommit).drop(1)}"

  /** `v1.0.12-489f79dc`: the version, then the commit unless the version of an unmerged build already names it. */
  private[utils] def versionPart(version: String, commit: String): String =
    if commit.isEmpty || commit == "unknown" || version.contains(commit) then s"v$version" else s"v$version-$commit"

  private def prop(name: String) =
    System.getProperty(name)

  private def norm(value: String) =
    value.toLowerCase.replaceAll("[^a-z0-9]+", "")
