import AxeBuilder from '@axe-core/playwright';
import { expect, request as pwRequest, test } from '@playwright/test';
import type { Browser, BrowserContext } from '@playwright/test';

const BASE_URL = process.env.BASE_URL ?? 'http://127.0.0.1:8080';
const BASE_PORT = new URL(BASE_URL).port || '80';

const DISTRICT_A = 'district-a.localtest.me';
const DISTRICT_B = 'district-b.localtest.me';
const UNKNOWN = 'unknown.localtest.me';

/** The seeded student 1 of each district: a different person at a different school. */
const STUDENT_A = { name: 'Hernandez, Maya', school: 'Alder Ridge High School', sisId: 'A-1001' };
const STUDENT_B = { name: 'Patel, Devon', school: 'Birchwood Middle School', sisId: 'B-2001' };

/** Words the product must never print. Same list and case-insensitive match as the Java copy test. */
const BANNED = [
  'PowerSchool', 'MISTAR', 'Skyward', 'Infinite Campus', 'Synergy', 'Aeries', 'Metro', 'SharePoint', 'Office', 'Windows',
];

const BLUR_COOKIE = 'hydrogen_privacy_blur';

/** A browser context whose every request, subresources included, names its district by X-Forwarded-Host. */
async function districtContext(
  browser: Browser,
  host: string,
  options: Parameters<Browser['newContext']>[0] = {},
): Promise<BrowserContext> {
  return browser.newContext({
    ...options,
    extraHTTPHeaders: { ...options.extraHTTPHeaders, 'X-Forwarded-Host': host },
  });
}

test('renders B3-C desktop shell with zero WCAG 2.1 AA violations and zero banned trademarks', async ({ browser }) => {
  const context = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const page = await context.newPage();
  const response = await page.goto('/students/1');

  expect(response?.status()).toBe(200);
  // Student data is never cached by a browser or a shared cache, and varies with the Privacy Blur cookie.
  const headers = response!.headers();
  expect(headers['cache-control']).toBe('private, no-store');
  expect(headers['vary']).toContain('Cookie');

  // The workstation: command bar, folder tabs, record tree, sheet, action rail.
  await expect(page.locator('[data-b3c-shell]')).toBeVisible();
  await expect(page.locator('header')).toBeVisible();
  await expect(page.locator('[data-b3c-tabstrip]')).toBeVisible();
  await expect(page.locator('[data-b3c-tree]')).toBeVisible();
  await expect(page.locator('main h1')).toContainText(STUDENT_A.name);
  await expect(page.locator('[data-b3c-actions]')).toBeVisible();
  await expect(page.locator('[data-quick-jump]')).toBeVisible();

  const axe = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21aa']).analyze();
  expect(axe.violations, JSON.stringify(axe.violations, null, 2)).toEqual([]);

  // Nothing the product prints names another product: the page text, its markup, and what it loads.
  const printed = [await page.locator('body').innerText(), await page.content()];
  for (const asset of ['/css/b3c.css', '/js/hydrogen_shell.js']) {
    const assetResponse = await context.request.get(asset);
    expect(assetResponse.status(), asset).toBe(200);
    printed.push(await assetResponse.text());
  }
  const text = printed.join('\n').toLowerCase();
  for (const word of BANNED) {
    expect(text, `banned word "${word}"`).not.toContain(word.toLowerCase());
  }
  await context.close();
});

