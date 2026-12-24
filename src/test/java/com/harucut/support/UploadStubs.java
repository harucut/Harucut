package com.harucut.support;

import com.harucut.storage.dto.PresignedPut;
import com.harucut.storage.service.FileStorageService;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

// 참가자 업로드 흐름(업로드 허가 → 완료 확인 → 합성 → 결과 URL)이 끝까지 가게 하는 S3 목
public final class UploadStubs {

    private UploadStubs() {
    }

    /**
     * 업로드 허가는 https://s3/put(10분), 조회 URL 은 https://s3/get(TTL 을 주는 판은 https://s3/get-short),
     * 어떤 key 든 이 PNG 가 저장돼 있다({@link Images#stubStored})
     */
    public static void participantUploads(FileStorageService fileStorageService, byte[] png) {
        given(fileStorageService.presignPut(anyString(), anyString(), anyLong(), any(), anyBoolean()))
                .willReturn(new PresignedPut("https://s3/put", Map.of(), Instant.now().plusSeconds(600)));
        given(fileStorageService.generatePresignedGetUrl(anyString())).willReturn("https://s3/get");
        given(fileStorageService.generatePresignedGetUrl(anyString(), any())).willReturn("https://s3/get-short");
        given(fileStorageService.shortGetUrl(anyString())).willReturn("https://s3/get-short");
        given(fileStorageService.shortTtl()).willReturn(Duration.ofMinutes(5));
        Images.stubStored(fileStorageService, png);
    }
}
