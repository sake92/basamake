---
title: Run an app from the editor
description: Start a Scala or Java main class with one click in VS Code
---

# Run an app from the editor

In VS Code, Basamake shows **▶ Run** above every main class in Scala and Java
files. Click it to save your files, compile if needed, and start the app in a terminal,
where you can type input and stop it with `Ctrl+C`.

![Run button above a main method, with the output in the terminal](/images/run.png)

Scala CLI scripts (`.sc` files) have it at the top of the file.

If the same file belongs to several JVM build targets, for example two Scala
versions, Basamake asks which one to run. Scala.js and Scala Native targets are
not offered.

## Pass program arguments

Click **Run with args...** next to **▶ Run**, or run **Basamake: Run with Arguments...**
from the Command Palette, and type the arguments. Quote the ones with spaces: `--name "Ada Lovelace"`.
Basamake suggests the same arguments the next time. **▶ Run** starts the app without arguments.

## When the button does not show up

The build tool decides what is a main class, so the button appears only after
the file's module has compiled successfully once. Basamake remembers it, so the
next time you open the project the button is there right away. A new main class
gets its button after the next successful compile.

If you chose **Don't compile on change**, the button appears after your build
tool compiles. Clicking it compiles if needed, even in this mode.

## When it compiles

The first run of a module compiles it and remembers how to start it. If nothing has
changed since, the next run starts right away, even if you have just reopened the
project and the build tool is not ready yet. Basamake compiles again when a source,
resource, build file or JAR of the module or of the modules it depends on has changed.

Some changes are not noticed, such as inputs of source generators that are outside of
the source folders, or environment variables that your build reads. Save any
source file of the module to make the next run compile.

The remembered settings, including environment variables set by the build tool, are in
the `.basamake` folder, in a file that only you can read. Keep `.basamake` out of git.

## What it uses

The classpath, JVM options, environment variables, working directory and JDK all
come from the build tool, so change them there. Your build tool must support
the BSP `buildTarget/jvmRunEnvironment` request; deder, sbt, Mill and Scala CLI do.

The app must run on Java 11 or newer.

Debugging is not supported yet.
