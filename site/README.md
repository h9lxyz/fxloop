# FXLoop GitHub Pages Microsite

Static, zero-dependency microsite for FXLoop (`site/`), ready for GitHub Pages.

## Local preview

```sh
python3 -m http.server 8000 --directory site
```

Then open `http://localhost:8000`.

## Syncing tools, skills, and diagrams from `docs/`

The Tool Reference (40 `fx_*` tools + shared node target parameters), Skills list (10 `fxloop-*` skills), Shared References table, and SVG explainer diagrams are generated directly from `docs/` by a zero-dependency Node.js script:

```sh
node site/sync-docs.mjs
```

It reads:
- `docs/mcp.md` (categories, shared node target parameters, and all 40 tool references)
- `docs/skills.md` (skill workflows and shared references)
- `docs/assets/*.svg` (copied into `site/assets/`)

And updates the marked `<!-- BEGIN:... -->` blocks inside [`site/index.html`](index.html). The GitHub Pages workflow (`.github/workflows/pages.yml`) also runs `node site/sync-docs.mjs` on build so the published site stays current with `docs/`.

## Enabling GitHub Pages

1. Push to `main` (or trigger the **Deploy GitHub Pages** workflow manually).
2. In the GitHub repository go to **Settings → Pages**.
3. Under **Build and deployment**, set **Source** to **GitHub Actions**.
4. The site deploys from `.github/workflows/pages.yml` to `https://h9lxyz.github.io/fxloop/`.
