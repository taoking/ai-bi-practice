// Settings of the E2E stack: the committed fake secrets in e2e/.env.e2e, the expected-values
// file from sample-data/ (PRD US-84: assertions come from there), and docker access through
// scripts/env.sh (which re-checks the project name and labels before every docker command).
import { execFileSync } from 'node:child_process'
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const E2E_DIR = resolve(dirname(fileURLToPath(import.meta.url)), '..')
export const REPO_ROOT = resolve(E2E_DIR, '..')

function parseDotenv(text: string): Record<string, string> {
  const out: Record<string, string> = {}
  for (const raw of text.split('\n')) {
    const line = raw.trim()
    if (!line || line.startsWith('#')) continue
    const eq = line.indexOf('=')
    if (eq <= 0) continue
    out[line.slice(0, eq).trim()] = line.slice(eq + 1).trim()
  }
  return out
}

/** Values of e2e/.env.e2e (fake, committed). */
export const ENV = parseDotenv(readFileSync(resolve(E2E_DIR, '.env.e2e'), 'utf8'))

function required(key: string): string {
  const v = ENV[key]
  if (!v) throw new Error(`e2e/.env.e2e has no ${key}`)
  return v
}

export const E2E_PROJECT = process.env.E2E_PROJECT ?? 'aibi-e2e-local'
export const HTTP_PORT = process.env.E2E_HTTP_PORT ?? '18080'
if (!/^aibi-e2e-[a-z0-9-]{1,40}$/.test(E2E_PROJECT)) throw new Error(`E2E_PROJECT='${E2E_PROJECT}' is not an E2E project`)
if (!/^[0-9]{1,5}$/.test(HTTP_PORT)) throw new Error(`E2E_HTTP_PORT='${HTTP_PORT}' is not a port number`)
// Always the stack env.sh started on this port; deliberately no override (e.g. a dev URL).
export const BASE_URL = `http://localhost:${HTTP_PORT}`

export const ADMIN = { username: required('BI_ADMIN_USERNAME'), password: required('BI_ADMIN_PASSWORD') }

export const LIMITS = {
  failuresPerUserIp: Number(required('BI_LOGIN_MAX_FAILURES_PER_USER_IP')),
  failuresPerIp: Number(required('BI_LOGIN_MAX_FAILURES_PER_IP')),
}

/** `BI_TIME_ZONE` of the stack, on purpose not the zone of the browsers (see .env.e2e). */
export const SERVER_TIME_ZONE = required('BI_TIME_ZONE')

/** `YYYY-MM-DD` on the server at that moment (架构 §2.8.6). */
export function serverDay(at = new Date()): string {
  // Swedish writes dates like ISO 8601.
  return new Intl.DateTimeFormat('sv-SE', { timeZone: SERVER_TIME_ZONE, dateStyle: 'short' }).format(at)
}

export const METADB = {
  db: required('METADB_DB'),
  appUser: required('METADB_APP_USER'),
  superuserPassword: required('METADB_SUPERUSER_PASSWORD'),
}

// ---------- sample-data/expected/expected.json ----------

interface AccountExpectation {
  username: string
  level: 'READ_ONLY' | 'WRITABLE' | 'SUPERUSER' | 'UNKNOWN'
  findingCount?: number
  writableTables?: string[]
}
export type SystemDataType = 'STRING' | 'INTEGER' | 'DECIMAL' | 'DATE' | 'DATETIME' | 'BOOLEAN' | 'UNKNOWN'
export interface ExpectedColumn {
  name: string
  systemType: SystemDataType
  systemTypeByEngine?: Partial<Record<SampleDb, SystemDataType>>
  tzAware: boolean
}
export interface ExpectedTable {
  rows: number
  view?: boolean
  sleepSeconds?: number
  columns: ExpectedColumn[]
}
/** A pivot table (US-53) with every level of subtotals and totals; see sample-data/README.md. */
export interface ExpectedPivot {
  row_dimensions: string[]
  column_dimensions: string[]
  measures: string[]
  /** `rows`: the row dimensions, the column dimensions if `by_columns`, then the measures. */
  levels: { row_dimensions: number; by_columns: boolean; rows: (string | number | boolean | null)[][] }[]
}
interface Expected {
  schema: Record<SampleDb, string>
  accounts: Record<SampleDb, Record<'reader' | 'writer' | 'superuser', AccountExpectation>>
  tables: Record<string, ExpectedTable>
  sales_orders: {
    null_counts: Record<string, number>
    totals: { orders: number; quantity: number; amount: string; avg_amount: string }
    pivots: Record<'region_city_channel' | 'product_year_quarter' | 'region_city_year_by_paid_channel', ExpectedPivot>
    by_region: { region: string; orders: number; quantity: number; amount: string }[]
    by_channel: { channel: string | null; orders: number; quantity: number; amount: string }[]
    by_product: { product_code: string; orders: number; quantity: number; amount: string }[]
    by_year: { year: string; orders: number; quantity: number; amount: string }[]
    by_month: { month: string; orders: number; quantity: number; amount: string }[]
    paid_at: {
      by_month: Record<'UTC' | 'Asia/Shanghai', { month: string; orders: number; quantity: number; amount: string }[]>
    }
  }
}

