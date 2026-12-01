// Fixture data must never reach a production build (架构 §3.1 "mock", #68). It is for unit
// tests only; if a dev-only fixture mode comes back (架构 §3.1, e.g. Sprint 2), its branches
// must be dropped by `vite build`. `npm run check:dist` makes sure no fixture is bundled:
//
// - every module in src/test/fixtures/ exports `FIXTURE_MARKER` (starting with the prefix
//   below) and wraps each exported value with `markFixture(value, FIXTURE_MARKER)`;
// - the marker becomes a property key of the data, so whatever part of the data is bundled
//   brings the marker string along, and scripts/check-dist.mjs finds it in dist/.
//
// The property is non-enumerable: `toEqual`, spreading and JSON never see it.

/** Keep in step with scripts/check-dist.mjs. */
export const FIXTURE_MARKER_PREFIX = '__BI_FIXTURE__'

/**
 * Tags `value` with `marker` and returns it. Declared free of side effects, so a bundler drops
 * the call (and the data) when nothing uses the result.
 */
/* @__NO_SIDE_EFFECTS__ */
export function markFixture<T extends object>(value: T, marker: string): T {
  Object.defineProperty(value, marker, { value: true })
  return value
}

/** Whether `value` was tagged with `marker` (tests). */
export function hasFixtureMarker(value: object, marker: string): boolean {
  return Object.prototype.hasOwnProperty.call(value, marker)
}
