package com.pgconnect.payment.core;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ElectricityProrationTest {
    private final YearMonth month = YearMonth.of(2026, 2);
    private final UUID a = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private final UUID b = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private final UUID bedA = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private final UUID bedB = UUID.fromString("10000000-0000-0000-0000-000000000002");
    private ElectricityProration.Occupancy stay(UUID user, UUID bed, int from, int through) {
        return new ElectricityProration.Occupancy(UUID.randomUUID(), user, bed,
                LocalDate.of(2026, 2, from), LocalDate.of(2026, 2, through));
    }

    @Test
    void splitsDailyOccupancyAndDistributesVacantDays() {
        var shares = ElectricityProration.suggest(month, 20000,
                List.of(stay(a, bedA, 1, 10), stay(b, bedB, 6, 10)));
        assertEquals(15000L, shares.get(a));
        assertEquals(5000L, shares.get(b));
    }

    @Test
    void roundsToPaiseWithoutLosingMoney() {
        var shares = ElectricityProration.suggest(month, 101,
                List.of(stay(b, bedB, 1, 28), stay(a, bedA, 1, 28)));
        assertEquals(51L, shares.get(a));
        assertEquals(50L, shares.get(b));
    }

    @Test
    void rejectsOverlappingResidentsInSameBed() {
        assertThrows(IllegalArgumentException.class, () -> ElectricityProration.suggest(month, 100,
                List.of(stay(a, bedA, 1, 10), stay(b, bedA, 10, 20))));
    }

    @Test
    void rejectsDatesOutsideMonth() {
        var invalid = new ElectricityProration.Occupancy(UUID.randomUUID(), a, bedA,
                LocalDate.of(2026, 1, 31), LocalDate.of(2026, 2, 1));
        assertThrows(IllegalArgumentException.class, () -> ElectricityProration.suggest(month, 100, List.of(invalid)));
    }

    @Test
    void combinesSeparateStaysForTheSameResident() {
        var shares = ElectricityProration.suggest(month, 2800,
                List.of(stay(a, bedA, 1, 7), stay(a, bedB, 8, 14), stay(b, bedA, 15, 28)));
        assertEquals(1400L, shares.get(a));
        assertEquals(1400L, shares.get(b));
    }

    @Test
    void rejectsOneResidentOccupyingTwoBedsAtOnce() {
        assertThrows(IllegalArgumentException.class, () -> ElectricityProration.suggest(month, 100,
                List.of(stay(a, bedA, 1, 10), stay(a, bedB, 10, 20))));
    }
}
