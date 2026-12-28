import { existsSync, mkdirSync, readFileSync, renameSync, writeFileSync, unlinkSync } from 'node:fs'
import { mkdir, rename, rm, writeFile } from 'node:fs/promises'
import { dirname } from 'node:path'
import { randomUUID } from 'node:crypto'
import type { UserState } from '../contract/types'
import type { StateAction, StateRecovery } from '../shared/api'
import { initialUserState, mergeProgress, parseUserState as parseState, reduceUser, validateHistory, validId } from '../shared/user-state'

export { initialUserState, reduceUser, validateHistory, validId }

export function atomicWrite(path: string, bytes: string | Buffer) {
  mkdirSync(dirname(path), { recursive: true })
  const temporary = `${path}.${randomUUID()}.tmp`
  try {
    writeFileSync(temporary, bytes, { mode: 0o600, flag: 'wx', flush: true })
    renameSync(temporary, path)
  } finally { if (existsSync(temporary)) unlinkSync(temporary) }
}

export async function atomicWriteAsync(path: string, bytes: string | Buffer) {
  await mkdir(dirname(path), { recursive: true })
  const temporary = `${path}.${randomUUID()}.tmp`
  try {
    await writeFile(temporary, bytes, { mode: 0o600, flag: 'wx', flush: true })
    await rename(temporary, path)
  } catch (error) {
    await rm(temporary, { force: true }).catch(() => {})
    throw error
  }
}

interface PendingWrite {
  action: StateAction
  callers: { resolve(state: UserState): void; reject(error: unknown): void }[]
}

export class UserStore {
  private state = initialUserState()
  private persisted: boolean
  private readonly pending: PendingWrite[] = []
  private writer?: Promise<void>
  private progressTimer?: ReturnType<typeof setTimeout>

  constructor(private readonly path: string) {
    this.persisted = existsSync(path)
    if (!this.persisted) return
    try { this.state = parseState(readFileSync(path, 'utf8')) }
    catch (cause) { throw new Error('STATE_CORRUPT', { cause }) }
  }
  static recovery(path: string): StateRecovery {
    let needed = false, canRestore = false
    if (existsSync(path)) { try { parseState(readFileSync(path, 'utf8')) } catch { needed = true } }
    try { parseState(readFileSync(`${path}.bak`, 'utf8')); canRestore = true } catch { /* No usable backup. */ }
    return { needed, canRestore }
  }
  static recover(path: string, restoreBackup: boolean): UserStore {
    if (!this.recovery(path).needed) throw new Error('INVALID_INPUT')
    const next = restoreBackup ? parseState(readFileSync(`${path}.bak`, 'utf8')) : initialUserState()
    try {
      // Retain the exact original bytes before an explicit restore or reset.
      atomicWrite(`${path}.corrupt-${randomUUID()}`, readFileSync(path))
      if (existsSync(`${path}.bak`)) atomicWrite(`${path}.bak.recovery-${randomUUID()}`, readFileSync(`${path}.bak`))
      atomicWrite(path, JSON.stringify(next))
    } catch (cause) { throw new Error('STATE_WRITE_FAILED', { cause }) }
    return new UserStore(path)
  }
  static recoveryExport(path: string): string {
    if (!this.recovery(path).needed) throw new Error('INVALID_INPUT')
    return JSON.stringify({ format: 'panda-state-recovery-v1', at: new Date().toISOString(), original: readFileSync(path).toString('base64'), backup: existsSync(`${path}.bak`) ? readFileSync(`${path}.bak`).toString('base64') : undefined }, null, 2)
  }
  get(): UserState { return structuredClone(this.state) }

  async dispatch(action: StateAction): Promise<UserState> {
    if (action?.type === 'history:record') action = { ...action, entry: validateHistory(action.entry) }
    return new Promise((resolve, reject) => {
      const tail = this.pending.at(-1)
      // Adjacent updates for the same work have one final history entry.
      if (action?.type === 'history:record' && tail?.action.type === 'history:record' &&
          action.entry.id === tail.action.entry.id && action.entry.episode === tail.action.entry.episode &&
          action.entry.episodeKey === tail.action.entry.episodeKey) {
        tail.action = { type: 'history:record', entry: mergeProgress(tail.action.entry, action.entry) }
        tail.callers.push({ resolve, reject })
      } else this.pending.push({ action, callers: [{ resolve, reject }] })
      if (action?.type !== 'history:record') void this.flush()
      else if (!this.writer) this.progressTimer ??= setTimeout(() => void this.flush(), 150)
    })
  }

  async flush(): Promise<void> {
    clearTimeout(this.progressTimer)
    this.progressTimer = undefined
    while (this.writer || this.pending.length) {
      this.writer ??= this.writePending().finally(() => { this.writer = undefined })
      await this.writer
    }
  }

  private async writePending() {
    for (let write = this.pending.shift(); write; write = this.pending.shift()) {
      try {
        const next = reduceUser(this.state, write.action)
        if (next === this.state) {
          for (const caller of write.callers) caller.resolve(this.get())
          continue
        }
        try {
          const contents = JSON.stringify(next)
          await atomicWriteAsync(`${this.path}.bak`, this.persisted ? JSON.stringify(this.state) : contents)
          await atomicWriteAsync(this.path, contents)
        } catch (cause) { throw new Error('STATE_WRITE_FAILED', { cause }) }
        this.persisted = true
        this.state = next
        const snapshot = this.get()
        for (const caller of write.callers) caller.resolve(snapshot)
      } catch (error) {
        for (const caller of write.callers) caller.reject(error)
      }
    }
  }
}
