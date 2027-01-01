// Runs scripts/seed_demo.py (CR-001 demo content) against the E2E stack and reads its manifest, so
// specs check the script's real behaviour without keeping a second copy of the manifest here.
import { execFileSync, spawn, type ChildProcess } from 'node:child_process'
import { resolve } from 'node:path'
import { ENV, BASE_URL, REPO_ROOT } from './env'

const SCRIPT = resolve(REPO_ROOT, 'scripts/seed_demo.py')
const SCRIPTS_DIR = resolve(REPO_ROOT, 'scripts')
const ENV_FILE = resolve(REPO_ROOT, 'e2e/.env.e2e')

/** Fake passwords from .env.e2e; passed as process environment (the script never takes them as arguments). */
const SECRET_KEYS = [
  'BI_ADMIN_PASSWORD', 'SAMPLE_PG_READER_PASSWORD', 'SAMPLE_MYSQL_READER_PASSWORD', 'DEMO_USER_PASSWORD',
] as const

function envValue(key: string): string {
  const v = ENV[key]
  if (!v) throw new Error(`e2e/.env.e2e has no ${key}`)
  return v
}

export const DEMO_PASSWORD = envValue('DEMO_USER_PASSWORD')
export const SECRETS: string[] = SECRET_KEYS.map(envValue)

// ---------- manifest (read from the script itself) ----------

/** A field reference in a manifest spec (`Col` in the script), resolved by `columnName`; in a report with its dataset. */
export interface ColRef {
  $col: string
  dataset?: string
}

export type Owner = 'A' | 'E'

export interface ManifestUser {
  key: string
  username: string
  displayName: string
  role: 'ADMIN' | 'EDITOR' | 'VIEWER'
  enabled: boolean
}
export interface ManifestDatasource {
  key: string
  name: string
  type: 'POSTGRESQL' | 'MYSQL'
  host: string
  port: number
  database: string
  username: string
  timezone: string
  description: string
}
export interface ManifestDataset {
  key: string
  name: string
  owner: Owner
  kind: 'TABLE' | 'SQL'
  datasource: string
  description: string
  schema?: string
  table?: string
  sql?: string
  columns?: string[]
  fieldEdits?: Record<string, Record<string, unknown>>
}
export interface ManifestChart {
  key: string
  name: string
  owner: Owner
  dataset: string
  type: 'TABLE' | 'BAR' | 'LINE' | 'KPI' | 'PIE'
  spec: Record<string, unknown>
  description: string
}
export interface ManifestDashboard {
  key: string
  name: string
  owner: Owner
  description: string
  layout: { chart: string; x: number; y: number; w: number; h: number }[]
  filters: {
    id: string
    name: string
    type: string
    dataset: string
    column: string
    multiple: boolean
    excluded: string[]
    defaultValues: unknown[]
  }[]
}
export interface ManifestReport {
  key: string
  name: string
  owner: Owner
  /** Keys of the users it is published to; empty = every user. */
  visibleTo: string[]
  /** The contract sample in `report-samples/valid` that it follows. */
  sample: string
  description: string
  template: Record<string, unknown>
}
export interface Manifest {
  editorUsername: string
  users: ManifestUser[]
  datasources: ManifestDatasource[]
  datasets: ManifestDataset[]
  charts: ManifestChart[]
  dashboards: ManifestDashboard[]
  reports: ManifestReport[]
}

const DUMP_MANIFEST = `
import json, sys
sys.path.insert(0, sys.argv[1])
import seed_demo as s
out = {
    "editorUsername": s.EDITOR_USERNAME,
    "users": s.USERS,
    "datasources": [{k: v for k, v in d.items() if k != "passwordVar"} for d in s.DATASOURCES],
    "datasets": s.DATASETS,
    "charts": s.CHARTS,
    "dashboards": s.DASHBOARDS,
    "reports": s.REPORTS,
}
def placeholder(o):
    return {"$dataset": o.key} if isinstance(o, s.Ds) else {"$col": o.name, **({"dataset": o.dataset} if o.dataset else {})}
print(json.dumps(out, ensure_ascii=False, default=placeholder))
`

/** The manifest (CR-001 §2) as the script defines it; field placeholders become `{ $col }`, datasets `{ $dataset }`. */
export function loadManifest(): Manifest {
  const out = execFileSync('python3', ['-I', '-c', DUMP_MANIFEST, SCRIPTS_DIR], { encoding: 'utf8' })
  return JSON.parse(out) as Manifest
}

