---
title: Find out why something does not work
description: Check your setup with Basamake Doctor in VS Code
---

# Find out why something does not work

In VS Code, run **Basamake: Doctor** from the Command Palette. It shows:

- the Java and Basamake server that are used, and whether the server is running
- whether `.basamake/config.json` can be read
- your build servers: connected, not started yet, stopped, disabled, or failed and why
- for each module, its Scala version, whether hover and completion work, and whether navigation
  uses compiler output or only the parsed sources

![Basamake Doctor with a connected Scala CLI build](/images/doctor.png)

The page updates itself while it is open. Use its buttons to restart Basamake, to start, restart or stop a
build server, and to open the log, the configuration and the settings.

A build server that you stop stays stopped until you press **Start** or reopen the project. Without it there are
no compile errors, and hover and completion do not work. Navigation still does.

## Common problems

| Doctor says | What to do |
|---|---|
| No build servers | [Set up BSP](/how-tos/install-and-configure-bsp.html) for your build tool. |
| Not running | Open a source file of that build, or press **Start**. |
| Stopped | You stopped it. Press **Start**. |
| Failed | Read the reason below it, fix it in your build, and press **Start**. |
| Navigation from parsed sources | Compile the module, with SemanticDB enabled in your build tool. |
| No compiler for a Scala version | Hover and completion need a Scala version with a published [presentation compiler](/explanation/navigation-and-indexing.html#availability). |
