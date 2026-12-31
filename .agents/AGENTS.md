# Basamake — Project Base (stable architecture & conventions)

## Stack

- Scala 3.7.4, **JDK 21+**; build tool: **deder** (config: `deder.pkl`, v0.20.0)
- **lsp4j 1.0.0** (LSP protocol), **bsp4j 2.2.0-M2** (BSP client protocol)
- scalameta `semanticdb-shared` + `parsers` 4.17.2 (Scala parsing), javaparser-core 3.28.2 (Java parsing)
- os-lib 0.11.9-M8 (+ `os-lib-watch` in bsp), lmdbjava 0.9.1, tupson (JSON), mainargs, logback-classic 1.5.12, munit 1.0.4

## Modules (deder module ids)

| Module id | Sources | Tests |
|-----------|---------|-------|
| `modules-core` | `modules/core/src` | `modules/core/test/src` → `modules-core-test` |
| `modules-index` | `modules/index/src` | `modules/index/test/src` → `modules-index-test` |
| `modules-test-launcher` (Java) | `modules/test-launcher/src` | in `modules-lsp-test` (`TestLauncherTest`) |
| `modules-bsp` | `modules/bsp/src` | `modules/bsp/test/src` → `modules-bsp-test` |
| `modules-lsp` (mainClass `ba.sake.basamake.Main`) | `modules/lsp/src` | `modules/lsp/test/src` → `modules-lsp-test` |

Test resources live at `<root>/test/resources` (committed fixtures, incl. binary source jars). E2E fixtures live at `test/resources/projects/` (copied to `<root>/tmp/<test>-<ts>/`; `BspProjectFixture` generates a real `.bsp` via `scala-cli setup-ide` and isolates the dep cache via `.basamake/config.json`). **`LspIntegrationTest` is the primary suite** — run `modules-lsp-test` separately (`deder exec -t test -m modules-lsp-test`): it spawns real scala-cli BSPs and takes minutes; munit's sequential runner keeps its kill-tree/process assertions from interfering with other suites.

## Navigation model

Two-pass source extraction for Scala and Java:

1. **Pass 1 — Definitions** (`ScalaDefinitionsExtractor` / `JavaDefinitionsExtractor`): parse source ASTs, extract global definitions (classes, objects, methods, vals, vars) into `SymbolTable`
2. **Pass 2 — References** (`ScalaReferencesResolver` / `JavaReferencesResolver`): second AST walk, emit reference occurrences + local definitions into `ResolvedFile`

