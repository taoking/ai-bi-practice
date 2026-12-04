/// <reference types="vite/client" />

interface ImportMetaEnv {
  /** 'true' only under `npm run dev:fixtures` (vite.config.ts); the constant 'false' in builds and tests. */
  readonly VITE_USE_FIXTURES: 'true' | 'false'
}
