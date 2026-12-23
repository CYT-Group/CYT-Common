package group.cyt.common.module.adapter.aliexpress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.model.OperationDefinition;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 验证系统隔离、按卖家校验、正文开关及游标。
 *
 * @author Codex
 * @date 2026-12-22 19:50:00
 */
public class AliexpressCsAdapterTest {
    /**
     * 为跨平台路由测试提供真实的适配器，隔离上游网络请求。
     *
     * @param credentials 测试凭据服务
     * @return 使用模拟客户端的客服适配器
     */
    public static AliexpressCsAdapter offlineAdapter(CredentialService credentials) {
        return new AliexpressCsAdapter(credentials, mock(AliexpressCsClient.class));
    }

    private final CredentialService credentials = mock(CredentialService.class);
    private final AliexpressCsClient client = mock(AliexpressCsClient.class);
    private final OperationDefinition operation = mock(OperationDefinition.class);
    private final AliexpressCsAdapter adapter = new AliexpressCsAdapter(credentials, client);
    private final Map<String, Object> params = JsonUtils.obj("resource", "reviews", "seller_id", "12");

    AliexpressCsAdapterTest() {
        when(operation.key()).thenReturn(AliexpressCsAdapter.OPERATION);
        when(credentials.resolve("ALIEXPRESSCS_CS_API_TOKEN", "cs")).thenReturn("test-fixture");
    }

    @Test
    void rejectsUnrelatedFiltersOrMissingCallerConfigurationBeforeNetwork() {
        assertThat(AliexpressCsResources.RESOURCES).hasSize(32);
        assertThatThrownBy(() -> adapter.invoke(operation, params, "another")).isInstanceOf(GatewayException.class);
        params.put("tracking_no", "forbidden");
        assertThatThrownBy(() -> adapter.invoke(operation, params, "cs")).isInstanceOf(GatewayException.class);
        verifyNoInteractions(client);
    }

    @Test
    void rejectsCrossShopAndRepeatedCursors() {
        var row = JsonUtils.obj("seller_id", "13", "record_id", "r1");
        var data = JsonUtils.obj("items", List.of(row), "count", 1, "has_more", false);
        when(client.get(eq("reviews"), anyMap(), eq("test-fixture"))).thenReturn(data);
        assertThatThrownBy(() -> adapter.invoke(operation, params, "cs")).isInstanceOf(GatewayException.class);
        row.put("seller_id", "12");
        data.put("has_more", true);
        data.put("next_cursor", "a+/==");
        params.put("cursor", "a+/==");
        assertThatThrownBy(() -> adapter.invoke(operation, params, "cs")).isInstanceOf(GatewayException.class);
        assertThat(AliexpressCsClient.endpoint("reviews", Map.of("cursor", "a+/==")).getRawQuery())
                .isEqualTo("cursor=a%2B%2F%3D%3D");
    }

    @Test
    void enforcesTextSwitchAndSuppressesUnknownFields() {
        var row = JsonUtils.obj("seller_id", "12", "record_id", "r1", "buyer_feedback", "good", "extra", "bad");
        when(client.get(eq("reviews"), anyMap(), eq("test-fixture"))).thenReturn(
                JsonUtils.obj("items", List.of(row, row), "count", 2, "has_more", false));
        var result = JsonUtils.map(adapter.invoke(operation, params, "cs"));
        assertThat(result).containsEntry("count", 1);
        assertThat(JsonUtils.write(result)).doesNotContain("good", "extra");
        when(credentials.resolve("ALIEXPRESSCS_CS_TEXT_ENABLED", "cs")).thenReturn("true");
        assertThat(JsonUtils.write(adapter.invoke(operation, params, "cs"))).contains("good").doesNotContain("extra");
    }
}
