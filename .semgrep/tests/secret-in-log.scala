// Fixture for .semgrep/rules/secret-in-log.yml (spec 037). Not compiled: semgrep --test only parses it.
package fixture

class KeyStore(log: Logger):
  def unlock(address: Address, passphrase: String): Unit =
    // ruleid: fukuii.secret-in-log
    log.debug(s"unlocking $address with $passphrase")
    // ok: fukuii.secret-in-log
    log.debug(s"unlocking $address (passphrase of ${passphrase.length} chars)")

  def imported(key: Key): Unit =
    // ruleid: fukuii.secret-in-log
    log.info(s"imported ${key.privateKey}")
    // ok: fukuii.secret-in-log
    log.info(s"imported ${key.address}")

  def jwt(config: EngineConfig): Unit =
    // ruleid: fukuii.secret-in-log
    log.warn("jwt secret is " + config.jwtSecret)
    // ok: fukuii.secret-in-log
    log.warn(s"jwt secret loaded: ${config.jwtSecret.nonEmpty}")

  def hex(log: Logger, signer: Signer): Unit =
    // ruleid: fukuii.secret-in-log
    log.debug(s"key ${signer.privateKey.toHex}")
    // ruleid: fukuii.secret-in-log
    log.debug("key " + Hex.toHexString(signer.privateKey))

  def enr(log: Logger, privateKey: PrivateKey): Unit =
    val changed = updateEnr(privateKey)
    // ok: fukuii.secret-in-log
    log.info(s"ENR updated: $changed")
