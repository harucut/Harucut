package com.harucut.storage.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

@DisplayName("S3MultipartOutputStream")
class S3MultipartOutputStreamTest {

    private S3Client s3Client;
    private final List<byte[]> parts = new ArrayList<>();

    @BeforeEach
    void setUp() {
        s3Client = mock(S3Client.class);
        given(s3Client.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
                .willReturn(CreateMultipartUploadResponse.builder().uploadId("up-1").build());
        given(s3Client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).willAnswer(invocation -> {
            RequestBody body = invocation.getArgument(1);
            parts.add(body.contentStreamProvider().newStream().readAllBytes());
            return UploadPartResponse.builder().eTag("etag-" + parts.size()).checksumCRC32("crc-" + parts.size()).build();
        });
    }

    @Test
    @DisplayName("파트 크기마다 올리고 마지막 남은 것까지 올린 뒤 순서대로 완료한다")
    void uploadsPartsInOrder() throws IOException {
        S3MultipartOutputStream out = new S3MultipartOutputStream(s3Client, "bucket", "k.zip", "application/zip", 8);
        out.write("0123456789ABCDEFGHIJ".getBytes());   // 20바이트 → 8 + 8 + 4
        out.close();

        assertThat(parts).extracting(String::new).containsExactly("01234567", "89ABCDEF", "GHIJ");
        ArgumentCaptor<CompleteMultipartUploadRequest> complete = ArgumentCaptor.forClass(CompleteMultipartUploadRequest.class);
        then(s3Client).should().completeMultipartUpload(complete.capture());
        assertThat(complete.getValue().uploadId()).isEqualTo("up-1");
        assertThat(complete.getValue().multipartUpload().parts()).extracting(p -> p.partNumber() + ":" + p.eTag())
                .containsExactly("1:etag-1", "2:etag-2", "3:etag-3");
    }

    @Test
    @DisplayName("시작·파트·완료가 같은 체크섬을 말한다 — 하나라도 빠지면 S3 가 완료를 거부한다")
    void checksumsAgree() throws IOException {
        S3MultipartOutputStream out = new S3MultipartOutputStream(s3Client, "bucket", "k.zip", "application/zip", 8);
        out.write("0123456789".getBytes());
        out.close();

        ArgumentCaptor<CreateMultipartUploadRequest> create = ArgumentCaptor.forClass(CreateMultipartUploadRequest.class);
        ArgumentCaptor<UploadPartRequest> part = ArgumentCaptor.forClass(UploadPartRequest.class);
        ArgumentCaptor<CompleteMultipartUploadRequest> complete = ArgumentCaptor.forClass(CompleteMultipartUploadRequest.class);
        then(s3Client).should().createMultipartUpload(create.capture());
        then(s3Client).should(times(2)).uploadPart(part.capture(), any(RequestBody.class));
        then(s3Client).should().completeMultipartUpload(complete.capture());
        assertThat(create.getValue().checksumAlgorithm()).isEqualTo(ChecksumAlgorithm.CRC32);
        assertThat(part.getAllValues()).allSatisfy(p -> assertThat(p.checksumAlgorithm()).isEqualTo(ChecksumAlgorithm.CRC32));
        assertThat(complete.getValue().multipartUpload().parts()).extracting(CompletedPart::checksumCRC32).containsExactly("crc-1", "crc-2");
    }

    @Test
    @DisplayName("버퍼가 반쯤 찬 뒤 큰 배열을 써도 남은 자리만큼만 채우고 넘긴다 — 파트 경계가 밀리지 않는다")
    void partiallyFilledBufferThenLargeWrite() throws IOException {
        S3MultipartOutputStream out = new S3MultipartOutputStream(s3Client, "bucket", "k.zip", "application/zip", 8);
        out.write("012".getBytes());
        out.write("3456789ABCDEFGHIJ".getBytes());   // 남은 5칸 → 8 → 4
        out.close();

        assertThat(parts).extracting(String::new).containsExactly("01234567", "89ABCDEF", "GHIJ");
    }

    @Test
    @DisplayName("빈 묶음도 파트 하나로 완료한다, 한 바이트씩 써도 같다")
    void emptyAndSingleBytes() throws IOException {
        new S3MultipartOutputStream(s3Client, "bucket", "empty.zip", "application/zip", 8).close();
        assertThat(parts).hasSize(1);
        assertThat(parts.get(0)).isEmpty();

        parts.clear();
        S3MultipartOutputStream out = new S3MultipartOutputStream(s3Client, "bucket", "b.zip", "application/zip", 4);
        for (int i = 0; i < 9; i++) {
            out.write('a' + i);
        }
        out.close();
        assertThat(parts).extracting(String::new).containsExactly("abcd", "efgh", "i");
    }

    @Test
    @DisplayName("완료가 실패하면 업로드를 취소하고 IOException, abort 뒤 close 는 아무것도 하지 않는다")
    void abortsOnFailure() throws IOException {
        given(s3Client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class))).willThrow(new RuntimeException("boom"));
        S3MultipartOutputStream out = new S3MultipartOutputStream(s3Client, "bucket", "k.zip", "application/zip", 8);
        out.write(new byte[3]);

