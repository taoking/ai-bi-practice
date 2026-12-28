<script setup lang="ts">
// "You may not use this datasource" (PRD US-95), shown in place where `DATASOURCE_NOT_GRANTED` came up.
// The slot is for what still works, or what to do instead.
import { ElAlert } from 'element-plus'
import { NOT_GRANTED_NOTICE } from '../../utils/datasourceAccess'

withDefaults(defineProps<{ title?: string }>(), { title: NOT_GRANTED_NOTICE })
</script>

<template>
  <el-alert
    type="warning"
    :closable="false"
    show-icon
    :title="title"
    data-test="not-granted"
  >
    <slot />
  </el-alert>
</template>
