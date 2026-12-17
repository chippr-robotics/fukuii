// Fixture for .semgrep/rules/nosemgrep-needs-reason.yml (spec 037). Not compiled: semgrep --test only parses it.
// The bare form ("// nosemgrep" alone) suppresses its own finding under --test; run_semgrep.sh catches it with
// --disable-nosem.
package fixture

object Suppressions:
  // ruleid: fukuii.nosemgrep-needs-reason
  // nosemgrep: fukuii.tls-trust-all
  val named = 1
  // ruleid: fukuii.nosemgrep-needs-reason
  // nosemgrep: fukuii.tls-trust-all, fukuii.secret-in-log
  val twoNamed = 2
  // ok: fukuii.nosemgrep-needs-reason
  // nosemgrep: fukuii.tls-trust-all (records the certificate only)
  val explained = 3
