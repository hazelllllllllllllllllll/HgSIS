import AxeBuilder from '@axe-core/playwright';
import { expect, test } from '@playwright/test';
import type { BrowserContext, Page } from '@playwright/test';
import {
  BANNED_WORDS,
  BASE_URL,
  DISTRICT_A,
  DISTRICT_B,
  districtContext,
  signInBrowser,
} from '../helpers/auth';

const BLUR_COOKIE = 'hydrogen_privacy_blur';
const ALL_STUDENT_LAST_NAMES = ['Hernandez', 'Plainwell', 'Brooks', 'Patel', 'Solheim'];

async function assertCleanPage(page: Page, context: BrowserContext, label: string, extraAssets: string[] = []): Promise<void> {
  const axe = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21aa']).analyze();
  expect(axe.violations, `${label} axe violations:\n${JSON.stringify(axe.violations, null, 2)}`).toEqual([]);

  const printed: string[] = [await page.locator('body').innerText(), await page.content()];
  for (const asset of ['/css/b3c.css', '/css/students.css', '/js/hydrogen_shell.js', ...extraAssets]) {
    const resp = await context.request.get(asset);
    expect(resp.status(), `${label} asset ${asset}`).toBe(200);
    const body = await resp.text();
    printed.push(body);
    if (asset.endsWith('.css')) {
      for (const m of body.matchAll(/@import url\("([^"]+)"\)/g)) {
        const imported = new URL(m[1], new URL(asset, BASE_URL)).pathname;
        const importedResp = await context.request.get(imported);
        expect(importedResp.status(), imported).toBe(200);
        printed.push(await importedResp.text());
      }
    }
  }
  const combined = printed.join('\n').toLowerCase();
  for (const word of BANNED_WORDS) {
    expect(combined, `${label} banned word "${word}"`).not.toContain(word.toLowerCase());
  }
}

test('1. Smart Home (/home) for Teacher and Clerk: To-Dos, CSRF dismiss & restore, zero student names, WCAG AA & zero banned words', async ({ browser }) => {
  // Teacher Smart Home
  const teacherCtx = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const teacherPage = await teacherCtx.newPage();
  await signInBrowser(teacherPage, 'teacher.a@a.test');

  // Root redirect sends signed-in users straight to /home
  expect(teacherPage.url()).toContain('/home');
  await expect(teacherPage.locator('#teacher-now')).toBeVisible();
  await expect(teacherPage.locator('#todos')).toBeVisible();

  // Live shell navigation links exist
  await expect(teacherPage.locator('[data-b3c-tabstrip] a[href="/students"]')).toBeVisible();
  await expect(teacherPage.locator('[data-b3c-tabstrip] a[href="/attendance/clerk"]')).toBeVisible();
  await expect(teacherPage.locator('[data-b3c-tabstrip] a[href="/scheduling"]')).toBeVisible();
  await expect(teacherPage.locator('[data-b3c-tabstrip] a[href="/district/roles"]')).toBeVisible();

  const teacherHtml = await teacherPage.content();
  for (const lastName of ALL_STUDENT_LAST_NAMES) {
    expect(teacherHtml, `teacher /home must not leak ${lastName}`).not.toContain(lastName);
  }
  await assertCleanPage(teacherPage, teacherCtx, 'teacher /home');

  // Teacher dismiss & restore a To-Do with CSRF
  const teacherDismissForm = teacherPage.locator('#todos form[action$="/dismiss"]').filter({
    has: teacherPage.locator('input[name="snooze"][value="false"]'),
  }).first();
  await expect(teacherDismissForm).toBeVisible();
  const dismissAction = await teacherDismissForm.getAttribute('action');
  expect(dismissAction).toBeTruthy();

  // Forged POST without CSRF token must fail with 403
  const forged = await teacherCtx.request.post(dismissAction!, { form: { snooze: 'false' } });
  expect(forged.status()).toBe(403);

  await Promise.all([
    teacherPage.waitForURL(/notice=dismissed/),
    teacherDismissForm.locator('button[type="submit"]').click(),
  ]);
  await expect(teacherPage.locator('[role="status"]')).toBeVisible();

  // Reveal dismissed items and restore
  await teacherPage.locator('#todos a[href="/home?showDismissed=true"]').click();
  await teacherPage.waitForURL(/showDismissed=true/);
  const restoreBtn = teacherPage.locator('#todos form[action$="/restore"] button[type="submit"]').first();
  await expect(restoreBtn).toBeVisible();
  await Promise.all([
    teacherPage.waitForURL(/notice=restored/),
    restoreBtn.click(),
  ]);
  await teacherCtx.close();

  // Clerk Smart Home
  const clerkCtx = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const clerkPage = await clerkCtx.newPage();
  await signInBrowser(clerkPage, 'clerk.a@a.test');
  expect(clerkPage.url()).toContain('/home');
  await expect(clerkPage.locator('#staff-today')).toBeVisible();
  await expect(clerkPage.locator('#todos')).toBeVisible();

  const clerkHtml = await clerkPage.content();
  for (const lastName of ALL_STUDENT_LAST_NAMES) {
    expect(clerkHtml, `clerk /home must not leak ${lastName}`).not.toContain(lastName);
  }
  await assertCleanPage(clerkPage, clerkCtx, 'clerk /home');

  // Clerk dismiss & restore To-Do
  const clerkDismissForm = clerkPage.locator('#todos form[action$="/dismiss"]').filter({
    has: clerkPage.locator('input[name="snooze"][value="false"]'),
  }).first();
  await expect(clerkDismissForm).toBeVisible();
  await Promise.all([
    clerkPage.waitForURL(/notice=dismissed/),
    clerkDismissForm.locator('button[type="submit"]').click(),
  ]);
  await clerkPage.locator('#todos a[href="/home?showDismissed=true"]').click();
  await clerkPage.waitForURL(/showDismissed=true/);
  await Promise.all([
    clerkPage.waitForURL(/notice=restored/),
    clerkPage.locator('#todos form[action$="/restore"] button[type="submit"]').first().click(),
  ]);
  await clerkCtx.close();
});

