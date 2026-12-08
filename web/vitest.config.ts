import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vitest/config'

// 行为测试：真实挂载 SFC（jsdom），断言渲染结果与交互 emit，
// 取代旧的正则匹配模板字符串式断言（审查报告 R4）。
export default defineConfig({
  plugins: [vue()],
  test: {
    environment: 'jsdom',
    include: ['tests/behavior/**/*.test.ts'],
    globals: false,
  },
})