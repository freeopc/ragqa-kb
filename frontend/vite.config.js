import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import http from 'node:http'

export default defineConfig({
  // 部署到 /kb/ 前缀：构建后静态资源路径以 /kb/ 开头（与 nginx location 对应）
  base: '/kb/',
  plugins: [vue()],
  server: {
    port: 5174,
    proxy: {
      // 只把后端接口转发到 8081（本项目后端）。base=/kb/ 后，SPA 模块/资源也是 /kb/* 开头，
      // 因此必须精确到 /kb/api，否则模块请求会被误转发给 Spring 报 "No static resource"。
      '/kb/api': {
        target: 'http://localhost:8081',
        changeOrigin: true,
        // 每个请求新建连接，不复用 keep-alive 池：后端长请求处理期间，
        // 池中空闲连接可能已被 Tomcat keep-alive 关闭，复用会报 502 "Error reading from remote server"
        agent: new http.Agent({ keepAlive: false }),
        // 大文档解析+向量化较慢（数十秒~数分钟），放宽代理等待上游响应超时
        proxyTimeout: 600000,
        timeout: 600000,
      },
    },
  },
})
