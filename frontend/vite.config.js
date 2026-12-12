import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/api/simulations': process.env.VITE_SIMULATOR_URI || 'http://localhost:8086',
    },
  },
})
