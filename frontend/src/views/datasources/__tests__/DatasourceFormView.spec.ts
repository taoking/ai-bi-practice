// Datasource form (PRD US-10～12): checks, connection test, risk acknowledgement, save errors.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, h } from 'vue'
import { ApiError } from '../../../api/errors'
import ConflictDialog from '../../../components/common/ConflictDialog.vue'
import { useAuthStore } from '../../../stores/auth'
import {
  authFailedResult,
  readOnlyResult,
  superuserResult,
  unknownResult,
  writableResult,
  writerDatasource,
  writerFindings,
} from '../../../test/fixtures/datasources'
import { currentUsers } from '../../../test/fixtures/users'
import { CONNECTION_TARGET_NOTICE } from '../../../utils/datasourceAccess'
import DatasourceFormView from '../DatasourceFormView.vue'

const api = vi.hoisted(() => ({
  listDatasources: vi.fn(),
  createDatasource: vi.fn(),
  getDatasource: vi.fn(),
  updateDatasource: vi.fn(),
  deleteDatasource: vi.fn(),
  testDatasourceConnection: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasources', () => api)

// Toasts are mocked like in the other view specs (#237): a real ElMessage keeps a 3 s / 8 s
// close timer running after the test file ends; when it fires after jsdom is torn down, its
// leave transition calls requestAnimationFrame, which is gone by then (Unhandled Rejection).
// handleError.ts gets the same mock, so error toasts land in `toast.error`.
const toast = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), warning: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: toast,
}))

const push = vi.hoisted(() => vi.fn())
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ push }),
}))

function mountForm(datasourceId?: number) {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = { ...currentUsers.ADMIN }
  auth.loaded = true
  const Host = defineComponent({
    setup() {
      return () => [h(DatasourceFormView, { datasourceId }), h(ConflictDialog)]
    },
  })
  return mount(Host, { global: { plugins: [pinia], stubs: { teleport: true } }, attachTo: document.body })
}

const VALID = {
  name: '示例库',
  host: 'sample-pg',
  database: 'sample',
  username: 'bi_reader',
  password: 'secret',
}

async function fill(wrapper: VueWrapper, values: Record<string, string>): Promise<void> {
  for (const [name, value] of Object.entries(values)) {
    await wrapper.get(`[name="${name}"]`).setValue(value)
  }
}

async function click(wrapper: VueWrapper, test: string): Promise<void> {
  await wrapper.get(`[data-test="${test}"]`).trigger('click')
  await flushPromises()
}

function errorUnder(wrapper: VueWrapper, name: string): string {
  const item = wrapper.get(`[name="${name}"]`).element.closest('.el-form-item')
  return item?.querySelector('.el-form-item__error')?.textContent?.trim() ?? ''
}

function saveDisabled(wrapper: VueWrapper): boolean {
  return wrapper.get('[data-test="datasource-submit"]').attributes('disabled') !== undefined
}

async function tickAck(wrapper: VueWrapper): Promise<void> {
  await wrapper.get('[data-test="risk-ack"] input').setValue(true)
  await flushPromises()
}

beforeEach(() => {
  for (const fn of Object.values(api)) fn.mockReset()
  for (const fn of Object.values(toast)) fn.mockReset()
  push.mockReset()
  document.body.innerHTML = ''
})

