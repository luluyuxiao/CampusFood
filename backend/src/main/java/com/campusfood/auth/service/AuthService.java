package com.campusfood.auth.service;

import com.campusfood.auth.mapper.AuthMapper;
import com.campusfood.auth.model.AuthModels.*;
import com.campusfood.auth.model.Principal;
import com.campusfood.auth.model.Role;
import com.campusfood.common.DomainException;
import com.campusfood.common.RedisKeys;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class AuthService {
    private static final String ISSUER = "campusfood";
    private final AuthMapper accounts;
    private final StringRedisTemplate redis;
    private final BCryptPasswordEncoder passwords;
    private final Clock clock;
    private final SecretKey signingKey;
    private final JwtParser parser;
    private final Duration ttl;
    private final String dummyHash;

    public AuthService(AuthMapper accounts, StringRedisTemplate redis, BCryptPasswordEncoder passwords, Clock clock,
                       @Value("${campusfood.auth.secret}") String secret, @Value("${campusfood.auth.ttl}") Duration ttl) {
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32 || ttl.compareTo(Duration.ofMinutes(1)) < 0) {
            throw new IllegalArgumentException("JWT_SECRET 至少需要 32 字节，AUTH_TTL 至少需要 1 分钟");
        }
        this.accounts = accounts;
        this.redis = redis;
        this.passwords = passwords;
        this.clock = clock;
        this.ttl = ttl;
        this.signingKey = Keys.hmacShaKeyFor(keyBytes);
        this.parser = Jwts.parser().verifyWith(signingKey).requireIssuer(ISSUER)
                .clock(() -> Date.from(clock.instant())).build();
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
    }

    public LoginResult register(Register input) {
        String username = normalizeUsername(input.username());
        try {
            accounts.insertUser(username, checkedHash(passwords, input.password()), input.displayName().strip());
        } catch (DuplicateKeyException exception) {
            throw DomainException.conflict("USERNAME_IN_USE", "这个用户名已被注册");
        }
        return issue(accounts.userByUsername(username), Portal.USER);
    }

    public LoginResult login(Login input) {
        Portal portal = input.portal() == null ? Portal.USER : input.portal();
        String username = normalizeUsername(input.username());
        Account account = portal == Portal.USER ? accounts.userByUsername(username) : accounts.employeeByUsername(username);
        String hash = account == null ? dummyHash : account.passwordHash();
        boolean valid = !tooLong(input.password()) && passwords.matches(input.password(), hash);
        if (!valid || account == null || !account.enabled()) {
            throw DomainException.unauthorized("用户名或密码错误，或账号已停用");
        }
        return issue(account, portal);
    }

    public Principal authenticate(String token) {
        Claims claims;
        String sessionId;
        long accountId;
        Portal portal;
        try {
            // JWT 负责验签与到期判断，角色和停用状态由当前数据库记录决定。
            claims = parser.parseSignedClaims(token).getPayload();
            if (claims.getExpiration() == null) {
                throw new IllegalArgumentException("Expiration required");
            }
            sessionId = UUID.fromString(claims.getId()).toString();
            accountId = Long.parseLong(claims.getSubject());
            portal = Portal.valueOf(claims.get("portal", String.class));
        } catch (JwtException | IllegalArgumentException | NullPointerException exception) {
            throw DomainException.unauthorized("登录已过期或凭据无效，请重新登录");
        }
        Session session = readSession(sessionId);
        if (session.portal() != portal || session.accountId() != accountId) {
            throw DomainException.unauthorized("登录会话无效");
        }
        return currentPrincipal(sessionId, session);
    }

    public Principal authenticateSession(String sessionId) {
        return currentPrincipal(sessionId, readSession(sessionId));
    }

    public void logout(Principal principal) {
        sessionRedis(() -> redis.delete(RedisKeys.session(principal.sessionId())));
    }

    public Profile updateProfile(Principal principal, ProfileInput input) {
        if (principal.role() == Role.USER) {
            accounts.updateUserName(principal.id(), input.displayName().strip());
        } else {
            accounts.updateEmployeeName(principal.merchantId(), principal.id(), input.displayName().strip());
        }
        return Profile.from(authenticateSession(principal.sessionId()));
    }

    public WsTicket issueWsTicket(Principal principal) {
        String ticket = UUID.randomUUID().toString();
        sessionRedis(() -> {
            redis.opsForValue().set(RedisKeys.webSocketTicket(ticket), principal.sessionId(), Duration.ofSeconds(25));
            return null;
        });
        return new WsTicket(ticket);
    }

    public Principal consumeWsTicket(String ticket) {
        String normalized;
        try {
            normalized = UUID.fromString(ticket).toString();
        } catch (IllegalArgumentException | NullPointerException exception) {
            throw DomainException.unauthorized("实时连接凭据无效");
        }
        String sessionId = sessionRedis(() -> redis.opsForValue().getAndDelete(RedisKeys.webSocketTicket(normalized)));
        if (sessionId == null) {
            throw DomainException.unauthorized("实时连接凭据已失效");
        }
        return authenticateSession(sessionId);
    }

    private LoginResult issue(Account account, Portal portal) {
        Instant now = clock.instant();
        Instant expiry = now.plus(ttl).truncatedTo(ChronoUnit.SECONDS);
        String sessionId = UUID.randomUUID().toString();
        String token = Jwts.builder().issuer(ISSUER).subject(Long.toString(account.id())).id(sessionId)
                .claim("portal", portal.name()).issuedAt(Date.from(now)).expiration(Date.from(expiry))
                .signWith(signingKey, Jwts.SIG.HS256).compact();
        String value = portal.name() + ":" + account.id() + ":" + account.authVersion();
        sessionRedis(() -> {
            redis.opsForValue().set(RedisKeys.session(sessionId), value, Duration.between(now, expiry));
            return null;
        });
        return new LoginResult(token, expiry, Profile.from(account.principal(sessionId)));
    }

    private Session readSession(String id) {
        String value = sessionRedis(() -> redis.opsForValue().get(RedisKeys.session(id)));
        if (value == null) {
            throw DomainException.unauthorized("登录会话已结束，请重新登录");
        }
        try {
            String[] fields = value.split(":", -1);
            return new Session(Portal.valueOf(fields[0]), Long.parseLong(fields[1]), Long.parseLong(fields[2]));
        } catch (IllegalArgumentException | IndexOutOfBoundsException exception) {
            throw DomainException.unauthorized("登录会话无效");
        }
    }

    private Principal currentPrincipal(String sessionId, Session session) {
        Account account = session.portal() == Portal.USER
                ? accounts.userById(session.accountId()) : accounts.employeeById(session.accountId());
        if (account == null || !account.enabled() || account.authVersion() != session.authVersion()) {
            throw DomainException.unauthorized("账号权限或凭据已变化，请重新登录");
        }
        return account.principal(sessionId);
    }

    static String checkedHash(BCryptPasswordEncoder passwords, String password) {
        if (password.isBlank() || password.length() < 8 || tooLong(password)) {
            throw DomainException.badRequest("INVALID_PASSWORD", "密码至少 8 个字符，且最多 72 个 UTF-8 字节");
        }
        return passwords.encode(password);
    }

    private static boolean tooLong(String password) {
        return password.getBytes(StandardCharsets.UTF_8).length > 72;
    }

    static String normalizeUsername(String username) {
        return username.toLowerCase(Locale.ROOT);
    }

    private <T> T sessionRedis(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (DataAccessException exception) {
            throw DomainException.unavailable("SESSION_UNAVAILABLE", "会话服务暂不可用，请稍后重试");
        }
    }

    private record Session(Portal portal, long accountId, long authVersion) {
    }
}
