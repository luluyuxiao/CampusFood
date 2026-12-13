package com.campusfood.auth;

import com.campusfood.auth.model.Principal;
import com.campusfood.auth.model.Role;
import com.campusfood.common.DomainException;

public final class RequestUser {
    private static final ThreadLocal<Principal> CURRENT = new ThreadLocal<>();

    private RequestUser() {
    }

    static void bind(Principal principal) {
        CURRENT.set(principal);
    }

    static void clear() {
        CURRENT.remove();
    }

    public static Principal require() {
        Principal principal = CURRENT.get();
        if (principal == null) {
            throw DomainException.unauthorized("请先登录");
        }
        return principal;
    }

    public static Principal user() {
        Principal principal = require();
        if (principal.role() != Role.USER) {
            throw DomainException.forbidden();
        }
        return principal;
    }

    public static Principal staff() {
        Principal principal = require();
        if (principal.role() == Role.USER || principal.merchantId() == null) {
            throw DomainException.forbidden();
        }
        return principal;
    }

    public static Principal admin() {
        Principal principal = staff();
        if (principal.role() != Role.ADMIN) {
            throw DomainException.forbidden();
        }
        return principal;
    }
}