`SymbolTable` is a workspace-scoped interface (`get`/`byPath`/`add`/`removeByPath`/`keys`/`all`), implemented by `InMemorySymbolTable` (keyed by SemanticDB-style symbol, one definition per declaring file with the latest winning `get`, so re-indexing or deleting one file never drops another file's definition; thread-safe for concurrent reads during LSP requests). Dependency/JDK symbols live in `IndexedSymbolTable` — a SEPARATE read-only lookup service (no shared interface). `WorkspaceIndex` holds both (`depsTable: Option[IndexedSymbolTable]`). `WorkspaceIndex` builds the resolver's table PER FILE (`resolverTableFor`): workspace symbols plus dep symbols scoped to the file's candidates. Workspace files get the JDK-scoped lookup (JDK = implicit candidate). Dep files resolve against TARGET-SCOPED candidates: the owning jar first, then the union of the dep lists of every BSP target that registered it (a target's list is its resolved classpath — `IndexedSymbolTable.registerTarget(tid, jars)`). Jars in no target stay owning-jar-only; the JDK stays an implicit candidate. Package-segment refs (import prefixes, incl. semanticdb occurrences) resolve to the package object (`pkg/package.`); Java import statements emit per-segment refs (type/static-member only — Java has no package objects). `mkPackageOwner`/`mkPackageOwnerForPkgObj` live in `ExtractorShared` (shared by extractor + resolver so package keys can't drift); `ScopeStack` hosts the shared member/empty-package resolution (`resolveMemberOf`, `probeEmptyPackage`) used by both Scala and Java resolvers.

Source-parse mode emits CANDIDATE occurrences for dep symbols (dual type/term at importees and unresolved body refs, index-0 member candidates for `IO.pure`-style calls, declared-type candidates for member calls on typed locals like `io.flatMap` → `IO#flatMap`) — plausible full symbols verified at REQUEST time by `getSymbol` against the file's real BSP candidates; request-time prefix scans (LMDB `getPrefix`) resolve true overload keys. Template parents (`extends`/`with`/`implements`) resolve for ALL def kinds (classes, traits, objects, enums, givens, package objects, Java classes/enums/records). Semanticdb-paired files gap-merge source-parsed refs at positions the compiler left uncovered (empty-symbol cross-document SUID drops). Known limitation: importees inherited through package objects/traits (e.g. `sttp.client3.basicRequest` living on trait `SttpApi`) stay a compiler-level gap in source-parse mode.

There is no type inference in source-parse mode. A member selection resolves when the qualifier's type is written down in the file: declared type of a val/param/field, `new X`, `X(...)`, declared result type, plus members of parents the file names. Traversal is generic (unknown tree shapes recurse into their children), so add a case only for shapes with their own scoping. Symbols follow SemanticDB: a Scala `var x` is `x().`, enum cases live in the companion while enum members live under `Enum#`, top-level definitions go to `<File>$package.` of their own package clause, Java instance overloads are numbered before static ones. Bump `CacheMetadata.FormatVersion` when the extractors' symbols change.

## WorkspaceIndex (`modules/index/src/.../index/indexing/WorkspaceIndex.scala`)

- On `initialize()`: thin orchestrator over four phase methods — `discoverAndSeedSources` (walk + map re-seed), `indexSemanticdbRoots` (Pass A — semanticdb definitions), `runFallbackPass` (Pass B — bounded platform-thread executor for source-AST extraction; returns `false` on interrupt → initialize aborts), `catchUpOpenBuffers` (restores buffer state for files opened mid-initialization). Progress events flow through a `report(done, msg)` closure; phase ordering is observable via the TestHooks phase-event log
- **SemanticDB preferred** (more accurate); falls back to source parsing (Pass 1 + Pass 2) when unavailable
- Ignore rules: always-skip set (`.git`, `.basamake`, `.deder`, `.metals`, `.bsp`, `.scala-build`, `target`, `out`, `.github`, `.idea`, `.vscode`, `node_modules`) + all `.gitignore` patterns (nested files included) + `ignorePatterns` from `.basamake/config.json` (optional file; last match wins). The same rules guard LSP entry points (`didOpen`/`didChange`/`didSave`, watcher-created files). Paths outside the workspace (deps/JDK via goto-def) are exempt. SemanticDB dirs come only from `data.json` (`SemanticdbDirs`), never from the walk. Directories containing a `.git` entry (dir or file) below the workspace root are nested git repositories — treated as boundaries by the walk, entry guards, BspDiscovery, the watcher, and semanticdb pairing.
- On buffer change: `refreshOpenBuffer` delegates occurrence computation to `occurrencesFor` — semanticdb complete → gap-merge with source-parse at uncovered positions; partial → source-parse; none → source-parse
- **Stale SemanticDB** (source edited since the compile, normal with `autoCompile = false`): detected by comparing `TextDocument.md5` with the file. Definitions then come from the source, and compiler occurrences are kept only while the text at their range still spells the symbol's name; the rest is gap-filled from source
- A source with syntax errors keeps its previous definitions and occurrences until it parses again (`ResolvedFile.parsed`)
- `references` covers all workspace sources: open files from their buffer state, closed ones resolved on demand by `referencesInClosedFiles` (text prefilter on the written name, then `occurrencesFor` on a bounded pool; nothing is stored in `SourceData`)
- `usagesInFile` (document highlight) is sent on every cursor move, so it reads only this file's buffer state and never pokes BSP. The compiler refers to generated members (`apply`, `copy` parameters, setters) that have no definition; `generatedFrom`/`sourceOfGenerated` map them to what is written. `references` does not use this mapping yet
- `gotoDefinitions` on a definition returns that definition itself, so that VS Code falls back to references (`editor.gotoLocation.alternativeDefinitionCommand`). An empty answer would disable Ctrl+click there
- `definitionsVersion` is bumped whenever workspace definitions change; open buffers resolved against an older version are re-resolved on the next request
- `local<N>` symbols are meaningful only within their file: use `getSymbolIn(path, …)`. Source-parsed locals merged into a SemanticDB file are renumbered from 1,000,000
- Watcher events: created and changed sources are re-indexed from disk (skipped when the disk stamp is unchanged)
- Debug dumps (`index_sources.txt` + the throttled opt-in `symbol_table.txt` background flusher) live in `DebugDumpWriter`
- Test seams group under `WorkspaceIndex.TestHooks` (concurrency-ordering assertions can't go through the public API)

## Dependency/JDK index cache (`~/.cache/basamake/deps`)

`IndexedSymbolTable` (via `SourceJarIndexer`) caches dependency sources + JDK `src.zip` under the XDG-compliant cache root (`$XDG_CACHE_HOME` honored; `%LOCALAPPDATA%\basamake\deps` on Windows). One directory per source, nested by maven groupId: `com_lihaoyi/upickle_3_4.0.0_<hash>/`; jars without a POM stay flat (`antlr4-runtime_4.7.2_<hash>/`).

- **Register targets, sprinkle metadata, index on demand.** BSP handshakes (`BspConnection.notifyDependencySources`) and the data.json warm start only REGISTER per-target dependency source jars (`IndexedSymbolTable.registerTarget` — paths recorded, nothing parsed). `registerTarget` also sprinkles the package-only `metadata.json` for each jar in the background (single-flight, persisted): packages are derived from the sibling CLASSES jar (`SourceJarIndexer.classesJarOf`/`packagesOfClassesJar` — coursier keeps `foo_3-1.0.0-sources.jar` next to `foo_3-1.0.0.jar`; zip directory listing, no decompression/parsing) and written with `indexed = false`. Full indexing happens ONLY when a lookup targets a jar: `get(symbol, candidates)` package-filters candidates via metadata, and a matching-but-uncached jar is indexed IN THE BACKGROUND (single-flight per fingerprint, globally bounded — see below) while the lookup misses fast; `SourceJarIndexer.index` cache-hit check requires `meta.indexed`. Source files are extracted on first lookup hit (`ensureEntryExtracted`), so untouched deps stay lean
- **Dependency sources never go empty.** BSP servers intermittently return empty `buildTargetDependencySources` results (e.g. deder-bsp pre-build). `BspConnection.mergeDeps` accepts fresh lists only when non-empty; the handshake seeds the merge from the connection's persisted data.json, and `refreshBuild` keeps the known list of a target when the new one is empty. `writeTargetData` is defensive (`getOrElse` fallbacks) — a target missing from scalacOptions must not kill persistence
- **Lookups are candidate-scoped LMDB point queries; a method-shaped miss falls back to a bounded prefix scan.** `LmdbSerializer.get`: open env per call (serialized per index path — concurrent read-only Env objects on one path trip lmdbjava's reader-slot management), B-tree lookup, deserialize one entry. `get(symbol, candidates)` iterates the current file's BSP target jars (+ the JDK `src.zip` as an implicit candidate — a dependency of every target that BSP never lists): each jar is package-filtered via metadata.json (packages ALWAYS come from the real classes jar — zip folder listing — both in the sprinkled `indexed = false` state and after a full index), a matching jar without an index is indexed in the background (a cold lookup misses fast), then one exact LMDB point query per matching jar; the first hit wins. A METHOD-SHAPED exact miss (`name().`, `name(+N).`) falls back to `LmdbSerializer.getPrefix` — a bounded (32) LMDB prefix scan for the true overload keys (the compiler's overload index is unknowable at parse time — parse-time member candidates are always index-0); type/term misses stay hard misses. A miss ends the lookup with `None`. There is NO global package route, no recency/version ranking, no remembered candidate state, no fallback search — a jar outside the target's dependency set is never consulted, even if it shares the package. A jar with no metadata (no classes-jar sibling) is unfilterable: it gets indexed in the background on first lookup. A failed query logs a warning (once per fingerprint per session) and returns `None` — there is NO corruption detection/recovery: index publication is atomic (tmp + rename), so only `CacheMetadata.isValid` (format-version bump or source staleness) ever triggers a reindex; the user deletes the cache dir to rebuild manually. **Dep files get target-scoped candidates**: `candidatesForPath` derives the fingerprint from an extracted file's cache path (`<cacheRoot>/<fingerprint>/src/<entry>`) and returns the owning jar FIRST (recovered from metadata.json when the jar isn't registered this session), then the union of the dep lists of every target that registered the owning jar (`registerTarget(tid, jars)` — the target id comes from BSP `buildTargetDependencySources` or the data.json warm start; a target's list IS its resolved classpath, so refs inside the file see exactly what the compiler saw) — **and the reference resolvers parsing that file use the same target-scoped candidates** (`WorkspaceIndex.resolverTableFor`). JDK paths return nothing (`candidatesForPath`); the implicit JDK candidate in `get` covers them. `byPath`/`all`/`keys` do not exist on `IndexedSymbolTable` — dep/JDK symbols resolve by symbol only
- **Index writes are streamed** (`LmdbSerializer.streamingSave` + `SymbolSink`): extractors put each definition into LMDB immediately while parsing — no in-memory symbol table is ever built (a JDK index would be 570k `SymbolDefinition`s ≈ 500MB of heap). `save(table, path)` is a thin wrapper for tests. Each `index.lmdb/` holds `data.mdb` + `lock.mdb`; `MapSize` is 1GB (JDK index ~570k symbols). Value format versioned by `CacheMetadata.FormatVersion` (mismatch reindexes): symbol is the key only, shortName derived at read, paths stored src-relative (`java.base/java/lang/Object.java`). JDK index ~120MB
- **Background indexing, bounded — no queue.** Each cold lookup spawns one background virtual thread per jar it needs (single-flight per fingerprint via `IndexedSymbolTable`'s in-progress set: a duplicate trigger is a no-op, a failed index unmarks so a later lookup retries); the lookup itself MISSES FAST — goto-def never blocks on parsing again. A global `Semaphore` caps concurrent indexes at `max(1, min(CPUs-1, 4))`: one CPU stays free for the build server, and beyond 4 jar parsing is memory-bandwidth bound, not CPU bound. `SourceJarIndexer`'s per-fingerprint `ReentrantLock` still serializes CROSS-SERVER races on the shared cache dir (parks virtual threads, no carrier pinning). The JDK uses the same background path: `ensureJdkIndexed` (started at `initialize()` — no BSP dependency; gated by config `enableJdkIndexing`, default true) indexes `src.zip` in the background, and a COLD JDK is never indexed by a lookup — a `java.*` lookup before the background index finishes is a fast transient miss
- **Indexing progress** — the index module emits `IndexingProgressListener` events (per-phase `Workspace`/`Dependencies`/`Jdk`, done/total counts); `IndexingProgressReporter` (lsp) forwards them to the LSP client as `window/workDoneProgress` items (throttled to 100ms per phase, gated on the client's `window.workDoneProgress` capability, fail-safe: a rejected `createProgress` — the client's handler only exists after the initialize handshake — is retried after a 5s cooldown; only a broken transport disables the reporter). Workspace indexing + the JDK index run on background threads launched by `initialize()` (nothing progress-related may fire on the initialize thread); a failed index sends a terminal `(1,1,"... failed")` event so the phase ends; `isWorkspaceIndexingDone` exposes readiness for tests
- Cache-dir fingerprints embed the maven groupId from the sibling POM (direct `<project>` child only); filename-derived flat names when no POM
- Dep/JDK cache root is per-instance: `IndexedSymbolTable(cacheRoot = ...)` / `SourceJarIndexer.index/extractEntry(..., cacheRoot)`; the LSP server derives it from `.basamake/config.json` (`depsCacheRoot`, relative → workspace root; `enableJdkIndexing: false` skips eager JDK indexing). Tests use the `TestCacheRoot` trait (per-suite `./tmp/deps-cache-*` lazy val) — never write into the real home cache
- **Known limitation:** scalameta (Scala 3 and 2.13 dialects) cannot parse a few dotty compiler sources (e.g. `dotty/tools/dotc/ast/Desugar.scala`) — those definitions are skipped from the dep index. `scala/util/Try.scala`-style sources parse fine via the Scala 2.13 fallback

## Project root resolution

`.basamake/` (logs, config, data.json, source walk, `.bsp` discovery) lives at the project root, resolved in `Main.run` by climbing from the opened folder to the first ancestor containing `.git` (dir or file — a file marks a git worktree) or an existing `.basamake/` dir; non-git folders fall back to the opened folder. `.bsp` dirs are usually gitignored but are exempted from ignore checks in BspDiscovery and the file watcher.

## LSP handlers (`modules/lsp/src/.../lsp/BasamakeLanguageServer.scala`)

`BasamakeLanguageServer` implements `LanguageClientAware`, `LanguageServer`, `TextDocumentService`, `WorkspaceService`:

- `initialize()`: builds the workspace index, returns capabilities (`DefinitionProvider`, `ReferencesProvider`, `DocumentSymbolProvider`, `WorkspaceSymbolProvider`; `TextDocumentSyncKind.Full` — `didChange` receives the whole document)
- `definition()`/`references()`/`hover()`: `CompletableFuture.supplyAsync(..., navigationExecutor)` → `workspaceIndex.gotoDefinitions`/`references`/`HoverProvider` (incl. `includeDecl`) — the executor is a virtual-thread-per-task executor so navigation work never blocks a common-pool or lsp4j thread (dep indexing itself is background — a cold jar misses fast and indexes on its own thread)
- `documentSymbol()`: `ScalaOutline`/`JavaOutline` parse the editor buffer, not the index (the symbol table has no kinds or full ranges). While the buffer has syntax errors the last good outline is returned
- `symbol()` (workspace symbols): `SymbolSearch` over the `SymbolTable`, workspace files only. Synthetic members share the position of their class and are dropped there; kinds are guessed from the symbol's shape (a trait is reported as a class)
- The index knows files as saved; `BufferPositions` maps request/result positions while a buffer has unsaved edits. Non-`file:` documents are ignored
- Watched-file events are applied in order on their own executor, not on the message thread
- Text doc lifecycle `didOpen`/`didChange`/`didSave`/`didClose` → delegates to `WorkspaceIndex`
- All request work off the lsp4j message thread

## Concurrency & lifecycle

`Main.run()` blocks on `future.get()` (returns on stdin EOF). A JVM shutdown hook calls `server.cleanup()` (SIGTERM/SIGINT/VS Code close) so deder processes don't outlive the LSP server. `cleanup()` also shuts down `navigationExecutor`. Concurrency uses virtual threads throughout (request handlers, `poke`, JDK indexing, metadata sprinkling); blocking primitives are `ReentrantLock`/`ConcurrentHashMap` — never `synchronized` on long critical sections (virtual threads must park, not pin carriers).

## BSP lifecycle (`modules/bsp/src/.../bsp/`)

`BspManager` discovers `.bsp/*.json` lazily via `BspDiscovery` + `WatchFilter`; first LSP-side poke calls `BspConnection.ensureConnected()` (spawnLock = ReentrantLock; volatile `spawning` flag; pending-compile queue in CopyOnWriteArrayList drained after spawn). Events flow through ONE `BspEvents` interface; connection-scoped events carry `BspConnectionId`; `buildTargetDidChange` on a connection makes it read the whole build again (`refreshBuild`, off the thread that reads the answers). `BspWatcher` owns the file watcher + .bsp debounce; `WatchFilter` owns the gitignore engine (exempts `.bsp`); manager handles .bsp attach/detach batches.

A build server start is shown to the user as `window/workDoneProgress` ("Starting <name>") by `CompileProgressReporter`, from `onConnectionStarted` until `onConnectionSucceeded`/`onConnectionFailed`: the handshake can take minutes.

Build changes: sbt uses the old build until `workspace/reload`, and never sends `buildTarget/didChange`. So `BspWatcher` reports changed build files (`BuildFiles`; the editor does not watch them all), and a server with `canReload` but without `buildTargetChangedProvider` is reloaded: right away with `autoCompile`, else after asking. deder, Mill and Scala CLI notice changes themselves and send `didChange`. `BuildFiles` must exclude build output: sbt writes to `project/target` while reloading, which would cause the next reload.

Import offers (`BspInstallOffer.scala`): the nearest build marker of an opened file wins, or for Scala CLI a folder with scripts or `//> using`. A project below the folder of another `.bsp` gets its own offer unless a module of that build contains the file; until it is imported, opening its files does not poke the outer build, whose own import prompt would be misleading.

## Doctor

`basamake.doctor` (server command, always advertised) reports the state of the config, index, build servers and modules; `basamake.restartBuildServer` starts or restarts one; `basamake.stopBuildServer` stops one, and editor events do not start it again. Wire format: `Doctor.scala`. The report starts nothing and makes no BSP request, since the editor polls it while its page is visible. It can download a presentation compiler, and it shows the last failed compiler request of each module

## Running main classes

- Clients opt in with initializationOptions `{"runCommands": true}`; only then are code lenses advertised and main classes requested. Wire format: `RunLenses.scala`
- Main classes come from BSP `scalaMainClasses`, cached per JVM target. It is asked only right after a compile, because sbt compiles in order to answer it. With `autoCompile=false` that means after external SemanticDB changes, and only if no source is newer than that output. `codeLens` itself makes no RPC
- Two shortcuts avoid waiting for the whole handshake, which deder answers only after compiling all modules: `data.json` keeps the main classes for the next session, and with `autoCompile=true` `onHandshakeSources` compiles the modules of the open files and asks for their main classes as soon as targets and sources are known. `resolveRun` waits for a handshake in progress
- `WorkspaceIndex.mainClassDefinition` only maps a reported class name to its line. scala-cli runs `a/hello.sc` through a generated class `a.hello_sc`, which is in no source, so it is matched by the path of the script
- `basamake.resolveRun` compiles the target (on the connection's compile thread, also with `autoCompile=false`), then asks `jvmRunEnvironment`, unless `LaunchCache` has settings that are still valid. The editor starts the process itself, so it owns the terminal, stdin and Ctrl+C

### Running without a compile

- `LaunchCache` saves the answer of `jvmRunEnvironment`/`jvmTestEnvironment` per target in `launch.json`, next to `data.json`, with a fingerprint (path, mtime, size) of the sources, resources and build files of the target and its dependencies. If it still matches, `resolve` needs no build server at all. A wrong match silently runs old code, so whatever is uncertain is not saved, or counts as changed
- The fingerprint is taken before the compile, so an edit during it counts as a change. Targets and sources are asked again then, as modules can be added after the handshake
- Nothing is saved when a build file is newer than the last (re)load of the build (`buildLoadedAt`): sbt keeps using the old build until it is reloaded
- Folders named `target`/`out` are skipped only if they contain a class directory, as packages can have these names too
- All compiles go through `BspConnection.compile`, so that a run can wait for a running one of the same modules

## Running test suites

- Opt-in with `{"testCommands": true}`. Wire format: `TestLenses.scala`. Everything else is shared with main classes: when they are requested, `data.json`, the line lookup, and `BspConnection.resolve`
- Suites come from BSP `scalaTestClasses` (only targets with `canTest`), launch settings from `jvmTestEnvironment`. `TestFrameworks` maps the reported framework name to its `sbt.testing.Framework` class; suites of other frameworks are saved but get no lens. Add a framework there and to `TestLauncherTest`
- Single tests: a second opt-in, `{"singleTests": true}`, as a client that ignores the `test` argument would run the whole suite. `TestCases` parses the editor's text for `test("...")` and `@Test`, and is joined by class name to the suites from BSP. `TestFramework.singleTest` has the options that select one test; `TestSelector` is not used because munit cuts names at `(`, ZIO Test and specs2 match parts of names, and utest, weaver and ScalaCheck ignore it
- Suites run in `TestLauncher` (module `modules-test-launcher`), which drives any framework through sbt's test-interface. It runs in the tested project's JVM, so it is plain Java 11 without other dependencies. `TestFrameworks.launcherJar` copies it and the test-interface from the server JAR to `.basamake/test-launcher/` and puts it last on the classpath; a new class of the launcher must be added to `launcherResources`
- JUnit 5 (reported as "Jupiter") is special: its fingerprint matches no class on purpose, and it replaces `System.out` while tests run and logs what they print, so the launcher's logger must keep the original stream or it loops until memory runs out
- `buildTarget/test` is not used: deder reports no test output, sbt only a total for munit, Mill 1.4.2 answered with an internal error. Scala CLI 1.19.0 leaves `jvmOptions` empty in both environments

## Presentation compiler

- One per target (`PresentationCompilerHover`), replaced when the target's inputs change
- A compiler never re-reads packages and classes it has loaded. Before a request, `ClasspathStamp` checks the class files on the classpath and restarts it if they changed. Compile events are not enough: other tools compile too, not always with SemanticDB. The checks take at most 5% of the time

## Formatting

- `ScalafmtFormatter` uses `scalafmt-dynamic-core`, which loads the version from the root `.scalafmt.conf` in its own classloader. The `scalafmt-dynamic` artifact is avoided, as it brings a second Coursier; downloads go through `coursierapi` instead
- It caches failed downloads too, so the instance is replaced after one. Its default reporter prints to stdout; ours only logs, and `Main` points `System.out` to stderr for whatever a scalafmt version prints
- Registered dynamically for Scala only, because the extension also sends Java documents and VS Code would list us as a Java formatter
- `LineEdits` returns only changed lines. scalafmt is loaded on `didOpen`, since VS Code gives up on a slow format on save

## Implementation and parent lenses

- Opt-in with initializationOptions `{"implementationLenses": true}`, independent of `runCommands`. Wire format: `ImplementationLenses.scala`
- `WorkspaceIndex.implementationCounts` counts what `implementations` returns at each definition (both from `InheritanceIndex`, so SemanticDB only). The lens carries just a position; on a click the editor sends `textDocument/implementation`
- Lenses are refreshed when indexing finishes, after every `invalidate` (`onIndexUpdated`), and when sources are deleted
- Parent lenses (`{"parentLenses": true}`, `ParentLenses.scala`) are the reverse, for members only: `WorkspaceIndex.parentMembers` gives the nearest overridden symbol, without a lookup. `basamake.resolveParent` locates it on a click, since it may be in a cold dependency jar. Overrides of `Object`/`Any` members get no lens
- Implementations in anonymous and other local classes are not found: their symbols are `local<N>`

## Logging & stdout

- `LoggingUtils.configureFileLogging(projectRoot)` — programmatic (no `logback.xml`); **one FILE appender → `.basamake/logs/basamake.log`**, no console appender. Rolled over at 10 MB to `basamake-<date>_<time>.log`; rolled files are kept for 7 days, up to 100 MB in total (cleaned up at rollover and at startup). Reconfiguration-safe (detaches the old FILE appender). Called from `Main.run()` with the workspace path. `WorkspaceRelativeLayout` strips the workspace prefix from paths and `file:` URIs in every message, so log calls just print absolute `os.Path`s
- **stdout is sacred**: the LSP transport rides on stdout. File-only logging + the auto-flush wrapper (`PrintStream(System.out, true, "UTF-8")` passed to `LSPLauncher`, since lsp4j output buffers otherwise) keep fd 1 JSON-RPC-only. Verify: `strace -e write -f java -jar ...` — fd 1 must never carry text

## SemanticDB reference

Spec summary + basamake consumer notes: **`agents/semanticdb.md`** — symbol format, descriptor suffixes, occurrences, SUID encoding, TextDocument layout, Scala 2 vs 3 differences.
