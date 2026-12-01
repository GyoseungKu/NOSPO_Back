package kr.nospo.nospo_backend.config;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import kr.nospo.book.application.BookCoverStorage;
import kr.nospo.support.ApiException;
import kr.nospo.support.PrivateImageStorage;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

@Configuration(proxyBeanMethods = false)
class R2Configuration {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final int MAX_PNG_SIZE = 16 * 1024 * 1024 - 1;
    private static final String PNG = "image/png";

    @Bean
    @ConditionalOnProperty(name = "nospo.r2.enabled", havingValue = "true")
    S3Client r2Client(@Value("${nospo.r2.endpoint}") String endpoint,
            @Value("${nospo.r2.region}") String region,
            @Value("${nospo.r2.access-key-id}") String accessKey,
            @Value("${nospo.r2.secret-access-key}") String secretKey) {
        requireValues(endpoint, region, accessKey, secretKey);
        URI origin = httpsOrigin(endpoint);
        if (!origin.getHost().endsWith(".r2.cloudflarestorage.com")) {
            throw new IllegalArgumentException("R2_ENDPOINT must be a Cloudflare R2 S3 endpoint");
        }
        return S3Client.builder()
                .endpointOverride(origin)
                .region(Region.of(region))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(true).chunkedEncodingEnabled(false).build())
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .overrideConfiguration(builder -> builder.apiCallTimeout(Duration.ofSeconds(15))
                        .apiCallAttemptTimeout(Duration.ofSeconds(6)))
                .build();
    }

    @Bean
    BookCoverStorage bookCoverStorage(ObjectProvider<S3Client> clients,
            @Value("${nospo.r2.public-bucket}") String bucket,
            @Value("${nospo.r2.public-base-url}") String publicOrigin) {
        var client = clients.getIfAvailable();
        if (client == null) return (book, png) -> { throw new ApiException(503, "COVER_STORAGE_UNAVAILABLE"); };
        requireValues(bucket, publicOrigin);
        URI origin = httpsOrigin(publicOrigin);
        var http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build();
        return (book, png) -> {
            String key = "book-covers/" + book + "/" + sha256(png) + ".png";
            URI url = origin.resolve("/" + key);
            try {
                put(client, bucket, key, png, PNG, "public, max-age=31536000, immutable");
                var response = http.send(HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(6))
                        .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() != 200
                        || !response.headers().firstValue("Content-Type").map(PNG::equalsIgnoreCase).orElse(false)) {
                    LoggerFactory.getLogger(R2Configuration.class)
                            .warn("Book cover public URL verification failed with HTTP {}", response.statusCode());
                    throw new ApiException(503, "COVER_STORAGE_UNAVAILABLE");
                }
                return url.toASCIIString();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw unavailable("COVER_STORAGE_UNAVAILABLE", failure);
            } catch (SdkException | IOException failure) {
                throw unavailable("COVER_STORAGE_UNAVAILABLE", failure);
            }
        };
    }

    @Bean
    PrivateImageStorage privateImageStorage(ObjectProvider<S3Client> clients,
            @Value("${nospo.r2.public-bucket}") String bucket,
            @Value("${nospo.r2.private-image-key}") String encryptionKey) {
        var client = clients.getIfAvailable();
        return new R2PrivateImages(client, bucket, client == null ? null : new PrivateImageCipher(encryptionKey));
    }

    private record R2PrivateImages(S3Client client, String bucket, PrivateImageCipher cipher) implements PrivateImageStorage {
        @Override
        public boolean enabled() {
            return client != null;
        }

        @Override
        public void put(String key, byte[] png) {
            try {
                var active = requiredClient();
                R2Configuration.put(active, bucket, key, cipher.encrypt(key, png),
                        "application/octet-stream", "private, no-store");
            } catch (SdkException | GeneralSecurityException failure) {
                throw unavailable("IMAGE_STORAGE_UNAVAILABLE", failure);
            }
        }

        @Override
        public byte[] get(String key) {
            try (var response = requiredClient().getObject(request -> request.bucket(bucket).key(key))) {
                int maxBytes = MAX_PNG_SIZE + PrivateImageCipher.OVERHEAD_BYTES;
                byte[] stored = response.readNBytes(maxBytes + 1);
                if (stored.length > maxBytes) throw new IOException("Invalid stored image length");
                return cipher.decrypt(key, stored);
            } catch (SdkException | IOException | GeneralSecurityException failure) {
                throw unavailable("IMAGE_STORAGE_UNAVAILABLE", failure);
            }
        }

        @Override
        public void delete(String key) {
            try {
                requiredClient().deleteObject(request -> request.bucket(bucket).key(key));
            } catch (SdkException failure) {
                throw unavailable("IMAGE_STORAGE_UNAVAILABLE", failure);
            }
        }

        private S3Client requiredClient() {
            if (client == null) throw new ApiException(503, "IMAGE_STORAGE_UNAVAILABLE");
            return client;
        }
    }

    private static void put(S3Client client, String bucket, String key, byte[] bytes, String mediaType, String cacheControl) {
        client.putObject(request -> request.bucket(bucket).key(key).contentType(mediaType).cacheControl(cacheControl),
                RequestBody.fromBytes(bytes));
    }

    private static ApiException unavailable(String code, Exception failure) {
        LoggerFactory.getLogger(R2Configuration.class).warn("R2 operation failed: {} ({})",
                code, failure.getClass().getSimpleName());
        return new ApiException(503, code);
    }

    private static URI httpsOrigin(String value) {
        URI uri = URI.create(value);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !List.of("", "/").contains(uri.getRawPath())) {
            throw new IllegalArgumentException("R2 endpoints must be HTTPS origins");
        }
        return uri;
    }

    private static void requireValues(String... values) {
        if (List.of(values).stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("R2_ENABLED requires the complete R2 configuration");
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
