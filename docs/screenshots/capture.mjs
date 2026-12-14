#!/usr/bin/env node
// Captures desktop (1440x900) and mobile (390x844) documentation screenshots across all 9 live Hydrogen SIS
// modules as listed in docs/screenshots/manifest.json.
//
// Requires a running hydrogen-app started with --spring.profiles.active=conformance (which seeds
// district-a.localtest.me and renders the 1-click "Development sign-in" buttons on /sign-in), plus the
// Playwright package in conformance/playwright:
//
//   (cd conformance/playwright && npm ci && npx playwright install chromium)
//   java -jar hydrogen-app/build/libs/hydrogen-app-0.1.0-SNAPSHOT.jar \
//       --spring.profiles.active=conformance --server.port=18080
//   node docs/screenshots/capture.mjs                    # all "ready": true desktop & mobile entries
//   node docs/screenshots/capture.mjs --module sped      # filter by id, section or route substring
//   node docs/screenshots/capture.mjs --desktop          # only 1440x900 entries
//   node docs/screenshots/capture.mjs --mobile           # only 390x844 entries
//   node docs/screenshots/capture.mjs sign-in role-editor
//   node docs/screenshots/capture.mjs --list             # print the manifest table and exit
//
// BASE_URL (default http://127.0.0.1:18080) is the server address; each context sends X-Forwarded-Host
// for its district, matching the conformance suite.
//
// Exit codes: 0 every requested screenshot saved, 1 at least one capture failed, 2 setup/usage problem.

