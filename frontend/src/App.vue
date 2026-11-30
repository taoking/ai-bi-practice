<script setup lang="ts">
// Global dialogs live here so every page, including public ones, can open them (架构 §3.4).
import ConflictDialog from './components/common/ConflictDialog.vue'
</script>

<template>
  <router-view />
  <conflict-dialog />
</template>

<style>
html,
body,
#app {
  height: 100%;
  margin: 0;
}
</style>
