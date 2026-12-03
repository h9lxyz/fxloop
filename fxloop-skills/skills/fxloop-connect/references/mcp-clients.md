# Registering the FXLoop MCP server

Prefer letting the server jar write the config file instead of editing JSON/TOML by hand:

```sh
java -jar "$HOME/.fxloop/fxloop-server.jar" setup --client=<claude-code|cursor|vscode|codex|gemini>
```

`setup` creates or merges the client's config file in the workspace root (preserving other servers, repairing broken
`fxloop` entries, and filling in the verified JDK 21+ `java` executable and jar path). Use `--force` to replace an
existing valid `fxloop` entry, or `--dry-run` to preview.

When editing manually, every client gets `java -jar <jar path>` (with the absolute `java` path from step 0 if `java`
on `PATH` is not a JDK 21+). Use a client's home variable only where it is known to expand it (`${HOME}` /
`${USERPROFILE}` in Claude Code; `${userHome}` in Cursor and VS Code); never write `~/` or `${HOME}` in VS Code,
Codex, or Gemini. Tell the developer if the file holds machine-specific paths so it isn't committed.

Merge into an existing file; never drop other servers. If a valid `fxloop` entry already exists, leave it.

## Which client

You know which agent you are running in; use that. If you can't tell, look for an existing config from the table in
the workspace. If there is still no answer, ask the developer which agent they use. Don't write configs for several
clients "just in case".

| Client | File (workspace root unless noted) | Reload after writing |
|---|---|---|
| Claude Code | `.mcp.json` | Restart the session (or `/mcp` → fxloop → Reconnect). Approve the project server when asked |
| Cursor | `.cursor/mcp.json` | Settings → MCP → enable/refresh `fxloop`, or reload the window |
| VS Code (Copilot agent mode) | `.vscode/mcp.json` | Start the server from the `mcp.json` code lens, or reload the window |
| Codex CLI | `.codex/config.toml` (trusted projects), else `~/.codex/config.toml` | Restart `codex` |
| Gemini CLI | `.gemini/settings.json` | Restart `gemini` |
| Anything else | The client's stdio MCP server config | Its own reload |

## Claude Code — `.mcp.json`

Claude Code starts project servers in the workspace and expands `${VAR}`.

```json
{
  "mcpServers": {
    "fxloop": {
      "command": "java",
      "args": ["-jar", "${HOME}/.fxloop/fxloop-server.jar"]
    }
  }
}
```

Windows: `HOME` is often unset. Use `${USERPROFILE}` instead, or the absolute path
(`C:\\Users\\me\\.fxloop\\fxloop-server.jar` in JSON; quote paths with spaces on the command line).

## Cursor — `.cursor/mcp.json`

```json
{
  "mcpServers": {
    "fxloop": {
      "command": "java",
      "args": ["-jar", "${userHome}/.fxloop/fxloop-server.jar"],
      "env": { "FXLOOP_PROJECT_DIR": "${workspaceFolder}" }
    }
  }
}
```

## VS Code — `.vscode/mcp.json`

Top-level key is `servers` (not `mcpServers`), `type` is `"stdio"`, and home uses `${userHome}` (not `${HOME}` or `~/`).

```json
{
  "servers": {
    "fxloop": {
      "type": "stdio",
      "command": "java",
      "args": ["-jar", "${userHome}/.fxloop/fxloop-server.jar"],
      "cwd": "${workspaceFolder}",
      "env": { "FXLOOP_PROJECT_DIR": "${workspaceFolder}" }
    }
  }
}
```

For user-profile registration in VS Code (when `java` is on `PATH`), you can also run:

```sh
code --add-mcp '{"name":"fxloop","type":"stdio","command":"java","args":["-jar","${userHome}/.fxloop/fxloop-server.jar"],"cwd":"${workspaceFolder}","env":{"FXLOOP_PROJECT_DIR":"${workspaceFolder}"}}'
```

## Codex CLI — `config.toml`

No variables: absolute paths (`/home/me` stands for the home directory, `/Users/<name>` on macOS). The project file
only applies when the project is trusted. If you write the user file, the entry is pinned to this workspace, so say so
in the report.

```toml
[mcp_servers.fxloop]
command = "java"
args = ["-jar", "/home/me/.fxloop/fxloop-server.jar"]
env = { FXLOOP_PROJECT_DIR = "/home/me/work/my-app" }
```

## Gemini CLI — `.gemini/settings.json`

```json
{
  "mcpServers": {
    "fxloop": {
      "command": "java",
      "args": ["-jar", "/home/me/.fxloop/fxloop-server.jar"],
      "env": { "FXLOOP_PROJECT_DIR": "/home/me/work/my-app" }
    }
  }
}
```

## Any other client

A stdio server: command `java`, arguments `-jar <absolute path to ~/.fxloop/fxloop-server.jar>`. Optional environment:
`FXLOOP_PROJECT_DIR=<app project>` when the client doesn't start the server in it.

The Claude Code setup is tested with this repository. The other formats follow each client's documentation. If a
client ignores the file, check its current docs for the config location and fix the entry rather than guessing
further.
