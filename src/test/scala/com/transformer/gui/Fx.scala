package com.transformer.gui

import javafx.animation.AnimationTimer
import javafx.application.Platform
import javafx.scene.control.{Labeled, TextInputControl}
import javafx.scene.{Node, Parent, Scene}

import java.nio.file.{Path, Paths}
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.prefs.{AbstractPreferences, Preferences, PreferencesFactory}
import scala.collection.mutable

/** What a scene smoke test needs of JavaFX, on Monocle's headless platform
  * (the target's `jvm_flags` choose it): the platform started once a JVM,
  * work run on the FX thread, waiting for a condition of the scene graph
  * from one pulse to the next with a bound (never a sleep), nodes found by
  * type, and a picture of a scene for a person to look at. Java's
  * preferences are held in memory (`MemoryPreferences`), so a test reads and
  * writes none of the user's. */
object Fx {

  @volatile private var started = false

  /** Start the platform, once a JVM, with the user's preferences out of
    * reach: Java's preferences are this JVM's, in memory. It fails if
    * something read them before it chose that. */
  def start(): Unit = synchronized {
    if (!started) {
      System.setProperty("java.util.prefs.PreferencesFactory", classOf[MemoryPreferences].getName)
      require(Preferences.userRoot().isInstanceOf[MemoryPreferences.Node],
        "Java's preferences were read before Fx.start chose memory for them")
      val up = new CountDownLatch(1)
      Platform.startup(() => up.countDown())
      Platform.setImplicitExit(false)
      require(up.await(60, TimeUnit.SECONDS), "the JavaFX platform did not start in 60 s")
      started = true
    }
  }

  /** `body` run on the FX thread, its result or what it threw here (an
    * error too: one the FX thread kept would leave the test waiting). */
  def onFx[A](body: => A): A = {
    val out = new AtomicReference[Either[Throwable, A]]()
    val done = new CountDownLatch(1)
    Platform.runLater(() => {
      out.set(try Right(body) catch { case e: Throwable => Left(e) })
      done.countDown()
    })
    if (!done.await(60, TimeUnit.SECONDS)) throw new AssertionError("the FX thread did not run a task in 60 s")
    out.get match {
      case Right(a) => a
      case Left(e) => throw e
    }
  }

  /** `body` posted to the FX thread without waiting for it: a button whose
    * action shows a modal dialog returns only once the dialog closes. */
  def later(body: => Unit): Unit = Platform.runLater(() => body)

  /** Wait for the scene's next pulse. */
  def pulse(): Unit = {
    val next = new CountDownLatch(1)
    Platform.runLater(() => new AnimationTimer {
      def handle(now: Long): Unit = { stop(); next.countDown() }
    }.start())
    if (!next.await(60, TimeUnit.SECONDS)) throw new AssertionError("no pulse in 60 s")
  }

  /** Wait, a pulse at a time, until `cond` holds on the FX thread; fail
    * naming `what` after `boundSeconds`, with how long it waited. */
  def waitFor(what: String, boundSeconds: Int = 60)(cond: => Boolean): Long = {
    val start = System.nanoTime()
    while (!onFx(cond)) {
      if (System.nanoTime() - start > boundSeconds * 1000000000L)
        throw new AssertionError(s"$what: not so after $boundSeconds s")
      pulse()
    }
    (System.nanoTime() - start) / 1000000
  }

  /** Every node under `root`, depth first: a shown window's controls have
    * their skins, so a tab not selected, a split pane's items and a scroll
    * pane's content are among their children. */
  def nodes(root: Node): Vector[Node] = {
    val out = Vector.newBuilder[Node]
    def walk(n: Node): Unit = {
      out += n
      n match {
        case p: Parent => p.getChildrenUnmodifiable.forEach(walk(_))
        case _ => ()
      }
    }
    walk(root)
    out.result()
  }

  def find[T <: Node](root: Node, cls: Class[T]): Vector[T] =
    nodes(root).collect { case n if cls.isInstance(n) => cls.cast(n) }

  /** The text every label, button and text field under `root` shows. */
  def texts(root: Node): Vector[String] = nodes(root).collect {
    case l: Labeled if l.getText != null => l.getText
    case t: TextInputControl if t.getText != null => t.getText
  }

  /** A picture of `scene` written to the test's undeclared outputs as
    * `<name>.png`, for a person to look at; no test compares it. */
  def snapshot(scene: Scene, name: String): Option[Path] =
    Option(System.getenv("TEST_UNDECLARED_OUTPUTS_DIR")).map { dir =>
      val file = Paths.get(dir).resolve(s"$name.png")
      val pixels = onFx(ChartPane.pixels(scene.snapshot(null)))
      ChartFile.writePng(pixels, file.toFile)
      file
    }
}

/** Java's preferences held in this JVM's memory, chosen by `Fx.start`
  * through `java.util.prefs.PreferencesFactory`: the job GUI's vim setting
  * and the viewer's last folder are read and written here, never in the
  * user's preferences. (`FileSystemPreferencesFactory` cannot stand in on
  * macOS, whose JDK has none of its native methods.) */
final class MemoryPreferences extends PreferencesFactory {
  def userRoot(): Preferences = MemoryPreferences.user
  def systemRoot(): Preferences = MemoryPreferences.system
}

object MemoryPreferences {
  private val user = new Node(null, "")
  private val system = new Node(null, "")

  /** One node: its values and its children, kept for the JVM's life. */
  final class Node(parent: Node, name: String) extends AbstractPreferences(parent, name) {
    private val values = mutable.LinkedHashMap.empty[String, String]
    private val children = mutable.LinkedHashMap.empty[String, Node]
    protected def putSpi(key: String, value: String): Unit = values(key) = value
    protected def getSpi(key: String): String = values.get(key).orNull
    protected def removeSpi(key: String): Unit = { val _ = values.remove(key) }
    protected def removeNodeSpi(): Unit = values.clear()
    protected def keysSpi(): Array[String] = values.keys.toArray
    protected def childrenNamesSpi(): Array[String] = children.keys.toArray
    protected def childSpi(name: String): AbstractPreferences = children.getOrElseUpdate(name, new Node(this, name))
    protected def syncSpi(): Unit = ()
    protected def flushSpi(): Unit = ()
  }
}
