package com.taca.inventory.balance;

import static org.assertj.core.api.Assertions.assertThat;

import com.taca.inventory.common.uuid.UuidV7;
import com.taca.inventory.support.AbstractMySqlIntegrationTest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class BalanceRepositoryIntegrationTest extends AbstractMySqlIntegrationTest {

    @Autowired
    private BalanceRepository balanceRepository;

    @Test
    void findBySkuId_returnsSeededSkuAWithExactFields() {
        Optional<InventoryBalance> found = balanceRepository.findBySkuId(SKU_A);

        assertThat(found).isPresent();
        InventoryBalance balance = found.orElseThrow();
        assertThat(balance.skuId()).isEqualTo(SKU_A);
        assertThat(balance.qtyAvailable()).isEqualTo(10L);
        assertThat(balance.qtyReserved()).isZero();
        assertThat(balance.status()).isEqualTo(InventoryItemStatus.ACTIVE);
        assertThat(balance.version()).isEqualTo(1L);
        assertThat(balance.updatedAt()).isNotNull();
    }

    @Test
    void findAllBySkuIds_returnsMultipleSeededSkus() {
        List<InventoryBalance> balances = balanceRepository.findAllBySkuIds(List.of(SKU_A, SKU_C, SKU_D));

        assertThat(balances).hasSize(3);
        Map<UUID, InventoryBalance> bySku = balances.stream()
                .collect(Collectors.toMap(InventoryBalance::skuId, Function.identity()));

        assertThat(bySku.get(SKU_A).qtyAvailable()).isEqualTo(10L);
        assertThat(bySku.get(SKU_A).status()).isEqualTo(InventoryItemStatus.ACTIVE);
        assertThat(bySku.get(SKU_C).qtyAvailable()).isZero();
        assertThat(bySku.get(SKU_C).status()).isEqualTo(InventoryItemStatus.DISABLED);
        assertThat(bySku.get(SKU_D).qtyAvailable()).isEqualTo(5L);
        assertThat(bySku.get(SKU_D).qtyReserved()).isEqualTo(5L);
        assertThat(bySku.get(SKU_D).version()).isEqualTo(4L);
    }

    @Test
    void insertIfAbsent_insertsFreshSkuAndIgnoresDuplicate() {
        UUID freshSkuId = UuidV7.generate();
        Instant now = Instant.now();

        InventoryBalance first = new InventoryBalance(
                UuidV7.generate(), freshSkuId, UuidV7.generate(), UuidV7.generate(),
                "FRESH-SKU-1", InventoryItemStatus.ACTIVE, 25L, 0L, 0L, 1L, now, now
        );
        InventoryBalance duplicate = new InventoryBalance(
                UuidV7.generate(), freshSkuId, UuidV7.generate(), UuidV7.generate(),
                "FRESH-SKU-DUP", InventoryItemStatus.DISABLED, 99L, 5L, 0L, 2L, now, now
        );

        assertThat(balanceRepository.insertIfAbsent(first)).isEqualTo(1);
        assertThat(balanceRepository.insertIfAbsent(duplicate)).isZero();

        InventoryBalance persisted = balanceRepository.findBySkuId(freshSkuId).orElseThrow();
        assertThat(persisted.qtyAvailable()).isEqualTo(25L);
        assertThat(persisted.qtyReserved()).isZero();
        assertThat(persisted.status()).isEqualTo(InventoryItemStatus.ACTIVE);
        assertThat(persisted.version()).isZero();
    }

    @Test
    void compareAndSetBalance_incrementsVersionAndRejectsStaleExpectedVersion() {
        UUID freshSkuId = UuidV7.generate();
        Instant now = Instant.now();
        InventoryBalance fresh = new InventoryBalance(
                UuidV7.generate(), freshSkuId, UuidV7.generate(), UuidV7.generate(),
                "CAS-SKU-1", InventoryItemStatus.ACTIVE, 10L, 0L, 0L, 1L, now, now
        );
        assertThat(balanceRepository.insertIfAbsent(fresh)).isEqualTo(1);

        assertThat(balanceRepository.compareAndSetBalance(freshSkuId, 0L, 7L, 3L)).isEqualTo(1);

        InventoryBalance afterFirstCas = balanceRepository.findBySkuId(freshSkuId).orElseThrow();
        assertThat(afterFirstCas.qtyAvailable()).isEqualTo(7L);
        assertThat(afterFirstCas.qtyReserved()).isEqualTo(3L);
        assertThat(afterFirstCas.version()).isEqualTo(1L);

        assertThat(balanceRepository.compareAndSetBalance(freshSkuId, 0L, 2L, 8L)).isZero();

        InventoryBalance afterStaleCas = balanceRepository.findBySkuId(freshSkuId).orElseThrow();
        assertThat(afterStaleCas.qtyAvailable()).isEqualTo(7L);
        assertThat(afterStaleCas.qtyReserved()).isEqualTo(3L);
        assertThat(afterStaleCas.version()).isEqualTo(1L);
    }
}
