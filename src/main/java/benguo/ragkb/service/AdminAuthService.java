package benguo.ragkb.service;

import benguo.ragkb.config.Messages;
import benguo.ragkb.config.UnauthorizedException;
import benguo.ragkb.entity.AdminUser;
import benguo.ragkb.repository.AdminUserRepository;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 轻量级管理用户认证服务：登录校验、内存令牌会话、自动清理过期会话、默认管理员种子。
 *
 * <p>不引入 Sa-Token / Spring Security 等第三方依赖（考虑离线构建与功能面复杂度），
 * 令牌以随机 UUID 存于内存 {@link ConcurrentHashMap}，随进程生命周期存在；服务重启需重新登录。
 * 密码采用「随机盐 + SHA-256」散列存储，不落明文。</p>
 *
 * <p>默认管理员账号由配置 rag.admin.username / rag.admin.password 决定；当表内没有任何账号时，
 * 启动自动创建该账号作为初始管理员，避免首次部署无法进入管理功能。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminAuthService {

    private static final SecureRandom RANDOM = new SecureRandom();

    /** 默认令牌有效期：未配置 rag.admin.token-ttl-ms 时使用 8 小时 */
    private static final long DEFAULT_TOKEN_TTL_MS = 8L * 60 * 60 * 1000;

    private final AdminUserRepository userRepository;
    private final Messages messages;

    /** 默认管理员登录名（rag.admin.username，缺省 admin） */
    @Value("${rag.admin.username:admin}")
    private String defaultUsername;

    /** 默认管理员初始密码（rag.admin.password，缺省 admin123） */
    @Value("${rag.admin.password:admin123}")
    private String defaultPassword;

    /** 令牌有效期毫秒（rag.admin.token-ttl-ms，缺省 0 表示用默认 8 小时） */
    @Value("${rag.admin.token-ttl-ms:0}")
    private long tokenTtlMs;

    private long effectiveTtlMs() {
        return tokenTtlMs > 0 ? tokenTtlMs : DEFAULT_TOKEN_TTL_MS;
    }

    // 令牌 -> 用户名；到期时间随条目一起用内部 Session 记录，而非依赖 Map 结构
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor();

    private static final class Session {
        final String username;
        final long expireAt;
        Session(String username, long expireAt) { this.username = username; this.expireAt = expireAt; }
    }

    /** 登录：校验用户名与密码，成功签发令牌。不存在或不匹配返回 null。 */
    public Map<String, Object> login(String username, String password) {
        if (username == null || password == null || password.isEmpty()) {
            return null;
        }
        AdminUser user = userRepository.findByUsername(username.trim()).orElse(null);
        if (user == null || !verify(password, user.getPasswordHash())) {
            return null;
        }
        // 签发新令牌并清理该用户旧的会话条目
        String token = UUID.randomUUID().toString().replace("-", "");
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(e -> e.getValue().username.equals(user.getUsername()));
        sessions.put(token, new Session(user.getUsername(), now + effectiveTtlMs()));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("token", token);
        m.put("username", user.getUsername());
        m.put("displayName", user.getDisplayName() == null ? user.getUsername() : user.getDisplayName());
        m.put("expireAt", now + effectiveTtlMs());
        return m;
    }

    /** 校验令牌：有效返回用户名，无效/过期返回 null。 */
    public String authenticate(String token) {
        if (token == null || token.isEmpty()) return null;
        Session s = sessions.get(token);
        if (s == null) return null;
        if (System.currentTimeMillis() > s.expireAt) {
            sessions.remove(token);
            return null;
        }
        return s.username;
    }

    /** 退出登录：使令牌失效。 */
    public boolean logout(String token) {
        return token != null && sessions.remove(token) != null;
    }

    /**
     * 修改指定管理员的密码：校验原密码一致后更新散列。
     * 校验类问题抛 {@link IllegalArgumentException}（HTTP 400），不触发前端的 401 重登流程。
     */
    public void changePassword(String username, String oldPassword, String newPassword) {
        if (username == null || username.isBlank()) {
            throw new UnauthorizedException(messages.get("auth.password.login-required"));
        }
        AdminUser user = userRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException(messages.get("auth.password.old-wrong")));
        if (oldPassword == null || !verify(oldPassword, user.getPasswordHash())) {
            throw new IllegalArgumentException(messages.get("auth.password.old-wrong"));
        }
        if (newPassword == null || newPassword.length() < 6) {
            throw new IllegalArgumentException(messages.get("auth.password.too-short"));
        }
        if (newPassword.equals(oldPassword)) {
            throw new IllegalArgumentException(messages.get("auth.password.same-as-old"));
        }
        user.setPasswordHash(hash(newPassword, randomSalt()));
        userRepository.save(user);
        log.info("管理员 {} 已修改密码", username);
    }

    // ---- 密码散列 ----
    private static String hash(String password, String salt) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((salt + "#" + password).getBytes(StandardCharsets.UTF_8));
            return salt + ":" + HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("密码散列失败", e);
        }
    }

    private static boolean verify(String password, String stored) {
        if (stored == null || !stored.contains(":")) return false;
        String salt = stored.substring(0, stored.indexOf(':'));
        return hash(password, salt).equals(stored);
    }

    /** 启动时：表里无任何账号则创建默认管理员；并启动过期会话清理线程。 */
    @PostConstruct
    public void init() {
        try {
            if (userRepository.count() == 0) {
                String salt = randomSalt();
                AdminUser u = new AdminUser();
                u.setUsername(defaultUsername.trim());
                u.setPasswordHash(hash(defaultPassword, salt));
                u.setDisplayName("管理员");
                userRepository.save(u);
                log.info("已创建默认管理员账号：{}（请在首次登录后尽快修改密码）", u.getUsername());
            }
        } catch (Exception e) {
            log.warn("初始化默认管理员失败（不影响启动，可自行往 admin_user 表插入账号）: {}", e.getMessage());
        }
        cleaner.scheduleAtFixedRate(this::cleanupExpired, 5, 60, TimeUnit.SECONDS);
    }

    private void cleanupExpired() {
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(e -> e.getValue().expireAt <= now);
    }

    private static String randomSalt() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }
}