<script setup lang="ts">
// Finds people for the list of `VisibilityDialog`: enabled users who are not ADMIN, searched and paged by the backend.
import { computed, onBeforeUnmount, ref, shallowRef } from 'vue'
import { ElButton, ElInput, ElTag } from 'element-plus'
import { listSelectableUsers } from '../../api/endpoints/users'
import { isApiError } from '../../api/errors'
import type { Id, SelectableUser } from '../../api/types'
import { normalizeSearch, SEARCH_DEBOUNCE_MS } from '../../composables/useList'
import { ROLE_LABELS } from '../../stores/auth'
import { personName } from '../../utils/personName'
import ErrorNotice from './ErrorNotice.vue'

const PAGE_SIZE = 50

const props = defineProps<{
  ownerId: Id
  /** Already on the list. */
  listedIds: ReadonlySet<Id>
  disabled: boolean
}>()
const emit = defineEmits<{ add: [user: SelectableUser] }>()

const search = ref('')
const users = shallowRef<SelectableUser[]>([])
const hasMore = ref(false)
const loading = ref(false)
const error = shallowRef<{ message: string; requestId?: string } | null>(null)
let query = ''
let page = 1
let controller: AbortController | null = null
let timer: ReturnType<typeof setTimeout> | undefined

/** The owner sees it anyway, but not after becoming a VIEWER: then an ADMIN can put them on the list. */
const offered = computed(() => users.value.filter((u) => u.id !== props.ownerId || u.role === 'VIEWER'))

async function load(nextPage: number): Promise<void> {
  controller?.abort()
  const c = new AbortController()
  controller = c
  page = nextPage
  loading.value = true
  error.value = null
  try {
    const res = await listSelectableUsers({ page, size: PAGE_SIZE, ...(query ? { q: query } : {}) }, c.signal)
    if (controller !== c) return
    // Somebody may have moved to the next page in between.
    const before = page === 1 ? [] : users.value
    const known = new Set(before.map((u) => u.id))
    users.value = [...before, ...res.items.filter((u) => !known.has(u.id))]
    hasMore.value = page * PAGE_SIZE < res.total
  } catch (e) {
    if (controller !== c) return
    if (page === 1) {
      users.value = []
      hasMore.value = false
    }
    if (!isApiError(e)) console.error(e)
    error.value = isApiError(e) ? { message: e.message, requestId: e.requestId } : { message: '未知错误' }
  } finally {
    if (controller === c) loading.value = false
  }
}

function onSearch(value: string): void {
  search.value = value
  clearTimeout(timer)
  timer = setTimeout(() => {
    const next = normalizeSearch(value)
    if (next === query) return
    query = next
    void load(1)
  }, SEARCH_DEBOUNCE_MS)
}

void load(1)

onBeforeUnmount(() => {
  clearTimeout(timer)
  controller?.abort()
  controller = null
})
</script>

<template>
  <div
    class="user-picker"
    data-test="user-picker"
  >
    <el-input
      :model-value="search"
      size="small"
      clearable
      placeholder="搜索用户名或显示名"
      aria-label="搜索要添加的用户"
      data-test="user-search"
      @update:model-value="onSearch"
    />
    <div class="user-picker__results">
      <div
        v-for="u in offered"
        :key="u.id"
        class="user-picker__row"
        :data-test="`user-option-${u.id}`"
      >
        <span class="user-picker__name">{{ personName(u) }}</span>
        <el-tag
          size="small"
          type="info"
        >
          {{ u.id === ownerId ? `原所有者，当前为${ROLE_LABELS[u.role]}` : ROLE_LABELS[u.role] }}
        </el-tag>
        <el-button
          link
          type="primary"
          size="small"
          :disabled="disabled || listedIds.has(u.id)"
          :aria-label="`添加 ${personName(u)}`"
          :data-test="`user-add-${u.id}`"
          @click="emit('add', u)"
        >
          {{ listedIds.has(u.id) ? '已在名单' : '添加' }}
        </el-button>
      </div>
      <div
        v-if="error"
        class="user-picker__note"
        role="alert"
        data-test="users-error"
      >
        <error-notice
          :message="`用户加载失败：${error.message}`"
          :request-id="error.requestId"
        />
        <el-button
          size="small"
          data-test="users-retry"
          @click="load(page)"
        >
          重试
        </el-button>
      </div>
      <p
        v-else-if="loading"
        class="user-picker__note"
        data-test="users-loading"
      >
        加载中…
      </p>
      <el-button
        v-else-if="hasMore"
        class="user-picker__more"
        link
        type="primary"
        size="small"
        data-test="users-more"
        @click="load(page + 1)"
      >
        加载更多
      </el-button>
      <p
        v-else-if="offered.length === 0"
        class="user-picker__note"
        data-test="users-empty"
      >
        没有可添加的用户
      </p>
    </div>
    <p class="user-picker__hint">
      只列出已启用的编辑者和查看者。管理员默认可见，不用添加。
    </p>
  </div>
</template>

<style scoped>
.user-picker__results {
  max-height: 180px;
  margin-top: 6px;
  overflow-y: auto;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
}

.user-picker__row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 10px;
}

.user-picker__name {
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
}

.user-picker__note {
  margin: 0;
  padding: 6px 10px;
  color: var(--el-text-color-secondary);
}

.user-picker__more {
  padding: 8px 10px;
}

.user-picker__hint {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
</style>
