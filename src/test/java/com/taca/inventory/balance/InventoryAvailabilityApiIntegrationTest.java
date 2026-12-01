package com.taca.inventory.balance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.taca.inventory.common.uuid.UuidV7;
import com.taca.inventory.support.AbstractMySqlIntegrationTest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class InventoryAvailabilityApiIntegrationTest extends AbstractMySqlIntegrationTest {

    private static final String AVAILABILITY_PATH = "/internal/inventory/availability";
    private static final String TOKEN_HEADER = "X-Internal-Service-Token";
    private static final String REQUEST_ID_HEADER = "X-Request-ID";
    private static final String REQUEST_ID = "req-avail-001";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private BalanceRepository balanceRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void iApi01_singleSkuReturnsExactAvailabilityAndMetadata() throws Exception {
        MvcResult result = mockMvc.perform(get(AVAILABILITY_PATH)
                        .param("sku_ids", SKU_A.toString())
                        .header(TOKEN_HEADER, INTERNAL_TOKEN)
                        .header(REQUEST_ID_HEADER, REQUEST_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].sku_id").value(SKU_A.toString()))
                .andExpect(jsonPath("$.data[0].available_qty").value(10))
                .andExpect(jsonPath("$.data[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.data[0].as_of").isString())
                .andExpect(jsonPath("$.meta.request_id").value(REQUEST_ID))
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        String asOf = root.path("data").get(0).path("as_of").asText();
        assertThat(asOf).endsWith("Z");
        assertThat(Instant.parse(asOf)).isNotNull();
    }

    @Test
    void iApi01_multiSkuCommaSeparatedAndRepeatedParamsPreserveOrderIncludeDisabledAndDeduplicate() throws Exception {
        mockMvc.perform(get(AVAILABILITY_PATH)
                        .param("sku_ids", SKU_A + "," + SKU_C + "," + SKU_A)
                        .header(TOKEN_HEADER, INTERNAL_TOKEN)
                        .header(REQUEST_ID_HEADER, REQUEST_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].sku_id").value(SKU_A.toString()))
                .andExpect(jsonPath("$.data[0].available_qty").value(10))
                .andExpect(jsonPath("$.data[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.data[1].sku_id").value(SKU_C.toString()))
                .andExpect(jsonPath("$.data[1].available_qty").value(0))
                .andExpect(jsonPath("$.data[1].status").value("DISABLED"))
                .andExpect(jsonPath("$.meta.request_id").value(REQUEST_ID));

        mockMvc.perform(get(AVAILABILITY_PATH)
                        .param("sku_ids", SKU_D.toString(), SKU_A.toString(), SKU_D.toString())
                        .header(TOKEN_HEADER, INTERNAL_TOKEN)
                        .header(REQUEST_ID_HEADER, REQUEST_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].sku_id").value(SKU_D.toString()))
                .andExpect(jsonPath("$.data[0].available_qty").value(5))
                .andExpect(jsonPath("$.data[1].sku_id").value(SKU_A.toString()))
                .andExpect(jsonPath("$.data[1].available_qty").value(10));
    }

    @Test
    void iApi01_batchOf100SkusReturnsAll100WithZeroSideEffects() throws Exception {
        List<UUID> batchSkuIds = new ArrayList<>(100);
        Instant now = Instant.now();
        for (int i = 1; i <= 100; i++) {
            UUID skuId = UuidV7.generate();
            InventoryBalance item = new InventoryBalance(
                    UuidV7.generate(), skuId, UuidV7.generate(), UuidV7.generate(),
                    "BATCH-" + i, InventoryItemStatus.ACTIVE, i, 0L, 0L, 1L, now, now
            );
            assertThat(balanceRepository.insertIfAbsent(item)).isEqualTo(1);
            batchSkuIds.add(skuId);
        }

        long reservationsBefore = countRows("stock_reservations");
        long movementsBefore = countRows("stock_movements");
        long totalAvailableBefore = sumColumn("inventory_items", "qty_available");
        long totalReservedBefore = sumColumn("inventory_items", "qty_reserved");
        long totalVersionBefore = sumColumn("inventory_items", "version");

        String csv = batchSkuIds.stream().map(UUID::toString).collect(Collectors.joining(","));

        MvcResult result = mockMvc.perform(get(AVAILABILITY_PATH)
                        .param("sku_ids", csv)
                        .header(TOKEN_HEADER, INTERNAL_TOKEN)
                        .header(REQUEST_ID_HEADER, REQUEST_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(100))
                .andExpect(jsonPath("$.meta.request_id").value(REQUEST_ID))
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        assertThat(data.get(0).path("sku_id").asText()).isEqualTo(batchSkuIds.get(0).toString());
        assertThat(data.get(0).path("available_qty").asInt()).isEqualTo(1);
        assertThat(data.get(99).path("sku_id").asText()).isEqualTo(batchSkuIds.get(99).toString());
        assertThat(data.get(99).path("available_qty").asInt()).isEqualTo(100);

        assertThat(countRows("stock_reservations")).isEqualTo(reservationsBefore);
        assertThat(countRows("stock_movements")).isEqualTo(movementsBefore);
        assertThat(sumColumn("inventory_items", "qty_available")).isEqualTo(totalAvailableBefore);
        assertThat(sumColumn("inventory_items", "qty_reserved")).isEqualTo(totalReservedBefore);
        assertThat(sumColumn("inventory_items", "version")).isEqualTo(totalVersionBefore);
    }

    @Test
    void iApi02_101SkusReturns400InvalidInput() throws Exception {
        List<String> tooManySkus = new ArrayList<>(101);
        for (int i = 0; i < 101; i++) {
            tooManySkus.add(UuidV7.generate().toString());
        }

        mockMvc.perform(get(AVAILABILITY_PATH)
                        .param("sku_ids", String.join(",", tooManySkus))
                        .header(TOKEN_HEADER, INTERNAL_TOKEN)
                        .header(REQUEST_ID_HEADER, REQUEST_ID))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_INVALID_INPUT"));
    }

    @Test
    void iApi02_missingOrEmptySkuIdsReturns400InvalidInput() throws Exception {
        mockMvc.perform(get(AVAILABILITY_PATH)
                        .header(TOKEN_HEADER, INTERNAL_TOKEN)
                        .header(REQUEST_ID_HEADER, REQUEST_ID))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_INVALID_INPUT"));

        mockMvc.perform(get(AVAILABILITY_PATH)
                        .param("sku_ids", "")
                        .header(TOKEN_HEADER, INTERNAL_TOKEN)
                        .header(REQUEST_ID_HEADER, REQUEST_ID))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_INVALID_INPUT"));
    }

    @Test
    void iApi02_invalidUuidReturns400InvalidInput() throws Exception {
        mockMvc.perform(get(AVAILABILITY_PATH)
                        .param("sku_ids", "not-a-uuid")
                        .header(TOKEN_HEADER, INTERNAL_TOKEN)
                        .header(REQUEST_ID_HEADER, REQUEST_ID))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_INVALID_INPUT"));
    }

    @Test
    void iApi02_unknownValidUuidReturns404SkuNotFound() throws Exception {
        mockMvc.perform(get(AVAILABILITY_PATH)
                        .param("sku_ids", UuidV7.generate().toString())
                        .header(TOKEN_HEADER, INTERNAL_TOKEN)
                        .header(REQUEST_ID_HEADER, REQUEST_ID))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_SKU_NOT_FOUND"));
    }

    @Test
    void iApi02_missingOrWrongInternalTokenReturns401Unauthenticated() throws Exception {
        mockMvc.perform(get(AVAILABILITY_PATH)
                        .param("sku_ids", SKU_A.toString())
                        .header(REQUEST_ID_HEADER, REQUEST_ID))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_UNAUTHENTICATED"));

        mockMvc.perform(get(AVAILABILITY_PATH)
                        .param("sku_ids", SKU_A.toString())
                        .header(TOKEN_HEADER, "wrong-internal-token")
                        .header(REQUEST_ID_HEADER, REQUEST_ID))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVENTORY_UNAUTHENTICATED"));
    }

    private long countRows(String table) {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return count != null ? count : 0L;
    }

    private long sumColumn(String table, String column) {
        Long sum = jdbcTemplate.queryForObject("SELECT COALESCE(SUM(" + column + "), 0) FROM " + table, Long.class);
        return sum != null ? sum : 0L;
    }
}
