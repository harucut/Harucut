package com.harucut.media.entity;

import com.harucut.support.ComposeFixtures;
import com.harucut.media.compose.ComposeSpec;
import com.harucut.media.enums.ComposeStatus;
import com.harucut.user.entity.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ComposeJob")
class ComposeJobTest {

    private static final List<String> FOUR_KEYS = ComposeFixtures.SOURCE_KEYS;

    @Nested
    @DisplayName("create — 팩토리 불변식")
    class Create {

        @Test
        @DisplayName("생성 직후 상태는 PENDING이다")
        void startsPending() {
            ComposeJob job = job();

            assertThat(job.getStatus()).isEqualTo(ComposeStatus.PENDING);
        }

        @Test
        @DisplayName("소유자가 없으면 거부한다")
        void rejectsNullUser() {
            assertThatThrownBy(() -> ComposeJob.create(null, 1L, "idem-key", FOUR_KEYS, spec()))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("원본이 3장이면 거부한다 — 네컷은 정확히 4장이다")
        void rejectsThreeKeys() {
            assertThatThrownBy(() -> ComposeJob.create(user(), 1L, "idem-key",
                    FOUR_KEYS.subList(0, 3), spec()))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("원본에 빈 key가 섞여 있으면 거부한다")
        void rejectsBlankKey() {
            assertThatThrownBy(() -> ComposeJob.create(user(), 1L, "idem-key",
                    List.of("uploads/a.jpg", " ", "uploads/c.jpg", "uploads/d.jpg"), spec()))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("sourceKeys()가 슬롯 순서 그대로 4개를 돌려준다")
        void sourceKeysInOrder() {
            assertThat(job().sourceKeys()).containsExactlyElementsOf(FOUR_KEYS);
        }
    }

    // 상태 전이 자체는 ComposeJobRepository 의 조건부 UPDATE 다 — ComposeJobRepositoryTest 에서 본다
    @Nested
    @DisplayName("실패 사유 자르기")
    class FailureReason {

        @Test
        @DisplayName("긴 실패 사유는 255자로 잘린다 — 컬럼 길이 초과로 죽지 않는다")
        void longReasonTruncated() {
            assertThat(ComposeJob.truncateFailureReason("x".repeat(300))).hasSize(255);
        }

        @Test
        @DisplayName("짧은 사유와 null 은 그대로다")
        void shortReasonKept() {
            assertThat(ComposeJob.truncateFailureReason("원본을 읽을 수 없다")).isEqualTo("원본을 읽을 수 없다");
            assertThat(ComposeJob.truncateFailureReason(null)).isNull();
        }
    }

    @Nested
    @DisplayName("원본 4장 불변식 — 참가자 작업도 같다")
    class SourceKeys {

        @Test
        @DisplayName("원본 목록이 null 이거나 null key 가 섞이면 거부한다")
        void rejectsNullListAndNullKey() {
            assertThatThrownBy(() -> ComposeJob.create(user(), 1L, "idem-key", null, spec()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("정확히 4개");
            assertThatThrownBy(() -> ComposeJob.create(user(), 1L, "idem-key",
                    Arrays.asList("uploads/a.jpg", null, "uploads/c.jpg", "uploads/d.jpg"), spec()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("정확히 4개");
        }

        @Test
        @DisplayName("5장도 거부한다, 참가자 작업도 3장이면 거부한다")
        void rejectsFiveAndParticipantThree() {
            List<String> five = List.of("uploads/a.jpg", "uploads/b.jpg", "uploads/c.jpg", "uploads/d.jpg", "uploads/e.jpg");
            assertThatThrownBy(() -> ComposeJob.create(user(), 1L, "idem-key", five, spec()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ComposeJob.forParticipant(7L, "uploads/events/1/runs/2/", 1L, "idem-key",
                    FOUR_KEYS.subList(0, 3), spec(), 1L, 2L, 3L, 4L))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("범위·저장 위치 — 저장되는 값이라 모양을 고정한다")
    class Scope {

        @Test
        @DisplayName("개인 작업: 멱등 범위 U:{userId}, 저장 위치는 사용자 폴더")
        void personal() {
            User user = user();
            ReflectionTestUtils.setField(user, "id", 31L);
            ComposeJob job = ComposeJob.create(user, 1L, "idem-key", FOUR_KEYS, spec());

            assertThat(job.getIdempotencyScope()).isEqualTo("U:31");
            assertThat(job.getStorageRoot()).isEqualTo("uploads/users/" + user.getPublicId() + "/");
            assertThat(job.getEventId()).isNull();
        }

        @Test
        @DisplayName("참가자 작업: 소유자 없이 멱등 범위 P:{participantId}, 넘겨받은 저장 위치와 행사 범위를 그대로 든다")
        void participant() {
            ComposeJob job = ComposeJob.forParticipant(7L, "uploads/events/1/runs/2/", 5L, "idem-key",
                    FOUR_KEYS, spec(), 1L, 2L, 3L, 4L);

            assertThat(job.getUser()).isNull();
            assertThat(job.getIdempotencyScope()).isEqualTo("P:7");
            assertThat(job.getStorageRoot()).isEqualTo("uploads/events/1/runs/2/");
            assertThat(List.of(job.getEventId(), job.getParticipantId(), job.getCaptureRunId(),
                    job.getExperienceVersionId(), job.getFrameVersionId(), job.getFrameId()))
                    .containsExactly(1L, 7L, 2L, 3L, 4L, 5L);
            assertThat(job.getStatus()).isEqualTo(ComposeStatus.PENDING);
        }
    }

    @Nested
    @DisplayName("출력 계약")
    class RenderContract {

        @Test
        @DisplayName("접수 때 한 번만 정한다 — 두 번째는 거부하고 처음 값이 남는다")
        void fixedOnce() {
            ComposeJob job = job();
            job.fixRenderContract(1);

            assertThatThrownBy(() -> job.fixRenderContract(2)).isInstanceOf(IllegalStateException.class);
            assertThat(job.getRenderContract()).isEqualTo(1);
        }

        @Test
        @DisplayName("검증한 쌍 계약인가 — 계약이 없거나(도입 전 작업) 1 이면 아니고 2 이상이면 맞다")
        void verifiedPairContract() {
            assertThat(job().verifiedPairContract()).isFalse();
            assertThat(withContract(1).verifiedPairContract()).isFalse();
            assertThat(withContract(2).verifiedPairContract()).isTrue();
            assertThat(withContract(3).verifiedPairContract()).isTrue();
        }

        private ComposeJob withContract(int contract) {
            ComposeJob job = job();
            job.fixRenderContract(contract);
            return job;
        }
    }

    @Nested
    @DisplayName("보관·삭제 판정")
    class Retention {

        private static final LocalDateTime END = LocalDateTime.of(2026, 12, 1, 0, 0);

        @Test
        @DisplayName("보관 약정이 없으면(개인 작업) 끝나지 않는다. 있으면 그 시각부터 끝난 것이다 — 경계 포함")
        void retentionEndedAt() {
            ComposeJob job = job();
            assertThat(job.retentionEndedAt(END.plusYears(10))).isFalse();

            job.fixRetention(END);
            assertThat(job.retentionEndedAt(END.minusNanos(1))).isFalse();
            assertThat(job.retentionEndedAt(END)).isTrue();
            assertThat(job.retentionEndedAt(END.plusSeconds(1))).isTrue();
        }

        @Test
        @DisplayName("삭제 요청(deletedAt)이나 보관 종료 정리(purgedAt) 어느 쪽이든 더는 보이지 않는다")
        void isDeleted() {
            assertThat(job().isDeleted()).isFalse();

            ComposeJob deleted = job();
            ReflectionTestUtils.setField(deleted, "deletedAt", END);
            assertThat(deleted.isDeleted()).isTrue();

            ComposeJob purged = job();
            ReflectionTestUtils.setField(purged, "purgedAt", END);
            assertThat(purged.isDeleted()).isTrue();
        }
    }

    @Nested
    @DisplayName("inputKeys — 확정 뒤 지울 입력")
    class InputKeys {

        private static final String ROOT = "uploads/events/1/runs/2/";

        @Test
        @DisplayName("원본 4장에 저장 위치 아래 text/ 의 서버 생성 레이어만 더한다 — 프레임 자산·source 없는 레이어는 끼지 않는다")
        void addsOnlyPrivateTextLayers() {
            ComposeSpec spec = ComposeFixtures.spec("#FFF", List.of(
                    layer(ROOT + "text/t1.png"), layer("uploads/workspaces/9/assets/sticker.png"),
                    layer(null), layer(ROOT + "fourcuts/not-text.png")));
            ComposeJob job = ComposeJob.forParticipant(7L, ROOT, 5L, "idem-key", FOUR_KEYS, spec, 1L, 2L, 3L, 4L);

            assertThat(job.inputKeys()).containsExactly(FOUR_KEYS.get(0), FOUR_KEYS.get(1), FOUR_KEYS.get(2),
                    FOUR_KEYS.get(3), ROOT + "text/t1.png");
        }

        @Test
        @DisplayName("스펙이 없거나(빈 컬럼) 저장 위치가 없어도 원본 4장은 준다 — 레이어 목록은 ComposeSpec 이 null 을 받지 않는다")
        void survivesMissingSpecLayersOrRoot() {
            ComposeJob noSpec = ComposeJob.forParticipant(7L, ROOT, 5L, "idem-key", FOUR_KEYS, null, 1L, 2L, 3L, 4L);
            ComposeJob noRoot = ComposeJob.forParticipant(7L, null, 5L, "idem-key", FOUR_KEYS,
                    ComposeFixtures.spec("#FFF", List.of(layer("nulltext/x.png"))), 1L, 2L, 3L, 4L);

            assertThat(noSpec.inputKeys()).containsExactlyElementsOf(FOUR_KEYS);
            assertThat(noRoot.inputKeys()).containsExactlyElementsOf(FOUR_KEYS);
            ComposeSpec base = ComposeFixtures.spec();
            assertThatThrownBy(() -> new ComposeSpec(base.canvasWidth(), base.canvasHeight(), base.background(),
                    base.slots(), base.cellCutouts(), null, null)).isInstanceOf(NullPointerException.class);
        }

        private static ComposeSpec.Layer layer(String source) {
            return new ComposeSpec.Layer(source, 0.0, 0.0, 10.0, 10.0, 1.0, 0.0, 1, 1.0);
        }
    }

    // ── fixtures ──────────────────────────────

    private static ComposeJob job() {
        return ComposeJob.create(user(), 1L, "idem-key", FOUR_KEYS, spec());
    }

    private static User user() {
        return User.localUser("owner@harucut.com", "encoded", "하루컷");
    }

    private static ComposeSpec spec() {
        return ComposeFixtures.spec("#FFE4E1");
    }
}
