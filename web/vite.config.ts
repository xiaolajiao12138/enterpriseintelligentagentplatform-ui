import {defineConfig, loadEnv, type ProxyOptions} from 'vite'
import vue from '@vitejs/plugin-vue'

// 独立平台开发入口：浏览器同源请求交由后端校验身份与资源权限。
export default defineConfig(({ mode }) => {
  // loadEnv复用启动进程的环境变量，避免为读取端口扩展浏览器项目的Node类型依赖。
  const environment = loadEnv(mode, '.', 'NEWPLATFORM_')
    const backendPort = environment.NEWPLATFORM_PORT || '18081'
  // 与后端共享监听配置；IP访问沿用Vite默认Host校验，不放开任意域名。
  const bindAddress = environment.NEWPLATFORM_BIND_ADDRESS || '0.0.0.0'
  // 显式绑定某张网卡时代理也访问该地址；通配监听才通过回环地址连接后端。
  const backendHost = bindAddress === '0.0.0.0' ? '127.0.0.1' : bindAddress === '::' ? '[::1]' : bindAddress.includes(':') ? `[${bindAddress}]` : bindAddress
    const backendTarget = `http://${backendHost}:${backendPort}`
    const maintenanceProxy: ProxyOptions = {
        target: backendTarget,
        bypass(request) {
            // 校验进入开发代理的实际连接，后端看到的是代理自身的回环连接。
            const socket = request.socket
            if (!['127.0.0.1', '::1', '::ffff:127.0.0.1'].includes(socket.remoteAddress || '')) return false
            request.headers['x-forwarded-proto'] = 'encrypted' in socket && socket.encrypted ? 'https' : 'http'
        },
    }
  return {
  plugins: [vue()],
  // 仅代理 API 路径段，避免将 /api-keys 和 /api-key-audits 的页面直达/刷新转发给后端。
      server: {
          host: bindAddress, port: 15173, strictPort: true, proxy: {
              '^/api/auth/maintenance-login(?:\\?|$)': maintenanceProxy,
              '^/api(?:/|$)': backendTarget,
              '^/auth/ticket/': backendTarget,
          }
      },
  preview: { host: bindAddress, port: 15173, strictPort: true },
  build: { outDir: 'dist', sourcemap: true },
  }
})
