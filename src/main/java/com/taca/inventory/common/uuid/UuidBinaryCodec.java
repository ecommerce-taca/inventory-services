package com.taca.inventory.common.uuid;

import com.taca.inventory.common.error.ErrorCode;
import com.taca.inventory.common.error.InventoryException;
import java.nio.ByteBuffer;
import java.util.UUID;
import java.util.regex.Pattern;

public final class UuidBinaryCodec {

    private static final int UUID_BYTE_LENGTH = 16;
    private static final int UUID_STRING_LENGTH = 36;
    private static final Pattern STRICT_UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
    );

    private UuidBinaryCodec() {
    }

    public static byte[] toBytes(UUID uuid) {
        if (uuid == null) {
            throw new IllegalArgumentException("uuid must not be null");
        }
        return ByteBuffer.allocate(UUID_BYTE_LENGTH)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    public static UUID fromBytes(byte[] bytes) {
        if (bytes == null || bytes.length != UUID_BYTE_LENGTH) {
            throw new IllegalArgumentException("UUID byte array must be exactly 16 bytes");
        }
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    public static UUID parseStrict(String raw) {
        if (raw == null
                || raw.length() != UUID_STRING_LENGTH
                || !STRICT_UUID_PATTERN.matcher(raw).matches()) {
            throw new InventoryException(ErrorCode.INVENTORY_INVALID_INPUT, "Invalid UUID format");
        }
        return UUID.fromString(raw);
    }
}
