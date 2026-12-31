---
title: Find out why something does not work
description: Check your setup with Basamake Doctor in VS Code
---

# Find out why something does not work

In VS Code, run **Basamake: Doctor** from the Command Palette. It shows:

- the Java and Basamake server that are used, and whether the server is running
- whether `.basamake/config.json` can be read
- your build servers: connected, not started yet, disabled, or failed and why
- for each module, its Scala version, whether hover and completion work, and whether navigation
  uses compiler output or only the parsed sources

The page updates itself while it is open. Use its buttons to restart Basamake, to start or restart a build
server, and to open the log, the configuration and the settings.

## Common problems

| Doctor says | What to do |
|---|---|
| No build servers | [Set up BSP](/how-tos/install-and-configure-bsp.html) for your build tool. |
| Not running | Open a source file of that build, or press **Start**. |
| Failed | Read the reason below it, fix it in your build, and press **Restart**. |
| Navigation from parsed sources | Compile the module, with SemanticDB enabled in your build tool. |
| No compiler for a Scala version | Hover and completion need a Scala version with a published [presentation compiler](/explanation/navigation-and-indexing.html#availability). |
