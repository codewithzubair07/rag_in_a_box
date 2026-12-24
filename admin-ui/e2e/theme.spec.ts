import { test, expect, type Locator } from '@playwright/test'
import { STUB_ANSWER, createDocument } from './support/api'

/** WCAG contrast of the element's text with what is behind it. */
function contrast(element: Locator): Promise<number> {
  return element.evaluate((el) => {
    // A canvas turns every CSS colour into sRGB, and lays translucent ones over what is below
    const context = document.createElement('canvas').getContext('2d', { willReadFrequently: true })!
    const luminance = (colors: string[]) => {
      for (const color of colors) {
        context.fillStyle = color
        context.fillRect(0, 0, 1, 1)
      }
      const [r, g, b] = [...context.getImageData(0, 0, 1, 1).data]
        .map((v) => v / 255)
        .map((v) => (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4))
      return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }
    const backgrounds: string[] = []
    for (let e: Element | null = el; e; e = e.parentElement) backgrounds.unshift(getComputedStyle(e).backgroundColor)
    const [dark, light] = [luminance(backgrounds), luminance([...backgrounds, getComputedStyle(el).color])].sort((a, b) => a - b)
    return (light + 0.05) / (dark + 0.05)
  })
}

for (const theme of ['light', 'dark']) {
  test.describe(`The ${theme} theme is readable`, () => {
    test.beforeEach(({ page }) => page.addInitScript((t) => localStorage.setItem('ragbox-theme', t), theme))

    const expectReadable = (element: Locator) => expect.poll(() => contrast(element)).toBeGreaterThanOrEqual(4.5)

    test('in the API docs', async ({ page }) => {
      await page.goto('api-docs')
      await expectReadable(page.locator('.swagger-ui .info .title'))
      await expectReadable(page.locator('.swagger-ui .info p').first())
      await expectReadable(page.locator('.swagger-ui .opblock-summary-path').first())
    })

    test('in the upload area', async ({ page }) => {
      await page.goto('documents/upload')
      await page.getByRole('tab', { name: 'File Upload' }).click()
      await expectReadable(page.getByText('Drag & drop files here'))
      await expectReadable(page.getByText('or click to browse'))
      await page.getByText('or click to browse').hover()
      await expectReadable(page.getByText('or click to browse'))
    })

    test('in the document preview', async ({ page, request }) => {
      const { filename } = await createDocument(request)
      await page.goto('documents')
      await page.getByLabel('Search', { exact: true }).fill(filename)
      await page.getByRole('row', { name: filename }).getByTitle('Quick Preview').click()
      // Dark tabs with light text in the dark theme
      const text = theme === 'dark' ? 'rgb(255, 255, 255)' : 'rgb(0, 0, 0)'
      await expect(page.getByRole('tab', { name: 'Info' })).toHaveCSS('color', text)
      await expectReadable(page.getByRole('tab', { name: /Chunks/ }))
    })

    test('in an answer of the chat', async ({ page, request }) => {
      await createDocument(request)
      await page.goto('chat')
      await page.getByPlaceholder('Type your question...').fill('What does the fox do?')
      await page.keyboard.press('Enter')
      await expectReadable(page.getByText(STUB_ANSWER))
      await page.getByRole('button', { name: /Show Sources/ }).click()
      await expectReadable(page.locator('.source-content').first())
      await expectReadable(page.getByText('Was this helpful?'))
    })

    test('on the cards of the configuration page', async ({ page }) => {
      await page.goto('config')
      await expectReadable(page.getByText('Configure chunking strategies per collection'))
    })
  })
}
