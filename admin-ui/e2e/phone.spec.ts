import { test, expect } from '@playwright/test'

const paths = [
  '', 'chat', 'documents', 'documents/upload', 'analytics', 'suggestions', 'experiments', 'config', 'config/runtime',
  'config/collections', 'users', 'groups', 'permissions', 'chunking', 'visibility', 'search-index', 'ingestion', 'api-docs'
]

test.describe('On a phone', () => {
  test.use({ viewport: { width: 375, height: 740 } })

  for (const path of paths) {
    test(`/${path} is not wider than the screen`, async ({ page }) => {
      await page.goto(`./${path}`)
      await expect(page.getByRole('heading', { level: 1 }).first()).toBeVisible()
      await page.waitForLoadState('networkidle')
      expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBe(375)
    })
  }

  for (const path of ['analytics', 'suggestions']) {
    test(`/${path} shows every time range`, async ({ page }) => {
      await page.goto(path)
      await expect(page.getByRole('button', { name: 'Last 30 Days' })).toBeInViewport({ ratio: 1 })
    })
  }

  test('the conversations open over the chat, and close when one is chosen', async ({ page }) => {
    await page.goto('chat')
    const newChat = page.getByRole('navigation').getByRole('button', { name: 'New Chat' })
    await expect(newChat).not.toBeInViewport()
    await page.getByRole('button', { name: 'Expand Sidebar' }).click()
    await expect(newChat).toBeInViewport({ ratio: 1 })
    await newChat.click()
    await expect(newChat).not.toBeInViewport()
  })
})
