<script setup lang="ts">
// "可见范围" of a chart, dashboard or report (PRD US-97, US-98; 按人可见范围设计 §8.1), for ADMINs and the EDITOR who
// owns it. Render it with `v-if`: every opening reads mode and list again, because a list that is out of date can make
// the backend refuse even a removal (somebody on it was deleted, which looks like adding a person).
// - The list is saved as a whole and kept, but has no effect, while the mode is not "指定的人".
// - `saved` carries the version before the change, see `applyVisibility`.
// - Refused for want of a datasource grant: said in place, the draft stays, narrowing still works.
import { computed, onBeforeUnmount, ref, shallowRef } from 'vue'
import { ElAlert, ElButton, ElDialog, ElMessage, ElMessageBox, ElRadio, ElRadioGroup, ElTag } from 'element-plus'
import { getChartVisibility, updateChartVisibility } from '../../api/endpoints/charts'
import { getDashboardVisibility, updateDashboardVisibility } from '../../api/endpoints/dashboards'
import { getReportVisibility, updateReportVisibility } from '../../api/endpoints/reports'
import { isApiError, type ApiError } from '../../api/errors'
import type {
  Id,
  ReportVisibility,
  ReportVisibilitySettings,
  ReportVisibilityUpdateRequest,
  ResourceVisibilityUpdateRequest,
  SelectableUser,
  VisibilityUser,
} from '../../api/types'
import { useConflictReload } from '../../composables/useConflictReload'
import { useAuthStore } from '../../stores/auth'
import { isNotGranted } from '../../utils/datasourceAccess'
import { handleApiError, showErrorToast } from '../../utils/handleError'
import { personName } from '../../utils/personName'
import { MAX_VISIBLE_USERS, type VisibilityChange } from '../../utils/visibility'
import ErrorNotice from './ErrorNotice.vue'
import NotGrantedNotice from './NotGrantedNotice.vue'
import VisibilityUserPicker from './VisibilityUserPicker.vue'

type Kind = 'CHART' | 'DASHBOARD' | 'REPORT'

const props = defineProps<{
  kind: Kind
  resource: { id: Id; name: string; ownerId: Id }
}>()
const emit = defineEmits<{
  close: []
  saved: [change: VisibilityChange]
  /** The resource is gone, or the user may not see it or change its visibility any more. */
  refused: [error: ApiError]
}>()
/** What the visibility means for this kind of resource; charts and reports have a text of their own (§8.1). */
defineSlots<{
  notice?: (scope: {
    visibility: ReportVisibility
    /** What to add when the change is refused for want of a datasource grant. */
    setRefusalHint: (text: string | null) => void
  }) => unknown
}>()

interface VisibilityApi {
  get(id: Id, signal: AbortSignal): Promise<ReportVisibilitySettings>
  update(id: Id, body: ReportVisibilityUpdateRequest): Promise<ReportVisibilitySettings>
}
// Charts and dashboards are never offered `UNPUBLISHED`.
const APIS: Readonly<Record<Kind, VisibilityApi>> = {
  CHART: {
    get: (id, signal) => getChartVisibility(id, signal),
    update: (id, body) => updateChartVisibility(id, body as ResourceVisibilityUpdateRequest),
  },
  DASHBOARD: {
    get: (id, signal) => getDashboardVisibility(id, signal),
    update: (id, body) => updateDashboardVisibility(id, body as ResourceVisibilityUpdateRequest),
  },
  REPORT: {
    get: (id, signal) => getReportVisibility(id, signal),
    update: (id, body) => updateReportVisibility(id, body),
  },
}

const RISK_NOTICES: Readonly<Partial<Record<Kind, string>>> = {
  CHART: '可见范围内的用户都能看到这张图的数据，即使他们没有该数据源的使用授权。',
  REPORT: '发布后，可见范围内的用户都能查看和导出结果，并看到参数字段的全部取值，即使他们没有该数据源的使用授权。',
}

type Member = Pick<VisibilityUser, 'username' | 'displayName' | 'role' | 'enabled'> & { id: Id }

const auth = useAuthStore()
// The page may move on to another resource while a save is under way.
const { kind, resource } = props
const isReport = kind === 'REPORT'
const api = APIS[kind]

