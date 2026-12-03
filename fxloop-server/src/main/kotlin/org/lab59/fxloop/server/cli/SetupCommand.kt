package org.lab59.fxloop.server.cli

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.util.DefaultIndenter
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter
import com.fasterxml.jackson.core.util.Separators
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.lab59.fxloop.server.Config
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * `java -jar fxloop-server.jar setup [--client=<name>] [--force] [--dry-run]`: deterministically writes, merges, or
 * repairs the project's MCP client config so neither developers nor coding agents have to hand-edit JSON/TOML.
 */
object SetupCommand {
    enum class Action { CREATED, UPDATED, REPAIRED, UNCHANGED, WOULD_WRITE }

    internal data class Result(
        val exitCode: Int,
        val action: Action? = null,
        val client: McpClient? = null,
        val file: Path? = null,
        val message: String,
        val preview: String? = null,
    )

    private val prettyPrinter: DefaultPrettyPrinter = DefaultPrettyPrinter(
        Separators.createDefaultInstance().withObjectFieldValueSpacing(Separators.Spacing.AFTER),
    ).apply {
        val indenter = DefaultIndenter("  ", "\n")
        indentObjectsWith(indenter)
        indentArraysWith(indenter)
    }

    private val writer = ObjectMapper().writer(prettyPrinter)

    /** CLI entry (arguments after `setup`); returns exit code 0 on success, 1 on failure. */
    fun main(args: List<String>): Int {
        val r = run(args, DoctorEnv.system())
        if (r.exitCode == 0) {
            println(r.message)
            r.preview?.let {
                println()
                print(it)
            }
        } else {
            System.err.println(r.message)
        }
        return r.exitCode
    }

    /** Testable entry point; never touches anything outside [env.workDir] and never calls `exitProcess`. */
    internal fun run(args: List<String>, env: DoctorEnv = DoctorEnv.system()): Result {
        var clientArg: String? = null
        var force = false
        var dryRun = false
        val configArgs = ArrayList<String>()
        for (a in args) {
            when {
                a.startsWith("--client=") -> clientArg = a.substringAfter('=')
                a == "--force" -> force = true
                a == "--dry-run" -> dryRun = true
                a.startsWith("--") && '=' in a -> configArgs += a
                else -> return fail(
                    "setup: unknown argument '$a'. Usage: setup [--client=${McpClient.entries.joinToString("|") { it.id }}] [--force] [--dry-run]",
                )
            }
        }
        JdkCheck.problem(env.jdk.feature, env.jdk.hasCompiler)?.let { problem ->
            return fail("setup: $problem")
        }
        val config = try {
            Config.load(env.env, configArgs.toTypedArray(), env.workDir)
        } catch (e: RuntimeException) {
            return fail("setup: cannot read configuration: ${e.message}")
        }
        val client = resolveClient(clientArg, env) ?: return if (clientArg != null) {
            fail("setup: unknown client '$clientArg'. Choose one of: ${McpClient.entries.joinToString(", ") { it.id }}")
        } else {
            fail("setup: cannot tell which MCP client you are using; pass --client=${McpClient.entries.joinToString("|") { it.id }}")
        }

        val jar = env.serverJar?.toString() ?: env.home.resolve(".fxloop/fxloop-server.jar").toString()
        val java = Doctor.javaCommand(env)
        val target = env.workDir.resolve(client.file)
        val values = McpClients.entryValues(client, jar, config.projectDir, env.home, env.windows, java, env.workDir)

        val plan = if (client.toml) {
            planToml(client, target, env, config.projectDir, jar, java, force)
        } else {
            planJson(client, target, env, config.projectDir, jar, java, force)
        }

        if (plan.error != null) return fail("setup: ${plan.error}")
        if (plan.action == Action.UNCHANGED) {
            return Result(0, Action.UNCHANGED, client, target, plan.note ?: "${client.file}: fxloop is already configured (no changes).")
        }
        val content = plan.content!!
        if (dryRun) {
            return Result(0, Action.WOULD_WRITE, client, target, "Dry run: would ${baseVerb(plan.action)} ${client.file} for ${client.label}.", content)
        }
        try {
            target.parent?.let(Files::createDirectories)
            Files.writeString(target, content)
        } catch (e: IOException) {
            return fail("setup: cannot write $target: ${e.message}")
        }

        val machineSpecific = isMachineSpecific(values)
        val msg = buildString {
            append("${verb(plan.action)} ${client.file} for ${client.label}")
            plan.detail?.let { append(" ($it)") }
            append('.')
            if (machineSpecific) {
                append("\nNote: ${client.file} contains a path specific to this machine; avoid committing it.")
            }
            if (client.reloadHint.isNotEmpty()) {
                append("\nNext: ${client.reloadHint}")
            }
        }
        return Result(0, plan.action, client, target, msg)
    }

