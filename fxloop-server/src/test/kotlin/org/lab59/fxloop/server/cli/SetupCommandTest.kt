package org.lab59.fxloop.server.cli

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.lab59.fxloop.server.Config
import java.nio.file.Files
import java.nio.file.Path

class SetupCommandTest {
    private val mapper = ObjectMapper()
    private val jdk21 = JdkInfo(
        "21.0.5", 21, "Eclipse Adoptium", "OpenJDK Runtime Environment", "OpenJDK 64-Bit Server VM",
        "/opt/jdk", hasCompiler = true, javaHomeEnv = null, pathJavaHome = "/opt/jdk",
    )

    private fun env(
        dir: Path,
        os: String = "Linux",
        vars: Map<String, String> = mapOf("DISPLAY" to ":0"),
        jdk: JdkInfo = jdk21,
        jar: Path? = null,
    ): DoctorEnv {
        val home = Files.createDirectories(dir.resolve("home"))
        val realJar = jar ?: Files.createDirectories(home.resolve(".fxloop")).resolve("fxloop-server.jar").also {
            if (!Files.exists(it)) Files.writeString(it, "jar")
        }
        return DoctorEnv(os, vars, { null }, home, dir, jdk, realJar)
    }

    @Test
    fun `creates vscode config that passes doctor and is idempotent`(@TempDir dir: Path) {
        val e = env(dir)
        val first = SetupCommand.run(listOf("--client=vscode"), e)
        assertThat(first.exitCode).isZero()
        assertThat(first.action).isEqualTo(SetupCommand.Action.CREATED)
        assertThat(first.message).contains(".vscode/mcp.json").contains("Start")

        val file = dir.resolve(".vscode/mcp.json")
        assertThat(file).isRegularFile()
        val tree = mapper.readTree(Files.readString(file))
        val fx = tree["servers"]["fxloop"]
        assertThat(fx["type"].asText()).isEqualTo("stdio")
        assertThat(fx["command"].asText()).isEqualTo("java")
        assertThat(fx["args"].map { it.asText() }).containsExactly("-jar", "\${userHome}/.fxloop/fxloop-server.jar")
        assertThat(fx["cwd"].asText()).isEqualTo("\${workspaceFolder}")
        assertThat(fx["env"]["FXLOOP_PROJECT_DIR"].asText()).isEqualTo("\${workspaceFolder}")

        // doctor agrees the generated config is valid
        val check = Doctor.run(Config.load(emptyMap(), emptyArray(), dir), e).first { it.id == "mcp-client" }
        assertThat(check.status).isEqualTo(DoctorStatus.ok)

        // second run is a no-op
        val second = SetupCommand.run(listOf("--client=vscode"), e)
        assertThat(second.exitCode).isZero()
        assertThat(second.action).isEqualTo(SetupCommand.Action.UNCHANGED)
    }

    @Test
    fun `merges with existing vscode servers and inputs, including JSONC comments`(@TempDir dir: Path) {
        val e = env(dir)
        val file = Files.createDirectories(dir.resolve(".vscode")).resolve("mcp.json")
        Files.writeString(
            file,
            """
            {
              // existing workspace servers
              "inputs": [{ "id": "token", "type": "promptString" }],
              "servers": {
                "other": { "type": "stdio", "command": "node", "args": ["server.js"], },
              },
            }
            """.trimIndent(),
        )
        val r = SetupCommand.run(listOf("--client=vscode"), e)
        assertThat(r.exitCode).isZero()
        assertThat(r.action).isEqualTo(SetupCommand.Action.UPDATED)
        val tree = mapper.readTree(Files.readString(file))
        assertThat(tree["inputs"][0]["id"].asText()).isEqualTo("token")
        assertThat(tree["servers"]["other"]["command"].asText()).isEqualTo("node")
        assertThat(tree["servers"]["fxloop"]["type"].asText()).isEqualTo("stdio")
    }

