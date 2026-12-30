package com.harucut.event.entity;

import com.harucut.event.enums.OperationPermission;
import com.harucut.event.enums.PhotoPermission;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("EventGrant — 사진 권한·운영 권한 칸")
class EventGrantTest {

    @Test
    @DisplayName("isEmpty: 사진 권한도 운영 권한도 없을 때만 — 한쪽이라도 있으면 행을 둔다")
    void isEmpty() {
        EventGrant grant = new EventGrant(1L, 2L, Set.of(), 3L);
        assertThat(grant.isEmpty()).isTrue();

        grant.replaceOperations(EnumSet.of(OperationPermission.MANAGE_BOOTH));
        assertThat(grant.isEmpty()).isFalse();
        grant.replaceOperations(Set.of());
        assertThat(grant.isEmpty()).isTrue();

        grant.replace(EnumSet.of(PhotoPermission.VIEW_PHOTOS));
        assertThat(grant.isEmpty()).isFalse();
        grant.replaceOperations(EnumSet.of(OperationPermission.MANAGE_BOOTH));
        assertThat(grant.isEmpty()).isFalse();
    }

    @Test
    @DisplayName("replace: 준 집합으로 통째로 바꾼다 — 빈 집합이면 사진 권한이 없어진다")
    void replace() {
        EventGrant grant = new EventGrant(1L, 2L, PhotoPermission.all(), null);
        grant.replace(EnumSet.of(PhotoPermission.VIEW_PHOTOS));
        assertThat(grant.getPermissions()).containsExactly(PhotoPermission.VIEW_PHOTOS);
        grant.replace(Set.of());
        assertThat(grant.getPermissions()).isEmpty();
    }

    @Test
    @DisplayName("merge: 이미 받은 권한에 더한다(줄이지 않는다) — 비어 있던 행에도 더해진다")
    void merge() {
        EventGrant grant = new EventGrant(1L, 2L, EnumSet.of(PhotoPermission.VIEW_PHOTOS, PhotoPermission.DELETE_PHOTOS), null);
        grant.merge(EnumSet.of(PhotoPermission.VIEW_PHOTOS, PhotoPermission.DOWNLOAD_PHOTOS));
        assertThat(grant.getPermissions()).containsExactlyInAnyOrder(
                PhotoPermission.VIEW_PHOTOS, PhotoPermission.DELETE_PHOTOS, PhotoPermission.DOWNLOAD_PHOTOS);

        EventGrant empty = new EventGrant(1L, 2L, Set.of(), null);
        empty.merge(EnumSet.of(PhotoPermission.BULK_DOWNLOAD));
        assertThat(empty.getPermissions()).containsExactly(PhotoPermission.BULK_DOWNLOAD);
        empty.merge(Set.of());
        assertThat(empty.getPermissions()).containsExactly(PhotoPermission.BULK_DOWNLOAD);
    }
}
