// Aliases over the generated contract types (US-86, 架构 §3.1).
// Rule: only aliases and type-level helpers here; never hand-write a request/response shape.
// When openapi.yaml adds a schema, run `npm run gen:api` and add its alias below.
import type { components, operations, paths } from './generated/schema'

export type { components, operations, paths }

export type Schemas = components['schemas']

// ---- Operation helpers (for api/endpoints/*) ----

export type OperationId = keyof operations

type JsonBody<T> = T extends { content: { 'application/json': infer B } } ? B : never
type OpResponses<Op extends OperationId> = operations[Op]['responses']
type OpParameters<Op extends OperationId> = operations[Op]['parameters']

/** JSON request body of an operation; `never` when it takes none. */
export type RequestBody<Op extends OperationId> = operations[Op] extends { requestBody?: infer R }
  ? JsonBody<NonNullable<R>>
  : never

/** Body of the 2xx response; `undefined` for 204 (http.ts returns undefined, 架构 §3.3). */
export type SuccessResponse<Op extends OperationId> = {
  [S in keyof OpResponses<Op>]: S extends 200 | 201 | 202
    ? JsonBody<OpResponses<Op>[S]>
    : S extends 204
      ? undefined
      : never
}[keyof OpResponses<Op>]

/** Query parameters of an operation; `never` when it takes none. */
export type QueryParams<Op extends OperationId> = NonNullable<OpParameters<Op>['query']>
/** Path parameters of an operation; `never` when it takes none. */
export type PathParams<Op extends OperationId> = NonNullable<OpParameters<Op>['path']>

// ---- List helpers (PRD §2.6; every list operation shares these parameters and page shape) ----

/** `page`, `size`, `sort`, `q` of any list operation. */
export interface ListParams {
  page: components['parameters']['Page']
  size: components['parameters']['Size']
  sort?: components['parameters']['Sort']
  q?: components['parameters']['Q']
}

/** `{ items, page, size, total }` of any list operation, with its item type. */
export type Page<T> = Omit<Schemas['UserPage'], 'items'> & { items: T[] }

// ---- Schema aliases (same order as components.schemas in openapi.yaml) ----