/** Replaces every `{ $col }` with the field ID of that column. */
export function resolveCols(value: unknown, fieldIds: Record<string, number>): unknown {
  if (Array.isArray(value)) return value.map((v) => resolveCols(v, fieldIds))
  if (value && typeof value === 'object') {
    if ('$col' in value) {
      const id = fieldIds[(value as ColRef).$col]
      if (id === undefined) throw new Error(`no field for column ${(value as ColRef).$col}`)
      return id
    }
    return Object.fromEntries(Object.entries(value).map(([k, v]) => [k, resolveCols(v, fieldIds)]))
  }
  return value
}

/** The template of a report with the real IDs: `fieldIds` and `datasetIds` by manifest key of the dataset. */
export function resolveTemplate(
  value: unknown, fieldIds: Record<string, Record<string, number>>, datasetIds: Record<string, number>,
): unknown {
  if (Array.isArray(value)) return value.map((v) => resolveTemplate(v, fieldIds, datasetIds))
  if (value && typeof value === 'object') {
    if ('$dataset' in value) return datasetIds[value.$dataset as string]
    if ('$col' in value) return resolveCols(value, fieldIds[(value as ColRef).dataset!])
    return Object.fromEntries(Object.entries(value).map(([k, v]) => [k, resolveTemplate(v, fieldIds, datasetIds)]))
  }
  return value
}

// ---------- running the script ----------

export const KIND = { user: '用户', datasource: '数据源', dataset: '数据集', chart: '图表', dashboard: '仪表盘', report: '报表' } as const
export type Kind = keyof typeof KIND

/** One `[状态] 类型 名称 (#id)` line of the script's output. */
export interface SeedLine {
  status: string
  kind: string
  name: string
  id: number | null
}

export interface SeedRun {
  code: number | null
  stdout: string
  stderr: string
  ms: number
  lines: SeedLine[]
}

const LINE_RE = /^\[([^\]]+)\] (用户|数据源|数据集|图表|仪表盘|报表) (.+?)(?: \(#(\d+)\))?$/

export function parseLines(stdout: string): SeedLine[] {
  const lines: SeedLine[] = []
  for (const raw of stdout.split('\n')) {
    const m = LINE_RE.exec(raw)
    if (m) lines.push({ status: m[1], kind: m[2], name: m[3], id: m[4] ? Number(m[4]) : null })
  }
  return lines
}

/** Upper bound of one script run; specs that run the script set their timeout above this. */
export const SEED_TIMEOUT_MS = 240_000
/** Test timeout for a spec with ONE script run: the run plus margin for the API checks around it. */
export const SEED_TEST_TIMEOUT_MS = SEED_TIMEOUT_MS + 60_000

const running = new Set<ChildProcess>()

/**
 * Kills every script run still alive (call from `afterEach`): when a test fails or times out
 * first, the child must not keep calling the stack while the next project restarts the backend.
 */
export function killSeedDemo(): void {
  for (const child of running) child.kill('SIGKILL')
  running.clear()
}

/**
 * `python3 scripts/seed_demo.py --base-url <E2E stack> --env-file e2e/.env.e2e [...args]`.
 * Secrets go in as process environment; stdin is closed, so the script never prompts.
 * `--env-file` keeps a developer's repository `.env` out of the run.
 */
export function runSeedDemo(args: string[] = [], timeoutMs = SEED_TIMEOUT_MS): Promise<SeedRun> {
  const env: NodeJS.ProcessEnv = { ...process.env, BI_ADMIN_USERNAME: envValue('BI_ADMIN_USERNAME') }
  for (const key of SECRET_KEYS) env[key] = envValue(key)
  const started = Date.now()
  return new Promise((resolvePromise, reject) => {
    const child = spawn('python3', [SCRIPT, '--base-url', BASE_URL, '--env-file', ENV_FILE, ...args], {
      cwd: REPO_ROOT,
      env,
      stdio: ['ignore', 'pipe', 'pipe'],
    })
    running.add(child)
    let stdout = ''
    let stderr = ''
    child.stdout.setEncoding('utf8').on('data', (d: string) => (stdout += d))
    child.stderr.setEncoding('utf8').on('data', (d: string) => (stderr += d))
    const timer = setTimeout(() => child.kill('SIGKILL'), timeoutMs)
    child.on('error', (err) => {
      clearTimeout(timer)
      running.delete(child)
      reject(err)
    })
    child.on('close', (code) => {
      clearTimeout(timer)
      running.delete(child)
      resolvePromise({ code, stdout, stderr, ms: Date.now() - started, lines: parseLines(stdout) })
    })
  })
}

/** Text for assertion messages: both streams of a run. */
export function describeRun(run: SeedRun): string {
  return `exit ${run.code} after ${run.ms} ms\n--- stdout\n${run.stdout}--- stderr\n${run.stderr}`
}
