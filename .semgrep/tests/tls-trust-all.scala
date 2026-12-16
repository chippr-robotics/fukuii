// Fixture for .semgrep/rules/tls-trust-all.yml (spec 037). Not compiled: semgrep --test only parses it.
package fixture

import java.security.cert.X509Certificate
import javax.net.ssl.*

class TrustsEverything extends X509ExtendedTrustManager:
  def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
  // ruleid: fukuii.tls-trust-all
  def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
  // ruleid: fukuii.tls-trust-all
  def checkServerTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit = println(chain.length)
  def getAcceptedIssuers: Array[X509Certificate] = Array.empty

class Delegates(inner: X509ExtendedTrustManager) extends X509ExtendedTrustManager:
  // ok: fukuii.tls-trust-all
  def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = inner.checkServerTrusted(chain, authType)
  // ok: fukuii.tls-trust-all
  def checkServerTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit =
    if chain.isEmpty then throw new java.security.cert.CertificateException("empty chain")
  // ok: fukuii.tls-trust-all
  def checkServerTrusted(chain: Array[X509Certificate], authType: String, s: java.net.Socket): Unit = ???

object Settings:
  def off(p: SSLParameters): Unit =
    // ruleid: fukuii.tls-trust-all
    p.setEndpointIdentificationAlgorithm(null)
  def on(p: SSLParameters): Unit =
    // ok: fukuii.tls-trust-all
    p.setEndpointIdentificationAlgorithm("HTTPS")

  // ruleid: fukuii.tls-trust-all
  val insecure = io.netty.handler.ssl.util.InsecureTrustManagerFactory.INSTANCE

  val anyHost = new HostnameVerifier:
    // ruleid: fukuii.tls-trust-all
    def verify(host: String, session: SSLSession): Boolean = true
