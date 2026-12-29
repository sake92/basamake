---
title: Run an app from the editor
description: Start a Scala or Java main class with one click in VS Code
---

# Run an app from the editor

In VS Code, Basamake shows **▶ Run** above every main class in Scala and Java
files. Click it to save your files, compile, and start the app in a terminal,
where you can type input and stop it with `Ctrl+C`.

If the same file belongs to several JVM build targets, for example two Scala
versions, Basamake asks which one to run. Scala.js and Scala Native targets are
not offered.

## When the button does not show up

The build tool decides what is a main class, so the button appears only after
the file's module has compiled successfully once. Basamake remembers it, so the
next time you open the project the button is there right away. A new main class
gets its button after the next successful compile.

If you chose **Don't compile on change**, the button appears after your build
tool compiles. Clicking it always compiles, even in this mode.

## What it uses

The classpath, JVM options, environment variables, working directory and JDK all
come from the build tool, so change them there. Your build tool must support
the BSP `buildTarget/jvmRunEnvironment` request; deder, sbt, Mill and Scala CLI do.

The app must run on Java 11 or newer.

Debugging and program arguments are not supported yet.
