package com.bayer.ai.aidashboard.adaptive;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TemporalContractExtractorTest {

    private final TemporalContractExtractor extractor = new TemporalContractExtractor();

    @Test
    void separatesLookbackWindowsFromTimeBuckets() {
        TemporalContract contract = extractor.extract(
                "Build a risk scorecard with items under 90 days and 30-day velocity per site"
        );

        assertFalse(contract.requiresTimeBucketing());
        assertTrue(contract.buckets().isEmpty());
        assertTrue(contract.hasLookbackWindow());
        assertEquals(2, contract.windows().size());
        assertEquals(new TemporalContract.WindowFilter("UNDER", 90, "DAYS"), contract.windows().get(0));
        assertEquals(new TemporalContract.WindowFilter("DAY", 30, "DAYS").amount(), contract.windows().get(1).amount());
    }

    @Test
    void detectsExplicitBucketGranularities() {
        TemporalContract contract = extractor.extract("Show monthly revenue trend by quarter");

        assertTrue(contract.requiresTimeBucketing());
        assertEquals(List.of("MONTH", "QUARTER"), contract.buckets());
        assertFalse(contract.hasLookbackWindow());
    }
}