describe('DatasourceFormView: create', () => {
  it('saves a read-only datasource with the default port and time zone, then goes to the list', async () => {
    api.createDatasource.mockResolvedValue({ ...writerDatasource, name: '示例库' })
    const wrapper = mountForm()
    await flushPromises()

    await fill(wrapper, { ...VALID, name: '  示例库 ', description: '  ' })
    await click(wrapper, 'datasource-submit')

    expect(api.createDatasource).toHaveBeenCalledWith({
      name: '示例库',
      type: 'POSTGRESQL',
      host: 'sample-pg',
      port: 5432,
      database: 'sample',
      username: 'bi_reader',
      password: 'secret',
      timezone: 'UTC',
      acknowledgeWriteRisk: false,
    })
    expect(toast.success).toHaveBeenCalledWith('已新建数据源「示例库」')
    expect(push).toHaveBeenCalledWith({ name: 'datasources' })
  })

  it('offers PostgreSQL and MySQL, both selectable (US-15)', async () => {
    const wrapper = mountForm()
    await flushPromises()
    expect(wrapper.get('[data-test="type-POSTGRESQL"]').classes()).not.toContain('is-disabled')
    expect(wrapper.get('[data-test="type-MYSQL"]').classes()).not.toContain('is-disabled')
    expect(wrapper.get('[data-test="type-MYSQL"]').text()).toBe('MySQL')
    expect(wrapper.get('input[name="password"]').attributes('placeholder')).toBe('')
  })

  it('creates a MySQL datasource: the port defaults to 3306 and the body says type MYSQL (US-15)', async () => {
    api.createDatasource.mockResolvedValue({ ...writerDatasource, name: '示例 MySQL', type: 'MYSQL', port: 3306 })
    const wrapper = mountForm()
    await flushPromises()

    await wrapper.get('[data-test="type-MYSQL"] input').setValue(true)
    await flushPromises()
    expect(wrapper.get<HTMLInputElement>('input[name="port"]').element.value).toBe('3306')

    await fill(wrapper, { ...VALID, name: '示例 MySQL', host: 'sample-mysql' })
    await click(wrapper, 'datasource-submit')

    expect(api.createDatasource).toHaveBeenCalledWith({
      name: '示例 MySQL',
      type: 'MYSQL',
      host: 'sample-mysql',
      port: 3306,
      database: 'sample',
      username: 'bi_reader',
      password: 'secret',
      timezone: 'UTC',
      acknowledgeWriteRisk: false,
    })
    expect(push).toHaveBeenCalledWith({ name: 'datasources' })
  })

  it('switches MariaDB default ports, preserves custom ports and explains a vendor mismatch', async () => {
    const message = '目标服务器为 MySQL'
    api.testDatasourceConnection.mockResolvedValue({ success: false, failure: { reason: 'VENDOR_MISMATCH', message } })
    const wrapper = mountForm()
    await flushPromises()
    const maria = wrapper.get('[data-test="type-MARIADB"] input')
    const pg = wrapper.get('[data-test="type-POSTGRESQL"] input')
    const port = wrapper.get<HTMLInputElement>('input[name="port"]')
    await maria.setValue(true)
    await flushPromises()
    expect(port.element.value).toBe('3306')
    await pg.setValue(true)
    await flushPromises()
    expect(port.element.value).toBe('5432')
    await port.setValue('3307')
    await port.trigger('change')
    await maria.setValue(true)
    await fill(wrapper, VALID)
    await click(wrapper, 'test-connection')
    expect(api.testDatasourceConnection).toHaveBeenCalledWith(
      expect.objectContaining({ type: 'MARIADB', port: 3307 }),
      expect.any(AbortSignal),
    )
    const result = wrapper.get('[data-test="check-failed"]')
    expect(result.text()).toContain('数据源类型与目标数据库不匹配')
    expect(result.text()).toContain(message)
  })

  // PR #67 review: el-input must pass `list` through to the native input, or the suggestions
  // vanish silently after an Element Plus upgrade.
  it('suggests time zones through a datalist on the native input, UTC first', async () => {
    const wrapper = mountForm()
    await flushPromises()

    const input = wrapper.get('input[name="timezone"]')
    expect(input.attributes('list')).toBe('datasource-timezones')
    const options = wrapper.findAll('datalist#datasource-timezones option').map((o) => o.attributes('value'))
    expect(options[0]).toBe('UTC')
    expect(options.filter((v) => v === 'UTC')).toHaveLength(1)
  })

  it('checks fields like the backend before sending (US-10)', async () => {
    const wrapper = mountForm()
    await flushPromises()

    await fill(wrapper, { ...VALID, host: 'h:5432/db', username: "bi'reader", password: '' })
    await click(wrapper, 'datasource-submit')

    expect(api.createDatasource).not.toHaveBeenCalled()
    await vi.waitFor(() => {
      expect(errorUnder(wrapper, 'host')).toContain('主机名或 IPv4')
      expect(errorUnder(wrapper, 'username')).toContain('字母、数字')
      expect(errorUnder(wrapper, 'password')).toBe('请输入密码')
    })
  })

  it('shows DUPLICATE_NAME under the name', async () => {
    api.createDatasource.mockRejectedValue(
      new ApiError(409, { code: 'DUPLICATE_NAME', message: '数据源名称已存在', details: { field: 'name' } }),
    )
    const wrapper = mountForm()
    await flushPromises()
    await fill(wrapper, VALID)
    await click(wrapper, 'datasource-submit')

    await vi.waitFor(() => expect(errorUnder(wrapper, 'name')).toBe('数据源名称已存在'))
    expect(push).not.toHaveBeenCalled()
  })
})

