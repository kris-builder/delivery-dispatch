import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { defineConfig, loadEnv } from 'vite'

export default defineConfig(({ mode }) => {
  const local = loadEnv(mode, fileURLToPath(new URL('../', import.meta.url)), 'DELIVERY_')
  const apiPort = process.env.DELIVERY_API_PORT || local.DELIVERY_API_PORT || '8080'

  return {
    plugins: [vue()],
    appType: 'mpa',
    server: {
      host: '127.0.0.1',
      port: 5173,
      strictPort: true,
      proxy: {
        '/api': `http://127.0.0.1:${apiPort}`,
        '/demo-proof/signoff-sample': `http://127.0.0.1:${apiPort}`,
      },
    },
  }
})
