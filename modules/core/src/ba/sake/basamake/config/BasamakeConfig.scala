package ba.sake.basamake.config

import ba.sake.tupson.{given, *}

final case class BasamakeConfig(
    bspOverrides: List[BspOverride] = Nil,
    /** Extra ignore patterns in gitignore syntax, relative to the project root.
      * Merged AFTER .gitignore rules — last match wins, so they can override or
      * negate .gitignore entries. Mirrors deder's watchIgnore. Note: patterns in
      * a nested .gitignore (deeper than the project root) are applied after these,
      * so they take precedence over config patterns. */
    ignorePatterns: List[String] = Nil,
    /** Opt-in: write the full symbol table to .basamake/symbol_table.txt (heavy
      * for large dependency trees — serializes the whole table). Off by default;
      * .basamake/index_sources.txt is always written. Option (not Boolean)
      * because tupson 0.20.0 ignores local defaults — Option has a global one. */
    debugSymbolTableDump: Option[Boolean] = None,
    /** DEBUG diagnostics for startup: fallback (source-only) extractions slower
      * than this many milliseconds are logged at DEBUG with path, parser kind
      * and elapsed time. Setting it also raises the WorkspaceIndex log category
      * to DEBUG (file log only). Off by default — normal logs stay at INFO. */
    debugSlowFallbackMs: Option[Long] = None,
    /** Eagerly index the JDK sources in the background at startup. Default true.
      * Disable for low-memory setups or tests — java.* lookups then miss fast
      * until re-enabled. Option-wrapped: tupson 0.20.0 ignores local defaults,
      * so optional fields must be Option to keep old config files parsing. */
    enableJdkIndexing: Option[Boolean] = None,
    /** Override the dep/JDK cache root (default: XDG `~/.cache/basamake/deps`).
      * Relative paths resolve against the workspace root; absolute paths are
      * used as-is. Invalid paths fall back to the default with a warning. */
    depsCacheRoot: Option[String] = None,
    /** Build-tool marker paths, relative to the workspace root, for which the
      * user explicitly declined the BSP-install offer. */
    offerInstallBlacklist: List[String] = Nil
) derives JsonRW

object BasamakeConfig {

  /** Save the chosen import mode without replacing malformed user config. */
  def setBspAutoCompile(workspaceRoot: os.Path, bspFile: String, enabled: Boolean): Boolean = {
    val configPath = workspaceRoot / ".basamake" / "config.json"
    try {
      val current =
        if (os.exists(configPath)) os.read(configPath).parseJson[BasamakeConfig]
        else BasamakeConfig()
      val existing = current.bspOverrides.find(_.bspFile == bspFile).getOrElse(BspOverride(bspFile))
      val overrides = current.bspOverrides.filterNot(_.bspFile == bspFile) :+ existing.copy(autoCompile = Some(enabled))
      os.write.over(configPath, ba.sake.tupson.toJson(current.copy(bspOverrides = overrides)), createFolders = true)
      true
    } catch {
      case e: Exception =>
        com.typesafe.scalalogging.Logger("BasamakeConfig").warn(s"Failed to save import mode in $configPath: ${e.getMessage}")
        false
    }
  }

  /** Ensures every discovered BSP file has an explicit override while keeping
    * all existing user values intact. Malformed existing config is preserved.
    * autoCompile stays unset: its presence means the user chose an import mode. */
  def ensureBspDefaults(workspaceRoot: os.Path, bspFiles: List[String]): BasamakeConfig = {
    val configPath = workspaceRoot / ".basamake" / "config.json"
    val current =
      if (!os.exists(configPath)) Some(BasamakeConfig())
      else {
        try Some(os.read(configPath).parseJson[BasamakeConfig])
        catch {
          case e: Exception =>
            com.typesafe.scalalogging.Logger("BasamakeConfig").warn(
              s"Failed to update malformed $configPath, preserving it: ${e.getMessage}")
            None
        }
      }
    current match {
      case None => load(workspaceRoot)
      case Some(cfg) =>
        val known = cfg.bspOverrides.map(_.bspFile).toSet
        val missing = bspFiles.distinct.sorted.filterNot(known)
          .map(bspFile => BspOverride(
            bspFile = bspFile,
            enabled = Some(true),
            compileTimeoutSec = Some(BspOverride.defaultCompileTimeoutSec),
            handshakeTimeoutSec = Some(BspOverride.defaultHandshakeTimeoutSec)
          ))
        val updated = if (missing.isEmpty) cfg else cfg.copy(bspOverrides = cfg.bspOverrides ++ missing)
        if (missing.nonEmpty || !os.exists(configPath)) {
          val json = ba.sake.tupson.toJson(updated)
          if (os.exists(configPath)) os.write.over(configPath, json)
          else os.write(configPath, json, createFolders = true)
        }
        updated
    }
  }

  def load(workspaceRoot: os.Path): BasamakeConfig = {
    val configPath = workspaceRoot / ".basamake/config.json"
    if os.isFile(configPath) then
      try
        val raw = os.read(configPath)
        raw.parseJson[BasamakeConfig]
      catch case e: Exception =>
        // the user is told about it too, see `problem`
        com.typesafe.scalalogging.Logger("BasamakeConfig").warn(s"Failed to parse $configPath, using defaults: ${e}")
        BasamakeConfig()
    else BasamakeConfig()
  }

  /** Why the config file cannot be read, in which case [[load]] ignores all of it. */
  def problem(workspaceRoot: os.Path): Option[String] = {
    val configPath = workspaceRoot / ".basamake" / "config.json"
    try {
      if (os.isFile(configPath)) os.read(configPath).parseJson[BasamakeConfig]
      None
    } catch {
      case e: Exception => Some(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
    }
  }

  /** Persist an explicit BSP-install dismissal for one build marker. Malformed
    * config is never overwritten merely to record this preference. */
  def blacklistInstallOffer(workspaceRoot: os.Path, markerFile: String): Boolean = {
    val configPath = workspaceRoot / ".basamake" / "config.json"
    val current =
      if (!os.exists(configPath)) Some(BasamakeConfig())
      else {
        try Some(os.read(configPath).parseJson[BasamakeConfig])
        catch {
          case e: Exception =>
            com.typesafe.scalalogging.Logger("BasamakeConfig").warn(
              s"Failed to update malformed $configPath, preserving it: ${e.getMessage}")
            None
        }
      }
    current.exists { config =>
      try {
        val updated = config.copy(offerInstallBlacklist = (config.offerInstallBlacklist :+ markerFile).distinct)
        os.write.over(configPath, ba.sake.tupson.toJson(updated), createFolders = true)
        true
      } catch {
        case e: Exception =>
          com.typesafe.scalalogging.Logger("BasamakeConfig").warn(
            s"Failed to write $configPath: ${e.getMessage}")
          false
      }
    }
  }
}

/** Per .bsp file override. bspFile is relative path from workspace root. */
final case class BspOverride(
    bspFile: String,
    enabled: Option[Boolean] = None,          // default true
    compileTimeoutSec: Option[Long] = None,   // default 600s (10 min)
    handshakeTimeoutSec: Option[Long] = None, // default 300s
    autoCompile: Option[Boolean] = None     // default false; unset = import mode not chosen yet
) derives JsonRW {
  def isEnabled: Boolean = enabled.getOrElse(true)
}

object BspOverride {
  val defaultAutoCompile: Boolean = false
  val defaultCompileTimeoutSec: Long = 600
  // Cold BSP launch can include a first-time compiler/dependency resolution.
  // Two minutes is too short on constrained CI runners and slow workstations.
  val defaultHandshakeTimeoutSec: Long = 300
}
