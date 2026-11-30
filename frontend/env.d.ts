/// <reference types="vite/client" />

interface ImportMetaEnv {
  /** 'true' only under `npm run dev:fixtures` (see src/api/fixtureMode.ts). */
  readonly VITE_USE_FIXTURES?: string
}

interface ImportMeta {
  readonly env: ImportMetaEnv
}
