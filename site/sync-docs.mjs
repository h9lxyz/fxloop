#!/usr/bin/env node
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, "..");
const DOCS_DIR = path.join(REPO_ROOT, "docs");
const SITE_DIR = __dirname;
const ASSETS_DIR = path.join(SITE_DIR, "assets");
const INDEX_PATH = path.join(SITE_DIR, "index.html");

const GITHUB_BLOB_BASE = "https://github.com/h9lxyz/fxloop/blob/main";

const ACRONYMS = new Map([
  ["ui", "UI"],
  ["css", "CSS"],
  ["fxml", "FXML"],
  ["js", "JS"],
  ["jvm", "JVM"],
  ["mcp", "MCP"],
  ["app", "app"],
]);

function escapeHtml(text) {
  return text
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;");
}

function resolveDocUrl(rawUrl, baseDirRel = "docs") {
  if (/^https?:\/\//i.test(rawUrl) || rawUrl.startsWith("#")) {
    return rawUrl;
  }
  const [rawPath, hash] = rawUrl.split("#");
  const normalized = path.posix.normalize(path.posix.join(baseDirRel, rawPath));
  const suffix = hash ? `#${hash}` : "";
  return `${GITHUB_BLOB_BASE}/${normalized}${suffix}`;
}

function normalizeDashes(text) {
  return text.replace(/\s*—\s*/g, " - ");
}

function renderTextFormatting(text) {
  return text
    .split(/(\u0000TOK\d+\u0000)/g)
    .map((part) => {
      if (/^\u0000TOK\d+\u0000$/.test(part)) return part;
      let escaped = escapeHtml(normalizeDashes(part));
      escaped = escaped.replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>");
      escaped = escaped.replace(/(^|[^*])\*([^*]+)\*(?!\*)/g, "$1<em>$2</em>");
      return escaped;
    })
    .join("");
}

