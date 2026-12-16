import { get, post, put, remove, download } from '~/http';
import type {
  Operation,
  Platform,
  SystemItem,
  CallerAccess,
  CallLog,
  Page,
  Overview,
  Grant,
  Environment,
  Audit,
  PlatformModule,
  CustomApi,
  CustomApiPreflight,
  CredentialPlatform,
  CapabilityReview,
  GrantDecision,
  GrantBatchRequest,
  GrantBatchPreview,
} from './types';
const base = '/admin/api';
export const api = {
  authConfig: () => get<{ dev_login: boolean; env: string }>(`${base}/auth/config`),
  login: (username: string, password: string) =>
    post<{ token: string; actor: string; expires_at: number }>(`${base}/auth/login`, {
      username,
      password,
    }),
  devLogin: () =>
    post<{ token: string; actor: string; expires_at: number }>(`${base}/auth/dev-login`),
  session: () => get<{ actor: string }>(`${base}/auth/session`),
  meta: () =>
    get<{
      env: string;
      dev_mode: boolean;
      actor: string;
      operation_count: number;
      platforms: Platform[];
      systems: string[];
    }>(`${base}/meta`),
  overview: (hours: number) => get<Overview>(`${base}/overview`, { hours }),
  calls: (params: Record<string, unknown>) => get<Page<CallLog>>(`${base}/calls`, params),
  callDetail: (trace: string) =>
    get<{ items: CallLog[] }>(`${base}/calls/${encodeURIComponent(trace)}`),
  exportCalls: (params: Record<string, unknown>) =>
    download(`${base}/export/calls.csv`, 'cyt-common-calls.csv', params),
  registry: () => get<{ operations: Operation[] }>(`${base}/registry`),
  platforms: () => get<{ platforms: Platform[] }>(`${base}/platforms`),
  systems: (silentError = false) =>
    get<{ systems: SystemItem[] }>(`${base}/systems`, undefined, { silentError }),
  createSystem: (body: unknown) => post(`${base}/systems`, body),
  toggleSystem: (key: string) => post(`${base}/systems/${encodeURIComponent(key)}/toggle`),
  keys: (key: string) =>
    get<{
      items: {
        id: number;
        name: string;
        prefix: string;
        revoked: boolean;
        created_at: string;
        last_used_at: string | null;
      }[];
    }>(`${base}/systems/${encodeURIComponent(key)}/apikeys`),
  createKey: (key: string, name: string) =>
    post<{ id: number; key: string }>(`${base}/systems/${encodeURIComponent(key)}/apikeys`, {
      name,
    }),
  revokeKey: (id: number) => remove(`${base}/apikeys/${id}`),
  deleteRevokedKey: (system: string, id: number) =>
    remove(`${base}/systems/${encodeURIComponent(system)}/apikeys/${id}`),
  grants: () =>
    get<{ grants: Grant[]; systems: SystemItem[]; operations: Operation[] }>(`${base}/grants`),
  upsertGrant: (body: unknown) => post(`${base}/grants`, body),
  deleteGrant: (id: number) => remove(`${base}/grants/${id}`),
  effective: (system: string) =>
    get<{ operations: GrantDecision[] }>(`${base}/effective/${encodeURIComponent(system)}`),
  accessMatrix: () =>
    get<{ systems: CallerAccess[] }>(`${base}/access-matrix`, undefined, { silentError: true }),
  toggleGrant: (system: string, operation: string, enabled: boolean, confirm_sensitive = false) =>
    post(`${base}/grants/toggle`, { system, operation, enabled, confirm_sensitive }),
  previewGrantBatch: (body: GrantBatchRequest) =>
    post<GrantBatchPreview>(`${base}/grants/batch/preview`, body),
  applyGrantBatch: (
    body: GrantBatchRequest & {
      revision: string;
      confirm_sensitive: boolean;
      skip_blocked: boolean;
    },
  ) => post<{ ok: boolean; changed: number; skipped: number }>(`${base}/grants/batch`, body),
  audit: (params: Record<string, unknown>) => get<Page<Audit>>(`${base}/audit`, params),
  environments: () =>
    get<{ current: string; writable: boolean; items: Environment[] }>(`${base}/environments`),
  createEnvironment: (body: unknown) => post(`${base}/environments`, body),
  deleteEnvironment: (id: number) => remove(`${base}/environments/${id}`),
  secrets: (env: string, usage?: 'third-party') =>
    get<{
      db_secrets: {
        name: string;
        length: number;
        updated_at: string;
        updated_by: string;
        manager_managed?: boolean;
        bound?: boolean;
      }[];
      writable: boolean;
      secret_manager?: boolean;
      platforms: CredentialPlatform[];
      systems?: { key: string; display_name: string }[];
    }>(`${base}/environments/${encodeURIComponent(env)}/secrets`, { usage }),
  saveSecret: (env: string, values: Record<string, string>) =>
    put(`${base}/environments/${encodeURIComponent(env)}/secrets`, { values }),
  readSecret: (env: string, name: string, action: 'view' | 'copy') =>
    post<{ name: string; value: string; source: string }>(
      `${base}/environments/${encodeURIComponent(env)}/secrets/${encodeURIComponent(name)}/reveal`,
      { action },
    ),
  deleteSecret: (env: string, name: string) =>
    remove(`${base}/environments/${encodeURIComponent(env)}/secrets/${encodeURIComponent(name)}`),
  simulate: (body: unknown) => post<Record<string, unknown>>(`${base}/simulate`, body),
  simulateForPlayground: (body: unknown) =>
    post<{ ok: boolean; error?: { type?: string; message?: string } }>(`${base}/simulate`, body, {
      silentError: true,
      validateStatus: (status) =>
        (status >= 200 && status < 300) || (status >= 400 && status !== 401),
    }).catch(() => ({
      ok: false,
      error: { type: 'transport_error', message: '未收到接口响应，请先查看调用记录。' },
    })),
  simulationReadiness: (operation: string, portalSnapshot: boolean) =>
    get<{ mock: boolean; blockers: Record<string, string>; snapshot_callers?: string[] }>(
      `${base}/simulate/readiness`,
      { operation, portal_snapshot: portalSnapshot },
      { silentError: true },
    ),
  modules: () => get<{ items: PlatformModule[] }>(`${base}/modules`),
  customApis: () => get<{ items: CustomApi[] }>(`${base}/custom-apis`),
  customApiPreflight: (id: number) =>
    get<CustomApiPreflight>(`${base}/custom-apis/${id}/preflight`),
  setApiPublication: (id: number, enabled: boolean) =>
    post<{ ok: boolean; enabled: boolean }>(`${base}/custom-apis/${id}/publication`, { enabled }),
  callbacks: () => get<{ items: Record<string, unknown>[] }>(`${base}/callbacks`),
  saveResource: (
    resource: 'modules' | 'custom-apis' | 'callbacks',
    body: Record<string, unknown>,
  ) =>
    body.id
      ? put<{ ok: boolean; id: number }>(`${base}/${resource}/${body.id}`, body)
      : post<{ ok: boolean; id: number }>(`${base}/${resource}`, body),
  deleteResource: (resource: string, id: number) => remove(`${base}/${resource}/${id}`),
  testCallback: (id: number) => post(`${base}/callbacks/${id}/test`),
  testModule: (id: number) => post(`${base}/modules/${id}/test-auth`),
  docs: () => get<{ operations: Operation[] }>(`${base}/docs`),
  exportBuiltinPackage: () => download('/api-reference/download', 'cyt-common-integration.zip'),
  capabilityReview: () => get<CapabilityReview>(`${base}/capability-review`),
  exportOpenApi: (direction = 'all') =>
    download(`${base}/openapi.json`, 'cyt-common-openapi.json', { direction }),
  exportConsumerPackage: (system: string, direction = 'all') =>
    download(
      `${base}/consumer-package/${encodeURIComponent(system)}`,
      `cyt-${system}-integration.zip`,
      { direction },
    ),
  exportConsumerOpenApi: (system: string, direction = 'all') =>
    download(
      `${base}/consumer-openapi/${encodeURIComponent(system)}`,
      `cyt-${system}-openapi.json`,
      { direction },
    ),
};