const settings = shallowRef<ReportVisibilitySettings | null>(null)
const loadError = shallowRef<{ message: string; requestId?: string } | null>(null)
const mode = ref<ReportVisibility>('SPECIFIC_USERS')
const members = shallowRef<Member[]>([])
/** From the click on, the confirmation included. */
const saving = ref(false)
const notGranted = ref(false)
const refusalHint = ref<string | null>(null)
/** Backend errors of the last save, by the person they are about. */
const memberErrors = shallowRef<ReadonlyMap<Id, string>>(new Map())
let request: AbortController | null = null
let disposed = false

const memberIds = computed<ReadonlySet<Id>>(() => new Set(members.value.map((m) => m.id)))
const full = computed(() => members.value.length >= MAX_VISIBLE_USERS)
const dirty = computed(() => {
  const s = settings.value
  if (!s) return false
  return (
    mode.value !== s.visibility ||
    s.users.length !== members.value.length ||
    s.users.some((u) => !memberIds.value.has(u.userId))
  )
})
const canSave = computed(() => dirty.value && !saving.value)

const ownedByMe = resource.ownerId === auth.user?.id
const owner = ownedByMe ? '你' : '所有者'
// An owner who is a VIEWER now is treated like everybody else (§6.5). The page does not know the present role of
// somebody else, so the text covers both cases.
const formerOwnerNote = ownedByMe ? '' : '（所有者降为查看者后，只有管理员可见）'
const formerOwnerListNote = ownedByMe ? '' : '（所有者降为查看者后，在名单里才可见）'
const options = computed<{ value: ReportVisibility; label: string; hint?: string }[]>(() => {
  const count = members.value.length
  const published = isReport ? '已发布 — ' : ''
  return [
    ...(isReport
      ? [{
          value: 'UNPUBLISHED' as const,
          label: '未发布（草稿）',
          hint: `仅${owner}和管理员可见${formerOwnerNote}，需要数据源使用授权才能取数`,
        }]
      : []),
    {
      value: 'SPECIFIC_USERS',
      label: `${published}仅指定的人`,
      hint: count === 0
        ? `仅${owner}和管理员可见${formerOwnerNote}`
        : `名单里的 ${count} 人、${owner}和管理员可见${formerOwnerListNote}`,
    },
    { value: 'ALL_USERS', label: `${published}所有登录用户` },
  ]
})

function memberTags(m: Member): string[] {
  const tags: string[] = []
  if (!m.enabled) tags.push('已停用')
  if (m.role === 'ADMIN') tags.push('当前是管理员，默认可见')
  else if (m.id === resource.ownerId) tags.push(m.role === 'VIEWER' ? '原所有者，当前为查看者' : '当前是所有者，默认可见')
  return tags
}

function toMember({ userId, username, displayName, role, enabled }: VisibilityUser): Member {
  return { id: userId, username, displayName, role, enabled }
}

function isRefusal(e: unknown): e is ApiError {
  return isApiError(e) && ['RESOURCE_NOT_VISIBLE', 'FORBIDDEN', 'NOT_FOUND'].includes(e.code)
}

async function load(): Promise<void> {
  request?.abort()
  const c = new AbortController()
  request = c
  settings.value = null
  loadError.value = null
  notGranted.value = false
  memberErrors.value = new Map()
  try {
    const next = await api.get(resource.id, c.signal)
    if (request !== c) return
    settings.value = next
    mode.value = next.visibility
    members.value = next.users.map(toMember)
  } catch (e) {
    if (request !== c) return
    if (isRefusal(e)) {
      emit('refused', e)
      return
    }
    if (!isApiError(e)) console.error(e)
    loadError.value = isApiError(e) ? { message: e.message, requestId: e.requestId } : { message: '未知错误' }
  }
}

/** On top, where it can be seen in a long list. */
function add(user: SelectableUser): void {
  if (full.value || memberIds.value.has(user.id)) return
  members.value = [{ ...user, enabled: true }, ...members.value]
}

function remove(id: Id): void {
  members.value = members.value.filter((m) => m.id !== id)
  memberErrors.value = new Map([...memberErrors.value].filter(([errorId]) => errorId !== id))
}

