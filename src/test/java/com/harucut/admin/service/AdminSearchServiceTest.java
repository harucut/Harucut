package com.harucut.admin.service;

import com.harucut.admin.dto.AdminSearchDtos;
import com.harucut.event.entity.Event;
import com.harucut.event.enums.EventStatus;
import com.harucut.event.repository.EventRepository;
import com.harucut.support.FixedClockConfig;
import com.harucut.user.repository.UserRepository;
import com.harucut.workspace.entity.Workspace;
import com.harucut.workspace.repository.WorkspaceMembershipRepository;
import com.harucut.workspace.repository.WorkspaceRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

@DisplayName("AdminSearchService — 단위")
class AdminSearchServiceTest {

    private final WorkspaceRepository workspaceRepository = mock(WorkspaceRepository.class);
    private final EventRepository eventRepository = mock(EventRepository.class);
    private final AdminSearchService service = new AdminSearchService(workspaceRepository, mock(WorkspaceMembershipRepository.class),
            eventRepository, mock(UserRepository.class), FixedClockConfig.at(FixedClockConfig.FIXED_NOW));

    @Test
    @DisplayName("행사 찾기: 소문자 부분 일치 패턴으로 최대 20건을 묻고, 공간을 못 찾은 행사는 공간 id·이름 없이(null) 그대로 싣는다")
    void eventWithoutWorkspace() {
        Workspace workspace = Workspace.organization("웨딩홀");
        ReflectionTestUtils.setField(workspace, "id", 10L);
        Event known = event("known", 10L);
        Event orphan = event("orphan", 11L);
        given(eventRepository.search("%ab!%c%", PageRequest.of(0, 20))).willReturn(List.of(known, orphan));
        given(workspaceRepository.findAllById(List.of(10L, 11L))).willReturn(List.of(workspace));

        List<AdminSearchDtos.EventItem> found = service.events(" Ab%C ");

        assertThat(found).extracting(AdminSearchDtos.EventItem::slug).containsExactly("known", "orphan");
        assertThat(found.get(0).workspaceId()).isEqualTo(workspace.getPublicId());
        assertThat(found.get(0).workspaceName()).isEqualTo("웨딩홀");
        assertThat(found.get(0).status()).isEqualTo(EventStatus.DRAFT);
        assertThat(found.get(0).createdAt().toLocalDateTime()).isEqualTo(LocalDateTime.of(2026, 7, 1, 0, 0));
        assertThat(found.get(1).workspaceId()).isNull();
        assertThat(found.get(1).workspaceName()).isNull();
    }

    private static Event event(String slug, Long workspaceId) {
        Event event = mock(Event.class);
        given(event.getPublicId()).willReturn("id-" + slug);
        given(event.getSlug()).willReturn(slug);
        given(event.getName()).willReturn(slug);
        given(event.getStatus()).willReturn(EventStatus.DRAFT);
        given(event.getWorkspaceId()).willReturn(workspaceId);
        given(event.getCreatedAt()).willReturn(LocalDateTime.of(2026, 7, 1, 0, 0));
        return event;
    }
}
