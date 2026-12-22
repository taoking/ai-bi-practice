// Reads the backend's structured query log lines (架构 §2.6.2 step 7, §2.6.4 step 7).
import { compose } from './env'

export type QueryEvent = 'query.executed' | 'query.failed' | 'query.sql_viewed'
export type QueryLogLine = Record<string, string>

/**
 * Lines of `event` whose `key=value` fields equal every entry of `match`, oldest first.
 * The backend logs one ECS JSON object per line; `raw` holds the whole decoded object.
 */
export function queryLog(event: QueryEvent, match: Record<string, string | number>): QueryLogLine[] {
  return compose(['logs', '--no-color', '--no-log-prefix', 'backend'])
    .split('\n')
    .filter((line) => line.startsWith('{') && line.includes(`"${event} `))
    .map((line): QueryLogLine => {
      const entry = JSON.parse(line) as { message: string }
      const fields = [...entry.message.matchAll(/(\w+)=(\S*)/g)].map(([, key, value]) => [key, value])
      return { ...Object.fromEntries(fields), raw: JSON.stringify(entry) }
    })
    .filter((line) => Object.entries(match).every(([key, value]) => line[key] === String(value)))
}