async function confirmUnpublish(from: ReportVisibility): Promise<boolean> {
  if (mode.value !== 'UNPUBLISHED' || from === 'UNPUBLISHED') return true
  try {
    await ElMessageBox.confirm(
      `确定取消发布报表「${resource.name}」？取消后只有所有者和管理员能看到它${formerOwnerNote}，名单会保留。` +
        '再次发布，包括只发布给指定的人，需要有它用到的全部数据源的使用授权。',
      '取消发布报表',
      { type: 'warning', confirmButtonText: '取消发布', cancelButtonText: '返回', closeOnClickModal: false },
    )
    return true
  } catch {
    return false
  }
}

const USER_PATH = /^userIds\[(\d+)\]$/

/** `userIds[i]` is an index into what was sent; anything else has no place here and becomes a toast. */
function showFieldErrors(submitted: readonly Id[], errors: Record<string, string>, err: ApiError): void {
  const byMember = new Map<Id, string>()
  const rest: string[] = []
  for (const [path, message] of Object.entries(errors)) {
    const index = USER_PATH.exec(path)?.[1]
    const id = index === undefined ? undefined : submitted[Number(index)]
    if (id === undefined) rest.push(message)
    else byMember.set(id, message)
  }
  memberErrors.value = byMember
  if (rest.length > 0) showErrorToast({ message: rest.join('；'), requestId: err.requestId })
}

async function save(): Promise<void> {
  const current = settings.value
  if (!current || !canSave.value) return
  saving.value = true
  try {
    if (!(await confirmUnpublish(current.visibility)) || disposed) return
    notGranted.value = false
    memberErrors.value = new Map()
    const userIds = members.value.map((m) => m.id)
    try {
      const next = await api.update(resource.id, { visibility: mode.value, userIds, version: current.version })
      ElMessage.success(`「${resource.name}」的可见范围已保存`)
      if (!disposed) emit('saved', { settings: next, previousVersion: current.version })
    } catch (e) {
      // Somebody who left the page and thinks the resource is no longer public has to know.
      if (disposed) {
        if (isApiError(e) && e.code !== 'UNAUTHENTICATED') {
          showErrorToast({ message: `「${resource.name}」的可见范围没有保存：${e.message}`, requestId: e.requestId })
        }
      } else if (isNotGranted(e)) notGranted.value = true
      else if (isRefusal(e)) emit('refused', e)
      else handleApiError(e, { onFieldErrors: (errors, err) => showFieldErrors(userIds, errors, err) })
    }
  } finally {
    saving.value = false
  }
}

function setRefusalHint(text: string | null): void {
  refusalHint.value = text
}

function close(): void {
  if (!saving.value) emit('close')
}

// On top of the page's own: after a conflict it is this dialog that has to be read again.
useConflictReload(() => load())
void load()

onBeforeUnmount(() => {
  disposed = true
  request?.abort()
  request = null
})
</script>