    @Test
    fun `repairs broken vscode config with mcpServers key, missing type, and unsupported HOME variable`(@TempDir dir: Path) {
        val e = env(dir)
        val file = Files.createDirectories(dir.resolve(".vscode")).resolve("mcp.json")
        Files.writeString(
            file,
            """{"mcpServers":{"fxloop":{"command":"java","args":["-jar","${'$'}{HOME}/.fxloop/fxloop-server.jar"]}}}""",
        )

        val r = SetupCommand.run(listOf("--client=vscode"), e)
        assertThat(r.exitCode).isZero()
        assertThat(r.action).isEqualTo(SetupCommand.Action.REPAIRED)
        assertThat(r.message).contains("mcpServers")

        val tree = mapper.readTree(Files.readString(file))
        assertThat(tree.has("mcpServers")).isFalse()
        assertThat(tree["servers"]["fxloop"]["type"].asText()).isEqualTo("stdio")
        assertThat(tree["servers"]["fxloop"]["args"][1].asText()).isEqualTo("\${userHome}/.fxloop/fxloop-server.jar")

        val check = Doctor.run(Config.load(emptyMap(), emptyArray(), dir), e).first { it.id == "mcp-client" }
        assertThat(check.status).isEqualTo(DoctorStatus.ok)
    }

    @Test
    fun `keeps other entries under wrong key when moving fxloop to servers`(@TempDir dir: Path) {
        val e = env(dir)
        val file = Files.createDirectories(dir.resolve(".vscode")).resolve("mcp.json")
        Files.writeString(
            file,
            """{"mcpServers":{"keepMe":{"command":"x"},"fxloop":{"command":"java","args":["-jar","x.jar"]}}}""",
        )
        val r = SetupCommand.run(listOf("--client=vscode"), e)
        assertThat(r.exitCode).isZero()
        assertThat(r.action).isEqualTo(SetupCommand.Action.REPAIRED)
        val tree = mapper.readTree(Files.readString(file))
        assertThat(tree["mcpServers"].has("keepMe")).isTrue()
        assertThat(tree["mcpServers"].has("fxloop")).isFalse()
        assertThat(tree["servers"].has("fxloop")).isTrue()
    }

    @Test
    fun `keeps custom valid fxloop entry unless --force is passed`(@TempDir dir: Path) {
        val e = env(dir)
        val file = Files.createDirectories(dir.resolve(".vscode")).resolve("mcp.json")
        Files.writeString(
            file,
            """{"servers":{"fxloop":{"type":"stdio","command":"java","args":["-jar","${'$'}{userHome}/.fxloop/fxloop-server.jar"],"env":{"FXLOOP_WEBVIEW":"true"}}}}""",
        )
        val keep = SetupCommand.run(listOf("--client=vscode"), e)
        assertThat(keep.exitCode).isZero()
        assertThat(keep.action).isEqualTo(SetupCommand.Action.UNCHANGED)
        assertThat(Files.readString(file)).contains("FXLOOP_WEBVIEW")

        val forced = SetupCommand.run(listOf("--client=vscode", "--force"), e)
        assertThat(forced.exitCode).isZero()
        assertThat(forced.action).isEqualTo(SetupCommand.Action.UPDATED)
        assertThat(mapper.readTree(Files.readString(file))["servers"]["fxloop"]["cwd"].asText()).isEqualTo("\${workspaceFolder}")
    }

    @Test
    fun `refuses invalid JSON without --force and replaces it with --force`(@TempDir dir: Path) {
        val e = env(dir)
        val file = Files.createDirectories(dir.resolve(".vscode")).resolve("mcp.json")
        Files.writeString(file, "{ broken json")

        val fail = SetupCommand.run(listOf("--client=vscode"), e)
        assertThat(fail.exitCode).isEqualTo(1)
        assertThat(fail.message).contains("not valid JSON").contains("--force")
        assertThat(Files.readString(file)).isEqualTo("{ broken json")

        val repaired = SetupCommand.run(listOf("--client=vscode", "--force"), e)
        assertThat(repaired.exitCode).isZero()
        assertThat(repaired.action).isEqualTo(SetupCommand.Action.REPAIRED)
        assertThat(mapper.readTree(Files.readString(file))["servers"]["fxloop"]["type"].asText()).isEqualTo("stdio")
    }

    @Test
    fun `auto-detects client from environment with agent env winning over VS Code`(@TempDir dir: Path) {
        assertThat(McpClients.detectClient(mapOf("VSCODE_PID" to "42"))).isEqualTo(McpClient.VSCODE)
        assertThat(McpClients.detectClient(mapOf("TERM_PROGRAM" to "vscode"))).isEqualTo(McpClient.VSCODE)
        assertThat(McpClients.detectClient(mapOf("VSCODE_PID" to "42", "CURSOR_TRACE_ID" to "abc"))).isEqualTo(McpClient.CURSOR)
        assertThat(McpClients.detectClient(mapOf("VSCODE_PID" to "42", "CLAUDECODE" to "1"))).isEqualTo(McpClient.CLAUDE_CODE)
        assertThat(McpClients.detectClient(mapOf("VSCODE_PID" to "42", "CODEX_THREAD_ID" to "t"))).isEqualTo(McpClient.CODEX)
        assertThat(McpClients.detectClient(mapOf("VSCODE_PID" to "42", "GEMINI_CLI" to "1"))).isEqualTo(McpClient.GEMINI)
        assertThat(McpClients.detectClient(emptyMap())).isNull()

        val r = SetupCommand.run(emptyList(), env(dir, vars = mapOf("VSCODE_PID" to "42")))
        assertThat(r.exitCode).isZero()
        assertThat(r.client).isEqualTo(McpClient.VSCODE)
        assertThat(dir.resolve(".vscode/mcp.json")).isRegularFile()
    }

