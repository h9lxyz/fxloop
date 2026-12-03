package org.lab59.fxloop.server.cli

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.json.JsonReadFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** MCP client config files in a workspace (list from fxloop-skills `fxloop-connect/references/mcp-clients.md`). */
internal enum class McpClient(
    val id: String,
    val label: String,
    val file: String,
    val toml: Boolean = false,
    val serversKey: String = "mcpServers",
    val reloadHint: String = "",
) {
    CLAUDE_CODE(
        "claude-code", "Claude Code", ".mcp.json",
        reloadHint = "Restart your Claude Code session (or run /mcp -> fxloop -> Reconnect) and approve the project server when asked.",
    ),
    CURSOR(
        "cursor", "Cursor", ".cursor/mcp.json",
        reloadHint = "Open Cursor Settings -> MCP -> enable/refresh fxloop, or reload the window.",
    ),
    VSCODE(
        "vscode", "VS Code", ".vscode/mcp.json", serversKey = "servers",
        reloadHint = "Open .vscode/mcp.json and click Start above \"fxloop\", or reload the VS Code window.",
    ),
    GEMINI(
        "gemini", "Gemini CLI", ".gemini/settings.json",
        reloadHint = "Restart Gemini CLI so it picks up the new MCP server.",
    ),
    CODEX(
        "codex", "Codex CLI", ".codex/config.toml", toml = true,
        reloadHint = "Restart Codex CLI (and make sure this project is trusted).",
    );

    /** Whether this client's config files allow JSONC (comments and trailing commas). */
    val jsonc: Boolean get() = this == VSCODE || this == CURSOR

    companion object {
        fun parse(s: String): McpClient? = entries.firstOrNull { it.id.equals(s.trim(), true) || it.name.equals(s.trim(), true) }
    }
}

/**
 * What was found for one client. [file] is null when there is no config file. [scope] is set when the entry comes from
 * Claude Code's user file `~/.claude.json` (`claude mcp add` without `-s project`): `local` (this directory) or `user`.
 * [issues] holds per-client config validation errors (bad JSON, wrong top-level key, missing VS Code `type`, variables
 * the client does not expand, bad/missing `command` or `args`).
 */
internal data class ClientState(
    val client: McpClient,
    val file: Path?,
    val hasFxloop: Boolean,
    /** Jar / bootstrap paths named by the fxloop entry that do not exist (after expanding client-supported variables). */
    val missingPaths: List<String>,
    val scope: String? = null,
    val issues: List<String> = emptyList(),
) {
    /** Where the entry lives, for the summary line. */
    val where: String get() = if (scope == null) client.file else "~/.claude.json, $scope scope"

    val hasProblems: Boolean get() = missingPaths.isNotEmpty() || issues.isNotEmpty()
}

internal object McpClients {
    private val strictMapper = ObjectMapper()
    private val jsoncMapper: ObjectMapper = JsonMapper.builder()
        .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
        .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
        .build()

    internal fun mapperFor(c: McpClient): ObjectMapper = if (c.jsonc) jsoncMapper else strictMapper

    /**
     * Infers the active MCP client from environment variables set by the host IDE/agent. Agent-specific variables win
     * over VS Code variables because CLI agents often run inside VS Code's integrated terminal.
     */
    fun detectClient(env: Map<String, String>): McpClient? {
        fun set(vararg names: String) = names.any { !env[it].isNullOrBlank() }
        val term = env["TERM_PROGRAM"]?.trim().orEmpty()
        return when {
            set("CLAUDECODE", "CLAUDE_CODE_ENTRYPOINT") -> McpClient.CLAUDE_CODE
            set("CODEX_THREAD_ID", "CODEX_SANDBOX") -> McpClient.CODEX
            set("GEMINI_CLI") -> McpClient.GEMINI
            set("CURSOR_TRACE_ID", "CURSOR_AGENT", "CURSOR_CLI") || term.equals("cursor", true) -> McpClient.CURSOR
            set("VSCODE_PID", "VSCODE_IPC_HOOK_CLI", "VSCODE_GIT_IPC_HANDLE") || term.equals("vscode", true) -> McpClient.VSCODE
            else -> null
        }
    }

