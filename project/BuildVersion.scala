import java.io.File
import scala.sys.process.Process
import scala.util.Try

/** The build's version, from scripts/version/version.sh, which holds the rule and its tests.
  *
  * Without the script, bash or git (a source archive, a Docker layer that copied only the build files, Windows without
  * bash) the version is `<line>-unknown`: never a plain number that could pass for a release.
  */
object BuildVersion {
  def apply(line: String, root: File): String = {
    val script = new File(root, "scripts/version/version.sh")
    val printed =
      if (script.isFile) Try(Process(Seq("bash", "scripts/version/version.sh"), root).!!.trim).toOption else None
    printed.filter(v => v.matches("""\d+\.\d+\.\d+(-[0-9A-Za-z-]+)?""")).getOrElse(s"$line-unknown")
  }
}
