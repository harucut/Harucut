package com.harucut.support;

import com.harucut.entitlement.repository.EntitlementRepository;
import com.harucut.event.dto.EventPatchRequest;
import com.harucut.event.dto.EventResponse;
import com.harucut.event.dto.EventSettings;
import com.harucut.event.service.EventService;
import com.harucut.frame.dto.FrameVersionResponse;
import com.harucut.frame.service.FrameService;
import com.harucut.frame.service.FrameVersionService;
import com.harucut.storage.util.S3Keys;
import com.harucut.user.entity.User;
import com.harucut.workspace.repository.WorkspaceRepository;
import com.harucut.workspace.service.WorkspaceService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.Map;

/**
 * 통합 시험의 행사 준비 — 「조직 공간 + 이용권 → 프레임 발행 → 행사 생성·설정·게시」를 진짜 서비스로 밟는다.
 * 시험이 보려는 것이 이 준비 자체가 아닐 때 쓴다(준비 과정을 단언하는 시험은 서비스를 직접 부른다).
 * 시험 소스의 빈이라 @SpringBootTest 문맥에만 실린다. 부르는 시험의 트랜잭션 안에서 돈다.
 */
@Component
@RequiredArgsConstructor
public class EventSetup {

    private final WorkspaceService workspaceService;
    private final WorkspaceRepository workspaceRepository;
    private final EntitlementRepository entitlementRepository;
    private final FrameService frameService;
    private final FrameVersionService frameVersionService;
    private final EventService eventService;
    private final ObjectMapper objectMapper;

    /** 조직 공간 — workspaceId 는 public id, id 는 DB id */
    public record Org(String workspaceId, Long id) {
    }

    /** owner 가 OWNER 인 조직 공간과 넉넉한 이용권({@link TestEntitlements#grant}) — 게시·합성·묶음에 이용권이 필요하다 */
    public Org organization(User owner, String name) {
        String workspaceId = workspaceService.createOrganization(owner.getPublicId(), name).workspaceId();
        Org org = new Org(workspaceId, workspaceRepository.findByPublicId(workspaceId).orElseThrow().getId());
        TestEntitlements.grant(entitlementRepository, org.id());
        return org;
    }

    /** 그 공간의 CLASSIC 프레임 「프레임」을 만들어 발행한다 */
    public FrameVersionResponse publishedFrame(User owner, String workspaceId) {
        return publishedFrame(owner, workspaceId, "프레임");
    }

    public FrameVersionResponse publishedFrame(User owner, String workspaceId, String title) {
        Long frameId = frameService.createFrame(owner.getPublicId(),
                FrameFixtures.classic(title, S3Keys.userRoot(owner.getPublicId()) + "frames/p.png", workspaceId)).frameId();
        return frameVersionService.publish(owner.getPublicId(), frameId);
    }

    /** 행사를 만들고 patch 를 설정에 넣은 뒤 게시한다 — patch 는 보통 {@link EventFixtures#publishable} */
    public EventResponse publishedEvent(User owner, String workspaceId, EventSettings settings, Map<String, Object> patch) {
        EventResponse created = eventService.create(owner.getPublicId(), workspaceId, settings);
        eventService.patch(owner.getPublicId(), created.eventId(),
                new EventPatchRequest(created.settingsVersion(), objectMapper.valueToTree(patch)));
        return eventService.publish(owner.getPublicId(), created.eventId());
    }

    /** 설정 PATCH 에 필드 하나를 더한 사본 — 예: with(EventFixtures.publishable(id), "boothEnabled", true) */
    public static Map<String, Object> with(Map<String, Object> patch, String key, Object value) {
        Map<String, Object> copy = new HashMap<>(patch);
        copy.put(key, value);
        return copy;
    }
}
