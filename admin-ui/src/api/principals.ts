import client from './client'
import type { Principal, PrincipalListResponse } from '@/types/api'

/** Every principal at `path`: the server returns at most 1000 at a time. */
async function getAll(path: string): Promise<PrincipalListResponse> {
  const principals: Principal[] = []
  for (;;) {
    const { data } = await client.get<PrincipalListResponse>(path, {
      params: { limit: 1000, offset: principals.length }
    })
    principals.push(...data.principals)
    if (!data.principals.length || principals.length >= data.total) return { principals, total: data.total }
  }
}

export async function getUsers(): Promise<PrincipalListResponse> {
  return getAll('/principals/users')
}

export async function getGroups(): Promise<PrincipalListResponse> {
  return getAll('/principals/groups')
}

export async function createUser(externalId: string): Promise<Principal> {
  const response = await client.post<Principal>('/principals/users', { externalId })
  return response.data
}

export async function createGroup(externalId: string): Promise<Principal> {
  const response = await client.post<Principal>('/principals/groups', { externalId })
  return response.data
}

export async function deletePrincipal(type: 'users' | 'groups', externalId: string): Promise<void> {
  await client.delete(`/principals/${type}/${externalId}`)
}

export async function lookupPrincipal(externalId: string): Promise<Principal | null> {
  try {
    const response = await client.get<Principal>(`/principals/lookup/${externalId}`)
    return response.data
  } catch {
    return null
  }
}