export const EXPECTED: Expected = JSON.parse(
  readFileSync(resolve(REPO_ROOT, 'sample-data/expected/expected.json'), 'utf8'),
) as Expected

const PG_PASSWORDS: Record<'reader' | 'writer' | 'superuser', string> = {
  reader: required('SAMPLE_PG_READER_PASSWORD'),
  writer: required('SAMPLE_PG_WRITER_PASSWORD'),
  superuser: required('SAMPLE_PG_SUPERUSER_PASSWORD'),
}

/** Connection fields for the sample-pg service (compose service name, POSTGRES_DB = sample). */
export function samplePg(account: 'reader' | 'writer' | 'superuser') {
  const a = EXPECTED.accounts.pg[account]
  return {
    type: 'POSTGRESQL' as const,
    host: 'sample-pg',
    port: 5432,
    database: 'sample',
    username: a.username,
    password: PG_PASSWORDS[account],
    expected: a,
  }
}

const MYSQL_PASSWORDS: Record<'reader' | 'writer' | 'superuser', string> = {
  reader: required('SAMPLE_MYSQL_READER_PASSWORD'),
  writer: required('SAMPLE_MYSQL_WRITER_PASSWORD'),
  superuser: required('SAMPLE_MYSQL_ROOT_PASSWORD'),
}

/** Connection fields for the sample-mysql service (compose service name, database `sample`). */
export function sampleMysql(account: 'reader' | 'writer' | 'superuser') {
  const a = EXPECTED.accounts.mysql[account]
  return {
    type: 'MYSQL' as const,
    host: 'sample-mysql',
    port: 3306,
    database: EXPECTED.schema.mysql,
    username: a.username,
    password: MYSQL_PASSWORDS[account],
    expected: a,
  }
}

const MARIADB_PASSWORDS: Record<'reader' | 'writer' | 'superuser', string> = {
  reader: required('SAMPLE_MARIADB_READER_PASSWORD'),
  writer: required('SAMPLE_MARIADB_WRITER_PASSWORD'),
  superuser: required('SAMPLE_MARIADB_ROOT_PASSWORD'),
}

/** Connection fields for the sample-mariadb service (compose service name, database `sample`). */
export function sampleMariadb(account: 'reader' | 'writer' | 'superuser') {
  const a = EXPECTED.accounts.mariadb[account]
  return {
    type: 'MARIADB' as const,
    host: 'sample-mariadb',
    port: 3306,
    database: EXPECTED.schema.mariadb,
    username: a.username,
    password: MARIADB_PASSWORDS[account],
    expected: a,
  }
}

export type SampleDb = 'pg' | 'mysql' | 'mariadb'

/** Sample connection by name for specs that run the same matrix across engines. */
export function sampleDb(db: SampleDb, account: 'reader' | 'writer' | 'superuser') {
  return { pg: samplePg, mysql: sampleMysql, mariadb: sampleMariadb }[db](account)
}

// ---------- docker (through env.sh, never directly) ----------

/** `docker compose <args>` on the E2E project; env.sh refuses non-E2E projects first. */
export function compose(args: string[], input?: string): string {
  return execFileSync('bash', [resolve(E2E_DIR, 'scripts/env.sh'), 'compose', ...args], {
    cwd: REPO_ROOT,
    encoding: 'utf8',
    input,
    stdio: ['pipe', 'pipe', 'pipe'],
    // `logs backend` of a full run can exceed Node's 1 MiB default.
    maxBuffer: 64 * 1024 * 1024,
    env: { ...process.env, E2E_PROJECT, E2E_HTTP_PORT: HTTP_PORT },
  })
}

/** Runs SQL in metadb as the init superuser (container-local socket). Returns unaligned rows. */
export function metadbSql(sql: string): string[] {
  const out = compose(['exec', '-T', 'metadb', 'psql', '-U', 'postgres', '-d', METADB.db, '-v', 'ON_ERROR_STOP=1', '-Atc', sql])
  return out.split('\n').filter((l) => l.length > 0)
}

/** Runs SQL in sample-pg as the superuser, for specs that need an account of their own there. */
export function samplePgSql(sql: string): string[] {
  const out = compose(['exec', '-T', 'sample-pg', 'psql', '-U', 'postgres', '-d', 'sample', '-v', 'ON_ERROR_STOP=1', '-qAtc', sql])
  return out.split('\n').filter((l) => l.length > 0)
}

/**
 * Runs a script in one of the sample servers as its superuser, for data that no dataset on the sample tables can have.
 * Only in a database of the test's own: the sample database is the same for all specs.
 */
export function sampleServerScript(db: SampleDb, sql: string): void {
  const client = {
    pg: 'psql -U postgres -d postgres -v ON_ERROR_STOP=1 -q',
    mysql: 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --default-character-set=utf8mb4',
    mariadb: 'MYSQL_PWD="$MARIADB_ROOT_PASSWORD" mariadb -uroot --default-character-set=utf8mb4',
  }[db]
  compose(['exec', '-T', `sample-${db}`, 'sh', '-c', client], sql)
}

/** Unique suffix so repeated runs against a kept stack (E2E_KEEP=1) do not collide. */
export function uniq(prefix: string): string {
  return `${prefix}${Date.now().toString(36)}${Math.floor(Math.random() * 1296).toString(36)}`
}
