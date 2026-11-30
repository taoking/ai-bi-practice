<script setup lang="ts">
// Shown by the role guard under the original URL (架构 §3.2), and at /403.
import { ElButton, ElResult } from 'element-plus'
</script>

<template>
  <el-result
    icon="warning"
    title="403"
    sub-title="没有权限访问此页面"
  >
    <template #extra>
      <router-link
        v-slot="{ navigate }"
        to="/"
        custom
      >
        <el-button
          type="primary"
          @click="navigate"
        >
          返回首页
        </el-button>
      </router-link>
    </template>
  </el-result>
</template>
