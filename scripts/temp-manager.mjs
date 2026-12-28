import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { pruneTemp, tempStatus } from './temp-manager.cjs'

function ageMs(value) {
  const match = String(value).trim().match(/^(\d+(?:\.\d+)?)(ms|s|m|h|d)$/i)
  if (!match) throw new Error(`Invalid age: ${value}. Use values such as 1d or 12h`)
  const amount = Number(match[1])
  const ms = amount * ({ ms: 1, s: 1000, m: 60_000, h: 3_600_000, d: 86_400_000 })[match[2].toLowerCase()]
  if (!Number.isFinite(ms)) throw new Error('Invalid age: ' + value)
  return ms
}

export function parseTempArgs([command = 'status', ...args]) {
  if (!['status', 'clean', 'prune'].includes(command)) throw new Error('Unknown temporary file command: ' + command)
  const { values } = parseArgs({
    args,
    options: command === 'status' ? {} : {
      'dry-run': { type: 'boolean' },
      'older-than': { type: 'string', multiple: true },
    },
  })
  const ages = values['older-than'] ?? []
  if (ages.length > 1) throw new Error('Specify --older-than only once')
  const maxAgeMs = ages.length ? ageMs(ages[0]) : command === 'clean' ? 0 : undefined
  return { command, maxAgeMs, dryRun: values['dry-run'] ?? false }
}

if (process.argv[1] && resolve(process.argv[1]) === resolve(fileURLToPath(import.meta.url))) {
  const { command, ...options } = parseTempArgs(process.argv.slice(2))
  const result = command === 'status' ? tempStatus() : pruneTemp(options)
  console.log(JSON.stringify(result, null, 2))
}
