---
title: Run tests from the editor
description: Run a test suite with one click in VS Code
---

# Run tests from the editor

In VS Code, Basamake shows **▶ Test** above every test suite. Click it to save your files,
compile if needed, and run the whole suite in a terminal. If nothing has changed since the
last test run of the module,
[it starts right away](/how-tos/run-an-app.html#when-it-compiles).

![Test buttons above a suite and its tests, with the results in the terminal](/images/test.png)

These test frameworks are supported: munit, ScalaTest, utest, ZIO Test, weaver, specs2,
ScalaCheck and JUnit.

JUnit needs the adapter that build tools use on the test classpath: `junit-interface` for JUnit 4, or
`com.github.sbt.junit:jupiter-interface` for JUnit 5 and newer.

For munit, JUnit and ScalaTest suites with `test("...")`, every test has its own **▶ Test**
button too. It is missing for tests whose name is computed, such as `test(s"case $i")`, and for
tests inherited from another class or in a nested one.

If the same file belongs to several JVM build targets, Basamake asks which one to use.

## When the button does not show up

The build tool decides what is a test suite, so the button appears after the file's module
has compiled successfully once, just like
[the one for running an app](/how-tos/run-an-app.html#when-the-button-does-not-show-up).

If your build tool needs the test framework to be configured, for example with
`testFrameworks` in sbt, do that first.

## What it uses

The classpath, JVM options, environment variables, working directory and JDK all come from the
build tool. It must support the BSP `buildTarget/scalaTestClasses` and
`buildTarget/jvmTestEnvironment` requests; deder, sbt, Mill and Scala CLI do.

Only the suite or test itself runs. Settings that exist only inside the build tool, such as
`Test / testOptions` in sbt, are not applied.

Scala CLI does not report JVM options, so `//> using javaOpt` and `test.javaOpt` have no
effect here.

The tests must run on Java 11 or newer. Debugging is not supported yet.
