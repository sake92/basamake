---
title: Navigation & indexing
description: How Basamake resolves go to definition and find references — SemanticDB, source parsing, and the dependency/JDK index cache
---

# Navigation & indexing

Basamake supports **go to definition** and **find references** for Scala and Java.
sbt build definitions (`.sbt` files) are indexed too — vals and defs in
`build.sbt`/`project/*.sbt` support go to definition, references, and hover.
This page explains how they are resolved.

In VS Code, `Ctrl+click` (`Cmd+click` on macOS) on a name goes to its definition. On the
definition itself, it shows the references instead, or jumps to the only one.

With the cursor on a name, all its usages in the file are highlighted. Unlike a text search,
this skips other things that only have the same name. Edited code catches up when you save.

## Workspace index

When a workspace is opened, Basamake builds an index of all definitions and references:

1. **SemanticDB first** — if your build tool produces `.semanticdb` files
   (the compiler's structured metadata format), they are used: most accurate, no re-parsing.
2. **Source parsing fallback** — otherwise sources are parsed directly in two passes:
   first definitions are extracted, then references are resolved.
   Scala is parsed with [scalameta](https://scalameta.org/), Java with [JavaParser](https://github.com/javaparser/javaparser).

Files that don't match your `.gitignore` are skipped, so huge build outputs stay out of the index.
Directories containing their own `.git` (nested git repositories) are treated as separate
workspaces and never indexed — open them directly to work on them.
While the index is being built, progress is reported to the editor
(so it doesn't look frozen on big projects).

## Implementations

**Go to implementations** works on traits, classes and their members, in Scala and Java.
In VS Code, a lens such as **3 implementations** is shown above each of them that is
extended or overridden somewhere in the workspace. Click it to see the list, or to jump
straight there if there is only one.

In the other direction, a lens such as **↑ Shape.area** is shown above members that
override something. Click it to go to the overridden member, also when it is in a
dependency or the JDK. If that library is still being indexed, Basamake asks you to try
again shortly. Overrides of `toString`, `equals` and other members that every class has
don't get this lens.

![Lenses above a trait, its members and its subclasses](/images/implementations.png)

Both need SemanticDB, so they appear after the first successful compile and are
updated by each following one. Anonymous classes (`new Shape { ... }`) are not included.

## Outline and symbol search

The **outline** lists the classes, methods and other members of a Scala, Java or `.sbt` file.
VS Code shows it in the Outline panel, in the breadcrumbs above the editor, and with
`Ctrl+Shift+O` (`Cmd+Shift+O` on macOS). It follows unsaved edits; while the code has a syntax
error, the last good outline stays.

**Symbol search**, `Ctrl+T` (`Cmd+T`) in VS Code, finds classes and members anywhere in the
workspace by a part of their name, or by some of its letters: `wsidx` finds `WorkspaceIndex`.
Dependencies and the JDK are not searched. Both work without compiling.

## Dependency and JDK sources

Definitions inside dependency jars and the JDK resolve too. Sources are downloaded once,
then **cached on disk** in an LMDB database (`~/.cache/basamake/deps`, XDG-compliant).
Indexing happens lazily in the background with priorities: the JDK first, then
`scala-library`/`scala3-library`, then everything else — so the sources you need most
are ready first.

The cache survives restarts: the second time you open the same project, navigation into
dependencies is instant, with no re-indexing.

## Hover and completion

For a Scala file owned by a BSP build target, Basamake starts that target's Scala
presentation compiler on demand. It uses the target's Scala version, classpath, compiler
options, and your current unsaved editor buffer.

- **Hover** shows the inferred type or symbol signature, plus Scaladoc or Javadoc when the
  compiler can obtain it.
- **Completion** suggests names and members valid at the cursor.
- **Parameter hints** show the parameters of the method you are calling, with the current one
  highlighted. They appear when you type `(`, `[` or `,`.
- **Quick fixes** implement the missing members of a class, once your build has reported
  the error, and insert the inferred type of the `val`, `var` or `def` at the cursor.

![Hover with the signature and documentation of a method](/images/hover.png)

![Completion of a List's members](/images/completion.png)

![Quick fix that implements missing members](/images/quick-fix.png)

The presentation compiler is separate from the workspace index. If it is unavailable,
navigation and references still use the index as usual.

### Generated sources, macros and build changes

Hover and completion see the other files of your project as they were last compiled. This includes
generated sources and macros: once they are compiled, by Basamake or by your build tool, they are
picked up. No reload of the window is needed.

A change of the build itself, like a new dependency in `build.sbt` or a helper in `project/`,
needs a reload of the build. Most build servers do this on their own. sbt has to be asked: with
`autoCompile` Basamake reloads the build when its files change, otherwise it offers to.

Completion inside `build.sbt` and `build.mill` is not supported.

### Availability

Hover, completion, parameter hints and quick fixes need a working BSP target and a presentation-compiler artifact for its
exact Scala version. Scala 2 uses the version-matched `mtags` compiler; Scala 3 uses the
presentation compiler published with that Scala version. They can be unavailable for an old,
unpublished, or otherwise unsupported compiler version, or while its artifact cannot be
downloaded. In those cases Basamake returns no compiler result rather than substituting a
newer compiler, which could typecheck the target incorrectly.

## Not supported (yet)

- rename refactoring
