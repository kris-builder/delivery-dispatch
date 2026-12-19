import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { defineConfig, loadEnv, searchForWorkspaceRoot } from 'vite'

export default defineConfig(({ mode }) => {
  const local = loadEnv(mode, fileURLToPath(new URL('../', import.meta.url)), 'DELIVERY_')
  const apiPort = process.env.DELIVERY_API_PORT || local.DELIVERY_API_PORT || '8080'

  return {
    plugins: [vue()],
    build: {
      rolldownOptions: {
        input: {
          main: fileURLToPath(new URL('./index.html', import.meta.url)),
          planning: fileURLToPath(new URL('./planning-draft.html', import.meta.url)),
          recipient: fileURLToPath(new URL('./recipient.html', import.meta.url)),
        },
      },
    },
    server: {
      host: '127.0.0.1',
      port: 5173,
      strictPort: true,
      fs: {
        allow: [searchForWorkspaceRoot(process.cwd()), fileURLToPath(new URL('../fixtures/', import.meta.url))],
      },
      proxy: {
        '/api': `http://127.0.0.1:${apiPort}`,
        '/demo-proof/signoff-sample': `http://127.0.0.1:${apiPort}`,
      },
    },
  }
})
