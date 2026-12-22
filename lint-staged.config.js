export default {
  // Run without a shell, so no `cd admin-ui && ...`
  'admin-ui/src/**/*.{ts,vue}': 'npx --prefix admin-ui eslint -c admin-ui/eslint.config.js'
}
