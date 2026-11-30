<script setup lang="ts">
// Stand-in for business pages until their issues land (#32, #35 and later).
import { useRoute } from 'vue-router'
import { ElEmpty } from 'element-plus'

const route = useRoute()
</script>

<template>
  <section class="placeholder-view">
    <h2>{{ route.meta.title }}</h2>
    <el-empty description="此页面尚在开发中" />
  </section>
</template>
