<script setup lang="ts">
// "使用授权" of a datasource (PRD US-95, 架构 §3.6), ADMIN only: who may use it, saved as a whole with the
// datasource's `version`. A conflict opens the shared dialog, which reloads this panel; nothing is overwritten.
//
// Going from ALL_EDITORS to GRANTED first lists the editors who own datasets of the datasource. When that list
// cannot be read in full the panel says so, here and again before saving: it must never look like "nobody".
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import {
  ElAlert,
  ElButton,
  ElCheckbox,
  ElMessage,
  ElMessageBox,
  ElOption,
  ElRadio,
  ElRadioGroup,
  ElSelect,
  ElTable,
  ElTableColumn,
  ElTag,
} from 'element-plus'
import { getDatasourceAccess, updateDatasourceAccess } from '../../api/endpoints/datasources'
import { isApiError, type ApiError } from '../../api/errors'
import type { DatasourceAccessMode, DatasourceAccessSettings, Id, User } from '../../api/types'
import ErrorNotice from '../../components/common/ErrorNotice.vue'
import { useUnsavedGuard } from '../../components/sql/useUnsavedGuard'
import { useConflictReload } from '../../composables/useConflictReload'
import { ACCESS_MODE_LABELS, ACCESS_SCOPE_NOTICE } from '../../utils/datasourceAccess'
import { formatDateTime } from '../../utils/format'
import { handleApiError, showErrorToast } from '../../utils/handleError'
import { personName } from '../../utils/personName'
import {
  byUsername,
  fetchAffectedEditors,
  fetchAllUsers,
  inactiveReason,
  MAX_GRANTS,
  personOfGrant,
  type AffectedEditors,
  type Person,
} from './accessUsers'

const props = defineProps<{ datasourceId: Id }>()

const emit = defineEmits<{
  /** Read or saved: the page keeps its own copy of the mode and version in step. */
  settings: [settings: DatasourceAccessSettings]
  /** A save succeeded. */
  saved: []
}>()

interface LoadError {
  message: string
  requestId?: string
}

function toLoadError(e: unknown): LoadError {
  if (isApiError(e)) return { message: e.message, requestId: e.requestId }
  console.error(e)
  return { message: '未知错误' }
}

const settings = shallowRef<DatasourceAccessSettings | null>(null)
const settingsError = shallowRef<LoadError | null>(null)
const mode = ref<DatasourceAccessMode>('GRANTED')
const userIds = ref<Id[]>([])
/** From the click on, the confirmation included, so that a second click cannot start another save. */
const saving = ref(false)
/** Backend errors of the last save, by the person they are about. */
const personErrors = shallowRef<ReadonlyMap<Id, string>>(new Map())

const users = shallowRef<User[]>([])
const usersState = ref<'loading' | 'ready' | 'incomplete' | 'failed'>('loading')

const affected = shallowRef<AffectedEditors | null>(null)
const affectedError = shallowRef<LoadError | null>(null)
const affectedLoading = ref(false)

let settingsRequest: AbortController | null = null
let usersRequest: AbortController | null = null
let affectedRequest: AbortController | null = null

const dirty = computed(() => {
  const s = settings.value
  if (!s) return false
  if (mode.value !== s.accessMode || userIds.value.length !== s.grants.length) return true
  const saved = new Set(s.grants.map((g) => g.userId))
  return userIds.value.some((id) => !saved.has(id))
})

const tightening = computed(() => settings.value?.accessMode === 'ALL_EDITORS' && mode.value === 'GRANTED')

useUnsavedGuard({ dirty })
useConflictReload(() => load())

/** Everyone with a known name; the user list, when read, is more recent than the grants. */
const people = computed(() => {
  const map = new Map<Id, Person>()
  for (const g of settings.value?.grants ?? []) map.set(g.userId, personOfGrant(g))
  for (const u of users.value) map.set(u.id, u)
  return map
})

function personOf(id: Id): Person | undefined {
  return people.value.get(id)
}

function nameOf(id: Id): string {
  const p = personOf(id)
  return p ? personName(p) : `用户 #${id}`
}

