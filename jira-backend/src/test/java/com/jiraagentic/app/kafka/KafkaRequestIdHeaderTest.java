package com.jiraagentic.app.kafka;

import com.jiraagentic.app.logging.RequestIdFilter;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class KafkaRequestIdHeaderTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void copiesTheCurrentRequestIdIntoTheMessage() {
        MDC.put(RequestIdFilter.MDC_KEY, "a1b2c3d4e5f6");
        ProducerRecord<String, Object> record = new ProducerRecord<>("topic", "ATC-1", "payload");

        KafkaRequestIdHeader.addTo(record);

        Header header = record.headers().lastHeader(KafkaRequestIdHeader.NAME);
        assertThat(new String(header.value(), StandardCharsets.UTF_8)).isEqualTo("a1b2c3d4e5f6");
    }

    @Test
    void addsNothingOutsideARequest() {
        ProducerRecord<String, Object> record = new ProducerRecord<>("topic", "ATC-1", "payload");

        KafkaRequestIdHeader.addTo(record);

        assertThat(record.headers().lastHeader(KafkaRequestIdHeader.NAME)).isNull();
    }
}