    fun scan(workspaces: List<Path>, home: Path, env: DoctorEnv? = null): List<ClientState> = McpClient.entries.map { c ->
        val dir = workspaces.firstOrNull { Files.isRegularFile(it.resolve(c.file)) }
        val state = if (dir == null) ClientState(c, null, false, emptyList()) else inspect(c, dir.resolve(c.file), dir, home, env)
        if (c == McpClient.CLAUDE_CODE && !state.hasFxloop && !state.hasProblems) claudeUserConfig(workspaces, home, env) ?: state else state
    }

    internal fun inspect(c: McpClient, file: Path, workspace: Path, home: Path, env: DoctorEnv? = null): ClientState {
        val text = try {
            Files.readString(file)
        } catch (e: IOException) {
            return ClientState(c, file, false, emptyList(), issues = listOf("cannot read file: ${e.message}"))
        }
        return if (c.toml) inspectToml(c, file, text, workspace, home, env)
        else inspectJson(c, file, text, workspace, home, env)
    }

    /**
     * `claude mcp add` writes `~/.claude.json`: `projects.<absolute workspace>.mcpServers` for the default local scope,
     * top-level `mcpServers` for `-s user`. Neither is in the workspace, so the README's own register line would
     * otherwise look undone.
     */
    private fun claudeUserConfig(workspaces: List<Path>, home: Path, env: DoctorEnv?): ClientState? {
        val file = home.resolve(".claude.json")
        if (!Files.isRegularFile(file)) return null
        val node = runCatching { strictMapper.readTree(Files.readString(file)) }.getOrNull() ?: return null
        for (ws in workspaces) {
            val entry = node.path("projects").path(ws.toAbsolutePath().normalize().toString()).path("mcpServers").path("fxloop")
            if (entry.isObject) return validateJsonEntry(McpClient.CLAUDE_CODE, file, entry, ws, home, env, "local")
        }
        val user = node.path("mcpServers").path("fxloop")
        if (user.isObject) return validateJsonEntry(McpClient.CLAUDE_CODE, file, user, workspaces.first(), home, env, "user")
        return null
    }

    private fun inspectJson(c: McpClient, file: Path, text: String, workspace: Path, home: Path, env: DoctorEnv?): ClientState {
        val node: JsonNode = try {
            mapperFor(c).readTree(text)
        } catch (e: JsonProcessingException) {
            val msg = (e.originalMessage ?: e.message ?: "syntax error").lineSequence().first().trim()
            return ClientState(c, file, false, emptyList(), issues = listOf("invalid JSON: $msg"))
        }
        if (!node.isObject) {
            return ClientState(c, file, false, emptyList(), issues = listOf("invalid JSON: root must be a JSON object"))
        }
        val entry = node.path(c.serversKey).path("fxloop")
        if (entry.isMissingNode || !entry.isObject) {
            val wrongKey = if (c.serversKey == "servers") "mcpServers" else "servers"
            if (node.path(wrongKey).path("fxloop").isObject) {
                return ClientState(c, file, true, emptyList(),
                    issues = listOf("uses top-level \"$wrongKey\" instead of \"${c.serversKey}\""))
            }
            return ClientState(c, file, false, emptyList())
        }
        return validateJsonEntry(c, file, entry, workspace, home, env, null)
    }

    private fun validateJsonEntry(
        c: McpClient,
        file: Path,
        entry: JsonNode,
        workspace: Path,
        home: Path,
        env: DoctorEnv?,
        scope: String?,
    ): ClientState {
        val issues = ArrayList<String>()
        if (c == McpClient.VSCODE) {
            val type = entry.path("type").takeIf { it.isTextual }?.asText()?.trim()
            when {
                type.isNullOrEmpty() -> issues += "missing \"type\": \"stdio\""
                type != "stdio" -> issues += "unsupported \"type\": \"$type\" (expected \"stdio\")"
            }
        }
        val cmd = entry.path("command").takeIf { it.isTextual }?.asText()?.trim()
        validateCommand(c, cmd, workspace, home, env, issues)
        val argsNode = entry.path("args")
        val missing = if (!argsNode.isArray) {
            issues += "missing \"args\" array (expected [\"-jar\", \"<path to fxloop-server.jar>\"])"
            emptyList()
        } else {
            validateArgs(c, argsNode.map { it.asText() }, workspace, home, issues)
        }
        entry.path("cwd").takeIf { it.isTextual }?.asText()?.let { cwd ->
            unsupportedVar(c, cwd)?.let { issues += "cwd: $it" }
        }
        entry.path("env").takeIf { it.isObject }?.properties()?.forEach { (k, v) ->
            if (v.isTextual) unsupportedVar(c, v.asText())?.let { issues += "env.$k: $it" }
        }
        return ClientState(c, file, true, missing, scope, issues.distinct())
    }

