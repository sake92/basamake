---
title: Getting started
description: Install Basamake and use it in a Scala CLI project
---

# Getting started

In this tutorial, you will install Basamake, connect it to a Scala CLI project,
and try code navigation in VS Code.

You need VS Code, JDK 21 or newer, and Scala CLI.

## Install the extension

Download the latest VSIX from the
[Basamake VS Code releases page](https://github.com/sake92/basamake-vscode/releases).

In VS Code, open **Extensions**, select **...**, choose **Install from VSIX**, and
select the downloaded file.

## Create the BSP configuration

Open a terminal in your Scala CLI project and run:

```shell
scala setup-ide .
```

This creates a `.bsp` configuration that Basamake can discover.

## Open the project

Open the project directory in VS Code. If VS Code asks which language server to
use for Scala files, select **Basamake**.

Open a `.scala` file and choose **Compile on change** in the import prompt.
Basamake starts the Scala CLI build server and compiles the project.

## Look around

- `Ctrl+click` (`Cmd+click` on macOS) a local or library name to open its definition.
- `Ctrl+click` a definition to see where it is used.
- Hover over a name to see its type.
- Make a mistake and save the file. The compile error shows up in the editor.

## Run something

Add a file `Hello.scala`:

```scala
@main def hello() = println("Hello from Basamake!")
```

Once it is saved and compiled, click **▶ Run** above it. The app starts in a terminal.

Tests work the same way. Add `Hello.test.scala`, then click **▶ Test** above the suite or
above the test:

```scala
//> using test.dep org.scalameta::munit::1.0.4

class HelloTest extends munit.FunSuite {
  test("addition") {
    assertEquals(1 + 1, 2)
  }
}
```

## Next steps

- [Format code](/how-tos/format-code.html) with scalafmt
- [Connect another build tool](/how-tos/install-and-configure-bsp.html)
- See [all features](/index.html#features) and [how it works](/explanation/how-it-works.html)
