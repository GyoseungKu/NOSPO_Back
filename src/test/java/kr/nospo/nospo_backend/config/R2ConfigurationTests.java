package kr.nospo.nospo_backend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import kr.nospo.support.ApiException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

class R2ConfigurationTests {
    @Test
    void storesOnlyCiphertextInTheSharedBucketAndRejectsTamperedOrRelocatedObjects() {
        var client = mock(S3Client.class);
        var beans = new StaticListableBeanFactory();
        beans.addBean("r2Client", client);
        var storage = new R2Configuration().privateImageStorage(beans.getBeanProvider(S3Client.class), "nospo",
                Base64.getEncoder().encodeToString(new byte[32]));
        var object = new AtomicReference<byte[]>();
        String key = "private/wiki/01234567-0123-0123-0123-0123456789ab.bin";
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};
        when(client.putObject(ArgumentMatchers.<Consumer<PutObjectRequest.Builder>>any(),
                ArgumentMatchers.any(RequestBody.class))).thenAnswer(call -> {
                    Consumer<PutObjectRequest.Builder> request = call.getArgument(0);
                    var builder = PutObjectRequest.builder();
                    request.accept(builder);
                    var put = builder.build();
                    assertThat(put.bucket()).isEqualTo("nospo");
                    assertThat(put.key()).isEqualTo(key);
                    assertThat(put.contentType()).isEqualTo("application/octet-stream");
                    assertThat(put.cacheControl()).isEqualTo("private, no-store");
                    RequestBody body = call.getArgument(1);
                    try (var input = body.contentStreamProvider().newStream()) {
                        object.set(input.readAllBytes());
                    }
                    return PutObjectResponse.builder().build();
                });
        when(client.getObject(ArgumentMatchers.<Consumer<GetObjectRequest.Builder>>any())).thenAnswer(call ->
                new ResponseInputStream<>(GetObjectResponse.builder().build(), new ByteArrayInputStream(object.get())));

        storage.put(key, png);
        byte[] first = object.get();
        assertThat(first).hasSize(png.length + PrivateImageCipher.OVERHEAD_BYTES);
        assertThat(Arrays.copyOf(first, png.length)).isNotEqualTo(png);
        assertThat(storage.get(key)).isEqualTo(png);
        storage.put(key, png);
        assertThat(object.get()).isNotEqualTo(first);
        assertThatThrownBy(() -> storage.get(key.replace("/wiki/", "/notices/")))
                .isInstanceOf(ApiException.class).hasMessage("IMAGE_STORAGE_UNAVAILABLE");
        object.get()[object.get().length - 1] ^= 1;
        assertThatThrownBy(() -> storage.get(key))
                .isInstanceOf(ApiException.class).hasMessage("IMAGE_STORAGE_UNAVAILABLE");
    }
}