    private fun inspectToml(c: McpClient, file: Path, text: String, workspace: Path, home: Path, env: DoctorEnv?): ClientState {
        val header = TOML_FXLOOP_HEADER.find(text)
        if (header == null) {
            if (TOML_WRONG_HEADER.containsMatchIn(text)) {
                return ClientState(c, file, true, emptyList(),
                    issues = listOf("uses wrong TOML table (expected [mcp_servers.fxloop])"))
            }
            return ClientState(c, file, false, emptyList())
        }
        val after = text.substring(header.range.last + 1)
        val nextTable = TOML_TABLE_HEADER.find(after)
        val body = if (nextTable == null) after else after.substring(0, nextTable.range.first)
        val issues = ArrayList<String>()
        val cmd = Regex("""(?m)^\s*command\s*=\s*["']([^"']*)["']""").find(body)?.groupValues?.get(1)?.trim()
        validateCommand(c, cmd, workspace, home, env, issues)
        val arrMatch = Regex("""(?m)^\s*args\s*=\s*\[([^\]]*)]""").find(body)
        val missing = if (arrMatch == null) {
            issues += "missing args array (expected [\"-jar\", \"<path to fxloop-server.jar>\"])"
            emptyList()
        } else {
            val args = Regex("""["']([^"']*)["']""").findAll(arrMatch.groupValues[1]).map { it.groupValues[1] }.toList()
            validateArgs(c, args, workspace, home, issues)
        }
        // check inline env = { K = "V" } and any [mcp_servers.fxloop.env] subtable
        Regex("""(?m)^\s*env\s*=\s*\{([^}]*)}""").find(body)?.groupValues?.get(1)?.let { inline ->
            Regex("""(\w+)\s*=\s*["']([^"']*)["']""").findAll(inline).forEach { m ->
                unsupportedVar(c, m.groupValues[2])?.let { issues += "env.${m.groupValues[1]}: $it" }
            }
        }
        TOML_FXLOOP_ENV_HEADER.find(text)?.let { envHeader ->
            val envAfter = text.substring(envHeader.range.last + 1)
            val envEnd = TOML_TABLE_HEADER.find(envAfter)
            val envBody = if (envEnd == null) envAfter else envAfter.substring(0, envEnd.range.first)
            Regex("""(?m)^\s*(\w+)\s*=\s*["']([^"']*)["']""").findAll(envBody).forEach { m ->
                unsupportedVar(c, m.groupValues[2])?.let { issues += "env.${m.groupValues[1]}: $it" }
            }
        }
        return ClientState(c, file, true, missing, issues = issues.distinct())
    }

