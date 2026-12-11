package org.rx.crawler.task.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DOM 定位标记的命名空间收口。
 *
 * <p>任务侧的既有写法是「JS 打标记 → 原生点击/读取」：先
 * {@code el.setAttribute('data-rx-jd-search-input','1')}，再用
 * {@code [data-rx-jd-search-input='1']} 定位。这个模式本身符合项目约定
 * （JS 只做定位与标记，业务交互一律走 Playwright 原生），但字面量
 * {@code data-rx-} 是一个<b>稳定、自解释、跨会话不变</b>的字符串：站点只要
 * 写一条 {@code MutationObserver} 盯 {@code attributeName.startsWith('data-rx-')}
 * 或在风控脚本里 grep 一次，就能把整条自动化链路钉死，而且不需要任何行为分析。</p>
 *
 * <p>这里不改调用点（jd/tb/aqc/price 共 100+ 处字面量），而是在浏览器层做单点收口：</p>
 * <ol>
 *   <li>按 Chrome profile 目录派生一个稳定的随机前缀（同一 profile 跨会话一致，
 *       不同 profile 自然分化，避免「每次会话都换一套」本身成为新指纹）；</li>
 *   <li>{@link #rewrite(String)} 把脚本、选择器、脚本参数里出现的 {@code data-rx-*}
 *       统一改写成该前缀，页面 DOM 上从此不再出现 {@code data-rx-} 字面量；</li>
 *   <li>改写时登记出现过的属性名，{@link #scrubScript()} 据此生成<b>精确</b>清除脚本
 *       （只删登记过的属性，不做全树扫描），供任务结束、归还浏览器前调用。</li>
 * </ol>
 *
 * <p>刻意不做的事：不在每次点击后立即清除。多个流程是「打标记 → 点击 → 再用同一标记
 * 读值校验」（如搜索框：标记 → 原生输入 → 读回验证），逐次清除会直接打断这些流程。</p>
 *
 * <p>纯 JDK、无外部依赖、可单元测试；不向页面注入任何全局或原型补丁。</p>
 */
public final class DomMarker {

    /** 调用点里写死的遗留命名空间，改写后不应再出现在页面 DOM 中。 */
    public static final String LEGACY_PREFIX = "data-rx-";

    private static final Pattern LEGACY_NAME = Pattern.compile("data-rx-[A-Za-z0-9_-]+");
    private static final int PREFIX_HEX_LENGTH = 8;

    private final String prefix;
    private final Set<String> knownNames = ConcurrentHashMap.newKeySet();

    private DomMarker(String prefix) {
        this.prefix = prefix;
    }

    /**
     * 由 Chrome user-data-dir 派生稳定前缀。同一目录 => 同一前缀。
     *
     * @param profileKey profile 目录；为空时退化成默认键，保证永不抛异常
     */
    public static DomMarker derive(String profileKey) {
        String key = profileKey == null || profileKey.isBlank() ? "rx-mimic/common" : profileKey.trim();
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256")
                    .digest(("dom-marker/" + key).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            digest = key.getBytes(StandardCharsets.UTF_8);
        }
        StringBuilder sb = new StringBuilder("data-");
        for (int i = 0; i < PREFIX_HEX_LENGTH; i++) {
            sb.append(Character.forDigit((digest[i % digest.length] & 0xFF) % 16, 16));
        }
        return new DomMarker(sb.append('-').toString());
    }

    /** 当前会话实际写入 DOM 的属性名前缀，例如 {@code data-3f9a2c71-}。 */
    public String prefix() {
        return prefix;
    }

    /**
     * 把文本里的遗留命名空间改写成当前前缀，并登记出现过的完整属性名。
     * 幂等：已经改写过的文本不含 {@code data-rx-}，原样返回。
     */
    public String rewrite(String text) {
        if (text == null || text.indexOf(LEGACY_PREFIX) < 0) {
            return text;
        }
        Matcher matcher = LEGACY_NAME.matcher(text);
        StringBuffer out = new StringBuffer(text.length() + 16);
        while (matcher.find()) {
            String legacy = matcher.group();
            String rewritten = prefix + legacy.substring(LEGACY_PREFIX.length());
            knownNames.add(rewritten);
            matcher.appendReplacement(out, Matcher.quoteReplacement(rewritten));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /**
     * 改写脚本参数里的字符串。标记属性名常以参数形式传入
     * （如 {@code nativeClickDropdownOption(browser, name, "data-rx-jd-slot-dropdown")}），
     * 只改脚本正文会漏掉这一路。
     *
     * @return 无字符串命中时返回原数组，避免无谓拷贝
     */
    public Object[] rewriteArgs(Object[] args) {
        if (args == null || args.length == 0) {
            return args;
        }
        Object[] out = null;
        for (int i = 0; i < args.length; i++) {
            if (args[i] instanceof String && ((String) args[i]).indexOf(LEGACY_PREFIX) >= 0) {
                if (out == null) {
                    out = args.clone();
                }
                out[i] = rewrite((String) args[i]);
            }
        }
        return out == null ? args : out;
    }

    /** 本会话登记过的标记属性名数量。 */
    public int knownNameCount() {
        return knownNames.size();
    }

    /**
     * 生成清除脚本：只移除本会话登记过的标记属性，返回实际移除个数。
     * 未登记过任何属性时返回空串，调用方据此跳过，避免多余的一次 evaluate。
     */
    public String scrubScript() {
        if (knownNames.isEmpty()) {
            return "";
        }
        StringBuilder names = new StringBuilder();
        for (String name : knownNames) {
            if (names.length() > 0) {
                names.append(',');
            }
            names.append('\'').append(name).append('\'');
        }
        return "return (function(){"
                + "var names=[" + names + "],removed=0;"
                + "for(var i=0;i<names.length;i++){"
                + "var name=names[i],list=document.querySelectorAll('['+name+']');"
                + "for(var j=0;j<list.length;j++){try{list[j].removeAttribute(name);removed++;}catch(e){}}"
                + "}"
                + "return removed;})();";
    }

    /** 诊断用：当前前缀 + 已登记属性名数量，不含可反推 profile 的信息。 */
    public String summary() {
        return String.format(Locale.ROOT, "prefix=%s, knownMarkers=%d", prefix, knownNames.size());
    }
}
