import AxeBuilder from '@axe-core/playwright';
import { expect, request as pwRequest, test } from '@playwright/test';
import {
  BANNED_WORDS,
  BASE_URL,
  DISTRICT_A,
  DISTRICT_B,
  districtContext,
  signInApi,
  signInBrowser,
} from '../helpers/auth';

test('1. anonymous /students redirects to /sign-in; real sign-in sets HttpOnly cookie, nonce CSP & CSRF protection', async ({ browser }) => {
  const context = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const page = await context.newPage();

  // Anonymous browser request to /students redirects to /sign-in and reveals no student data.
  const anonResp = await page.goto('/students');
  expect(anonResp?.status()).toBe(200);
  expect(page.url()).toContain('/sign-in');
  await expect(page.locator('body')).not.toContainText('Hernandez');

  // Real sign-in establishes an HttpOnly SameSite=Lax HYDROGEN_SESSION cookie.
  await signInBrowser(page, 'admin@a.test');
  const studentsResp = await page.goto('/students');
  expect(studentsResp?.status()).toBe(200);
  await expect(page.locator('header')).toContainText('Dana Admin');

  const cookies = await context.cookies();
  const sessionCookie = cookies.find((c) => c.name === 'HYDROGEN_SESSION');
  expect(sessionCookie, 'HYDROGEN_SESSION cookie').toBeDefined();
  expect(sessionCookie!.httpOnly).toBe(true);
  expect(sessionCookie!.sameSite).toBe('Lax');

  // Strict nonce-based CSP on every response (no unsafe-inline / unsafe-eval).
  const csp = studentsResp!.headers()['content-security-policy'] ?? '';
  expect(csp).toMatch(/script-src 'self' 'nonce-[A-Za-z0-9+/=]+'/);
  expect(csp).toMatch(/style-src 'self' 'nonce-[A-Za-z0-9+/=]+'/);
  expect(csp).not.toContain('unsafe-inline');
  expect(csp).not.toContain('unsafe-eval');

  // CSRF protection: POST without _csrf token is rejected with 403 Forbidden.
  const forgedPost = await context.request.post('/students', {
    form: { firstName: 'Forged', lastName: 'Student', birthDate: '2012-01-01', schoolId: '1', gradeLevel: '09', entryDate: '2026-09-01' },
  });
  expect(forgedPost.status()).toBe(403);

  await context.close();
});