    private fun validateCommand(
        c: McpClient,
        cmd: String?,
        workspace: Path,
        home: Path,
        env: DoctorEnv?,
        issues: MutableList<String>,
    ) {
        if (cmd.isNullOrEmpty()) {
            issues += "missing \"command\" (expected \"java\" or a path to JDK ${JdkCheck.MIN_FEATURE}+)"
            return
        }
        val badVar = unsupportedVar(c, cmd)
        if (badVar != null) {
            issues += "command: $badVar"
            return
        }
        if (" -jar " in cmd || (cmd.endsWith(".jar", ignoreCase = true) && ' ' in cmd)) {
            issues += "command includes arguments (\"$cmd\"); put \"-jar\" and the jar path in \"args\""
            return
        }
        val expanded = expand(c, cmd, workspace, home)
        if ("\${" in expanded) return
        if (expanded == "java" || expanded.equals("java.exe", true)) {
            if (env == null) return
            if (env.jdk.pathJavaHome == null && env.onPath("java") == null) {
                issues += "command is \"$cmd\", but no java was found on PATH"
                return
            }
            val pathHome = env.jdk.pathJavaHome?.let { runCatching { Path.of(it) }.getOrNull() }
            jdkProblemAtHome(pathHome)?.let { problem ->
                issues += "command \"$cmd\" resolves to $problem"
            }
            return
        }
        if ('/' in expanded || '\\' in expanded) {
            val p = runCatching { Path.of(expanded) }.getOrNull() ?: return
            if (!Files.exists(p)) {
                issues += "command does not exist: $expanded"
                return
            }
            val real = runCatching { p.toRealPath() }.getOrDefault(p)
            jdkProblemAtHome(real.parent?.parent)?.let { problem ->
                issues += "command \"$cmd\" is $problem"
            }
        }
    }

    private fun validateArgs(
        c: McpClient,
        args: List<String>,
        workspace: Path,
        home: Path,
        issues: MutableList<String>,
    ): List<String> {
        var hasBadVar = false
        for (a in args) {
            unsupportedVar(c, a)?.let {
                issues += it
                hasBadVar = true
            }
        }
        val hasJarArg = args.any { it.endsWith(".jar", ignoreCase = true) || it.endsWith("FxloopBootstrap.java") }
        if ("-jar" !in args && args.none { it.endsWith("FxloopBootstrap.java") }) {
            issues += "\"args\" must include \"-jar\" and the server jar path"
        } else if (!hasJarArg) {
            issues += "\"args\" does not name a server jar"
        }
        if (hasBadVar) return emptyList()
        return missingPaths(c, args, workspace, home)
    }

    /**
     * Checks a JDK installation directory on disk (without spawning `java -version`): reads its standard `release` file
     * for `JAVA_VERSION` and checks for `bin/javac`. Returns null when the directory does not exist (e.g. test fixtures)
     * or looks like a valid JDK 21+.
     */
    internal fun jdkProblemAtHome(jdkHome: Path?): String? {
        if (jdkHome == null || !Files.isDirectory(jdkHome)) return null
        val realHome = runCatching { jdkHome.toRealPath() }.getOrDefault(jdkHome)
        val release = realHome.resolve("release")
        if (!Files.isRegularFile(release)) return null
        val ver = runCatching {
            Files.readAllLines(release).firstOrNull { it.startsWith("JAVA_VERSION=") }
                ?.substringAfter('=')?.trim()?.trim('"')
        }.getOrNull()
        val feature = ver?.removePrefix("1.")?.substringBefore('.')?.toIntOrNull()
        if (feature != null && feature < JdkCheck.MIN_FEATURE) {
            return "Java $ver at $realHome (requires JDK ${JdkCheck.MIN_FEATURE}+)"
        }
        val bin = realHome.resolve("bin")
        if (Files.isDirectory(bin) && listOf("javac", "javac.exe").none { Files.exists(bin.resolve(it)) }) {
            return "a JRE without javac at $realHome (requires JDK ${JdkCheck.MIN_FEATURE}+)"
        }
        return null
    }

