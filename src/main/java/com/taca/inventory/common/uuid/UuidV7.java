package com.taca.inventory.common.uuid;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

public final class UuidV7 {

    private static final long MAX_EPOCH_MS = 0xFFFF_FFFF_FFFFL;
    private static final long VERSION_7_BITS = 0x7000L;
    private static final long VARIANT_RFC9562_BITS = 0x8000_0000_0000_0000L;
    private static final long RAND_B_MASK = 0x3FFF_FFFF_FFFF_FFFFL;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private UuidV7() {
    }

    public static UUID generate() {
        return generate(Instant.now());
    }

    public static UUID generate(Instant timestamp) {
        if (timestamp == null) {
            throw new IllegalArgumentException("timestamp must not be null");
        }

        final long epochMs;
        try {
            epochMs = timestamp.toEpochMilli();
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("timestamp epoch milliseconds out of range", ex);
        }

        if (epochMs < 0L || epochMs > MAX_EPOCH_MS) {
            throw new IllegalArgumentException(
                    "timestamp epoch milliseconds must be between 0 and " + MAX_EPOCH_MS
            );
        }

        byte[] randomBytes = new byte[10];
        SECURE_RANDOM.nextBytes(randomBytes);

        long randA = ((randomBytes[0] & 0x0FL) << 8) | (randomBytes[1] & 0xFFL);
        long msb = (epochMs << 16) | VERSION_7_BITS | randA;

        long randB = 0L;
        for (int i = 2; i < randomBytes.length; i++) {
            randB = (randB << 8) | (randomBytes[i] & 0xFFL);
        }
        long lsb = (randB & RAND_B_MASK) | VARIANT_RFC9562_BITS;

        return new UUID(msb, lsb);
    }
}
