import { test, expect, type APIRequestContext } from '@playwright/test'

const SOURCE = 'env-directory' // INGEST_DIR in playwright.config.ts

/** What an earlier run left, or this one: the source has no schedule and is not paused. */
async function asConfigured(request: APIRequestContext) {
  for (const response of [
    await request.delete(`/api/v1/ingest/sources/${SOURCE}/schedule`),
    await request.post(`/api/v1/ingest/sources/${SOURCE}/resume`)
  ]) expect(response.ok(), `${response.url()}: ${response.status()} ${await response.text()}`).toBeTruthy()
}

async function lastRunId(request: APIRequestContext): Promise<number> {
  const { runs } = (await (await request.get(`/api/v1/ingest/runs?source=${SOURCE}&pageSize=1`)).json()) as { runs: { id: number }[] }
  return runs[0]?.id ?? 0
}

test.describe('Ingestion', () => {
  test('sets a schedule, pauses, resumes, runs a source, and shows the run in the history', async ({ page, request }) => {
    test.setTimeout(90_000)
    await asConfigured(request)
    const before = await lastRunId(request)

    try {
      await page.goto('./ingestion')
      const source = page.getByTestId(`source-${SOURCE}`)
      await expect(source).toContainText('No scheduled runs')

      await source.getByRole('button', { name: `Schedule of ${SOURCE}` }).click()
      const dialog = page.getByRole('dialog')
      await expect(dialog.getByRole('button', { name: 'Use the configured one' })).toBeHidden()
      await dialog.getByLabel('Schedule', { exact: true }).fill('every morning')
      await dialog.getByLabel('Time zone').fill('Europe/London')
      await dialog.getByRole('button', { name: 'Save' }).click()
      await expect(dialog).toContainText("Invalid ingestion schedule 'every morning'")
      await dialog.getByLabel('Schedule', { exact: true }).fill('0 5 * * *')
      await dialog.getByLabel('Schedule', { exact: true }).press('Enter')
      await expect(dialog).toBeHidden()
      await expect(source).toContainText('0 5 * * * (Europe/London), changed by an administrator')

      await source.getByRole('button', { name: `Pause ${SOURCE}` }).click()
      await expect(source).toContainText('None while it is paused')
      await source.getByRole('button', { name: `Resume ${SOURCE}` }).click()
      await expect(source).not.toContainText('None while it is paused')

      await source.getByRole('button', { name: `Run ${SOURCE}` }).click()
      await expect(page.getByText(`${SOURCE} complete!`)).toBeVisible()
      const id = await lastRunId(request)
      expect(id).toBeGreaterThan(before)
      const run = page.getByTestId(`run-${id}`)
      await expect(run).toContainText('Succeeded')
      await expect(run).toContainText('On request')

      // What the run stored is indexed after it. Another test's outage can hold that up for some seconds
      await expect(source).not.toContainText('To be indexed', { timeout: 60_000 })

      await source.getByRole('button', { name: `Schedule of ${SOURCE}` }).click()
      await dialog.getByRole('button', { name: 'Use the configured one' }).click()
      await expect(dialog).toBeHidden()
      await expect(source).toContainText('No scheduled runs')
    } finally {
      await asConfigured(request)
    }
  })

  test('says in the history which documents of a run failed, and why', async ({ page, request }) => {
    const { config } = ((await (await request.get('/api/v1/ingest/sources')).json()) as { name: string; config: { path: string } }[])
      .find((source) => source.name === SOURCE)!
    // The directory can be read, but its documents cannot be stored in a collection that does not exist
    const collection = 'e2e-no-such-collection'
    const response = await request.post('/api/v1/ingest/directory', { data: { path: config.path, metadata: { collection } } })
    expect(response.status(), await response.text()).toBe(200)
    const result = (await response.json()) as { documentsAdded: number; documentsFailed: number; failures: { document: string; error: string }[] }
    expect(result.documentsAdded).toBe(0)
    expect(result.documentsFailed).toBeGreaterThan(0)
    expect(result.failures[0]!.error).toContain(collection)

    const { runs } = (await (await request.get(`/api/v1/ingest/runs?source=${encodeURIComponent(`api:directory:${config.path}`)}&pageSize=1`)).json()) as {
      runs: { id: number; failures: unknown }[]
    }
    expect(runs[0]!.failures).toEqual(result.failures)

    await page.goto('./ingestion')
    const run = page.getByTestId(`run-${runs[0]!.id}`)
    await expect(run).toContainText('Some documents failed')
    const reason = run.getByText(result.failures[0]!.error).first()
    await expect(reason).toBeHidden()
    await run.getByText(`Why ${result.documentsFailed} document(s) failed`).click()
    await expect(reason).toBeVisible()
    await expect(run.getByText(result.failures[0]!.document).first()).toBeVisible()
  })
})