/** Only EDITORs can be added; people saved on the list may stay in any role. */
const options = computed(() => {
  const saved = new Set(settings.value?.grants.map((g) => g.userId))
  return [...people.value.values()].filter((p) => p.role === 'EDITOR' || saved.has(p.id)).sort(byUsername)
})

interface GrantRow {
  id: Id
  name: string
  inactive: string
  granted: string
  error: string
}

const rows = computed<GrantRow[]>(() => {
  const grants = new Map(settings.value?.grants.map((g) => [g.userId, g]))
  return userIds.value
    .map((id) => ({ id, person: personOf(id), grant: grants.get(id) }))
    .sort((a, b) => byUsername(a.person ?? { username: '' }, b.person ?? { username: '' }))
    .map(({ id, person, grant }) => ({
      id,
      name: nameOf(id),
      inactive: person ? inactiveReason(person) : '',
      granted: grant ? `${grant.grantedByName}，${formatDateTime(grant.grantedAt)}` : '新加，保存后生效',
      error: personErrors.value.get(id) ?? '',
    }))
})

const errorRows = computed(() => rows.value.filter((r) => r.error !== ''))
const tooMany = computed(() => userIds.value.length > MAX_GRANTS)
const canSave = computed(
  () => dirty.value && !saving.value && !tooMany.value && !(tightening.value && affectedLoading.value),
)

/** The affected list could not be read, or not in full. */
const affectedUncertain = computed(
  () => !affected.value || !affected.value.complete || affected.value.unknownOwners.length > 0,
)
const affectedNotListed = computed(
  () => affected.value?.editors.filter((e) => !userIds.value.includes(e.person.id)) ?? [],
)

function apply(next: DatasourceAccessSettings): void {
  settings.value = next
  mode.value = next.accessMode
  userIds.value = next.grants.map((g) => g.userId)
  personErrors.value = new Map()
  emit('settings', next)
}

async function load(): Promise<void> {
  void loadUsers()
  settingsRequest?.abort()
  const request = new AbortController()
  settingsRequest = request
  settings.value = null
  settingsError.value = null
  try {
    const next = await getDatasourceAccess(props.datasourceId, request.signal)
    if (!request.signal.aborted) apply(next)
  } catch (e) {
    if (!request.signal.aborted) settingsError.value = toLoadError(e)
  }
}

function setUsers(next: { items: User[]; complete: boolean }): void {
  users.value = next.items
  usersState.value = next.complete ? 'ready' : 'incomplete'
}

async function loadUsers(): Promise<void> {
  usersRequest?.abort()
  const request = new AbortController()
  usersRequest = request
  usersState.value = 'loading'
  try {
    const next = await fetchAllUsers(request.signal)
    if (!request.signal.aborted) setUsers(next)
  } catch (e) {
    if (request.signal.aborted) return
    if (!isApiError(e)) console.error(e)
    usersState.value = 'failed'
  }
}

function resetAffected(): void {
  affectedRequest?.abort()
  affectedRequest = null
  affected.value = null
  affectedError.value = null
  affectedLoading.value = false
}

async function loadAffected(): Promise<void> {
  resetAffected()
  const request = new AbortController()
  affectedRequest = request
  affectedLoading.value = true
  try {
    const next = await fetchAffectedEditors(props.datasourceId, request.signal)
    if (request.signal.aborted) return
    affected.value = next.affected
    // This read is the newer one.
    usersRequest?.abort()
    setUsers(next.users)
  } catch (e) {
    if (!request.signal.aborted) affectedError.value = toLoadError(e)
  } finally {
    if (affectedRequest === request) affectedLoading.value = false
  }
}

watch(tightening, (on) => {
  if (on) void loadAffected()
  else resetAffected()
})

function setUserIds(next: Id[]): void {
  userIds.value = next
  if (personErrors.value.size === 0) return
  // Someone taken off the list takes the error along; the others keep theirs until the next save.
  personErrors.value = new Map([...personErrors.value].filter(([id]) => next.includes(id)))
}

function setListed(id: Id, listed: boolean): void {
  const others = userIds.value.filter((u) => u !== id)
  setUserIds(listed ? [...others, id] : others)
}

