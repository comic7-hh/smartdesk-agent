package com.smartdesk.agent.rag.model;

import java.util.List;

/**
 * 知识库文档可见性 & 用户角色权限等级（支持 SQL 级 ACL 硬隔离）
 * 等级顺序：PUBLIC(0) < CUSTOMER(1) < INTERNAL_AGENT(2) < ADMIN(3)
 */
public enum VisibilityRole {
    PUBLIC(0),
    CUSTOMER(1),
    INTERNAL_AGENT(2),
    ADMIN(3);

    private final int level;

    VisibilityRole(int level) {
        this.level = level;
    }

    public int getLevel() {
        return level;
    }

    /**
     * 解析字符串角色，无法识别时降级为最低权限 PUBLIC（安全兜底）
     */
    public static VisibilityRole fromStringOrDefault(String role, VisibilityRole fallback) {
        if (role == null || role.isBlank()) {
            return fallback;
        }
        try {
            return VisibilityRole.valueOf(role.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }

    /**
     * 根据当前用户角色，推导其允许检索的所有文档可见性集合
     */
    public List<String> allowedDocumentRoles() {
        return java.util.Arrays.stream(values())
                .filter(r -> r.level <= this.level)
                .map(Enum::name)
                .toList();
    }
}