test('2. Role Editor journey: create custom role, edit permissions, assign role, reject privilege escalation, and enforce StudentScope', async ({ browser }) => {
  const uniqueSuffix = Date.now().toString().slice(-6);
  const roleName = `IEP Specialist ${uniqueSuffix}`;

  const adminCtx = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const adminPage = await adminCtx.newPage();
  await signInBrowser(adminPage, 'admin@a.test');

  // Navigate to /district/roles and create a custom role assignable by school_admins with sped.manage_iep.
  const rolesResp = await adminPage.goto('/district/roles');
  expect(rolesResp?.status()).toBe(200);
  await expect(adminPage.locator('main h1')).toContainText('Roles and permissions');

  const createForm = adminPage.locator('form[action="/district/roles"]');
  await createForm.locator('#role-name').fill(roleName);
  await createForm.locator('#role-description').fill('Conformance custom role');
  await createForm.locator('#role-reach').selectOption('own_classes');
  await createForm.locator('#role-scope').selectOption('either');
  await createForm.locator('#role-by').selectOption('school_admins');
  await createForm.locator('input[name="permissions"][value="students.menu"]').check();
  await createForm.locator('input[name="permissions"][value="sped.manage_iep"]').check();
  await Promise.all([
    adminPage.waitForURL(/\/district\/roles\/\d+\/edit/),
    createForm.locator('button[type="submit"]').click(),
  ]);
  await expect(adminPage.locator('[role="status"]')).toContainText('The role was created.');
  const editUrl = new URL(adminPage.url()).pathname;

  // Edit permissions on the custom role: add attendance.desk and save.
  const permsForm = adminPage.locator('form[action$="/permissions"]');
  await permsForm.locator('input[name="permissions"][value="attendance.desk"]').check();
  await Promise.all([
    adminPage.waitForURL(/saved/),
    permsForm.locator('button[type="submit"]').click(),
  ]);
  await expect(adminPage.locator('[role="status"]')).toContainText('The role was saved.');
  await expect(permsForm.locator('input[name="permissions"][value="attendance.desk"]')).toBeChecked();

  // Assign the custom role to staff.a@a.test at Alder Ridge High School.
  const assignForm = adminPage.locator('form[action="/district/role-assignments"]');
  await assignForm.locator('#give-email').fill('staff.a@a.test');
  await assignForm.locator('#give-school').selectOption({ label: 'Alder Ridge High School' });
  await Promise.all([
    adminPage.waitForURL(/assigned/),
    assignForm.locator('button[type="submit"]').click(),
  ]);
  await expect(adminPage.locator('[role="status"]')).toContainText('The role was given.');
  await expect(adminPage.locator('main')).toContainText('Taylor Staff');
  await adminCtx.close();

  // Privilege escalation check: School Admin (who lacks sped.manage_iep) cannot assign this custom role.
  const schoolAdminCtx = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const schoolAdminPage = await schoolAdminCtx.newPage();
  await signInBrowser(schoolAdminPage, 'schooladmin.a@a.test');
  await schoolAdminPage.goto(editUrl);
  const escForm = schoolAdminPage.locator('form[action="/district/role-assignments"]');
  await escForm.locator('#give-email').fill('registrar.a@a.test');
  await escForm.locator('#give-school').selectOption({ label: 'Alder Ridge High School' });
  const [escResp] = await Promise.all([
    schoolAdminPage.waitForResponse((r) => r.url().includes('/district/role-assignments') && r.request().method() === 'POST'),
    escForm.locator('button[type="submit"]').click(),
  ]);
  expect(escResp.status()).toBe(403);
  await expect(schoolAdminPage.locator('[role="alert"]')).toContainText('sped.manage_iep');
  await schoolAdminCtx.close();

  // StudentScope check: School A registrar sees School A student (id 1), gets 403 on School B student (id 3).
  const regCtx = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const regPage = await regCtx.newPage();
  await signInBrowser(regPage, 'registrar.a@a.test');
  expect((await regPage.goto('/students/1/record'))?.status()).toBe(200);
  await expect(regPage.locator('main h1')).toContainText('Hernandez, Maya');
  const deniedResp = await regPage.goto('/students/3/record');
  expect(deniedResp?.status()).toBe(403);
  await expect(regPage.locator('body')).not.toContainText('Brooks');
  await regCtx.close();
});

