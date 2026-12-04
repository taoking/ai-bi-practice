// Metadata sync status (US-16): the four states.
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import type { DatasourceSync } from '../../../api/types'
import { failedSync, neverSync, runningSync, succeededSync, truncatedSync } from '../../../test/fixtures/metadata'
import { formatDateTime } from '../../../utils/format'
import SyncStatusPanel from '../SyncStatusPanel.vue'

function mountPanel(sync: DatasourceSync) {
  return mount(SyncStatusPanel, { props: { sync } })
}

const text = (w: ReturnType<typeof mountPanel>, id: string) => w.get(`[data-testid="${id}"]`).text()

describe('SyncStatusPanel (US-16)', () => {
  it('never synced', () => {
    const w = mountPanel(neverSync)
    expect(text(w, 'sync-status-tag')).toBe('从未同步')
    expect(text(w, 'sync-status-detail')).toBe('还没有读取过表结构')
    expect(w.find('[data-testid="sync-status-kept"]').exists()).toBe(false)
  })

  it('running: start time, and which tables are shown meanwhile', () => {
    const w = mountPanel(runningSync)
    expect(text(w, 'sync-status-tag')).toBe('同步中')
    expect(text(w, 'sync-status-detail')).toBe(`正在读取表结构，最长 2 分钟，开始于 ${formatDateTime(runningSync.startedAt)}`)
    expect(text(w, 'sync-status-kept')).toBe(
      `表结构来自 ${formatDateTime(runningSync.lastSucceededAt)} 的同步（5 张表，31 个字段）`,
    )
  })

  it('succeeded: finish time, table and column counts', () => {
    const w = mountPanel(succeededSync)
    expect(text(w, 'sync-status-tag')).toBe('同步成功')
    expect(text(w, 'sync-status-detail')).toBe(`${formatDateTime(succeededSync.finishedAt)}，6 张表，34 个字段`)
    expect(w.find('[data-testid="sync-status-truncated"]').exists()).toBe(false)
    expect(w.find('[data-testid="sync-status-kept"]').exists()).toBe(false)
  })

  it('succeeded but truncated: marked "已截断"', () => {
    const w = mountPanel(truncatedSync)
    expect(text(w, 'sync-status-detail')).toContain('5000 张表，61234 个字段')
    expect(text(w, 'sync-status-truncated')).toBe('已截断')
  })

  it('failed: the reason, and that the earlier tables are kept', () => {
    const w = mountPanel(failedSync)
    expect(text(w, 'sync-status-tag')).toBe('同步失败')
    expect(text(w, 'sync-status-detail')).toBe(`${formatDateTime(failedSync.finishedAt)}，原因：连接数据源超时`)
    expect(text(w, 'sync-status-kept')).toContain(formatDateTime(failedSync.lastSucceededAt))
  })

  it('failed without an earlier success: no "kept" line', () => {
    const w = mountPanel({ status: 'FAILED', truncated: false, errorMessage: '认证失败' })
    expect(text(w, 'sync-status-detail')).toBe('原因：认证失败')
    expect(w.find('[data-testid="sync-status-kept"]').exists()).toBe(false)
  })

  it('exposes the status for E2E', () => {
    expect(mountPanel(runningSync).get('[data-testid="sync-status"]').attributes('data-status')).toBe('RUNNING')
  })
})
