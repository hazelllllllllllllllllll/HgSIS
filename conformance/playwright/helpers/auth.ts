import { expect } from '@playwright/test';
import type { APIRequestContext, Browser, BrowserContext, Page } from '@playwright/test';

export const BASE_URL = process.env.BASE_URL ?? 'http://127.0.0.1:8080';
export const BASE_PORT = new URL(BASE_URL).port || '80';

export const DISTRICT_A = 'district-a.localtest.me';
export const DISTRICT_B = 'district-b.localtest.me';
export const UNKNOWN = 'unknown.localtest.me';

/** Words the product must never print. Same list and case-insensitive match as the Java copy test. */
export const BANNED_WORDS = [
  'PowerSchool', 'MISTAR', 'Skyward', 'Infinite Campus', 'Synergy', 'Aeries', 'Metro', 'SharePoint', 'Office', 'Windows',
];

/** A browser context whose every request, subresources included, names its district by X-Forwarded-Host. */
export async function districtContext(
  browser: Browser,
  host: string,
  options: Parameters<Browser['newContext']>[0] = {},
): Promise<BrowserContext> {
  return browser.newContext({
    ...options,
    extraHTTPHeaders: { ...options.extraHTTPHeaders, 'X-Forwarded-Host': host },
  });
}

/** Extract the hidden CSRF token from a rendered HTML page. */
export function extractCsrf(html: string): string {
  const match = html.match(/name="_csrf"[^>]*value="([^"]+)"/);
  expect(match, 'expected hidden _csrf input in HTML').not.toBeNull();
  return match![1];
}

/**
 * Signs a Playwright Page in through the real HTML email-OTP + CSRF flow (works even with JavaScript disabled).
 * If {@code origin} is provided (e.g. {@code http://district-a.localtest.me:8080}), navigates with that real origin
 * instead of relative paths.
 */
export async function signInBrowser(page: Page, email: string, origin = ''): Promise<void> {
  const signInUrl = `${origin}/sign-in`;
  const resp = await page.goto(signInUrl);
  expect(resp?.status(), `GET ${signInUrl}`).toBe(200);

  const emailForm = page.locator('form[action="/sign-in/email"]');
  await emailForm.locator('input[name="email"]').fill(email);
  await Promise.all([
    page.waitForLoadState('load'),
    emailForm.locator('button[type="submit"]').click(),
  ]);

  const otpUrl = `${origin}/_conformance/otp?email=${encodeURIComponent(email)}`;
  const otpResp = await page.context().request.get(otpUrl);
  expect(otpResp.status(), `GET ${otpUrl}`).toBe(200);
  const code = (await otpResp.text()).trim();
  expect(code).toMatch(/^\d{6}$/);

  const verifyForm = page.locator('form[action="/sign-in/email/verify"]');
  await verifyForm.locator('input[name="code"]').fill(code);
  await Promise.all([
    page.waitForLoadState('load'),
    verifyForm.locator('button[type="submit"]').click(),
  ]);
  expect(page.url()).not.toContain('/sign-in');
}

/**
 * Signs an APIRequestContext in through the real email-OTP + CSRF flow so subsequent requests carry a real
 * SQL Server backed {@code HYDROGEN_SESSION} cookie.
 */
export async function signInApi(api: APIRequestContext, email: string): Promise<void> {
  const signIn = await api.get('/sign-in', { headers: { Accept: 'text/html' } });
  expect(signIn.status(), 'GET /sign-in').toBe(200);
  const csrf1 = extractCsrf(await signIn.text());

  const reqCode = await api.post('/sign-in/email', {
    headers: { Accept: 'text/html' },
    form: { _csrf: csrf1, email },
  });
  expect(reqCode.status(), 'POST /sign-in/email').toBe(200);
  const csrf2 = extractCsrf(await reqCode.text());

  const otpResp = await api.get(`/_conformance/otp?email=${encodeURIComponent(email)}`);
  expect(otpResp.status(), 'GET /_conformance/otp').toBe(200);
  const code = (await otpResp.text()).trim();
  expect(code).toMatch(/^\d{6}$/);

  const verify = await api.post('/sign-in/email/verify', {
    headers: { Accept: 'text/html' },
    form: { _csrf: csrf2, email, code },
    maxRedirects: 0,
  });
  expect(verify.status(), 'POST /sign-in/email/verify').toBe(302);
}