test('2. Scheduling (/scheduling, section roster, /students/1/schedule) & cross-campus/tenant isolation with WCAG AA', async ({ browser }) => {
  const ctx = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const page = await ctx.newPage();
  await signInBrowser(page, 'registrar.a@a.test');

  // Master schedule renders District A sections and never District B's SCI7
  const schedResp = await page.goto('/scheduling');
  expect(schedResp?.status()).toBe(200);
  await expect(page.locator('main')).toContainText('ALG2');
  await expect(page.locator('main')).toContainText('ROBOT1');
  await expect(page.locator('main')).not.toContainText('SCI7');
  await assertCleanPage(page, ctx, '/scheduling');

  // Open ALG2 section roster
  const algRosterLink = page.locator('main table tbody tr', { hasText: 'ALG2' }).locator('a[href^="/scheduling/sections/"]').first();
  await expect(algRosterLink).toBeVisible();
  await algRosterLink.click();
  await page.waitForURL(/\/scheduling\/sections\/\d+/);
  await expect(page.locator('main')).toContainText('Hernandez, Maya');
  await assertCleanPage(page, ctx, 'section roster');

  // Open student 1 schedule and verify record tree jumps between Schedule and Attendance
  const stuSchedResp = await page.goto('/students/1/schedule');
  expect(stuSchedResp?.status()).toBe(200);
  await expect(page.locator('main')).toContainText('ALG2');
  await expect(page.locator('main')).toContainText('ROBOT1');
  await assertCleanPage(page, ctx, '/students/1/schedule');

  const attTabLink = page.locator('[data-b3c-tree] a[href^="/students/1/attendance"]');
  await expect(attTabLink).toBeVisible();
  await attTabLink.click();
  await page.waitForURL(/\/students\/1\/attendance/);
  await expect(page.locator('main')).toContainText('ALG2');
  await expect(page.locator('[data-b3c-tree] a[href="/students/1/schedule"]')).toBeVisible();
  await assertCleanPage(page, ctx, '/students/1/attendance');

  // Remember the hosted ROBOT1 section URL for cross-campus verification
  await page.goto('/scheduling');
  const hostedHref = await page
    .locator('main table tbody tr', { hasText: 'ROBOT1' })
    .locator('a[href^="/scheduling/sections/"]')
    .first()
    .getAttribute('href');
  expect(hostedHref).toBeTruthy();
  await ctx.close();

  // Cross-campus FERPA boundary: host registrar can view hosted ROBOT1 roster without student record/schedule links
  const hostCtx = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const hostPage = await hostCtx.newPage();
  await signInBrowser(hostPage, 'host.registrar@a.test');
  const hostedRosterResp = await hostPage.goto(hostedHref!);
  expect(hostedRosterResp?.status()).toBe(200);
  await expect(hostPage.locator('main')).toContainText('Hernandez, Maya');
  const hostedHtml = await hostPage.content();
  expect(hostedHtml).not.toContain('/students/1/record');
  expect(hostedHtml).not.toContain('/students/1/schedule');
  expect((await hostPage.goto('/students/1/record'))?.status()).toBe(403);
  expect((await hostPage.goto('/students/1/schedule'))?.status()).toBe(403);
  await hostCtx.close();

  // Cross-district isolation: District B sees SCI7 and never District A's ALG2
  const ctxB = await districtContext(browser, DISTRICT_B, { viewport: { width: 1280, height: 800 } });
  const pageB = await ctxB.newPage();
  await signInBrowser(pageB, 'admin@b.test');
  expect((await pageB.goto('/scheduling'))?.status()).toBe(200);
  await expect(pageB.locator('main')).toContainText('SCI7');
  await expect(pageB.locator('main')).not.toContainText('ALG2');
  await ctxB.close();
});

