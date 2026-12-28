package ba.sake.basamake.util

import java.util.regex.Pattern
import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.spi.ILoggingEvent

/** Log layout that prints files under `workspace` relative to it, whether they
  * appear as plain paths or `file:` URIs. Done here, not at each log call, so
  * exception messages and build server output are covered too.
  * The workspace root itself and paths outside it are left as they are. */
private[util] final class WorkspaceRelativeLayout(workspace: os.Path) extends PatternLayout {

  private val workspacePrefix: Pattern = {
    val uriPath = workspace.toNIO.toUri.getRawPath.stripSuffix("/")
    val uri = s"file:(?://)?${Pattern.quote(uriPath)}/"
    val plain = s"${Pattern.quote(workspace.toString)}[/\\\\]"
    // lookbehind: don't match in the middle of a longer path;
    // lookahead: keep the root itself, e.g. the target id `file:/ws/?id=main`
    Pattern.compile(s"(?<![\\w.~%/\\\\-])(?:$uri|$plain)(?=[^\\s?#,;:)\\]}'\"])")
  }

  override def doLayout(event: ILoggingEvent): String = relativize(super.doLayout(event))

  private[util] def relativize(text: String): String =
    workspacePrefix.matcher(text).replaceAll("")
}