function renderInlineMarkdown(text, baseDirRel = "docs") {
  if (!text) return "";
  const tokens = [];
  const placeholder = (html) => {
    const idx = tokens.length;
    tokens.push(html);
    return `\u0000TOK${idx}\u0000`;
  };

  let working = text;

  // 1. Extract inline code spans first (`...`)
  working = working.replace(/`([^`]+)`/g, (_, code) => {
    return placeholder(`<code>${escapeHtml(code)}</code>`);
  });

  // 2. Extract markdown links ([label](url))
  working = working.replace(/\[([^\]]+)\]\(([^)]+)\)/g, (_, label, url) => {
    const resolved = resolveDocUrl(url.trim(), baseDirRel);
    const isExternal = /^https?:\/\//i.test(resolved);
    const attrs = isExternal ? ` target="_blank" rel="noopener"` : "";
    const renderedLabel = renderTextFormatting(label);
    return placeholder(`<a href="${escapeHtml(resolved)}"${attrs}>${renderedLabel}</a>`);
  });

  // 3. Escape remaining raw text and apply bold/italic
  let out = renderTextFormatting(working);

  // 4. Restore placeholders recursively
  for (let pass = 0; pass < 3; pass++) {
    out = out.replace(/\u0000TOK(\d+)\u0000/g, (_, idx) => tokens[Number(idx)]);
  }
  return out;
}

function splitMarkdownTableRow(line, expectedColumns) {
  const trimmed = line.trim();
  const stripped = trimmed.replace(/^\|/, "").replace(/\|$/, "");
  const rawCells = [];
  let current = "";
  for (let i = 0; i < stripped.length; i++) {
    const ch = stripped[i];
    if (ch === "\\" && i + 1 < stripped.length && stripped[i + 1] === "|") {
      current += "|";
      i++;
      continue;
    }
    if (ch === "|") {
      rawCells.push(current.trim());
      current = "";
      continue;
    }
    current += ch;
  }
  rawCells.push(current.trim());

  if (expectedColumns && rawCells.length > expectedColumns) {
    const head = rawCells.slice(0, expectedColumns - 1);
    const tail = rawCells.slice(expectedColumns - 1).join(" | ");
    return [...head, tail];
  }
  return rawCells;
}

function formatToolSummary(toolName) {
  const words = toolName.replace(/^fx_/, "").split("_");
  return words
    .map((w, idx) => {
      const lower = w.toLowerCase();
      if (ACRONYMS.has(lower)) {
        const mapped = ACRONYMS.get(lower);
        return idx === 0 ? mapped.charAt(0).toUpperCase() + mapped.slice(1) : mapped;
      }
      return idx === 0 ? lower.charAt(0).toUpperCase() + lower.slice(1) : lower;
    })
    .join(" ");
}

function parseMcpToolReference(mcpMd) {
  const beginMarker = "<!-- BEGIN:tool-reference -->";
  const endMarker = "<!-- END:tool-reference -->";
  const startIdx = mcpMd.indexOf(beginMarker);
  const endIdx = mcpMd.indexOf(endMarker);
  if (startIdx === -1 || endIdx === -1 || endIdx < startIdx) {
    throw new Error("Could not find BEGIN/END:tool-reference markers in docs/mcp.md");
  }

  const refBlock = mcpMd.slice(startIdx + beginMarker.length, endIdx);

  // 1. Parse ### Node target table
  const nodeTargetMatch = refBlock.match(/### Node target\s+([\s\S]*?)(?=<details>)/);
  const nodeTargetParams = [];
  if (nodeTargetMatch) {
    for (const rawLine of nodeTargetMatch[1].split(/\r?\n/)) {
      const t = rawLine.trim();
      if (!t.startsWith("|") || t.startsWith("| Param |") || /^\|[\s-|]+\|$/.test(t)) continue;
      const [param = "", type = "", description = ""] = splitMarkdownTableRow(t, 3);
      nodeTargetParams.push({
        param: param.replace(/^`|`$/g, ""),
        type,
        description,
      });
    }
  }

  // 2. Parse each <details><summary><strong>Category</strong> ...</summary> ... </details>
  const categories = [];
  const tools = [];
  const detailsRegex = /<details>\s*<summary><strong>([^<]+)<\/strong>[^<]*<\/summary>([\s\S]*?)<\/details>/g;

  for (const match of refBlock.matchAll(detailsRegex)) {
    const categoryName = match[1].trim();
    const categoryBody = match[2];
    const catTools = [];

    const lines = categoryBody.split(/\r?\n/);
    let i = 0;
    while (i < lines.length) {
      const headerMatch = lines[i].match(/^####\s+(fx_[a-z0-9_]+)\s*$/);
      if (!headerMatch) {
        i++;
        continue;
      }
      const name = headerMatch[1];
      i++;

      const bodyLines = [];
      while (i < lines.length && !/^####\s+fx_/.test(lines[i])) {
        bodyLines.push(lines[i]);
        i++;
      }

      let kind = "read";
      let acceptsNodeTarget = false;
      const descLines = [];
      const tableLines = [];
      let inTable = false;

      for (const rawLine of bodyLines) {
        const trimmed = rawLine.trim();
        if (!inTable && trimmed.startsWith("_Kind:")) {
          const kindMatch = trimmed.match(/_Kind:\s*`([^`]+)`_/);
          if (kindMatch) kind = kindMatch[1].trim();
          if (trimmed.includes("#node-target")) acceptsNodeTarget = true;
          continue;
        }
        if (!inTable && trimmed.startsWith("| Param |")) {
          inTable = true;
          continue;
        }
        if (inTable) {
          if (/^\|[\s-|]+\|$/.test(trimmed)) continue;
          if (trimmed.startsWith("|")) {
            tableLines.push(trimmed);
          }
          continue;
        }
        if (trimmed === "_No parameters._") continue;
        if (trimmed.length > 0) {
          descLines.push(trimmed);
        }
      }

      const params = tableLines.map((row) => {
        const [param = "", type = "", required = "", description = ""] = splitMarkdownTableRow(row, 4);
        return {
          param: param.replace(/^`|`$/g, ""),
          type,
          required: required.toLowerCase() === "yes",
          description,
        };
      });

      catTools.push(name);
      tools.push({
        name,
        kind,
        acceptsNodeTarget,
        summary: formatToolSummary(name),
        category: categoryName,
        description: descLines.join(" "),
        params,
      });
    }

    categories.push({ name: categoryName, tools: catTools });
  }

  return { nodeTargetParams, categories, tools };
}

