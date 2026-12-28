import { defineConfig } from '@playwright/test'

const profile = process.env.PANDA_QA_PROFILE
const scope = profile ? 'android-' + profile : 'mobile'

export default defineConfig({
  globalSetup: './e2e/global-setup.ts',
  testDir: './e2e',
  testMatch: profile ? 'android.device.spec.ts' : 'mobile.spec.ts',
  workers: 1,
  use: {
    headless: true, viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true,
    screenshot: 'only-on-failure', trace: process.env.PANDA_TRACE === '1' ? 'retain-on-failure' : 'off',
  },
  projects: profile ? [{ name: scope, timeout: 90_000 }] : [
    { name: 'mobile-chromium', use: { browserName: 'chromium' } },
    { name: 'mobile-webkit', use: { browserName: 'webkit' } },
  ],
  outputDir: '.tmp/e2e-results/' + scope,
  preserveOutput: 'failures-only',
  reporter: [
    ['list'], ['./e2e/quality-reporter.ts', { scope }],
    ['html', { outputFolder: '.tmp/playwright-report/' + scope, open: 'never' }],
  ],
})
