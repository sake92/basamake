<img src="docs/static/images/logo.svg" alt="Basamake logo" width="96">

# Basamake

A fast, lightweight Scala language server for everyday work: navigate, write, format, run and
test your Scala and Java code, with any build tool that speaks BSP.

📖 **[Documentation](https://sake92.github.io/basamake)** ·
🚀 **[Getting started](https://sake92.github.io/basamake/tutorials/getting-started.html)** ·
🧩 **[VS Code extension](https://github.com/sake92/basamake-vscode)**

![A tour of Basamake in VS Code: hover, go to definition, a quick fix, code completion, running an app and its tests](docs/static/images/demo.gif)

## Features

**Navigate** Scala and Java code
- go to definition, also into dependencies and the JDK
- find references, go to implementations, and jump to the overridden member
- file outline, workspace symbol search, and highlighted usages

**Write** Scala code
- hover with types and documentation, code completion and parameter hints, from the compiler your build uses
- quick fixes that implement missing members or insert the inferred type
- formatting with scalafmt, using your project's version and rules

**Build and run**
- compile errors and warnings from your build tool
- ▶ Run for main classes
- ▶ Test for munit, ScalaTest, utest, ZIO Test, weaver, specs2, ScalaCheck and JUnit

It works with [BSP](https://build-server-protocol.github.io/) build tools such as
sbt, Mill, Scala CLI and [deder](https://github.com/sake92/deder), even several in one workspace.
Build servers start only when they are needed, and indexes of dependencies are kept between sessions.

Not supported yet: rename refactoring and debugging.

## Screenshots

| | |
|---|---|
| **Run** an app<br>![Run button above a main method, with the output in the terminal](docs/static/images/run.png) | **Test** a suite, or a single test<br>![Test buttons above a suite and its tests, with the results in the terminal](docs/static/images/test.png) |
| **Hover** for types and documentation<br>![Signature and Scaladoc of a method](docs/static/images/hover.png) | **Quick fixes**<br>![Quick fix that implements missing members](docs/static/images/quick-fix.png) |
| **Implementations** and overridden members<br>![Lenses above a trait and its subclasses](docs/static/images/implementations.png) | **Doctor** shows if your setup works<br>![Basamake Doctor page](docs/static/images/doctor.png) |

## Quick start

You need VS Code and JDK 21 or newer.

1. Download the VSIX from the [extension's releases](https://github.com/sake92/basamake-vscode/releases/latest)
   and install it with **Extensions → ... → Install from VSIX**. It downloads the server for you.
2. Open your project and a Scala file. For sbt, Mill and deder, Basamake offers to set up BSP.
   For Scala CLI, run `scala setup-ide .` first.
3. Choose whether Basamake compiles on change, or leaves that to you and your build tool.

The [getting started tutorial](https://sake92.github.io/basamake/tutorials/getting-started.html)
goes through this step by step.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for the development setup.