function parseSkillsMd(skillsMd) {
  const lines = skillsMd.split(/\r?\n/);

  // 1. Parse At a glance table
  const glanceMap = new Map();
  let inGlance = false;
  for (const line of lines) {
    const trimmed = line.trim();
    if (trimmed === "## At a glance") {
      inGlance = true;
      continue;
    }
    if (inGlance && trimmed.startsWith("## ")) {
      break;
    }
    if (inGlance && trimmed.startsWith("| [fxloop-")) {
      const [skillCell = "", askCell = "", outcomeCell = ""] = splitMarkdownTableRow(trimmed, 3);
      const nameMatch = skillCell.match(/\[(fxloop-[a-z-]+)\]/);
      if (nameMatch) {
        glanceMap.set(nameMatch[1], {
          ask: askCell.trim(),
          outcome: outcomeCell.trim(),
        });
      }
    }
  }

  // 2. Parse ### Phase -> #### fxloop-* detail sections
  const skills = [];
  let inSkills = false;
  let currentPhase = "";
  let i = 0;

  while (i < lines.length) {
    const trimmed = lines[i].trim();
    if (trimmed === "## The skills") {
      inSkills = true;
      i++;
      continue;
    }
    if (inSkills && trimmed.startsWith("## ")) {
      break;
    }
    if (inSkills) {
      const phaseMatch = trimmed.match(/^###\s+(.+)$/);
      if (phaseMatch) {
        currentPhase = phaseMatch[1].trim();
        i++;
        continue;
      }

      const skillMatch = trimmed.match(/^####\s+(fxloop-[a-z-]+)$/);
      if (skillMatch) {
        const name = skillMatch[1];
        i++;
        const sectionLines = [];
        while (i < lines.length && !/^#{2,4}\s+/.test(lines[i].trim())) {
          sectionLines.push(lines[i]);
          i++;
        }

        // First non-empty paragraph is "[SKILL.md](...) — tagline..."
        let idx = 0;
        while (idx < sectionLines.length && !sectionLines[idx].trim()) idx++;
        const leadLines = [];
        while (idx < sectionLines.length && sectionLines[idx].trim()) {
          leadLines.push(sectionLines[idx].trim());
          idx++;
        }
        const leadText = leadLines.join(" ");
        const skillLinkMatch = leadText.match(/^\[SKILL\.md\]\(([^)]+)\)\s*[—·-]\s*(.+)$/);
        const skillUrl = skillLinkMatch
          ? resolveDocUrl(skillLinkMatch[1], "docs")
          : `${GITHUB_BLOB_BASE}/fxloop-skills/skills/${name}/SKILL.md`;
        const tagline = skillLinkMatch ? skillLinkMatch[2] : leadText;

        const bullets = [];
        const notes = [];
        let currentBullet = null;

        for (; idx < sectionLines.length; idx++) {
          const raw = sectionLines[idx];
          const t = raw.trim();
          if (!t) {
            if (currentBullet !== null) {
              bullets.push(currentBullet);
              currentBullet = null;
            }
            continue;
          }
          // Skip blockquote sample prompt (already displayed in <summary>)
          if (t.startsWith(">")) {
            continue;
          }
          if (t.startsWith("- ")) {
            if (currentBullet !== null) bullets.push(currentBullet);
            currentBullet = t.slice(2).trim();
          } else if (currentBullet !== null && /^\s{2,}/.test(raw)) {
            currentBullet += " " + t;
          } else {
            if (currentBullet !== null) {
              bullets.push(currentBullet);
              currentBullet = null;
            }
            notes.push(t);
          }
        }
        if (currentBullet !== null) bullets.push(currentBullet);

        const glance = glanceMap.get(name) || { ask: "", outcome: "" };
        skills.push({
          name,
          phase: currentPhase,
          ask: glance.ask,
          outcome: glance.outcome,
          skillUrl,
          tagline,
          bullets,
          note: notes.join(" "),
        });
        continue;
      }
    }
    i++;
  }

  // 3. Parse ## Shared references table
  const references = [];
  let inRefs = false;
  for (const line of lines) {
    const trimmed = line.trim();
    if (trimmed === "## Shared references") {
      inRefs = true;
      continue;
    }
    if (inRefs && trimmed.startsWith("## ")) {
      break;
    }
    if (inRefs && trimmed.startsWith("| [")) {
      const [refCell = "", coversCell = ""] = splitMarkdownTableRow(trimmed, 2);
      const linkMatch = refCell.match(/\[([^\]]+)\]\(([^)]+)\)/);
      if (linkMatch) {
        references.push({
          title: linkMatch[1],
          url: resolveDocUrl(linkMatch[2], "docs"),
          covers: coversCell.trim(),
        });
      }
    }
  }

  return { skills, references };
}

function formatKindLabel(kind) {
  if (kind === "idempotent_write") return "idempotent";
  return kind;
}

function renderNodeTargetRowsHtml(nodeTargetParams) {
  return nodeTargetParams
    .map(
      (p) => `<tr>
                    <th scope="row"><code>${escapeHtml(p.param)}</code></th>
                    <td>${renderInlineMarkdown(p.type, "docs")}</td>
                    <td>${renderInlineMarkdown(p.description, "docs")}</td>
                  </tr>`
    )
    .join("\n                  ");
}

