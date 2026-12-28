---
title: How it works
description: The main mechanisms of Basamake — LSP to BSP bridging, lazy connections, routing, diagnostics, and shutdown
---

# How it works

Basamake sits between your editor and your build tool(s):

```diagram:mermaid
flowchart LR
    E["Editor (VS Code)"] <-->|LSP, JSON-RPC over stdio| B["Basamake"]
    B <-->|BSP, JSON-RPC| S1["sbt server"]
    B <-->|BSP, JSON-RPC| S2["Mill server"]
    B <-->|BSP, JSON-RPC| S3["scala-cli server"]
```

## BSP discovery

At startup Basamake scans the workspace (up to 10 levels deep) for `.bsp/` directories and
reads every `*.json` config inside. Each config describes one build server: its name,
launch command, and working directory.

No build server is started yet — discovery is read-only.

## Lazy connections

BSP processes stay stopped until you choose an import mode. The first editor message
targeting a build's files opens a prompt with **Don't compile on change** (the default)
and **Compile on change**. Both modes connect BSP for target metadata and navigation;
the first leaves compilation to your build tool. The choice is saved as `autoCompile`
for that connection in `.basamake/config.json`. Later sessions reuse it without asking:
the build connects on the first editor message.

Until you choose, each build server is offered once per session. Dismissing the prompt
leaves it stopped until the workspace is reloaded. Filesystem changes alone never start an unimported build.
Once imported, requests arriving while the server spawns are queued and drained when it is up.

A failed spawn is not fatal: every user action is a fresh attempt, and a crashed server is
simply restarted on the next request. No orphan processes are left behind on shutdown.

## Routing

When you open a file, Basamake finds which build server owns it. The build tools themselves
report which source roots they own (`buildTargetSources`) — that's the ground truth.
Until those arrive (right after a server connects), a bootstrap heuristic based on
directory boundaries routes requests.

## Diagnostics

Build tools publish compile errors and warnings (`PublishDiagnostics`), which Basamake
forwards to the editor. Compiles are debounced, so typing doesn't spam your build tool.

## File watching

Changes to `.bsp/*.json` files (e.g. after `sbt bspConfig`) and to `.basamake/config.json`
are picked up automatically: connections are added, removed, or reconfigured live.

## Shutdown

When the editor closes, Basamake shuts down all BSP connections and waits for them to exit,
so no build servers outlive the editor session.
