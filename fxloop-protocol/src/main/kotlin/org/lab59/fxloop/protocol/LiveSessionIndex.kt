package org.lab59.fxloop.protocol

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * One entry in the user-level live-session index (`~/.fxloop/live/<pid>.json`), written by `attach`, `mvn fxloop:run`
 * and `gradle fxloopRun` so a later MCP server can discover and take over an already-running FXLoop session even across
 * multi-module workspaces or inspect-only sessions.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class LiveSession @JsonCreator constructor(
    @param:JsonProperty("pid") val pid: Long,
    @param:JsonProperty("projectDir") val projectDir: String? = null,
    @param:JsonProperty("moduleDir") val moduleDir: String? = null,
    @param:JsonProperty("workingDir") val workingDir: String? = null,
    @param:JsonProperty("handshakePath") val handshakePath: String,
    @param:JsonProperty("mainClass") val mainClass: String? = null,
    @param:JsonProperty("mode") val mode: String? = null,
    @param:JsonProperty("startedAt") val startedAt: Long? = null,
)

/** A live-session index entry paired with the verified, live [Handshake] it points to. */
data class ResolvedLiveSession(val entry: LiveSession, val handshakeFile: Path, val handshake: Handshake)

/**
 * Owner-only per-user index of live FXLoop sessions (`~/.fxloop/live/<pid>.json`). Stale files whose PID is no longer
 * alive are pruned automatically when scanned.
 */
object LiveSessionIndex {
    @JvmStatic
    fun defaultDir(home: Path = Path.of(System.getProperty("user.home"))): Path =
        home.resolve(".fxloop").resolve("live")

    @JvmStatic
    fun entryFile(dir: Path, pid: Long): Path = dir.resolve("$pid.json")

    /** Writes `<dir>/<pid>.json` atomically with owner-only permissions (0600 on POSIX). */
    @JvmStatic
    fun write(dir: Path, entry: LiveSession): Path {
        Files.createDirectories(dir)
        val file = entryFile(dir, entry.pid)
        val tmp = file.resolveSibling("${file.fileName}.${UUID.randomUUID().toString().take(8)}.tmp")
        Files.deleteIfExists(tmp)
        OwnerOnly.write(tmp, Json.write(entry))
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
        return file
    }

    /** Removes `<dir>/<pid>.json` unconditionally (when the owner knows the app is stopping). */
    @JvmStatic
    fun remove(dir: Path, pid: Long) {
        if (pid <= 0) return
        runCatching { Files.deleteIfExists(entryFile(dir, pid)) }
    }

    /** Removes `<dir>/<pid>.json` only when [pid] is no longer alive. */
    @JvmStatic
    fun removeIfDead(dir: Path, pid: Long, isAlive: (Long) -> Boolean = ::processAlive) {
        if (pid <= 0 || isAlive(pid)) return
        runCatching { Files.deleteIfExists(entryFile(dir, pid)) }
    }

    /**
     * Reads all live entries in [dir] whose process is alive and whose handshake file exists, matches [LiveSession.pid],
     * and carries a token (never matches supervised launches). Prunes stale files for dead PIDs.
     */
    @JvmStatic
    fun listLive(dir: Path, isAlive: (Long) -> Boolean = ::processAlive): List<ResolvedLiveSession> {
        if (!Files.isDirectory(dir)) return emptyList()
        val files = runCatching {
            Files.list(dir).use { s -> s.filter { it.fileName.toString().endsWith(".json") }.toList() }
        }.getOrDefault(emptyList())
        val live = ArrayList<ResolvedLiveSession>()
        for (file in files) {
            val entry = runCatching { Json.MAPPER.readValue(Files.readString(file), LiveSession::class.java) }.getOrNull()
            if (entry == null || entry.pid <= 0) continue
            if (!isAlive(entry.pid)) {
                runCatching { Files.deleteIfExists(file) }
                continue
            }
            val hsPath = runCatching { Path.of(entry.handshakePath) }.getOrNull() ?: continue
            val hs = runCatching { if (Files.isRegularFile(hsPath)) Handshake.readFrom(hsPath) else null }.getOrNull() ?: continue
            if (hs.pid != entry.pid || hs.token == null) continue
            live += ResolvedLiveSession(entry, hsPath, hs)
        }
        return live.sortedByDescending { it.entry.startedAt ?: it.handshake.startedAt }
    }

    /**
     * Live sessions matching [workspaceDir], ranked by specificity (only the highest-priority non-empty tier is returned):
     * 1. Exact `projectDir` or `moduleDir` match
     * 2. Submodule match (`projectDir` or `moduleDir` under [workspaceDir])
     * 3. Ancestor match ([workspaceDir] under `projectDir`, when `moduleDir` is absent or also an ancestor of [workspaceDir])
     * 4. Inspect-only match (`projectDir == null && moduleDir == null` and `workingDir` at or under [workspaceDir])
     */
    @JvmStatic
    fun match(
        dir: Path,
        workspaceDir: Path,
        isAlive: (Long) -> Boolean = ::processAlive,
    ): List<ResolvedLiveSession> {
        val ws = canonical(workspaceDir)
        val all = listLive(dir, isAlive)
        if (all.isEmpty()) return emptyList()
        val tiered = all.mapNotNull { item ->
            tierOf(item.entry, ws)?.let { tier -> tier to item }
        }
        val best = tiered.minOfOrNull { it.first } ?: return emptyList()
        return tiered.filter { it.first == best }.map { it.second }
    }

    private fun tierOf(e: LiveSession, ws: Path): Int? {
        val proj = e.projectDir?.takeIf { it.isNotBlank() }?.let { canonical(Path.of(it)) }
        val mod = e.moduleDir?.takeIf { it.isNotBlank() }?.let { canonical(Path.of(it)) }
        val wd = e.workingDir?.takeIf { it.isNotBlank() }?.let { canonical(Path.of(it)) }
        if (proj == ws || mod == ws) return 1
        if ((proj != null && proj.startsWith(ws)) || (mod != null && mod.startsWith(ws))) return 2
        if (proj != null && ws.startsWith(proj) && (mod == null || ws.startsWith(mod))) return 3
        if (proj == null && mod == null && wd != null && wd.startsWith(ws)) return 4
        return null
    }

    /** Resolves symlinks when the path exists, else falls back to normalized absolute path. */
    @JvmStatic
    fun canonical(p: Path): Path = runCatching { p.toRealPath() }.getOrElse { p.toAbsolutePath().normalize() }

    private fun processAlive(pid: Long): Boolean = pid > 0 && ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
}
