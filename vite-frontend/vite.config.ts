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
    host: '127.0.0.1'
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
