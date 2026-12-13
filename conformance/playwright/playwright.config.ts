import { defineConfig, devices } from '@playwright/test';

// The suite knows nothing about the implementation under test: point BASE_URL at any server that speaks
// the Hydrogen HTTP contract.
const baseURL = process.env.BASE_URL ?? 'http://127.0.0.1:8080';

export default defineConfig({
  testDir: './specs',
  // One worker keeps the latency measurement honest.
  workers: 1,
  fullyParallel: false,
  forbidOnly: !!process.env.CI,
  retries: 0,
  reporter: process.env.CI ? [['list'], ['github']] : [['list']],
  use: {
    baseURL,
    trace: 'retain-on-failure',
    // BASE_URL is an address, not a district host. A request from a trusted proxy address (loopback here)
    // may name its district with X-Forwarded-Host, which is also what works with no DNS at all.
    extraHTTPHeaders: { 'X-Forwarded-Host': 'district-a.localtest.me' },
  },
  projects: [
    {
      name: 'chromium',
      use: {
        ...devices['Desktop Chrome'],
        launchOptions: {
          // Lets one spec reach the server under its real district host names, offline: the browser then
          // sends a genuine Host header instead of a forwarded one.
          args: ['--host-resolver-rules=MAP *.localtest.me 127.0.0.1'],
        },
      },
    },
  ],
});
