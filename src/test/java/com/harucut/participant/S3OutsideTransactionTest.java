package com.harucut.participant;

import com.harucut.asset.repository.AssetRepository;
import com.harucut.common.exception.GlobalErrorCode;
import com.harucut.config.RateLimiter;
import com.harucut.frame.attributes.BackgroundAttributes;
import com.harucut.frame.dto.FrameCreateRequest;
import com.harucut.frame.dto.FrameVersionResponse;
import com.harucut.frame.enums.FrameType;
import com.harucut.frame.repository.FrameVersionRepository;
import com.harucut.frame.service.FrameService;
import com.harucut.frame.service.FrameVersionService;
import com.harucut.storage.dto.StoredObject;
import com.harucut.storage.service.FileStorageService;
import com.harucut.storage.util.S3Keys;
import com.harucut.support.CommitsRows;
import com.harucut.support.EventFixtures;
import com.harucut.support.EventSetup;
import com.harucut.support.Images;
import com.harucut.support.ParticipantClient;
import com.harucut.support.UploadStubs;
import com.harucut.user.entity.User;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.dto.MemberDtos;
import com.harucut.workspace.enums.WorkspaceRole;
import com.harucut.workspace.service.InvitationService;
import com.harucut.workspace.service.MembershipService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.harucut.support.ApiAssertions.assertCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/*
 * S3 를 읽는 동안 트랜잭션(= DB 커넥션)을 쥐지 않는가. 쥐면 S3 가 멈췄을 때 참가자 몇 명으로 커넥션 풀이 빈다.
 * 시험 트랜잭션을 쓰지 않는다 — 있으면 늘 활성으로 보인다.
 */
@CommitsRows
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("S3 호출은 트랜잭션 밖에서 — 발행·업로드 완료·합성 접수")
class S3OutsideTransactionTest {

    @Autowired private EventSetup eventSetup;
    @Autowired private MockMvcTester mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private FrameService frameService;
    @Autowired private FrameVersionService frameVersionService;
    @Autowired private UserRepository userRepository;
    @Autowired private AssetRepository assetRepository;
    @Autowired private FrameVersionRepository frameVersionRepository;
    @Autowired private MembershipService membershipService;
    @Autowired private InvitationService invitationService;
    @MockitoBean private FileStorageService fileStorageService;
    @MockitoBean private RateLimiter rateLimiter;

    @Test
    @DisplayName("HEAD·내려받기가 불리는 순간 활성 트랜잭션이 없다")
    void s3CallsRunWithoutTransaction() {
        given(rateLimiter.tryAcquire(anyString(), anyString(), anyInt(), any())).willReturn(true);
        byte[] png = Images.png();
        UploadStubs.participantUploads(fileStorageService, png);
        List<Boolean> inTransaction = new CopyOnWriteArrayList<>();
        given(fileStorageService.head(anyString())).willAnswer(invocation -> {
            inTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
            return Optional.of(new StoredObject(png.length, "image/png"));
        });
        given(fileStorageService.downloadBytes(anyString())).willAnswer(invocation -> {
            inTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
            return png;
        });

        User operator = userRepository.save(User.localUser("op@s3-outside.test", "e", "운영자"));
        String workspaceId = eventSetup.organization(operator, "팀").workspaceId();
        // 자산 id 없이 key 로만 저장된 배경 — 발행이 자산으로 편입하며 S3 를 읽는다
        String root = S3Keys.userRoot(operator.getPublicId());
        Long frameId = frameService.createFrame(operator.getPublicId(), new FrameCreateRequest("프레임", null, root + "frames/p.png",
                FrameType.CLASSIC, null, null, new BackgroundAttributes.Image(root + "backgrounds/b.png", 1.0, null, null, null, null, null, null),
                null, List.of(), null, workspaceId)).frameId();
        FrameVersionResponse frame = frameVersionService.publish(operator.getPublicId(), frameId);
        assertThat(inTransaction).as("발행의 예전 key 편입").isNotEmpty().containsOnly(false);
        long adopted = assetRepository.count();
        inTransaction.clear();

        String slug = "s3-outside";
        String eventId = eventSetup.publishedEvent(operator, workspaceId, EventFixtures.settings("행사", slug),
                EventFixtures.publishable(frame.frameVersionId())).eventId();
        ParticipantClient client = new ParticipantClient(mvc, objectMapper, png.length);
        String token = client.activeByodSession(slug, eventId, "c");
        String runId = client.startRun(token, eventId);
        List<String> assets = client.uploadFour(token, eventId, runId);
        assertThat(inTransaction).as("업로드 완료 확인").hasSize(8).containsOnly(false);
        inTransaction.clear();

        String uri = "/api/participant/events/" + eventId + "/compose-jobs";
        assertThat(client.post(uri, token, ParticipantClient.composeBody(runId, frame.frameVersionId(), assets, "k1"))).hasStatus(202);
        assertThat(inTransaction).as("합성 접수").hasSize(4).containsOnly(false);
        assertThat(assetRepository.count()).isEqualTo(adopted + 4);

        // 회차 하나는 결과 하나 — 새 키로는 S3 도 보지 않고 거절한다
        inTransaction.clear();
        List<String> again = client.uploadFour(token, eventId, runId);
        inTransaction.clear();
        assertCode(client.post(uri, token, ParticipantClient.composeBody(runId, frame.frameVersionId(), again, "k2")), 409, "PART-009");
        assertThat(inTransaction).isEmpty();
    }

    @Test
    @DisplayName("발행이 예전 key 를 편입하는 동안 공간에서 내보낸 멤버는 발행하지 못한다 — 편집 권한을 편입 뒤에 다시 본다")
    void publishRechecksAccessAfterAdoption() {
        byte[] png = Images.png();
        User owner = userRepository.save(User.localUser("owner@s3-recheck.test", "e", "오너"));
        User designer = userRepository.save(User.localUser("designer@s3-recheck.test", "e", "디자이너"));
        String workspaceId = eventSetup.organization(owner, "팀").workspaceId();
        invitationService.accept(designer.getPublicId(), membershipService.invite(owner.getPublicId(), workspaceId,
                new MemberDtos.MemberInvitationRequest(WorkspaceRole.DESIGNER, null)).inviteToken());
        String root = S3Keys.userRoot(designer.getPublicId());
        Long frameId = frameService.createFrame(designer.getPublicId(), new FrameCreateRequest("프레임", null, root + "frames/p.png",
                FrameType.CLASSIC, null, null, new BackgroundAttributes.Image(root + "backgrounds/r.png", 1.0, null, null, null, null, null, null),
                null, List.of(), null, workspaceId)).frameId();
        AtomicBoolean removed = new AtomicBoolean();
        given(fileStorageService.head(anyString())).willReturn(Optional.of(new StoredObject(png.length, "image/png")));
        given(fileStorageService.downloadBytes(anyString())).willAnswer(invocation -> {
            if (removed.compareAndSet(false, true)) {
                membershipService.remove(owner.getPublicId(), workspaceId, designer.getPublicId());
            }
            return png;
        });

        assertCode(() -> frameVersionService.publish(designer.getPublicId(), frameId), GlobalErrorCode.NOT_FOUND);

        assertThat(removed).as("편입 도중에 내보냈다").isTrue();
        assertThat(frameVersionRepository.findAllByFrameIdOrderByVersionNoDesc(frameId)).isEmpty();
    }
}
