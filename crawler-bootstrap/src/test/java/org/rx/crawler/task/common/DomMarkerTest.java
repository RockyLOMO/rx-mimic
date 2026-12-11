package org.rx.crawler.task.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DOM 定位标记命名空间收口的纯单元测试（不启动浏览器）。
 */
public class DomMarkerTest {

    @Test
    public void prefixShouldBeStablePerProfileAndDifferAcrossProfiles() {
        String a1 = DomMarker.derive("D:/profiles/common").prefix();
        String a2 = DomMarker.derive("D:/profiles/common").prefix();
        String b = DomMarker.derive("D:/profiles/other").prefix();

        assertEquals(a1, a2, "同一 profile 必须跨会话保持同一前缀，否则每次换名本身就是新指纹");
        assertNotEquals(a1, b, "不同 profile 应自然分化");
        assertTrue(a1.startsWith("data-") && a1.endsWith("-"), "前缀必须是合法属性名前缀: " + a1);
        assertFalse(a1.contains(DomMarker.LEGACY_PREFIX), "前缀里不能再带遗留命名空间");
    }

    @Test
    public void blankProfileKeyShouldFallBackInsteadOfThrowing() {
        assertEquals(DomMarker.derive(null).prefix(), DomMarker.derive("  ").prefix());
    }

    @Test
    public void rewriteShouldReplaceEveryLegacyNamespaceOccurrence() {
        DomMarker marker = DomMarker.derive("common");
        String selector = "[data-rx-jd-media-dropdown='1'],[data-rx-jd-media-input='1']";

        String rewritten = marker.rewrite(selector);

        assertFalse(rewritten.contains(DomMarker.LEGACY_PREFIX), "改写后不得残留 data-rx-");
        assertTrue(rewritten.contains(marker.prefix() + "jd-media-dropdown"));
        assertTrue(rewritten.contains(marker.prefix() + "jd-media-input"));
        assertEquals(2, marker.knownNameCount());
    }

    @Test
    public void rewriteShouldCoverScriptBodyIncludingAttributeNameLiterals() {
        DomMarker marker = DomMarker.derive("common");
        String script = "var attr='data-rx-tb-picker-day';"
                + "Array.from(document.querySelectorAll('['+attr+']')).forEach(e=>e.removeAttribute(attr));"
                + "el.setAttribute('data-rx-tb-picker-day','1');return true;";

        String rewritten = marker.rewrite(script);

        assertFalse(rewritten.contains(DomMarker.LEGACY_PREFIX));
        assertTrue(rewritten.contains("var attr='" + marker.prefix() + "tb-picker-day'"));
        assertEquals(1, marker.knownNameCount(), "同一属性名出现多次只登记一次");
    }

    @Test
    public void rewriteShouldBeIdempotent() {
        DomMarker marker = DomMarker.derive("common");
        String once = marker.rewrite("[data-rx-jd-search-input='1']");

        assertSame(once, marker.rewrite(once), "已改写的文本应原样返回，不做无谓拷贝");
    }

    @Test
    public void rewriteShouldLeaveUnrelatedTextUntouched() {
        DomMarker marker = DomMarker.derive("common");
        String text = "[data-v-1234='1'],#app .list > li";

        assertSame(text, marker.rewrite(text));
        assertEquals(0, marker.knownNameCount());
    }

    @Test
    public void rewriteArgsShouldRewriteOnlyStringArgsThatCarryTheNamespace() {
        DomMarker marker = DomMarker.derive("common");
        Object[] args = new Object[] { "data-rx-jd-slot-dropdown", 42, null };

        Object[] rewritten = marker.rewriteArgs(args);

        assertEquals(marker.prefix() + "jd-slot-dropdown", rewritten[0]);
        assertEquals(42, rewritten[1]);
        assertEquals(null, rewritten[2]);
        assertEquals(1, marker.knownNameCount());
    }

    @Test
    public void rewriteArgsShouldReturnSameArrayWhenNothingMatches() {
        DomMarker marker = DomMarker.derive("common");
        Object[] args = new Object[] { "plain", 1 };

        assertSame(args, marker.rewriteArgs(args));
        assertSame(null, marker.rewriteArgs(null));
    }

    @Test
    public void scrubScriptShouldOnlyRemoveRegisteredNames() {
        DomMarker marker = DomMarker.derive("common");
        assertEquals("", marker.scrubScript(), "没登记过标记时不应多发一次 evaluate");

        marker.rewrite("[data-rx-jd-next-page='1']");
        String script = marker.scrubScript();

        assertTrue(script.contains("'" + marker.prefix() + "jd-next-page'"));
        assertTrue(script.contains("removeAttribute"));
        assertFalse(script.contains(DomMarker.LEGACY_PREFIX), "清除脚本本身不能再带遗留命名空间");
    }
}
