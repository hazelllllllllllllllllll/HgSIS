#!/usr/bin/env node
// Checks the offline documentation portal in this folder. Plain Node.js, no dependencies.
//
//   node docs/verify-docs.mjs
//
// Exit code 0 when every check passes, 1 when any fails. Checks:
//   1. every href="#anchor" in index.html names an id that exists, and no id is used twice;
//   2. screenshots/manifest.json is valid JSON with the required fields, and its ids match the
//      data-shot-id figures in index.html exactly (both ways);
//   3. no <script>, <link>, <img>, <source>, <iframe> or CSS @import / url() loads anything over http(s);
//   4. no banned competitor name appears in index.html, docs.css, docs.js, README.md,
//      screenshots/manifest.json, screenshots/capture.mjs or procurement/*.md;
//   5. every relative Markdown link in README.md and procurement/*.md resolves to an existing
//      local file, and all required procurement readiness pack files exist;
//   6. every text/background pair of docs.css custom properties listed in PAIRS meets WCAG 2.1 AA
//      (4.5:1), no colour literal appears in docs.css outside :root, and every var(--x) used is defined;
//   7. the design system's flat style: Selawik (shipped in fonts/), light titles, no gradients, non-zero
//      border-radius or drop shadows; landmarks and skip link exist.

import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const DOCS = dirname(fileURLToPath(import.meta.url));
const read = (name) => readFileSync(join(DOCS, name), 'utf8');

const html = read('index.html');
const css = read('docs.css');
const js = read('docs.js');
const manifestText = read('screenshots/manifest.json');

const REQUIRED_PROCUREMENT_DOCS = [
  'procurement/README.md',
  'procurement/vpat-2.5-wcag-2.1-aa.md',
  'procurement/soc2-type2-control-map.md',
  'procurement/ndpa-mi-student-privacy-appendix.md',
];

const procurementDir = join(DOCS, 'procurement');
const procurementFiles = existsSync(procurementDir)
  ? readdirSync(procurementDir)
      .filter((f) => f.endsWith('.md'))
      .sort()
      .map((f) => `procurement/${f}`)
  : [];

const BANNED = [
  'PowerSchool',
  'MISTAR',
  'Skyward',
  'Infinite Campus',
  'Synergy',
  'Aeries',
  'Metro',
  'SharePoint',
  'Office',
  'Windows',
];

const PERSONAS = [
  'admin@a.test',
  'schooladmin.a@a.test',
  'registrar.a@a.test',
  'clerk.a@a.test',
  'teacher.a@a.test',
  'host.registrar@a.test',
  'host.teacher@a.test',
  'anonymous',
];

const REQUIRED_MODULE_ROUTES = [
  '/sign-in',
  '/home',
  '/students',
  '/students/1/record',
  '/attendance/clerk',
  '/gradebook',
  '/scheduling',
  '/students/1/transcript',
  '/sped',
  '/students/1/sped',
  '/outreach',
  '/data',
  '/reports',
  '/district/roles',
];

// Text colour token, background colour token. Every pair docs.css actually draws text with.
const PAIRS = [
  ['--ink', '--surface'],
  ['--ink', '--surface-strip'],
  ['--ink', '--surface-cool'],
  ['--ink', '--surface-head'],
  ['--ink', '--surface-code'],
  ['--ink', '--mark-bg'],
  ['--ink-muted', '--surface'],
  ['--ink-muted', '--surface-strip'],
  ['--ink-muted', '--surface-cool'],
  ['--ink-muted', '--surface-head'],
  ['--link', '--surface'],
  ['--link', '--surface-strip'],
  ['--link', '--surface-cool'],
  ['--ink', '--brand-tint'],
  ['--ink-strong', '--brand-tint'],
  ['--ink-strong', '--surface'],
  ['--ink-strong', '--surface-cool'],
  ['--ink-muted', '--surface-code'],
  ['--shot-ink', '--surface'],
  ['--brand-ink', '--brand-tint'],
  ['--brand-ink', '--surface'],
  ['--on-brand', '--brand-top'],
  ['--on-brand', '--brand-bottom'],
  ['--on-brand', '--brand-deep'],
  ['--on-brand', '--overlay'],
  ['--on-brand-soft', '--brand-bottom'],
  ['--on-brand-soft', '--brand-deep'],
  ['--shot-ink', '--shot-bg'],
  ['--ok-ink', '--ok-bg'],
  ['--warn-ink', '--warn-bg'],
  ['--alert-ink', '--alert-bg'],
  ['--planned-ink', '--planned-bg'],
  ['--note-ink', '--note-bg'],
  ['--code-ink', '--code-bg'],
  ['--code-muted', '--code-bg'],
  ['--on-overlay', '--overlay'],
];

