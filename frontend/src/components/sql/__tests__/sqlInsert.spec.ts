import { describe, expect, it } from 'vitest'
import {
  computeInsertionText,
  formatColumnRef,
  formatIdentifier,
  formatTableRef,
  isPlainIdentifier,
} from '../sqlInsert'

describe('sqlInsert: identifier formatting', () => {
  it('detects plain identifiers per dialect and quotes reserved keywords', () => {
    expect(isPlainIdentifier('unit_price', 'POSTGRESQL')).toBe(true)
    expect(isPlainIdentifier('UnitPrice', 'POSTGRESQL')).toBe(false)
    expect(isPlainIdentifier('UnitPrice', 'MYSQL')).toBe(true)
    expect(isPlainIdentifier('order', 'POSTGRESQL')).toBe(false)
    expect(isPlainIdentifier('ORDER', 'MYSQL')).toBe(false)
    expect(isPlainIdentifier('备注 note', 'POSTGRESQL')).toBe(false)
    expect(isPlainIdentifier('备注 note', 'MYSQL')).toBe(false)
    expect(isPlainIdentifier('', 'POSTGRESQL')).toBe(false)
  })

  it('formats PostgreSQL identifiers with double quotes when needed', () => {
    expect(formatIdentifier('sales_orders', 'POSTGRESQL')).toBe('sales_orders')
    expect(formatIdentifier('备注 note', 'POSTGRESQL')).toBe('"备注 note"')
    expect(formatIdentifier('OrderTotal', 'POSTGRESQL')).toBe('"OrderTotal"')
    expect(formatIdentifier('select', 'POSTGRESQL')).toBe('"select"')
  })

  it('formats MySQL identifiers with backticks when needed', () => {
    expect(formatIdentifier('sales_orders', 'MYSQL')).toBe('sales_orders')
    expect(formatIdentifier('OrderTotal', 'MYSQL')).toBe('OrderTotal')
    expect(formatIdentifier('备注 note', 'MYSQL')).toBe('`备注 note`')
    expect(formatIdentifier('order', 'MYSQL')).toBe('`order`')
  })

  it('inserts MariaDB names without a database prefix and escapes embedded backticks', () => {
    expect(formatTableRef({ schema: 'sample', name: 'OrderTotal' }, 'MARIADB')).toBe('OrderTotal')
    expect(formatTableRef({ schema: 'sample', name: 'order' }, 'MARIADB')).toBe('`order`')
    expect(formatColumnRef({ name: '备注`列' }, 'MARIADB')).toBe('`备注``列`')
  })

  it('formats table references with schema prefix for PG and table name for MySQL', () => {
    expect(formatTableRef({ schema: 'analytics', name: 'products' }, 'POSTGRESQL')).toBe('analytics.products')
    expect(formatTableRef({ schema: 'My Schema', name: '备注表' }, 'POSTGRESQL')).toBe('"My Schema"."备注表"')
    expect(formatTableRef({ schema: 'sample', name: 'products' }, 'MYSQL')).toBe('products')
    expect(formatTableRef({ schema: 'sample', name: '备注 表' }, 'MYSQL')).toBe('`备注 表`')
    expect(formatTableRef({ schema: 'sample', name: 'order' }, 'MYSQL')).toBe('`order`')
  })

  it('quotes SAMPLE identifiers for the SQL dataset parser', () => {
    expect(formatTableRef({ schema: 'sample', name: 'sales_orders' }, 'POSTGRESQL')).toBe('"sample".sales_orders')
    expect(formatTableRef({ schema: 'analytics', name: 'sample' }, 'MYSQL')).toBe('`sample`')
  })

  it('formats column references per dialect', () => {
    expect(formatColumnRef({ name: 'unit_price' }, 'POSTGRESQL')).toBe('unit_price')
    expect(formatColumnRef({ name: '备注 note' }, 'POSTGRESQL')).toBe('"备注 note"')
    expect(formatColumnRef({ name: '备注 note' }, 'MYSQL')).toBe('`备注 note`')
  })
})

describe('sqlInsert: computeInsertionText', () => {
  it('inserts directly into an empty document or after whitespace', () => {
    expect(computeInsertionText('', 0, 0, 'sample.products')).toBe('sample.products')
    expect(computeInsertionText('SELECT ', 7, 7, 'unit_price')).toBe('unit_price')
  })

  it('adds spacing when adjacent to identifier tokens', () => {
    expect(computeInsertionText('SELECT', 6, 6, 'unit_price')).toBe(' unit_price')
    expect(computeInsertionText('SELECT FROM sample.products', 7, 7, 'unit_price')).toBe('unit_price ')
    expect(computeInsertionText('SELECTFROM', 6, 6, 'unit_price')).toBe(' unit_price ')
    expect(computeInsertionText('SELECT a,', 9, 9, 'b')).toBe(' b')
  })

  it('does not insert space after dot or open parenthesis', () => {
    expect(computeInsertionText('SELECT t.', 9, 9, 'unit_price')).toBe('unit_price')
    expect(computeInsertionText('SELECT SUM(', 11, 11, 'amount')).toBe('amount')
    expect(computeInsertionText('SELECT SUM()', 11, 11, 'amount')).toBe('amount')
  })

  it('uses selection boundaries when replacing selected text', () => {
    expect(computeInsertionText('SELECT old_col FROM sample.products', 7, 14, 'new_col')).toBe('new_col')
  })
})
