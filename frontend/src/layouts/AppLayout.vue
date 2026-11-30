<script setup lang="ts">
// Top bar (display name, role, logout) + side menu by role (US-06) + content (架构 §3.1).
// The 403 / 404 pages are public and also render here; without a user there is no menu.
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  ElAside,
  ElButton,
  ElContainer,
  ElHeader,
  ElMain,
  ElMenu,
  ElMenuItem,
  ElTag,
} from 'element-plus'
import { ROLE_LABELS, useAuthStore } from '../stores/auth'
import { menuFor } from '../router/routes'
import { handleApiError } from '../utils/handleError'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const menu = computed(() => (auth.role ? menuFor(auth.role) : []))
/** `/charts/7/edit` highlights `/charts`. */
const activeMenu = computed(() => `/${route.path.split('/')[1] ?? ''}`)

const loggingOut = ref(false)

async function logout(): Promise<void> {
  if (loggingOut.value) return
  loggingOut.value = true
  try {
    await auth.logout()
    await router.replace('/login')
  } catch (e) {
    handleApiError(e)
  } finally {
    loggingOut.value = false
  }
}
</script>

<template>
  <el-container class="app-layout">
    <el-header class="app-layout__header">
      <router-link
        to="/"
        class="app-layout__brand"
      >
        BI 系统
      </router-link>
      <div
        v-if="auth.user"
        class="app-layout__user"
      >
        <span data-test="display-name">{{ auth.user.displayName }}</span>
        <el-tag
          size="small"
          data-test="role"
        >
          {{ ROLE_LABELS[auth.user.role] }}
        </el-tag>
        <el-button
          link
          type="primary"
          data-test="logout"
          :loading="loggingOut"
          @click="logout"
        >
          退出登录
        </el-button>
      </div>
      <router-link
        v-else
        to="/login"
        data-test="login-link"
      >
        登录
      </router-link>
    </el-header>
    <el-container class="app-layout__body">
      <el-aside
        v-if="menu.length > 0"
        width="200px"
        class="app-layout__aside"
      >
        <el-menu
          router
          :default-active="activeMenu"
          data-test="menu"
        >
          <el-menu-item
            v-for="item in menu"
            :key="item.path"
            :index="item.path"
          >
            {{ item.title }}
          </el-menu-item>
        </el-menu>
      </el-aside>
      <el-main>
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>

<style scoped>
.app-layout {
  height: 100%;
}

.app-layout__header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  border-bottom: 1px solid var(--el-border-color-light);
}

.app-layout__brand {
  color: var(--el-text-color-primary);
  font-size: 18px;
  font-weight: 600;
  text-decoration: none;
}

.app-layout__user {
  display: flex;
  align-items: center;
  gap: 12px;
}

.app-layout__body {
  min-height: 0;
}

.app-layout__aside {
  border-right: 1px solid var(--el-border-color-light);
}

.app-layout__aside .el-menu {
  border-right: none;
}
</style>
