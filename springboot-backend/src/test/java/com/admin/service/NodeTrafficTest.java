package com.admin.service;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NodeTrafficTest {
    @ParameterizedTest
    @CsvSource({
        "2028-02-01T00:00:00Z,31,2028-02-28T16:00:00Z",
        "2027-02-01T00:00:00Z,31,2027-02-27T16:00:00Z",
        "2027-02-27T16:00:00Z,31,2027-03-30T16:00:00Z",
        "2027-12-31T15:59:59Z,1,2027-12-31T16:00:00Z",
        "2027-12-31T16:00:00Z,1,2028-01-31T16:00:00Z"
    })
    void upcomingReset(Instant now, int day, Instant next) {
        assertEquals(next, Instant.ofEpochMilli(NodeTraffic.nextReset(now.toEpochMilli(), day)));
    }
}
