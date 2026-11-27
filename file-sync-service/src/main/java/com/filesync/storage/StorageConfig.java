package com.filesync.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;

/**
 * S3 wiring. On AWS the instance role supplies credentials. For local development an
 * S3-compatible server (MinIO) can be used by setting {@code app.storage.s3.endpoint}
 * and static credentials; {@code public-endpoint} is the address browsers use to reach it.
 */
@Configuration
public class StorageConfig {

    @Bean
    @ConditionalOnMissingBean(AwsCredentialsProvider.class)
    AwsCredentialsProvider awsCredentialsProvider(
            @Value("${app.storage.s3.access-key:}") String accessKey,
            @Value("${app.storage.s3.secret-key:}") String secretKey) {
        if (!accessKey.isBlank() && !secretKey.isBlank()) {
            return StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey));
        }
        return DefaultCredentialsProvider.create();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    S3Client s3Client(AwsCredentialsProvider credentials,
                      @Value("${app.aws.region:us-east-1}") String region,
                      @Value("${app.storage.s3.endpoint:}") String endpoint) {
        var b = S3Client.builder().region(Region.of(region)).credentialsProvider(credentials);
        if (!endpoint.isBlank()) {
            b.endpointOverride(URI.create(endpoint))
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build());
        }
        return b.build();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    S3Presigner s3Presigner(AwsCredentialsProvider credentials,
                            @Value("${app.aws.region:us-east-1}") String region,
                            @Value("${app.storage.s3.endpoint:}") String endpoint,
                            @Value("${app.storage.s3.public-endpoint:}") String publicEndpoint) {
        var b = S3Presigner.builder().region(Region.of(region)).credentialsProvider(credentials);
        String url = !publicEndpoint.isBlank() ? publicEndpoint : endpoint;
        if (!url.isBlank()) {
            b.endpointOverride(URI.create(url))
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build());
        }
        return b.build();
    }

    @Bean
    @ConditionalOnMissingBean(ChunkObjectStore.class)
    ChunkObjectStore chunkObjectStore(S3Client s3, S3Presigner presigner,
                                      @Value("${app.aws.s3.bucket:filesync-chunks}") String bucket) {
        return new S3ChunkObjectStore(s3, presigner, bucket);
    }
}
