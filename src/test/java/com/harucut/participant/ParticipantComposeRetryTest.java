package com.harucut.participant;

import com.harucut.participant.controller.ParticipantController;
import com.harucut.participant.dto.ParticipantDtos;
import com.harucut.participant.security.ParticipantPrincipal;
import com.harucut.participant.service.ParticipantComposeService;
import com.harucut.participant.service.ParticipantService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import com.harucut.asset.dto.AssetResponse;
import com.harucut.asset.exception.AssetErrorCode;
import com.harucut.asset.service.AssetService;
import com.harucut.participant.service.ParticipantUploadService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;

@ExtendWith(MockitoExtension.class)
class ParticipantComposeRetryTest {

    @Mock private ParticipantService participantService;
    @Mock private ParticipantUploadService uploadService;
    @Mock private ParticipantComposeService composeService;
    @InjectMocks private ParticipantController controller;

    @Test
    @DisplayName("예약 교착은 전체 접수를 다시 한다(R5 L454, O40) — 시도마다 새 트랜잭션")
    void retriesDeadlock() {
        ParticipantDtos.ComposeAccepted accepted = mock(ParticipantDtos.ComposeAccepted.class);
        given(composeService.submit(any(), any(), any()))
                .willThrow(new CannotAcquireLockException("deadlock"))
                .willThrow(new CannotAcquireLockException("deadlock"))
                .willReturn(accepted);

        assertThat(controller.compose(mock(ParticipantPrincipal.class), "e", mock(ParticipantDtos.ComposeRequest.class)).data())
                .isSameAs(accepted);
        then(composeService).should(times(3)).submit(any(), any(), any());
    }

    @Test
    @DisplayName("세 번 다 교착이면 그대로 올린다 — 끝없이 돌지 않는다")
    void givesUpAfterThree() {
        given(composeService.submit(any(), any(), any())).willThrow(new CannotAcquireLockException("deadlock"));

        assertThatThrownBy(() -> controller.compose(mock(ParticipantPrincipal.class), "e", mock(ParticipantDtos.ComposeRequest.class)))
                .isInstanceOf(CannotAcquireLockException.class);
        then(composeService).should(times(3)).submit(any(), any(), any());
    }

    @Test
    @DisplayName("같은 키의 요청이 정확히 동시에 와서 유니크에 졌으면 새 트랜잭션에서 승자의 작업을 돌려준다 — 접수를 다시 하지 않는다")
    void replaysWinnerAfterKeyCollision() {
        ParticipantDtos.ComposeAccepted winner = mock(ParticipantDtos.ComposeAccepted.class);
        ParticipantPrincipal principal = mock(ParticipantPrincipal.class);
        ParticipantDtos.ComposeRequest request = mock(ParticipantDtos.ComposeRequest.class);
        given(composeService.submit(any(), any(), any())).willThrow(new DataIntegrityViolationException("uk_compose_job_scope_idempotency"));
        given(composeService.replayAfterConflict(principal, "e", request)).willReturn(winner);

        assertThat(controller.compose(principal, "e", request).data()).isSameAs(winner);
        then(composeService).should(times(1)).submit(any(), any(), any());
    }

    @Test
    @DisplayName("유니크에 졌는데 같은 키의 승자가 없으면(다른 제약 위반) 원래 예외를 그대로 올린다")
    void rethrowsWhenNoWinner() {
        DataIntegrityViolationException violation = new DataIntegrityViolationException("다른 제약");
        given(composeService.submit(any(), any(), any())).willThrow(violation);
        given(composeService.replayAfterConflict(any(), any(), any())).willReturn(null);

        assertThatThrownBy(() -> controller.compose(mock(ParticipantPrincipal.class), "e", mock(ParticipantDtos.ComposeRequest.class)))
                .isSameAs(violation);
        then(composeService).should(times(1)).submit(any(), any(), any());
    }

    @Test
    @DisplayName("업로드 완료 확인: 검증에 걸리면 그 코드의 HTTP 상태와 봉투(code·data=자산)로 답하고, 통과하면 200")
    void completeUploadRejection() {
        ParticipantPrincipal principal = mock(ParticipantPrincipal.class);
        AssetResponse asset = mock(AssetResponse.class);
        given(uploadService.complete(principal, "a1")).willReturn(new AssetService.CompleteResult(asset, AssetErrorCode.SIZE_MISMATCH));
        given(uploadService.complete(principal, "a2")).willReturn(new AssetService.CompleteResult(asset, null));

        var rejected = controller.complete(principal, "a1");
        assertThat(rejected.getStatusCode()).isEqualTo(AssetErrorCode.SIZE_MISMATCH.getHttpStatus());
        assertThat(rejected.getBody().code()).isEqualTo(AssetErrorCode.SIZE_MISMATCH.getCode());
        assertThat(rejected.getBody().data()).isSameAs(asset);

        var verified = controller.complete(principal, "a2");
        assertThat(verified.getStatusCode().value()).isEqualTo(200);
        assertThat(verified.getBody().data()).isSameAs(asset);
    }
}