export type Id = Schemas['Id']
export type Version = Schemas['Version']
export type Timestamp = Schemas['Timestamp']
export type Name = Schemas['Name']
export type Description = Schemas['Description']
export type Role = Schemas['Role']
export type ErrorCode = Schemas['ErrorCode']
export type ErrorBody = Schemas['ErrorBody']
export type FieldError = Schemas['FieldError']
export type NotFoundDetails = Schemas['NotFoundDetails']
export type VersionConflictDetails = Schemas['VersionConflictDetails']
export type ResourceType = Schemas['ResourceType']
export type ResourceRef = Schemas['ResourceRef']
export type ResourceInUseDetails = Schemas['ResourceInUseDetails']
export type DuplicateNameDetails = Schemas['DuplicateNameDetails']
export type ConnectionFailureReason = Schemas['ConnectionFailureReason']
export type ConnectionFailedDetails = Schemas['ConnectionFailedDetails']
export type PrivilegeDetails = Schemas['PrivilegeDetails']
export type ChartSpecErrorReason = Schemas['ChartSpecErrorReason']
export type ChartSpecInvalidDetails = Schemas['ChartSpecInvalidDetails']
export type PivotTooManyColumnsDetails = Schemas['PivotTooManyColumnsDetails']
export type SqlParseErrorDetails = Schemas['SqlParseErrorDetails']
export type SqlNotAllowedReason = Schemas['SqlNotAllowedReason']
export type SqlNotAllowedDetails = Schemas['SqlNotAllowedDetails']
export type DatasetFieldInUseDetails = Schemas['DatasetFieldInUseDetails']
export type QueryFailedDetails = Schemas['QueryFailedDetails']
export type QueryTimeoutDetails = Schemas['QueryTimeoutDetails']
export type RateLimitedDetails = Schemas['RateLimitedDetails']
export type HealthStatus = Schemas['HealthStatus']
export type LoginRequest = Schemas['LoginRequest']
export type CurrentUser = Schemas['CurrentUser']
export type Username = Schemas['Username']
export type Password = Schemas['Password']
export type User = Schemas['User']
export type UserPage = Schemas['UserPage']
export type UserCreateRequest = Schemas['UserCreateRequest']
export type UserUpdateRequest = Schemas['UserUpdateRequest']
export type PasswordResetRequest = Schemas['PasswordResetRequest']
export type DatasourceType = Schemas['DatasourceType']
export type PrivilegeLevel = Schemas['PrivilegeLevel']
export type PrivilegeFinding = Schemas['PrivilegeFinding']
export type PrivilegeReport = Schemas['PrivilegeReport']
export type Host = Schemas['Host']
export type DbIdentifier = Schemas['DbIdentifier']
export type Timezone = Schemas['Timezone']
export type DatasourceCreateRequest = Schemas['DatasourceCreateRequest']
export type DatasourceUpdateRequest = Schemas['DatasourceUpdateRequest']
export type ConnectionTestRequest = Schemas['ConnectionTestRequest']
export type ConnectionTestResult = Schemas['ConnectionTestResult']
export type WriteRiskAcknowledgement = Schemas['WriteRiskAcknowledgement']
export type SyncStatus = Schemas['SyncStatus']
export type DatasourceSync = Schemas['DatasourceSync']
export type Datasource = Schemas['Datasource']
export type DatasourcePage = Schemas['DatasourcePage']
export type DatasourceAccessMode = Schemas['DatasourceAccessMode']
export type DatasourceGrant = Schemas['DatasourceGrant']
export type DatasourceAccessSettings = Schemas['DatasourceAccessSettings']
export type DatasourceAccessUpdateRequest = Schemas['DatasourceAccessUpdateRequest']
export type SourceTable = Schemas['SourceTable']
export type SourceTableList = Schemas['SourceTableList']
export type SourceColumn = Schemas['SourceColumn']
export type DataType = Schemas['DataType']
export type FieldRole = Schemas['FieldRole']
export type Aggregation = Schemas['Aggregation']
export type DatasetKind = Schemas['DatasetKind']
export type DatasetField = Schemas['DatasetField']
export type DatasetSource = Schemas['DatasetSource']
export type Dataset = Schemas['Dataset']
export type DatasetSummary = Schemas['DatasetSummary']
export type DatasetPage = Schemas['DatasetPage']
export type TableDatasetCreateRequest = Schemas['TableDatasetCreateRequest']
export type SqlText = Schemas['SqlText']
export type SqlDatasetCreateRequest = Schemas['SqlDatasetCreateRequest']
export type SqlDryRunRequest = Schemas['SqlDryRunRequest']
export type SqlUpdateRequest = Schemas['SqlUpdateRequest']
export type DatasetFieldUpdate = Schemas['DatasetFieldUpdate']
export type DatasetUpdateRequest = Schemas['DatasetUpdateRequest']
export type FieldValues = Schemas['FieldValues']
export type ScalarValue = Schemas['ScalarValue']
export type CellValue = Schemas['CellValue']
export type ResultColumn = Schemas['ResultColumn']
export type QueryResult = Schemas['QueryResult']
export type PivotTotals = Schemas['PivotTotals']
export type GeneratedSqlParam = Schemas['GeneratedSqlParam']
export type GeneratedSql = Schemas['GeneratedSql']
export type GeneratedSqlStatement = Schemas['GeneratedSqlStatement']
export type ChartType = Schemas['ChartType']
export type TimeGrain = Schemas['TimeGrain']
export type Dimension = Schemas['Dimension']
export type Measure = Schemas['Measure']
export type ColumnRef = Schemas['ColumnRef']
export type FilterOperator = Schemas['FilterOperator']
export type Filter = Schemas['Filter']
export type SortDirection = Schemas['SortDirection']
export type Sort = Schemas['Sort']
export type Filters = Schemas['Filters']
export type Sorts = Schemas['Sorts']
export type PivotSorts = Schemas['PivotSorts']
export type Limit = Schemas['Limit']
export type SpecVersion = Schemas['SpecVersion']
export type ChartSpec = Schemas['ChartSpec']
export type TableChartSpec = Schemas['TableChartSpec']
export type TableOptions = Schemas['TableOptions']
export type BarChartSpec = Schemas['BarChartSpec']
export type BarOptions = Schemas['BarOptions']
export type LineChartSpec = Schemas['LineChartSpec']
export type LineOptions = Schemas['LineOptions']
export type KpiChartSpec = Schemas['KpiChartSpec']
export type KpiOptions = Schemas['KpiOptions']
export type PieChartSpec = Schemas['PieChartSpec']
export type PieOptions = Schemas['PieOptions']
export type PivotChartSpec = Schemas['PivotChartSpec']
export type PivotOptions = Schemas['PivotOptions']
export type Chart = Schemas['Chart']
export type ChartSummary = Schemas['ChartSummary']
export type ChartPage = Schemas['ChartPage']
export type ChartCreateRequest = Schemas['ChartCreateRequest']
export type ChartUpdateRequest = Schemas['ChartUpdateRequest']
export type ChartPreviewRequest = Schemas['ChartPreviewRequest']
export type DashboardLayoutItem = Schemas['DashboardLayoutItem']
export type DashboardCrossFilter = Schemas['DashboardCrossFilter']
export type DashboardFilterId = Schemas['DashboardFilterId']
export type DashboardFilterType = Schemas['DashboardFilterType']
export type DashboardFilter = Schemas['DashboardFilter']
export type DashboardChartSummary = Schemas['DashboardChartSummary']
export type Dashboard = Schemas['Dashboard']
export type DashboardSummary = Schemas['DashboardSummary']
export type DashboardDatasourceUsage = Schemas['DashboardDatasourceUsage']
export type DashboardPage = Schemas['DashboardPage']
export type DashboardWriteFields = Schemas['DashboardWriteFields']
export type DashboardCreateRequest = Schemas['DashboardCreateRequest']
export type DashboardUpdateRequest = Schemas['DashboardUpdateRequest']
export type FilterValueInput = Schemas['FilterValueInput']
export type CrossFilterSelection = Schemas['CrossFilterSelection']
export type CrossFilterInput = Schemas['CrossFilterInput']
export type DashboardChartDataRequest = Schemas['DashboardChartDataRequest']
export type AuditAction = Schemas['AuditAction']
export type AuditTargetType = Schemas['AuditTargetType']
export type AuditActorType = Schemas['AuditActorType']
export type AuditActor = Schemas['AuditActor']
export type AuditTarget = Schemas['AuditTarget']
export type AuditLog = Schemas['AuditLog']
export type AuditLogPage = Schemas['AuditLogPage']
