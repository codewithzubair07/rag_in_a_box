import { describe, it, expect, vi } from 'vitest'

const get = vi.fn()
vi.mock('../client', () => ({ default: { get: (...args: unknown[]) => get(...args) } }))

import { getUsers } from '../principals'

describe('getUsers', () => {
  it('reads every page', async () => {
    const all = Array.from({ length: 5 }, (_, i) => ({ id: i + 1, externalId: `user:u${i + 1}`, principalType: 'user' }))
    // A server that returns two at a time
    get.mockImplementation(async (_path: string, { params }: { params: { offset: number } }) => ({
      data: { principals: all.slice(params.offset, params.offset + 2), total: all.length }
    }))

    expect(await getUsers()).toEqual({ principals: all, total: 5 })
    expect(get).toHaveBeenCalledTimes(3)
  })
})
