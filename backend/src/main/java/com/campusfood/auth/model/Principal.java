package com.campusfood.auth.model;

public record Principal(long id, String username, String displayName, Role role, Long merchantId, String sessionId) {
}