        assertThatThrownBy(out::close).isInstanceOf(IOException.class);
        then(s3Client).should().abortMultipartUpload(any(AbortMultipartUploadRequest.class));

        S3MultipartOutputStream aborted = new S3MultipartOutputStream(s3Client, "bucket", "k2.zip", "application/zip", 8);
        aborted.abort();
        aborted.close();
        assertThatThrownBy(() -> aborted.write(1)).isInstanceOf(IOException.class);
        then(s3Client).should(never()).completeMultipartUpload(ArgumentMatchers.<CompleteMultipartUploadRequest>argThat(
                r -> r != null && "k2.zip".equals(r.key())));
    }

    @Test
    @DisplayName("파트 크기의 정확한 배수로 끝나면 빈 꼬리 파트를 올리지 않는다 — write(byte[])·write(int) 둘 다")
    void exactMultipleHasNoEmptyTail() throws IOException {
        S3MultipartOutputStream out = new S3MultipartOutputStream(s3Client, "bucket", "k.zip", "application/zip", 8);
        out.write("0123456789ABCDEF".getBytes());
        out.close();
        assertThat(parts).extracting(String::new).containsExactly("01234567", "89ABCDEF");

        parts.clear();
        S3MultipartOutputStream single = new S3MultipartOutputStream(s3Client, "bucket", "s.zip", "application/zip", 2);
        single.write('a');
        single.write('b');
        single.close();
        assertThat(parts).extracting(String::new).containsExactly("ab");
    }

    @Test
    @DisplayName("버킷·key·Content-Type 으로 업로드를 열고, 파트마다 같은 업로드 id·1부터 오르는 번호를 싣는다 — 배열의 일부만 쓰는 write 도 그 구간만")
    void requestsCarryUploadIdentity() throws IOException {
        S3MultipartOutputStream out = new S3MultipartOutputStream(s3Client, "bucket", "k.zip", "application/zip", 4);
        out.write("__ABCDEF__".getBytes(), 2, 6);
        out.close();

        ArgumentCaptor<CreateMultipartUploadRequest> create = ArgumentCaptor.forClass(CreateMultipartUploadRequest.class);
        then(s3Client).should().createMultipartUpload(create.capture());
        assertThat(create.getValue().bucket()).isEqualTo("bucket");
        assertThat(create.getValue().key()).isEqualTo("k.zip");
        assertThat(create.getValue().contentType()).isEqualTo("application/zip");
        ArgumentCaptor<UploadPartRequest> part = ArgumentCaptor.forClass(UploadPartRequest.class);
        then(s3Client).should(org.mockito.Mockito.times(2)).uploadPart(part.capture(), any(RequestBody.class));
        assertThat(part.getAllValues()).extracting(p -> p.bucket() + "/" + p.key() + "#" + p.uploadId() + ":" + p.partNumber())
                .containsExactly("bucket/k.zip#up-1:1", "bucket/k.zip#up-1:2");
        assertThat(parts).extracting(String::new).containsExactly("ABCD", "EF");
    }

    @Test
    @DisplayName("닫은 뒤에는 쓸 수 없고, 다시 닫아도 완료는 한 번, 취소를 두 번 불러도 한 번이다")
    void closeAndAbortAreIdempotent() throws IOException {
        S3MultipartOutputStream out = new S3MultipartOutputStream(s3Client, "bucket", "k.zip", "application/zip", 8);
        out.write(1);
        out.close();
        out.close();
        assertThatThrownBy(() -> out.write(new byte[]{1}, 0, 1)).isInstanceOf(IOException.class).hasMessageContaining("k.zip");
        then(s3Client).should().completeMultipartUpload(any(CompleteMultipartUploadRequest.class));

        S3MultipartOutputStream aborted = new S3MultipartOutputStream(s3Client, "bucket", "a.zip", "application/zip", 8);
        aborted.abort();
        aborted.abort();
        ArgumentCaptor<AbortMultipartUploadRequest> abort = ArgumentCaptor.forClass(AbortMultipartUploadRequest.class);
        then(s3Client).should().abortMultipartUpload(abort.capture());
        assertThat(abort.getValue().bucket() + "/" + abort.getValue().key() + "#" + abort.getValue().uploadId())
                .isEqualTo("bucket/a.zip#up-1");
    }

    @Test
    @DisplayName("파트 업로드가 실패한 채 닫으면 업로드를 취소하고 원인을 실은 IOException 이다 — 미완 파트를 버킷에 남기지 않는다")
    void partFailureOnCloseAborts() {
        S3Client failing = mock(S3Client.class);
        given(failing.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
                .willReturn(CreateMultipartUploadResponse.builder().uploadId("up-2").build());
        RuntimeException cause = new RuntimeException("SlowDown");
        given(failing.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).willThrow(cause);
        S3MultipartOutputStream out = new S3MultipartOutputStream(failing, "bucket", "k.zip", "application/zip", 8);

        assertThatThrownBy(() -> {
            out.write(1);
            out.close();
        }).isInstanceOf(IOException.class).hasMessage("multipart 완료 실패: k.zip").hasCause(cause);
        then(failing).should().abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        then(failing).should(never()).completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
    }
}
