package com.harucut.media.service;

import com.harucut.support.UserFixtures;
import com.harucut.common.exception.BusinessException;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.common.response.PageResponse;
import com.harucut.media.dto.UserMediaResponse;
import com.harucut.media.entity.MediaShare;
import com.harucut.media.entity.UserMedia;
import com.harucut.media.policy.MediaSubscriptionPolicy;
import com.harucut.media.repository.MediaShareRepository;
import com.harucut.media.repository.UserMediaRepository;
import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.service.S3Deleter;
import com.harucut.subscription.exception.SubscriptionErrorCode;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.BeanUtils;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.inOrder;
import static org.mockito.BDDMockito.never;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.times;
import static org.mockito.BDDMockito.willThrow;

@ExtendWith(MockitoExtension.class)
@DisplayName("UserMediaService")
class UserMediaServiceTest {

    private static final String PUBLIC_ID = "AbCdEf12Gh01";
    private static final Long MEDIA_ID = 7L;
    private static final String KEY = "uploads/users/AbCdEf12Gh01/fourcuts/photo.png";
    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 7, 20, 10, 0);
    private static final String SIGNED_URL = "https://harucut-test.s3.amazonaws.com/signed";
    private static final String VIEW_URL = "https://harucut-test.s3.amazonaws.com/view";
    private static final String THUMB_KEY = "uploads/users/AbCdEf12Gh01/fourcuts/photo-thumb.jpg";
    private static final String THUMB_URL = "https://harucut-test.s3.amazonaws.com/thumb";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-16T01:00:00Z"), ZoneId.of("Asia/Seoul"));

    @Mock
    private UserRepository userRepository;

    @Mock
    private UserMediaRepository userMediaRepository;

    @Mock
    private FileStorageService fileStorageService;

    @Mock
    private MediaSubscriptionPolicy mediaSubscriptionPolicy;

    @Mock
    private S3Deleter s3Deleter;

    @Mock
    private MediaShareRepository mediaShareRepository;

    private UserMediaService userMediaService;
    private User user;

    @BeforeEach
    void setUp() {
        userMediaService = new UserMediaService(userRepository, userMediaRepository,
                fileStorageService, mediaSubscriptionPolicy, s3Deleter, mediaShareRepository, CLOCK);
        user = UserFixtures.withId(User.localUser("owner@harucut.com", "encoded", "소유자"), 1L);
    }

    @Test
    @DisplayName("사용자가 없으면 GEN-031이다")
    void unknownUser() {
        given(userRepository.getByPublicId(PUBLIC_ID)).willThrow(new BusinessException(GlobalErrorCode.NOT_FOUND));

        assertThatThrownBy(() -> userMediaService.getMyMedia(PUBLIC_ID, 0, 10, null, null, null, null))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(GlobalErrorCode.NOT_FOUND);
    }

    @Nested
    @DisplayName("getMyMedia")
    class GetMyMedia {

        @Test
        @DisplayName("cutoff가 없으면(무제한) 전체 쿼리를 쓰고 항목마다 보기·다운로드 URL이 둘 다 붙는다")
        void unlimitedUsesFullQuery() {
            UserMedia media = media();
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(mediaSubscriptionPolicy.resolveHistoryCutoff(1L)).willReturn(null);
            given(userMediaRepository.search(eq(user), isNull(), isNull(), isNull(), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(media), PageRequest.of(0, 10), 1));
            given(fileStorageService.generatePresignedGetUrl(KEY)).willReturn(VIEW_URL);
            given(fileStorageService.generatePresignedDownloadUrl(KEY, "이름.png")).willReturn(SIGNED_URL);

            PageResponse<UserMediaResponse> result = userMediaService.getMyMedia(PUBLIC_ID, 0, 10, null, null, null, null);

            assertThat(result.content()).singleElement()
                    .satisfies(item -> {
                        assertThat(item.viewUrl()).isEqualTo(VIEW_URL);
                        assertThat(item.downloadUrl()).isEqualTo(SIGNED_URL);
                        // 썸네일이 없는 행은 서명 시도조차 없어야 한다
                        assertThat(item.thumbnailUrl()).isNull();
                    });
        }

        @Test
        @DisplayName("thumbnailKey가 있으면 thumbnailUrl도 plain GET으로 서명된다")
        void thumbnailSignedWhenPresent() {
            UserMedia media = mediaWithThumbnail();
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(mediaSubscriptionPolicy.resolveHistoryCutoff(1L)).willReturn(null);
            given(userMediaRepository.search(eq(user), isNull(), isNull(), isNull(), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(media), PageRequest.of(0, 10), 1));
            given(fileStorageService.generatePresignedGetUrl(THUMB_KEY)).willReturn(THUMB_URL);
            given(fileStorageService.generatePresignedGetUrl(KEY)).willReturn(VIEW_URL);
            given(fileStorageService.generatePresignedDownloadUrl(KEY, "이름.png")).willReturn(SIGNED_URL);

            PageResponse<UserMediaResponse> result = userMediaService.getMyMedia(PUBLIC_ID, 0, 10, null, null, null, null);

            assertThat(result.content()).singleElement()
                    .satisfies(item -> assertThat(item.thumbnailUrl()).isEqualTo(THUMB_URL));
        }

        @Test
        @DisplayName("cutoff가 있으면 기간 쿼리를 쓰고 cutoff가 그대로 전달된다")
        void limitedUsesCutoffQuery() {
            LocalDateTime cutoff = LocalDateTime.of(2026, 7, 19, 10, 0);
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(mediaSubscriptionPolicy.resolveHistoryCutoff(1L)).willReturn(cutoff);
            given(userMediaRepository.search(
                    eq(user), isNull(), eq(cutoff), isNull(), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(), PageRequest.of(0, 10), 0));

            PageResponse<UserMediaResponse> result = userMediaService.getMyMedia(PUBLIC_ID, 0, 10, null, null, null, null);

            assertThat(result.totalElements()).isZero();
        }

        @Test
        @DisplayName("month가 있으면 그 달 1일 0시 ~ 다음 달 1일 0시 범위 쿼리를 쓴다")
        void monthUsesRangeQuery() {
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(mediaSubscriptionPolicy.resolveHistoryCutoff(1L)).willReturn(null);
            given(userMediaRepository.search(
                    eq(user), isNull(), eq(LocalDateTime.of(2026, 12, 1, 0, 0)), eq(LocalDateTime.of(2027, 1, 1, 0, 0)), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(), PageRequest.of(0, 10), 0));

            assertThat(userMediaService.getMyMedia(PUBLIC_ID, 0, 10, "2026-12", null, null, null).totalElements()).isZero();
        }

        @Test
        @DisplayName("보관 기간 cutoff가 그 달 안이면 cutoff부터, 그 달 전이면 1일부터")
        void monthStartsAtLaterOfCutoffAndFirstDay() {
            LocalDateTime cutoff = LocalDateTime.of(2026, 12, 10, 9, 30);
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(mediaSubscriptionPolicy.resolveHistoryCutoff(1L)).willReturn(cutoff);
            given(userMediaRepository.search(
                    any(), isNull(), any(), any(), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(), PageRequest.of(0, 10), 0));

            userMediaService.getMyMedia(PUBLIC_ID, 0, 10, "2026-12", null, null, null);
            userMediaService.getMyMedia(PUBLIC_ID, 0, 10, "2027-01", null, null, null);

            then(userMediaRepository).should().search(
                    eq(user), isNull(), eq(cutoff), eq(LocalDateTime.of(2027, 1, 1, 0, 0)), any(Pageable.class));
            then(userMediaRepository).should().search(
                    eq(user), isNull(), eq(LocalDateTime.of(2027, 1, 1, 0, 0)), eq(LocalDateTime.of(2027, 2, 1, 0, 0)), any(Pageable.class));
        }

        @Test
        @DisplayName("month 와 날짜 범위를 함께 주면 둘의 교집합이다 — 달 안의 날짜는 그대로, 달 밖으로 나간 쪽은 달 경계로 당긴다")
        void monthIntersectsDateRange() {
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(mediaSubscriptionPolicy.resolveHistoryCutoff(1L)).willReturn(null);
            given(userMediaRepository.search(any(), isNull(), any(), any(), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(), PageRequest.of(0, 10), 0));

            userMediaService.getMyMedia(PUBLIC_ID, 0, 10, "2026-12", null, LocalDate.of(2026, 12, 5), LocalDate.of(2026, 12, 20));
            userMediaService.getMyMedia(PUBLIC_ID, 0, 10, "2026-12", null, LocalDate.of(2026, 11, 5), LocalDate.of(2027, 1, 20));
            userMediaService.getMyMedia(PUBLIC_ID, 0, 10, "2026-12", null, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31));

            then(userMediaRepository).should().search(eq(user), isNull(),
                    eq(LocalDateTime.of(2026, 12, 5, 0, 0)), eq(LocalDateTime.of(2026, 12, 21, 0, 0)), any(Pageable.class));
            then(userMediaRepository).should(times(2)).search(eq(user), isNull(),
                    eq(LocalDateTime.of(2026, 12, 1, 0, 0)), eq(LocalDateTime.of(2027, 1, 1, 0, 0)), any(Pageable.class));
        }

        @Test
        @DisplayName("날짜 범위만 주면 시작일 0시부터 끝일 다음 날 0시 전까지다 — 끝일이 LocalDate.MAX 면 끝을 두지 않는다")
        void dateRangeWithoutMonth() {
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(mediaSubscriptionPolicy.resolveHistoryCutoff(1L)).willReturn(null);
            given(userMediaRepository.search(any(), isNull(), any(), any(), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(), PageRequest.of(0, 10), 0));

            userMediaService.getMyMedia(PUBLIC_ID, 0, 10, null, null, LocalDate.of(2026, 12, 5), LocalDate.of(2026, 12, 5));
            userMediaService.getMyMedia(PUBLIC_ID, 0, 10, null, null, LocalDate.of(2026, 12, 5), LocalDate.MAX);

            then(userMediaRepository).should().search(eq(user), isNull(),
                    eq(LocalDateTime.of(2026, 12, 5, 0, 0)), eq(LocalDateTime.of(2026, 12, 6, 0, 0)), any(Pageable.class));
            then(userMediaRepository).should().search(eq(user), isNull(),
                    eq(LocalDateTime.of(2026, 12, 5, 0, 0)), isNull(), any(Pageable.class));
        }

        @Test
        @DisplayName("시작일이 끝일보다 뒤면 GEN-002 이고 쿼리는 나가지 않는다 — 같은 날은 된다")
        void startAfterEndRejected() {
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);

            assertThatThrownBy(() -> userMediaService.getMyMedia(PUBLIC_ID, 0, 10, null, null,
                    LocalDate.of(2026, 12, 6), LocalDate.of(2026, 12, 5)))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
            then(userMediaRepository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("보관 기간 cutoff 가 시작일보다 뒤면 cutoff 부터, 시작일이 더 뒤면 시작일부터 — 같으면 그 시각")
        void cutoffAgainstStartDate() {
            LocalDateTime cutoff = LocalDateTime.of(2026, 12, 10, 0, 0);
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(mediaSubscriptionPolicy.resolveHistoryCutoff(1L)).willReturn(cutoff);
            given(userMediaRepository.search(any(), isNull(), any(), any(), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(), PageRequest.of(0, 10), 0));

            userMediaService.getMyMedia(PUBLIC_ID, 0, 10, null, null, LocalDate.of(2026, 12, 1), null);
            userMediaService.getMyMedia(PUBLIC_ID, 0, 10, null, null, LocalDate.of(2026, 12, 10), null);
            userMediaService.getMyMedia(PUBLIC_ID, 0, 10, null, null, LocalDate.of(2026, 12, 15), null);

            then(userMediaRepository).should(times(2)).search(eq(user), isNull(), eq(cutoff), isNull(), any(Pageable.class));
            then(userMediaRepository).should().search(eq(user), isNull(),
                    eq(LocalDateTime.of(2026, 12, 15, 0, 0)), isNull(), any(Pageable.class));
        }

        @Test
        @DisplayName("제목 검색어는 앞뒤 공백을 떼고 넘긴다 — 공백뿐이면 검색어 없음")
        void titleKeywordStripped() {
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(mediaSubscriptionPolicy.resolveHistoryCutoff(1L)).willReturn(null);
            given(userMediaRepository.search(any(), any(), isNull(), isNull(), any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(), PageRequest.of(0, 10), 0));

            userMediaService.getMyMedia(PUBLIC_ID, 0, 10, null, "  봄 여행 ", null, null);
            userMediaService.getMyMedia(PUBLIC_ID, 0, 10, null, "   ", null, null);

            then(userMediaRepository).should().search(eq(user), eq("봄 여행"), isNull(), isNull(), any(Pageable.class));
            then(userMediaRepository).should().search(eq(user), isNull(), isNull(), isNull(), any(Pageable.class));
        }

        @ParameterizedTest
        @ValueSource(strings = {"2026-1", "2026-13", "2026-00", "2026/12", "202612", "", "+12026-01", "2026-12-01"})
        @DisplayName("month가 YYYY-MM이 아니면 GEN-002이고 쿼리는 나가지 않는다")
        void invalidMonthRejected(String month) {
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);

            assertThatThrownBy(() -> userMediaService.getMyMedia(PUBLIC_ID, 0, 10, month, null, null, null))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);
            then(userMediaRepository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("page가 음수면 GEN-002이고 쿼리는 나가지 않는다")
        void negativePageRejected() {
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);

            assertThatThrownBy(() -> userMediaService.getMyMedia(PUBLIC_ID, -1, 10, null, null, null, null))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.INVALID_INPUT_VALUE);

            then(userMediaRepository).shouldHaveNoInteractions();
        }
    }

    @Nested
    @DisplayName("getDownloadUrl")
    class GetDownloadUrl {

        @Test
        @DisplayName("내 미디어면 기간 검사를 거쳐 서명 URL을 돌려준다")
        void returnsSignedUrl() {
            UserMedia media = media();
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(userMediaRepository.findByIdAndUser(MEDIA_ID, user)).willReturn(Optional.of(media));
            given(fileStorageService.generatePresignedDownloadUrl(KEY, "이름.png")).willReturn(SIGNED_URL);

            assertThat(userMediaService.getDownloadUrl(PUBLIC_ID, MEDIA_ID)).isEqualTo(SIGNED_URL);

            then(mediaSubscriptionPolicy).should().assertHistoryAccessible(1L, CREATED);
        }

        @Test
        @DisplayName("남의 것이든 없는 것이든 GEN-031이고 서명하지 않는다")
        void hiddenWhenNotMine() {
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(userMediaRepository.findByIdAndUser(MEDIA_ID, user)).willReturn(Optional.empty());

            assertThatThrownBy(() -> userMediaService.getDownloadUrl(PUBLIC_ID, MEDIA_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.NOT_FOUND);

            then(fileStorageService).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("기간이 지났으면 SUBS-002이고 서명하지 않는다")
        void retentionExpired() {
            UserMedia media = media();
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(userMediaRepository.findByIdAndUser(MEDIA_ID, user)).willReturn(Optional.of(media));
            willThrow(new BusinessException(SubscriptionErrorCode.PLAN_HISTORY_RETENTION_EXCEEDED))
                    .given(mediaSubscriptionPolicy).assertHistoryAccessible(1L, CREATED);

            assertThatThrownBy(() -> userMediaService.getDownloadUrl(PUBLIC_ID, MEDIA_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(SubscriptionErrorCode.PLAN_HISTORY_RETENTION_EXCEEDED);

            then(fileStorageService).shouldHaveNoInteractions();
        }
    }

    @Nested
    @DisplayName("updateDisplayName")
    class UpdateDisplayName {

        @Test
        @DisplayName("정제기를 거친 이름으로 바뀐다 — 확장자는 key에서 붙는다")
        void renamesThroughSanitizer() {
            UserMedia media = media();
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(userMediaRepository.findByIdAndUser(MEDIA_ID, user)).willReturn(Optional.of(media));
            given(fileStorageService.generatePresignedGetUrl(KEY)).willReturn(VIEW_URL);
            given(fileStorageService.generatePresignedDownloadUrl(KEY, "my_holiday_photo.png"))
                    .willReturn(SIGNED_URL);

            UserMediaResponse result =
                    userMediaService.updateDisplayName(PUBLIC_ID, MEDIA_ID, "my_holiday_photo");

            // 응답과 엔티티 둘 다 정제된 이름이고, 다운로드 URL도 새 이름으로 서명된다
            assertThat(result.displayName()).isEqualTo("my_holiday_photo.png");
            assertThat(media.getDisplayName()).isEqualTo("my_holiday_photo.png");
        }

        @Test
        @DisplayName("기간이 지났으면 SUBS-002이고 이름이 바뀌지 않는다")
        void retentionExpiredKeepsName() {
            UserMedia media = media();
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(userMediaRepository.findByIdAndUser(MEDIA_ID, user)).willReturn(Optional.of(media));
            willThrow(new BusinessException(SubscriptionErrorCode.PLAN_HISTORY_RETENTION_EXCEEDED))
                    .given(mediaSubscriptionPolicy).assertHistoryAccessible(1L, CREATED);

            assertThatThrownBy(() -> userMediaService.updateDisplayName(PUBLIC_ID, MEDIA_ID, "새이름"))
                    .isInstanceOf(BusinessException.class);

            assertThat(media.getDisplayName()).isEqualTo("이름.png");
        }
    }

    @Nested
    @DisplayName("deleteMedia")
    class DeleteMedia {

        @Test
        @DisplayName("S3 삭제를 예약한 다음 공유 링크(FK)·행 순서로 지운다 — 기간 검사는 없다")
        void deletesWithS3Reservation() {
            UserMedia media = media();
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(userMediaRepository.findByIdAndUser(MEDIA_ID, user)).willReturn(Optional.of(media));

            userMediaService.deleteMedia(PUBLIC_ID, MEDIA_ID);

            // 썸네일 없는 옛 행 — null이 리스트에 실려도 터지지 않아야 한다 (걸러내는 건 S3Deleter 몫)
            InOrder order = inOrder(s3Deleter, mediaShareRepository, userMediaRepository);
            order.verify(s3Deleter).deleteAfterCommit(Arrays.asList(KEY, null), ComposeService.LATE_WRITE_WINDOW);
            order.verify(mediaShareRepository).deleteByMediaId(MEDIA_ID);
            order.verify(userMediaRepository).delete(media);
            then(mediaSubscriptionPolicy).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("썸네일이 있으면 원본과 썸네일 둘 다 삭제 예약된다")
        void deletesThumbnailToo() {
            UserMedia media = mediaWithThumbnail();
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(userMediaRepository.findByIdAndUser(MEDIA_ID, user)).willReturn(Optional.of(media));

            userMediaService.deleteMedia(PUBLIC_ID, MEDIA_ID);

            then(s3Deleter).should().deleteAfterCommit(List.of(KEY, THUMB_KEY), ComposeService.LATE_WRITE_WINDOW);
        }

        @Test
        @DisplayName("남의 것이든 없는 것이든 GEN-031이고 아무것도 지워지지 않는다")
        void hiddenNothingDeleted() {
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
            given(userMediaRepository.findByIdAndUser(MEDIA_ID, user)).willReturn(Optional.empty());

            assertThatThrownBy(() -> userMediaService.deleteMedia(PUBLIC_ID, MEDIA_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(GlobalErrorCode.NOT_FOUND);

            then(s3Deleter).shouldHaveNoInteractions();
            then(mediaShareRepository).shouldHaveNoInteractions();
            then(userMediaRepository).should(never()).delete(any(UserMedia.class));
        }
    }

    // ── fixtures ──────────────────────────────

    private UserMedia media() {
        UserMedia media = UserMedia.of(user, KEY, null, "이름.png");
        ReflectionTestUtils.setField(media, "id", MEDIA_ID);
        ReflectionTestUtils.setField(media, "createdAt", CREATED);
        return media;
    }

    private UserMedia mediaWithThumbnail() {
        UserMedia media = UserMedia.of(user, KEY, THUMB_KEY, "이름.png");
        ReflectionTestUtils.setField(media, "id", MEDIA_ID);
        ReflectionTestUtils.setField(media, "createdAt", CREATED);
        return media;
    }

    @Nested
    @DisplayName("shareLink — 사진 공유 링크(주인이 받는 토큰)")
    class ShareLink {

        @BeforeEach
        void ownedMedia() {
            given(userRepository.getByPublicId(PUBLIC_ID)).willReturn(user);
        }

        @Test
        @DisplayName("이미 있으면 그 토큰 그대로 — 새로 만들지 않는다")
        void returnsExistingToken() {
            given(userMediaRepository.findByIdAndUser(MEDIA_ID, user)).willReturn(Optional.of(media()));
            given(mediaShareRepository.findByMediaId(MEDIA_ID)).willReturn(Optional.of(share(3L, "existing-token")));

            assertThat(userMediaService.shareLink(PUBLIC_ID, MEDIA_ID).token()).isEqualTo("existing-token");

            then(mediaShareRepository).should(never()).insertIfAbsent(any(), any(), any());
        }

        @Test
        @DisplayName("없으면 넣고 잠금 읽기로 받는다 — 동시에 먼저 들어간 쪽이 있으면 그 토큰이다")
        void createsOnceAndReadsTheWinner() {
            given(userMediaRepository.findByIdAndUser(MEDIA_ID, user)).willReturn(Optional.of(media()));
            given(mediaShareRepository.findByMediaId(MEDIA_ID)).willReturn(Optional.empty());
            given(mediaShareRepository.lockByMediaId(MEDIA_ID)).willReturn(Optional.of(share(3L, "winner-token")));

            assertThat(userMediaService.shareLink(PUBLIC_ID, MEDIA_ID).token()).isEqualTo("winner-token");

            ArgumentCaptor<String> generated = ArgumentCaptor.forClass(String.class);
            then(mediaShareRepository).should().insertIfAbsent(eq(MEDIA_ID), generated.capture(), eq(LocalDateTime.now(CLOCK)));
            // CSPRNG 32바이트 base64url — 128비트 이상, URL 에 그대로 실린다
            assertThat(generated.getValue()).matches("[A-Za-z0-9_-]{43}");
        }

        @Test
        @DisplayName("남의 사진·없는 사진은 GEN-031 — 링크를 만들지 않는다")
        void notMine() {
            given(userMediaRepository.findByIdAndUser(MEDIA_ID, user)).willReturn(Optional.empty());

            assertThatThrownBy(() -> userMediaService.shareLink(PUBLIC_ID, MEDIA_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.NOT_FOUND);
            then(mediaShareRepository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("보관 기간이 지난 사진은 SUBS-002 — 단건 조회와 같다")
        void retentionPassed() {
            given(userMediaRepository.findByIdAndUser(MEDIA_ID, user)).willReturn(Optional.of(media()));
            willThrow(new BusinessException(SubscriptionErrorCode.PLAN_HISTORY_RETENTION_EXCEEDED))
                    .given(mediaSubscriptionPolicy).assertHistoryAccessible(1L, CREATED);

            assertThatThrownBy(() -> userMediaService.shareLink(PUBLIC_ID, MEDIA_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(SubscriptionErrorCode.PLAN_HISTORY_RETENTION_EXCEEDED);
            then(mediaShareRepository).shouldHaveNoInteractions();
        }

        @Test
        @DisplayName("넣는 사이 사진이 지워졌으면(0행·잠금 읽기도 비었다) GEN-031")
        void mediaDeletedMeanwhile() {
            given(userMediaRepository.findByIdAndUser(MEDIA_ID, user)).willReturn(Optional.of(media()));
            given(mediaShareRepository.findByMediaId(MEDIA_ID)).willReturn(Optional.empty());
            given(mediaShareRepository.lockByMediaId(MEDIA_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> userMediaService.shareLink(PUBLIC_ID, MEDIA_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(GlobalErrorCode.NOT_FOUND);
        }
    }

    private static MediaShare share(long id, String token) {
        MediaShare share = BeanUtils.instantiateClass(MediaShare.class);
        ReflectionTestUtils.setField(share, "id", id);
        ReflectionTestUtils.setField(share, "mediaId", MEDIA_ID);
        ReflectionTestUtils.setField(share, "token", token);
        return share;
    }
}
