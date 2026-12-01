package com.jiraagentic.app.kafka;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class KafkaRequestIdHeaderTest {

    @Test
    void copiesTheSavedRequestIdIntoTheMessage() {
        ProducerRecord<String, Object> record = new ProducerRecord<>("topic", "ATC-1", "payload");

        KafkaRequestIdHeader.addTo(record, "a1b2c3d4e5f6");

        Header header = record.headers().lastHeader(KafkaRequestIdHeader.NAME);
        assertThat(new String(header.value(), StandardCharsets.UTF_8)).isEqualTo("a1b2c3d4e5f6");
    }

    @Test
    void addsNothingForAChangeMadeOutsideARequest() {
        ProducerRecord<String, Object> record = new ProducerRecord<>("topic", "ATC-1", "payload");

        KafkaRequestIdHeader.addTo(record, null);

        assertThat(record.headers().lastHeader(KafkaRequestIdHeader.NAME)).isNull();
    }
}
