package com.campusfood.auth;

public record Principal(long id, String username, String displayName, Role role, Long merchantId, String sessionId) {
}