test('privacy blur cookie renders blurred PII on byte 1 with JavaScript disabled', async ({ browser }) => {
  const context = await districtContext(browser, DISTRICT_A, { javaScriptEnabled: false });
  await context.addCookies([{ name: BLUR_COOKIE, value: '1', url: BASE_URL }]);
  const page = await context.newPage();
  const response = await page.goto('/students/1');
  expect(response?.status()).toBe(200);

  // The initial HTML itself, before any script could have run (there is none).
  const html = await response!.text();
  expect(html).toContain('is-privacy-blurred');
  expect(html).toContain('data-pii-blur');
  expect(html).toMatch(/<body[^>]*class="[^"]*is-privacy-blurred/);

  await expect(page.locator('body.is-privacy-blurred')).toHaveCount(1);
  expect(await page.locator('[data-pii-blur]').count()).toBeGreaterThan(0);
  // The class does something: the sensitive values are actually blurred on screen.
  const filter = await page.locator('main h1 [data-pii-blur]').evaluate((el) => getComputedStyle(el).filter);
  expect(filter).toContain('blur');

  // Without the cookie the same page is not blurred.
  const plain = await districtContext(browser, DISTRICT_A, { javaScriptEnabled: false });
  const plainPage = await plain.newPage();
  const plainHtml = await (await plainPage.goto('/students/1'))!.text();
  expect(plainHtml).not.toContain('is-privacy-blurred');

  await context.close();
  await plain.close();
});

test('keyboard shortcut focuses Quick Jump without browser hijacking', async ({ browser }) => {
  const context = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const page = await context.newPage();
  await page.goto('/students/1');
  const quickJump = page.locator('[data-quick-jump]');
  await expect(quickJump).not.toBeFocused();

  // Record whether the page claimed the key (preventDefault) after its own handler ran.
  await page.evaluate(() => {
    const w = window as unknown as { __claimed: Record<string, boolean> };
    w.__claimed = {};
    document.addEventListener('keydown', (event) => {
      w.__claimed[event.key + (event.ctrlKey ? '+ctrl' : '')] = event.defaultPrevented;
    });
  });
  const claimed = () =>
    page.evaluate(() => (window as unknown as { __claimed: Record<string, boolean> }).__claimed);

  await page.keyboard.press('Control+k');
  await expect(quickJump).toBeFocused();
  expect((await claimed())['k+ctrl']).toBe(true);

  // Escape hands focus back, then "/" focuses it from the page body.
  await page.keyboard.press('Escape');
  await expect(quickJump).not.toBeFocused();
  await page.keyboard.press('/');
  await expect(quickJump).toBeFocused();
  expect((await claimed())['/']).toBe(true);
  await expect(quickJump).toHaveValue('');

  // Inside the field "/" is just a character: the shortcut must not eat typing.
  await page.keyboard.press('/');
  await expect(quickJump).toHaveValue('/');
  await context.close();
});

test('390px mobile layout has no horizontal overflow and >= 44px primary tap targets', async ({ browser }) => {
  const context = await districtContext(browser, DISTRICT_A, {
    viewport: { width: 390, height: 844 },
    deviceScaleFactor: 3,
    hasTouch: true,
    isMobile: true,
  });
  const page = await context.newPage();
  await page.goto('/students/1');
  await expect(page.locator('main h1')).toContainText(STUDENT_A.name);

  const scrollWidth = await page.evaluate(() => document.documentElement.scrollWidth);
  expect(scrollWidth).toBeLessThanOrEqual(390);

  const targets: Record<string, string> = {
    'Quick Jump input': '[data-quick-jump]',
    'Privacy Blur button': '[data-privacy-blur-toggle] button',
    'Next student link': 'a[rel="next"]',
  };
  for (const [name, selector] of Object.entries(targets)) {
    const box = await page.locator(selector).first().boundingBox();
    expect(box, `${name} is on the page`).not.toBeNull();
    expect(box!.height, `${name} height`).toBeGreaterThanOrEqual(44);
  }
  await context.close();
});

