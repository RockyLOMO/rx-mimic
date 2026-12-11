package org.rx.crawler.tool;

import org.rx.core.Extends;
import org.rx.core.Strings;
import org.rx.crawler.dto.BrowserWindowRect;
import org.rx.crawler.service.BrowserType;
import org.rx.crawler.service.impl.ApiConfigureScriptExecutor;
import org.rx.crawler.service.impl.WebBrowser;
import org.rx.crawler.service.impl.WebBrowserConfig;
import org.rx.crawler.task.common.BrowserPreflightResult;
import org.rx.crawler.task.common.BrowserPreflightService;
import org.rx.crawler.task.common.ChromeProfilePaths;
import org.rx.crawler.task.common.CrawlEntryOptions;
import org.rx.crawler.task.common.DomMarker;
import org.rx.crawler.task.common.SannysoftFingerprintEvaluator;
import org.rx.crawler.task.common.StealthSelfAudit;
import org.rx.net.http.HttpClientCookieJar;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 本机一次性 bot 检查验证。
 *
 * <p>只打开 bot.sannysoft.com 并跑本地自检，<b>不访问京东/淘宝</b>，不触发任何业务任务。
 * 用于验证「有头模式不再注入 chrome-fingerprint.js」+「data-rx-* 已被 DomMarker 收口」之后，
 * 静态指纹与本地自检是否仍然全绿。</p>
 *
 * <p>默认用一次性 profile（target/verify-profile），不碰登录用的 common profile。
 * 传 profileName 则改用真实 profile（更贴近生产，但会写入 sannysoft 历史）。</p>
 */
public class BotCheckVerifier {

    public static void main(String[] args) {
        int code = 1;
        try {
            code = run(args);
        } catch (Throwable e) {
            System.err.println("[ERROR] 验证运行异常: " + e);
            e.printStackTrace();
        }
        System.exit(code);
    }

