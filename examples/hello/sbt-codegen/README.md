# Generated sources and macros

Compile once (`sbt compile`, or import the build with **Compile on change**), then try the two parts.

With **Compile on change**, saving a Scala file compiles, and a change of the build reloads and
compiles it. Without it, compile with sbt; Basamake offers to reload the build when it changes.

## Generated sources

`project/Codegen.scala` generates `generated.Planets` from `app/planets.txt`, each time `app` is
compiled. Open `app/src/main/scala/app/GeneratedSources.scala`.

| Do this | Expected |
|---|---|
| Type `Planets.` | `mercury`, `venus` and `earth` |
| Add `Mars` to `app/planets.txt`, then compile | `Planets.` also offers `mars`. The build did not change, so there is no reload |
| Change what `project/Codegen.scala` generates and save. Reload the build, then compile | `Planets.` offers the new members |

`planets.txt` is not a source, so saving it does not compile. Save a Scala file after it, or keep
`sbt ~compile` running.

## Macros

`macros/src/main/scala/macros/Fields.scala` has two macros. Open `app/src/main/scala/app/Macros.scala`.

| Do this | Expected |
|---|---|
| Hover over `fields` | A tuple of the literal types `"name"` and `"planet"` |
| Add a field to `Moon`, like `radius: Int = 0`, and hover again | The tuple also has `"radius"`, even before you save |
| Add a method to `Fields.scala`, then compile | `Fields.` offers it |

## Changing the build

| Do this | Expected |
|---|---|
| Uncomment the dependency in `build.sbt` and save. Reload the build | `os.` completes in the sources of `app` |