    private data class Plan(
        val action: Action = Action.UNCHANGED,
        val content: String? = null,
        val detail: String? = null,
        val note: String? = null,
        val error: String? = null,
    )

    private fun planJson(
        client: McpClient,
        target: Path,
        env: DoctorEnv,
        projectDir: Path,
        jar: String,
        java: String,
        force: Boolean,
    ): Plan {
        val desired = McpClients.entryJson(client, jar, projectDir, env.home, env.windows, java, env.workDir)
        if (!Files.exists(target)) {
            val root = McpClients.mapperFor(client).createObjectNode()
            root.putObject(client.serversKey).set<JsonNode>("fxloop", desired)
            return Plan(Action.CREATED, prettyJson(root))
        }
        val state = McpClients.inspect(client, target, env.workDir, env.home, env)
        val text = try {
            Files.readString(target)
        } catch (e: IOException) {
            return Plan(error = "cannot read $target: ${e.message}")
        }
        val parsed = try {
            McpClients.mapperFor(client).readTree(text)
        } catch (e: JsonProcessingException) {
            val firstLine = (e.originalMessage ?: e.message ?: "syntax error").lineSequence().first().trim()
            if (!force) return Plan(error = "$target is not valid JSON ($firstLine). Fix the syntax or re-run with --force to replace it.")
            val fresh = McpClients.mapperFor(client).createObjectNode()
            fresh.putObject(client.serversKey).set<JsonNode>("fxloop", desired)
            return Plan(Action.REPAIRED, prettyJson(fresh), detail = "replaced invalid JSON")
        }
        if (!parsed.isObject) {
            if (!force) return Plan(error = "$target root must be a JSON object. Fix the file or re-run with --force to replace it.")
            val fresh = McpClients.mapperFor(client).createObjectNode()
            fresh.putObject(client.serversKey).set<JsonNode>("fxloop", desired)
            return Plan(Action.REPAIRED, prettyJson(fresh), detail = "replaced non-object root")
        }
        val root = parsed as ObjectNode
        val wrongKey = if (client.serversKey == "servers") "mcpServers" else "servers"
        val wrongObj = root.get(wrongKey) as? ObjectNode
        val hadWrongFxloop = wrongObj?.has("fxloop") == true

        val existingServers = root.get(client.serversKey)
        val servers: ObjectNode = when {
            existingServers == null -> root.putObject(client.serversKey)
            existingServers.isObject -> existingServers as ObjectNode
            force -> root.putObject(client.serversKey)
            else -> return Plan(error = "\"${client.serversKey}\" in $target is not a JSON object. Fix the file or re-run with --force.")
        }
        val current = servers.get("fxloop")
        if (current == null && !hadWrongFxloop) {
            servers.set<JsonNode>("fxloop", desired)
            return Plan(Action.UPDATED, prettyJson(root), detail = "merged with existing config")
        }
        if (current != null && !state.hasProblems && !hadWrongFxloop) {
            if (current == desired) {
                return Plan(Action.UNCHANGED, note = "${client.file}: fxloop is already configured (no changes).")
            }
            if (!force) {
                return Plan(Action.UNCHANGED, note = "${client.file}: fxloop entry already exists and is valid (pass --force to replace it).")
            }
        }
        val reasons = buildList {
            if (hadWrongFxloop) add("moved fxloop from \"$wrongKey\" to \"${client.serversKey}\"")
            if (state.missingPaths.isNotEmpty()) add("updated missing jar path")
            addAll(state.issues.filterNot { "uses top-level" in it })
        }
        servers.set<JsonNode>("fxloop", desired)
        if (hadWrongFxloop) {
            wrongObj.remove("fxloop")
            if (wrongObj.isEmpty) root.remove(wrongKey)
        }
        val repaired = state.hasProblems || hadWrongFxloop
        val detail = if (repaired) "fixed: ${reasons.ifEmpty { listOf("config error") }.joinToString("; ")}" else "replaced existing fxloop entry"
        return Plan(if (repaired) Action.REPAIRED else Action.UPDATED, prettyJson(root), detail = detail)
    }