test('two-district host isolation returns distinct students for id 1 and 404 for unknown host', async ({ browser }) => {
  // 1. A literal Host header, as a reverse proxy that does not forward would send it. A fresh request
  //    context: the config's default X-Forwarded-Host would win over Host from this trusted peer.
  const bare = async (host: string) => {
    const api = await pwRequest.newContext({ baseURL: BASE_URL, extraHTTPHeaders: { Host: host } });
    const response = await api.get('/students/1');
    const body = await response.text();
    await api.dispose();
    return { status: response.status(), body };
  };
  const a = await bare(DISTRICT_A);
  const b = await bare(DISTRICT_B);
  const unknown = await bare(UNKNOWN);

  expect(a.status).toBe(200);
  expect(a.body).toContain(STUDENT_A.name);
  expect(a.body).toContain(STUDENT_A.school);
  expect(a.body).not.toContain(STUDENT_B.name);
  expect(b.status).toBe(200);
  expect(b.body).toContain(STUDENT_B.name);
  expect(b.body).toContain(STUDENT_B.school);
  expect(b.body).not.toContain(STUDENT_A.name);
  expect(unknown.status).toBe(404);
  expect(unknown.body).not.toContain(STUDENT_A.name);
  expect(unknown.body).not.toContain(STUDENT_B.name);

  // 2. X-Forwarded-Host from a trusted proxy address picks the district the same way.
  for (const [host, expected, other] of [
    [DISTRICT_A, STUDENT_A, STUDENT_B],
    [DISTRICT_B, STUDENT_B, STUDENT_A],
  ] as const) {
    const context = await districtContext(browser, host);
    const page = await context.newPage();
    const response = await page.goto('/students/1');
    expect(response?.status(), host).toBe(200);
    await expect(page.locator('main h1')).toContainText(expected.name);
    await expect(page.locator('body')).not.toContainText(other.name);
    await context.close();
  }
  const forwardedUnknown = await districtContext(browser, UNKNOWN);
  expect((await (await forwardedUnknown.newPage()).goto('/students/1'))?.status()).toBe(404);
  await forwardedUnknown.close();

  // 3. The browser itself under each real host name: a genuine Host header, and no forwarded one.
  const realHost = async (host: string) => {
    const context = await browser.newContext({ extraHTTPHeaders: {} });
    const page = await context.newPage();
    const response = await page.goto(`http://${host}:${BASE_PORT}/students/1`);
    const result = { status: response!.status(), text: await page.locator('body').innerText() };
    await context.close();
    return result;
  };
  const browserA = await realHost(DISTRICT_A);
  const browserB = await realHost(DISTRICT_B);
  const browserUnknown = await realHost(UNKNOWN);
  expect(browserA.status).toBe(200);
  expect(browserA.text).toContain(STUDENT_A.name);
  expect(browserA.text).not.toContain(STUDENT_B.name);
  expect(browserB.status).toBe(200);
  expect(browserB.text).toContain(STUDENT_B.name);
  expect(browserB.text).not.toContain(STUDENT_A.name);
  expect(browserUnknown.status).toBe(404);
});

test('student profile HTTP p95 stays under 200ms over 20 warm requests', async () => {
  const api = await pwRequest.newContext({
    baseURL: BASE_URL,
    extraHTTPHeaders: { 'X-Forwarded-Host': DISTRICT_A },
  });

  // Warm the connection pool, the template and the JIT; none of these count.
  for (let i = 0; i < 5; i++) {
    expect((await api.get('/students/1')).status()).toBe(200);
  }

  const millis: number[] = [];
  for (let i = 0; i < 20; i++) {
    const started = performance.now();
    const response = await api.get('/students/1');
    await response.body();
    millis.push(performance.now() - started);
    expect(response.status()).toBe(200);
  }
  await api.dispose();

  // Nearest-rank p95 of 20 samples is the 19th smallest.
  const sorted = [...millis].sort((x, y) => x - y);
  const p95 = sorted[Math.ceil(0.95 * sorted.length) - 1];
  const p50 = sorted[Math.ceil(0.5 * sorted.length) - 1];
  console.log(`student profile latency over ${sorted.length} warm requests: ` +
    `p50=${p50.toFixed(1)}ms p95=${p95.toFixed(1)}ms max=${sorted[sorted.length - 1].toFixed(1)}ms`);
  expect(p95).toBeLessThan(200);
});
