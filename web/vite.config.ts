import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { defineConfig, loadEnv, searchForWorkspaceRoot, type Plugin } from 'vite'

const repository = fileURLToPath(new URL('../', import.meta.url))
const recipientInboxDirs = [
  join(repository, 'delivery', 'target', 'demo-recipient-inbox'),
  join(repository, '.archive', 'recipient-inbox'),
]

/** 仅限本地 Vite dev 模式：读取 recipient-demo 写入的最新 6 位验证码，支撑收件人一键演示登录。 */
function demoOtpBridge(): Plugin {
  return {
    name: 'demo-otp-bridge',
    configureServer(server) {
      server.middlewares.use('/__demo/recipient-otp', (_req, res) => {
        try {
          const files = recipientInboxDirs
            .flatMap((dir) => {
              try {
                return readdirSync(dir)
                  .filter(name => name.endsWith('.txt'))
                  .map((name) => {
                    const full = join(dir, name)
                    return { full, mtimeMs: statSync(full).mtimeMs }
                  })
              } catch {
                return []
              }
            })
            .sort((a, b) => b.mtimeMs - a.mtimeMs)
          if (!files.length) {
            res.statusCode = 404
            res.setHeader('Content-Type', 'application/json')
            res.end(JSON.stringify({ error: 'NO_OTP_FILE' }))
            return
          }
          const code = readFileSync(files[0].full, 'utf8').trim()
          res.setHeader('Content-Type', 'application/json')
          res.end(JSON.stringify({ code }))
        } catch {
          res.statusCode = 404
          res.setHeader('Content-Type', 'application/json')
          res.end(JSON.stringify({ error: 'INBOX_UNAVAILABLE' }))
        }
      })
    },
  }
}

export default defineConfig(({ mode }) => {
  const local = loadEnv(mode, repository, 'DELIVERY_')
  const apiPort = process.env.DELIVERY_API_PORT || local.DELIVERY_API_PORT || '8080'

  return {
    plugins: [vue(), demoOtpBridge()],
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
      },
    },
  }
})