function renderToolCategoriesHtml(categories, totalCount) {
  const buttons = [
    `<button type="button" class="filter-chip is-active" data-category-filter="all" aria-pressed="true">All <span class="chip-count">${totalCount}</span></button>`,
    ...categories.map(
      (cat) =>
        `<button type="button" class="filter-chip" data-category-filter="${escapeHtml(cat.name)}" aria-pressed="false">${escapeHtml(cat.name)} <span class="chip-count">${cat.tools.length}</span></button>`
    ),
  ];
  return buttons.join("\n            ");
}

function renderToolsListHtml(tools) {
  return tools
    .map((tool) => {
      const kindClass = `kind-${tool.kind.replaceAll("_", "-")}`;
      const kindLabel = formatKindLabel(tool.kind);
      const searchCorpus = normalizeDashes(
        [
          tool.name,
          tool.summary,
          tool.category,
          tool.kind,
          tool.description,
          tool.acceptsNodeTarget ? "handle path query windowindex picked node target" : "",
          ...tool.params.map((p) => `${p.param} ${p.description}`),
        ].join(" ")
      ).toLowerCase();

      const nodeTargetHtml = tool.acceptsNodeTarget
        ? `<p class="node-target-note">Accepts <a href="#node-target-ref">node target parameters</a> (<code>handle</code>, <code>path</code>, <code>query</code>, <code>windowIndex</code>, or <code>picked</code>).</p>`
        : "";

      const paramsHtml =
        tool.params.length === 0
          ? tool.acceptsNodeTarget
            ? ""
            : `<p class="no-params">No parameters.</p>`
          : `<div class="table-wrapper" tabindex="0" role="region" aria-label="Parameters for ${escapeHtml(tool.name)}">
              <table class="params-table">
                <thead>
                  <tr>
                    <th scope="col">Param</th>
                    <th scope="col">Type</th>
                    <th scope="col">Required</th>
                    <th scope="col">Description</th>
                  </tr>
                </thead>
                <tbody>
${tool.params
  .map(
    (p) => `                  <tr>
                    <th scope="row"><code>${escapeHtml(p.param)}</code></th>
                    <td>${renderInlineMarkdown(p.type, "docs")}</td>
                    <td>${p.required ? '<span class="req-pill">required</span>' : '<span class="opt-pill">optional</span>'}</td>
                    <td>${renderInlineMarkdown(p.description, "docs")}</td>
                  </tr>`
  )
  .join("\n")}
                </tbody>
              </table>
            </div>`;

      return `<details class="tool-item" id="tool-${escapeHtml(tool.name)}" data-category="${escapeHtml(tool.category)}" data-kind="${escapeHtml(tool.kind)}" data-search="${escapeHtml(searchCorpus)}">
            <summary class="tool-summary">
              <code class="tool-name">${escapeHtml(tool.name)}</code>
              <span class="tool-summary-text">${escapeHtml(tool.summary)}</span>
              <span class="tool-meta">
                <span class="kind-badge ${escapeHtml(kindClass)}">${escapeHtml(kindLabel)}</span>
                <span class="category-tag">${escapeHtml(tool.category)}</span>
              </span>
            </summary>
            <div class="tool-body">
              <p class="tool-desc">${renderInlineMarkdown(tool.description, "docs")}</p>
              ${nodeTargetHtml}
              ${paramsHtml}
            </div>
          </details>`;
    })
    .join("\n          ");
}

function renderSkillsListHtml(skills) {
  return skills
    .map((skill) => {
      const bulletsHtml = skill.bullets
        .map((b) => `<li>${renderInlineMarkdown(b, "docs")}</li>`)
        .join("\n                ");
      const noteHtml = skill.note
        ? `<p class="skill-note">${renderInlineMarkdown(skill.note, "docs")}</p>`
        : "";
      const outcomeHtml = skill.outcome
        ? `<p class="skill-outcome"><strong>Result:</strong> ${renderInlineMarkdown(skill.outcome, "docs")}</p>`
        : "";
      const phaseBadge = skill.phase
        ? `<span class="category-tag">${escapeHtml(skill.phase)}</span>`
        : "";

      return `<details class="skill-item" id="skill-${escapeHtml(skill.name)}">
            <summary class="skill-summary">
              <code class="skill-name">${escapeHtml(skill.name)}</code>
              <span class="skill-ask">${escapeHtml(normalizeDashes(skill.ask))}</span>
              <span class="tool-meta">${phaseBadge}</span>
            </summary>
            <div class="skill-body">
              <p class="skill-tagline">${renderInlineMarkdown(skill.tagline, "docs")}</p>
              ${outcomeHtml}
              <ul class="skill-bullets">
                ${bulletsHtml}
              </ul>
              ${noteHtml}
              <p class="skill-link-row"><a href="${escapeHtml(skill.skillUrl)}" target="_blank" rel="noopener">Read <code>${escapeHtml(skill.name)}/SKILL.md</code> on GitHub &rarr;</a></p>
            </div>
          </details>`;
    })
    .join("\n          ");
}