describe('DatasourceFormView: connection test (US-11)', () => {
  it('tests the unsaved form and shows "连接成功，账号只读" with the version', async () => {
    api.testDatasourceConnection.mockResolvedValue(readOnlyResult)
    const wrapper = mountForm()
    await flushPromises()
    await fill(wrapper, VALID)

    await click(wrapper, 'test-connection')

    expect(api.testDatasourceConnection).toHaveBeenCalledWith(
      {
        type: 'POSTGRESQL',
        host: 'sample-pg',
        port: 5432,
        database: 'sample',
        username: 'bi_reader',
        password: 'secret',
        timezone: 'UTC',
      },
      expect.any(AbortSignal),
    )
    const result = wrapper.get('[data-test="check-READ_ONLY"]')
    expect(result.text()).toContain('连接成功，账号只读')
    expect(result.text()).toContain('数据库版本：PostgreSQL 17.2')
    expect(wrapper.find('[data-test="risk-ack"]').exists()).toBe(false)
  })

  it('shows the failure category and explanation (wrong password → 认证失败)', async () => {
    api.testDatasourceConnection.mockResolvedValue(authFailedResult)
    const wrapper = mountForm()
    await flushPromises()
    await fill(wrapper, { ...VALID, password: 'wrong' })

    await click(wrapper, 'test-connection')

    const result = wrapper.get('[data-test="check-failed"]')
    expect(result.text()).toContain('连接失败：认证失败')
    expect(result.text()).toContain('用户名或密码错误')
    expect(result.text()).not.toContain('wrong')
  })

  it.each(['test-connection', 'datasource-submit'])('shows the same restricted target warning for %s', async (action) => {
    const message = '不允许连接此数据源目标'
    if (action === 'test-connection') {
      api.testDatasourceConnection.mockResolvedValue({ success: false, failure: { reason: 'TARGET_FORBIDDEN', message } })
    } else {
      api.createDatasource.mockRejectedValue(new ApiError(422, { code: 'DATASOURCE_TARGET_FORBIDDEN', message }))
    }
    const wrapper = mountForm()
    await flushPromises()
    await fill(wrapper, { ...VALID, host: '169.254.169.254' })
    await click(wrapper, action)

    const result = wrapper.get('[data-test="check-failed"]')
    expect(result.text()).toContain('连接失败：数据源目标受限')
    expect(result.get('[data-test="check-message"]').text()).toBe(message)
    expect(push).not.toHaveBeenCalled()
  })

  it('checks only the connection fields first, and does not call the backend when they are invalid', async () => {
    const wrapper = mountForm()
    await flushPromises()
    await fill(wrapper, { ...VALID, name: '', host: '' })

    await click(wrapper, 'test-connection')

    expect(api.testDatasourceConnection).not.toHaveBeenCalled()
    await vi.waitFor(() => expect(errorUnder(wrapper, 'host')).toBe('请输入主机'))
    expect(errorUnder(wrapper, 'name')).toBe('')
  })

  it('drops a result that arrives after the connection fields changed', async () => {
    let answer!: (r: unknown) => void
    api.testDatasourceConnection.mockImplementation(() => new Promise((resolve) => (answer = resolve)))
    const wrapper = mountForm()
    await flushPromises()
    await fill(wrapper, VALID)

    await click(wrapper, 'test-connection')
    const signal = api.testDatasourceConnection.mock.calls[0][1] as AbortSignal
    await fill(wrapper, { host: 'other-host' })
    await flushPromises()
    answer(writableResult)
    await flushPromises()

    expect(signal.aborted).toBe(true)
    expect(wrapper.find('.connection-check').exists()).toBe(false)
  })
})

