import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import path from "path";

export default defineConfig({
  plugins: [
    react(),
  ],
  base: '/',
  resolve: {
    alias: {
      "@": path.resolve(import.meta.dirname, "./src"),
    },
  },
  server: {
    port: 3000,
    host: '127.0.0.1',
    proxy: {
      '/api/v1': 'http://127.0.0.1:6365',
      '/system-info': { target: 'ws://127.0.0.1:6365', ws: true },
    },
  },
  build: {
    outDir: 'dist',
    sourcemap: false,
    minify: false,
    rolldownOptions: {
      treeshake: false,
    }
  }
});