import { createRequire } from 'node:module';
import { mkdirSync, readFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const REPO = resolve(HERE, '..', '..');
const BASE_URL = (process.env.BASE_URL ?? 'http://127.0.0.1:18080').replace(/\/+$/, '');

const args = process.argv.slice(2);
const manifest = JSON.parse(readFileSync(join(HERE, 'manifest.json'), 'utf8'));
const shots = manifest.screenshots;

if (args.includes('-h') || args.includes('--help')) {
  console.log(`Usage: node docs/screenshots/capture.mjs [options] [shot-id...]

Options:
  --list              Print all manifest entries (status, id, viewport, persona, route) and exit
  --module <filter>   Capture ready entries matching id, section or route substring
  --desktop           Restrict to desktop (1440x900) entries
  --mobile            Restrict to mobile (390x844) entries
  -h, --help          Show this help text`);
  process.exit(0);
}

if (args.includes('--list')) {
  for (const s of shots) {
    const vp = `${s.viewport.width}x${s.viewport.height}`;
    console.log(
      `${s.ready ? 'ready  ' : 'pending'}  ${s.id.padEnd(26)} ${vp.padEnd(10)} ${s.persona.padEnd(22)} ${s.route}`,
    );
  }
  const readyCount = shots.filter((s) => s.ready).length;
  console.log(`\n${readyCount} ready / ${shots.length} total screenshots in manifest.json.`);
  process.exit(0);
}

let moduleFilter = null;
const wanted = [];
for (let i = 0; i < args.length; i++) {
  const a = args[i];
  if (a === '--module') {
    moduleFilter = (args[++i] ?? '').trim().toLowerCase();
    if (!moduleFilter) {
      console.error('--module requires a filter value (e.g. --module sped).');
      process.exit(2);
    }
  } else if (a.startsWith('--module=')) {
    moduleFilter = a.slice('--module='.length).trim().toLowerCase();
  } else if (a === '--desktop' || a === '--mobile') {
    // handled below
  } else if (a.startsWith('-')) {
    console.error(`Unknown option: ${a}. Run with --help for usage.`);
    process.exit(2);
  } else {
    wanted.push(a);
  }
}

const onlyDesktop = args.includes('--desktop');
const onlyMobile = args.includes('--mobile');

const unknown = wanted.filter((id) => !shots.some((s) => s.id === id));
if (unknown.length) {
  console.error(`Unknown screenshot id(s): ${unknown.join(', ')}. Run with --list to see them.`);
  process.exit(2);
}

let queue = wanted.length ? shots.filter((s) => wanted.includes(s.id)) : shots.filter((s) => s.ready);
if (moduleFilter) {
  queue = queue.filter(
    (s) =>
      s.id.toLowerCase().includes(moduleFilter) ||
      (s.section ?? '').toLowerCase().includes(moduleFilter) ||
      s.route.toLowerCase().includes(moduleFilter),
  );
}
if (onlyDesktop && !onlyMobile) {
  queue = queue.filter((s) => s.viewport.width === 1440 && s.viewport.height === 900);
} else if (onlyMobile && !onlyDesktop) {
  queue = queue.filter((s) => s.viewport.width === 390 && s.viewport.height === 844);
}

if (!queue.length) {
  console.error('No screenshots matched the requested filter.');
  process.exit(2);
}

for (const s of queue.filter((q) => !q.ready)) {
  console.warn(`warning: ${s.id} is marked ready=false (${s.notes ?? 'see manifest'}); attempting anyway.`);
}

let chromium;
try {
  const requireFromSuite = createRequire(join(REPO, 'conformance', 'playwright', 'package.json'));
  ({ chromium } = requireFromSuite('@playwright/test'));
} catch (e) {
  console.error('Could not load @playwright/test from conformance/playwright.');
  console.error('Run: (cd conformance/playwright && npm ci && npx playwright install chromium)');
  console.error(String(e.message ?? e));
  process.exit(2);
}

try {
  const health = await fetch(`${BASE_URL}/healthz`);
  if (!health.ok) throw new Error(`GET /healthz answered ${health.status}`);
} catch (e) {
  console.error(`hydrogen-app is not answering at ${BASE_URL}: ${e.message ?? e}`);
  console.error('Start it with --spring.profiles.active=conformance --server.port=18080, or set BASE_URL.');
  process.exit(2);
}

/**
 * Signs in as `email` using the 1-click "Development sign-in" buttons on /sign-in (rendered by
 * ConformanceDevSignInController under @Profile("conformance")), falling back to the Development
 * sign-in email form or the /_conformance/otp inbox if needed.
 */
async function signIn(page, email) {
  const resp = await page.goto(`${BASE_URL}/sign-in`, { waitUntil: 'load' });
  if (!resp || resp.status() !== 200) throw new Error(`GET /sign-in answered ${resp?.status()}`);

  const devSection = page.locator('section.dev-sign-in');
  if ((await devSection.count()) > 0) {
    // 1. Prefer the exact 1-click role button matching the persona's hidden email input.
    const roleButton = devSection.locator(
      `form:has(input[name="email"][value="${email}"]) button.dev-sign-in__role`,
    );
    if ((await roleButton.count()) > 0) {
      await Promise.all([page.waitForLoadState('load'), roleButton.first().click()]);
      if (page.url().includes('/sign-in')) {
        throw new Error(`1-click Development sign-in for ${email} remained on ${page.url()}`);
      }
      return;
    }

    // 2. Otherwise use the Development sign-in quick email box.
    const devEmailForm = devSection.locator('form.dev-sign-in__email');
    if ((await devEmailForm.count()) > 0) {
      await devEmailForm.locator('input[name="email"]').fill(email);
      await Promise.all([page.waitForLoadState('load'), devEmailForm.locator('button[type="submit"]').click()]);
      if (page.url().includes('/sign-in')) {
        throw new Error(`Development email sign-in for ${email} remained on ${page.url()}`);
      }
      return;
    }
  }

  // 3. Fallback: standard email OTP form + conformance OTP inbox.
  const emailForm = page.locator('form[action="/sign-in/email"]');
  await emailForm.locator('input[name="email"]').fill(email);
  await Promise.all([page.waitForLoadState('load'), emailForm.locator('button[type="submit"]').click()]);

  const otp = await page.context().request.get(`${BASE_URL}/_conformance/otp?email=${encodeURIComponent(email)}`);
  if (otp.status() !== 200) {
    throw new Error(`GET /_conformance/otp answered ${otp.status()} (is --spring.profiles.active=conformance active?)`);
  }
  const code = (await otp.text()).trim();

  const verifyForm = page.locator('form[action="/sign-in/email/verify"]');
  await verifyForm.locator('input[name="code"]').fill(code);
  await Promise.all([page.waitForLoadState('load'), verifyForm.locator('button[type="submit"]').click()]);
  if (page.url().includes('/sign-in')) {
    throw new Error(`OTP sign-in as ${email} did not complete (still on ${page.url()})`);
  }
}

const browser = await chromium.launch();
const sessions = new Map(); // `${host}|${persona}` -> Playwright storageState
let failures = 0;
mkdirSync(HERE, { recursive: true });

async function storageFor(host, persona) {
  if (persona === 'anonymous') return undefined;
  const key = `${host}|${persona}`;
  if (!sessions.has(key)) {
    const ctx = await browser.newContext({
      viewport: { width: 1440, height: 900 },
      extraHTTPHeaders: { 'X-Forwarded-Host': host },
    });
    const page = await ctx.newPage();
    await signIn(page, persona);
    sessions.set(key, await ctx.storageState());
    await ctx.close();
  }
  return sessions.get(key);
}

for (const shot of queue) {
  const out = join(HERE, `${shot.id}.png`);
  let ctx;
  try {
    const host = shot.host ?? manifest.defaults.host;
    const storageState = await storageFor(host, shot.persona);
    const isMobile = shot.viewport.width <= 480;
    ctx = await browser.newContext({
      viewport: { width: shot.viewport.width, height: shot.viewport.height },
      deviceScaleFactor: 1,
      isMobile,
      hasTouch: isMobile,
      extraHTTPHeaders: { 'X-Forwarded-Host': host },
      storageState,
    });
    if (shot.cookies?.length) {
      await ctx.addCookies(
        shot.cookies.map((c) => ({ name: c.name, value: String(c.value), url: BASE_URL })),
      );
    }
    const page = await ctx.newPage();
    const resp = await page.goto(`${BASE_URL}${shot.route}`, { waitUntil: 'load' });
    const status = resp?.status() ?? 0;
    if (status >= 400) throw new Error(`GET ${shot.route} answered ${status}`);
    if (shot.persona !== 'anonymous' && page.url().includes('/sign-in')) {
      throw new Error('redirected back to /sign-in');
    }
    // Wait on load + web fonts rather than networkidle because /events/stream SSE stays open intentionally.
    await page.evaluate(() => document.fonts?.ready);
    await page.waitForTimeout(250);
    await page.screenshot({ path: out, fullPage: false });
    const vp = `${shot.viewport.width}x${shot.viewport.height}`;
    console.log(`saved   ${shot.id.padEnd(26)} ${vp.padEnd(10)} -> docs/screenshots/${shot.id}.png`);
  } catch (e) {
    failures++;
    console.error(`FAILED  ${shot.id.padEnd(26)} ${e.message ?? e}`);
  } finally {
    await ctx?.close();
  }
}

await browser.close();
console.log(`\n${queue.length - failures} of ${queue.length} screenshots saved.`);
process.exit(failures ? 1 : 0);
