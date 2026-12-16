<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { CaretRight, CircleCheck, InfoFilled, Refresh } from '@element-plus/icons-vue';
import { api } from '~/api';
import { useRequest, useAction, confirm } from '~/composables/useRequest';
import { operationExample } from '~/utils/schema';
import PageHeader from '~/components/PageHeader.vue';
import PageState from '~/components/PageState.vue';
import SchemaFields from '~/components/SchemaFields.vue';
import JsonViewer from '~/components/JsonViewer.vue';
import ResponseFields from '~/components/ResponseFields.vue';
import { operationDirection, type Direction } from '~/utils/integration-direction';
const route = useRoute();
const router = useRouter();
const { data, loading, error, load } = useRequest(api.registry);
const { busy, run } = useAction();
const operation = ref(String(route.query.operation || ''));
const direction = ref<Direction>(route.query.direction === 'internal' ? 'internal' : 'third_party');
const operations = computed(() =>
  (data.value?.operations || []).filter((o) => operationDirection(o) === direction.value),
);
watch(direction, () => {
  if (!operations.value.some((o) => o.key === operation.value))
    operation.value = operations.value[0]?.key || '';
});
watch(
  () => route.query.operation,
  (key) => {
    if (key) operation.value = String(key);
  },
);
const system = ref(String(route.query.system || ''));
const {
  data: access,
  loading: accessLoading,
  error: accessError,
  load: loadAccess,
} = useRequest(async () => {
  const [{ systems }, matrix] = await Promise.all([api.systems(true), api.accessMatrix()]);
  return { systems, decisions: new Map(matrix.systems.map((caller) => [caller.key, caller])) };
});
const params = ref('{}');
const paramsError = ref('');
const result = ref<Awaited<ReturnType<typeof api.simulateForPlayground>>>();
const active = ref('parameters');
const idempotency = ref('');
const selected = computed(() => data.value?.operations.find((o) => o.key === operation.value));
const portalSnapshot = computed(() => {
  if (selected.value?.key !== 'wecom.directory.list') return false;
  try {
    const snapshot = JSON.parse(params.value)?.snapshot;
    return !!snapshot && typeof snapshot === 'object' && !Array.isArray(snapshot);
  } catch {
    return false;
  }
});
const readinessRequest = useRequest(async () => {
  const key = operation.value;
  const snapshot = portalSnapshot.value;
  return { key, snapshot, ...(await api.simulationReadiness(key, snapshot)) };
});
const readiness = computed(() => {
  const response = readinessRequest.data.value;
  return response?.key === selected.value?.key && response?.snapshot === portalSnapshot.value ? response : undefined;
});
const accessFailed = computed(() => accessError.value || readinessRequest.error.value);
const checkingAccess = computed(
  () =>
    accessLoading.value ||
    readinessRequest.loading.value ||
    (!accessFailed.value && (!access.value || (!!selected.value && !readiness.value))),
);
const callerOptions = computed(() =>
  (access.value?.systems || []).map((caller) => {
    const decision = access.value?.decisions.get(caller.key);
    const needsGrant = !decision?.allowed.includes(operation.value);
    const needsKey = caller.apikey_count < 1;
    const requiresDirectCall = decision?.admin_simulation_supported === false;
    const credentialBlocker = readiness.value?.blockers[caller.key];
    const reasons: { label: string; detail: string }[] = [];
    if (!caller.enabled) reasons.push({ label: '已停用', detail: '调用方已停用' });
    else {
      if (needsGrant) reasons.push({ label: '未授权', detail: '未授权此接口' });
      if (needsKey) reasons.push({ label: '无 API Key', detail: '没有有效的 API Key' });
      if (requiresDirectCall)
        reasons.push({ label: '需直连', detail: '目录授权调用方需携带 API Key 直接调用' });
      if (credentialBlocker) reasons.push({ label: '缺上游凭据', detail: credentialBlocker });
    }
    return {
      ...caller,
      needsGrant,
      needsKey,
      requiresDirectCall,
      credentialBlocker,
      labels: reasons.map(({ label }) => label),
      reason: reasons.map(({ detail }) => detail).join(' · '),
    };
  }),
);
const callerGroups = computed(() =>
  [
    { label: '网关预检通过', callers: callerOptions.value.filter((caller) => !caller.reason) },
    { label: '网关预检未通过', callers: callerOptions.value.filter((caller) => caller.reason) },
  ].filter((group) => group.callers.length),
);
const selectedCaller = computed(() =>
  callerOptions.value.find((caller) => caller.key === system.value),
);
const snapshotCall = computed(() => readiness.value?.snapshot_callers?.includes(system.value) ?? false);
const snapshotRejected = computed(() => snapshotCall.value && result.value?.error?.type === 'forbidden');
const executionBlocker = computed(() => {
  if (!selected.value) return '请选择要调试的接口';
  if (selected.value.transport === 'raw_binary') return '原始文件上传需从接入地址发送 PUT 请求';
  if (selected.value.transport === 'binary_response') return '请从接入地址发送 POST 请求下载原件';
  if (accessFailed.value) return '调用方状态检查失败，请刷新状态';
  if (checkingAccess.value) return '正在检查授权、API Key 和上游配置';
  if (selectedCaller.value) return selectedCaller.value.reason;
  return callerOptions.value.some((caller) => !caller.reason)
    ? '请选择可执行的调用方'
    : '没有可执行的调用方，展开列表查看原因';
});
const invocationMode = computed(() => {
  if (selected.value?.transport === 'raw_binary')
    return {
      label: '文件流',
      tone: 'info' as const,
      detail: '从业务后端发送 PUT 请求，附上原始文件和准确的 Content-Length。',
    };
  if (selected.value?.transport === 'binary_response')
    return { label: '文件下载', tone: 'info' as const, detail: '从业务后端发送 JSON 请求，接收原始文件流。' };
  if (accessFailed.value)
    return { label: '待确认', tone: 'info' as const, detail: '刷新状态后查看调用方式。' };
  if (!readiness.value || checkingAccess.value)
    return { label: '待检查', tone: 'info' as const, detail: '正在确认接口的调用方式和前置条件。' };
  if (snapshotCall.value)
    return {
      label: '门户快照',
      tone: 'info' as const,
      detail: 'OA 会按调用方系统标识和所选部门校验通讯录可见范围。',
    };
  if (readiness.value.mock)
    return {
      label: '模拟调用',
      tone: 'info' as const,
      detail: '网关会校验参数和授权，并返回模拟数据。',
    };
  return {
    label: '真实调用',
    tone: 'warning' as const,
    detail: selected.value?.tags.includes('write')
      ? '请求会写入上游服务，并计入配额和调用日志。执行前请核对参数。'
      : '请求会访问上游服务，并计入配额和调用日志。',
  };
});

