package ba.sake.basamake.lsp

import java.util.concurrent.{CompletableFuture, CopyOnWriteArrayList}
import scala.jdk.CollectionConverters.*
import org.eclipse.lsp4j.*
import org.eclipse.lsp4j.services.LanguageClient

/** The single reusable LanguageClient for lsp tests. Captures diagnostics,
  * log messages and progress; replaces the old fakeClient / capturingClient /
  * progressClient triple.
  *
  * @param buildServerLogs added to the error when the build server cannot be started
  * @param reconnectGraceMs how long a failed connection may take to be retried */
final class TestLanguageClient(buildServerLogs: () => String = () => "", reconnectGraceMs: Long = 10_000) extends LanguageClient {

  private val lock = new Object
  private var diagByUri = Map.empty[String, List[Diagnostic]]
  private var publishCountByUri = Map.empty[String, Int]          // NEW
  private val messages = new CopyOnWriteArrayList[MessageParams]()
  private val messageRequests = new CopyOnWriteArrayList[ShowMessageRequestParams]()
  @volatile private var messageRequestResponseTitle: Option[String] = None
  private val progress = new CopyOnWriteArrayList[ProgressParams]()

  override def publishDiagnostics(p: PublishDiagnosticsParams): Unit = lock.synchronized {
    val ds = Option(p.getDiagnostics).map(_.asScala.toList).getOrElse(Nil)
    diagByUri = diagByUri.updated(p.getUri, ds)
    publishCountByUri = publishCountByUri.updated(p.getUri, publishCountByUri.getOrElse(p.getUri, 0) + 1)
    lock.notifyAll()
  }
  override def telemetryEvent(x: Any): Unit = ()
  val shownMessages = new CopyOnWriteArrayList[MessageParams]()
  override def showMessage(p: MessageParams): Unit = shownMessages.add(p)
  /** (method, options) */
  val registrations = new CopyOnWriteArrayList[(String, Object)]()
  override def registerCapability(p: RegistrationParams): CompletableFuture[Void] = {
    p.getRegistrations.forEach(r => registrations.add((r.getMethod, r.getRegisterOptions)))
    CompletableFuture.completedFuture(null)
  }
  override def showMessageRequest(p: ShowMessageRequestParams): CompletableFuture[MessageActionItem] = {
    messageRequests.add(p)
    val response = messageRequestResponseTitle.flatMap { title =>
      p.getActions.asScala.find(_.getTitle == title)
    }.orNull
    CompletableFuture.completedFuture(response)
  }
  override def refreshCodeLenses(): CompletableFuture[Void] = {
    codeLensRefreshes.incrementAndGet()
    CompletableFuture.completedFuture(null)
  }
  val codeLensRefreshes = new java.util.concurrent.atomic.AtomicInteger()
  override def logMessage(p: MessageParams): Unit = {
    messages.add(p)
    val message = p.getMessage
    if (message.startsWith("Failed to connect to ")) connectFailure = Some((System.currentTimeMillis(), message))
    else if (message.startsWith("Connecting to ") || message.startsWith("Connected to ")) connectFailure = None
  }

  /** When and why connecting failed; None again once it is retried. */
  @volatile private var connectFailure: Option[(Long, String)] = None

  /** Throws when the build server did not start and nothing is retrying: whatever a test
    * waits for would never come. */
  def requireBuildServer(): Unit = connectFailure.foreach { (failedAt, message) =>
    if (System.currentTimeMillis() - failedAt > reconnectGraceMs) throw new AssertionError(s"$message\n${buildServerLogs()}")
  }
  override def createProgress(p: WorkDoneProgressCreateParams): CompletableFuture[Void] =
    CompletableFuture.completedFuture(null)
  override def notifyProgress(p: ProgressParams): Unit = progress.add(p)
  override def applyEdit(p: ApplyWorkspaceEditParams): CompletableFuture[ApplyWorkspaceEditResponse] =
    CompletableFuture.completedFuture(new ApplyWorkspaceEditResponse(false))

  def diagnosticsFor(uri: String): List[Diagnostic] = lock.synchronized(diagByUri.getOrElse(uri, Nil))
  def loggedMessages: List[MessageParams] = messages.asScala.toList
  def shownMessageRequests: List[ShowMessageRequestParams] = messageRequests.asScala.toList
  def respondToMessageRequestsWith(title: String): Unit = messageRequestResponseTitle = Some(title)
  def progressNotifications: List[ProgressParams] = progress.asScala.toList

  /** Waits until a NEW (post-call) Info logMessage starting with "Compiled"
    * arrives — BspManager.onTaskFinish forwards an Info log for a successful
    * BSP compile (statusCode OK). Diagnostics alone can't mark completion:
    * scala-cli's BSP republishes an empty reset when it retries a failed task,
    * so an empty diagnostics state does NOT mean "compile finished". */
  def awaitCompileSucceeded(timeoutSec: Long = 120): Unit = {
    val startIdx = messages.size()
    val deadline = System.currentTimeMillis() + timeoutSec * 1000
    def newMsgs: List[MessageParams] = messages.asScala.toList.drop(startIdx)
    while (System.currentTimeMillis() < deadline) {
      if (newMsgs.exists(m => m.getType == MessageType.Info && m.getMessage.startsWith("Compiled"))) return
      requireBuildServer()
      Thread.sleep(100)
    }
    throw new AssertionError(
      s"awaitCompileSucceeded: no successful compile message within ${timeoutSec}s; " +
        s"new messages: ${newMsgs.map(m => s"[${m.getType}] ${m.getMessage}").mkString(" | ")}")
  }

  /** Waits (deadline-bounded) until diagnostics for `uri` satisfy `predicate`
    * AND at least `minPublishCount` publishDiagnostics batches were received
    * for the uri. minPublishCount>0 guards against `_.isEmpty` passing
    * vacuously before any compile has published anything. */
  def awaitDiagnostics(uri: String, predicate: List[Diagnostic] => Boolean, timeoutSec: Long = 30,
                       minPublishCount: Int = 0): List[Diagnostic] = {
    val deadline = System.currentTimeMillis() + timeoutSec * 1000
    lock.synchronized {
      def ready: Boolean =
        publishCountByUri.getOrElse(uri, 0) >= minPublishCount && predicate(diagByUri.getOrElse(uri, Nil))
      while (!ready && System.currentTimeMillis() < deadline) {
        requireBuildServer()
        val remaining = deadline - System.currentTimeMillis()
        if (remaining > 0) lock.wait(math.min(remaining, 200L))
      }
      if (ready) diagByUri.getOrElse(uri, Nil)
      else throw new AssertionError(
        s"awaitDiagnostics($uri): condition not met within ${timeoutSec}s " +
          s"(publishes seen: ${publishCountByUri.getOrElse(uri, 0)}, min required: $minPublishCount); " +
          s"last seen: ${diagByUri.getOrElse(uri, Nil).size} diagnostic(s)")
    }
  }
}
