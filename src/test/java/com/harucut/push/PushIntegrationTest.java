package com.harucut.push;

import org.springframework.jdbc.core.JdbcTemplate;
import com.harucut.push.service.DeviceTokenService;
import com.harucut.push.sender.PushSender;
import com.harucut.push.sender.LogPushSender;
import com.harucut.push.dto.DeviceRegisterRequest;
import com.harucut.common.exception.GlobalErrorCode;
import static com.harucut.support.ApiAssertions.assertCode;
import com.harucut.support.AccessCookies;
import com.harucut.auth.service.JwtTokenService;
import com.harucut.push.batch.SubscriptionExpiringNoticeService;
import com.harucut.push.repository.DeviceTokenRepository;
import com.harucut.push.service.PushRequestedEvent;
import com.harucut.push.service.PushType;
import com.harucut.subscription.entity.UserSubscription;
import com.harucut.subscription.enums.PlanTier;
import com.harucut.subscription.repository.UserSubscriptionRepository;
import com.harucut.user.entity.User;
import com.harucut.user.enums.UserStatus;
import com.harucut.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/*
 * 푸시 기기 등록·해제와 만료 예고 배치 — 실제 보안 체인·컨트롤러·JPA. 발송 자체는 커밋 뒤라 이 테스트(롤백)에서는 나가지 않는다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
@RecordApplicationEvents
@DisplayName("푸시 — 통합")
class PushIntegrationTest {

    private static final String TOKEN = "ExponentPushToken[aaaaaaaaaaaaaaaaaaaaaa]";

    @Autowired private MockMvcTester mvc;
    @Autowired private JwtTokenService jwtTokenService;
    @Autowired private UserRepository userRepository;
    @Autowired private UserSubscriptionRepository subscriptionRepository;
    @Autowired private DeviceTokenRepository deviceTokenRepository;
    @Autowired private SubscriptionExpiringNoticeService noticeService;
    @Autowired private Clock clock;
    @Autowired private ApplicationEvents events;

    private User user;
    private User other;

    @BeforeEach
    void users() {
        user = save("push@harucut.com");
        other = save("push-other@harucut.com");
    }

    @Test
    @DisplayName("등록은 멱등이고, 다른 계정이 같은 토큰을 등록하면 그 계정으로 옮긴다")
    void registerIdempotentAndMoves() {
        assertThat(register(user, TOKEN, "ios")).hasStatusOk();
        assertThat(register(user, TOKEN, "ios")).hasStatusOk();
        assertThat(deviceTokenRepository.findAll()).singleElement()
                .satisfies(d -> assertThat(d.getUserId()).isEqualTo(user.getId()));

        assertThat(register(other, TOKEN, "android")).hasStatusOk();
        assertThat(deviceTokenRepository.findAll()).singleElement().satisfies(d -> {
            assertThat(d.getUserId()).isEqualTo(other.getId());
            assertThat(d.getPlatform().name()).isEqualTo("ANDROID");
        });
    }

    @Test
    @DisplayName("계정당 10대 — 11번째를 등록하면 가장 오래 등록하지 않은 기기가 빠진다")
    void evictsOldest() {
        for (int i = 0; i < 11; i++) {
            assertThat(register(user, "ExpoPushToken[device" + i + "]", "android")).hasStatusOk();
        }
        // 11대째에서 0번이 빠졌다. 1번을 다시 등록하면 최근이 된다 → 다음 등록에서 2번이 빠진다
        assertThat(register(user, "ExpoPushToken[device1]", "android")).hasStatusOk();
        assertThat(register(user, "ExpoPushToken[device11]", "android")).hasStatusOk();

        List<String> tokens = deviceTokenRepository.findTokensByUserId(user.getId());
        assertThat(tokens).hasSize(10).doesNotContain("ExpoPushToken[device0]", "ExpoPushToken[device2]")
                .contains("ExpoPushToken[device1]", "ExpoPushToken[device11]");
    }

    @Test
    @DisplayName("토큰 발급 뒤 탈퇴 요청한 계정은 등록할 수 없다(잠근 뒤 DB 상태로 판정) — 403 GEN-021")
    void deletedRequestedCannotRegister() {
        String bearer = AccessCookies.bearer(jwtTokenService, user);
        user.deleteRequested(java.time.LocalDateTime.now());
        userRepository.flush();

        assertCode(mvc.post().uri("/api/auth/devices").contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\":\"" + TOKEN + "\",\"platform\":\"ios\"}")
                .header(HttpHeaders.AUTHORIZATION, bearer).exchange(), 403, "GEN-021");
        assertThat(deviceTokenRepository.findAll()).isEmpty();
    }

    @Test
    @DisplayName("Expo 형식이 아닌 토큰·소문자가 아닌 플랫폼은 400 GEN-003")
    void validation() {
        assertCode(register(user, "fcm-raw-token", "ios"), 400, "GEN-003");
        assertCode(register(user, "ExponentPushToken[]", "ios"), 400, "GEN-003");
        assertCode(register(user, TOKEN, "IOS"), 400, "GEN-003");
        assertCode(register(user, TOKEN, "web"), 400, "GEN-003");
        assertThat(deviceTokenRepository.findAll()).isEmpty();
    }

    @Test
    @DisplayName("해제는 내 계정의 토큰만 지우고, 없어도 200 — 탈퇴 요청 상태에서도 된다")
    void unregister() {
        register(user, TOKEN, "ios");
        String others = "ExpoPushToken[others]";
        register(other, others, "ios");

        assertThat(call(user, "/api/auth/devices/unregister", "{\"token\":\"" + others + "\"}")).hasStatusOk();
        assertThat(deviceTokenRepository.findTokensByUserId(other.getId())).containsExactly(others);

        ReflectionTestUtils.setField(user, "userStatus", UserStatus.DELETED_REQUESTED);
        assertThat(call(user, "/api/auth/devices/unregister", "{\"token\":\"" + TOKEN + "\"}")).hasStatusOk();
        assertThat(deviceTokenRepository.findTokensByUserId(user.getId())).isEmpty();
        assertThat(call(user, "/api/auth/devices/unregister", "{\"token\":\"" + TOKEN + "\"}")).hasStatusOk();
    }

    @Test
    @DisplayName("만료 예고: 3일 뒤 하루 안에 끝나는 해지 구독만, 같은 기간에 한 번만")
    void expiringNotice() {
        LocalDate today = LocalDate.now(clock);
        UserSubscription canceled = subscriptionRepository.findByUserId(user.getId()).orElseThrow();
        canceled.activatePaid(PlanTier.PLUS, today.minusDays(27).atStartOfDay(), today.plusDays(3).atTime(15, 0));
        canceled.cancelAutoRenew();
        UserSubscription renewing = subscriptionRepository.findByUserId(other.getId()).orElseThrow();
        renewing.activatePaid(PlanTier.PLUS, today.minusDays(27).atStartOfDay(), today.plusDays(3).atTime(15, 0));
        subscriptionRepository.flush();

        // 자동 갱신 중인 구독은 대상이 아니다
        assertThat(noticeService.candidates(today)).containsExactly(canceled.getId());
        assertThat(noticeService.notify(canceled.getId(), today)).isTrue();
        assertThat(noticeService.notify(canceled.getId(), today)).isFalse();
        assertThat(noticeService.notify(renewing.getId(), today)).isFalse();
        assertThat(events.stream(PushRequestedEvent.class)).singleElement().satisfies(e -> {
            assertThat(e.userId()).isEqualTo(user.getId());
            assertThat(e.message().type()).isEqualTo(PushType.SUBSCRIPTION_EXPIRING);
            assertThat(e.message().data()).containsEntry("type", "SUBSCRIPTION_EXPIRING");
        });
    }

    private MvcTestResult register(User who, String token, String platform) {
        return call(who, "/api/auth/devices", "{\"token\":\"" + token + "\",\"platform\":\"" + platform + "\"}");
    }

    private MvcTestResult call(User who, String uri, String body) {
        return mvc.post().uri(uri).contentType(MediaType.APPLICATION_JSON).content(body)
                .header(HttpHeaders.AUTHORIZATION, AccessCookies.bearer(jwtTokenService, who))
                .exchange();
    }

    private User save(String email) {
        User saved = userRepository.save(User.localUser(email, "e", email.substring(0, 8)));
        subscriptionRepository.save(UserSubscription.createBasic(saved.getId()));
        return saved;
    }

    // 운영 기본값 PUSH_SENDER=log 에서도 만료 예고 배치는 돌고 「보냄」으로 기록한다 — 나중에 expo 로 바꿔도 이미 기록된 기간에는
    // 다시 보내지 않는다. 고치려면 동작이 바뀌므로(발송기가 실제로 보냈는지를 장부가 알아야 한다) 지금 동작을 고정해 둔다
    @Test
    @DisplayName("로그 발송기(기본값)에서도 만료 예고는 push_dedup 에 한 번 기록되고, 같은 기간에는 다시 요청하지 않는다")
    void logSenderStillRecordsDedup(@Autowired PushSender pushSender, @Autowired JdbcTemplate jdbcTemplate) {
        assertThat(pushSender).isInstanceOf(LogPushSender.class);
        LocalDate today = LocalDate.now(clock);
        UserSubscription canceled = subscriptionRepository.findByUserId(user.getId()).orElseThrow();
        canceled.activatePaid(PlanTier.PLUS, today.minusDays(27).atStartOfDay(), today.plusDays(3).atTime(15, 0));
        canceled.cancelAutoRenew();
        subscriptionRepository.flush();
        String key = "SUBSCRIPTION_EXPIRING:" + canceled.getId() + ":" + canceled.getCurrentPeriodEnd();

        assertThat(noticeService.notify(canceled.getId(), today)).isTrue();

        assertThat(jdbcTemplate.queryForObject("select count(*) from push_dedup where dedup_key = ?", Integer.class, key)).isEqualTo(1);
        assertThat(noticeService.notify(canceled.getId(), today)).isFalse();
        assertThat(jdbcTemplate.queryForObject("select count(*) from push_dedup where dedup_key = ?", Integer.class, key)).isEqualTo(1);
        assertThat(events.stream(PushRequestedEvent.class)).hasSize(1);

        // 기간이 바뀌면(재구독 뒤 다시 해지) 새 기간에서 다시 알린다 — 키에 기한이 들어간다
        canceled.activatePaid(PlanTier.PLUS, today.atStartOfDay(), today.plusDays(3).atTime(18, 0));
        canceled.cancelAutoRenew();
        subscriptionRepository.flush();
        assertThat(noticeService.notify(canceled.getId(), today)).isTrue();
        assertThat(events.stream(PushRequestedEvent.class)).hasSize(2);
    }

    @Test
    @DisplayName("만료 예고: 그사이 지워진 구독 id 는 조용히 건너뛴다(false) — 기록도 요청도 없다")
    void notifyMissingSubscription() {
        assertThat(noticeService.notify(Long.MAX_VALUE, LocalDate.now(clock))).isFalse();
        assertThat(events.stream(PushRequestedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName("없는 계정의 기기 등록은 404 GEN-031")
    void registerUnknownUser(@Autowired DeviceTokenService deviceTokenService) {
        assertCode(() -> deviceTokenService.register("NoSuchUser01", new DeviceRegisterRequest(TOKEN, "ios")), GlobalErrorCode.NOT_FOUND);
        assertThat(deviceTokenRepository.count()).isZero();
    }
}
