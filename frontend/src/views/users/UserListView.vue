<script setup lang="ts">
// User management (PRD US-05, US-70; ADMIN only, the route guard checks the role).
// Buttons follow auth.can('user.manage'). An admin's own row cannot be disabled or deleted,
// and its role cannot be changed in the edit dialog (the backend checks again: SELF_OPERATION).
import { computed, h, reactive, ref } from 'vue'
import { ElButton, ElMessage, ElMessageBox, ElTableColumn, ElTag } from 'element-plus'
import {
  deleteUser,
  disableUser,
  enableUser,
  listUsers,
} from '../../api/endpoints/users'
import { isApiError, type ApiError } from '../../api/errors'
import type { Id, ResourceInUseDetails, ResourceType, User } from '../../api/types'
import ResourceList from '../../components/common/ResourceList.vue'
import { useConflictReload } from '../../composables/useConflictReload'
import { useList } from '../../composables/useList'
import { ROLE_LABELS, useAuthStore } from '../../stores/auth'
import { formatDateTime } from '../../utils/format'
import ResetPasswordDialog from './ResetPasswordDialog.vue'
import UserFormDialog from './UserFormDialog.vue'
import { handleUserError } from './userErrors'

const RESOURCE_LABELS: Record<ResourceType, string> = {
  DATASOURCE: '数据源',
  DATASET: '数据集',
  CHART: '图表',
  DASHBOARD: '仪表盘',
}
/** How many owned resources the "cannot delete" box lists by name. */
const SHOWN_REFERENCES = 10

const auth = useAuthStore()
const canManage = computed(() => auth.can('user.manage'))

const list = useList<User>({ fetch: (params, signal) => listUsers(params, signal) })
useConflictReload(() => list.reload())

/** `null` = closed; `{}` = create; `{ id }` = edit. */
const formTarget = ref<{ id?: Id } | null>(null)
const resetTarget = ref<User | null>(null)
/** Rows with an enable / disable / delete request in flight (PRD §2.12). */
const busy = reactive(new Set<Id>())

function isSelf(user: User): boolean {
  return user.id === auth.user?.id
}

function openCreate(): void {
  formTarget.value = {}
}

function onSaved(user: User): void {
  const created = formTarget.value?.id === undefined
  formTarget.value = null
  ElMessage.success(created ? `已新建用户「${user.displayName}」` : `已保存「${user.displayName}」`)
  void list.reload()
}

function onPasswordReset(user: User): void {
  resetTarget.value = null
  ElMessage.success(`已重置「${user.displayName}」的密码`)
  // For one's own account this request gets the 401 and leads to the login page.
  void list.reload()
}

/** Runs a row action once at a time; errors are shown the US-05 way. */
async function rowAction(user: User, action: () => Promise<void>): Promise<void> {
  if (busy.has(user.id)) return
  busy.add(user.id)
  try {
    await action()
  } finally {
    busy.delete(user.id)
  }
}

/** ElMessageBox rejects with 'cancel' / 'close' when dismissed. */
async function confirmed(box: Promise<unknown>): Promise<boolean> {
  try {
    await box
    return true
  } catch {
    return false
  }
}

async function setEnabled(user: User, enabled: boolean, ask = true): Promise<void> {
  if (
    ask &&
    !enabled &&
    !(await confirmed(
      ElMessageBox.confirm(
        `禁用后「${user.displayName}」会立即退出登录，且不能再登录，直到重新启用。确定禁用？`,
        '禁用用户',
        { type: 'warning', confirmButtonText: '禁用', cancelButtonText: '取消' },
      ),
    ))
  ) {
    return
  }
  await rowAction(user, async () => {
    try {
      await (enabled ? enableUser(user.id) : disableUser(user.id))
      ElMessage.success(enabled ? `已启用「${user.displayName}」` : `已禁用「${user.displayName}」`)
      void list.reload()
    } catch (e) {
      handleUserError(e)
    }
  })
}

async function remove(user: User): Promise<void> {
  const ok = await confirmed(
    ElMessageBox.confirm(`确定删除用户「${user.displayName}」（${user.username}）？删除后不能恢复。`, '删除用户', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
    }),
  )
  if (!ok) return
  await rowAction(user, async () => {
    try {
      await deleteUser(user.id)
      ElMessage.success(`已删除「${user.displayName}」`)
      void list.reload()
    } catch (e) {
      if (isApiError(e) && e.code === 'RESOURCE_IN_USE') {
        void showInUse(user, e)
        return
      }
      handleUserError(e)
    }
  })
}

function inUseDetails(e: ApiError): ResourceInUseDetails {
  const d = e.details
  return d && 'total' in d ? d : { total: 0 }
}

