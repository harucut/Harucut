package com.harucut.support;

import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.dto.StoredObject;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

// 업로드 검증을 통과하는 진짜 이미지 바이트
public final class Images {

    private Images() {
    }

    /** 64×64 PNG */
    public static byte[] png() {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB), "png", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** S3 목: 어떤 key 를 물어도 이 PNG 가 저장돼 있다(head 는 크기·image/png, downloadBytes 는 바이트) */
    public static void stubStored(FileStorageService fileStorageService, byte[] png) {
        given(fileStorageService.head(anyString())).willReturn(Optional.of(new StoredObject(png.length, "image/png")));
        given(fileStorageService.downloadBytes(anyString())).willReturn(png);
    }
}