<template>
  <el-dialog
    :model-value="true"
    :title="`可见范围 · ${resource.name}`"
    width="min(600px, 92vw)"
    top="6vh"
    append-to-body
    :close-on-click-modal="false"
    :close-on-press-escape="!saving"
    :show-close="!saving"
    data-test="visibility-dialog"
    @update:model-value="close"
  >
    <el-alert
      v-if="loadError"
      type="error"
      show-icon
      :closable="false"
      title="可见范围加载失败"
      data-test="visibility-load-error"
    >
      <error-notice
        :message="loadError.message"
        :request-id="loadError.requestId"
      />
      <el-button
        size="small"
        data-test="visibility-retry"
        @click="load"
      >
        重试
      </el-button>
    </el-alert>
    <p
      v-else-if="!settings"
      class="visibility-dialog__note"
      data-test="visibility-loading"
    >
      加载中…
    </p>

    <div
      v-else
      class="visibility-dialog"
    >
      <slot
        name="notice"
        :visibility="mode"
        :set-refusal-hint="setRefusalHint"
      >
        <el-alert
          v-if="RISK_NOTICES[kind]"
          type="warning"
          show-icon
          :closable="false"
          :title="RISK_NOTICES[kind]"
          data-test="visibility-notice"
        />
      </slot>

      <el-radio-group
        v-model="mode"
        class="visibility-dialog__modes"
        :disabled="saving"
        aria-label="可见范围"
        data-test="visibility-mode"
      >
        <div
          v-for="o in options"
          :key="o.value"
        >
          <el-radio
            :value="o.value"
            :data-test="`mode-${o.value}`"
          >
            {{ o.label }}
          </el-radio>
          <p
            v-if="o.hint"
            class="visibility-dialog__hint"
            :data-test="`mode-hint-${o.value}`"
          >
            {{ o.hint }}
          </p>
        </div>
      </el-radio-group>

      <visibility-user-picker
        v-if="mode === 'SPECIFIC_USERS'"
        :owner-id="resource.ownerId"
        :listed-ids="memberIds"
        :disabled="saving || full"
        @add="add"
      />

      <template v-if="mode === 'SPECIFIC_USERS' || members.length > 0">
        <h4 class="visibility-dialog__subtitle">
          可见名单
          <span
            class="visibility-dialog__note"
            data-test="member-count"
          >{{ members.length }} 人，最多 {{ MAX_VISIBLE_USERS }} 人</span>
        </h4>
        <p
          v-if="mode !== 'SPECIFIC_USERS'"
          class="visibility-dialog__note"
          data-test="list-inactive"
        >
          名单会保留，但现在不起作用。改为“仅指定的人”后生效。
        </p>
        <p
          v-if="members.length === 0"
          class="visibility-dialog__note"
          data-test="member-empty"
        >
          名单是空的
        </p>
        <ul
          v-else
          class="visibility-dialog__members"
          data-test="member-list"
        >
          <li
            v-for="m in members"
            :key="m.id"
            class="visibility-dialog__member"
            :data-test="`member-${m.id}`"
          >
            <div class="visibility-dialog__person">
              {{ personName(m) }}
              <el-tag
                v-for="tag in memberTags(m)"
                :key="tag"
                size="small"
                type="info"
                data-test="member-tag"
              >
                {{ tag }}
              </el-tag>
              <div
                v-if="memberErrors.get(m.id)"
                class="visibility-dialog__error"
                role="alert"
                data-test="member-error"
              >
                {{ memberErrors.get(m.id) }}
              </div>
            </div>
            <el-button
              link
              type="danger"
              size="small"
              :disabled="saving"
              :aria-label="`移除 ${personName(m)}`"
              :data-test="`member-remove-${m.id}`"
              @click="remove(m.id)"
            >
              移除
            </el-button>
          </li>
        </ul>
      </template>

      <el-alert
        v-if="memberErrors.size > 0"
        type="error"
        show-icon
        :closable="false"
        title="没有保存，请先处理名单里标出的人"
        data-test="member-errors"
      />
      <not-granted-notice
        v-if="notGranted"
        :title="`你没有相关数据源的使用授权，不能扩大可见范围${isReport ? '或发布' : ''}；缩小可见范围仍可保存。`"
        data-test="visibility-not-granted"
      >
        {{ refusalHint }}
      </not-granted-notice>
    </div>

    <template #footer>
      <el-button
        :disabled="saving"
        data-test="visibility-cancel"
        @click="close"
      >
        取消
      </el-button>
      <el-button
        type="primary"
        :loading="saving"
        :disabled="!canSave"
        data-test="visibility-save"
        @click="save"
      >
        保存
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.visibility-dialog {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.visibility-dialog__modes {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
}

.visibility-dialog__hint {
  margin: 0 0 0 22px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.visibility-dialog__subtitle {
  margin: 0;
}

.visibility-dialog__note {
  margin: 0;
  font-size: 13px;
  font-weight: normal;
  color: var(--el-text-color-secondary);
}

.visibility-dialog__members {
  max-height: 240px;
  margin: 0;
  padding: 0;
  overflow-y: auto;
  list-style: none;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
}

.visibility-dialog__member {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 10px;
}

.visibility-dialog__person {
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
}

.visibility-dialog__error {
  font-size: 12px;
  color: var(--el-color-danger);
}
</style>