test('3. full SIS-owned student & enrollment journey: create, edit, guardian/household, withdraw/history, search, Quick Jump & Prev/Next', async ({ browser }) => {
  const tag = Date.now().toString().slice(-6);
  const lastName = `Journey${tag}`;
  const sisId = `J-${tag}`;

  const context = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const page = await context.newPage();
  await signInBrowser(page, 'admin@a.test');

  // Create student
  await page.goto('/students/new');
  const newForm = page.locator('form[action="/students"]');
  await newForm.locator('input[name="firstName"]').fill('Avery');
  await newForm.locator('input[name="lastName"]').fill(lastName);
  await newForm.locator('input[name="birthDate"]').fill('2012-04-15');
  await newForm.locator('input[name="sisId"]').fill(sisId);
  await newForm.locator('select[name="schoolId"]').selectOption({ label: 'Alder Ridge High School' });
  await newForm.locator('select[name="gradeLevel"]').selectOption('09');
  await newForm.locator('input[name="entryDate"]').fill('2026-09-02');
  await newForm.locator('input[name="fte"]').fill('1.00');
  await Promise.all([
    page.waitForURL(/\/students\/\d+\/record\?notice=created/),
    newForm.locator('button[type="submit"]').click(),
  ]);
  const studentId = page.url().match(/\/students\/(\d+)\/record/)![1];
  await expect(page.locator('main h1')).toContainText(`${lastName}, Avery`);

  // Edit demographics
  await page.locator('a', { hasText: 'Edit Student' }).click();
  await page.waitForURL(new RegExp(`/students/${studentId}/edit`));
  const editForm = page.locator(`form[action="/students/${studentId}/edit"]`);
  await editForm.locator('input[name="preferredFirstName"]').fill('Ave');
  await editForm.locator('input[name="gender"]').fill('X');
  await Promise.all([
    page.waitForURL(new RegExp(`/students/${studentId}/record\\?notice=saved`)),
    editForm.locator('button[type="submit"]').click(),
  ]);
  await expect(page.locator('main')).toContainText('Ave');

  // Add guardian & household
  await page.goto(`/students/${studentId}/guardians`);
  const addGuardianForm = page.locator(`form.sx-form[action="/students/${studentId}/guardians"]`);
  await addGuardianForm.locator('input[name="firstName"]').fill('Jordan');
  await addGuardianForm.locator('input[name="lastName"]').fill(lastName);
  await addGuardianForm.locator('input[name="phoneMobile"]').fill('734-555-0142');
  await addGuardianForm.locator('input[name="relationship"]').fill('Mother');
  await addGuardianForm.locator('select[name="educationalRights"]').selectOption('yes');
  await Promise.all([
    page.waitForURL(/notice=guardian_added/),
    addGuardianForm.locator('button[type="submit"]').click(),
  ]);
  await expect(page.locator('main')).toContainText(`${lastName}, Jordan`);
  await expect(page.locator('main')).toContainText('734-555-0142');

  await page.locator('details summary', { hasText: 'Add an address' }).click();
  const houseForm = page.locator(`form[action="/students/${studentId}/household"]`);
  await houseForm.locator('input[name="street1"]').fill('100 Maple St');
  await houseForm.locator('input[name="city"]').fill('Ann Arbor');
  await houseForm.locator('input[name="stateCode"]').fill('MI');
  await houseForm.locator('input[name="postalCode"]').fill('48104');
  await Promise.all([
    page.waitForURL(/notice=household_saved/),
    houseForm.locator('button[type="submit"]').click(),
  ]);
  await expect(page.locator('main')).toContainText('100 Maple St');

  // Withdraw enrollment and re-enroll at second school (verify no-loss history)
  await page.goto(`/students/${studentId}/enrollments`);
  await page.locator('details summary', { hasText: 'Withdraw' }).click();
  const withdrawForm = page.locator('form[action$="/withdraw"]');
  await withdrawForm.locator('input[name="date"]').fill('2026-10-15');
  await withdrawForm.locator('select[name="exitCode"]').selectOption('08');
  await Promise.all([
    page.waitForURL(/notice=withdrawn/),
    withdrawForm.locator('button[type="submit"]').click(),
  ]);
  await expect(page.locator('main')).toContainText('(exit 08)');
  await expect(page.locator('.b3c-flags')).toContainText('Withdrawn');

  const enrollForm = page.locator(`form[action="/students/${studentId}/enrollments"]`);
  await enrollForm.locator('select[name="schoolId"]').selectOption({ label: 'Cedar Creek Elementary' });
  await enrollForm.locator('select[name="gradeLevel"]').selectOption('09');
  await enrollForm.locator('input[name="startDate"]').fill('2026-10-20');
  await enrollForm.locator('input[name="fte"]').fill('1.00');
  await Promise.all([
    page.waitForURL(/notice=enrolled/),
    enrollForm.locator('button[type="submit"]').click(),
  ]);
  await expect(page.locator('main')).toContainText('Cedar Creek Elementary');
  await expect(page.locator('main')).toContainText('(exit 08)');

  // Change History shows the full no-loss audit trail
  await page.goto(`/students/${studentId}/history`);
  const historyText = await page.locator('main').innerText();
  expect(historyText).toContain('Ave');
  expect(historyText).toContain('100 Maple St');
  expect(historyText).toContain('08');

  // Structured search
  await page.goto(`/students?q=${encodeURIComponent(`${lastName} grade=09`)}`);
  await expect(page.locator('main')).toContainText(`${lastName}, Avery`);

  // Prev/Next stepper across a multi-student search
  await page.goto('/students?q=grade%3D11');
  const firstLink = page.locator('main table tbody tr td a').first();
  await firstLink.click();
  await page.waitForURL(/\/students\/\d+\/record\?q=grade%3D11/);
  const firstUrl = page.url();
  const nextStep = page.locator('a[rel="next"]');
  await expect(nextStep).toBeVisible();
  await nextStep.click();
  await page.waitForURL(/\/students\/\d+\/record\?q=grade%3D11/);
  expect(page.url()).not.toBe(firstUrl);
  const prevStep = page.locator('a[rel="prev"]');
  await expect(prevStep).toBeVisible();
  await prevStep.click();
  await page.waitForURL(firstUrl);

  // Quick Jump via Ctrl+K and Enter navigates directly to our student's record
  const quickJump = page.locator('[data-quick-jump]');
  await page.keyboard.press('Control+k');
  await expect(quickJump).toBeFocused();
  await quickJump.fill(sisId);
  await Promise.all([
    page.waitForURL(new RegExp(`/students/${studentId}/record`)),
    page.keyboard.press('Enter'),
  ]);
  await expect(page.locator('main h1')).toContainText(`${lastName}, Avery`);

  await context.close();
});

