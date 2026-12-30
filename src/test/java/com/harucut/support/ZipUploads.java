package com.harucut.support;

import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.service.S3MultipartOutputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

// 묶음(ZIP) 업로드 시험 — S3 multipart 를 가짜 클라이언트로 받아 진짜 S3MultipartOutputStream 을 돌린다
public final class ZipUploads {

    private ZipUploads() {
    }

    /**
     * 저장소 목의 openMultipartUpload 가 진짜 multipart 스트림(파트 1KB)을 열게 하고, 올라온 파트 바이트를 uploaded 에 모은다.
     * 돌려주는 S3 목으로 완료·취소 호출을 확인한다
     */
    public static S3Client collectParts(FileStorageService fileStorageService, ByteArrayOutputStream uploaded) {
        S3Client s3Client = mock(S3Client.class);
        given(s3Client.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
                .willReturn(CreateMultipartUploadResponse.builder().uploadId("up").build());
        given(s3Client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).willAnswer(invocation -> {
            uploaded.write(((RequestBody) invocation.getArgument(1)).contentStreamProvider().newStream().readAllBytes());
            return UploadPartResponse.builder().eTag("e").build();
        });
        given(fileStorageService.openMultipartUpload(anyString(), anyString()))
                .willAnswer(invocation -> new S3MultipartOutputStream(s3Client, "bucket", invocation.getArgument(0), "application/zip", 1024));
        return s3Client;
    }

    /** ZIP 의 항목 이름 → 내용(문자열), 담긴 순서대로 */
    public static Map<String, String> unzip(byte[] zip) throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                entries.put(entry.getName(), new String(in.readAllBytes()));
            }
        }
        return entries;
    }
}
