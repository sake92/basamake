---
title: Basamake
description: Fast, lightweight Scala language server — navigate, write, format, run and test Scala and Java code
pagination:
  enabled: false
---

# Basamake

**Basamake** is a fast, lightweight Scala language server for everyday work.
It connects your editor to your build tool through
[BSP](https://build-server-protocol.github.io/), so you can navigate, write, format, run and
test your Scala and Java code.

> **New here?** Start with the [Getting started tutorial](/tutorials/getting-started.html),
> then read [How it works](/explanation/how-it-works.html).
> Already set up? See the [Configuration reference](/reference/configuration.html).

<video src="/images/demo.mp4" poster="/images/demo-poster.png" controls muted loop playsinline preload="metadata" aria-label="A tour of Basamake in VS Code: hover, go to definition, a quick fix, code completion, running an app and its tests"></video>

## Why Basamake?

- **Snappy** — BSP servers start lazily (nothing spawns at editor startup), dependency indexes are cached on disk and reused across sessions
- **Stable** — a small codebase with a simple concurrency model
- **Robust** — workspaces with several build tools just work; crashed build servers don't leave orphan processes behind
- See [Why Basamake?](/explanation/why-basamake.html) for the comparison with Metals and IntelliJ

## Features

| | In VS Code | Works for |
|---|---|---|
| [Go to definition](/explanation/navigation-and-indexing.html), also into dependencies and the JDK | `Ctrl+click` or `F12` | Scala, Java, `.sbt` |
| [Find references](/explanation/navigation-and-indexing.html) | `Shift+F12`, or `Ctrl+click` on a definition | Scala, Java, `.sbt` |
| [Go to implementations](/explanation/navigation-and-indexing.html#implementations) | **3 implementations** above a type or member | Scala, Java |
| [Go to the overridden member](/explanation/navigation-and-indexing.html#implementations) | **↑ Shape.area** above a member | Scala, Java |
| [File outline](/explanation/navigation-and-indexing.html#outline-and-symbol-search) | `Ctrl+Shift+O` | Scala, Java, `.sbt` |
| [Search classes and members](/explanation/navigation-and-indexing.html#outline-and-symbol-search) | `Ctrl+T` | Scala, Java, `.sbt` |
| Highlight usages | put the cursor on a name | Scala, Java, `.sbt` |
| [Types and documentation](/explanation/navigation-and-indexing.html#hover-and-completion) | hover over a name | Scala |
| [Code completion](/explanation/navigation-and-indexing.html#hover-and-completion) | type, or `Ctrl+Space` | Scala |
| [Parameter hints](/explanation/navigation-and-indexing.html#hover-and-completion) | type `(` or `,` in a call, or `Ctrl+Shift+Space` | Scala |
| [Quick fixes](/explanation/navigation-and-indexing.html#hover-and-completion): implement missing members, insert the inferred type | `Ctrl+.` | Scala |
| [Format with scalafmt](/how-tos/format-code.html) | **Format Document**, or on save | Scala, `.sbt` |
| [Run an app](/how-tos/run-an-app.html) | **▶ Run** above a main class | Scala, Java |
| [Run tests](/how-tos/run-tests.html) | **▶ Test** above a suite or a test | Scala, Java |
| Compile errors and warnings | Problems panel | whatever your build compiles |

On macOS, use `Cmd` instead of `Ctrl`, except for `Ctrl+Space`.

Not supported yet: rename refactoring and debugging.

## Site map

- [Tutorials](/tutorials/index.html)
  - [Getting started](/tutorials/getting-started.html)
- [How-to guides](/how-tos/index.html)
  - [Install Basamake and configure BSP](/how-tos/install-and-configure-bsp.html)
  - [Use the build tool only for compiling](/how-tos/build-tool-only-compiling.html)
  - [Run an app from the editor](/how-tos/run-an-app.html)
  - [Run tests from the editor](/how-tos/run-tests.html)
  - [Format code](/how-tos/format-code.html)
- [Reference](/reference/index.html)
  - [Configuration](/reference/configuration.html)
- [Explanation](/explanation/index.html)
  - [How it works](/explanation/how-it-works.html)
  - [Navigation and indexing](/explanation/navigation-and-indexing.html)
  - [Why Basamake?](/explanation/why-basamake.html)
