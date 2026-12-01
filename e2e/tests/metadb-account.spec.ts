// Sprint 1 末复验元数据库账号（《架构》§1.2"元数据库账号"，#22 修订；#36）。
// The stack was started on an empty volume by env.sh, so this checks the first-boot path.
import { expect, test } from '@playwright/test'
import { Api, seedUser } from '../support/api'
import { compose, METADB, metadbSql, samplePg, uniq } from '../support/env'

test.describe('元数据库账号复验 (#36, 架构 §1.2)', () => {
  test('#36 §1.2 应用账号不是超级用户，没有 CREATEROLE / CREATEDB，是业务库 owner', () => {
    const [row] = metadbSql(
      `SELECT rolsuper, rolcreaterole, rolcreatedb, rolreplication, rolbypassrls FROM pg_roles WHERE rolname = '${METADB.appUser}'`,
    )
    expect(row).toBe('f|f|f|f|f')
    expect(metadbSql(`SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = '${METADB.db}'`)).toEqual([
      METADB.appUser,
    ])
  })

  test('#36 §1.2 后端启动日志：superuser=false，没有超级用户告警', () => {
    const logs = compose(['logs', '--no-color', 'backend'])
    expect(logs).toContain(`metadb role=${METADB.appUser} superuser=false`)
    expect(logs).not.toContain('metadb connection uses a superuser')
  })

  test('#36 §1.2 后端容器的环境变量里没有超级用户密码', () => {
    const env = compose(['exec', '-T', 'backend', 'env'])
    expect(env).not.toContain(METADB.superuserPassword)
    expect(env).toContain(`BI_DB_USERNAME=${METADB.appUser}`)
  })

  test('#36 §1.2 V1 迁移成功，由应用账号执行；app_user 表的 owner 是应用账号', () => {
    const rows = metadbSql(
      "SELECT version, success, installed_by FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank",
    )
    expect(rows).toContainEqual(`1|t|${METADB.appUser}`)
    expect(metadbSql('SELECT count(*) FROM flyway_schema_history WHERE NOT success')).toEqual(['0'])
    expect(metadbSql("SELECT tableowner FROM pg_tables WHERE tablename IN ('flyway_schema_history', 'app_user') ORDER BY tablename")).toEqual([
      METADB.appUser,
      METADB.appUser,
    ])
  })

  test('#36 §1.2 V2 迁移成功，由应用账号执行；datasource 表的 owner 是应用账号', () => {
    expect(metadbSql("SELECT success, installed_by FROM flyway_schema_history WHERE version = '2'")).toEqual([
      `t|${METADB.appUser}`,
    ])
    expect(metadbSql("SELECT tableowner FROM pg_tables WHERE tablename = 'datasource'")).toEqual([METADB.appUser])
    // Every table and sequence in public belongs to the app role (nothing created by a superuser).
    expect(
      metadbSql(
        `SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
         WHERE n.nspname = 'public' AND c.relkind IN ('r', 'S', 'v', 'm', 'p')
           AND pg_get_userbyid(c.relowner) <> '${METADB.appUser}'`,
      ),
    ).toEqual([])
  })

  test('#36 §1.2 空卷首次启动：初始管理员能登录、能新建用户（读写都通）', async () => {
    const admin = await Api.admin()
    const u = await seedUser(admin, 'VIEWER', 'e2e-metadb-')
    expect(metadbSql(`SELECT role, enabled FROM app_user WHERE id = ${Number(u.id)}`)).toEqual(['VIEWER|t'])
    await admin.dispose()
  })

  test('#36 §1.2 / US-13 新建数据源写入 datasource 表，密码只以密文存储', async () => {
    const admin = await Api.admin()
    const { expected: _e, ...conn } = samplePg('reader')
    const res = await admin.post('/api/datasources', { name: uniq('e2e-metadb-ds-'), ...conn, timezone: 'UTC' })
    expect(res.status(), await res.text()).toBe(201)
    const id = Number((await res.json()).id)
    const dump = metadbSql(`SELECT row_to_json(d)::text FROM datasource d WHERE id = ${id}`)
    expect(dump).toHaveLength(1)
    expect(dump[0]).not.toContain(conn.password)
    expect(dump[0]).toContain('v1:') // CredentialCipher format (#34)
    await admin.dispose()
  })
})
