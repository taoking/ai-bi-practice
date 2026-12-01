import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import ElementPlus, { ElForm, ElFormItem, ElInput } from 'element-plus'
import { ApiError } from '../../api/errors'
import { handleApiError } from '../../utils/handleError'
import { useFieldErrors } from '../useFieldErrors'

const { showErrorToast } = vi.hoisted(() => ({ showErrorToast: vi.fn() }))
vi.mock('../../utils/handleError', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../utils/handleError')>()),
  showErrorToast,
}))

beforeEach(() => {
  showErrorToast.mockReset()
})

// A minimal form wired the way pages are meant to use it.
const Form = defineComponent({
  setup(_, { expose }) {
    const { fieldErrors, onFieldErrors, clearFieldErrors } = useFieldErrors(['name', 'username'])
    function fail(err: unknown) {
      handleApiError(err, { onFieldErrors })
    }
    expose({ fail, clearFieldErrors })
    return () =>
      h(ElForm, null, () => [
        h(ElFormItem, { label: '名称', prop: 'name', error: fieldErrors.value.name }, () =>
          h(ElInput, { modelValue: '' }),
        ),
        h(ElFormItem, { label: '用户名', prop: 'username', error: fieldErrors.value.username }, () =>
          h(ElInput, { modelValue: '' }),
        ),
      ])
  },
})

describe('useFieldErrors + handleApiError', () => {
  it('shows VALIDATION_FAILED messages under their fields', async () => {
    const wrapper = mount(Form, {
      global: { plugins: [ElementPlus], stubs: { transition: false, 'transition-group': false } },
    })
    const vm = wrapper.vm as unknown as { fail(e: unknown): void; clearFieldErrors(): void }

    vm.fail(
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '参数校验失败',
        requestId: 'r',
        fieldErrors: [{ field: 'name', code: 'SIZE', message: '名称最长 64 个字符' }],
      }),
    )
    // el-form-item debounces showing the error by ~100 ms.
    await vi.waitFor(() => {
      const items = wrapper.findAll('.el-form-item')
      expect(items[0].find('.el-form-item__error').text()).toBe('名称最长 64 个字符')
      expect(items[1].find('.el-form-item__error').exists()).toBe(false)
    })

    vm.clearFieldErrors()
    await vi.waitFor(() => {
      expect(wrapper.find('.el-form-item__error').exists()).toBe(false)
    })
  })

  // PR #61 review: an error on a field the form does not show must not vanish.
  it('shows errors on fields the form does not have as one toast', async () => {
    const wrapper = mount(Form, {
      global: { plugins: [ElementPlus], stubs: { transition: false, 'transition-group': false } },
    })
    const vm = wrapper.vm as unknown as { fail(e: unknown): void }

    vm.fail(
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '参数校验失败',
        requestId: 'req-9',
        fieldErrors: [
          { field: 'username', code: 'PATTERN', message: '用户名格式不对' },
          { field: 'version', code: 'REQUIRED', message: '缺少 version' },
          { field: 'id', code: 'TYPE', message: 'id 不合法' },
        ],
      }),
    )
    await vi.waitFor(() => {
      expect(wrapper.findAll('.el-form-item')[1].find('.el-form-item__error').text()).toBe('用户名格式不对')
    })
    expect(showErrorToast).toHaveBeenCalledTimes(1)
    expect(showErrorToast).toHaveBeenCalledWith({ message: '缺少 version；id 不合法', requestId: 'req-9' })
  })

  it('shows no toast when every error has its field', () => {
    const wrapper = mount(Form, { global: { plugins: [ElementPlus] } })
    const vm = wrapper.vm as unknown as { fail(e: unknown): void }
    vm.fail(
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '参数校验失败',
        fieldErrors: [{ field: 'name', code: 'SIZE', message: '太长' }],
      }),
    )
    expect(showErrorToast).not.toHaveBeenCalled()
  })
})
