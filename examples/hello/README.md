# Playground

Projects for trying Basamake by hand, one per build tool. Open this folder in VS Code
with the local server and extension:

```shell
# in the root of the repository
./scripts/try-local.sh
```

Open a file of each project and accept the import that Basamake offers.

| Project | Test frameworks | Programs with arguments |
|---|---|---|
| `hello-deder` | munit, ScalaTest, utest | `Greeter` (mainargs, subcommands) |
| `sbt` | munit, ScalaTest, weaver, ZIO Test | `repeat` (`@main` with typed parameters) |
| `sbt-codegen` | - | `showPlanets` (generated sources), `showMacros` (macros), see its README |
| `mill` | utest, weaver | `Calculator` (by hand) |
| `scalacli` | munit, ScalaTest | `Files` (scopt), `greet.sc` (a script) |

Each program lists arguments to try in its comment. Click **Run with args...** above it.

munit tests, and ScalaTest ones written as `test("...")`, also have a **▶ Test** button each.
