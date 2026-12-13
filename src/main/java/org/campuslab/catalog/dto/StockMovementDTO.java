package org.campuslab.catalog.dto;

import java.time.LocalDateTime;

import org.campuslab.catalog.entity.MovementType;

/** Un movimiento del historial de stock de un recurso. */
public record StockMovementDTO(
        Long id,
        MovementType movementType,
        Integer quantity,
        Long referenceBookingId,
        LocalDateTime occurredAt,
        String note,
        String performedBy
) {}