watch([selected, callerOptions, checkingAccess], () => {
  if (!selected.value || checkingAccess.value || accessFailed.value || selectedCaller.value) return;
  system.value = callerOptions.value.find((caller) => !caller.reason)?.key || '';
});
watch(
  () => route.query.system,
  (key) => {
    if (key) system.value = String(key);
  },
);
watch(system, () => {
  result.value = undefined;
  if (active.value === 'result') active.value = 'parameters';
});
watch(params, () => {
  paramsError.value = '';
  result.value = undefined;
  if (active.value === 'result') active.value = 'parameters';
});

function refreshAccess() {
  if (busy.value) return;
  if (!accessLoading.value) void loadAccess();
  if (selected.value && !readinessRequest.loading.value) void readinessRequest.load();
}
function openCallerSetup(tab: 'access' | 'keys') {
  void router.push({
    path: `/systems/${encodeURIComponent(system.value)}`,
    query: { tab, operation: operation.value, direction: direction.value },
  });
}
function reset() {
  params.value = JSON.stringify(selected.value ? operationExample(selected.value) : {}, null, 2);
  result.value = undefined;
  idempotency.value = '';
  paramsError.value = '';
  active.value = 'parameters';
}
watch(selected, reset);
watch([selected, portalSnapshot], ([target]) => {
  if (target) void readinessRequest.load();
});
onMounted(async () => {
  refreshAccess();
  window.addEventListener('focus', refreshAccess);
  await load();
  if (operation.value && !route.query.direction)
    direction.value =
      data.value?.operations.find((o) => o.key === operation.value)?.integration_kind ||
      'third_party';
  if (!operation.value) operation.value = operations.value[0]?.key || '';
});
onUnmounted(() => window.removeEventListener('focus', refreshAccess));
async function execute() {
  const target = selected.value;
  const caller = system.value;
  const requestParams = params.value;
  const requestId = idempotency.value || undefined;
  if (!target || executionBlocker.value || busy.value) return;
  let body: unknown;
  try {
    body = JSON.parse(requestParams);
    if (!body || Array.isArray(body) || typeof body !== 'object') throw new Error();
  } catch {
    active.value = 'parameters';
    paramsError.value = '请求参数需要是合法的 JSON 对象，请检查引号、逗号和括号。';
    return;
  }
  const response = await run(async () => {
    if (
      target.sensitive &&
      !(await confirm(
        `即将以 ${caller} 身份执行敏感操作「${target.summary}」。确认继续？`,
        '确认执行',
      ))
    )
      return;
    if (executionBlocker.value || selected.value !== target || system.value !== caller || params.value !== requestParams) return;
    return api.simulateForPlayground({
      system: caller,
      operation: target.key,
      params: body,
      idempotency_key: requestId,
    });
  });
  if (response && selected.value === target && system.value === caller && params.value === requestParams) {
    result.value = response;
    active.value = 'result';
    if (['not_configured', 'forbidden'].includes(response.error?.type || '')) refreshAccess();
  }
}
</script>
<template>
  <div>
    <PageHeader
      title="接口调试"
      description="以指定业务系统身份执行完整网关流程，验证参数、权限和上游结果。"
    /><PageState :loading="loading" :error="error" @retry="load"
      ><section class="panel">
        <div class="panel-body">
          <el-radio-group v-model="direction" aria-label="调试调用方向"
            ><el-radio-button value="third_party">第三方服务调试</el-radio-button
            ><el-radio-button value="internal">自有能力调试</el-radio-button></el-radio-group
          >
          <p class="form-hint">
            {{
              direction === 'third_party'
                ? '验证我们调用第三方服务时的参数、授权与返回结果。'
                : '验证其他系统调用我们自己的业务接口时的入参和响应契约。'
            }}
          </p>
          <el-form label-position="top"
            ><div class="playground-selectors">
              <el-form-item label="选择操作" required
                ><el-select v-model="operation" filterable placeholder="搜索操作标识"
                  ><el-option
                    v-for="o in operations"
                    :key="o.key"
                    :value="o.key"
                    :label="`${o.key} · ${o.summary}`" /></el-select></el-form-item
              ><el-form-item label="调用方系统" required
                ><el-select
                  v-model="system"
                  :loading="checkingAccess"
                  :disabled="!selected || accessFailed || busy"
                  fit-input-width
                  filterable
                  aria-describedby="playground-access-status"
                  placeholder="选择调用方系统"
                >
                  <el-option-group
                    v-for="group in callerGroups"
                    :key="group.label"
                    :label="group.label"
                  >
                    <el-option
                      v-for="caller in group.callers"
                      :key="caller.key"
                      :value="caller.key"
                      :label="`${caller.display_name} · ${caller.key}`"
                      :disabled="checkingAccess || Boolean(caller.reason)"
                    >
                      <div
                        class="playground-caller-option"
                        :title="caller.reason || caller.display_name"
                      >
                        <span class="playground-caller-name">{{ caller.display_name }} · {{ caller.key }}</span>
                        <span v-if="caller.labels.length" class="playground-caller-badges">
                          <span
                            v-for="label in caller.labels"
                            :key="label"
                            class="playground-caller-badge"
                          >
                            {{ label }}
                          </span>
                        </span>
                      </div>
                    </el-option>
                  </el-option-group>
                </el-select>
                <div class="playground-access" :class="{ 'is-ready': !executionBlocker && !snapshotRejected }">
                  <div class="playground-access-status">
                    <el-icon aria-hidden="true">
                      <InfoFilled v-if="executionBlocker || snapshotRejected" />
                      <CircleCheck v-else />
                    </el-icon>
                    <span id="playground-access-status" role="status">
                      {{
                        executionBlocker || (snapshotRejected
                          ? '上次通讯录查询被拒绝，请核对调用方标识和部门范围'
                          : snapshotCall
                            ? '网关预检通过 · OA 在执行时校验部门可见范围'
                            : '可执行 · 授权和配置检查通过')
                      }}
                    </span>
                  </div>
                  <div class="playground-access-actions">
                    <template
                      v-if="
                        selectedCaller?.enabled &&
                        !selectedCaller.requiresDirectCall &&
                        !checkingAccess
                      "
                    >
                      <el-button
                        v-if="selectedCaller.needsGrant"
                        link
                        type="primary"
                        @click="openCallerSetup('access')"
                        >配置授权</el-button
                      >
                      <el-button
                        v-if="selectedCaller.needsKey"
                        link
                        type="primary"
                        @click="openCallerSetup('keys')"
                        >管理密钥</el-button
                      >
                      <el-button
                        v-if="selectedCaller.credentialBlocker"
                        link
                        type="primary"
                        @click="
                          router.push({
                            path: '/credentials',
                            query: { platform: selected?.platform },
                          })
                        "
                        >配置上游凭据</el-button
                      >
                    </template>
                    <el-button link :disabled="checkingAccess || busy" @click="refreshAccess"
                      >刷新状态</el-button
                    >
                  </div>
                </div>
              </el-form-item>
            </div>
            <div v-if="selected" class="playground-operation">
              <div class="playground-endpoint">
                <el-tag size="small" effect="plain">{{ selected.http_method || 'POST' }}</el-tag>
                <code>{{ selected.path }}</code>
                <el-tag v-if="selected.sensitive" size="small" type="warning" effect="plain"
                  >敏感操作</el-tag
                >
              </div>
              <p class="playground-operation-description">
                {{ selected.description || selected.summary }}
              </p>
              <div class="playground-invocation">
                <el-tag size="small" :type="invocationMode.tone" effect="light">{{
                  invocationMode.label
                }}</el-tag>
                <span>{{ invocationMode.detail }}</span>
              </div>
            </div>
            <el-tabs v-model="active" class="playground-tabs"
              ><el-tab-pane label="请求参数" name="parameters"
                ><template v-if="selected?.transport === 'raw_binary'">
                  <JsonViewer :value="operationExample(selected)" />
                </template>
                <el-input
                  v-else
                  v-model="params"
                  type="textarea"
                  :rows="16"
                  class="request-editor"
                  :class="{ 'has-error': paramsError }"
                  :aria-invalid="Boolean(paramsError)"
                  :aria-describedby="paramsError ? 'playground-params-error' : undefined"
                  aria-label="请求 JSON"
                  spellcheck="false" />
                <p
                  v-if="paramsError"
                  id="playground-params-error"
                  class="playground-params-error"
                  role="alert"
                >
                  <el-icon aria-hidden="true"><InfoFilled /></el-icon>
                  {{ paramsError }}
                </p>
                <el-form-item
                  v-if="selected?.idempotent"
                  :label="
                    selected?.tags.includes('idempotency_required')
                      ? '幂等键（可用请求体 request_id）'
                      : '幂等键（可选）'
                  "
                  style="margin-top: 20px"
                  ><el-input
                    v-model="idempotency"
                    placeholder="同一业务请求使用相同的唯一键"
                    maxlength="128" /></el-form-item></el-tab-pane
              ><el-tab-pane label="参数说明" name="schema"
                ><SchemaFields v-if="selected" :schema="selected.schema" /></el-tab-pane
              ><el-tab-pane label="响应字段说明" name="response-schema">
                <ResponseFields v-if="selected" :operation="selected" />
                <p v-else class="playground-empty">当前方向没有可调试的接口。</p> </el-tab-pane
              ><el-tab-pane label="响应结果" name="result">
                <template v-if="result">
                  <div v-if="!result.ok" class="playground-result-error" role="alert">
                    <el-tag size="small" type="danger" effect="plain">执行失败</el-tag>
                    <span>{{ result.error?.message || '请求失败，请查看完整响应。' }}</span>
                  </div>
                  <JsonViewer :value="result" />
                </template>
                <p v-else class="playground-empty">执行请求后，此处会显示响应。</p>
              </el-tab-pane></el-tabs
            ></el-form
          >
        </div>
        <footer class="playground-footer">
          <span v-if="executionBlocker" class="playground-execution-hint">
            <el-icon aria-hidden="true"><InfoFilled /></el-icon>
            {{ executionBlocker }}
          </span>
          <div class="playground-footer-actions">
            <el-button :icon="Refresh" @click="reset">重置参数</el-button>
            <el-button
              type="primary"
              :icon="CaretRight"
              :loading="busy"
              :disabled="busy || Boolean(executionBlocker)"
              aria-describedby="playground-access-status"
              @click="execute"
              >执行请求</el-button
            >
          </div>
        </footer>
      </section></PageState
    >
    <el-button
      @click="
        route.query.system
          ? router.push({
              path: `/systems/${encodeURIComponent(String(route.query.system))}`,
              query: { tab: 'docs', operation, direction },
            })
          : direction === 'internal'
            ? router.push({ path: '/exposed', query: { operation: operation || undefined } })
            : router.push({ path: '/registry', query: { platform: operation.split('.')[0] } })
      "
      >{{
        route.query.system
          ? '返回调用方'
          : direction === 'internal' && operation
            ? '返回接口详情'
            : '返回服务接口'
      }}</el-button
    >
  </div>