test('4. cross-district isolation: authenticated District A session cookie is rejected on District B host', async ({ browser }) => {
  const ctxA = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const pageA = await ctxA.newPage();
  await signInBrowser(pageA, 'admin@a.test');
  expect((await pageA.goto('/students/1/record'))?.status()).toBe(200);
  const cookiesA = await ctxA.cookies();
  await ctxA.close();

  // Replay District A's valid session cookie against District B host.
  const ctxB = await districtContext(browser, DISTRICT_B, { viewport: { width: 1280, height: 800 } });
  await ctxB.addCookies(cookiesA);
  const pageB = await ctxB.newPage();

  for (const path of ['/students', '/students/1/record', '/district/roles']) {
    await pageB.goto(path);
    expect(pageB.url(), `${path} on District B with District A cookie`).toContain('/sign-in');
    await expect(pageB.locator('body')).not.toContainText('Patel');
  }
  await ctxB.close();
});

test('5. WCAG 2.1 AA (axe-core), zero banned trademarks, and 390px mobile layout on M1 pages', async ({ browser }) => {
  // Check unauthenticated /sign-in page
  const anonCtx = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const anonPage = await anonCtx.newPage();
  await anonPage.goto('/sign-in');
  const signInAxe = await new AxeBuilder({ page: anonPage }).withTags(['wcag2a', 'wcag2aa', 'wcag21aa']).analyze();
  expect(signInAxe.violations, JSON.stringify(signInAxe.violations, null, 2)).toEqual([]);
  await anonCtx.close();

  // Check authenticated M1 pages at desktop width
  const ctx = await districtContext(browser, DISTRICT_A, { viewport: { width: 1280, height: 800 } });
  const page = await ctx.newPage();
  await signInBrowser(page, 'admin@a.test');

  const m1Pages = [
    '/students',
    '/students/new',
    '/students/1/record',
    '/students/1/edit',
    '/students/1/guardians',
    '/students/1/enrollments',
    '/students/1/history',
    '/district/roles',
    '/district/roles/1/edit',
  ];

  const printed: string[] = [];
  for (const path of m1Pages) {
    const resp = await page.goto(path);
    expect(resp?.status(), path).toBe(200);
    const axe = await new AxeBuilder({ page }).withTags(['wcag2a', 'wcag2aa', 'wcag21aa']).analyze();
    expect(axe.violations, `${path}: ${JSON.stringify(axe.violations, null, 2)}`).toEqual([]);
    printed.push(await page.locator('body').innerText());
    printed.push(await page.content());
  }
  for (const asset of ['/css/b3c.css', '/css/students.css', '/js/hydrogen_shell.js']) {
    const assetResp = await ctx.request.get(asset);
    expect(assetResp.status(), asset).toBe(200);
    printed.push(await assetResp.text());
  }
  const combined = printed.join('\n').toLowerCase();
  for (const word of BANNED_WORDS) {
    expect(combined, `banned word "${word}"`).not.toContain(word.toLowerCase());
  }
  await ctx.close();

  // 390px mobile layout checks on M1 pages: no horizontal overflow
  const mobileCtx = await districtContext(browser, DISTRICT_A, {
    viewport: { width: 390, height: 844 },
    deviceScaleFactor: 3,
    hasTouch: true,
    isMobile: true,
  });
  const mobilePage = await mobileCtx.newPage();
  await mobilePage.goto('/sign-in');
  expect(await mobilePage.evaluate(() => document.documentElement.scrollWidth), '/sign-in mobile').toBeLessThanOrEqual(390);

  await signInBrowser(mobilePage, 'admin@a.test');
  for (const path of ['/students', '/students/1/record', '/students/1/guardians', '/students/1/enrollments', '/district/roles']) {
    const resp = await mobilePage.goto(path);
    expect(resp?.status(), `${path} mobile`).toBe(200);
    const scrollWidth = await mobilePage.evaluate(() => document.documentElement.scrollWidth);
    expect(scrollWidth, `${path} mobile overflow`).toBeLessThanOrEqual(390);
  }
  await mobileCtx.close();
});

