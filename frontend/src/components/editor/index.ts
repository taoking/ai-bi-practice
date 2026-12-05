// The chart editor's parts (US-48, US-50): the field zone (zones from the chart type's channels),
// the config panel (type, mode, style, save) and the spec draft helpers. The editor page is
// views/charts/ChartEditorView.vue (#146).
export { default as FieldZone } from './FieldZone.vue'
export { default as ConfigPanel } from './ConfigPanel.vue'
export { emptyFieldZone, type FieldZoneValue, type ZoneKey } from './fieldZoneState'