function addAllAffected(): void {
  setUserIds([...userIds.value, ...affectedNotListed.value.map((e) => e.person.id)])
}

/** Tightening while somebody affected is not on the list, or while that is not known, needs a second look. */
async function confirmTightening(): Promise<boolean> {
  if (!tightening.value) return true
  const parts: string[] = []
  if (affectedUncertain.value) parts.push('受影响的编辑者没有取全，可能还有人会失去使用权。')
  const names = affectedNotListed.value.map((e) => personName(e.person))
  if (names.length > 0) {
    parts.push(`这 ${names.length} 名编辑者名下有这个数据源的数据集，但不在授权名单里，保存后不能再使用：${names.join('、')}。`)
  }
  if (parts.length === 0) return true
  try {
    await ElMessageBox.confirm(`${parts.join('')}确定保存？`, '收紧使用范围', {
      type: 'warning',
      confirmButtonText: '仍然保存',
      cancelButtonText: '返回检查',
      // The second click of a double click on the save button lands on the overlay.
      closeOnClickModal: false,
    })
    return true
  } catch {
    return false
  }
}

const USER_PATH = /^userIds\[(\d+)\]$/

/** `userIds[i]` is an index into what was sent; anything else has no place here and becomes a toast. */
function showFieldErrors(submitted: readonly Id[], errors: Record<string, string>, err: ApiError): void {
  const byPerson = new Map<Id, string>()
  const rest: string[] = []
  for (const [path, message] of Object.entries(errors)) {
    const index = USER_PATH.exec(path)?.[1]
    const id = index === undefined ? undefined : submitted[Number(index)]
    if (id === undefined) rest.push(message)
    else byPerson.set(id, message)
  }
  personErrors.value = byPerson
  if (rest.length > 0) showErrorToast({ message: rest.join('；'), requestId: err.requestId })
}

async function save(): Promise<void> {
  const current = settings.value
  if (!current || !canSave.value) return
  saving.value = true
  const submitted = [...userIds.value]
  try {
    if (!(await confirmTightening())) return
    personErrors.value = new Map()
    apply(
      await updateDatasourceAccess(props.datasourceId, {
        accessMode: mode.value,
        userIds: submitted,
        version: current.version,
      }),
    )
    ElMessage.success('使用授权已保存')
    emit('saved')
  } catch (e) {
    handleApiError(e, { onFieldErrors: (errors, err) => showFieldErrors(submitted, errors, err) })
  } finally {
    saving.value = false
  }
}

void load()

onBeforeUnmount(() => {
  settingsRequest?.abort()
  usersRequest?.abort()
  affectedRequest?.abort()
})
</script>

