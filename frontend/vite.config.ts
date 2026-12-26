import tailwindcss from '@tailwindcss/vite'
import react from '@vitejs/plugin-react'
import { defineConfig } from 'vitest/config'

// The dev server proxies the API so the browser sees one origin and the backend needs no CORS configuration.
export default defineConfig({
  plugins: [react(), tailwindcss()],
  server: {
    port: 5173,
    proxy: { '/api': process.env.FLOWFORGE_API_URL ?? 'http://localhost:8080' },
  },
  test: { environment: 'jsdom' },
})
