// Type-level checks: these run under `npm run typecheck` (vue-tsc covers src/**/*.ts)
// and as no-op assertions under Vitest.
import { describe, expectTypeOf, it } from 'vitest'
import type {
  ChartSpec,
  CurrentUser,
  DatasourcePage,
  ListParams,
  Page,
  ErrorCode,
  PathParams,
  QueryParams,
  ReportCellContent,
  ReportGroupContent,
  RequestBody,
  Role,
  SuccessResponse,
  User,
  UserCreateRequest,
  UserPage,
  components,
} from '../types'

describe('api/types aliases', () => {
  it('are the generated schema types, not copies', () => {
    expectTypeOf<CurrentUser>().toEqualTypeOf<components['schemas']['CurrentUser']>()
    expectTypeOf<Role>().toEqualTypeOf<'ADMIN' | 'EDITOR' | 'VIEWER'>()
    expectTypeOf<ChartSpec['chartType']>().toEqualTypeOf<
      'TABLE' | 'BAR' | 'LINE' | 'KPI' | 'PIE' | 'PIVOT'
    >()
    expectTypeOf<'VERSION_CONFLICT'>().toExtend<ErrorCode>()
    expectTypeOf<'BACKEND_UNAVAILABLE'>().toExtend<ErrorCode>()
    expectTypeOf<'PIVOT_TOO_MANY_COLUMNS'>().toExtend<ErrorCode>()
    expectTypeOf<'DATASOURCE_NOT_GRANTED'>().toExtend<ErrorCode>()
    expectTypeOf<
      'REPORT_NOT_PUBLISHED' | 'REPORT_INVALID' | 'REPORT_DATA_INVALID' | 'REPORT_TOO_LARGE'
    >().toExtend<ErrorCode>()
    expectTypeOf<'REPORT_IMPORT_INVALID' | 'IMPORT_BUSY'>().toExtend<ErrorCode>()
  })

  it('narrow report cell contents by their type', () => {
    expectTypeOf<ReportCellContent['type']>().toEqualTypeOf<
      'TEXT' | 'GROUP' | 'DETAIL' | 'VALUE' | 'AGGREGATE' | 'FORMULA'
    >()
    expectTypeOf<Extract<ReportCellContent, { type: 'GROUP' }>>().toEqualTypeOf<ReportGroupContent>()
  })
})

describe('operation helpers', () => {
  it('extract request bodies', () => {
    expectTypeOf<RequestBody<'createUser'>>().toEqualTypeOf<UserCreateRequest>()
    expectTypeOf<RequestBody<'getCurrentUser'>>().toBeNever()
  })

  it('extract success responses, 204 as undefined', () => {
    expectTypeOf<SuccessResponse<'getCurrentUser'>>().toEqualTypeOf<CurrentUser>()
    expectTypeOf<SuccessResponse<'listUsers'>>().toEqualTypeOf<UserPage>()
    expectTypeOf<SuccessResponse<'logout'>>().toEqualTypeOf<undefined>()
  })

  it('extract query and path parameters', () => {
    expectTypeOf<QueryParams<'listUsers'>>().toHaveProperty('page')
    expectTypeOf<QueryParams<'getCurrentUser'>>().toBeNever()
    expectTypeOf<PathParams<'getUser'>>().toEqualTypeOf<{ id: number }>()
  })
})

describe('list helpers (PRD §2.6)', () => {
  it('Page<T> is the generated page shape of every list', () => {
    expectTypeOf<Page<User>>().toEqualTypeOf<Omit<UserPage, 'items'> & { items: User[] }>()
    expectTypeOf<Page<DatasourcePage['items'][number]>>().toExtend<DatasourcePage>()
    expectTypeOf<UserPage>().toExtend<Page<User>>()
  })

  it('ListParams fits the query of list operations', () => {
    expectTypeOf<ListParams>().toExtend<QueryParams<'listUsers'>>()
    expectTypeOf<ListParams>().toExtend<QueryParams<'listDatasources'>>()
  })
})
