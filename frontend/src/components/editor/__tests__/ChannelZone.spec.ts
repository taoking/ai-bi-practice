import { afterEach, describe, expect, it } from 'vitest'
import { enableAutoUnmount, mount } from '@vue/test-utils'
import { ElOption, ElSelect } from 'element-plus'
import { ordersDataset } from '../../../test/fixtures/datasets'
import ChannelZone from '../ChannelZone.vue'

enableAutoUnmount(afterEach)

const fieldsById = new Map(ordersDataset.fields.map((field) => [field.id, field]))

describe('ChannelZone', () => {
  it('allows an aggregation used by a different field and emits the edited measure index', () => {
    const zone = mount(ChannelZone, {
      props: {
        zone: 'measures',
        fieldsById,
        items: [{ fieldId: 104, aggregation: 'SUM' }, { fieldId: 105, aggregation: 'AVG' }],
      },
    })
    const select = zone.findAllComponents(ElSelect)[1]
    const sum = select.findAllComponents(ElOption).find((option) => option.props('value') === 'SUM')
    expect(sum?.props('disabled')).toBe(false)
    select.vm.$emit('update:modelValue', 'SUM')
    expect(zone.emitted('aggregation')).toEqual([[1, 'SUM']])
  })

  it('offers a time grain for a date in series but not for the same detail column', async () => {
    const zone = mount(ChannelZone, {
      props: { zone: 'series', fieldsById, items: [{ fieldId: 103 }] },
    })
    zone.getComponent(ElSelect).vm.$emit('update:modelValue', 'YEAR')
    expect(zone.emitted('timeGrain')).toEqual([[0, 'YEAR']])
    await zone.setProps({ zone: 'columns' })
    expect(zone.find('[data-test="time-grain-select"]').exists()).toBe(false)
  })

  it('lets users remove a missing field and names the custom channel in the empty state', async () => {
    const zone = mount(ChannelZone, {
      props: { zone: 'dimensions', label: 'X 轴', fieldsById, items: [{ fieldId: 999 }] },
    })
    expect(zone.get('[data-test="zone-item-name"]').text()).toBe('字段 999（已不存在）')
    await zone.get('[aria-label="移除字段 999（已不存在）"]').trigger('click')
    expect(zone.emitted('remove')).toEqual([[0]])
    await zone.setProps({ items: [] })
    expect(zone.get('[data-test="zone-placeholder"]').text()).toContain('添加到X 轴')
  })

  it('blocks editing and drops even if a drag is active when the channel becomes read-only', async () => {
    const zone = mount(ChannelZone, {
      props: {
        zone: 'measures',
        fieldsById,
        items: [{ fieldId: 104, aggregation: 'SUM' }, { fieldId: 105, aggregation: 'AVG' }],
        dragging: true,
      },
    })
    await zone.setProps({ readonly: true })
    const item = zone.get('[data-test="zone-item"]')
    expect(item.attributes('draggable')).toBe('false')
    expect(zone.getComponent(ElSelect).props('disabled')).toBe(true)
    expect(zone.find('[data-test="zone-item-remove"]').exists()).toBe(false)
    await item.trigger('dragstart')
    await item.trigger('keydown', { key: 'ArrowDown', altKey: true })
    await item.trigger('drop')
    await zone.trigger('drop')
    expect(zone.emitted('itemDragstart')).toBeUndefined()
    expect(zone.emitted('move')).toBeUndefined()
    expect(zone.emitted('drop')).toBeUndefined()
  })
})
