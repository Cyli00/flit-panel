package com.admin.common.utils;

import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

@Component
public class AdminSocketTickets {
    public static final String PROTOCOL = "flit.monitor.v1";
    private static final int CAPACITY = 1024;
    private static final long LIFETIME = Duration.ofSeconds(15).toNanos();
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Ticket> pending = new LinkedHashMap<>();

    public synchronized String issue(String token, String origin) {
        long now = System.nanoTime();
        var tickets = pending.values().iterator();
        while (tickets.hasNext() && tickets.next().expired(now)) {
            tickets.remove();
        }
        if (pending.size() >= CAPACITY) {
            return null;
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String value = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        pending.put(value, new Ticket(token, origin, now));
        return value;
    }

    public synchronized String redeem(String value, String origin) {
        Ticket ticket = pending.remove(value);
        if (ticket == null || ticket.expired(System.nanoTime()) || !Objects.equals(ticket.origin(), origin)) {
            return null;
        }
        return ticket.token();
    }

    private record Ticket(String token, String origin, long issuedAt) {
        boolean expired(long now) {
            return now - issuedAt >= LIFETIME;
        }
    }
}
