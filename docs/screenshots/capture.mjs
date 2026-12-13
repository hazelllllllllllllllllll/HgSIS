#!/usr/bin/env node
// Captures the documentation screenshots listed in docs/screenshots/manifest.json.
//
// Needs a running hydrogen-app started with the conformance profile (it seeds district-a and serves the
// /_conformance/otp inbox that stands in for email), and the Playwright package from
// conformance/playwright:
//
//   (cd conformance/playwright && npm ci && npx playwright install chromium)
//   java -jar hydrogen-app/build/libs/hydrogen-app-0.1.0-SNAPSHOT.jar \
//       --spring.profiles.active=conformance --server.port=18080
//   node docs/screenshots/capture.mjs                 # every entry with "ready": true
//   node docs/screenshots/capture.mjs sign-in role-editor   # only these ids
//   node docs/screenshots/capture.mjs --list          # show the manifest and exit
//
// BASE_URL (default http://127.0.0.1:18080) is an address, not a district host name. Every request names
// its district with X-Forwarded-Host, which hydrogen-app believes only from a trusted proxy address
// (loopback by default), exactly as the conformance suite does.
//
// Exit codes: 0 every requested screenshot saved, 1 at least one failed, 2 setup problem.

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

if (args.includes('--list') || args.includes('-h') || args.includes('--help')) {
  for (const s of shots) {
    const vp = `${s.viewport.width}x${s.viewport.height}`;
    console.log(`${s.ready ? 'ready  ' : 'pending'}  ${s.id.padEnd(22)} ${vp.padEnd(9)} ${s.persona.padEnd(20)} ${s.route}`);
  }
  process.exit(0);
}

const wanted = args.filter((a) => !a.startsWith('-'));
const unknown = wanted.filter((id) => !shots.some((s) => s.id === id));
if (unknown.length) {
  console.error(`Unknown screenshot id(s): ${unknown.join(', ')}. Run with --list to see them.`);
  process.exit(2);
}
const queue = wanted.length ? shots.filter((s) => wanted.includes(s.id)) : shots.filter((s) => s.ready);
for (const s of queue.filter((q) => !q.ready)) {
  console.warn(`warning: ${s.id} is not ready (${s.notes ?? 'see manifest'}); trying anyway because it was named.`);
}

// The Playwright package lives in conformance/playwright, not beside this script, so resolve it from there.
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

/** Signs in through the real email-code form, reading the code from the conformance inbox. */
async function signIn(page, email) {
  const resp = await page.goto(`${BASE_URL}/sign-in`);
  if (!resp || resp.status() !== 200) throw new Error(`GET /sign-in answered ${resp?.status()}`);
  const emailForm = page.locator('form[action="/sign-in/email"]');
  await emailForm.locator('input[name="email"]').fill(email);
  await Promise.all([page.waitForLoadState('load'), emailForm.locator('button[type="submit"]').click()]);

  const otp = await page.context().request.get(`${BASE_URL}/_conformance/otp?email=${encodeURIComponent(email)}`);
  if (otp.status() !== 200) throw new Error(`GET /_conformance/otp answered ${otp.status()} (is the conformance profile on?)`);
  const code = (await otp.text()).trim();

  const verifyForm = page.locator('form[action="/sign-in/email/verify"]');
  await verifyForm.locator('input[name="code"]').fill(code);
  await Promise.all([page.waitForLoadState('load'), verifyForm.locator('button[type="submit"]').click()]);
  if (page.url().includes('/sign-in')) throw new Error(`sign-in as ${email} did not finish (still on ${page.url()})`);
}

const browser = await chromium.launch();
const sessions = new Map(); // `${host}|${persona}` -> storage state
let failures = 0;
mkdirSync(HERE, { recursive: true });

async function storageFor(host, persona) {
  const key = `${host}|${persona}`;
  if (persona === 'anonymous') return undefined;
  if (!sessions.has(key)) {
    const ctx = await browser.newContext({ extraHTTPHeaders: { 'X-Forwarded-Host': host } });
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
    ctx = await browser.newContext({
      viewport: { width: shot.viewport.width, height: shot.viewport.height },
      deviceScaleFactor: 1,
      extraHTTPHeaders: { 'X-Forwarded-Host': host },
      storageState,
    });
    if (shot.cookies?.length) {
      // Cookies belong to the address the browser actually talks to (BASE_URL), not the forwarded host.
      await ctx.addCookies(shot.cookies.map((c) => ({ name: c.name, value: String(c.value), url: BASE_URL })));
    }
    const page = await ctx.newPage();
    const resp = await page.goto(`${BASE_URL}${shot.route}`, { waitUntil: 'load' });
    const status = resp?.status() ?? 0;
    if (status >= 400) throw new Error(`GET ${shot.route} answered ${status}`);
    if (shot.persona !== 'anonymous' && page.url().includes('/sign-in')) throw new Error('was sent back to /sign-in');
    // 'load' rather than 'networkidle': a page holding an /events/stream connection never goes idle.
    await page.evaluate(() => document.fonts?.ready);
    await page.waitForTimeout(250);
    await page.screenshot({ path: out, fullPage: false });
    console.log(`saved   ${shot.id.padEnd(22)} -> docs/screenshots/${shot.id}.png`);
  } catch (e) {
    failures++;
    console.error(`FAILED  ${shot.id.padEnd(22)} ${e.message ?? e}`);
  } finally {
    await ctx?.close();
  }
}

await browser.close();
console.log(`\n${queue.length - failures} of ${queue.length} screenshots saved.`);
process.exit(failures ? 1 : 0);