const results = [];
function check(name, problems) {
  results.push({ name, problems });
}

// ---- 1. anchors and ids ------------------------------------------------------------------------
{
  const problems = [];
  const ids = [...html.matchAll(/\sid="([^"]+)"/g)].map((m) => m[1]);
  const idSet = new Set(ids);
  const seen = new Set();
  for (const id of ids) {
    if (seen.has(id)) problems.push(`id="${id}" is used more than once`);
    seen.add(id);
  }
  const hrefs = [...html.matchAll(/href="#([^"]*)"/g)].map((m) => m[1]);
  for (const target of hrefs) {
    if (target === '') problems.push('href="#" points nowhere');
    else if (!idSet.has(target)) problems.push(`href="#${target}" has no matching id`);
  }
  for (const m of html.matchAll(/aria-(?:controls|labelledby|describedby)="([^"]+)"/g)) {
    for (const ref of m[1].split(/\s+/)) {
      if (!idSet.has(ref)) problems.push(`aria reference "${ref}" has no matching id`);
    }
  }
  for (const m of html.matchAll(/<a\b[^>]*\bhref="([^"#][^"]*)"/gi)) {
    const rel = m[1].split('#')[0].split('?')[0];
    if (/^(?:https?:|mailto:|tel:|javascript:)/i.test(m[1])) {
      problems.push(`index.html <a href="${m[1]}"> uses an external or script link`);
    } else if (rel && !existsSync(join(DOCS, rel))) {
      problems.push(`index.html <a href="${m[1]}"> points to missing local file "${rel}"`);
    }
  }
  for (const m of html.matchAll(/<(script|link)\b[^>]*\b(?:src|href)="([^"#][^"]*)"/gi)) {
    const rel = m[2].split('?')[0];
    if (!/^(?:https?:)?\/\//i.test(rel) && rel && !existsSync(join(DOCS, rel))) {
      problems.push(`index.html <${m[1]}> references missing local asset "${rel}"`);
    }
  }
  check(`Anchors: ${hrefs.length} in-page links resolve to ${ids.length} unique ids`, problems);
}

// ---- 2. screenshot manifest --------------------------------------------------------------------
{
  const problems = [];
  let manifest = null;
  try {
    manifest = JSON.parse(manifestText);
  } catch (e) {
    problems.push(`screenshots/manifest.json is not valid JSON: ${e.message}`);
  }
  let count = 0;
  if (manifest) {
    const shots = Array.isArray(manifest.screenshots) ? manifest.screenshots : null;
    if (!shots) problems.push('manifest.json has no "screenshots" array');
    const manifestIds = new Set();
    for (const [i, s] of (shots ?? []).entries()) {
      const where = `screenshots[${i}]${s && s.id ? ` (${s.id})` : ''}`;
      for (const field of ['id', 'title', 'caption', 'route', 'host', 'viewport', 'persona', 'ready', 'status']) {
        if (s[field] === undefined || s[field] === null || s[field] === '') problems.push(`${where} is missing "${field}"`);
      }
      if (s.id && !/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(s.id)) problems.push(`${where}: id must be lowercase-kebab`);
      if (manifestIds.has(s.id)) problems.push(`${where}: duplicate id`);
      manifestIds.add(s.id);
      const vp = s.viewport ?? {};
      const okViewport = (vp.width === 1440 && vp.height === 900) || (vp.width === 390 && vp.height === 844);
      if (!okViewport) problems.push(`${where}: viewport must be 1440x900 or 390x844`);
      if (!PERSONAS.includes(s.persona)) {
        problems.push(`${where}: persona "${s.persona}" must be one of ${PERSONAS.join(', ')}`);
      }
      if (typeof s.ready !== 'boolean') problems.push(`${where}: "ready" must be true or false`);
      if (typeof s.route === 'string' && !s.route.startsWith('/')) problems.push(`${where}: route must start with /`);
      for (const c of s.cookies ?? []) {
        if (!c.name || c.value === undefined) problems.push(`${where}: each cookie needs name and value`);
      }
    }
    count = manifestIds.size;
    const figures = [...html.matchAll(/data-shot-id="([^"]+)"/g)].map((m) => m[1]);
    const figureSet = new Set(figures);
    for (const id of figures) {
      if (!manifestIds.has(id)) problems.push(`figure data-shot-id="${id}" is not in manifest.json`);
    }
    for (const id of manifestIds) {
      if (!figureSet.has(id)) problems.push(`manifest id "${id}" has no figure in index.html`);
    }
    const dupFigures = figures.filter((id, i) => figures.indexOf(id) !== i);
    for (const id of new Set(dupFigures)) problems.push(`data-shot-id="${id}" appears more than once`);
    for (const m of html.matchAll(/<figure class="doc-shot"[^>]*data-shot-id="([^"]+)"[\s\S]*?<\/figure>/g)) {
      if (!m[0].includes(`src="screenshots/${m[1]}.png"`)) problems.push(`figure ${m[1]} does not load screenshots/${m[1]}.png`);
      if (!/<img[^>]+alt="[^"]+"/.test(m[0])) problems.push(`figure ${m[1]} has an image without alt text`);
      const shot = (shots ?? []).find((s) => s.id === m[1]);
      if (shot?.viewport) {
        const expectedVp = `${shot.viewport.width}x${shot.viewport.height}`;
        if (!m[0].includes(`data-viewport="${expectedVp}"`)) {
          problems.push(`figure ${m[1]} data-viewport does not match manifest ${expectedVp}`);
        }
      }
    }
    for (const route of REQUIRED_MODULE_ROUTES) {
      const hasDesktop = (shots ?? []).some(
        (s) => s.ready && s.route === route && s.viewport?.width === 1440 && s.viewport?.height === 900,
      );
      const hasMobile = (shots ?? []).some(
        (s) => s.ready && s.route === route && s.viewport?.width === 390 && s.viewport?.height === 844,
      );
      if (!hasDesktop) problems.push(`manifest.json is missing ready desktop (1440x900) screenshot for ${route}`);
      if (!hasMobile) problems.push(`manifest.json is missing ready mobile (390x844) screenshot for ${route}`);
    }
  }
  check(`Screenshots: manifest.json is valid and its ${count} ids match the figures`, problems);
}

