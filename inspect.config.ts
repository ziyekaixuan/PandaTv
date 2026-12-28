import { defineConfig } from '@playwright/test'
export default defineConfig({ testDir: '.tmp', testMatch: 'inspect.spec.ts', workers: 1, use: { headless: true, viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true }, projects: [{ name: 'webkit', use: { browserName: 'webkit' } }, { name: 'chromium', use: { browserName: 'chromium' } }] })
