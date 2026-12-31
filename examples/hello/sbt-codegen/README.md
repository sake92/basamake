# Generated sources and macros

- `generated.Planets` is generated from `app/planets.txt` by `project/Codegen.scala`, each time `app` is compiled
- `macros` has two macros, used by `app`

## What to try

Compile once (`sbt compile`, or import the build with **Compile on change**), then open
`app/src/main/scala/app/Main.scala`.

| Do this | Expected |
|---|---|
| Type `Planets.` | `mercury`, `venus` and `earth` |
| Hover over `fields` | A tuple of the literal types `"name"` and `"planet"` |
| Add `Mars` to `app/planets.txt`, then compile | `Planets.` also offers `mars`. The build did not change, so there is no reload |
| Add a method to `Fields.scala`, then compile | `Fields.` offers it |
| Uncomment the dependency in `build.sbt` and save. Reload the build | `os.` completes in `Main.scala` |
| Change what `project/Codegen.scala` generates and save. Reload the build, then compile | `Planets.` offers the new members |

With **Compile on change**, saving a Scala file compiles, and a change of the build reloads and
compiles it. `planets.txt` is not a source, so save a Scala file after changing it. Without it,
Basamake offers to reload the build, and you compile with sbt.
