// Switch for "backend not ready yet" development (架构 §3.1 "mock").
// api/endpoints/* return data from src/test/fixtures/ instead of calling the backend
// when this is true. It is only turned on by `npm run dev:fixtures`; the DEV check makes
// it a compile-time `false` in every `vite build`, so fixture branches are dropped there.
export const USE_FIXTURES: boolean =
  import.meta.env.DEV && import.meta.env.VITE_USE_FIXTURES === 'true'
