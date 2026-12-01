// `npm run check:dist`, run after `npm run build` (#68): fails when fixture data from
// src/test/fixtures/ made it into dist/. Every fixture value carries a marker starting with
// the prefix below (src/test/fixtures/marker.ts), so a bundled fixture leaves it in the output.
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join, relative } from 'node:path'
import { fileURLToPath } from 'node:url'

/** Keep in step with FIXTURE_MARKER_PREFIX in src/test/fixtures/marker.ts. */
const PREFIX = '__BI_FIXTURE__'
const dist = fileURLToPath(new URL('../dist', import.meta.url))

function files(dir) {
  return readdirSync(dir).flatMap((name) => {
    const path = join(dir, name)
    return statSync(path).isDirectory() ? files(path) : [path]
  })
}

let all
try {
  all = files(dist)
} catch {
  console.error(`check:dist: ${dist} not found, run \`npm run build\` first`)
  process.exit(1)
}

const found = []
for (const path of all) {
  const text = readFileSync(path, 'latin1')
  const markers = new Set(text.match(new RegExp(`${PREFIX}[\\w:]*`, 'g')) ?? [])
  for (const marker of markers) found.push(`${relative(dist, path)}: ${marker}`)
}

if (found.length > 0) {
  console.error('check:dist: fixture data found in the production build (src/test/fixtures/):')
  for (const line of found) console.error(`  ${line}`)
  console.error('A fixture branch is no longer dropped by `vite build`; see src/api/fixtureMode.ts.')
  process.exit(1)
}
console.log(`check:dist: ${all.length} files in dist/, no fixture markers`)
