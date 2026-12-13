package org.campuslab.catalog.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record StockUpdateDTO(
        @NotNull Integer delta,
        Long referenceBookingId,
        @Size(max = 255, message = "La nota admite hasta 255 caracteres") String note,
        /* Unidades nuevas: lo agregado se suma también al total. */
        Boolean increaseTotal,
        /* Baja definitiva: las unidades retiradas se descuentan también del total. */
        Boolean decreaseTotal
) {
    public StockUpdateDTO(Integer delta, Long referenceBookingId, String note) {
        this(delta, referenceBookingId, note, null, null);
    }
}
