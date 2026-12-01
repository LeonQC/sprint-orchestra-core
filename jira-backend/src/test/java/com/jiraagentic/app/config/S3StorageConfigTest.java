package com.jiraagentic.app.config;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class S3StorageConfigTest {

    private final S3StorageConfig config = new S3StorageConfig();

    @Test
    void localDefaultsTalkToMinioWithItsKeys() {
        try (S3Client client = config.s3Client("http://localhost:9000", "us-east-1", "minioadmin", "minioadmin", true)) {
            assertThat(client.serviceClientConfiguration().endpointOverride()).contains(URI.create("http://localhost:9000"));
            assertThat(client.serviceClientConfiguration().credentialsProvider()).isInstanceOf(StaticCredentialsProvider.class);
        }
    }

    @Test
    void blankEndpointAndKeysUseRealS3AndThePodsRole() {
        try (S3Client client = config.s3Client("", "us-east-1", "", "", false)) {
            assertThat(client.serviceClientConfiguration().endpointOverride()).isEmpty();
            assertThat(client.serviceClientConfiguration().credentialsProvider()).isInstanceOf(DefaultCredentialsProvider.class);
        }
    }

    // The AWS SDK loads this class by name when a pod uses IRSA. Without the sts module it fails only
    // at runtime on EKS ("the 'sts' service module must be on the class path"), so check it here.
    @Test
    void irsaCredentialsSupportIsOnTheClasspath() {
        assertThatCode(() -> Class.forName("software.amazon.awssdk.services.sts.internal.StsWebIdentityCredentialsProviderFactory"))
                .doesNotThrowAnyException();
    }
}
