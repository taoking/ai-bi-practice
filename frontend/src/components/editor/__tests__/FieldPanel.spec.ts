import { afterEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { ordersDataset } from '../../../test/fixtures/datasets'
import FieldPanel from '../FieldPanel.vue'
import { DRAG_MIME } from '../fieldZoneState'

enableAutoUnmount(afterEach)

const fields = ordersDataset.fields.filter((field) => [101, 104].includes(field.id))

describe('FieldPanel', () => {
  it('offers only the supplied channels and emits the channel key for the selected field', async () => {
    const panel = mount(FieldPanel, {
      attachTo: document.body,
      props: { fields, zones: [{ key: 'series', label: '颜色' }] },
    })
    await panel.get('[aria-label="金额：添加到…"]').trigger('click')
    await flushPromises()
    // Element Plus teleports the menu outside the panel.
    const choices = document.querySelectorAll<HTMLElement>('[data-test^="add-to-"][data-field-id="104"]')
    expect(Array.from(choices, (choice) => choice.textContent?.trim())).toEqual(['添加到颜色'])
    choices[0].click()
    await flushPromises()
    expect(panel.emitted('add')).toEqual([[104, 'series']])
  })

  it('identifies the dragged field in the browser payload and signals the end of a drag', async () => {
    const panel = mount(FieldPanel, { props: { fields } })
    const item = panel.get('[data-test="field-item"][data-field-id="104"]')
    const dataTransfer = { setData: vi.fn(), effectAllowed: 'none' }
    await item.trigger('dragstart', { dataTransfer })
    expect(dataTransfer.setData).toHaveBeenCalledWith(DRAG_MIME, '104')
    expect(dataTransfer.effectAllowed).toBe('copyMove')
    expect(panel.emitted('dragstart')).toEqual([[104]])
    await item.trigger('dragend')
    expect(panel.emitted('dragend')).toEqual([[]])
  })

  it('keeps search available in read-only mode and distinguishes empty data from no matches', async () => {
    const panel = mount(FieldPanel, { props: { fields: fields.slice(0, 1), readonly: true } })
    expect(panel.get('[data-test="field-group-empty"]').text()).toBe('没有字段')
    const item = panel.get('[data-test="field-item"]')
    expect(item.attributes('draggable')).toBe('false')
    expect(panel.find('[data-test="field-menu"]').exists()).toBe(false)
    await item.trigger('dragstart')
    expect(panel.emitted('dragstart')).toBeUndefined()

    const search = panel.get('[data-test="field-search"]')
    await search.setValue('金额')
    expect(panel.find('[data-test="field-item"]').exists()).toBe(false)
    expect(panel.get('[data-test="field-group-empty"]').text()).toBe('没有匹配的字段')
    await search.setValue('  ')
    expect(panel.get('[data-test="field-name"]').text()).toBe('区域')
    expect(panel.get('[data-test="field-group-empty"]').text()).toBe('没有字段')
  })
})