// ---- 3. no remote assets -----------------------------------------------------------------------
{
  const problems = [];
  const remote = /^\s*(?:https?:)?\/\//i;
  for (const m of html.matchAll(/<(script|link|img|source|iframe|video|audio|embed|object)\b[^>]*>/gi)) {
    for (const a of m[0].matchAll(/\b(src|href|srcset|data|poster)="([^"]*)"/gi)) {
      if (remote.test(a[2])) problems.push(`index.html <${m[1]} ${a[1]}="${a[2]}"> loads a remote asset`);
    }
  }
  for (const [name, text] of [['docs.css', css], ['index.html', html]]) {
    for (const m of text.matchAll(/@import\s+(?:url\()?\s*['"]?([^'")\s;]+)/gi)) {
      if (remote.test(m[1])) problems.push(`${name} @import of ${m[1]}`);
    }
    for (const m of text.matchAll(/url\(\s*['"]?([^'")]+)/gi)) {
      if (remote.test(m[1])) problems.push(`${name} url(${m[1]})`);
    }
  }
  for (const m of js.matchAll(/(?:import\s*\(|from\s+|fetch\s*\(|\.src\s*=\s*|importScripts\s*\()\s*['"`]([^'"`]+)/g)) {
    if (remote.test(m[1])) problems.push(`docs.js loads ${m[1]}`);
  }
  if (/<script[^>]*type="module"/i.test(html)) problems.push('index.html uses type="module", which file:// pages cannot load');
  check('Offline: no remote scripts, stylesheets, images, fonts or imports', problems);
}

// ---- 4. banned names ---------------------------------------------------------------------------
{
  const problems = [];
  const filesToScan = [
    ['index.html', html],
    ['docs.css', css],
    ['docs.js', js],
    ['README.md', read('README.md')],
    ['screenshots/manifest.json', manifestText],
    ['screenshots/capture.mjs', read('screenshots/capture.mjs')],
    ...procurementFiles.map((rel) => [rel, read(rel)]),
  ];
  for (const [name, text] of filesToScan) {
    const lower = text.toLowerCase();
    for (const word of BANNED) {
      let at = lower.indexOf(word.toLowerCase());
      while (at !== -1) {
        const line = text.slice(0, at).split('\n').length;
        problems.push(`${name}:${line} contains "${word}"`);
        at = lower.indexOf(word.toLowerCase(), at + 1);
      }
    }
  }
  check(`Copy hygiene: none of ${BANNED.length} banned names in portal, README, procurement (${procurementFiles.length} docs), manifest or capture.mjs`, problems);
}

// ---- 4b. procurement bundle & relative Markdown links ------------------------------------------
{
  const problems = [];
  for (const required of REQUIRED_PROCUREMENT_DOCS) {
    if (!existsSync(join(DOCS, required))) {
      problems.push(`missing required procurement file "${required}"`);
    }
  }
  const mdFiles = ['README.md', ...procurementFiles];
  let linkCount = 0;
  for (const rel of mdFiles) {
    const absFile = join(DOCS, rel);
    const text = readFileSync(absFile, 'utf8');
    // Strip fenced code blocks before scanning Markdown links so example syntax is not treated as a link.
    const stripped = text.replace(/```[\s\S]*?```/g, '');
    for (const m of stripped.matchAll(/!?\[[^\]]*\]\(([^)\s]+)(?:\s+"[^"]*")?\)/g)) {
      const target = m[1];
      if (/^(?:https?:|mailto:|tel:|#)/i.test(target)) continue;
      linkCount++;
      const cleanTarget = target.split('#')[0].split('?')[0];
      if (!cleanTarget) continue;
      const resolved = resolve(dirname(absFile), cleanTarget);
      if (!existsSync(resolved)) {
        problems.push(`${rel} links to missing local file "${target}"`);
      }
    }
  }
  check(`Markdown links: ${linkCount} relative links across README & ${procurementFiles.length} procurement docs resolve cleanly`, problems);
}

// ---- 5. contrast -------------------------------------------------------------------------------
{
  const problems = [];
  const rootMatch = css.match(/:root\s*\{([\s\S]*?)\}/);
  const tokens = {};
  if (!rootMatch) problems.push('docs.css has no :root block');
  else {
    for (const m of rootMatch[1].matchAll(/(--[a-z0-9-]+)\s*:\s*([^;]+);/gi)) tokens[m[1]] = m[2].trim();
  }
  const outside = rootMatch ? css.replace(rootMatch[0], '') : css;
  const literal = outside.match(/#[0-9a-f]{3,8}\b|\brgba?\(|\bhsla?\(/gi);
  if (literal) problems.push(`docs.css has colour literals outside :root: ${[...new Set(literal)].join(', ')}`);
  for (const m of css.matchAll(/var\((--[a-z0-9-]+)/gi)) {
    if (!(m[1] in tokens)) problems.push(`var(${m[1]}) is used but not defined in :root`);
  }
  for (const m of html.matchAll(/style="[^"]*(#[0-9a-f]{3,8}\b|rgba?\()/gi)) problems.push(`index.html inline style colour ${m[1]}`);
  for (const m of html.matchAll(/\b(?:fill|stroke)="(#[0-9a-f]{3,8})"/gi)) problems.push(`index.html SVG colour ${m[1]}; use a class`);

  const hex = (name) => {
    let v = tokens[name];
    if (!v) return null;
    let guard = 0;
    while (/^var\(/.test(v) && guard++ < 5) v = tokens[v.slice(4, -1).trim()] ?? '';
    const m = v.match(/^#([0-9a-f]{3}|[0-9a-f]{6})$/i);
    if (!m) return null;
    const h = m[1].length === 3 ? m[1].split('').map((c) => c + c).join('') : m[1];
    return [0, 2, 4].map((i) => parseInt(h.slice(i, i + 2), 16));
  };
  const lum = (rgb) => {
    const [r, g, b] = rgb.map((c) => {
      const s = c / 255;
      return s <= 0.03928 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
    });
    return 0.2126 * r + 0.7152 * g + 0.0722 * b;
  };
  let lowest = Infinity;
  for (const [fg, bg] of PAIRS) {
    const a = hex(fg);
    const b = hex(bg);
    if (!a || !b) {
      problems.push(`pair ${fg} on ${bg}: ${!a ? fg : bg} is not a plain hex colour in :root`);
      continue;
    }
    const [l1, l2] = [lum(a), lum(b)].sort((x, y) => y - x);
    const ratio = (l1 + 0.05) / (l2 + 0.05);
    lowest = Math.min(lowest, ratio);
    if (ratio < 4.5) problems.push(`${fg} (${tokens[fg]}) on ${bg} (${tokens[bg]}) is ${ratio.toFixed(2)}:1, below 4.5:1`);
  }
  check(`Contrast: ${PAIRS.length} token pairs meet WCAG 2.1 AA (lowest ${lowest.toFixed(2)}:1)`, problems);
}

// ---- 6. flat style -----------------------------------------------------------------------------
{
  const problems = [];
  const lineOf = (text, at) => text.slice(0, at).split('\n').length;
  for (const m of css.matchAll(/gradient\(/gi)) problems.push(`docs.css:${lineOf(css, m.index)} uses a gradient`);
  for (const m of css.matchAll(/border-radius\s*:\s*([^;]+);/gi)) {
    if (m[1].trim() !== '0') problems.push(`docs.css:${lineOf(css, m.index)} border-radius ${m[1].trim()} (corners must be 0)`);
  }
  for (const m of css.matchAll(/([^{}]*)\{([^{}]*)\}/g)) {
    const shadow = m[2].match(/box-shadow\s*:\s*([^;]+);/i);
    if (!shadow) continue;
    // Only a spread-only focus ring is allowed: no offset, no blur.
    const isFocus = /:focus-visible/.test(m[1]);
    const spreadOnly = /^0 0 0 \d+px var\(--[a-z0-9-]+\)$/.test(shadow[1].trim());
    if (!isFocus || !spreadOnly) problems.push(`docs.css:${lineOf(css, m.index)} box-shadow "${shadow[1].trim()}" outside the focus ring`);
  }
  for (const m of css.matchAll(/text-shadow\s*:/gi)) problems.push(`docs.css:${lineOf(css, m.index)} uses text-shadow`);
  // The design system's type, served from fonts/ with its licence, so the portal looks like the product offline.
  if (!/font-family:\s*"Selawik", "Segoe UI", sans-serif/.test(css)) problems.push('docs.css does not set "Selawik", "Segoe UI", sans-serif');
  for (const weight of ['300', '400', '600']) {
    if (!css.includes(`url("fonts/selawik-${weight}.woff2")`)) problems.push(`docs.css does not load fonts/selawik-${weight}.woff2`);
    if (!existsSync(join(DOCS, 'fonts', `selawik-${weight}.woff2`))) problems.push(`fonts/selawik-${weight}.woff2 is missing`);
  }
  if (!existsSync(join(DOCS, 'fonts', 'Selawik-LICENSE.txt'))) problems.push('fonts/Selawik-LICENSE.txt (the font licence) is missing');
  // Light titles, as the product draws them.
  if (!/\.doc-hero h1\s*\{[^}]*font-weight:\s*300;/.test(css)) problems.push('the page title is not Light (300)');
  if (!/font-variant-numeric:\s*tabular-nums/.test(css)) problems.push('docs.css does not set tabular-nums');
  if (!/:focus-visible\s*\{/.test(css)) problems.push('docs.css has no :focus-visible ring');
  if (!/class="skip-link"\s+href="#main"/.test(html)) problems.push('index.html has no skip-to-content link');
  for (const tag of ['header', 'nav', 'main', 'aside', 'article']) {
    if (!new RegExp(`<${tag}[\\s>]`).test(html)) problems.push(`index.html has no <${tag}> landmark`);
  }
  check('Flat style: no gradients, rounded corners or drop shadows; landmarks and skip link present', problems);
}

// ---- report ------------------------------------------------------------------------------------
let failed = 0;
for (const { name, problems } of results) {
  if (problems.length === 0) {
    console.log(`PASS  ${name}`);
  } else {
    failed++;
    console.log(`FAIL  ${name}`);
    for (const p of problems) console.log(`        - ${p}`);
  }
}
console.log(failed === 0 ? `\nAll ${results.length} checks passed.` : `\n${failed} of ${results.length} checks failed.`);
process.exit(failed === 0 ? 0 : 1);
