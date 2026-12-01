package com.taca.inventory.common.uuid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class UuidBinaryCodecTest {

    @Nested
    @DisplayName("UuidV7 generation")
    class UuidV7Tests {

        @Test
        void generate_producesValidRfc9562Version7AndVariant2() {
            UUID first = UuidV7.generate();
            UUID second = UuidV7.generate();

            assertThat(first.version()).isEqualTo(7);
            assertThat(first.variant()).isEqualTo(2);
            assertThat(second.version()).isEqualTo(7);
            assertThat(second.variant()).isEqualTo(2);
            assertThat(first).isNotEqualTo(second);
        }

        @Test
        void generateWithInstant_embeds48BitEpochMillisInTopBits() {
            Instant timestamp = Instant.parse("2026-12-01T11:30:45.678Z");
            UUID uuid = UuidV7.generate(timestamp);

            assertThat(uuid.version()).isEqualTo(7);
            assertThat(uuid.variant()).isEqualTo(2);
            assertThat(uuid.getMostSignificantBits() >>> 16).isEqualTo(timestamp.toEpochMilli());
        }

        @Test
        void generateWithIncreasingInstants_ordersMonotonicallyInUnsignedBinaryForm() {
            UUID earlier = UuidV7.generate(Instant.parse("2026-12-01T10:00:00.000Z"));
            UUID later = UuidV7.generate(Instant.parse("2026-12-01T10:00:00.001Z"));

            assertThat(Arrays.compareUnsigned(UuidBinaryCodec.toBytes(earlier), UuidBinaryCodec.toBytes(later)))
                    .isNegative();
        }
    }

    @Nested
    @DisplayName("toBytes and fromBytes")
    class BinaryCodecTests {

        @Test
        void toBytesAndFromBytes_roundTripUuidV7AndPreserveBigEndianOrder() {
            UUID original = UUID.fromString("0193a5b0-7c12-7def-89ab-cdef01234567");
            byte[] bytes = UuidBinaryCodec.toBytes(original);

            assertThat(bytes).hasSize(16);
            assertThat(bytes).containsExactly(
                    (byte) 0x01, (byte) 0x93, (byte) 0xa5, (byte) 0xb0,
                    (byte) 0x7c, (byte) 0x12, (byte) 0x7d, (byte) 0xef,
                    (byte) 0x89, (byte) 0xab, (byte) 0xcd, (byte) 0xef,
                    (byte) 0x01, (byte) 0x23, (byte) 0x45, (byte) 0x67
            );
            assertThat(UuidBinaryCodec.fromBytes(bytes)).isEqualTo(original);
        }

        @Test
        void toBytes_nullUuid_throwsIllegalArgumentException() {
            assertThatThrownBy(() -> UuidBinaryCodec.toBytes(null))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @ParameterizedTest
        @ValueSource(ints = {0, 1, 15, 17, 32})
        void fromBytes_invalidLength_throwsIllegalArgumentException(int length) {
            assertThatThrownBy(() -> UuidBinaryCodec.fromBytes(new byte[length]))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("parseStrict")
    class ParseStrictTests {

        @Test
        void parseStrict_validLowercaseAndUppercase36CharUuid_succeeds() {
            String lower = "0193a5b0-7c12-7def-89ab-cdef01234567";
            assertThat(UuidBinaryCodec.parseStrict(lower)).isEqualTo(UUID.fromString(lower));
            assertThat(UuidBinaryCodec.parseStrict(lower.toUpperCase())).isEqualTo(UUID.fromString(lower));
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {
                "   ",
                " 0193a5b0-7c12-7def-89ab-cdef01234567",
                "0193a5b0-7c12-7def-89ab-cdef01234567 ",
                "0193a5b07c127def89abcdef01234567",
                "1-2-3-4-5",
                "not-a-uuid",
                "0193a5b0-7c12-7def-89ab-cdef0123456g"
        })
        void parseStrict_invalidInput_throwsInventoryInvalidInput(String raw) {
            InventoryException ex = catchThrowableOfType(
                    InventoryException.class,
                    () -> UuidBinaryCodec.parseStrict(raw)
            );
            assertThat(ex).isNotNull();
            assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.INVENTORY_INVALID_INPUT);
        }
    }
}
