package group.cyt.common.module.adapter.aliexpress;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.PlatformAdapter;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.model.OperationDefinition;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 调用系统使用独立财务授权，拒绝跨系统回落。仅按需读取，不保存正文和游标。
 *
 * @author Codex
 * @date 2026-12-22 19:34:20
 */
@Component
public final class AliexpressCsAdapter implements PlatformAdapter {
    static final String OPERATION = "aliexpresscs.resources.list";
    private static final Set<String> TEXT_FIELDS = Set.of("buyer_feedback", "buyer_reply", "seller_reply",
            "content", "buyer_memo", "list_memo", "order_memo", "event_desc");
    private final CredentialService credentials;
    private final AliexpressCsClient client;

    AliexpressCsAdapter(CredentialService credentials, AliexpressCsClient client) {
        this.credentials = credentials;
        this.client = client;
    }

    @Override
    public boolean supports(String platform) {
        return "aliexpresscs".equals(platform);
    }

    @Override
    public Object invoke(OperationDefinition operation, Map<String, Object> params, String system) {
        if (!OPERATION.equals(operation.key()) || system == null || !system.matches("[a-z0-9_]+")) {
            throw GatewayException.forbidden("速卖通调用系统未授权");
        }
        String resource = JsonUtils.str(params, "resource");
        boolean shops = resource.equals("shops");
        var contract = AliexpressCsResources.RESOURCES.get(resource);
        if (!shops && contract == null) {
            throw GatewayException.invalid("不支持的速卖通只读资源");
        }
        Map<String, String> query = parameters(params, contract);
        String prefix = "ALIEXPRESSCS_" + system.toUpperCase(Locale.ROOT) + "_";
        String token = credentials.resolve(prefix + "API_TOKEN", system);
        if (token == null || token.isBlank()) {
            throw GatewayException.config("当前系统尚未配置速卖通客服只读授权");
        }
        boolean textAllowed = "true".equalsIgnoreCase(credentials.resolve(prefix + "TEXT_ENABLED", system));
        Object data = client.get(resource, query, token);
        if (shops) {
            return directory(data, textAllowed);
        }
        return page(JsonUtils.map(data), contract, query, textAllowed);
    }

    private Map<String, String> parameters(Map<String, Object> params, AliexpressCsResources.Resource contract) {
        var query = new LinkedHashMap<String, String>();
        if (contract == null) {
            if (!params.keySet().equals(Set.of("resource"))) {
                throw GatewayException.invalid("店铺目录不接收查询条件");
            }
            return query;
        }
        if (!JsonUtils.str(params, "seller_id").matches("[0-9]{1,32}")) {
            throw GatewayException.invalid("卖家编号无效");
        }
        for (var entry : params.entrySet()) {
            String key = entry.getKey();
            if (key.equals("resource")) {
                continue;
            }
            if (key.equals("page_size")) {
                int size = JsonUtils.integer(entry.getValue(), -1);
                if (size < 1 || size > 200 || !String.valueOf(size).equals(entry.getValue().toString())) {
                    throw GatewayException.invalid("每页应为 1 到 200 条");
                }
                query.put(key, Integer.toString(size));
                continue;
            }
            if (!Set.of("seller_id", "cursor").contains(key) && !contract.filters().contains(key)) {
                throw GatewayException.invalid("该资源不支持此筛选条件");
            }
            if (!(entry.getValue() instanceof String value) || value.isBlank()
                    || value.length() > ("cursor".equals(key) ? 1200 : 128)) {
                throw GatewayException.invalid("速卖通筛选值或游标无效");
            }
            query.put(key, value);
        }
        return query;
    }

    private Object directory(Object data, boolean textAllowed) {
        if (!(data instanceof List<?> shops)) {
            throw AliexpressCsClient.invalidResponse();
        }
        var result = new ArrayList<Map<String, Object>>();
        for (Object raw : shops) {
            var row = JsonUtils.map(raw);
            if (!JsonUtils.str(row, "seller_id").matches("[0-9]{1,32}") || !(row.get("resources") instanceof List<?>)
                    || !(row.get("shop_name") instanceof String) || !(row.get("text_resources") instanceof List<?>)) {
                throw AliexpressCsClient.invalidResponse();
            }
            result.add(JsonUtils.obj("seller_id", row.get("seller_id"), "shop_name", row.get("shop_name"),
                    "resources", row.get("resources"), "text_resources", textAllowed ? row.get("text_resources") : List.of()));
        }
        return JsonUtils.obj("shops", result);
    }

    private Object page(Map<String, Object> data, AliexpressCsResources.Resource contract,
                        Map<String, String> query, boolean textAllowed) {
        String seller = query.get("seller_id");
        if (!(data.get("items") instanceof List<?> records) || !(data.get("has_more") instanceof Boolean more)
                || records.size() > Integer.parseInt(query.getOrDefault("page_size", "100"))
                || JsonUtils.integer(data.get("count"), -1) != records.size()
                || (more && (JsonUtils.str(data, "next_cursor").isBlank()
                    || JsonUtils.str(data, "next_cursor").equals(query.get("cursor"))))) {
            throw AliexpressCsClient.invalidResponse();
        }
        var items = new ArrayList<Map<String, Object>>();
        Set<String> seen = new HashSet<>();
        for (Object raw : records) {
            var row = JsonUtils.map(raw);
            if (!seller.equals(row.get("seller_id")) || !(row.get("record_id") instanceof String id) || id.isBlank()) {
                throw AliexpressCsClient.invalidResponse();
            }
            if (!seen.add(id)) {
                continue;
            }
            var item = new LinkedHashMap<String, Object>();
            for (String field : contract.fields()) {
                Object value = row.get(field);
                if (value != null && !(value instanceof String || value instanceof Number || value instanceof Boolean)) {
                    throw AliexpressCsClient.invalidResponse();
                }
                item.put(field, textAllowed || !TEXT_FIELDS.contains(field) ? value : null);
            }
            items.add(item);
        }
        return JsonUtils.obj("items", items, "count", items.size(), "has_more", more,
                "next_cursor", more ? data.get("next_cursor") : null, "resume_cursor", data.get("resume_cursor"));
    }
}
