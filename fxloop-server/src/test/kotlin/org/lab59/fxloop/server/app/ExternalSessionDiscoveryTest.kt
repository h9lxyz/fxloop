package org.lab59.fxloop.server.app

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.lab59.fxloop.launch.LaunchDescriptor
import org.lab59.fxloop.protocol.Fcp
import org.lab59.fxloop.protocol.FcpCodec
import org.lab59.fxloop.protocol.FcpFrame
import org.lab59.fxloop.protocol.Handshake
import org.lab59.fxloop.protocol.Json
import org.lab59.fxloop.protocol.LiveSession
import org.lab59.fxloop.protocol.LiveSessionIndex
import org.lab59.fxloop.server.Config
import org.lab59.fxloop.server.attach.JvmFacts
import org.lab59.fxloop.server.registry
import org.lab59.fxloop.server.tools.Ctx
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread

class ExternalSessionDiscoveryTest {
    /** Minimal loopback FCP mock agent that authenticates [token] and answers hello/getUiErrors/status. */
    private class MockFcpAgent(private val token: String) : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        @Volatile private var closed = false
        private val worker = thread(isDaemon = true, name = "mock-fcp-agent") {
            while (!closed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true, name = "mock-fcp-conn") {
                    sock.use { s ->
                        val codec = FcpCodec(s.getInputStream(), s.getOutputStream())
                        while (!closed) {
                            val req = runCatching { codec.read() }.getOrNull() ?: break
                            val res = when (req.method) {
                                Fcp.Method.HELLO -> {
                                    check(req.params?.path("token")?.asText() == token) { "bad token" }
                                    Json.obj {
                                        put("fcpVersion", Fcp.VERSION)
                                        put("javaVersion", "21")
                                        put("vmName", "MockVM")
                                        put("redefineSupported", true)
                                    }
                                }
                                Fcp.Method.GET_UI_ERRORS -> Json.obj { putArray("errors"); put("lastSeq", 0) }
                                Fcp.Method.STATUS -> Json.obj {
                                    putArray("windows").addObject().put("index", 0).put("type", "STAGE").put("title", "Mock Window")
                                    putArray("fxml")
                                    put("redefineSupported", true)
                                }
                                else -> Json.obj()
                            }
                            codec.write(FcpFrame.result(req.id, res))
                        }
                    }
                }
            }
        }

        override fun close() {
            closed = true
            runCatching { server.close() }
            worker.join(2000)
        }
    }

    private fun fxFacts(
        pid: Long,
        cp: List<Path>,
        userDir: Path,
        main: String = "demo.App",
        jvmArgs: String = "",
        javafx: Boolean = true,
    ): JvmFacts {
        val props = HashMap<String, String>()
        props["user.dir"] = userDir.toString()
        props["java.class.path"] = cp.joinToString(File.pathSeparator)
        props["sun.java.command"] = main
        props["java.specification.version"] = "21"
        if (javafx) props["javafx.runtime.version"] = "21.0.2"
        return JvmFacts(pid, props, if (jvmArgs.isEmpty()) emptyMap() else mapOf("sun.jvm.args" to jvmArgs))
    }

    @Test
    fun `fx_get_app_status automatically takes over a multi-module attach session via live index`(@TempDir tmp: Path) {
        val repo = Files.createDirectories(tmp.resolve("repo"))
        Files.writeString(repo.resolve("pom.xml"), "<project><packaging>pom</packaging></project>")
        val desktop = Files.createDirectories(repo.resolve("desktop"))
        Files.writeString(desktop.resolve("pom.xml"), "<project/>")
        val fxloopDir = Files.createDirectories(desktop.resolve("target/fxloop"))
        val liveDir = tmp.resolve("live")
        val token = "multi-module-token"
        MockFcpAgent(token).use { agent ->
            val hsFile = fxloopDir.resolve("handshake.json")
            Handshake(Fcp.VERSION, 4242L, agent.port, 1000L, "attach", token).writeTo(hsFile)
            LaunchDescriptor(
                buildTool = "maven",
                mainClass = "demo.DesktopApp",
                workingDir = desktop.toString(),
                outputDir = desktop.resolve("target/classes").toString(),
            ).writeTo(fxloopDir.resolve(LaunchDescriptor.FILE_NAME))
            LiveSessionIndex.write(liveDir, LiveSession(
                pid = 4242L,
                projectDir = desktop.toString(),
                moduleDir = desktop.toString(),
                workingDir = repo.toString(),
                handshakePath = hsFile.toString(),
                mainClass = "demo.DesktopApp",
                mode = "embedded",
                startedAt = 1000L,
            ))

            val cfg = Config(projectDir = repo, watchMode = "off", browser = "none")
            val session = AppSession(cfg, liveDir = liveDir, workspaceHome = tmp, jvmApps = { emptyList() }, isAlive = { it == 4242L })
            val ctx = Ctx(cfg, session)
            try {
                val reg = registry(ctx)
                val res = reg.call("fx_get_app_status")
                assertThat(res.isError).describedAs(res.text).isFalse()
                assertThat(res.text).contains("connected to the app the developer is running")
                val st = res.structured!!
                assertThat(st["state"].asText()).isEqualTo("running")
                assertThat(st["mode"].asText()).isEqualTo("embedded")
                assertThat(st["pid"].asLong()).isEqualTo(4242L)
                assertThat(st["mainClass"].asText()).isEqualTo("demo.DesktopApp")
                assertThat(session.externalFxloopDir).isEqualTo(fxloopDir.toAbsolutePath().normalize())

                // Inspector advertisement lands next to the external handshake so InspectorHelper redirects cleanly
                ctx.ensureViewer(0)
                val advert = fxloopDir.resolve(Ctx.INSPECTOR_FILE)
                assertThat(advert).isRegularFile()
                assertThat(Ctx.advertisedInspector(advert)).contains("/inspect?t=")
            } finally {
                ctx.shutdown()
            }
            assertThat(fxloopDir.resolve(Ctx.INSPECTOR_FILE)).doesNotExist()
        }
    }

    @Test
    fun `fx_get_app_status takes over an inspect-only attach session via live index`(@TempDir tmp: Path) {
        val repo = Files.createDirectories(tmp.resolve("repo"))
        val attachedDir = Files.createDirectories(tmp.resolve("home/.fxloop/attached/5151/target/fxloop"))
        val liveDir = tmp.resolve("live")
        val token = "inspect-only-token"
        MockFcpAgent(token).use { agent ->
            val hsFile = attachedDir.resolve("handshake.json")
            Handshake(Fcp.VERSION, 5151L, agent.port, 1000L, "attach", token).writeTo(hsFile)
            LiveSessionIndex.write(liveDir, LiveSession(
                pid = 5151L,
                projectDir = null,
                moduleDir = null,
                workingDir = repo.toString(),
                handshakePath = hsFile.toString(),
                mainClass = "app.jar",
                mode = "attached",
                startedAt = 1000L,
            ))

            val cfg = Config(projectDir = repo, watchMode = "off", browser = "none")
            val session = AppSession(cfg, liveDir = liveDir, workspaceHome = tmp.resolve("home"), jvmApps = { emptyList() }, isAlive = { it == 5151L })
            val ctx = Ctx(cfg, session)
            try {
                val res = registry(ctx).call("fx_get_app_status")
                assertThat(res.isError).describedAs(res.text).isFalse()
                assertThat(res.text).contains("connected to the already-attached app")
                assertThat(res.structured!!["mode"].asText()).isEqualTo("attached")
                assertThat(res.structured!!["pid"].asLong()).isEqualTo(5151L)
                assertThat(session.descriptor).isNull()
            } finally {
                ctx.shutdown()
            }
        }
    }

    @Test
    fun `fx_get_app_status reports an unattached running workspace app instead of launching a duplicate`(@TempDir tmp: Path) {
        val repo = Files.createDirectories(tmp.resolve("repo"))
        Files.writeString(repo.resolve("pom.xml"), "<project/>")
        val classes = Files.createDirectories(repo.resolve("app/target/classes"))
        Files.writeString(repo.resolve("app/pom.xml"), "<project/>")
        val other = Files.createDirectories(tmp.resolve("other"))
        Files.writeString(other.resolve("pom.xml"), "<project/>")
        val otherClasses = Files.createDirectories(other.resolve("target/classes"))

        val matchingApp = fxFacts(7001L, listOf(classes), repo, main = "demo.MainApp")
        val otherApp = fxFacts(7002L, listOf(otherClasses), other, main = "other.OtherApp")
        val supervisedApp = fxFacts(7003L, listOf(classes), repo, main = "demo.SupApp",
            jvmArgs = "-javaagent:/tmp/fxloop-agent.jar=handshake=/tmp/h.json,tokenFile=/tmp/token")
        val nonFxApp = fxFacts(7004L, listOf(classes), repo, main = "demo.BatchJob", javafx = false)

        val cfg = Config(projectDir = repo, watchMode = "off", browser = "none")
        val session = AppSession(
            cfg,
            liveDir = tmp.resolve("live"),
            workspaceHome = tmp,
            jvmApps = { listOf(matchingApp, otherApp, supervisedApp, nonFxApp) },
            isAlive = { false },
        )
        val ctx = Ctx(cfg, session)
        try {
            val res = registry(ctx).call("fx_get_app_status")
            assertThat(res.isError).isFalse()
            val st = res.structured!!
            assertThat(st["state"].asText()).isEqualTo("new")
            assertThat(st["fcpConnected"].asBoolean()).isFalse()
            assertThat(st["runningApps"].size()).isEqualTo(1)
            assertThat(st["runningApps"][0]["pid"].asLong()).isEqualTo(7001L)
            assertThat(st["runningApps"][0]["mainClass"].asText()).isEqualTo("demo.MainApp")
            assertThat(st["runningApps"][0]["attached"].asBoolean()).isFalse()
            assertThat(st["hint"].asText()).contains("fx_attach(pid=7001)").contains("fx_start_app")
            assertThat(res.text).contains("7001").contains("fx_attach(pid=7001)").contains("fx_start_app")
        } finally {
            ctx.shutdown()
        }
    }

    @Test
    fun `fx_get_app_status lists multiple matching live sessions and fx_connect_existing connects to a chosen one`(@TempDir tmp: Path) {
        val repo = Files.createDirectories(tmp.resolve("repo"))
        val app1 = Files.createDirectories(repo.resolve("app1"))
        val app2 = Files.createDirectories(repo.resolve("app2"))
        val liveDir = tmp.resolve("live")
        MockFcpAgent("tok-1").use { a1 ->
            MockFcpAgent("tok-2").use { a2 ->
                val hs1 = Files.createDirectories(app1.resolve("target/fxloop")).resolve("handshake.json")
                val hs2 = Files.createDirectories(tmp.resolve("outside/attached/8002")).resolve("handshake.json")
                Handshake(Fcp.VERSION, 8001L, a1.port, 100L, "attach", "tok-1").writeTo(hs1)
                Handshake(Fcp.VERSION, 8002L, a2.port, 200L, "attach", "tok-2").writeTo(hs2)
                LiveSessionIndex.write(liveDir, LiveSession(8001L, app1.toString(), app1.toString(), repo.toString(), hs1.toString(), "a.One", "embedded", 100L))
                LiveSessionIndex.write(liveDir, LiveSession(8002L, app2.toString(), app2.toString(), repo.toString(), hs2.toString(), "a.Two", "attached", 200L))

                val cfg = Config(projectDir = repo, watchMode = "off", browser = "none")
                val session = AppSession(cfg, liveDir = liveDir, workspaceHome = tmp, jvmApps = { emptyList() }, isAlive = { it in setOf(8001L, 8002L) })
                val ctx = Ctx(cfg, session)
                try {
                    val reg = registry(ctx)
                    val status = reg.call("fx_get_app_status")
                    assertThat(status.isError).isFalse()
                    assertThat(status.structured!!["state"].asText()).isEqualTo("new")
                    assertThat(status.structured!!["runningApps"].size()).isEqualTo(2)
                    assertThat(status.structured!!["runningApps"].map { it["pid"].asLong() }).containsExactly(8002L, 8001L)
                    assertThat(status.text).contains("fx_connect_existing")

                    // Choosing an indexed path outside projectDir succeeds, while arbitrary outside paths remain confined
                    val bad = reg.call("fx_connect_existing", Json.obj { put("handshakePath", tmp.resolve("outside/evil.json").toString()) })
                    assertThat(bad.isError).isTrue()
                    assertThat(bad.structured!!["code"].asText()).isEqualTo("BAD_REQUEST")

                    val ok = reg.call("fx_connect_existing", Json.obj { put("handshakePath", hs2.toString()) })
                    assertThat(ok.isError).describedAs(ok.text).isFalse()
                    assertThat(ok.structured!!["pid"].asLong()).isEqualTo(8002L)
                    assertThat(ok.structured!!["mode"].asText()).isEqualTo("attached")
                } finally {
                    ctx.shutdown()
                }
            }
        }
    }

    @Test
    fun `findWorkspaceApps matches shaded jars inside workspace and respects home guard and attach flag`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val ws = Files.createDirectories(home.resolve("my-app"))
        val jar = Files.writeString(Files.createDirectories(ws.resolve("target")).resolve("my-app.jar"), "jar")
        val jarFacts = fxFacts(9001L, listOf(jar), ws, main = "my-app.jar")

        assertThat(AppSession.findWorkspaceApps(listOf(jarFacts), ws, home).map { it.pid }).containsExactly(9001L)
        // Opening home directory itself must not loosely match every jar under home
        assertThat(AppSession.findWorkspaceApps(listOf(jarFacts), home, home)).isEmpty()

        // -Dfxloop.attach=false disables unattached scanning
        System.setProperty("fxloop.attach", "false")
        try {
            val session = AppSession(Config(projectDir = ws), liveDir = tmp.resolve("live"), workspaceHome = home, jvmApps = { listOf(jarFacts) })
            assertThat(session.detectUnattachedWorkspaceApps()).isEmpty()
        } finally {
            System.clearProperty("fxloop.attach")
        }
    }
}
