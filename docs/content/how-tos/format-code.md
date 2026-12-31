---
title: Format code
description: Format Scala files with the scalafmt version and rules of your project
---

# Format code

Basamake formats `.scala`, `.sc` and `.sbt` files with [scalafmt](https://scalameta.org/scalafmt/).
It needs a `.scalafmt.conf` in the workspace root, with at least a version and a dialect:

```
version = "3.11.5"
runner.dialect = scala3
```

Basamake downloads exactly that version, so the result is the same as from your build tool or CI.

In VS Code, run **Format Document**. To format every time you save, add this to your settings:

```json
"[scala]": {
  "editor.formatOnSave": true
}
```

If another installed extension formats Scala too, VS Code asks once which one to use.

## When nothing happens

- There is no `.scalafmt.conf` in the workspace root. Basamake does not guess a style.
- The code has a syntax error. It is formatted again once that is fixed.
- The file is excluded by `project.excludePaths` or `project.excludeFilters`.
- scalafmt is still being downloaded. This happens once per version, when you open the first Scala file.

Problems with `.scalafmt.conf` itself are shown as a message. Details are in `.basamake/logs/basamake.log`.

Formatting only the selected code, and separate configurations in subfolders, are not supported.
