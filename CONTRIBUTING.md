# Contributing

## Dev Setup

Requires **JDK 21+**, Scala 3.7.4.

```bash
# Clone the extension repo alongside basamake
git clone https://github.com/sake92/basamake-vscode.git ../basamake-vscode

# Build the server, and open VS Code with it and the local extension
./scripts/try-local.sh path/to/some/project
```

Without a path it opens `examples/hello`. After a change in either repo, run it again: it rebuilds
the server and reloads the window of that project. Another project opens in its own window. Your installed extension and your settings stay as they are,
and `basamake.jarPath` and `basamake.serverVersion` are ignored in that window.

Close other VS Code windows of the same project first, VS Code opens a folder only once.
The script also works from a git worktree, and then builds the server of that worktree.
Set `BASAMAKE_VSCODE` to use another checkout of the extension.

## Build & Test

```bash
# Compile
deder exec

# Run tests
deder exec -t test

# Clean build state
deder clean && deder exec
```

## Stale Process Cleanup

If necessary, between relaunches, kill leftover processes:

```bash
pkill -9 -f "deder bsp"; pkill -9 -f "basamake.*jar"; sleep 1
```

## stdout Is Sacred

LSP transport rides on stdout. No other output may touch it.

| Guard | Where |
|-------|-------|
| File-only logging (no console appender) | `LoggingUtils.configureFileLogging()` |
| Auto-flush stdout wrapper | `Main.run()` — `PrintStream(System.out, true, "UTF-8")` |

Verify with: `strace -e write -f java -jar ...` — fd 1 must have only JSON-RPC.
