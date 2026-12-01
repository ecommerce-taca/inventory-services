package com.taca.inventory.movement;

public enum MovementReason {
    INITIALIZE,
    RESERVE,
    COMMIT,
    RELEASE,
    RELEASE_COMMITTED,
    EXPIRE,
    ADJUSTMENT,
    RETURN,
    DAMAGE
}
