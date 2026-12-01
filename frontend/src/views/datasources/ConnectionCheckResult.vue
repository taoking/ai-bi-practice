<script setup lang="ts">
// Connection test / save check result (US-11, US-12): success with version, privilege level
// and findings; or the failure category with its explanation. For WRITABLE / UNKNOWN it offers
// "我已了解风险，仍然保存" when the parent says the next save needs it.
import { computed } from 'vue'
import { ElAlert, ElCheckbox } from 'element-plus'
import type { ConnectionCheck } from './connectionCheck'
import { FAILURE_REASON_LABELS, needsRiskAcknowledgement } from './labels'

const props = defineProps<{
  check: ConnectionCheck
  /** The next save re-checks the connection, so WRITABLE / UNKNOWN must be acknowledged. */
  ackRequired: boolean
}>()

const acknowledged = defineModel<boolean>('acknowledged', { required: true })

type AlertType = 'success' | 'warning' | 'error'

const view = computed<{ type: AlertType; title: string; hint?: string }>(() => {
  const c = props.check
  if (c.kind === 'failed') {
    return { type: 'error', title: `连接失败：${FAILURE_REASON_LABELS[c.reason]}` }
  }
  switch (c.privilege.level) {
    case 'READ_ONLY':
      return { type: 'success', title: '连接成功，账号只读' }
    case 'WRITABLE':
      return { type: 'warning', title: '连接成功，但该账号有写权限', hint: '建议改用只读账号。' }
    case 'UNKNOWN':
      return { type: 'warning', title: '连接成功，但无法判定该账号是否只读', hint: '建议改用只读账号。' }
    case 'SUPERUSER':
      return {
        type: 'error',
        title: '该账号是超级用户或有同等危险的权限，不能接入',
        hint: '请改用只读账号。',
      }
  }
  return { type: 'warning', title: '连接成功' }
})

const findings = computed(() => (props.check.kind === 'connected' ? props.check.privilege.findings : []))

const showAck = computed(
  () => props.ackRequired && props.check.kind === 'connected' && needsRiskAcknowledgement(props.check.privilege.level),
)
</script>

<template>
  <el-alert
    :type="view.type"
    :title="view.title"
    :closable="false"
    show-icon
    class="connection-check"
    :data-test="`check-${check.kind === 'failed' ? 'failed' : check.privilege.level}`"
  >
    <div
      v-if="check.kind === 'failed' && check.message"
      data-test="check-message"
    >
      {{ check.message }}
    </div>
    <div
      v-if="check.kind === 'connected' && check.serverVersion"
      data-test="check-version"
    >
      数据库版本：{{ check.serverVersion }}
    </div>
    <template v-if="findings.length > 0">
      <div>检查发现：</div>
      <ul class="connection-check__findings">
        <li
          v-for="(f, i) in findings"
          :key="i"
          data-test="check-finding"
        >
          {{ f.message }}
        </li>
      </ul>
    </template>
    <div
      v-if="view.hint"
      data-test="check-hint"
    >
      {{ view.hint }}
    </div>
    <el-checkbox
      v-if="showAck"
      v-model="acknowledged"
      class="connection-check__ack"
      data-test="risk-ack"
    >
      我已了解风险，仍然保存
    </el-checkbox>
  </el-alert>
</template>

<style scoped>
.connection-check__findings {
  margin: 4px 0;
  padding-left: 20px;
}

.connection-check__ack {
  margin-top: 4px;
}
</style>
