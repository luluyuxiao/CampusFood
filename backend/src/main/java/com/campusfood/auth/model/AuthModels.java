package com.campusfood.auth.model;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;

public final class AuthModels {
    private static final String USERNAME = "[a-zA-Z0-9_]{3,32}";

    private AuthModels() {
    }

    public enum Portal { USER, ADMIN }

    public record Register(@NotBlank @Pattern(regexp = USERNAME) String username,
                           @NotBlank @Size(min = 8, max = 72) String password,
                           @NotBlank @Size(max = 40) String displayName) {
    }

    public record Login(@NotBlank @Pattern(regexp = USERNAME) String username,
                        @NotBlank @Size(max = 72) String password, Portal portal) {
    }

    public record ProfileInput(@NotBlank @Size(max = 40) String displayName) {
    }

    public record Profile(long id, String username, String displayName, Role role, Long merchantId) {
        public static Profile from(Principal principal) {
            return new Profile(principal.id(), principal.username(), principal.displayName(), principal.role(), principal.merchantId());
        }
    }

    public record LoginResult(String accessToken, Instant expiresAt, Profile user) {
    }

    public record WsTicket(String ticket) {
    }

    public record CreateEmployee(@NotBlank @Pattern(regexp = USERNAME) String username,
                                 @NotBlank @Size(min = 8, max = 72) String password,
                                 @NotBlank @Size(max = 40) String displayName, @NotNull Role role) {
    }

    public record UpdateEmployee(@NotBlank @Size(max = 40) String displayName, @NotNull Role role,
                                 @NotNull Boolean enabled, @Size(min = 8, max = 72) String password) {
    }

    public record Employee(long id, String username, String displayName, Role role, boolean enabled) {
    }

    public record Account(long id, String username, String passwordHash, String displayName,
                   Role role, Long merchantId, boolean enabled, long authVersion) {
        public Principal principal(String sessionId) {
            return new Principal(id, username, displayName, role, merchantId, sessionId);
        }
    }
}
