import { test, expect, type APIRequestContext } from '@playwright/test'
import { createDocument } from './support/api'

/** What an earlier run left: a retired index can only be removed a minute after it was active. */
async function removeOtherIndexes(request: APIRequestContext) {
  const { indexes } = (await (await request.get('/api/v1/index')).json()) as { indexes: { id: number; state: string }[] }
  for (const index of indexes) if (index.state !== 'active') await request.delete(`/api/v1/index/${index.id}`)
}

test.describe('Search Index', () => {
  test('rebuilds with other chunking, switches, and goes back', async ({ page, request }) => {
    // The server looks for work every 5 seconds
    test.setTimeout(150_000)
    await removeOtherIndexes(request)
    await createDocument(request)
    const { config } = (await (await request.get('/api/v1/config/runtime')).json()) as { config: { chunkSize: number } }

    try {
      const changed = await request.put('/api/v1/config/runtime', { data: { chunkSize: config.chunkSize + 40 } })
      expect(changed.ok(), `change the chunk size: ${changed.status()} ${await changed.text()}`).toBeTruthy()

      await page.goto('./')
      await page.getByTestId('index-notice').getByRole('button').click()
      await expect(page).toHaveURL(/\/search-index$/)
      const active = page.getByTestId('index-active')
      await expect(active).toContainText('The index was built with other default chunking')
      const before = (await active.getByRole('heading', { level: 2 }).textContent())!.trim()

      const estimated = page.waitForResponse((r) => r.url().endsWith('/index/estimate'))
      await active.getByRole('button', { name: 'Estimate a rebuild' }).click()
      const { destination } = (await (await estimated).json()) as { destination: string }
      expect(destination).toMatch(/^[0-9a-f]{64}$/)
      const dialog = page.getByRole('dialog')
      await expect(dialog).toContainText(/sent to openai at http:\/\/127\.0\.0\.1:\d+\/v1\. This can cost money/)
      await expect(dialog).toContainText(`size ${config.chunkSize + 40}`)
      const start = page.waitForRequest((r) => r.url().endsWith('/index/rebuild'))
      await dialog.getByRole('button', { name: 'Send the documents and rebuild' }).click()
      expect((await start).postDataJSON()).toEqual({
        acceptMissingDocuments: false,
        embeddingProvider: 'openai',
        address: expect.stringMatching(/^http:\/\/127\.0\.0\.1:\d+\/v1$/),
        destination,
        embeddingModel: expect.any(String)
      })
      await expect(dialog).toBeHidden()

      // Without a click or a reload
      await expect(active.getByRole('heading', { level: 2 })).not.toHaveText(before, { timeout: 90_000 })
      await expect(active).not.toContainText('The index was built with other default chunking')
      const old = page.getByTestId('index-retired').filter({ hasText: before })

      await old.getByRole('button', { name: 'Remove' }).click()
      await dialog.getByRole('button', { name: 'Remove' }).click()
      await expect(dialog).toContainText('Try again in a minute')
      await dialog.getByRole('button', { name: 'Close' }).click()

      await old.getByRole('button', { name: 'Go back to this index' }).click()
      // "Switch anyway", if a document that another test just wrote waits
      await expect(async () => {
        await dialog.getByRole('button', { name: /^Switch/ }).click({ timeout: 1_000 })
        await expect(dialog).toBeHidden({ timeout: 5_000 })
      }).toPass()
      await expect(active.getByRole('heading', { level: 2 })).toHaveText(before)
    } finally {
      await request.put('/api/v1/config/runtime', { data: { chunkSize: config.chunkSize } })
    }
  })
})
