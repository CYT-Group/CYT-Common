<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { CaretRight, Refresh } from '@element-plus/icons-vue';
import { ElMessage } from 'element-plus';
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
  const [{ systems }, matrix] = await Promise.all([api.systems(), api.accessMatrix()]);
  return { systems, decisions: new Map(matrix.systems.map((caller) => [caller.key, caller])) };
});
const params = ref('{}');
const result = ref<unknown>();
const active = ref('parameters');
const idempotency = ref('');
const selected = computed(() => data.value?.operations.find((o) => o.key === operation.value));
const callerOptions = computed(() =>
  (access.value?.systems || []).map((caller) => {
    const decision = access.value?.decisions.get(caller.key);
    const needsGrant = !decision?.allowed.includes(operation.value);
    const needsKey = caller.apikey_count < 1;
    const requiresDirectCall = decision?.admin_simulation_supported === false;
    const reasons = [];
    if (!caller.enabled) reasons.push('调用方已停用');
    else {
      if (needsGrant) reasons.push('未授权此接口');
      if (needsKey) reasons.push('没有有效的 API Key');
      if (requiresDirectCall) reasons.push('目录授权调用方需携带 API Key 直接调用');
    }
    return { ...caller, needsGrant, needsKey, requiresDirectCall, reason: reasons.join(' · ') };
  }),
);
const selectedCaller = computed(() =>
  callerOptions.value.find((caller) => caller.key === system.value),
);
const executionBlocker = computed(() => {
  if (!selected.value) return '请选择要调试的接口';
  if (selected.value.transport === 'raw_binary') return '原始文件上传需从接入地址发送 PUT 请求';
  if (accessError.value) return '调用方状态加载失败，请刷新状态';
  if (accessLoading.value || !access.value) return '正在检查调用方授权和 API Key';
  if (selectedCaller.value) return selectedCaller.value.reason;
  return callerOptions.value.some((caller) => !caller.reason)
    ? '请选择可执行的调用方'
    : '没有可执行的调用方，请检查接口授权和 API Key';
});

watch([selected, callerOptions], () => {
  if (!selected.value || !access.value || selectedCaller.value) return;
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
});

function refreshAccess() {
  if (!accessLoading.value && !busy.value) void loadAccess();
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
}
watch(selected, reset);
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
  const requestId = idempotency.value || undefined;
  if (!target || executionBlocker.value || busy.value) return;
  let body: unknown;
  try {
    body = JSON.parse(params.value);
    if (!body || Array.isArray(body) || typeof body !== 'object') throw new Error();
  } catch {
    ElMessage.error('参数必须是合法的 JSON 对象');
    return;
  }
  const response = await run(async () => {
    if (
      target.sensitive &&
      !(await confirm(`即将以 ${caller} 身份执行敏感操作「${target.summary}」。确认继续？`, '确认执行'))
    )
      return;
    if (executionBlocker.value || selected.value !== target || system.value !== caller) return;
    return api.simulate({
      system: caller,
      operation: target.key,
      params: body,
      idempotency_key: requestId,
    });
  });
  if (response && selected.value === target && system.value === caller) {
    result.value = response;
    active.value = 'result';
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
                  :loading="accessLoading"
                  :disabled="!selected || accessError || busy"
                  fit-input-width
                  aria-describedby="playground-access-status"
                  placeholder="选择调用方系统"
                  ><el-option
                    v-for="s in callerOptions"
                    :key="s.key"
                    :value="s.key"
                    :label="s.display_name"
                    :disabled="accessLoading || Boolean(s.reason)"
                    class="playground-caller-item"
                  >
                    <div class="playground-caller-option">
                      <span>{{ s.display_name }}</span>
                      <small v-if="s.reason" :title="s.reason">{{ s.reason }}</small>
                    </div>
                  </el-option>
                </el-select>
                <div class="playground-access">
                  <span id="playground-access-status" role="status">
                    {{ executionBlocker || '可执行 · 已授权且有有效 API Key' }}
                  </span>
                  <template v-if="selectedCaller?.enabled && !selectedCaller.requiresDirectCall && !accessLoading">
                    <el-button v-if="selectedCaller.needsGrant" link type="primary" @click="openCallerSetup('access')"
                      >配置授权</el-button
                    >
                    <el-button v-if="selectedCaller.needsKey" link type="primary" @click="openCallerSetup('keys')"
                      >管理密钥</el-button
                    >
                  </template>
                  <el-button link :disabled="accessLoading || busy" @click="refreshAccess"
                    >刷新状态</el-button
                  >
                </div>
              </el-form-item>
            </div>
            <template v-if="selected"
              ><div class="endpoint">
                <el-tag type="success" effect="plain">{{ selected.http_method || 'POST' }}</el-tag
                ><span class="mono">{{ selected.path }}</span
                ><el-tag v-if="selected.sensitive" type="warning" effect="plain">敏感操作</el-tag>
              </div>
              <p class="form-hint">{{ selected.description || selected.summary }}</p></template
            ><el-alert
              title="调试会执行实际网关流程"
              description="系统授权、配额、幂等和调用日志均生效；真实模式下可能产生业务影响。返回 meta.mock=true 时才是模拟调用。"
              type="info"
              :closable="false" /><el-tabs v-model="active" style="margin-top: 22px"
              ><el-tab-pane label="请求参数" name="parameters"
                ><template v-if="selected?.transport === 'raw_binary'">
                  <el-alert
                    title="PUT 原始文件上传"
                    description="以下为 Query 参数示例。由业务后端发送原始文件流并提供准确的 Content-Length。业务 Key 仅保存在后端。"
                    type="info"
                    :closable="false" />
                  <JsonViewer :value="operationExample(selected)" />
                </template>
                <el-input
                  v-else
                  v-model="params"
                  type="textarea"
                  :rows="16"
                  class="request-editor"
                  spellcheck="false" /><el-form-item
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
              ><el-tab-pane label="响应字段说明" name="response-schema"
                ><ResponseFields v-if="selected" :operation="selected" /><el-empty
                  v-else
                  description="当前方向尚无已启用接口" /></el-tab-pane
              ><el-tab-pane label="响应结果" name="result"
                ><JsonViewer v-if="result" :value="result" /><el-empty
                  v-else
                  description="执行请求后查看响应" /></el-tab-pane></el-tabs
          ></el-form>
        </div>
        <footer class="playground-footer">
          <span v-if="executionBlocker" class="playground-execution-hint">{{ executionBlocker }}</span>
          <el-button :icon="Refresh" @click="reset">重置参数</el-button
          ><el-button
            type="primary"
            :icon="CaretRight"
            :loading="busy"
            :disabled="busy || Boolean(executionBlocker)"
            aria-describedby="playground-access-status"
            @click="execute"
            >执行请求</el-button
          >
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
.playground-caller-item {
  height: auto;
  min-height: 34px;
  padding-block: 6px;
  line-height: 1.5;
}
.playground-caller-option > span {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
}
.playground-caller-option small {
  display: block;
  white-space: normal;
  overflow-wrap: anywhere;
}
.playground-caller-option small,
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
  gap: 4px 10px;
  width: 100%;
  margin-top: 6px;
}
.playground-execution-hint {
  align-self: center;
  margin-right: auto;
}
.playground-footer {
  flex-wrap: wrap;
}
</style>
