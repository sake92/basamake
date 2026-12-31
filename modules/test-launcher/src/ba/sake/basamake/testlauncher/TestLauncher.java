package ba.sake.basamake.testlauncher;

import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import sbt.testing.AnnotatedFingerprint;
import sbt.testing.EventHandler;
import sbt.testing.Fingerprint;
import sbt.testing.Framework;
import sbt.testing.Logger;
import sbt.testing.Runner;
import sbt.testing.Selector;
import sbt.testing.Status;
import sbt.testing.SubclassFingerprint;
import sbt.testing.SuiteSelector;
import sbt.testing.Task;
import sbt.testing.TaskDef;

/**
 * Runs one test suite through sbt's test-interface, which all Scala test frameworks implement.
 * Runs in the tested project's JVM, so it must not depend on Scala or anything else there.
 *
 * <p>Arguments: the class of the framework, the class of the suite, then options for the framework.
 * Exits with 1 when a test fails and 2 when the suite cannot be run.
 */
public final class TestLauncher {

  public static void main(String[] args) {
    int exitCode;
    try {
      exitCode = run(args[0], args[1], Arrays.copyOfRange(args, 2, args.length));
    } catch (Throwable e) {
      Throwable cause = e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
      System.err.println("Cannot run the tests:");
      cause.printStackTrace();
      exitCode = 2;
    }
    System.out.flush();
    System.err.flush();
    // frameworks can leave threads behind
    System.exit(exitCode);
  }

  private static int run(String frameworkClass, String suite, String[] options) throws Exception {
    ClassLoader loader = TestLauncher.class.getClassLoader();
    Framework framework = (Framework) Class.forName(frameworkClass, true, loader).getDeclaredConstructor().newInstance();
    Fingerprint fingerprint = null;
    for (Fingerprint candidate : framework.fingerprints()) {
      if (matches(candidate, suite, loader)) {
        fingerprint = candidate;
        break;
      }
    }
    if (fingerprint == null) {
      System.err.println(suite + " is not a " + framework.name() + " suite.");
      return 2;
    }

    AtomicBoolean failed = new AtomicBoolean();
    AtomicInteger tests = new AtomicInteger();
    EventHandler handler = event -> {
      tests.incrementAndGet();
      if (event.status() == Status.Failure || event.status() == Status.Error) failed.set(true);
    };
    Runner runner = framework.runner(options, new String[0], loader);
    TaskDef definition = new TaskDef(suite, fingerprint, true, new Selector[] {new SuiteSelector()});
    execute(runner.tasks(new TaskDef[] {definition}), handler, new Logger[] {new ConsoleLogger()});
    String summary = runner.done();
    if (summary != null && !summary.trim().isEmpty()) System.out.println(summary);
    if (tests.get() == 0) System.out.println("No tests were run.");
    return failed.get() ? 1 : 0;
  }

  private static void execute(Task[] tasks, EventHandler handler, Logger[] loggers) {
    for (Task task : tasks) execute(task.execute(handler, loggers), handler, loggers);
  }

  private static boolean matches(Fingerprint fingerprint, String suite, ClassLoader loader) {
    try {
      if (fingerprint instanceof SubclassFingerprint) {
        SubclassFingerprint f = (SubclassFingerprint) fingerprint;
        Class<?> suiteClass = suiteClass(suite, f.isModule(), loader);
        return suiteClass != null && Class.forName(f.superclassName(), false, loader).isAssignableFrom(suiteClass);
      }
      if (fingerprint instanceof AnnotatedFingerprint) {
        AnnotatedFingerprint f = (AnnotatedFingerprint) fingerprint;
        // JUnit 5's adapter names no real annotation, as it looks for the tests itself
        if (f.annotationName().equals(f.getClass().getName())) return true;
        Class<?> suiteClass = suiteClass(suite, f.isModule(), loader);
        return suiteClass != null && isAnnotated(suiteClass, f.annotationName());
      }
      return false;
    } catch (ClassNotFoundException e) {
      return false; // a style of the framework that is not on the classpath
    }
  }

  /** Null when the suite is a class but an object is wanted, or the other way around. */
  private static Class<?> suiteClass(String suite, boolean isModule, ClassLoader loader) throws ClassNotFoundException {
    if (isModule) return Class.forName(suite + "$", false, loader);
    Class<?> res = Class.forName(suite, false, loader);
    // an object also has a class with only static forwarders, which cannot be instantiated
    return res.getDeclaredConstructors().length == 0 ? null : res;
  }

  /** On the class, a parent, or one of their methods, as in JUnit. */
  private static boolean isAnnotated(Class<?> suite, String annotation) {
    for (Class<?> c = suite; c != null; c = c.getSuperclass()) {
      if (hasAnnotation(c.getDeclaredAnnotations(), annotation)) return true;
      for (var method : c.getDeclaredMethods()) if (hasAnnotation(method.getDeclaredAnnotations(), annotation)) return true;
    }
    return false;
  }

  private static boolean hasAnnotation(java.lang.annotation.Annotation[] annotations, String name) {
    for (var a : annotations) if (a.annotationType().getName().equals(name)) return true;
    return false;
  }

  private static final class ConsoleLogger implements Logger {
    /** The original: JUnit 5's adapter replaces System.out while a test runs, and logs what is printed there. */
    private final PrintStream out = System.out;

    @Override public boolean ansiCodesSupported() { return System.getenv("NO_COLOR") == null; }
    @Override public void error(String msg) { out.println(msg); }
    @Override public void warn(String msg) { out.println(msg); }
    @Override public void info(String msg) { out.println(msg); }
    @Override public void debug(String msg) {}
    @Override public void trace(Throwable t) { t.printStackTrace(out); }
  }
}
