---
title: Install Basamake and configure BSP
description: Install the VS Code extension and connect Basamake to deder, sbt, Scala CLI, or Mill
---

# Install Basamake and configure BSP

This guide shows how to install Basamake and connect an existing project to its
build tool.

## Install the VS Code extension

Install [Basamake](https://marketplace.visualstudio.com/items?itemName=sake92.basamake-vscode)
from the VS Code Marketplace: search for **Basamake** in the **Extensions** view, or run:

```shell
code --install-extension sake92.basamake-vscode
```

The extension downloads the Basamake server for you. It needs JDK 21 or newer.

To try the latest changes, download the VSIX from the extension's
[nightly release](https://github.com/sake92/basamake-vscode/releases/tag/nightly), choose
**Extensions → ... → Install from VSIX**, and set `basamake.serverVersion` to `latest-snapshot`.

If Metals is installed, select **Basamake** when VS Code asks which language
server to use for `.scala` and `.sbt` files.

## Auto install BSP config

When you open a source file in a Deder, sbt, or Mill project that has no BSP
configuration, Basamake asks whether it should run that build tool's BSP install
command (`deder bsp install`, `sbt bspConfig`, or
`mill mill.bsp.BSP/install`). Choose **Import without compiling on change** or
**Import and compile on change**. Basamake creates the configuration and
connects using that mode, without a second prompt.

A Scala CLI project has no build file. Basamake recognizes it by `.sc` scripts and
`//> using` directives, and offers to run `scala-cli setup-ide .` in its folder.

A project inside of another build, for example an sbt project in a subfolder of a Deder project,
gets its own offer when you open one of its files.

Choose **Do not offer again** to disable the prompt for that build marker (for Scala CLI, that folder). The
choice is stored in `offerInstallBlacklist`; remove the marker from that list to
make Basamake ask again.

## Manually install BSP config

Run the command for the project's build tool from the project directory:

| Build tool | Command |
|---|---|
| sbt | `sbt bspConfig` |
| Scala CLI | `scala setup-ide .` |
| Mill | `mill mill.bsp.BSP/install` |
| deder | `deder bsp install` |

## Check logs

Runtime logs are written to `.basamake/logs/basamake.log` in the project root.
