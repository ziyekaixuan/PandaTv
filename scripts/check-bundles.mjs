import { existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const platform = process.argv[2]
if (!['mobile', 'tv'].includes(platform)) throw new Error('Expected mobile or tv')
const directory = join(root, platform === 'mobile' ? 'dist-mobile' : 'dist-tvbox')
const manifest = JSON.parse(readFileSync(join(directory, 'bundle-manifest.json'), 'utf8'))
const entry = manifest['index.html']
if (!entry?.isEntry) throw new Error('Missing bundle entry')
const reached = new Set()
function visit(key) {
  if (reached.has(key)) return
  reached.add(key)
  if (!manifest[key]) throw new Error('Missing static import: ' + key)
  for (const imported of manifest[key].imports ?? []) visit(imported)
}
visit('index.html')
const modernPolyfills = []
const legacyPolyfills = []
for (const [key, chunk] of Object.entries(manifest)) {
  if (!chunk.isEntry || !chunk.file.startsWith('assets/polyfills-')) continue
  if (chunk.file.includes('-legacy-')) legacyPolyfills.push(chunk.file)
  else {
    modernPolyfills.push(chunk.file)
    visit(key)
  }
}
for (const [label, files] of [['modern', modernPolyfills], ['legacy', legacyPolyfills]]) {
  if (!files.length) throw new Error(`Missing ${label} polyfills entry in ${platform} bundle`)
  // Mobile installs the constructors synchronously in each entry, before loading the bridge.
  const startup = platform === 'mobile' ? [manifest[label === 'legacy' ? 'index-legacy.html' : 'index.html'].file] : files
  const combined = startup.map(file => readFileSync(join(directory, file), 'utf8')).join('\n')
  if (!combined.includes('[object AbortController]') || !combined.includes('[object AbortSignal]') ||
      (platform === 'mobile' && !combined.includes('__pandaAbortFetchPatched'))) {
    throw new Error(`Missing AbortController/AbortSignal polyfill in ${platform} ${label} bundle`)
  }
}
const staticBytes = [...reached].reduce((total, key) => total + statSync(join(directory, manifest[key].file)).size, 0)
function filesIn(path) {
  return readdirSync(path).flatMap(name => {
    const file = join(path, name)
    return statSync(file).isDirectory() ? filesIn(file) : [file]
  })
}
const wasm = filesIn(directory).filter(path => path.endsWith('.wasm'))
if (platform === 'mobile') {
  if (staticBytes > 700_000) throw new Error('Mobile static JavaScript exceeds 700 KB: ' + staticBytes)
  if ([...reached].some(key => /(?:playback|js-spider|tvbox-page|custom-routes)/.test(key))) throw new Error('Mobile capability leaked into startup imports')
} else if (wasm.length !== 1 || wasm[0].includes('asyncify')) throw new Error('TV must include only the synchronous QuickJS WASM')
const metrics = { platform, entry: entry.file, staticBytes, staticChunks: reached.size,
  dynamicChunks: Object.keys(manifest).length - reached.size, wasmBytes: wasm.map(path => statSync(path).size) }
if (!existsSync(join(root, '.tmp'))) mkdirSync(join(root, '.tmp'))
writeFileSync(join(root, '.tmp/' + platform + '-bundle-metrics.json'), JSON.stringify(metrics, null, 2) + '\n')
console.log(JSON.stringify(metrics))