describe('DatasourceFormView: read-only check (US-12)', () => {
  it('WRITABLE: lists findings; save waits for "我已了解风险，仍然保存", then sends acknowledgeWriteRisk', async () => {
    api.testDatasourceConnection.mockResolvedValue(writableResult)
    api.createDatasource.mockResolvedValue(writerDatasource)
    const wrapper = mountForm()
    await flushPromises()
    await fill(wrapper, { ...VALID, username: 'bi_writer' })

    await click(wrapper, 'test-connection')

    const result = wrapper.get('[data-test="check-WRITABLE"]')
    expect(result.text()).toContain('该账号有写权限')
    expect(wrapper.findAll('[data-test="check-finding"]').map((f) => f.text())).toEqual(
      writerFindings.map((f) => f.message),
    )
    expect(saveDisabled(wrapper)).toBe(true)
    expect(wrapper.get('[data-test="save-blocked-hint"]').text()).toContain('我已了解风险')

    await tickAck(wrapper)
    expect(saveDisabled(wrapper)).toBe(false)
    await click(wrapper, 'datasource-submit')

    expect(api.createDatasource).toHaveBeenCalledWith(expect.objectContaining({ acknowledgeWriteRisk: true }))
  })

  it('UNKNOWN is treated like WRITABLE', async () => {
    api.testDatasourceConnection.mockResolvedValue(unknownResult)
    const wrapper = mountForm()
    await flushPromises()
    await fill(wrapper, { ...VALID, username: 'someone' })
    await click(wrapper, 'test-connection')

    expect(wrapper.get('[data-test="check-UNKNOWN"]').text()).toContain('无法判定')
    expect(wrapper.find('[data-test="risk-ack"]').exists()).toBe(true)
    expect(saveDisabled(wrapper)).toBe(true)
  })

  it('changing a connection field drops the result and the acknowledgement', async () => {
    api.testDatasourceConnection.mockResolvedValue(writableResult)
    api.createDatasource.mockResolvedValue(writerDatasource)
    const wrapper = mountForm()
    await flushPromises()
    await fill(wrapper, { ...VALID, username: 'bi_writer' })
    await click(wrapper, 'test-connection')
    await tickAck(wrapper)

    await fill(wrapper, { password: 'another' })
    await flushPromises()

    expect(wrapper.find('.connection-check').exists()).toBe(false)
    await click(wrapper, 'datasource-submit')
    expect(api.createDatasource).toHaveBeenCalledWith(expect.objectContaining({ acknowledgeWriteRisk: false }))
  })

  it('SUPERUSER: tells to use a read-only account and blocks saving', async () => {
    api.testDatasourceConnection.mockResolvedValue(superuserResult)
    const wrapper = mountForm()
    await flushPromises()
    await fill(wrapper, { ...VALID, username: 'postgres' })
    await click(wrapper, 'test-connection')

    const result = wrapper.get('[data-test="check-SUPERUSER"]')
    expect(result.text()).toContain('请改用只读账号')
    expect(wrapper.find('[data-test="risk-ack"]').exists()).toBe(false)
    expect(saveDisabled(wrapper)).toBe(true)
    expect(wrapper.get('[data-test="save-blocked-hint"]').text()).toBe('请改用只读账号后再保存')
  })

  it('save without a test: 422 WRITE_RISK shows the findings; ticking and saving again sends the acknowledgement', async () => {
    api.createDatasource
      .mockRejectedValueOnce(
        new ApiError(422, {
          code: 'DATASOURCE_WRITE_RISK_UNACKNOWLEDGED',
          message: '需确认风险',
          details: { level: 'WRITABLE', findings: writerFindings },
        }),
      )
      .mockResolvedValueOnce(writerDatasource)
    const wrapper = mountForm()
    await flushPromises()
    await fill(wrapper, { ...VALID, username: 'bi_writer' })

    await click(wrapper, 'datasource-submit')
    expect(wrapper.get('[data-test="check-WRITABLE"]').text()).toContain('对 sample.feedback 有 INSERT 权限')
    expect(push).not.toHaveBeenCalled()

    await tickAck(wrapper)
    await click(wrapper, 'datasource-submit')

    expect(api.createDatasource).toHaveBeenCalledTimes(2)
    expect(api.createDatasource.mock.calls[1][0]).toMatchObject({ acknowledgeWriteRisk: true })
    expect(push).toHaveBeenCalledWith({ name: 'datasources' })
  })

  it.each([
    [
      new ApiError(422, { code: 'DATASOURCE_SUPERUSER_FORBIDDEN', message: 'x', details: { level: 'SUPERUSER', findings: [] } }),
      'check-SUPERUSER',
      '请改用只读账号',
    ],
    [
      new ApiError(422, { code: 'DATASOURCE_CONNECTION_FAILED', message: '无法连接到主机', details: { reason: 'HOST_UNREACHABLE' } }),
      'check-failed',
      '主机不可达或端口拒绝连接',
    ],
  ])('save rejected with %s shows it in the result area', async (error, test, text) => {
    api.createDatasource.mockRejectedValue(error)
    const wrapper = mountForm()
    await flushPromises()
    await fill(wrapper, VALID)
    await click(wrapper, 'datasource-submit')

    expect(wrapper.get(`[data-test="${test}"]`).text()).toContain(text)
    expect(push).not.toHaveBeenCalled()
  })
})

