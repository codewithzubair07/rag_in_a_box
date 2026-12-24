import { test, expect } from '@playwright/test'
import { uniqueName } from './support/api'

test('finds a principal by a part of its name', async ({ page, request }) => {
  const name = uniqueName('perm')
  for (const data of [`user:${name}-anna`, `user:${name}-bert`]) {
    expect((await request.post('/api/v1/principals/users', { data: { externalId: data } })).ok()).toBeTruthy()
  }
  expect((await request.post('/api/v1/collections', { data: { path: name, isLeaf: true } })).ok()).toBeTruthy()

  await page.goto('permissions')
  const row = page.getByRole('row').filter({ hasText: name })
  await row.getByRole('button').first().click()
  const picker = page.getByRole('combobox', { name: 'Queryable By' })
  await picker.fill(`${name}-BERT`)
  await expect(page.getByRole('option')).toHaveCount(1)
  await picker.press('ArrowDown')
  await page.keyboard.press('Enter')

  // The search is cleared for the next one
  await expect(picker).toHaveValue('')
  await picker.fill(`${name}-nobody`)
  await expect(page.getByText('No principal matches your search.')).toBeVisible()
  await picker.press('Escape')
  await page.getByRole('button', { name: 'Save' }).click()
  await expect(row.getByText(`${name}-bert`)).toBeVisible()
  await expect(row.getByText(`${name}-anna`)).toHaveCount(0)

  await request.delete(`/api/v1/collections/${name}`)
})
