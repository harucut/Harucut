package com.harucut.participant.service;

import com.harucut.asset.service.AssetService;
import com.harucut.participant.security.ParticipantPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 촬영 입력의 업로드 완료 확인. 일부러 트랜잭션을 열지 않는다 — 판정이 S3 를 읽고(HEAD·내려받기) 디코드까지 하므로,
 * 감싸면 그동안 DB 커넥션을 쥔다. S3 가 멈추면 참가자 몇 명으로 커넥션 풀이 비어 서버 전체가 멈춘다.
 * 관문과 판정 기록은 각자 짧은 트랜잭션이다.
 */
@Service
@RequiredArgsConstructor
public class ParticipantUploadService {

    private final ParticipantService participantService;
    private final AssetService assetService;

    public AssetService.CompleteResult complete(ParticipantPrincipal principal, String assetPublicId) {
        participantService.requireUploadable(principal);
        return assetService.completeCaptureInput(principal.participantId(), assetPublicId, participantService::runActive);
    }
}