    private fun planToml(
        client: McpClient,
        target: Path,
        env: DoctorEnv,
        projectDir: Path,
        jar: String,
        java: String,
        force: Boolean,
    ): Plan {
        val block = McpClients.snippet(client, jar, projectDir, env.home, env.windows, java, env.workDir)
        if (!Files.exists(target)) {
            return Plan(Action.CREATED, block + "\n")
        }
        val state = McpClients.inspect(client, target, env.workDir, env.home, env)
        val text = try {
            Files.readString(target)
        } catch (e: IOException) {
            return Plan(error = "cannot read $target: ${e.message}")
        }
        val hasSection = McpClients.TOML_FXLOOP_HEADER.containsMatchIn(text) || TOML_WRONG_HEADER.containsMatchIn(text)
        if (!hasSection) {
            val sep = when {
                text.isEmpty() -> ""
                text.endsWith("\n\n") -> ""
                text.endsWith("\n") -> "\n"
                else -> "\n\n"
            }
            return Plan(Action.UPDATED, text + sep + block + "\n", detail = "merged with existing config")
        }
        val existingSection = extractTomlSection(text, McpClients.TOML_FXLOOP_HEADER)?.trim()
        if (!state.hasProblems && existingSection == block.trim() && !McpClients.TOML_FXLOOP_ENV_HEADER.containsMatchIn(text)) {
            return Plan(Action.UNCHANGED, note = "${client.file}: fxloop is already configured (no changes).")
        }
        if (!state.hasProblems && !force) {
            return Plan(Action.UNCHANGED, note = "${client.file}: fxloop entry already exists and is valid (pass --force to replace it).")
        }
        var updated = replaceTomlSection(text, McpClients.TOML_FXLOOP_HEADER, block)
            ?: replaceTomlSection(text, TOML_WRONG_HEADER, block)
            ?: (text.trimEnd() + "\n\n" + block)
        updated = removeTomlSection(updated, McpClients.TOML_FXLOOP_ENV_HEADER)
        val normalized = updated.trimEnd() + "\n"
        val repaired = state.hasProblems
        val reasons = buildList {
            if (state.missingPaths.isNotEmpty()) add("updated missing jar path")
            addAll(state.issues)
        }
        val detail = if (repaired) "fixed: ${reasons.ifEmpty { listOf("config error") }.joinToString("; ")}" else "replaced existing fxloop entry"
        return Plan(if (repaired) Action.REPAIRED else Action.UPDATED, normalized, detail = detail)
    }

    private fun sectionRange(text: String, headerRegex: Regex): IntRange? {
        val m = headerRegex.find(text) ?: return null
        val after = text.substring(m.range.last + 1)
        val next = McpClients.TOML_TABLE_HEADER.find(after)
        val endExclusive = if (next == null) text.length else m.range.last + 1 + next.range.first
        return m.range.first until endExclusive
    }

    private fun extractTomlSection(text: String, headerRegex: Regex): String? =
        sectionRange(text, headerRegex)?.let { text.substring(it.first, it.last + 1) }

    private fun replaceTomlSection(text: String, headerRegex: Regex, replacement: String): String? {
        val range = sectionRange(text, headerRegex) ?: return null
        val before = text.substring(0, range.first)
        val after = text.substring(range.last + 1)
        val suffix = if (after.isEmpty()) "\n" else "\n\n" + after.trimStart('\n', '\r')
        return before + replacement + suffix
    }

    private fun removeTomlSection(text: String, headerRegex: Regex): String {
        val range = sectionRange(text, headerRegex) ?: return text
        val before = text.substring(0, range.first).trimEnd('\n', '\r')
        val after = text.substring(range.last + 1).trimStart('\n', '\r')
        return when {
            before.isEmpty() -> after
            after.isEmpty() -> before
            else -> "$before\n\n$after"
        }
    }

    private fun resolveClient(clientArg: String?, env: DoctorEnv): McpClient? {
        if (clientArg != null) return McpClient.parse(clientArg)
        McpClients.detectClient(env.env)?.let { return it }
        val existing = McpClient.entries.filter { Files.isRegularFile(env.workDir.resolve(it.file)) }
        return existing.singleOrNull()
    }

    private fun prettyJson(node: JsonNode): String = writer.writeValueAsString(node).replace("\r\n", "\n") + "\n"

    private fun isMachineSpecific(v: McpClients.EntryValues): Boolean {
        fun abs(s: String) = s != "java" && !s.startsWith("\${")
        return abs(v.command) || abs(v.jarPath) || abs(v.projectDirExpr)
    }

    private fun baseVerb(action: Action): String = when (action) {
        Action.CREATED -> "create"
        Action.UPDATED -> "update"
        Action.REPAIRED -> "repair"
        Action.UNCHANGED -> "keep"
        Action.WOULD_WRITE -> "write"
    }

    private fun verb(action: Action): String = when (action) {
        Action.CREATED -> "Created"
        Action.UPDATED -> "Updated"
        Action.REPAIRED -> "Repaired"
        Action.UNCHANGED -> "Kept"
        Action.WOULD_WRITE -> "Write"
    }

    private fun fail(message: String) = Result(1, message = message)

    private val TOML_WRONG_HEADER = Regex("""(?m)^\s*\[(?:servers|mcpServers)\.["']?fxloop["']?]\s*$""")
}