    static int run(String[] args) throws Exception {
        String profileArg = args != null && args.length > 0 ? args[0] : null;
        Path profileDir = Strings.isEmpty(profileArg)
                ? Paths.get("target", "verify-profile").toAbsolutePath().normalize()
                : ChromeProfilePaths.profileDir(System.getProperty("app.custom.chrome.profileBasePath"), profileArg);
        Files.createDirectories(profileDir);

        System.out.println("================================================================================");
        System.out.println("                     rx-mimic 本机 bot 检查验证");
        System.out.println("================================================================================");
        System.out.println("Profile : " + profileDir);
        System.out.println("目标    : 只访问 bot.sannysoft.com，不访问京东/淘宝");
        System.out.println("================================================================================");

        // 与生产 application.yml 的 app.browser 保持一致：
        // fingerprintEnabled=true 决定 isHeadless() 读 fingerprintHeadless（false=有头真机）；
        // fingerprintHeadedEnabled=false 是本次改动的新默认值（有头不再注入指纹脚本）。
        WebBrowserConfig config = new WebBrowserConfig();
        config.setHeadless(false);
        config.setFingerprintEnabled(true);
        config.setFingerprintHeadless(false);
        config.setFingerprintHeadedEnabled(false);
        config.setFingerprintDiagnostics(false);
        config.setCookieJar(HttpClientCookieJar.memory());
        config.setConfigureScriptExecutorType(ApiConfigureScriptExecutor.class.getName());
        config.setProfileDataPath(profileDir.toString());
        config.setDownloadPath(profileDir.resolve("downloads").toString());
        config.setWindowRectangle(new BrowserWindowRect(0, 0, -1, -1));
        config.setPlaywrightChannel("chrome");
        config.setHumanInputEnabled(true);

        boolean preloadSkipped = false;
        boolean preflightPassed = false;
        boolean selfAuditPassed = false;
        boolean markerRewritten = false;
        boolean noLegacyMarker = false;
        boolean scrubbed = false;

        WebBrowser browser = null;
        try {
            System.out.println("[INFO] 启动真实 Chrome (channel=chrome, headed)...");
            browser = new WebBrowser(config, BrowserType.CHROME);
            browser.maximize();
            browser.focus();

            // ---- 1. 有头模式是否真的没注入 chrome-fingerprint.js ----
            preloadSkipped = !readFingerprintRegistered(browser);
            System.out.println("[CHECK] 有头模式未注入 chrome-fingerprint.js : " + (preloadSkipped ? "PASS" : "FAIL"));

            // ---- 2. Sannysoft 静态指纹 + 本地自检（走真实 preflight 链路） ----
            CrawlEntryOptions options = new CrawlEntryOptions();
            options.setProfileName(ChromeProfilePaths.DEFAULT_PROFILE_NAME);
            options.setPreflightEnabled(true);
            options.setPreflightStrict(true);
            options.setForcePreflight(true);
            options.setPreflightCacheMinutes(0);
            options.setPreflightUrl(SannysoftFingerprintEvaluator.DEFAULT_URL);
            options.setInitialPageTimeoutSeconds(60);

            System.out.println("[INFO] 打开 " + SannysoftFingerprintEvaluator.DEFAULT_URL + " ...");
            BrowserPreflightResult result = new BrowserPreflightService().check(browser, options, true);
            preflightPassed = result.isPassed();
            Map<String, Object> diag = result.getDiagnostics();
            System.out.println("[CHECK] Sannysoft + 自检 preflight : " + (preflightPassed ? "PASS" : "FAIL")
                    + (preflightPassed ? "" : "  reason=" + result.getMessage()));
            printDiagnostics(diag);

            // ---- 3. 单独再跑一次本地自检，打印逐项报告 ----
            Map<String, Object> audit = StealthSelfAudit.run(browser);
            selfAuditPassed = Boolean.TRUE.equals(audit.get("passed"));
            System.out.println();
            System.out.println(audit.get("report"));

            // ---- 4. DomMarker 在真实浏览器里是否真的收口 ----
            String expectedPrefix = DomMarker.derive(config.getProfileDataPath()).prefix();
            browser.executeScript("document.body.setAttribute('data-rx-verify-marker','1');return 1;");
            List<String> attrs = readAllAttributeNames(browser);
            noLegacyMarker = attrs.stream().noneMatch(a -> a.startsWith(DomMarker.LEGACY_PREFIX));
            markerRewritten = attrs.contains(expectedPrefix + "verify-marker");
            System.out.println("[CHECK] DOM 无 data-rx-* 字面量        : " + (noLegacyMarker ? "PASS" : "FAIL"));
            System.out.println("[CHECK] 标记已改写为会话前缀 " + expectedPrefix + " : "
                    + (markerRewritten ? "PASS" : "FAIL"));
            if (!noLegacyMarker || !markerRewritten) {
                System.out.println("        实际属性名: " + attrs);
            }

            // ---- 5. 归还前 scrub 是否清干净 ----
            int removed = browser.scrubDomMarkers();
            List<String> after = readAllAttributeNames(browser);
            scrubbed = removed > 0 && after.stream().noneMatch(a -> a.startsWith(expectedPrefix));
            System.out.println("[CHECK] scrubDomMarkers 清除 " + removed + " 个标记 : " + (scrubbed ? "PASS" : "FAIL"));

            // ---- 6. WebGL 渲染器（决定 fingerprintHeadedEnabled 要不要开） ----
            Object renderer = browser.executeScript(
                    "var c=document.createElement('canvas');"
                            + "var gl=c.getContext('webgl')||c.getContext('experimental-webgl');"
                            + "if(!gl){return 'NO_WEBGL';}"
                            + "var e=gl.getExtension('WEBGL_debug_renderer_info');"
                            + "return e?gl.getParameter(e.UNMASKED_RENDERER_WEBGL):gl.getParameter(gl.RENDERER);");
            System.out.println();
            System.out.println("[INFO] UNMASKED_RENDERER_WEBGL = " + renderer);
            String rendererText = String.valueOf(renderer);
            if (rendererText.toLowerCase().contains("swiftshader") || rendererText.toLowerCase().contains("llvmpipe")) {
                System.out.println("[WARN] 落到软件渲染：本机应把 fingerprintHeadedEnabled 显式开 true。");
            } else {
                System.out.println("[INFO] 硬件渲染：保持 fingerprintHeadedEnabled=false（只做减法）。");
            }
        } finally {
            if (browser != null) {
                System.out.println();
                System.out.println("[INFO] 关闭浏览器...");
                Extends.tryClose(browser);
            }
        }

        boolean allOk = preloadSkipped && preflightPassed && selfAuditPassed
                && markerRewritten && noLegacyMarker && scrubbed;
        System.out.println();
        System.out.println("================================================================================");
        System.out.println("  有头未注入指纹脚本 : " + flag(preloadSkipped));
        System.out.println("  Sannysoft preflight: " + flag(preflightPassed));
        System.out.println("  本地隐蔽性自检     : " + flag(selfAuditPassed));
        System.out.println("  DOM 无 data-rx-*   : " + flag(noLegacyMarker));
        System.out.println("  标记已改写为前缀   : " + flag(markerRewritten));
        System.out.println("  scrub 清除标记     : " + flag(scrubbed));
        System.out.println("--------------------------------------------------------------------------------");
        System.out.println("  结论: " + (allOk ? "PASS — bot 检查通过" : "FAIL — 存在未通过项"));
        System.out.println("================================================================================");
        return allOk ? 0 : 1;
    }

    private static String flag(boolean ok) {
        return ok ? "PASS" : "FAIL";
    }

    /** 读取全部元素的属性名。脚本里刻意不出现 data-rx- 字面量，避免被 DomMarker 改写。 */
    private static List<String> readAllAttributeNames(WebBrowser browser) {
        Object raw = browser.executeScript(
                "var out=[];var all=document.querySelectorAll('*');"
                        + "for(var i=0;i<all.length;i++){var at=all[i].attributes;"
                        + "for(var j=0;j<at.length;j++){out.push(at[j].name);}}"
                        + "return out;");
        List<String> names = new ArrayList<String>();
        if (raw instanceof List) {
            for (Object item : (List<?>) raw) {
                names.add(String.valueOf(item));
            }
        }
        return names;
    }

    private static boolean readFingerprintRegistered(WebBrowser browser) {
        try {
            Field field = WebBrowser.class.getDeclaredField("fingerprintScriptsRegistered");
            field.setAccessible(true);
            return field.getBoolean(browser);
        } catch (Exception e) {
            System.out.println("[WARN] 读取 fingerprintScriptsRegistered 失败: " + e.getMessage());
            return false;
        }
    }

    private static void printDiagnostics(Map<String, Object> diag) {
        if (diag == null || diag.isEmpty()) {
            return;
        }
        String[] keys = {
                "webdriverOk", "userAgentOk", "pluginsOk", "languagesOk", "chromeOk",
                "basicOk", "reportOk", "sannysoftPassed", "sannysoftRowCount",
                "sannysoftFailedCritical", "sannysoftCritical", "selfAuditPassed"
        };
        for (String key : keys) {
            Object value = diag.get(key);
            if (value != null) {
                System.out.println("        " + key + " = " + value);
            }
        }
    }
}
