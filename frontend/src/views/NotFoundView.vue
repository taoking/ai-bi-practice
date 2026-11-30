<script setup lang="ts">
import { ElButton, ElResult } from 'element-plus'
</script>

<template>
  <el-result
    icon="info"
    title="404"
    sub-title="页面不存在"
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