    /**
     * Reports variable syntax in [value] that [c] does NOT expand at runtime (for example `${HOME}` or `~/` in VS Code,
     * or `${workspaceFolder}` in Codex/Gemini). Returns null when the syntax is valid for [c].
     */
    internal fun unsupportedVar(c: McpClient, value: String): String? {
        val homeTip = when (c) {
            McpClient.CLAUDE_CODE -> "use \${HOME}/... (or an absolute path)"
            McpClient.CURSOR, McpClient.VSCODE -> "use \${userHome}/... (or an absolute path)"
            McpClient.GEMINI, McpClient.CODEX -> "use an absolute path"
        }
        if (value == "~" || value.startsWith("~/") || value.startsWith("~\\")) {
            return "~ is not expanded by ${c.label} ($homeTip)"
        }
        UNBRACED_ENV.find(value)?.let { m ->
            return "${m.value} is not expanded by ${c.label} ($homeTip)"
        }
        for (m in BRACED_VAR.findAll(value)) {
            val token = m.value
            val name = m.groupValues[1]
            when (c) {
                McpClient.CLAUDE_CODE -> when {
                    name == "userHome" -> return "$token is not expanded by ${c.label} (use \${HOME})"
                    name == "workspaceFolder" || name == "workspaceRoot" ->
                        return "$token is not expanded by ${c.label} (use an absolute path)"
                    name.startsWith("env:") ->
                        return "$token is not expanded by ${c.label} (use \${${name.removePrefix("env:")}})"
                }
                McpClient.CURSOR, McpClient.VSCODE -> when {
                    name == "HOME" || name == "USERPROFILE" ->
                        return "$token is not expanded by ${c.label} (use \${userHome})"
                    c == McpClient.CURSOR && name.startsWith("input:") ->
                        return "$token is not expanded by ${c.label}"
                }
                McpClient.GEMINI, McpClient.CODEX ->
                    return "$token is not expanded by ${c.label} (use an absolute path)"
            }
        }
        return null
    }

    private fun missingPaths(c: McpClient, args: List<String>, workspace: Path, home: Path): List<String> = args.mapNotNull { a ->
        val x = expand(c, a, workspace, home)
        // an unexpanded ${...} we do not know is not evidence of a problem
        if ("\${" in x || !(x.endsWith(".jar", ignoreCase = true) || x.endsWith("FxloopBootstrap.java"))) null
        else if (Files.exists(Path.of(x))) null else x
    }

    /** `<home>/.fxloop/x.jar` as `<variable>/.fxloop/x.jar` (forward slashes, which Java accepts on Windows too); else [jar] unchanged. */
    fun homeRelative(jar: String, home: Path?, variable: String): String {
        if (home == null) return jar
        val h = home.toAbsolutePath().normalize()
        val j = runCatching { Path.of(jar).toAbsolutePath().normalize() }.getOrNull() ?: return jar
        if (!j.startsWith(h)) return jar
        return variable + "/" + h.relativize(j).toString().replace('\\', '/')
    }

    /** Expands ONLY the variables that [c] actually expands at runtime. */
    internal fun expand(c: McpClient, s: String, workspace: Path, home: Path): String = when (c) {
        McpClient.CLAUDE_CODE -> s
            .replace("\${HOME}", home.toString())
            .replace("\${USERPROFILE}", home.toString())
        McpClient.CURSOR -> s
            .replace("\${userHome}", home.toString())
            .replace("\${workspaceFolder}", workspace.toString())
            .replace("\${workspaceRoot}", workspace.toString())
        McpClient.VSCODE -> s
            .replace("\${userHome}", home.toString())
            .replace("\${env:HOME}", home.toString())
            .replace("\${env:USERPROFILE}", home.toString())
            .replace("\${workspaceFolder}", workspace.toString())
            .replace("\${workspaceRoot}", workspace.toString())
        McpClient.GEMINI, McpClient.CODEX -> s
    }

    /** Workspace-relative `${workspaceFolder}` expression when [projectDir] is inside [workspace], else [projectDir]. */
    internal fun workspaceRelative(projectDir: Path, workspace: Path?): String {
        if (workspace == null) return "\${workspaceFolder}"
        val w = workspace.toAbsolutePath().normalize()
        val p = projectDir.toAbsolutePath().normalize()
        if (p == w) return "\${workspaceFolder}"
        if (p.startsWith(w)) return "\${workspaceFolder}/" + w.relativize(p).toString().replace('\\', '/')
        return p.toString()
    }

    /** Resolved `(command, jarPath, projectDirExpr)` shared by [snippet] and [entryJson]. */
    internal data class EntryValues(val command: String, val jarPath: String, val projectDirExpr: String)