    @Test
    fun `fails cleanly when client cannot be inferred or JDK is invalid`(@TempDir dir: Path) {
        val noClient = SetupCommand.run(emptyList(), env(dir))
        assertThat(noClient.exitCode).isEqualTo(1)
        assertThat(noClient.message).contains("--client=")

        val jre = SetupCommand.run(listOf("--client=vscode"), env(dir, jdk = jdk21.copy(hasCompiler = false)))
        assertThat(jre.exitCode).isEqualTo(1)
        assertThat(jre.message).contains("JRE")
    }

    @Test
    fun `multi-module fxloop properties sets workspace-relative FXLOOP_PROJECT_DIR`(@TempDir dir: Path) {
        Files.createDirectories(dir.resolve("app"))
        Files.writeString(dir.resolve("fxloop.properties"), "project-dir=app\n")
        val e = env(dir)

        val vs = SetupCommand.run(listOf("--client=vscode"), e)
        assertThat(vs.exitCode).isZero()
        val vsTree = mapper.readTree(Files.readString(dir.resolve(".vscode/mcp.json")))
        assertThat(vsTree["servers"]["fxloop"]["env"]["FXLOOP_PROJECT_DIR"].asText()).isEqualTo("\${workspaceFolder}/app")

        val gemini = SetupCommand.run(listOf("--client=gemini"), e)
        assertThat(gemini.exitCode).isZero()
        val gTree = mapper.readTree(Files.readString(dir.resolve(".gemini/settings.json")))
        assertThat(gTree["mcpServers"]["fxloop"]["env"]["FXLOOP_PROJECT_DIR"].asText())
            .isEqualTo(dir.resolve("app").toAbsolutePath().normalize().toString())
    }

    @Test
    fun `codex toml creates, merges, repairs broken section and drops stale env subtable`(@TempDir dir: Path) {
        val e = env(dir)
        val file = Files.createDirectories(dir.resolve(".codex")).resolve("config.toml")
        Files.writeString(
            file,
            """
            model = "gpt-5"

            [mcp_servers.fxloop]
            command = "java"
            args = ["-jar", "~/.fxloop/fxloop-server.jar"]

            [mcp_servers.fxloop.env]
            FXLOOP_PROJECT_DIR = "${'$'}{workspaceFolder}"

            [mcp_servers.other]
            command = "node"
            args = ["other.js"]
            """.trimIndent() + "\n",
        )

        val r = SetupCommand.run(listOf("--client=codex"), e)
        assertThat(r.exitCode).isZero()
        assertThat(r.action).isEqualTo(SetupCommand.Action.REPAIRED)
        val text = Files.readString(file)
        assertThat(text).contains("model = \"gpt-5\"").contains("[mcp_servers.other]").doesNotContain("[mcp_servers.fxloop.env]")
        assertThat(text).doesNotContain("~/.fxloop").doesNotContain("\${workspaceFolder}")

        val check = Doctor.run(Config.load(emptyMap(), emptyArray(), dir), e).first { it.id == "mcp-client" }
        assertThat(check.status).isEqualTo(DoctorStatus.ok)

        val second = SetupCommand.run(listOf("--client=codex"), e)
        assertThat(second.action).isEqualTo(SetupCommand.Action.UNCHANGED)
    }

    @Test
    fun `dry-run writes nothing and returns preview`(@TempDir dir: Path) {
        val e = env(dir)
        val r = SetupCommand.run(listOf("--client=vscode", "--dry-run"), e)
        assertThat(r.exitCode).isZero()
        assertThat(r.action).isEqualTo(SetupCommand.Action.WOULD_WRITE)
        assertThat(r.message).contains("would create .vscode/mcp.json")
        assertThat(r.preview).contains("\"servers\"").contains("\"type\": \"stdio\"")
        assertThat(dir.resolve(".vscode/mcp.json")).doesNotExist()
    }
}
