package com.harucut.workspace.enums;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

public enum WorkspaceRole {
    OWNER, ADMIN, DESIGNER, VIEWER,
    // 담당 운영자 — 공간 전체 권한은 없고 배정받은 행사·프로젝트만 운영한다(ADR-0009 §3)
    OPERATOR;

    /** 공간 전체를 관리하는 역할 — OWNER·ADMIN. OPERATOR 는 들어 있지 않다 */
    public static final Set<WorkspaceRole> ADMINS = Collections.unmodifiableSet(EnumSet.of(OWNER, ADMIN));

    /** 프레임·자산·초안을 만들고 고치는 역할 — OWNER·ADMIN·DESIGNER */
    public static final Set<WorkspaceRole> DESIGNERS = Collections.unmodifiableSet(EnumSet.of(OWNER, ADMIN, DESIGNER));

    /** 행사·프로젝트를 운영할 수 있는 역할 — OWNER·ADMIN 과 담당 운영자(OPERATOR) */
    public static final Set<WorkspaceRole> OPERATORS = Collections.unmodifiableSet(EnumSet.of(OWNER, ADMIN, OPERATOR));

    /** 모든 역할 — 멤버이기만 하면 된다 */
    public static final Set<WorkspaceRole> ALL = Collections.unmodifiableSet(EnumSet.allOf(WorkspaceRole.class));
}
