package org.lab59.fxloop.server.app

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.lab59.fxloop.protocol.Fcp
import org.lab59.fxloop.protocol.FcpException
import org.lab59.fxloop.protocol.Handshake
import org.lab59.fxloop.protocol.Json
import org.lab59.fxloop.launch.LaunchDescriptor
import org.lab59.fxloop.protocol.LiveSessionIndex
import org.lab59.fxloop.protocol.OwnerOnly
import org.lab59.fxloop.protocol.ResolvedLiveSession
import org.lab59.fxloop.protocol.Tokens
import org.lab59.fxloop.server.Config
import org.lab59.fxloop.server.attach.AttachInference
import org.lab59.fxloop.server.attach.JvmFacts
import org.lab59.fxloop.server.attach.JvmScan
import org.lab59.fxloop.server.mcp.ToolException
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.concurrent.thread

/**
 * Supervises the application child process and owns the FCP connection (PRD 01 §3, §8). The MCP session never
 * lives inside the app, so it survives every restart (D4).
 */
class AppSession(
    val config: Config,
    private val liveDir: Path = LiveSessionIndex.defaultDir(),
    private val workspaceHome: Path = Path.of(System.getProperty("user.home")),
    private val jvmApps: () -> List<JvmFacts> = { JvmScan.javafxApps(timeoutMs = UNATTACHED_SCAN_TIMEOUT_MS) },
    private val isAlive: (Long) -> Boolean = { pid -> pid > 0 && ProcessHandle.of(pid).map { it.isAlive }.orElse(false) },
) {
    enum class State { NEW, STARTING, RUNNING, EXITED, STOPPED }
    enum class Mode { LAUNCHED, EMBEDDED, ATTACHED }

    /** An external app already running with FXLoop (direct handshake or user-level live-session index). */
    data class OutsideSession(val handshakeFile: Path, val handshake: Handshake, val mode: Mode)

    /** An unattached JavaFX JVM running classes or jars from this workspace. */
    data class WorkspaceApp(
        val pid: Long,
        val mainClass: String?,
        val displayName: String,
        val projectDir: Path?,
        val moduleDir: Path?,
    )

    private val log = LoggerFactory.getLogger(AppSession::class.java)
    val build = BuildTool(config)
    val stdout = LogRing(2000)
    val stderr = LogRing(2000)
    val errors = EventRing(500)
    val appLogs = EventRing(2000)
    private val restartListeners = ArrayList<() -> Unit>()
    private val eventListeners = java.util.concurrent.CopyOnWriteArrayList<(String, JsonNode) -> Unit>()
    private val connectedListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private val detachedListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private val detachedPids = HashSet<Long>()

    @Volatile var state = State.NEW
        private set
    @Volatile var mode = Mode.LAUNCHED
        private set
    @Volatile var descriptor: LaunchDescriptor? = null
        private set
    /** Why an attached session fell back to inspect-only (e.g. "it runs from jars only"), or null when reloadable. */
    @Volatile var inspectOnlyReason: String? = null
        private set
    @Volatile var lastStartupMs = 0L
        private set
    /** Whether the running app was launched with JBR enhanced redefinition (structural hot-swaps). */
    @Volatile var enhancedRedefinition = false
        private set
    @Volatile var pid = 0L
        private set
    @Volatile private var process: Process? = null

    /** The launched tree as seen right after the handshake (wrapper children + app JVM), see [killProcess]. */
    @Volatile private var launchedTree: List<ProcessHandle> = emptyList()
    @Volatile private var fcp: FcpClient? = null
    @Volatile var startedAt = 0L
        private set
    /** The connected developer-run app was started with the inspector's "Try it live" on (handshake `inspectorEdit`). */
    @Volatile var appInspectorEdit = false
        private set
    /** Parent directory of the external handshake we connected to (may differ from [fxloopDir] in multi-module or inspect-only sessions). */
    @Volatile var externalFxloopDir: Path? = null
        private set
    @Volatile private var exitCode: Int? = null
    private var launchCounter = 0L

    val fxloopDir: Path get() = build.fxloopDir

    /** Called after every (re)launch, e.g. to re-baseline reload change detection. */
    fun onLaunched(listener: () -> Unit) {
        restartListeners += listener
    }

    /** Receives agent events other than uiError/appLog (humanAction, humanPick, humanRestartRequest, controlModeChanged, inspectorRequested). */
    fun onAgentEvent(listener: (String, JsonNode) -> Unit) {
        eventListeners += listener
    }

    /** Called after [connectExisting] succeeded (embedded or attached agents; supervised launches use [onLaunched]). */
    fun onConnected(listener: () -> Unit) {
        connectedListeners += listener
    }

    /** Called after [detach] disconnected from an embedded or attached app. */
    fun onDetached(listener: () -> Unit) {
        detachedListeners += listener
    }

    /** Implicit start on first use (PRD 01 §14 Q1). Returns true when this call started the app. */
    @Synchronized
    fun ensureStarted(): Boolean {
        if (state != State.NEW) return false
        start()
        return true
    }

    /**
     * Connected FCP client or an actionable error. Auto-starts a never-started app. Takes the monitor only for that
     * first start: a reload holding the [org.lab59.fxloop.server.loop.Reloader] lock calls in here while a restart holds
     * this monitor and waits for the Reloader lock (re-baselining after launch), which deadlocked.
     */
    fun fcp(): FcpClient {
        if (state == State.NEW) ensureStarted()
        val c = fcp
        if (c == null || !c.isOpen) {
            refreshExit()
            throw ToolException("APP_NOT_RUNNING",
                "the application is ${state.name.lowercase()}" + (exitCode?.let { " (exit code $it)" } ?: ""),
                "call fx_start_app (or fx_restart_app); see fx_get_logs for why it stopped")
        }
        return c
    }

    val connected: Boolean get() = fcp?.isOpen == true

    @JvmOverloads
    fun call(method: String, params: ObjectNode = Json.obj(), timeoutMs: Long = FcpClient.DEFAULT_TIMEOUT_MS): JsonNode =
        fcp().request(method, params, timeoutMs)

    /**
     * @param reuseDescriptor skip the build-tool prepare and relaunch from the last `launch.json` (reload restart fast path)
     * @param ignoreOutside launch a fresh FXLoop-supervised copy even when an external app's handshake is live
     */
    @Synchronized
    fun start(reuseDescriptor: Boolean = false, ignoreOutside: Boolean = false) {
        refreshExit()
        if (state == State.RUNNING || state == State.STARTING) {
            throw ToolException("ALREADY_RUNNING", "the application is already running (pid $pid)",
                if (mode == Mode.LAUNCHED) "use fx_restart_app to relaunch"
                else "use fx_start_app{takeOver:true} (or fx_detach + fx_start_app) to switch to an FXLoop-managed launch")
        }
        if (!ignoreOutside) {
            runningOutside()?.let { out ->
                log.info("connecting to the app already running from this project (pid {}, {})", out.handshake.pid, out.handshake.mode)
                connectExisting(out.handshakeFile, out.mode)
                return
            }
        }
        val t0 = System.currentTimeMillis()
        killProcess() // leftovers of a crashed launch (wrapper gone, children alive) are reaped before relaunching
        state = State.STARTING
        mode = Mode.LAUNCHED
        inspectOnlyReason = null
        externalFxloopDir = null
        appInspectorEdit = false
        exitCode = null
        var ok = false
        try {
            val d = descriptor?.takeIf { reuseDescriptor } ?: build.prepare()
            descriptor = d
            launchWithDisplayRetry(d)
            lastStartupMs = System.currentTimeMillis() - t0
            state = State.RUNNING
            ok = true
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ToolException("LAUNCH_FAILED", "launch interrupted", "call fx_start_app again")
        } catch (e: IOException) {
            throw ToolException("LAUNCH_FAILED", "cannot launch the app: ${e.message}", "check fx_get_logs, then fx_start_app")
        } finally {
            // any failure — checked exceptions included — must not leave a half-started app tree behind
            if (!ok) {
                fcp?.close()
                fcp = null
                killProcess()
                state = State.EXITED
            }
        }
        restartListeners.forEach { it() }
    }

    /**
     * `xvfb-run -a` picks a free display by probing lock files, which races when several launches (other sessions,
     * parallel test runs) start at once: the loser's Xvfb fails and the app exits immediately. Retry those.
     */
    private fun launchWithDisplayRetry(d: LaunchDescriptor) {
        var attempt = 0
        while (true) {
            try {
                launch(d)
                return
            } catch (e: ToolException) {
                val displayRace = config.headless.equals("xvfb", true) && e.code == "APP_EXITED" &&
                    DISPLAY_FAILURE.containsMatchIn(e.message.orEmpty())
                if (!displayRace || ++attempt > 2) throw e
                log.info("Xvfb display race (attempt {}), retrying launch", attempt)
                killProcess()
                Thread.sleep(200L + (System.nanoTime() % 800))
            }
        }
    }

    private fun launch(d: LaunchDescriptor) {
        val dir = fxloopDir
        Files.createDirectories(dir)
        val handshake = dir.resolve("handshake.json")
        Files.deleteIfExists(handshake)
        val token = Tokens.generate()
        val tokenFile = OwnerOnly.write(dir.resolve("token"), token)
        val cmd = ArrayList<String>()
        if (config.headless.equals("xvfb", true)) cmd += listOf("xvfb-run", "-a", "-s", "-screen 0 1600x1200x24")
        cmd += javaExecutable()
        cmd += Headless.jvmArgs(config)
        cmd += d.jvmArgs
        cmd += config.jvmArgs
        if (config.testMode) cmd += "-Dfxloop.test=true"
        // G10: JetBrains Runtime enhanced redefinition (structural hot-swaps); auto-enabled on JBR, FXLOOP_JBR overrides
        val enhanced = config.jbr ?: isJbr(Path.of(javaHome()))
        if (enhanced && ENHANCED_REDEFINITION !in d.jvmArgs + config.jvmArgs) cmd += ENHANCED_REDEFINITION
        enhancedRedefinition = enhanced || ENHANCED_REDEFINITION in d.jvmArgs + config.jvmArgs
        cmd += "-javaagent:${agentJar()}=handshake=$handshake,tokenFile=$tokenFile,state=${dir.resolve("state.json")}," +
            "logs=${config.captureAppLogs},ownerPid=${ProcessHandle.current().pid()}"
        val classpath = buildList {
            if (d.mainModule == null) add(d.outputDir)
            addAll(d.classpath)
            addAll(Headless.extraClasspath(config, d))
        }
        if (d.modulePath.isNotEmpty()) cmd += listOf("--module-path", d.modulePath.joinToString(File.pathSeparator))
        if (d.addModules.isNotEmpty()) cmd += listOf("--add-modules", d.addModules.joinToString(","))
        if (classpath.isNotEmpty()) cmd += listOf("-cp", classpath.joinToString(File.pathSeparator))
        if (d.mainModule != null) cmd += listOf("-m", "${d.mainModule}/${d.mainClass}") else cmd += config.mainClass ?: d.mainClass
        cmd += d.appArgs
        cmd += config.appArgs
        log.info("launching {} ({} classpath entries)", d.mainClass, classpath.size)
        stdout.clear()
        stderr.clear()
        val p = try {
            val pb = ProcessBuilder(cmd).directory(File(d.workingDir))
            if (config.headless.equals("xvfb", true)) {
                // xvfb-run creates its auth dir via `mktemp -d`: keep it inside the project, never in shared /tmp
                val xvfbTmp = Files.createDirectories(dir.resolve("xvfb-tmp"))
                pb.environment()["TMPDIR"] = xvfbTmp.toString()
            }
            ProcessTree.track(pb.start())
        } catch (e: IOException) {
            throw ToolException("LAUNCH_FAILED", "cannot launch the app: ${e.message}", "check FXLOOP_JAVA_HOME / agent jar")
        }
        p.outputStream.close()
        process = p
        pid = p.pid()
        startedAt = System.currentTimeMillis()
        newLaunch()
        pump(p.inputStream, stdout, "stdout")
        pump(p.errorStream, stderr, "stderr")
        val hs = awaitHandshake(handshake, p)
        launchedTree = (p.descendants().toList() + listOfNotNull(ProcessHandle.of(hs.pid).orElse(null))).distinct()
        connect(hs.port, token)
    }

    private fun newLaunch() {
        val id = ++launchCounter
        errors.newLaunch(id)
        appLogs.newLaunch(id)
    }

    private fun awaitHandshake(file: Path, p: Process): Handshake {
        val deadline = System.currentTimeMillis() + config.startupTimeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!p.isAlive) {
                Thread.sleep(200) // let the pumps drain
                throw ToolException("APP_EXITED", "the app exited during startup (exit code ${p.exitValue()}). Last log lines:\n${logTail(50)}",
                    "fix the startup error above, then fx_start_app")
            }
            if (Files.exists(file)) runCatching { return Handshake.readFrom(file) }
            Thread.sleep(50)
        }
        throw ToolException("STARTUP_TIMEOUT", "no FCP handshake within ${config.startupTimeoutMs} ms (does the app start JavaFX?). " +
            "Last log lines:\n${logTail(50)}", "check the main class / JavaFX startup; raise FXLOOP_STARTUP_TIMEOUT_MS if the app is slow")
    }

    private fun connect(port: Int, token: String, yieldToAgents: Boolean = false) {
        val c = FcpClient.connect(port, token, ::onEvent, yieldToAgents)
        fcp?.close()
        fcp = c
        // pull anything raised before we connected
        c.request(Fcp.Method.GET_UI_ERRORS, Json.obj { put("sinceSeq", 0) }).path("errors").forEach(errors::add)
    }

    private fun onEvent(event: String, payload: JsonNode?) {
        if (payload == null) return
        when (event) {
            Fcp.Event.UI_ERROR -> errors.add(payload)
            Fcp.Event.APP_LOG -> appLogs.add(payload)
            else -> eventListeners.forEach { l -> runCatching { l(event, payload) } }
        }
    }

    @Synchronized
    fun stop(): ObjectNode {
        if (mode != Mode.LAUNCHED) {
            throw ToolException("NOT_SUPERVISED", "the app is ${mode.name.lowercase()}, not launched by fxloop; stop it where it was started",
                "use fx_detach to disconnect without stopping it, or fx_start_app{takeOver:true} to launch an FXLoop-managed copy")
        }
        fcp?.close()
        fcp = null
        val code = killProcess()
        state = State.STOPPED
        return Json.obj {
            put("stopped", true)
            code?.let { put("exitCode", it) }
        }
    }

    /**
     * Disconnects from an attached or embedded app without stopping its JVM, and remembers its pid so a subsequent
     * [start] launches a fresh FXLoop-managed copy instead of reconnecting to the detached process.
     */
    @Synchronized
    fun detach(): ObjectNode {
        refreshExit()
        if (mode == Mode.LAUNCHED && (state == State.RUNNING || state == State.STARTING)) {
            throw ToolException("SUPERVISED", "the app (pid $pid) was launched by fxloop; detach only applies to attached or embedded apps",
                "use fx_stop_app to stop it or fx_restart_app to relaunch")
        }
        if (!connected && state != State.RUNNING && state != State.STARTING) {
            return Json.obj {
                put("detached", false)
                put("state", state.name.lowercase())
            }
        }
        val oldPid = pid
        val oldMode = mode
        if (oldPid > 0) detachedPids += oldPid
        fcp?.close()
        fcp = null
        descriptor = null
        inspectOnlyReason = null
        externalFxloopDir = null
        appInspectorEdit = false
        pid = 0L
        startedAt = 0L
        exitCode = null
        state = State.STOPPED
        mode = Mode.LAUNCHED
        detachedListeners.forEach { l -> runCatching { l() } }
        return Json.obj {
            put("detached", true)
            if (oldPid > 0) put("previousPid", oldPid)
            put("previousMode", oldMode.name.lowercase())
        }
    }

    /** @param reuseDescriptor see [start]: the caller guarantees `outputDir` is current and no build file changed */
    @Synchronized
    fun restart(reuseDescriptor: Boolean = false): ObjectNode {
        if (mode != Mode.LAUNCHED) {
            throw ToolException("NOT_SUPERVISED", "restart is unavailable in ${mode.name.lowercase()} mode: fxloop did not launch this JVM",
                "restart the app where you started it, or call fx_start_app{takeOver:true} (or fx_detach + fx_start_app) to switch to an FXLoop-managed launch")
        }
        val t0 = System.currentTimeMillis()
        fcp?.close()
        fcp = null
        killProcess()
        state = State.STOPPED // not NEW: a concurrent fcp() must fail fast instead of queueing an implicit start
        val reused = reuseDescriptor && descriptor != null
        start(reused)
        return Json.obj {
            put("restarted", true)
            put("startupMs", System.currentTimeMillis() - t0)
            if (reused) put("prepare", "skipped")
        }
    }

    private fun killProcess(): Int? {
        val p = process ?: return null
        process = null
        val tree = launchedTree
        launchedTree = emptyList()
        val xvfbDirs = xvfbRunDirs(tree)
        // the whole tree: xvfb-run → Xvfb + java, never just the wrapper; plus members re-parented since launch
        ProcessTree.kill(p.toHandle(), tree)
        // xvfb-run removes its temp dir in an EXIT trap that a slow-dying app can make it miss: finish the job
        removeLater(xvfbDirs)
        exitCode = if (p.isAlive) null else p.exitValue()
        return exitCode
    }

    /**
     * Deletes xvfb-run temp dirs off-thread, retrying briefly: an `xauth` spawned by the wrapper's own cleanup may
     * still be writing into the dir right after the tree was killed.
     */
    private fun removeLater(dirs: List<Path>) {
        if (dirs.isEmpty()) return
        thread(isDaemon = true, name = "fxloop-xvfb-tmp-cleanup") {
            repeat(10) {
                dirs.filter { it.toFile().exists() }.forEach { runCatching { it.toFile().deleteRecursively() } }
                if (dirs.none { it.toFile().exists() }) return@thread
                Thread.sleep(300)
            }
        }
    }

    /** `/tmp/xvfb-run.XXXXXX` dirs of Xvfb servers in [tree] (from their `-auth <dir>/Xauthority` argument). */
    private fun xvfbRunDirs(tree: List<ProcessHandle>): List<Path> = tree.mapNotNull { h ->
        XVFB_AUTH.find(h.info().commandLine().orElse(""))?.groupValues?.get(1)?.let(Path::of)
    }.filter { it.fileName.toString().startsWith("xvfb-run.") }

    private fun refreshExit() {
        val p = process
        if (p == null) {
            // embedded/attached: nothing to wait on, so a JVM that died (window closed, build killed) still reads RUNNING
            if (mode != Mode.LAUNCHED && state == State.RUNNING && pid > 0 && !isAlive(pid)) {
                fcp?.close()
                fcp = null
                state = State.EXITED
            }
            return
        }
        // a dead wrapper with a live app (still connected) is not "exited": its tree must still be reaped by stop
        if (!p.isAlive && mode == Mode.LAUNCHED && launchedTree.none { it.isAlive }) {
            exitCode = p.exitValue()
            state = State.EXITED
        }
    }

    /**
     * An app started from this project outside this MCP session (`fxloop-server.jar attach`, `fxloop:run`, `fxloopRun`,
     * `FxLoopDev.install()`), when its JVM is still alive. Checks `<fxloopDir>/handshake.json` first, then the
     * user-level live-session index (`~/.fxloop/live/<pid>.json`, matching workspace/submodules and inspect-only
     * sessions). Supervised launches write no token into the handshake, so they never match.
     */
    internal fun runningOutside(): OutsideSession? {
        val file = fxloopDir.resolve("handshake.json")
        val hs = try {
            if (Files.isRegularFile(file)) Handshake.readFrom(file) else null
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
        if (hs != null && hs.token != null && hs.pid !in detachedPids && isAlive(hs.pid)) {
            return OutsideSession(file, hs, Mode.EMBEDDED)
        }
        val indexed = LiveSessionIndex.match(liveDir, config.projectDir, isAlive)
            .filter { it.handshake.pid !in detachedPids }
        val unique = indexed.singleOrNull() ?: return null
        val externalMode = if (unique.entry.mode.equals("attached", ignoreCase = true)) Mode.ATTACHED else Mode.EMBEDDED
        return OutsideSession(unique.handshakeFile, unique.handshake, externalMode)
    }

    /** All live-indexed external FXLoop sessions matching this workspace in the highest-priority tier. */
    internal fun matchingLiveSessions(): List<ResolvedLiveSession> =
        LiveSessionIndex.match(liveDir, config.projectDir, isAlive)

    /**
     * Scans local JavaFX JVMs for unattached apps running classes or jars from this workspace. Reads system properties
     * only (never loads an agent without explicit user/tool request) and skips JVMs supervised by another FXLoop server.
     */
    internal fun detectUnattachedWorkspaceApps(): List<WorkspaceApp> {
        if (!Config.attachAllowed) return emptyList()
        return findWorkspaceApps(jvmApps(), config.projectDir, workspaceHome)
    }

    /**
     * Connects to an embedded (`FxLoopDev.install()`) or attached agent via its handshake file.
     * @param descriptor replaces the session's descriptor (the `attach` command and `fx_attach` build one from the
     * target JVM's classpath); null clears it for [Mode.ATTACHED] or keeps/reads `launch.json` for [Mode.EMBEDDED]
     * @param inspectOnlyReason why an attached session has no project mapping (shown by reload/status)
     */
    @Synchronized
    fun connectExisting(
        handshakeFile: Path,
        newMode: Mode,
        yieldToAgents: Boolean = false,
        descriptor: LaunchDescriptor? = null,
        inspectOnlyReason: String? = null,
    ): ObjectNode {
        if (mode == Mode.LAUNCHED && process != null) {
            // switching modes would drop the supervised app from supervision: stop it first
            fcp?.close()
            fcp = null
            killProcess()
            state = State.STOPPED
        }
        try {
            val hs = Handshake.readFrom(handshakeFile)
            val token = hs.token ?: throw ToolException("CONFIG", "handshake has no token (it belongs to a supervised launch)",
                "use fx_start_app for supervised apps")
            connect(hs.port, token, yieldToAgents)
            detachedPids.remove(hs.pid)
            mode = newMode
            this.inspectOnlyReason = if (newMode == Mode.ATTACHED) inspectOnlyReason else null
            externalFxloopDir = handshakeFile.toAbsolutePath().normalize().parent
            appInspectorEdit = hs.inspectorEdit == true
            // embedded apps are built from this project: reload tiers need its source roots and output dir (inspect-only attach has none)
            // fxloop:run leaves its launch.json next to the handshake: reuse it instead of building again
            if (descriptor != null) this.descriptor = descriptor
            else if (newMode == Mode.ATTACHED) this.descriptor = null
            else if (newMode == Mode.EMBEDDED && this.descriptor == null) this.descriptor = try {
                handshakeFile.resolveSibling(LaunchDescriptor.FILE_NAME).takeIf { Files.isRegularFile(it) }
                    ?.let(LaunchDescriptor::readFrom) ?: build.prepare()
            } catch (e: RuntimeException) {
                null
            }
            state = State.RUNNING
            pid = hs.pid
            startedAt = hs.startedAt
            process = null
            newLaunch()
            connectedListeners.forEach { l -> runCatching { l() } }
            return status()
        } catch (e: IOException) {
            throw ToolException("CONNECT_FAILED", "cannot connect via $handshakeFile: ${e.message}",
                "check that the app called FxLoopDev.install() and the path is right")
        } catch (e: FcpException) {
            throw ToolException("CONNECT_FAILED", e.message.orEmpty(), "check the handshake file is current")
        }
    }

    fun status(): ObjectNode {
        refreshExit()
        val s = Json.obj {
            put("state", state.name.lowercase())
            put("mode", mode.name.lowercase())
            if (pid > 0) put("pid", pid)
            if (startedAt > 0 && state == State.RUNNING) put("uptimeSec", (System.currentTimeMillis() - startedAt) / 1000)
            exitCode?.let { put("exitCode", it) }
            put("fcpConnected", connected)
        }
        val c = fcp
        if (c != null && c.isOpen) {
            try {
                val st = c.request(Fcp.Method.STATUS, Json.obj(), 5000)
                s.set<JsonNode>("windows", st["windows"])
                s.set<JsonNode>("fxml", st["fxml"])
                s.put("redefineSupported", st.path("redefineSupported").asBoolean())
                listOf("human", "mounts", "pickActive", "scratchCss").forEach { k -> st[k]?.let { s.set<JsonNode>(k, it) } }
                s.put("fcpVersion", c.hello.path("fcpVersion").asInt())
                s.put("javaVersion", c.hello.path("javaVersion").asText())
                s.put("vmName", c.hello.path("vmName").asText())
            } catch (e: FcpException) {
                s.put("statusError", e.message)
            }
        } else {
            s.set<JsonNode>("windows", Json.array())
        }
        descriptor?.let {
            s.put("mainClass", it.mainClass)
            s.put("buildTool", it.buildTool)
            build.prepareRoute?.let { r -> s.put("prepare", r) }
        }
        inspectOnlyReason?.let { s.put("inspectOnlyReason", it) }
        s.put("uiErrors", errors.lastSeq())
        return s
    }

    fun logTail(n: Int): String =
        (stdout.tail(n).map { "[out] $it" } + stderr.tail(n).map { "[err] $it" }).takeLast(n).joinToString("\n")

    private fun pump(input: InputStream, ring: LogRing, name: String) {
        thread(isDaemon = true, name = "fxloop-$name-pump") {
            runCatching { BoundedLines(input, MAX_LINE_CHARS).forEach(ring::add) }
        }
    }

    /** The bundled agent jar, extracted to `<fxloopDir>/fxloop-agent.jar` (or `FXLOOP_AGENT_JAR`). */
    fun agentJar(): Path {
        config.agentJar?.let { return it.toAbsolutePath() }
        val target = fxloopDir.resolve("fxloop-agent.jar")
        AppSession::class.java.getResourceAsStream("/org/lab59/fxloop/server/fxloop-agent.jar").use { input ->
            input ?: throw ToolException("CONFIG", "agent jar not bundled in this server build", "set FXLOOP_AGENT_JAR")
            Files.createDirectories(target.parent)
            Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING)
        }
        return target
    }

    /**
     * Lock-free on purpose: runs from the shutdown hook while start()/restart() may hold the monitor for minutes
     * (a build). Reads the volatile fields and kills the tree directly; [ProcessTree]'s reaper is the backstop.
     */
    fun shutdown() {
        fcp?.close()
        val p = process
        if (p != null && mode == Mode.LAUNCHED) {
            val tree = launchedTree
            val xvfbDirs = xvfbRunDirs(tree)
            ProcessTree.kill(p.toHandle(), tree, graceMs = 1500)
            removeLater(xvfbDirs)
        }
    }

    companion object {
        /** Longest captured log line; longer output (e.g. a binary dump) is truncated, not buffered. */
        const val MAX_LINE_CHARS = 8192
        private val DISPLAY_FAILURE = Regex("Xvfb failed to start|server already active|[Uu]nable to open display|[Cc]annot open display")
        private val XVFB_AUTH = Regex("""-auth (\S+)/Xauthority""")

        const val ENHANCED_REDEFINITION = "-XX:+AllowEnhancedClassRedefinition"
        const val UNATTACHED_SCAN_TIMEOUT_MS = 1_500L

        /** True when [facts] is a JVM launched under supervision by an FXLoop MCP server (carries a secret tokenFile). */
        internal fun isSupervisedFxloop(facts: JvmFacts): Boolean {
            val args = facts.jvmArgs
            return "fxloop-agent" in args && "tokenFile=" in args
        }

        /** Filters [apps] to unattached JavaFX JVMs running classes or jars from [workspaceDir] (or its submodules). */
        internal fun findWorkspaceApps(
            apps: List<JvmFacts>,
            workspaceDir: Path,
            home: Path = Path.of(System.getProperty("user.home")),
        ): List<WorkspaceApp> {
            val ws = LiveSessionIndex.canonical(workspaceDir)
            val userHome = LiveSessionIndex.canonical(home)
            val allowLoose = ws != userHome && ws.parent != null
            return apps.mapNotNull { facts ->
                if (!facts.javafx || isSupervisedFxloop(facts)) return@mapNotNull null
                val project = runCatching { AttachInference.infer(facts).project }.getOrNull()
                val runtimeDirs = AttachInference.runtimeDirs(facts).map(LiveSessionIndex::canonical)
                val projectMatch = project != null && (
                    LiveSessionIndex.canonical(project.projectDir).startsWith(ws) ||
                        LiveSessionIndex.canonical(project.moduleDir).startsWith(ws)
                    )
                val runtimeMatch = runtimeDirs.any { it.startsWith(ws) }
                val looseMatch = allowLoose && (
                    (facts.classPath + facts.modulePath).any { p ->
                        Files.isRegularFile(p) && LiveSessionIndex.canonical(p).startsWith(ws)
                    } || (runtimeDirs.isEmpty() && LiveSessionIndex.canonical(facts.userDir).startsWith(ws))
                    )
                if (!projectMatch && !runtimeMatch && !looseMatch) return@mapNotNull null
                WorkspaceApp(
                    pid = facts.pid,
                    mainClass = facts.mainClass,
                    displayName = facts.displayName,
                    projectDir = project?.projectDir,
                    moduleDir = project?.moduleDir,
                )
            }
        }

        fun javaHome(): String = System.getenv("FXLOOP_JAVA_HOME") ?: System.getProperty("java.home")

        fun javaExecutable(): String {
            val exe = if (File.separatorChar == '\\') "java.exe" else "java"
            return Path.of(javaHome(), "bin", exe).toString()
        }

        /** JetBrains Runtime names itself in the JDK `release` file (`IMPLEMENTOR="JetBrains s.r.o."`). */
        fun isJbr(javaHome: Path): Boolean = try {
            Files.readAllLines(javaHome.resolve("release")).any { it.startsWith("IMPLEMENTOR=") && "JetBrains" in it }
        } catch (e: IOException) {
            false
        }
    }
}
