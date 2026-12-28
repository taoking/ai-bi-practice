import type { User } from '../api/types'

export function personName(p: Pick<User, 'username' | 'displayName'>): string {
  return `${p.displayName}（${p.username}）`
}
