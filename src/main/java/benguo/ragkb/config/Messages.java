package benguo.ragkb.config;

import lombok.RequiredArgsConstructor;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Locale;

/**
 * 多语言文案取词工具。
 *
 * <p>语言由 {@link LocaleContextHolder} 决定：Spring Boot 默认用
 * {@code AcceptHeaderLocaleResolver} 按请求头 {@code Accept-Language} 解析。
 * SSE 等无法自定义请求头的接口由 Controller 用 {@link #localeOf(String)} 显式指定，
 * 异步任务则需在提交前把 Locale 捕获下传，避免 ThreadLocal 丢失。</p>
 */
@Component
@RequiredArgsConstructor
public class Messages {

    /** 支持英文与简体中文，其余语言一律回落中文（messages.properties 默认包） */
    private static final Locale ENGLISH = Locale.ENGLISH;

    private final MessageSource messageSource;

    /** 按当前请求语言取词条 */
    public String get(String key, Object... args) {
        return get(LocaleContextHolder.getLocale(), key, args);
    }

    /** 按指定语言取词条（异步任务、响应式流等已脱离请求线程的场景使用） */
    public String get(Locale locale, String key, Object... args) {
        return messageSource.getMessage(key, args, locale == null ? Locale.getDefault() : locale);
    }

    /** 当前请求是否为英文；提示词、标题语言等需要按语言分支的地方使用 */
    public static boolean isEnglish(Locale locale) {
        return locale != null && "en".equalsIgnoreCase(locale.getLanguage());
    }

    /**
     * 解析显式传入的语言标记（如 SSE 的 {@code lang=en}）。
     * 为空时回落到当前请求语言，无法识别时也回落到请求语言。
     */
    public static Locale localeOf(String lang) {
        if (!StringUtils.hasText(lang)) {
            return LocaleContextHolder.getLocale();
        }
        if (lang.toLowerCase(Locale.ROOT).startsWith("en")) {
            return ENGLISH;
        }
        if (lang.toLowerCase(Locale.ROOT).startsWith("zh")) {
            return Locale.SIMPLIFIED_CHINESE;
        }
        return LocaleContextHolder.getLocale();
    }
}
