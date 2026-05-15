package com.rinha.fraud.api.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FraudRequestDeserializationTest {

    private static final String PAYLOAD_WITH_LAST_TX = """
            {
              "id": "test-001",
              "transaction": {
                "amount": 41.12,
                "installments": 2,
                "requested_at": "2026-03-11T18:00:00Z"
              },
              "customer": {
                "avg_amount": 82.24,
                "tx_count_24h": 3,
                "known_merchants": ["MERC-001"]
              },
              "merchant": {
                "id": "MERC-001",
                "mcc": "5912",
                "avg_amount": 60.0
              },
              "terminal": {
                "is_online": false,
                "card_present": true,
                "km_from_home": 29.2
              },
              "last_transaction": {
                "timestamp": "2026-03-11T17:30:00Z",
                "km_from_current": 1.5
              }
            }
            """;

    private static final String PAYLOAD_NULL_LAST_TX = """
            {
              "id": "test-002",
              "transaction": {
                "amount": 100.0,
                "installments": 1,
                "requested_at": "2026-03-11T12:00:00Z"
              },
              "customer": {
                "avg_amount": 100.0,
                "tx_count_24h": 1,
                "known_merchants": []
              },
              "merchant": {
                "id": "MERC-002",
                "mcc": "5411",
                "avg_amount": 100.0
              },
              "terminal": {
                "is_online": true,
                "card_present": false,
                "km_from_home": 0.0
              },
              "last_transaction": null
            }
            """;

    @Test
    void deserializesPayloadWithLastTransaction() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        FraudRequest req = mapper.readValue(PAYLOAD_WITH_LAST_TX, FraudRequest.class);

        assertEquals("test-001", req.id());
        assertEquals(41.12f, req.transaction().amount(), 0.001f);
        assertEquals(2, req.transaction().installments());
        assertEquals("2026-03-11T18:00:00Z", req.transaction().requestedAt());
        assertEquals(82.24f, req.customer().avgAmount(), 0.001f);
        assertEquals(3, req.customer().txCount24h());
        assertEquals(1, req.customer().knownMerchants().size());
        assertEquals("MERC-001", req.merchant().id());
        assertEquals("5912", req.merchant().mcc());
        assertFalse(req.terminal().isOnline());
        assertTrue(req.terminal().cardPresent());
        assertEquals(29.2f, req.terminal().kmFromHome(), 0.001f);
        assertNotNull(req.lastTransaction());
        assertEquals("2026-03-11T17:30:00Z", req.lastTransaction().timestamp());
        assertEquals(1.5f, req.lastTransaction().kmFromCurrent(), 0.001f);
    }

    @Test
    void deserializesPayloadWithNullLastTransaction() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        FraudRequest req = mapper.readValue(PAYLOAD_NULL_LAST_TX, FraudRequest.class);

        assertEquals("test-002", req.id());
        assertNull(req.lastTransaction());
        assertTrue(req.customer().knownMerchants().isEmpty());
    }
}
