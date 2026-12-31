---
title: Basamake
description: Minimalistic Scala language server — fast navigation, compiler-backed editing help, and build diagnostics
pagination:
  enabled: false
---

# Basamake

**Basamake** is a minimalistic Scala language server for everyday work.
It connects your editor to one or more [BSP](https://build-server-protocol.github.io/) build servers
and gives you the essentials:

- **Go to definition** and **find references** for Scala and Java code
- **Build diagnostics** (errors, warnings) reported by your build tool
- **Multiple build tools per workspace** (sbt, Mill, scala-cli, deder, ...) — all discovered and routed automatically
- **Cached indexes** for dependency jars and JDK sources — fast startup and snappy navigation
- **Hover and completion** for Scala files, using the build target's presentation compiler

No rename refactoring. Just the tools needed to
navigate, understand, and edit Scala code — fast and stable.

> **New here?** Start with the [Getting started tutorial](/tutorials/getting-started.html),
> then read [How it works](/explanation/how-it-works.html).
> Already set up? See the [Configuration reference](/reference/configuration.html).

## Why Basamake?

- **Snappy** — BSP servers start lazily (nothing spawns at editor startup), dependency indexes are cached on disk and reused across sessions
- **Stable** — small surface area and a simple concurrency model, no heavy machinery
- **Robust** — workspaces with several build tools just work; crashed build servers don't leave orphan processes behind
- See [Why Basamake?](/explanation/why-basamake.html) for the comparison with Metals and IntelliJ

## Features

- go to definition, including into dependency jars and JDK sources
- find references, and highlight the usages of the name under the cursor
- go to implementations, with their number shown above traits, classes and members in VS Code
- go to the overridden member from a method that overrides it, in VS Code
- file outline, and search of classes and members across the workspace
- type and documentation on hover for Scala files
- code completion for Scala files
- formatting with scalafmt
- build diagnostics from BSP servers
- run Scala and Java main classes, and test suites, from VS Code
- multiple BSP servers per workspace, lazily started
- indexing progress reported to the editor while the workspace index is built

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
