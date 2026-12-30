import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  server: {
    port: 81,
    proxy: {
      '/api': {
        target: 'http://localhost:8082',
        changeOrigin: true
      }
    }
  },
  build: {
    outDir: 'dist',
    assetsDir: 'assets',
    rollupOptions: {
      output: {
        // 把大体量三方库拆成独立 chunk：element-plus/echarts 改动少、可长期缓存，
        // 业务代码发版后用户只需重新下载小的 index chunk，而不是每次拉 1.3MB 主包
        manualChunks(id) {
          if (!id.includes('node_modules')) return undefined
          if (id.includes('element-plus') || id.includes('@element-plus')) return 'vendor-element-plus'
          if (id.includes('echarts')) return 'vendor-echarts'
          if (id.includes('dayjs')) return 'vendor-dayjs'
          return 'vendor-common'
        }
      }
    }
  }
})
