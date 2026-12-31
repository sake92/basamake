---
title: Run tests from the editor
description: Run a munit or ScalaTest suite with one click in VS Code
---

# Run tests from the editor

In VS Code, Basamake shows **▶ Test** above every [munit](https://scalameta.org/munit/) and
[ScalaTest](https://www.scalatest.org/) suite. Click it to save your files, compile, and run
the whole suite in a terminal.

munit suites run with JUnit's own runner, which prints a dot for each test and details only
for the failed ones. ScalaTest lists every test.

If the same file belongs to several JVM build targets, Basamake asks which one to use.

## When the button does not show up

The build tool decides what is a test suite, so the button appears after the file's module
has compiled successfully once, just like
[the one for running an app](/how-tos/run-an-app.html#when-the-button-does-not-show-up).

## What it uses

The classpath, JVM options, environment variables, working directory and JDK all come from the
build tool. It must support the BSP `buildTarget/scalaTestClasses` and
`buildTarget/jvmTestEnvironment` requests; deder, sbt, Mill and Scala CLI do.

Scala CLI does not report JVM options, so `//> using javaOpt` and `test.javaOpt` have no
effect here.

Running a single test, debugging, and other test frameworks are not supported yet.