test('6. 3,000-student SQL Server latency budget: GET /students?q=... and GET /students/{id}/record p95 <= 200ms', async () => {
  const api = await pwRequest.newContext({
    baseURL: BASE_URL,
    extraHTTPHeaders: { 'X-Forwarded-Host': DISTRICT_A },
  });
  await signInApi(api, 'admin@a.test');

  // Verify 3,000+ students are seeded in District A when benchmark seed is active.
  const listHtml = await (await api.get('/students')).text();
  const countMatch = listHtml.match(/<b>(\d+)<\/b>\s*students/);
  expect(countMatch, 'student count in stepper').not.toBeNull();
  const totalStudents = Number(countMatch![1]);
  console.log(`District A seeded active students: ${totalStudents}`);
  expect(totalStudents).toBeGreaterThanOrEqual(3000);

  const measure = async (label: string, path: string) => {
    for (let i = 0; i < 5; i++) {
      expect((await api.get(path)).status(), `warmup ${label}`).toBe(200);
    }
    const samples: number[] = [];
    for (let i = 0; i < 20; i++) {
      const started = performance.now();
      const resp = await api.get(path);
      await resp.body();
      samples.push(performance.now() - started);
      expect(resp.status(), label).toBe(200);
    }
    const sorted = [...samples].sort((a, b) => a - b);
    const p50 = sorted[Math.ceil(0.5 * sorted.length) - 1];
    const p95 = sorted[Math.ceil(0.95 * sorted.length) - 1];
    const max = sorted[sorted.length - 1];
    console.log(`[3000-student benchmark] ${label} (${sorted.length} warm requests): ` +
      `p50=${p50.toFixed(1)}ms p95=${p95.toFixed(1)}ms max=${max.toFixed(1)}ms`);
    expect(p95, `${label} p95 <= 200ms`).toBeLessThanOrEqual(200);
  };

  await measure('GET /students?q=Hernandez', '/students?q=Hernandez');
  await measure('GET /students/1/record', '/students/1/record');
  await api.dispose();
});