test('3. Teacher Attendance (/attendance/sections/{id}): desktop keyboard/click submit, 390px >=44px targets, and no-JS Privacy Blur byte 1', async ({ browser }) => {
  // Desktop flow: teacher opens first section from /home, marks Noor Plainwell Tardy via keyboard, submits
  const desktopCtx = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const desktopPage = await desktopCtx.newPage();
  await signInBrowser(desktopPage, 'teacher.a@a.test');

  const sectionLink = desktopPage.locator('#teacher-now a[href^="/attendance/sections/"]').first();
  await expect(sectionLink).toBeVisible();
  const sectionPath = await sectionLink.getAttribute('href');
  expect(sectionPath).toMatch(/^\/attendance\/sections\/\d+/);

  await sectionLink.click();
  await desktopPage.waitForURL(/\/attendance\/sections\/\d+/);
  await expect(desktopPage.locator('[data-attendance-sheet]')).toBeVisible();
  await expect(desktopPage.locator('[data-attendance-row]')).toHaveCount(2);
  await assertCleanPage(desktopPage, desktopCtx, 'teacher attendance sheet', ['/js/attendance_grid.js']);

  // Mark student 1 Present via click and student 2 Tardy via keyboard shortcut 'T'
  const row1 = desktopPage.locator('[data-attendance-row][data-student-id="1"]');
  const row2 = desktopPage.locator('[data-attendance-row][data-student-id="2"]');
  await row1.locator('[data-code-option="P"]').click();
  await row2.focus();
  await desktopPage.keyboard.press('t');
  await expect(row2.locator('input[type="radio"][value="T"]')).toBeChecked();

  await Promise.all([
    desktopPage.waitForResponse((r) => r.request().method() === 'POST' && r.status() === 303),
    desktopPage.locator('[data-attendance-submit]').click(),
  ]);
  await expect(desktopPage.locator('[role="status"]')).toBeVisible();
  await expect(desktopPage.locator('main')).toContainText('Submitted');
  await desktopCtx.close();

  // 390x844 mobile viewport: zero horizontal overflow and >= 44x44 px mark buttons
  const mobileCtx = await districtContext(browser, DISTRICT_A, {
    viewport: { width: 390, height: 844 },
    deviceScaleFactor: 3,
    hasTouch: true,
    isMobile: true,
  });
  const mobilePage = await mobileCtx.newPage();
  await signInBrowser(mobilePage, 'teacher.a@a.test');
  const mobileResp = await mobilePage.goto(sectionPath!);
  expect(mobileResp?.status()).toBe(200);

  const scrollWidth = await mobilePage.evaluate(() => document.documentElement.scrollWidth);
  expect(scrollWidth, '390px attendance sheet overflow').toBeLessThanOrEqual(390);

  const codeOptions = mobilePage.locator('[data-code-option]');
  const optionCount = await codeOptions.count();
  expect(optionCount).toBeGreaterThanOrEqual(3);
  for (let i = 0; i < optionCount; i++) {
    const box = await codeOptions.nth(i).boundingBox();
    expect(box, `code option #${i}`).not.toBeNull();
    expect(box!.width, `code option #${i} width >= 44px`).toBeGreaterThanOrEqual(44);
    expect(box!.height, `code option #${i} height >= 44px`).toBeGreaterThanOrEqual(44);
  }
  await mobileCtx.close();

  // Privacy Blur on byte 1 with JavaScript disabled
  const blurCtx = await districtContext(browser, DISTRICT_A, { javaScriptEnabled: false });
  const blurPage = await blurCtx.newPage();
  await signInBrowser(blurPage, 'teacher.a@a.test');
  await blurCtx.addCookies([{ name: BLUR_COOKIE, value: '1', url: BASE_URL }]);

  const blurResp = await blurPage.goto(sectionPath!);
  expect(blurResp?.status()).toBe(200);
  const rawHtml = await blurResp!.text();
  expect(rawHtml).toContain('is-privacy-blurred');
  expect(rawHtml).toContain('data-pii-blur');
  expect(rawHtml).toMatch(/<body[^>]*class="[^"]*is-privacy-blurred/);

  const filter = await blurPage.locator('[data-attendance-row] [data-pii-blur]').first().evaluate(
    (el) => getComputedStyle(el).filter,
  );
  expect(filter).toContain('blur');
  await blurCtx.close();
});

