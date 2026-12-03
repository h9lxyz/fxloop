package org.lab59.fxloop.protocol

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class LiveSessionIndexTest {
    private fun writeHandshake(dir: Path, pid: Long, token: String? = "tok-$pid", mode: String = "attach", startedAt: Long = 1000L): Path {
        Files.createDirectories(dir)
        val file = dir.resolve("handshake.json")
        Handshake(Fcp.VERSION, pid, 12345, startedAt, mode, token).writeTo(file)
        return file
    }

    @Test
    fun `write uses owner-only permissions and round-trips`(@TempDir tmp: Path) {
        val liveDir = tmp.resolve("live")
        val hs = writeHandshake(tmp.resolve("app/target/fxloop"), 101)
        val entry = LiveSession(
            pid = 101,
            projectDir = tmp.resolve("app").toString(),
            moduleDir = tmp.resolve("app").toString(),
            workingDir = tmp.resolve("app").toString(),
            handshakePath = hs.toString(),
            mainClass = "demo.App",
            mode = "embedded",
            startedAt = 2000L,
        )
        val file = LiveSessionIndex.write(liveDir, entry)
        assertThat(file).isEqualTo(liveDir.resolve("101.json")).isRegularFile()
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------")
        }
        val listed = LiveSessionIndex.listLive(liveDir) { it == 101L }
        assertThat(listed).hasSize(1)
        assertThat(listed.single().entry).isEqualTo(entry)
        assertThat(listed.single().handshake.pid).isEqualTo(101L)
    }

    @Test
    fun `listLive prunes dead pids and ignores tokenless or missing handshakes without pruning live ones`(@TempDir tmp: Path) {
        val liveDir = tmp.resolve("live")
        val deadHs = writeHandshake(tmp.resolve("dead"), 200)
        val supervisedHs = writeHandshake(tmp.resolve("sup"), 201, token = null, mode = "javaagent")
        val aliveMissingHs = tmp.resolve("clean/handshake.json")
        val okHs = writeHandshake(tmp.resolve("ok"), 203)

        LiveSessionIndex.write(liveDir, LiveSession(200, handshakePath = deadHs.toString()))
        LiveSessionIndex.write(liveDir, LiveSession(201, handshakePath = supervisedHs.toString()))
        LiveSessionIndex.write(liveDir, LiveSession(202, handshakePath = aliveMissingHs.toString()))
        LiveSessionIndex.write(liveDir, LiveSession(203, handshakePath = okHs.toString()))

        val alive = setOf(201L, 202L, 203L)
        val listed = LiveSessionIndex.listLive(liveDir) { it in alive }
        assertThat(listed.map { it.entry.pid }).containsExactly(203L)
        assertThat(liveDir.resolve("200.json")).describedAs("dead pid pruned").doesNotExist()
        assertThat(liveDir.resolve("202.json")).describedAs("live pid kept while handshake is republished").exists()

        LiveSessionIndex.removeIfDead(liveDir, 203L) { true }
        assertThat(liveDir.resolve("203.json")).exists()
        LiveSessionIndex.removeIfDead(liveDir, 203L) { false }
        assertThat(liveDir.resolve("203.json")).doesNotExist()
    }

    @Test
    fun `match ranks exact, submodule, ancestor, and inspect-only sessions and rejects siblings`(@TempDir tmp: Path) {
        val liveDir = tmp.resolve("live")
        val repo = Files.createDirectories(tmp.resolve("repo"))
        val appA = Files.createDirectories(repo.resolve("app-a"))
        val appB = Files.createDirectories(repo.resolve("app-b"))
        val other = Files.createDirectories(tmp.resolve("other"))

        val hsA = writeHandshake(appA.resolve("target/fxloop"), 301, startedAt = 100)
        val hsInspect = writeHandshake(tmp.resolve("attached/302/target/fxloop"), 302, startedAt = 200)
        val hsOther = writeHandshake(other.resolve("target/fxloop"), 303, startedAt = 300)

        LiveSessionIndex.write(liveDir, LiveSession(301, projectDir = appA.toString(), moduleDir = appA.toString(),
            workingDir = repo.toString(), handshakePath = hsA.toString(), mainClass = "a.Main", mode = "embedded", startedAt = 100))
        LiveSessionIndex.write(liveDir, LiveSession(302, projectDir = null, moduleDir = null,
            workingDir = repo.toString(), handshakePath = hsInspect.toString(), mainClass = "jar.Main", mode = "attached", startedAt = 200))
        LiveSessionIndex.write(liveDir, LiveSession(303, projectDir = other.toString(), moduleDir = other.toString(),
            workingDir = other.toString(), handshakePath = hsOther.toString(), mainClass = "o.Main", mode = "embedded", startedAt = 300))

        val alive: (Long) -> Boolean = { true }
        // Workspace root matches submodule app-a (tier 2) over inspect-only (tier 4)
        assertThat(LiveSessionIndex.match(liveDir, repo, alive).map { it.entry.pid }).containsExactly(301L)
        // Opening submodule directly hits tier 1 exact match
        assertThat(LiveSessionIndex.match(liveDir, appA, alive).map { it.entry.pid }).containsExactly(301L)
        // Sibling module must not match app-a or the repo-root inspect-only session
        assertThat(LiveSessionIndex.match(liveDir, appB, alive)).isEmpty()
        // A subdirectory of app-a matches via ancestor tier 3
        val src = Files.createDirectories(appA.resolve("src"))
        assertThat(LiveSessionIndex.match(liveDir, src, alive).map { it.entry.pid }).containsExactly(301L)
        // When only the inspect-only session is alive (dead 301/303 are pruned), workspace root matches 302 via workingDir
        assertThat(LiveSessionIndex.match(liveDir, repo) { it == 302L }.map { it.entry.pid }).containsExactly(302L)

        // Gradle multi-project where projectDir is root and moduleDir is app-a: app-b must NOT match
        val hsGradle = writeHandshake(repo.resolve("build/fxloop"), 304, startedAt = 400)
        LiveSessionIndex.write(liveDir, LiveSession(304, projectDir = repo.toString(), moduleDir = appA.toString(),
            workingDir = repo.toString(), handshakePath = hsGradle.toString(), mainClass = "g.Main", mode = "embedded", startedAt = 400))
        assertThat(LiveSessionIndex.match(liveDir, appB) { it == 304L }).isEmpty()
        assertThat(LiveSessionIndex.match(liveDir, appA) { it == 304L }.map { it.entry.pid }).containsExactly(304L)
    }
}
