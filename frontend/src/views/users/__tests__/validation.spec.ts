// Same rules as the backend (PRD US-05, §2.8; openapi.yaml Username / Name / Password).
import { describe, expect, it } from 'vitest'
import { checkDisplayName, checkPassword, checkUsername, formValidator, utf8ByteLength } from '../validation'

describe('checkUsername (3～32, letters, digits, _ . -)', () => {
  it.each(['abc', 'a_b.c-d', 'A1', 'x'.repeat(32), 'Admin_01'].filter((v) => v.length >= 3))(
    'accepts %s',
    (v) => {
      expect(checkUsername(v)).toBeNull()
    },
  )

  it.each([
    ['empty', ''],
    ['too short', 'ab'],
    ['too long', 'x'.repeat(33)],
    ['space', 'ab c'],
    ['Chinese', '张三丰'],
    ['@', 'a@b.c'],
    ['leading space', ' abc'],
  ])('rejects %s', (_label, v) => {
    expect(checkUsername(v)).not.toBeNull()
  })

  it('asks for input when empty', () => {
    expect(checkUsername('')).toBe('请输入用户名')
  })
})

describe('checkDisplayName (trimmed 1～64)', () => {
  it('accepts 1 and 64 characters after trimming', () => {
    expect(checkDisplayName(' 张 ')).toBeNull()
    expect(checkDisplayName(`  ${'名'.repeat(64)}  `)).toBeNull()
  })

  it('counts an emoji as one character', () => {
    expect(checkDisplayName('😀'.repeat(64))).toBeNull()
  })

  it('rejects blank and 65 characters', () => {
    expect(checkDisplayName('   ')).toBe('请输入显示名')
    expect(checkDisplayName('名'.repeat(65))).not.toBeNull()
  })
})

describe('checkPassword (8～64 chars, ≤72 UTF-8 bytes, a letter and a digit)', () => {
  it.each(['abcdefg1', 'Passw0rd', `a1${'x'.repeat(62)}`, '密码密码abc12345'])('accepts %s', (v) => {
    expect(checkPassword(v)).toBeNull()
  })

  it.each([
    ['empty', ''],
    ['7 characters', 'abcdef1'],
    ['65 characters', `a1${'x'.repeat(63)}`],
    ['no digit', 'abcdefgh'],
    ['no letter', '12345678'],
    ['only non-ASCII letters and digits', '密码密码1234'],
  ])('rejects %s', (_label, v) => {
    expect(checkPassword(v)).not.toBeNull()
  })

  it('rejects more than 72 UTF-8 bytes even within 64 characters', () => {
    // Each Chinese character is 3 bytes: 23 of them = 69 bytes, plus ASCII.
    expect(checkPassword(`${'密'.repeat(23)}a1`)).toBeNull() // 71 bytes
    expect(checkPassword(`${'密'.repeat(23)}a12`)).toBeNull() // 72 bytes
    const over = `${'密'.repeat(23)}a123` // 73 bytes, 27 characters
    expect(checkPassword(over)).toContain('72 字节')
  })

  it('says which rule failed', () => {
    expect(checkPassword('short1')).toBe('密码为 8～64 个字符')
    expect(checkPassword('abcdefgh')).toBe('密码至少包含一个英文字母和一个数字')
  })
})

describe('utf8ByteLength', () => {
  it.each([
    ['a', 1],
    ['é', 2],
    ['密', 3],
    ['😀', 4],
    ['\uD800', 3],
  ])('%s → %i bytes', (s, n) => {
    expect(utf8ByteLength(s)).toBe(n)
    if (!/[\uD800-\uDFFF]/.test(s)) expect(new TextEncoder().encode(s).length).toBe(n)
  })
})

describe('formValidator', () => {
  it('passes the message to el-form as an Error, nothing when valid', () => {
    const validate = formValidator(checkUsername)
    const results: (Error | undefined)[] = []
    validate({}, 'ab', (e) => results.push(e))
    validate({}, 'abc', (e) => results.push(e))
    validate({}, undefined, (e) => results.push(e))
    expect(results[0]?.message).toContain('3～32')
    expect(results[1]).toBeUndefined()
    expect(results[2]?.message).toBe('请输入用户名')
  })
})
