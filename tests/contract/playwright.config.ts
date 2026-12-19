import { defineConfig } from '@playwright/test';

/**
 * Cross-service contract suites (HTTP and Realtime authorization) driven through the public
 * edge. They exercise protocols rather than rendering, so one browser engine is enough.
 */
export default defineConfig({
  testDir: '.',
  testMatch: '**/*.spec.ts',
  outputDir: '../../reports/contract/artifacts',
  fullyParallel: false,
  forbidOnly: !!process.env.CI,
  // `@stack` suites control Compose services and run from the host with STACK_CONTROL=1
  // (see tests/e2e/support/stack.ts); the containerized runs leave them out.
  ...(process.env.STACK_CONTROL === '1' ? {} : { grepInvert: /@stack/ }),
  retries: 0,
  reporter: [['list'], ['html', { outputFolder: '../../reports/contract/html', open: 'never' }]],
  use: {
    baseURL: process.env.BASE_URL ?? 'http://localhost:8080',
    trace: 'retain-on-failure',
  },
  projects: [{ name: 'chromium', use: { browserName: 'chromium' } }],
});