</template>
<style scoped>
.playground-caller-option {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.playground-caller-name {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}
.playground-caller-badges {
  display: flex;
  flex: none;
  align-items: center;
  gap: 4px;
}
.playground-caller-badge {
  padding: 1px 6px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-regular);
  font-weight: 400;
  font-size: 11px;
  line-height: 1.5;
}
.playground-operation {
  margin-top: 4px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  overflow: hidden;
}
.playground-endpoint,
.playground-invocation {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 10px;
  padding: 10px 14px;
}
.playground-endpoint {
  background: var(--app-surface-soft);
}
.playground-endpoint code {
  min-width: 0;
  overflow-wrap: anywhere;
}
.playground-operation-description {
  margin: 0;
  padding: 10px 14px;
  color: var(--el-text-color-regular);
  font-size: 13px;
  line-height: 1.65;
}
.playground-invocation {
  border-top: 1px solid var(--el-border-color-lighter);
  color: var(--el-text-color-regular);
  font-size: 12px;
  line-height: 1.5;
}
.playground-tabs {
  margin-top: 18px;
}
.playground-params-error {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 8px 0 0;
  color: var(--el-color-danger-dark-2);
  font-size: 12px;
}
.playground-result-error {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 8px;
  font-size: 13px;
  color: var(--el-text-color-regular);
}
.playground-empty {
  margin: 0;
  padding: 20px 14px;
  border: 1px dashed var(--el-border-color);
  border-radius: 6px;
  color: var(--el-text-color-regular);
  background: var(--app-surface-soft);
  text-align: center;
  font-size: 13px;
}
.request-editor.has-error :deep(.el-textarea__inner) {
  box-shadow: 0 0 0 1px var(--el-color-danger) inset;
}
.playground-access,
.playground-execution-hint {
  color: var(--el-text-color-regular);
  font-size: 12px;
  line-height: 1.5;
}
.playground-access {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 4px 12px;
  width: 100%;
  margin-top: 8px;
  padding: 7px 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  background: var(--app-surface-soft);
}
.playground-access-status,
.playground-execution-hint {
  display: flex;
  align-items: baseline;
  gap: 6px;
}
.playground-access-status .el-icon,
.playground-execution-hint .el-icon {
  flex: none;
  align-self: flex-start;
  margin-top: 2px;
  font-size: 14px;
}
.playground-access.is-ready .el-icon {
  color: var(--el-color-success-dark-2);
}
.playground-access-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 10px;
}
.playground-access-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}
.playground-access-actions :deep(.el-button) {
  height: 24px;
  font-size: 12px;
}
.playground-execution-hint {
  align-self: center;
  margin-right: auto;
}
.playground-footer {
  flex-wrap: wrap;
}
.playground-footer-actions {
  display: flex;
  gap: 10px;
  margin-left: auto;
}
.playground-footer-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}
@media (max-width: 600px) {
  .playground-footer-actions {
    width: 100%;
    justify-content: flex-end;
  }
}
</style>