describe('DatasourceFormView: edit', () => {
  async function mountEdit() {
    api.getDatasource.mockResolvedValue(writerDatasource)
    const wrapper = mountForm(writerDatasource.id)
    await flushPromises()
    return wrapper
  }

  it('fills the form; password says "已设置，留空则不修改"; type cannot change', async () => {
    const wrapper = await mountEdit()

    expect(api.getDatasource).toHaveBeenCalledWith(writerDatasource.id)
    expect((wrapper.get('input[name="host"]').element as HTMLInputElement).value).toBe('sample-pg')
    const password = wrapper.get('input[name="password"]')
    expect((password.element as HTMLInputElement).value).toBe('')
    expect(password.attributes('placeholder')).toBe('已设置，留空则不修改')
    expect(wrapper.get('[data-test="type-POSTGRESQL"]').classes()).toContain('is-disabled')
    expect(wrapper.get('[data-test="type-immutable-hint"]').text()).toBe('类型创建后不能修改')
    expect(wrapper.get('[data-test="current-privilege"]').text()).toContain('有写权限，已确认风险')
  })

  it('saves with the version read, without a password when left empty, and clears an empty description', async () => {
    api.updateDatasource.mockResolvedValue({ ...writerDatasource, name: '改名', version: 3 })
    const wrapper = await mountEdit()

    await fill(wrapper, { name: '改名' })
    await click(wrapper, 'datasource-submit')

    expect(api.updateDatasource).toHaveBeenCalledWith(writerDatasource.id, {
      name: '改名',
      type: 'POSTGRESQL',
      host: 'sample-pg',
      port: 5432,
      database: 'sample',
      username: 'bi_writer',
      timezone: 'Asia/Shanghai',
      description: null,
      acknowledgeWriteRisk: false,
      version: writerDatasource.version,
    })
    expect(toast.success).toHaveBeenCalledWith('已保存「改名」')
    expect(push).toHaveBeenCalledWith({ name: 'datasources' })
  })

  it('tests with the stored password (datasourceId, no password)', async () => {
    api.testDatasourceConnection.mockResolvedValue(writableResult)
    const wrapper = await mountEdit()

    await click(wrapper, 'test-connection')

    const body = api.testDatasourceConnection.mock.calls[0][0] as Record<string, unknown>
    expect(body.datasourceId).toBe(writerDatasource.id)
    expect(body).not.toHaveProperty('password')
    // The connection did not change: saving will not re-check, so nothing to acknowledge.
    expect(wrapper.find('[data-test="risk-ack"]').exists()).toBe(false)
    expect(saveDisabled(wrapper)).toBe(false)
  })

  it('a new password counts as a connection change: WRITABLE must be acknowledged again', async () => {
    api.testDatasourceConnection.mockResolvedValue(writableResult)
    const wrapper = await mountEdit()

    await fill(wrapper, { password: 'new-secret' })
    await click(wrapper, 'test-connection')

    expect(wrapper.find('[data-test="risk-ack"]').exists()).toBe(true)
    expect(saveDisabled(wrapper)).toBe(true)
    expect(wrapper.find('[data-test="no-recheck-note"]').exists()).toBe(false)
  })

  // PR #67 review: "不能接入" next to an enabled save button needs a word of explanation.
  it('connection unchanged and SUPERUSER found: says saving will not re-check, and save stays allowed', async () => {
    api.testDatasourceConnection.mockResolvedValue(superuserResult)
    api.updateDatasource.mockResolvedValue({ ...writerDatasource, name: '改名' })
    const wrapper = await mountEdit()

    await click(wrapper, 'test-connection')

    expect(wrapper.get('[data-test="check-SUPERUSER"]').text()).toContain('不能接入')
    expect(wrapper.get('[data-test="no-recheck-note"]').text()).toBe(
      '未修改连接信息，保存时不会重新做只读检测（只改名称、描述、时区时沿用原检查结果）。要换账号，请修改用户名和密码。',
    )
    expect(wrapper.find('[data-test="save-blocked-hint"]').exists()).toBe(false)
    expect(saveDisabled(wrapper)).toBe(false)

    await fill(wrapper, { name: '改名' })
    await click(wrapper, 'datasource-submit')
    expect(api.updateDatasource).toHaveBeenCalledWith(
      writerDatasource.id,
      expect.objectContaining({ name: '改名', acknowledgeWriteRisk: false }),
    )
  })

  // PR #70 review: the note covers every risky level, UNKNOWN included.
  it.each([
    ['WRITABLE', writableResult],
    ['UNKNOWN', unknownResult],
  ])('connection unchanged and %s found: same note, no acknowledgement asked, sends acknowledgeWriteRisk false', async (level, result) => {
    api.testDatasourceConnection.mockResolvedValue(result)
    api.updateDatasource.mockResolvedValue(writerDatasource)
    const wrapper = await mountEdit()

    await click(wrapper, 'test-connection')
    await fill(wrapper, { name: '只改名称', timezone: 'UTC' })

    expect(wrapper.find(`[data-test="check-${level}"]`).exists()).toBe(true)
    expect(wrapper.find('[data-test="no-recheck-note"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="risk-ack"]').exists()).toBe(false)
    await click(wrapper, 'datasource-submit')
    expect(api.updateDatasource).toHaveBeenCalledWith(
      writerDatasource.id,
      expect.objectContaining({ name: '只改名称', timezone: 'UTC', acknowledgeWriteRisk: false }),
    )
  })

  it('no note when the test finds a read-only account', async () => {
    api.testDatasourceConnection.mockResolvedValue(readOnlyResult)
    const wrapper = await mountEdit()

    await click(wrapper, 'test-connection')

    expect(wrapper.find('[data-test="check-READ_ONLY"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="no-recheck-note"]').exists()).toBe(false)
  })

  // US-10, US-11 (#73): the stored password only goes to the stored target.
  describe('connection target changed: password must be typed again', () => {
    const REENTRY = '连接目标已改变，请重新输入密码'

    async function setPort(wrapper: VueWrapper, port: string): Promise<void> {
      const input = wrapper.get('input[name="port"]')
      await input.setValue(port)
      await input.trigger('change')
      await flushPromises()
    }

    function placeholder(wrapper: VueWrapper): string | undefined {
      return wrapper.get('input[name="password"]').attributes('placeholder')
    }

    it.each([
      ['host', 'evil.example.com'],
      ['host', 'SAMPLE-PG'],
      ['database', 'other'],
      ['username', 'bi_reader'],
    ])('%s → %s with an empty password: blocks the test and the save before any request', async (name, value) => {
      const wrapper = await mountEdit()

      await fill(wrapper, { [name]: value })
      expect(placeholder(wrapper)).toBe(REENTRY)

      await click(wrapper, 'test-connection')
      await vi.waitFor(() => expect(errorUnder(wrapper, 'password')).toBe(REENTRY))
      expect(api.testDatasourceConnection).not.toHaveBeenCalled()

      await click(wrapper, 'datasource-submit')
      await vi.waitFor(() => expect(errorUnder(wrapper, 'password')).toBe(REENTRY))
      expect(api.updateDatasource).not.toHaveBeenCalled()
    })

    it('a changed port counts too', async () => {
      const wrapper = await mountEdit()

      await setPort(wrapper, '5433')
      expect(placeholder(wrapper)).toBe(REENTRY)
      await click(wrapper, 'datasource-submit')
      await vi.waitFor(() => expect(errorUnder(wrapper, 'password')).toBe(REENTRY))
      expect(api.updateDatasource).not.toHaveBeenCalled()

      await setPort(wrapper, '5432')
      expect(placeholder(wrapper)).toBe('已设置，留空则不修改')
    })

    it('changing back to the stored value restores "留空则不修改" and drops the error', async () => {
      api.testDatasourceConnection.mockResolvedValue(writableResult)
      const wrapper = await mountEdit()

      await fill(wrapper, { host: 'other-host' })
      await click(wrapper, 'test-connection')
      await vi.waitFor(() => expect(errorUnder(wrapper, 'password')).toBe(REENTRY))

      await fill(wrapper, { host: 'sample-pg' })
      await flushPromises()
      expect(placeholder(wrapper)).toBe('已设置，留空则不修改')
      expect(errorUnder(wrapper, 'password')).toBe('')

      await click(wrapper, 'test-connection')
      const body = api.testDatasourceConnection.mock.calls[0][0] as Record<string, unknown>
      expect(body).toMatchObject({ datasourceId: writerDatasource.id, host: 'sample-pg' })
      expect(body).not.toHaveProperty('password')
    })

    it('with a password typed, the test and the save go through and send it', async () => {
      api.testDatasourceConnection.mockResolvedValue(readOnlyResult)
      api.updateDatasource.mockResolvedValue(writerDatasource)
      const wrapper = await mountEdit()

      await fill(wrapper, { host: 'localhost', username: 'bi_reader', password: 'new-secret' })
      await click(wrapper, 'test-connection')
      expect(api.testDatasourceConnection.mock.calls[0][0]).toMatchObject({
        host: 'localhost',
        username: 'bi_reader',
        password: 'new-secret',
        datasourceId: writerDatasource.id,
      })

      await click(wrapper, 'datasource-submit')
      expect(api.updateDatasource).toHaveBeenCalledWith(
        writerDatasource.id,
        expect.objectContaining({ host: 'localhost', username: 'bi_reader', password: 'new-secret' }),
      )
    })

    it('only name, description or time zone changed: the password may stay empty', async () => {
      api.updateDatasource.mockResolvedValue(writerDatasource)
      const wrapper = await mountEdit()

      await fill(wrapper, { name: '改名', description: '说明', timezone: 'UTC' })
      expect(placeholder(wrapper)).toBe('已设置，留空则不修改')
      await click(wrapper, 'datasource-submit')

      expect(api.updateDatasource).toHaveBeenCalledTimes(1)
      expect(api.updateDatasource.mock.calls[0][1]).not.toHaveProperty('password')
    })

    // Someone else changed the stored target after this page read it: the backend answers.
    it.each(['test-connection', 'datasource-submit'])(
      'backend 400 REENTRY_REQUIRED after %s shows under the password',
      async (button) => {
        const reentry = new ApiError(400, {
          code: 'VALIDATION_FAILED',
          message: '请求参数不合法',
          fieldErrors: [
            { field: 'password', code: 'REENTRY_REQUIRED', message: '类型、主机、端口、库名或用户名已改变，请重新输入密码' },
          ],
        })
        api.testDatasourceConnection.mockRejectedValue(reentry)
        api.updateDatasource.mockRejectedValue(reentry)
        const wrapper = await mountEdit()

        await click(wrapper, button)

        const call = button === 'test-connection' ? api.testDatasourceConnection : api.updateDatasource
        expect(call).toHaveBeenCalledTimes(1)
        await vi.waitFor(() => expect(errorUnder(wrapper, 'password')).toBe('类型、主机、端口、库名或用户名已改变，请重新输入密码'))
        expect(document.body.textContent).not.toContain('请求参数不合法')
        expect(toast.error).not.toHaveBeenCalled()
      },
    )
  })

  describe('another database: the grants and published content would follow (#522)', () => {
    const notice = (w: VueWrapper) => w.find('[data-test="connection-target-notice"]')

    async function setPort(wrapper: VueWrapper, port: string): Promise<void> {
      const input = wrapper.get('input[name="port"]')
      await input.setValue(port)
      await input.trigger('change')
      await flushPromises()
    }

    it.each([
      ['host', 'other-host', 'sample-pg'],
      ['database', 'other', 'sample'],
    ])('%s: the notice comes with the change and goes when it is undone', async (name, changed, stored) => {
      const wrapper = await mountEdit()
      expect(notice(wrapper).exists()).toBe(false)

      await fill(wrapper, { [name]: changed })
      expect(notice(wrapper).text()).toContain(CONNECTION_TARGET_NOTICE)
      expect(notice(wrapper).text()).toContain('可见范围内的用户马上能从已经公开的内容里看到新库的数据')

      await fill(wrapper, { [name]: stored })
      expect(notice(wrapper).exists()).toBe(false)
    })

    it('port: compared by its effective value', async () => {
      const wrapper = await mountEdit()
      await setPort(wrapper, '5433')
      expect(notice(wrapper).exists()).toBe(true)
      await setPort(wrapper, '')
      expect(notice(wrapper).exists()).toBe(false)
      await setPort(wrapper, '5432')
      expect(notice(wrapper).exists()).toBe(false)
    })

    it('name, account, password, time zone or description: no notice', async () => {
      const wrapper = await mountEdit()
      await fill(wrapper, {
        name: '改名',
        username: 'bi_reader',
        password: 'new-secret',
        timezone: 'UTC',
        description: '说明',
      })
      expect(notice(wrapper).exists()).toBe(false)
    })

    it('does not block saving', async () => {
      api.updateDatasource.mockResolvedValue(writerDatasource)
      const wrapper = await mountEdit()
      await fill(wrapper, { database: 'other', password: 'new-secret' })
      expect(notice(wrapper).exists()).toBe(true)
      expect(saveDisabled(wrapper)).toBe(false)
      await click(wrapper, 'datasource-submit')
      expect(api.updateDatasource).toHaveBeenCalledTimes(1)
    })

    it('a new datasource has nothing to carry over: no notice', async () => {
      const wrapper = mountForm()
      await flushPromises()
      await fill(wrapper, VALID)
      expect(notice(wrapper).exists()).toBe(false)
    })
  })

  it('409 VERSION_CONFLICT opens the conflict dialog; "重新加载" re-reads the detail', async () => {
    api.updateDatasource
      .mockRejectedValueOnce(
        new ApiError(409, { code: 'VERSION_CONFLICT', message: '版本冲突', details: { currentVersion: 5 } }),
      )
      .mockResolvedValueOnce({ ...writerDatasource, version: 6 })
    const wrapper = await mountEdit()
    api.getDatasource.mockResolvedValueOnce({ ...writerDatasource, name: '别人改的', version: 5 })

    await fill(wrapper, { name: '我改的' })
    await click(wrapper, 'datasource-submit')
    expect(wrapper.text()).toContain('该内容已被其他人修改')

    await click(wrapper, 'conflict-reload')
    expect(api.getDatasource).toHaveBeenCalledTimes(2)
    expect((wrapper.get('input[name="name"]').element as HTMLInputElement).value).toBe('别人改的')

    await click(wrapper, 'datasource-submit')
    expect(api.updateDatasource).toHaveBeenLastCalledWith(writerDatasource.id, expect.objectContaining({ version: 5 }))
  })

  it('goes back to the list when the datasource cannot be read', async () => {
    api.getDatasource.mockRejectedValue(
      new ApiError(404, { code: 'NOT_FOUND', message: '数据源不存在', details: { resourceType: 'DATASOURCE' } }),
    )
    mountForm(99)
    await flushPromises()
    expect(toast.error).toHaveBeenCalledOnce()
    expect(push).toHaveBeenCalledWith({ name: 'datasources' })
  })
})
