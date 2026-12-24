import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { VAutocomplete } from 'vuetify/components'
import type { AppError } from '@/composables/useApiError'

vi.mock('@/api/permissions', () => ({
  getCollections: vi.fn(),
  createCollection: vi.fn(),
  updatePermissions: vi.fn(),
  deleteCollection: vi.fn()
}))
vi.mock('@/api/principals', () => ({ getUsers: vi.fn(), getGroups: vi.fn() }))

import * as permissionsApi from '@/api/permissions'
import * as principalsApi from '@/api/principals'
import Permissions from '../Permissions.vue'

const api = vi.mocked(permissionsApi)

// Renders the dialog's content in place (Vuetify teleports it otherwise)
const VDialogStub = {
  props: ['modelValue'],
  template: '<div v-if="modelValue" class="dialog"><slot /></div>'
}

/** The page with one collection, and the edit dialog open. Users 1 and 2 have names; no one else does. */
async function openDialog(queryableBy: number[]) {
  api.getCollections.mockResolvedValue({
    collections: [{ id: 1, path: 'hr', queryableBy, isLeaf: true, isPublic: queryableBy.length === 0, metadata: {} }]
  })
  vi.mocked(principalsApi.getUsers).mockResolvedValue({
    principals: [
      { id: 1, externalId: 'user:alice', principalType: 'user' },
      { id: 2, externalId: 'user:bob', principalType: 'user' }
    ],
    total: 2
  })
  vi.mocked(principalsApi.getGroups).mockResolvedValue({ principals: [], total: 0 })
  const wrapper = mount(Permissions, { global: { stubs: { VDialog: VDialogStub } } })
  await flushPromises()
  await wrapper.findAll('tbody button').find((b) => b.find('.mdi-pencil').exists())!.trigger('click')
  const select = wrapper.getComponent(VAutocomplete)
  const saveButton = wrapper.findAll('.dialog button').find((b) => b.text() === 'Save')!
  return {
    wrapper,
    saveButton,
    /** Pick or remove the option shown as `title`. */
    async toggle(title: string) {
      const items = select.props('items') as { title: string; value: number }[]
      const value = items.find((i) => i.title === title)!.value
      const selected = select.props('modelValue') as number[]
      select.vm.$emit(
        'update:modelValue',
        selected.includes(value) ? selected.filter((v) => v !== value) : [...selected, value]
      )
      await flushPromises()
    },
    async save() {
      await saveButton.trigger('click')
      await flushPromises()
    }
  }
}

describe('Permissions view', () => {
  beforeEach(() => {
    vi.resetAllMocks()
  })

  it('shows entries without a name, and keeps them when another is added', async () => {
    const { wrapper, toggle, save } = await openDialog([17, -4, 1])
    for (const part of ['tbody', '.dialog']) {
      expect(wrapper.get(part).text()).toContain('Unknown user (id 17)')
      expect(wrapper.get(part).text()).toContain('Unknown group (id -4)')
    }
    expect(wrapper.get('.dialog').text()).not.toContain('publicly accessible')

    await toggle('user:bob')
    await save()

    expect(api.updatePermissions).toHaveBeenCalledWith('hr', {
      queryableBy: ['id:17', 'id:-4', 'id:1', 'user:bob'],
      expectedQueryableBy: [17, -4, 1]
    })
  })

  it('removes an entry without a name only when asked to', async () => {
    const { wrapper, toggle, save } = await openDialog([17])

    await toggle('Unknown user (id 17)')
    expect(wrapper.get('.dialog').text()).toContain('publicly accessible')
    await save()

    expect(api.updatePermissions).toHaveBeenCalledWith('hr', { queryableBy: [], expectedQueryableBy: [17] })
  })

  it('sends the empty list it started from for a public collection', async () => {
    const { toggle, save } = await openDialog([])

    await toggle('user:bob')
    await save()

    expect(api.updatePermissions).toHaveBeenCalledWith('hr', { queryableBy: ['user:bob'], expectedQueryableBy: [] })
  })

  it('has nothing to save until something changes', async () => {
    const { saveButton, toggle } = await openDialog([17])
    expect(saveButton.attributes('disabled')).toBeDefined()

    await toggle('user:bob')
    expect(saveButton.attributes('disabled')).toBeUndefined()

    await toggle('user:bob')
    expect(saveButton.attributes('disabled')).toBeDefined()
  })

  it('shows why a save was refused, and reloads the list', async () => {
    const { wrapper, toggle, save } = await openDialog([17])
    const conflict: AppError = { code: 'CONFLICT', message: 'The list has changed', statusCode: 409, retryable: false }
    api.updatePermissions.mockRejectedValue(conflict)

    await toggle('user:bob')
    await save()

    expect(wrapper.find('.dialog').exists()).toBe(false)
    expect(wrapper.text()).toContain('The list has changed')
    expect(api.getCollections).toHaveBeenCalledTimes(2)
  })
})
