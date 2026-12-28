export type TempRun = {
  path: string
  manifest: { scope: string; runId: string; pid: number; host: string; createdAt: string; keepOnFailure: boolean; keep: boolean; status: string }
  finalize(options?: { success?: boolean; keep?: boolean }): void
}

export const tempRoot: string
export function createTempRun(scope: string, label: string, options?: { keepOnFailure?: boolean }): TempRun
export function pruneTemp(options?: { maxAgeMs?: number; dryRun?: boolean }): { root: string; maxAgeMs: number; dryRun: boolean; removed: Array<{ path: string; ageMs: number }>; retained: Array<{ path: string; reason: string }> }
