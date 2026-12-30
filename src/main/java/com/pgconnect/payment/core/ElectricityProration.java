package com.pgconnect.payment.core;

import java.math.BigInteger;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class ElectricityProration {
    record Occupancy(UUID bookingId, UUID residentId, UUID bedId, LocalDate from, LocalDate through) {}

    private ElectricityProration() {}

    static Map<UUID, Long> suggest(YearMonth month, long paise, List<Occupancy> stays) {
        if (month == null || paise <= 0 || stays == null || stays.isEmpty())
            throw new IllegalArgumentException("A month, positive bill and at least one resident are required");
        Map<UUID, UUID> bookingResidents = new HashMap<>();
        for (Occupancy stay : stays) {
            if (stay == null || stay.bookingId() == null || stay.residentId() == null || stay.bedId() == null
                    || stay.from() == null || stay.through() == null
                    || stay.from().isBefore(month.atDay(1)) || stay.through().isAfter(month.atEndOfMonth())
                    || stay.from().isAfter(stay.through())
                    || bookingResidents.putIfAbsent(stay.bookingId(), stay.residentId()) != null)
                throw new IllegalArgumentException("Invalid or duplicate occupancy");
        }
        Map<UUID, BigInteger> weights = new HashMap<>();
        BigInteger scale = BigInteger.ONE;
        List<List<Occupancy>> daily = new ArrayList<>();
        for (LocalDate day = month.atDay(1); !day.isAfter(month.atEndOfMonth()); day = day.plusDays(1)) {
            LocalDate date = day;
            List<Occupancy> present = stays.stream()
                    .filter(s -> !date.isBefore(s.from()) && !date.isAfter(s.through())).toList();
            if (present.stream().map(Occupancy::bedId).distinct().count() != present.size()
                    || present.stream().map(Occupancy::residentId).distinct().count() != present.size())
                throw new IllegalArgumentException("A bed or resident cannot have overlapping occupancy");
            daily.add(present);
            if (!present.isEmpty()) {
                BigInteger count = BigInteger.valueOf(present.size());
                scale = scale.divide(scale.gcd(count)).multiply(count);
            }
        }
        for (List<Occupancy> present : daily) {
            if (present.isEmpty()) continue;
            BigInteger share = scale.divide(BigInteger.valueOf(present.size()));
            for (Occupancy stay : present) weights.merge(stay.residentId(), share, BigInteger::add);
        }
        BigInteger totalWeight = weights.values().stream().reduce(BigInteger.ZERO, BigInteger::add);
        BigInteger totalPaise = BigInteger.valueOf(paise);
        Map<UUID, Long> amounts = new HashMap<>();
        Map<UUID, BigInteger> remainders = new HashMap<>();
        long allocated = 0;
        for (var entry : weights.entrySet()) {
            BigInteger[] result = totalPaise.multiply(entry.getValue()).divideAndRemainder(totalWeight);
            long amount = result[0].longValueExact();
            amounts.put(entry.getKey(), amount);
            remainders.put(entry.getKey(), result[1]);
            allocated = Math.addExact(allocated, amount);
        }
        List<UUID> order = weights.keySet().stream()
                .sorted(Comparator.<UUID, BigInteger>comparing(remainders::get).reversed()
                        .thenComparing(UUID::toString)).toList();
        long remaining = paise - allocated;
        for (int i = 0; i < remaining; i++) amounts.merge(order.get(i), 1L, Long::sum);
        return Map.copyOf(amounts);
    }
}