function renderReferencesListHtml(references) {
  return references
    .map(
      (ref) => `<tr>
                <th scope="row"><a href="${escapeHtml(ref.url)}" target="_blank" rel="noopener"><code>${escapeHtml(ref.title)}</code></a></th>
                <td>${renderInlineMarkdown(ref.covers, "docs")}</td>
              </tr>`
    )
    .join("\n              ");
}

function replaceMarkerBlock(html, markerName, newContent) {
  const begin = `<!-- BEGIN:${markerName} -->`;
  const end = `<!-- END:${markerName} -->`;
  const startIdx = html.indexOf(begin);
  const endIdx = html.indexOf(end);
  if (startIdx === -1 || endIdx === -1 || endIdx < startIdx) {
    throw new Error(`Missing or malformed marker pair for ${markerName} in site/index.html`);
  }
  const before = html.slice(0, startIdx + begin.length);
  const after = html.slice(endIdx);
  return `${before}\n            ${newContent}\n            ${after}`;
}

function replaceInlineCount(html, markerName, count) {
  const pattern = new RegExp(
    `(<!-- BEGIN:${markerName} -->)[\\s\\S]*?(<!-- END:${markerName} -->)`,
    "g"
  );
  return html.replace(pattern, `$1${count}$2`);
}

function copyDiagrams() {
  fs.mkdirSync(ASSETS_DIR, { recursive: true });
  const svgs = [
    "fxloop-explainer.svg",
    "fxloop-inspector-explainer.svg",
    "fxloop-how-it-works.svg",
  ];
  for (const name of svgs) {
    const src = path.join(DOCS_DIR, "assets", name);
    const dst = path.join(ASSETS_DIR, name);
    if (!fs.existsSync(src)) {
      throw new Error(`Missing diagram asset: ${src}`);
    }
    fs.copyFileSync(src, dst);
  }
  return svgs.length;
}

function main() {
  const mcpMd = fs.readFileSync(path.join(DOCS_DIR, "mcp.md"), "utf8");
  const skillsMd = fs.readFileSync(path.join(DOCS_DIR, "skills.md"), "utf8");

  const { nodeTargetParams, categories, tools } = parseMcpToolReference(mcpMd);
  const { skills, references } = parseSkillsMd(skillsMd);

  if (nodeTargetParams.length < 5) {
    throw new Error(`Expected 5 node target params in docs/mcp.md, got ${nodeTargetParams.length}`);
  }
  if (tools.length < 40) {
    throw new Error(`Expected at least 40 tools in docs/mcp.md, got ${tools.length}`);
  }
  if (skills.length < 10) {
    throw new Error(`Expected at least 10 skills in docs/skills.md, got ${skills.length}`);
  }
  if (references.length < 8) {
    throw new Error(`Expected at least 8 shared references in docs/skills.md, got ${references.length}`);
  }

  const copiedSvgs = copyDiagrams();

  let html = fs.readFileSync(INDEX_PATH, "utf8");
  html = replaceInlineCount(html, "TOOL_COUNT", tools.length);
  html = replaceInlineCount(html, "SKILL_COUNT", skills.length);
  html = replaceMarkerBlock(html, "NODE_TARGET_TABLE", renderNodeTargetRowsHtml(nodeTargetParams));
  html = replaceMarkerBlock(html, "TOOLS_CATEGORIES", renderToolCategoriesHtml(categories, tools.length));
  html = replaceMarkerBlock(html, "TOOLS_LIST", renderToolsListHtml(tools));
  html = replaceMarkerBlock(html, "SKILLS_LIST", renderSkillsListHtml(skills));
  html = replaceMarkerBlock(html, "REFERENCES_LIST", renderReferencesListHtml(references));

  fs.writeFileSync(INDEX_PATH, html, "utf8");

  console.log(
    `Synced ${tools.length} tools (${categories.length} categories), ${skills.length} skills, ${references.length} shared references, and ${copiedSvgs} SVG diagrams into site/.`
  );
}

main();