    internal fun entryValues(
        c: McpClient,
        jar: String,
        projectDir: Path,
        home: Path? = null,
        windows: Boolean = false,
        java: String = "java",
        workspace: Path? = null,
    ): EntryValues {
        val ws = when (c) {
            McpClient.CURSOR, McpClient.VSCODE -> workspaceRelative(projectDir, workspace)
            else -> projectDir.toString()
        }
        fun local(path: String) = when (c) {
            McpClient.CLAUDE_CODE -> homeRelative(path, home, if (windows) "\${USERPROFILE}" else "\${HOME}")
            McpClient.CURSOR, McpClient.VSCODE -> homeRelative(path, home, "\${userHome}")
            else -> path
        }
        val jarPath = local(jar)
        val cmd = if (java == "java") java else local(java)
        return EntryValues(cmd, jarPath, ws)
    }

    /** Structured JSON server entry for JSON-based clients (single source of truth for `setup`). */
    internal fun entryJson(
        c: McpClient,
        jar: String,
        projectDir: Path,
        home: Path? = null,
        windows: Boolean = false,
        java: String = "java",
        workspace: Path? = null,
    ): ObjectNode {
        val v = entryValues(c, jar, projectDir, home, windows, java, workspace)
        return strictMapper.createObjectNode().apply {
            if (c == McpClient.VSCODE) put("type", "stdio")
            put("command", v.command)
            putArray("args").add("-jar").add(v.jarPath)
            if (c == McpClient.VSCODE) put("cwd", "\${workspaceFolder}")
            if (c != McpClient.CLAUDE_CODE) {
                putObject("env").put("FXLOOP_PROJECT_DIR", v.projectDirExpr)
            }
        }
    }

    /**
     * The config file text to add for [c]. Claude Code starts servers in the workspace; the others get the project dir.
     * Clients that expand a home variable get the jar relative to it when it lives under [home], so the file holds no
     * machine-specific path (`${HOME}`, `${USERPROFILE}` on Windows, `${userHome}` for Cursor and VS Code); Codex and
     * Gemini get the absolute path. [java] is `java` or an absolute java executable, rewritten the same way.
     */
    fun snippet(
        c: McpClient,
        jar: String,
        projectDir: Path,
        home: Path? = null,
        windows: Boolean = false,
        java: String = "java",
        workspace: Path? = null,
    ): String {
        fun q(s: String) = strictMapper.writeValueAsString(s)
        val v = entryValues(c, jar, projectDir, home, windows, java, workspace)
        return when (c) {
            McpClient.CLAUDE_CODE -> """
                {
                  "mcpServers": {
                    "fxloop": { "command": ${q(v.command)}, "args": ["-jar", ${q(v.jarPath)}] }
                  }
                }
            """.trimIndent()
            McpClient.CODEX -> """
                [mcp_servers.fxloop]
                command = ${q(v.command)}
                args = ["-jar", ${q(v.jarPath)}]
                env = { FXLOOP_PROJECT_DIR = ${q(v.projectDirExpr)} }
            """.trimIndent()
            else -> buildString {
                appendLine("{")
                appendLine("  \"${c.serversKey}\": {")
                appendLine("    \"fxloop\": {")
                if (c == McpClient.VSCODE) appendLine("      \"type\": \"stdio\",")
                appendLine("      \"command\": ${q(v.command)},")
                appendLine("      \"args\": [\"-jar\", ${q(v.jarPath)}],")
                if (c == McpClient.VSCODE) appendLine("      \"cwd\": \"\${workspaceFolder}\",")
                appendLine("      \"env\": { \"FXLOOP_PROJECT_DIR\": ${q(v.projectDirExpr)} }")
                appendLine("    }")
                appendLine("  }")
                append("}")
            }
        }
    }

    internal val TOML_FXLOOP_HEADER = Regex("""(?m)^\s*\[mcp_servers\.["']?fxloop["']?]\s*$""")
    internal val TOML_FXLOOP_ENV_HEADER = Regex("""(?m)^\s*\[mcp_servers\.["']?fxloop["']?\.env]\s*$""")
    internal val TOML_TABLE_HEADER = Regex("""(?m)^\s*\[""")
    private val TOML_WRONG_HEADER = Regex("""(?m)^\s*\[(?:servers|mcpServers)\.["']?fxloop["']?]\s*$""")
    private val UNBRACED_ENV = Regex("""\$(?:HOME|USERPROFILE)\b""")
    private val BRACED_VAR = Regex("""\$\{([^}]+)}""")
}
