package group.cyt.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.JsonNode;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class NasListQuotaContractTest {
  @Test
  void driveDirectoryBrowsingUsesTheRelaxedQuota() {
    var registry = new OperationRegistry(mock(GatewayStore.class));

    assertEquals("120/min", registry.get("nas.objects.list").quota());
    JsonNode grant = null;
    for (var candidate : registry.contract().path("grants")) {
      if (candidate.path("system").asText().equals("drive")
          && candidate.path("operation_pattern").asText().equals("nas.objects.list")) {
        grant = candidate;
        break;
      }
    }
    assertNotNull(grant);
    assertEquals("120/min", grant.path("quota").asText());
  }

  @Test
  void upgradeMigrationUpdatesTheExistingDriveGrant() throws Exception {
    try (var input =
        getClass()
            .getResourceAsStream(
                "/db/migration/V20261211_001__raise_drive_nas_list_quota.sql")) {
      assertNotNull(input);
      String sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(sql.contains("system = 'drive'"));
      assertTrue(sql.contains("operation_pattern = 'nas.objects.list'"));
      assertTrue(sql.contains("quota = '120/min'"));
    }
  }
}
