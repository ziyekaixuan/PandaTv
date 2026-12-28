import { createRequire } from 'node:module'
import type { FullConfig } from '@playwright/test'
import { pruneTemp } from '../scripts/temp-manager.cjs'
import { join } from 'node:path'

// Electron 45 extracts its binary lazily on the first require('electron').
// Trigger extraction once in the main Playwright process before parallel workers
// start so concurrent launches never race on node_modules/electron/dist.
export default function globalSetup(config: FullConfig): void {
  pruneTemp()
  if (process.env.PANDA_E2E_EXECUTABLE || !config.projects.some(project => project.name.startsWith('desktop-'))) return
  const require = createRequire(join(process.cwd(), 'package.json'))
  const binary = require('electron') as string
  if (!binary) throw new Error('Failed to resolve Electron binary path')
}