test('4. Clerk Attendance (/attendance/clerk & /attendance/excuses): clerk lock survives teacher resubmit, excuse queue & WCAG AA', async ({ browser }) => {
  // Clerk opens /attendance/clerk and records a locked 'E' (Excused) mark for student 1 (Maya Hernandez)
  const clerkCtx = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const clerkPage = await clerkCtx.newPage();
  await signInBrowser(clerkPage, 'clerk.a@a.test');

  const deskResp = await clerkPage.goto('/attendance/clerk');
  expect(deskResp?.status()).toBe(200);
  await assertCleanPage(clerkPage, clerkCtx, '/attendance/clerk');

  const clerkForm = clerkPage.locator('form[action="/attendance/clerk/mark"]');
  await clerkForm.locator('#cm-student').selectOption('1');
  await clerkForm.locator('#cm-code').selectOption('E');
  await clerkForm.locator('#cm-comment').fill('Medical clinic visit');
  await expect(clerkForm.locator('#cm-lock')).toBeChecked();
  await Promise.all([
    clerkPage.waitForResponse((r) => r.request().method() === 'POST' && r.status() === 303),
    clerkForm.locator('button[type="submit"]').click(),
  ]);
  await expect(clerkPage.locator('[role="status"]')).toBeVisible();

  // Excuse queue renders seeded pending excuse cleanly with 0 WCAG violations
  const excusesResp = await clerkPage.goto('/attendance/excuses');
  expect(excusesResp?.status()).toBe(200);
  await expect(clerkPage.locator('main table')).toContainText('Maya Hernandez');
  await expect(clerkPage.locator('main table')).toContainText('pending');
  await assertCleanPage(clerkPage, clerkCtx, '/attendance/excuses');
  await clerkCtx.close();

  // Teacher opens ALG2 section and sees Maya Hernandez locked; teacher resubmit does NOT overwrite it
  const teacherCtx = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const teacherPage = await teacherCtx.newPage();
  await signInBrowser(teacherPage, 'teacher.a@a.test');
  const sectionHref = await teacherPage.locator('#teacher-now a[href^="/attendance/sections/"]').first().getAttribute('href');
  expect(sectionHref).toBeTruthy();

  await teacherPage.goto(sectionHref!);
  const lockedRow = teacherPage.locator('[data-attendance-row][data-student-id="1"]');
  await expect(lockedRow).toHaveAttribute('data-locked', 'true');
  await expect(lockedRow.locator('[data-locked-badge]')).toContainText('Locked by Attendance Desk');

  // Resubmit the sheet as teacher (marking Noor Plainwell Present)
  await teacherPage.locator('[data-attendance-row][data-student-id="2"] [data-code-option="P"]').click();
  await Promise.all([
    teacherPage.waitForResponse((r) => r.request().method() === 'POST' && r.status() === 303),
    teacherPage.locator('[data-attendance-submit]').click(),
  ]);
  await expect(teacherPage.locator('[role="status"]')).toBeVisible();
  // Maya Hernandez's row MUST remain locked after teacher resubmit
  await expect(teacherPage.locator('[data-attendance-row][data-student-id="1"] [data-locked-badge]')).toBeVisible();
  await teacherCtx.close();

  // Verify on /students/1/attendance that the locked 'E' mark is still intact (not overwritten by teacher)
  const verifyCtx = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const verifyPage = await verifyCtx.newPage();
  await signInBrowser(verifyPage, 'clerk.a@a.test');
  await verifyPage.goto('/students/1/attendance');
  const todayMarkRow = verifyPage.locator('main table tbody tr', { hasText: 'Locked by Attendance Desk' }).first();
  await expect(todayMarkRow).toContainText('E');
  await expect(todayMarkRow).toContainText('Medical clinic visit');
  await verifyCtx.close();
});
