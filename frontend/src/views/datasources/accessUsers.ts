// Who the access panel is about (PRD US-95): people on the list, and the editors a tightening would hit.
import { listDatasets } from '../../api/endpoints/datasets'
import { listUsers } from '../../api/endpoints/users'
import { fetchAllPages, type AllPages } from '../../api/fetchAllPages'
import type { DatasourceGrant, Id, User } from '../../api/types'
import { ROLE_LABELS } from '../../stores/auth'

/** Same limit as `userIds` in openapi.yaml. */
export const MAX_GRANTS = 500

export type Person = Pick<User, 'id' | 'username' | 'displayName' | 'role' | 'enabled'>

export function personOfGrant(g: DatasourceGrant): Person {
  return { id: g.userId, username: g.username, displayName: g.displayName, role: g.role, enabled: g.enabled }
}

export function personName(p: Pick<Person, 'username' | 'displayName'>): string {
  return `${p.displayName}（${p.username}）`
}

/** Why a grant has no effect right now; empty when it has. */
export function inactiveReason(p: Pick<Person, 'role' | 'enabled'>): string {
  if (p.role !== 'EDITOR') return `当前是${ROLE_LABELS[p.role]}，不生效`
  return p.enabled ? '' : '已禁用'
}

export function byUsername(a: Pick<Person, 'username'>, b: Pick<Person, 'username'>): number {
  return a.username.localeCompare(b.username, 'en', { sensitivity: 'base' })
}

/** Users of all roles: the contract has no filter by role. */
export function fetchAllUsers(signal: AbortSignal): Promise<AllPages<User>> {
  return fetchAllPages((params) => listUsers({ ...params, sort: 'createdAt,asc' }, signal))
}

export interface AffectedEditor {
  person: Person
  datasetCount: number
}

export interface AffectedEditors {
  editors: AffectedEditor[]
  /** Dataset owners missing in the user list; their role is unknown. */
  unknownOwners: string[]
  /** False when the datasets or users changed while they were read. */
  complete: boolean
}

/**
 * The EDITORs owning datasets of the datasource (架构 §3.6). Editors who only make charts on other people's datasets
 * are not found this way; the panel says so. The users are read after the datasets, so that an owner created in
 * between is known.
 */
export async function fetchAffectedEditors(
  datasourceId: Id,
  signal: AbortSignal,
): Promise<{ affected: AffectedEditors; users: AllPages<User> }> {
  const datasets = await fetchAllPages((params) =>
    listDatasets({ ...params, sort: 'createdAt,asc', datasourceId }, signal),
  )
  const users = await fetchAllUsers(signal)
  const usersById = new Map(users.items.map((u) => [u.id, u]))
  const editors = new Map<Id, AffectedEditor>()
  const unknown = new Map<Id, string>()
  for (const d of datasets.items) {
    const person = usersById.get(d.ownerId)
    if (!person) {
      unknown.set(d.ownerId, d.ownerName)
    } else if (person.role === 'EDITOR') {
      const entry = editors.get(person.id)
      if (entry) entry.datasetCount += 1
      else editors.set(person.id, { person, datasetCount: 1 })
    }
  }
  return {
    affected: {
      editors: [...editors.values()].sort((a, b) => byUsername(a.person, b.person)),
      unknownOwners: [...unknown.values()],
      complete: datasets.complete && users.complete,
    },
    users,
  }
}