<template>
  <section
    class="access-panel"
    data-test="access-panel"
  >
    <h3 class="access-panel__title">
      使用授权
    </h3>
    <el-alert
      type="info"
      show-icon
      :closable="false"
      :title="ACCESS_SCOPE_NOTICE"
      data-test="access-notice"
    />

    <el-alert
      v-if="settingsError"
      type="error"
      show-icon
      :closable="false"
      title="使用授权加载失败"
      data-test="access-error"
    >
      <error-notice
        :message="settingsError.message"
        :request-id="settingsError.requestId"
      />
      <el-button
        size="small"
        data-test="access-retry"
        @click="load"
      >
        重试
      </el-button>
    </el-alert>
    <div
      v-else-if="!settings"
      class="access-panel__muted"
      data-test="access-loading"
    >
      加载中…
    </div>

    <template v-else>
      <el-radio-group
        v-model="mode"
        class="access-panel__modes"
        :disabled="saving"
        aria-label="使用范围"
        data-test="access-mode"
      >
        <div>
          <el-radio
            value="ALL_EDITORS"
            data-test="mode-all"
          >
            {{ ACCESS_MODE_LABELS.ALL_EDITORS }}
          </el-radio>
          <p class="access-panel__mode-text">
            每个编辑者都能查看它的所有表和数据，并用它做图。
          </p>
        </div>
        <div>
          <el-radio
            value="GRANTED"
            data-test="mode-granted"
          >
            {{ ACCESS_MODE_LABELS.GRANTED }}
          </el-radio>
          <p
            class="access-panel__mode-text"
            data-test="mode-granted-text"
          >
            只有管理员和名单里的编辑者能用它。已保存的图表、报表、仪表盘筛选器和联动仍对各自可见范围内的用户开放，不会因此收回。
          </p>
        </div>
      </el-radio-group>

      <el-alert
        v-if="mode === 'ALL_EDITORS'"
        type="warning"
        show-icon
        :closable="false"
        title="这个数据源对所有编辑者开放。下面的名单会保留，但不起作用。"
        data-test="all-editors-warning"
      />

      <div
        v-if="tightening"
        class="access-panel__affected"
        data-test="affected"
      >
        <h4 class="access-panel__subtitle">
          受影响的编辑者
        </h4>
        <p class="access-panel__text">
          收紧后，不在授权名单里的编辑者不能再使用这个数据源，包括用自己的数据集。下面是名下有这个数据源的数据集的编辑者，勾选后加入名单。
        </p>
        <p
          class="access-panel__text"
          data-test="affected-caveat"
        >
          只用别人的数据集做图的编辑者不在这里列出，他们同样会受影响，需要时请在授权名单里添加。
        </p>
        <div
          v-if="affectedLoading"
          class="access-panel__muted"
          data-test="affected-loading"
        >
          正在查找受影响的编辑者…
        </div>
        <el-alert
          v-else-if="affectedError"
          type="error"
          show-icon
          :closable="false"
          title="没有取到受影响的编辑者，不能据此认为没有人受影响"
          data-test="affected-error"
        >
          <error-notice
            :message="affectedError.message"
            :request-id="affectedError.requestId"
          />
          <el-button
            size="small"
            data-test="affected-retry"
            @click="loadAffected"
          >
            重试
          </el-button>
        </el-alert>
        <template v-else-if="affected">
          <el-alert
            v-if="affectedUncertain"
            type="warning"
            show-icon
            :closable="false"
            title="名单可能不全"
            data-test="affected-incomplete"
          >
            <p
              v-if="!affected.complete"
              class="access-panel__text"
            >
              读取期间数据集或用户有变化，可能漏了人。
            </p>
            <p
              v-if="affected.unknownOwners.length > 0"
              class="access-panel__text"
            >
              查不到这些数据集所有者的角色：{{ affected.unknownOwners.join('、') }}。
            </p>
            <el-button
              size="small"
              data-test="affected-reload"
              @click="loadAffected"
            >
              重新获取
            </el-button>
          </el-alert>
          <template v-if="affected.editors.length > 0">
            <div class="access-panel__affected-list">
              <el-checkbox
                v-for="e in affected.editors"
                :key="e.person.id"
                :model-value="userIds.includes(e.person.id)"
                :disabled="saving"
                :data-test="`affected-${e.person.id}`"
                @update:model-value="setListed(e.person.id, $event === true)"
              >
                {{ personName(e.person) }}：{{ e.datasetCount }} 个数据集{{ inactiveReason(e.person) ? `，${inactiveReason(e.person)}` : '' }}
              </el-checkbox>
            </div>
            <el-button
              size="small"
              :disabled="saving || affectedNotListed.length === 0"
              data-test="affected-add-all"
              @click="addAllAffected"
            >
              全部加入名单
            </el-button>
          </template>
          <p
            v-else-if="!affectedUncertain"
            class="access-panel__text"
            data-test="affected-none"
          >
            没有编辑者名下有这个数据源的数据集。
          </p>
        </template>
      </div>

      <div class="access-panel__grants">
        <h4 class="access-panel__subtitle">
          授权名单
        </h4>
        <el-select
          :model-value="userIds"
          class="access-panel__select"
          multiple
          filterable
          collapse-tags
          :max-collapse-tags="3"
          :multiple-limit="MAX_GRANTS"
          :loading="usersState === 'loading'"
          :disabled="saving"
          placeholder="选择编辑者"
          no-match-text="没有匹配的编辑者"
          no-data-text="没有可选的编辑者"
          aria-label="授权名单"
          data-test="grant-select"
          @update:model-value="setUserIds($event as Id[])"
        >
          <el-option
            v-for="p in options"
            :key="p.id"
            :value="p.id"
            :label="inactiveReason(p) ? `${personName(p)}，${inactiveReason(p)}` : personName(p)"
          />
        </el-select>
        <span
          class="access-panel__muted"
          data-test="grant-count"
        >已选 {{ userIds.length }} 人，最多 {{ MAX_GRANTS }} 人</span>
      </div>
      <el-alert
        v-if="usersState === 'failed' || usersState === 'incomplete'"
        type="warning"
        show-icon
        :closable="false"
        :title="usersState === 'failed' ? '编辑者列表加载失败，暂时不能添加新的编辑者' : '读取期间用户有变化，可选的编辑者可能不全'"
        data-test="users-problem"
      >
        <el-button
          size="small"
          data-test="users-retry"
          @click="loadUsers"
        >
          重新获取
        </el-button>
      </el-alert>
      <el-alert
        v-if="tooMany"
        type="error"
        show-icon
        :closable="false"
        :title="`授权名单最多 ${MAX_GRANTS} 人，请先移除一些`"
        data-test="too-many"
      />
      <el-alert
        v-if="errorRows.length > 0"
        type="error"
        show-icon
        :closable="false"
        title="没有保存，请先处理名单里的这些人"
        data-test="grant-errors"
      >
        <div
          v-for="r in errorRows"
          :key="r.id"
        >
          {{ r.name }}：{{ r.error }}
        </div>
      </el-alert>

      <el-table
        v-if="rows.length > 0"
        :data="rows"
        row-key="id"
        size="small"
        max-height="320"
        data-test="grant-table"
      >
        <el-table-column
          label="编辑者"
          min-width="220"
        >
          <template #default="{ row }">
            <div :data-test="`grant-${row.id}`">
              {{ row.name }}
              <el-tag
                v-if="row.inactive"
                type="info"
                size="small"
                data-test="grant-inactive"
              >
                {{ row.inactive }}
              </el-tag>
              <div
                v-if="row.error"
                class="access-panel__error"
                data-test="grant-error"
              >
                {{ row.error }}
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column
          prop="granted"
          label="授权人和时间"
          min-width="220"
        />
        <el-table-column
          label="操作"
          width="90"
        >
          <template #default="{ row }">
            <el-button
              link
              type="danger"
              :disabled="saving"
              :data-test="`grant-remove-${row.id}`"
              @click="setListed(row.id, false)"
            >
              移除
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <p
        v-else
        class="access-panel__muted"
        data-test="grant-empty"
      >
        {{ mode === 'GRANTED' ? '名单为空，只有管理员能用这个数据源。' : '名单为空。' }}
      </p>

      <div class="access-panel__footer">
        <el-button
          type="primary"
          :loading="saving"
          :disabled="!canSave"
          data-test="access-save"
          @click="save"
        >
          保存授权
        </el-button>
        <span
          v-if="dirty"
          class="access-panel__muted"
          data-test="access-dirty"
        >有未保存的修改</span>
      </div>
    </template>
  </section>
</template>

<style scoped>
.access-panel {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.access-panel__title,
.access-panel__subtitle,
.access-panel__text {
  margin: 0;
}

.access-panel__title {
  font-size: 16px;
}

.access-panel__subtitle {
  font-size: 14px;
}

.access-panel__text {
  font-size: 13px;
  line-height: 1.6;
}

.access-panel__modes {
  display: flex;
  flex-direction: column;
  gap: 4px;
  align-items: flex-start;
}

.access-panel__mode-text {
  margin: 0 0 0 22px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--el-text-color-secondary);
}

.access-panel__affected {
  display: flex;
  flex-direction: column;
  gap: 8px;
  align-items: flex-start;
  padding: 12px;
  border: 1px solid var(--el-color-warning-light-5);
  border-radius: 4px;
}

.access-panel__affected-list {
  display: flex;
  flex-direction: column;
  max-height: 240px;
  overflow-y: auto;
}

.access-panel__grants,
.access-panel__footer {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  align-items: center;
}

.access-panel__select {
  width: 480px;
}

.access-panel__muted {
  margin: 0;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.access-panel__error {
  color: var(--el-color-danger);
}
</style>
