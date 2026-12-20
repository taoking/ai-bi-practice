// SQL identifier formatting and cursor insertion helpers for the SQL editor (PRD US-34, ADR-006).
import type { DatasourceType, SourceColumn, SourceTable } from '../../api/types'

/**
 * Common SQL reserved keywords that should be quoted when inserted as identifiers so the resulting
 * SQL remains valid across PostgreSQL, MySQL and MariaDB.
 */
const RESERVED_KEYWORDS = new Set([
  'all',
  'alter',
  'and',
  'any',
  'as',
  'asc',
  'between',
  'by',
  'case',
  'cast',
  'check',
  'constraint',
  'create',
  'cross',
  'current_date',
  'current_time',
  'current_timestamp',
  'current_user',
  'default',
  'delete',
  'desc',
  'distinct',
  'drop',
  'else',
  'end',
  'except',
  'exists',
  'false',
  'fetch',
  'for',
  'foreign',
  'from',
  'full',
  'grant',
  'group',
  'having',
  'in',
  'index',
  'inner',
  'insert',
  'intersect',
  'into',
  'is',
  'join',
  'key',
  'lateral',
  'leading',
  'left',
  'like',
  'limit',
  'natural',
  'not',
  'null',
  'offset',
  'on',
  'only',
  'or',
  'order',
  'outer',
  'over',
  'primary',
  'references',
  'right',
  'sample', // JSqlParser 5.4 reserves SAMPLE, including in qualified table references.
  'select',
  'set',
  'some',
  'table',
  'then',
  'to',
  'trailing',
  'true',
  'union',
  'unique',
  'update',
  'user',
  'using',
  'values',
  'when',
  'where',
  'window',
  'with',
])

/** PostgreSQL folds unquoted uppercase letters to lowercase, so only lowercase ASCII stays unquoted. */
const PG_PLAIN_IDENT = /^[a-z_][a-z0-9_]*$/
/** MySQL and MariaDB allow ASCII letters/digits/underscore when unquoted (ADR-006 §四.2). */
const MYSQL_PLAIN_IDENT = /^[A-Za-z_][A-Za-z0-9_]*$/

/** Returns true when `name` can be written without quotes for `dialect`. */
export function isPlainIdentifier(name: string, dialect: DatasourceType): boolean {
  if (!name) return false
  const pattern = dialect === 'POSTGRESQL' ? PG_PLAIN_IDENT : MYSQL_PLAIN_IDENT
  return pattern.test(name) && !RESERVED_KEYWORDS.has(name.toLowerCase())
}

/**
 * Formats a single identifier (schema, table, or column) for `dialect`:
 * - Safe unquoted identifiers stay clean (`unit_price`, `sales_orders`).
 * - Identifiers with non-ASCII characters, spaces, symbols, uppercase (PG), or reserved keywords
 *   are quoted (`"备注 note"` for PostgreSQL, `` `备注 note` `` for MySQL and MariaDB).
 */
export function formatIdentifier(name: string, dialect: DatasourceType): string {
  if (isPlainIdentifier(name, dialect)) return name
  if (dialect !== 'POSTGRESQL') {
    return `\`${name.replaceAll('`', '``')}\``
  }
  return `"${name.replaceAll('"', '""')}"`
}

/**
 * Formats a table reference for insertion into the SQL editor:
 * - PostgreSQL always includes the schema prefix (`schema.table`, required by ADR-006 §四.5 because
 *   `search_path` is fixed to `pg_catalog`).
 * - MySQL and MariaDB insert the table identifier directly (defaults to the datasource's configured database).
 */
export function formatTableRef(table: Pick<SourceTable, 'schema' | 'name'>, dialect: DatasourceType): string {
  if (dialect === 'POSTGRESQL' && table.schema) {
    return `${formatIdentifier(table.schema, 'POSTGRESQL')}.${formatIdentifier(table.name, 'POSTGRESQL')}`
  }
  return formatIdentifier(table.name, dialect)
}

/** Formats a column name for insertion into the SQL editor. */
export function formatColumnRef(column: Pick<SourceColumn, 'name'>, dialect: DatasourceType): string {
  return formatIdentifier(column.name, dialect)
}

const NEEDS_SPACE_BEFORE = /[A-Za-z0-9_"`',)]/
const NEEDS_SPACE_AFTER = /[A-Za-z0-9_"`'(]/

/**
 * Computes the text to insert at `[from, to]` in `doc`, adding surrounding spaces when adjacent
 * tokens would otherwise merge (e.g. `SELECT|FROM` → `SELECT col FROM`), while preserving tight
 * joins after `.` or `(` (e.g. `t.|` → `t.col`).
 */
export function computeInsertionText(doc: string, from: number, to: number, snippet: string): string {
  if (!snippet) return ''
  const clampedFrom = Math.max(0, Math.min(from, doc.length))
  const clampedTo = Math.max(clampedFrom, Math.min(to, doc.length))
  const prevChar = clampedFrom > 0 ? doc[clampedFrom - 1] : ''
  const nextChar = clampedTo < doc.length ? doc[clampedTo] : ''

  const leadingSpace = prevChar !== '' && NEEDS_SPACE_BEFORE.test(prevChar) && !/^\s/.test(snippet) ? ' ' : ''
  const trailingSpace = nextChar !== '' && NEEDS_SPACE_AFTER.test(nextChar) && !/\s$/.test(snippet) ? ' ' : ''
  return `${leadingSpace}${snippet}${trailingSpace}`
}