/** US-05: the user still owns resources → list them and offer to disable instead. */
async function showInUse(user: User, e: ApiError): Promise<void> {
  const { references = [], total } = inUseDetails(e)
  const shown = references.slice(0, SHOWN_REFERENCES)
  const count = Math.max(total, references.length)
  const message = h('div', { 'data-test': 'in-use-message' }, [
    h(
      'p',
      count > 0
        ? `「${user.displayName}」名下还有 ${count} 个资源，不能删除。`
        : `「${user.displayName}」名下还有资源，不能删除。`,
    ),
    shown.length > 0
      ? h(
          'ul',
          shown.map((r) => h('li', { key: `${r.type}-${r.id}` }, `${RESOURCE_LABELS[r.type]}：${r.name}`)),
        )
      : null,
    count > shown.length && shown.length > 0 ? h('p', `……共 ${count} 个`) : null,
    h('p', user.enabled ? '如果不想让他再登录，可以改为禁用该用户。' : '该用户已被禁用。'),
  ])
  if (!user.enabled || isSelf(user)) {
    await confirmed(ElMessageBox.alert(message, '无法删除', { type: 'warning', confirmButtonText: '知道了' }))
    return
  }
  const disable = await confirmed(
    ElMessageBox.confirm(message, '无法删除', {
      type: 'warning',
      confirmButtonText: '改为禁用',
      cancelButtonText: '关闭',
    }),
  )
  if (disable) await setEnabled(user, false, false)
}
</script>

<!-- el-table-column types `row` as a plain record, hence the `row as User` casts below. -->
<template>
  <section class="user-list-view">
    <h2 class="user-list-view__title">
      用户管理
    </h2>
    <resource-list
      :list="list"
      resource-name="用户"
      search-placeholder="按用户名或显示名搜索"
      :can-create="canManage"
      create-text="新建用户"
      @create="openCreate"
    >
      <template #actions>
        <el-button
          v-if="canManage"
          type="primary"
          data-test="user-create"
          @click="openCreate"
        >
          新建用户
        </el-button>
      </template>

      <el-table-column
        prop="username"
        label="用户名"
        sortable="custom"
        min-width="140"
      >
        <template #default="{ row }">
          <span data-test="username">{{ row.username }}</span>
          <el-tag
            v-if="isSelf(row as User)"
            size="small"
            type="info"
            class="user-list-view__self"
          >
            我
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column
        prop="displayName"
        label="显示名"
        sortable="custom"
        min-width="140"
      />
      <el-table-column
        prop="role"
        label="角色"
        sortable="custom"
        width="110"
      >
        <template #default="{ row }">
          {{ ROLE_LABELS[(row as User).role] }}
        </template>
      </el-table-column>
      <el-table-column
        label="状态"
        width="90"
      >
        <template #default="{ row }">
          <el-tag
            :type="row.enabled ? 'success' : 'info'"
            size="small"
            data-test="status"
          >
            {{ row.enabled ? '启用' : '禁用' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column
        prop="createdAt"
        label="创建时间"
        sortable="custom"
        width="170"
      >
        <template #default="{ row }">
          {{ formatDateTime(row.createdAt) }}
        </template>
      </el-table-column>
      <el-table-column
        v-if="canManage"
        label="操作"
        width="260"
        fixed="right"
      >
        <template #default="{ row }">
          <div
            class="user-list-view__actions"
            :data-test="`actions-${row.username}`"
          >
            <el-button
              link
              type="primary"
              data-test="edit"
              @click="formTarget = { id: row.id }"
            >
              编辑
            </el-button>
            <el-button
              link
              type="primary"
              data-test="reset-password"
              @click="resetTarget = row as User"
            >
              重置密码
            </el-button>
            <span
              v-if="isSelf(row as User)"
              class="user-list-view__hint"
              data-test="self-hint"
            >
              不能禁用或删除自己
            </span>
            <template v-else>
              <el-button
                v-if="row.enabled"
                link
                type="warning"
                :disabled="busy.has(row.id)"
                data-test="disable"
                @click="setEnabled(row as User, false)"
              >
                禁用
              </el-button>
              <el-button
                v-else
                link
                type="success"
                :disabled="busy.has(row.id)"
                data-test="enable"
                @click="setEnabled(row as User, true)"
              >
                启用
              </el-button>
              <el-button
                link
                type="danger"
                :disabled="busy.has(row.id)"
                data-test="delete"
                @click="remove(row as User)"
              >
                删除
              </el-button>
            </template>
          </div>
        </template>
      </el-table-column>
    </resource-list>

    <user-form-dialog
      v-if="formTarget"
      :user-id="formTarget.id"
      @saved="onSaved"
      @close="formTarget = null"
      @refresh="list.reload()"
    />
    <reset-password-dialog
      v-if="resetTarget"
      :user="resetTarget"
      @done="onPasswordReset"
      @close="resetTarget = null"
    />
  </section>
</template>

<style scoped>
.user-list-view__title {
  margin: 0 0 16px;
  font-size: 20px;
}

.user-list-view__self {
  margin-left: 6px;
}

.user-list-view__hint {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.user-list-view__actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
}
</style>
