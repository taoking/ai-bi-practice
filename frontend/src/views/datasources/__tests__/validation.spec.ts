// Same rules as openapi.yaml `Name`, `Host`, `DbIdentifier`, `Timezone`, `Description` (PRD US-10, §2.8).
import { describe, expect, it } from 'vitest'
import {
  checkDatabase,
  checkDescription,
  checkHost,
  checkName,
  checkPassword,
  checkPort,
  checkTimezone,
  checkUsername,
} from '../validation'

describe('datasource form checks', () => {
  it('name: trimmed, 1～64 code points', () => {
    expect(checkName('   ')).toBe('请输入名称')
    expect(checkName(' 示例库 ')).toBeNull()
    expect(checkName('😀'.repeat(64))).toBeNull()
    expect(checkName('a'.repeat(65))).toContain('64')
  })

  it.each(['sample-pg', '10.0.0.5', 'db.example.com', 'A1'])('host %s is accepted', (host) => {
    expect(checkHost(host)).toBeNull()
  })

  // ADR-006: no JDBC URL injection, no IPv6.
  it.each(['', 'h:5432', 'h/db', 'h?ssl=true', '::1', 'h b', 'a'.repeat(254)])('host %j is rejected', (host) => {
    expect(checkHost(host)).not.toBeNull()
  })

  it('port: integer 1～65535', () => {
    expect(checkPort(undefined)).toBe('请输入端口')
    expect(checkPort(null)).toBe('请输入端口')
    expect(checkPort(0)).not.toBeNull()
    expect(checkPort(65536)).not.toBeNull()
    expect(checkPort(54.5)).not.toBeNull()
    expect(checkPort(1)).toBeNull()
    expect(checkPort(65535)).toBeNull()
  })

  it.each(['sample', 'bi_reader', 'a-b', 'a$b', 'X'.repeat(64)])('database / username %s is accepted', (v) => {
    expect(checkDatabase(v)).toBeNull()
    expect(checkUsername(v)).toBeNull()
  })

  it.each(['', 'a b', 'a;b', "a'b", 'a.b', '库', 'x'.repeat(65)])('database / username %j is rejected', (v) => {
    expect(checkDatabase(v)).not.toBeNull()
    expect(checkUsername(v)).not.toBeNull()
  })

  it('password: required on create, re-entry when the target changed, at most 256 code points', () => {
    expect(checkPassword('', 'required')).toBe('请输入密码')
    expect(checkPassword('', 'reentry')).toBe('连接目标已改变，请重新输入密码')
    expect(checkPassword('', 'optional')).toBeNull()
    expect(checkPassword('x', 'reentry')).toBeNull()
    expect(checkPassword('😀'.repeat(256), 'required')).toBeNull()
    expect(checkPassword('x'.repeat(257), 'optional')).toContain('256')
  })

  it('timezone: non-empty, at most 64', () => {
    expect(checkTimezone('')).not.toBeNull()
    expect(checkTimezone('Asia/Shanghai')).toBeNull()
    expect(checkTimezone('x'.repeat(65))).not.toBeNull()
  })

  it('description: optional, at most 500 code points', () => {
    expect(checkDescription('')).toBeNull()
    expect(checkDescription('😀'.repeat(500))).toBeNull()
    expect(checkDescription('x'.repeat(501))).toContain('500')
  })
})
