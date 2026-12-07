package org.rx.crawler.task.common;

import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.rx.core.Extends;
import org.rx.core.Strings;
import org.rx.crawler.config.AppConfig;
import org.rx.crawler.service.Browser;
import org.rx.crawler.service.impl.ApiConfigureScriptExecutor;
import org.rx.crawler.service.impl.WebBrowserConfig;
import org.rx.crawler.task.jd.JdLoginState;
import org.rx.crawler.task.jd.JdUnionPasswordLogin;
import org.rx.crawler.task.price.PriceWatchCoordinator;
import org.rx.crawler.task.jd.JdUnionConfig;
import org.rx.crawler.task.tb.TbPromotionConfig;
import org.rx.util.BeanMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.rx.core.Extends.tryClose;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class LoginKeepAliveService {
    private static final String JD_PLATFORM = "jd";
    private static final String TB_PLATFORM = "tb";
    private static final String JD_TASK_TYPE = "jdLoginKeepAlive";
    private static final String TB_TASK_TYPE = "tbLoginKeepAlive";

    private final AppConfig appConfig;
    @Autowired(required = false)
    private BrowserOwnerExecutor ownerExecutor;
    @Autowired(required = false)
    private PriceWatchCoordinator priceWatch;
    @Autowired(required = false)
    private org.rx.crawler.task.price.ProductVisitBudget visitBudget;
    private final BrowserProfileManager profileManager;
    private final CrawlEntryService entryService;
    private final KeepAliveUrlStore keepAliveUrlStore;
    private final org.rx.crawler.task.tb.SliderVerifyHandler tbSliderVerifyHandler = new org.rx.crawler.task.tb.SliderVerifyHandler();
    private java.util.function.BooleanSupplier executionGate = () -> true;

    public void setExecutionGate(java.util.function.BooleanSupplier gate) { this.executionGate = gate; }

    private final AtomicBoolean running = new AtomicBoolean(false);

    public LoginKeepAliveService(AppConfig appConfig, BrowserProfileManager profileManager,
            CrawlEntryService entryService) {
        this(appConfig, profileManager, entryService, KeepAliveUrlStore.NOOP);
    }

    @Scheduled(initialDelayString = "${app.custom.loginKeepAlive.initialDelayMillis:60000}",
            fixedDelayString = "${app.custom.loginKeepAlive.fixedDelayMillis:1800000}")
    public void scheduledKeepAlive() {
        AppConfig.LoginKeepAliveConfig config = appConfig.getCustom().getLoginKeepAlive();
        if (config == null || !config.isEnabled() || !executionGate.getAsBoolean()) {
            return;
        }
        if (!isInKeepAliveTimeRange(config)) {
            log.debug("Current time is not in keep-alive range [{} - {}], skip scheduled run",
                    config.getStartTime(), config.getEndTime());
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Runnable maintenance = () -> {
            try (var budgetScope = org.rx.crawler.task.price.ProductVisitBudget.enterBackground()) {
                // The owner may have been occupied when this check was scheduled.
                if (!executionGate.getAsBoolean() || !isInKeepAliveTimeRange(config)) {
                    return;
                }
                if (config.isJdEnabled() && allowPlatform(JD_PLATFORM)) {
                    checkJd();
                }
                if (config.isTbEnabled() && allowPlatform(TB_PLATFORM)) {
                    checkTb();
                }
            } finally {
                running.set(false);
            }
        };
        try {
            if (ownerExecutor != null) {
                ownerExecutor.execute(maintenance);
            } else {
                maintenance.run();
            }
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }
    }

    private boolean allowPlatform(String platform) {
        return priceWatch == null || priceWatch.allowKeepAlive(platform);
    }

    boolean isInKeepAliveTimeRange(AppConfig.LoginKeepAliveConfig config) {
        String startTime = config.getStartTime();
        String endTime = config.getEndTime();
        if (Strings.isEmpty(startTime) || Strings.isEmpty(endTime)) {
            return true;
        }
        try {
            java.time.LocalTime start = parseLocalTime(startTime);
            java.time.LocalTime end = parseLocalTime(endTime);
            java.time.LocalTime now = java.time.LocalTime.now();
            if (start.isBefore(end)) {
                return !now.isBefore(start) && !now.isAfter(end);
            } else {
                return !now.isBefore(start) || !now.isAfter(end);
            }
        } catch (Exception e) {
            log.warn("Parse loginKeepAlive startTime {} or endTime {} failed, fallback to 24h open: {}",
                    startTime, endTime, e.getMessage());
            return true;
        }
    }

    private java.time.LocalTime parseLocalTime(String timeStr) {
        String trimmed = timeStr.trim();
        if (trimmed.length() == 5) {
            return java.time.LocalTime.parse(trimmed, java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        }
        return java.time.LocalTime.parse(trimmed);
    }

    public LoginKeepAliveResult checkJd() {
        if (ownerExecutor != null && !ownerExecutor.isOwnerThread()) {
            return ownerExecutor.call(this::checkJd);
        }
        if (!executionGate.getAsBoolean()) { throw new IllegalStateException("Browser maintenance unavailable or draining"); }
        JdUnionConfig config = appConfig.getCustom().getJdUnion();
        String profileName = profileManager.normalizeProfileName(Strings.isEmpty(config.getProfileName())
                ? profileManager.defaultProfileName() : config.getProfileName());
        List<String> urls = new ArrayList<String>();
        addUrl(urls, config.getOverviewUrl());
        addUrl(urls, config.getEntireUrl());
        addUrl(urls, config.getOrderUrl());
        addUrl(urls, config.getWorkbenchUrl());
        urls = keepAliveUrlStore.getCandidateUrls(JD_PLATFORM, urls);
        return check(JD_PLATFORM, JD_TASK_TYPE, profileName, pickUrls(urls), config.getLoginWaitSeconds(),
                config.getKeepBrowserOpenSecondsOnLoginRequired(), config.isHeadless(), config.isFingerprintEnabled());
    }

    public LoginKeepAliveResult checkTb() {
        if (ownerExecutor != null && !ownerExecutor.isOwnerThread()) {
            return ownerExecutor.call(this::checkTb);
        }
        if (!executionGate.getAsBoolean()) { throw new IllegalStateException("Browser maintenance unavailable or draining"); }
        TbPromotionConfig config = appConfig.getCustom().getTbPromotion();
        String profileName = profileManager.normalizeProfileName(Strings.isEmpty(config.getProfileName())
                ? profileManager.defaultProfileName() : config.getProfileName());
        List<String> urls = new ArrayList<String>();
        addUrl(urls, config.getHomeUrl());
        addUrl(urls, config.getPromotionGoodsUrl());
        addUrl(urls, config.getOrderUrl());
        urls = keepAliveUrlStore.getCandidateUrls(TB_PLATFORM, urls);
        return check(TB_PLATFORM, TB_TASK_TYPE, profileName, pickUrls(urls), config.getLoginWaitSeconds(),
                config.getKeepBrowserOpenSecondsOnLoginRequired(), config.isHeadless(), config.isFingerprintEnabled());
    }

    boolean isLoginUnhealthy(String platform, String currentUrl, String body) {
        String lowerUrl = value(currentUrl).toLowerCase(Locale.ROOT);
        String text = value(body);
        if (JD_PLATFORM.equals(platform)) {
            return JdLoginState.unionLoginWall(currentUrl, text,
                    appConfig.getCustom().getJdUnion().getLoginUrlPrefix());
        }
        return lowerUrl.contains("pub.alimama.com") && lowerUrl.contains("login_jump")
                || lowerUrl.startsWith(value(appConfig.getCustom().getTbPromotion().getLoginUrlPrefix()).toLowerCase(Locale.ROOT))
                || lowerUrl.contains("login.taobao.com")
                || lowerUrl.contains("havanalogin")
                || containsAny(text, "快速进入", "确认继续用以下账号登录")
                || (lowerUrl.contains("/login") && !lowerUrl.contains("login_jump"))
                || (containsAny(text, "扫码登录", "密码登录", "验证码") && containsAny(text, "登录"));
    }

    private LoginKeepAliveResult check(String platform, String taskType, String profileName, List<String> urls,
            int loginWaitSeconds, int keepBrowserOpenSeconds, boolean headless, boolean fingerprintEnabled) {
        LoginKeepAliveResult result = new LoginKeepAliveResult();
        result.setPlatform(platform);
        result.setTaskType(taskType);
        result.setProfileName(profileName);
        result.setCheckedUrl(urls.get(0));
        result.getDiagnostics().put("candidateUrlSource", "harvested+default");
        BrowserProfileManager.ProfileLease lease = null;
        try {
            // 第一页的名额先占，和以前一样；后面每页在访问前再占。
            reserveVisit(platform);
            lease = profileManager.acquire(profileName, createBrowserConfig(profileName, headless, fingerprintEnabled));
            Browser browser = lease.getBrowser();
            if (!passBotCheck(browser, profileName)) {
                result.setHealthy(false);
                result.setStatus(CustomCrawlStatus.BROWSER_FINGERPRINT_CHECK_FAILED);
                result.setMessage("Bot check failed. Business page was not opened.");
                log.warn("Login keep-alive skipped, bot check failed, platform={}, profile={}", platform, profileName);
                return result;
            }
            visitPages(browser, platform, taskType, profileName, urls, loginWaitSeconds, keepBrowserOpenSeconds, result, lease);
            return result;
        } catch (Exception e) {
            result.setHealthy(false);
            result.setStatus(CustomCrawlStatus.FAILED);
            result.setMessage(e.getMessage());
            log.warn("Login keep-alive fail, platform={}, profile={}, urls={}, error={}",
                    platform, profileName, urls, e.getMessage(), e);
            return result;
        } finally {
            tryClose(lease);
        }
    }

    private void reserveVisit(String platform) {
        if (visitBudget != null) visitBudget.reserve(org.rx.crawler.task.price.PriceCodes.platform(platform),
                org.rx.crawler.task.price.ProductVisitBudget.isBackground());
    }

    /**
     * 依次访问本轮选中的候选页面，页面之间留出拟人的停顿和鼠标、滚动动作。
     * 遇到需要人工登录的页面就停下并保留浏览器，后面的页面不再访问。
     * 访问名额不够时也提前停下：已访问的页面都正常就算保活成功。
     */
    void visitPages(Browser browser, String platform, String taskType, String profileName, List<String> urls,
            int loginWaitSeconds, int keepBrowserOpenSeconds, LoginKeepAliveResult result,
            BrowserProfileManager.ProfileLease lease) throws TimeoutException {
        int pageTimeoutSeconds = appConfig.getCustom().getLoginKeepAlive().getPageTimeoutSeconds();
        for (int i = 0; i < urls.size(); i++) {
            String url = urls.get(i);
            if (i > 0 && !reserveNextVisit(platform, profileName)) {
                result.getDiagnostics().put("stoppedEarly", "VISIT_BUDGET");
                break;
            }
            browser.navigateUrl(url, Browser.BODY_SELECTOR, pageTimeoutSeconds);
            Extends.sleep(800);
            // 页面已经打开就算访问过，后面的滑块、登录墙检查失败也要记下来。
            result.getCheckedUrls().add(url);
            if (TB_PLATFORM.equals(platform) && !clearTbSlider(browser, result, taskType, profileName, url,
                    loginWaitSeconds, keepBrowserOpenSeconds)) {
                lease.keepOpen(keepBrowserOpenSeconds);
                return;
            }
            String currentUrl = browser.getCurrentUrl();
            String body = bodySnippet(browser);
            result.setCurrentUrl(currentUrl);
            result.getDiagnostics().put("bodySnippet", body);
            if (isLoginUnhealthy(platform, currentUrl, body)) {
                if (JD_PLATFORM.equals(platform) && tryJdPasswordLogin(browser)) {
                    currentUrl = browser.getCurrentUrl();
                    body = bodySnippet(browser);
                    result.setCurrentUrl(currentUrl);
                    result.getDiagnostics().put("passwordLoginCompleted", true);
                    result.getDiagnostics().put("bodySnippet", body);
                    if (!isLoginUnhealthy(platform, currentUrl, body)) {
                        result.setHealthy(true);
                        result.setLoginRequired(false);
                        result.setStatus(CustomCrawlStatus.SUCCESS);
                        result.setMessage("Login keep-alive recovered by password login");
                        log.info("Login keep-alive recovered, platform={}, profile={}", platform, profileName);
                        return;
                    }
                }
                result.setHealthy(false);
                result.setLoginRequired(true);
                result.setStatus(CustomCrawlStatus.LOGIN_REQUIRED);
                result.setMessage("Login keep-alive unhealthy. Finish login in the opened Chrome profile, then retry.");
                lease.keepOpen(keepBrowserOpenSeconds);
                notifyLoginRequired(taskType, profileName, url, currentUrl, result.getMessage(), loginWaitSeconds,
                        keepBrowserOpenSeconds);
                log.warn("Login keep-alive unhealthy, platform={}, profile={}, url={}, currentUrl={}",
                        platform, profileName, url, currentUrl);
                return;
            }
            if (i < urls.size() - 1) {
                humanDwell(browser, platform + "-keepalive");
            }
        }
        result.setHealthy(true);
        result.setStatus(CustomCrawlStatus.SUCCESS);
        result.setMessage(result.getDiagnostics().containsKey("stoppedEarly")
                ? "Login keep-alive healthy, stopped early on visit budget"
                : "Login keep-alive healthy");
        log.info("Login keep-alive healthy, platform={}, profile={}, urls={}", platform, profileName, result.getCheckedUrls());
    }

    /**
     * 页面之间的拟人停顿：先在当前页面做一段鼠标、滚动动作，再随机等待，然后才打开下一页。
     */
    void humanDwell(Browser browser, String context) {
        HumanPageNoise.applyRandomNoise(browser, context);
        HumanPageNoise.applyPacing(2000, 5000);
    }

    /** 后面页面的访问名额；预算不放行时返回 false，由调用方提前收尾，不算保活失败。 */
    private boolean reserveNextVisit(String platform, String profileName) {
        try {
            reserveVisit(platform);
            return true;
        } catch (TaskApiException e) {
            log.warn("Login keep-alive stops early, visit budget refused the next page, platform={}, profile={}, code={}",
                    platform, profileName, e.getCode());
            return false;
        }
    }

    boolean clearTbSlider(Browser browser, LoginKeepAliveResult result, String taskType, String profileName,
            String url, int loginWaitSeconds, int keepBrowserOpenSeconds) {
        if (!tbSliderVerifyHandler.isSliderVerifyPage(browser)) return true;
        boolean passed = tbSliderVerifyHandler.checkAndHandle(browser, "keepalive-tb-slider", 5,
                appConfig.getCustom().getTbPromotion().nextStepDelayMillis(), null, url);
        if (passed) return true;
        result.setHealthy(false); result.setStatus(CustomCrawlStatus.PAGE_CHANGED);
        result.setMessage("TB_SLIDER_VERIFICATION_REQUIRED");
        LoginNotificationContext notification = new LoginNotificationContext();
        notification.setTaskType(taskType); notification.setProfileName(profileName);
        notification.setInitialUrl(url); notification.setCurrentUrl(browser.getCurrentUrl());
        notification.setMessage("TB keep-alive slider verification failed");
        notification.setLoginWaitSeconds(loginWaitSeconds); notification.setKeepBrowserOpenSeconds(keepBrowserOpenSeconds);
        entryService.notifySliderFailed(notification);
        return false;
    }

    @SneakyThrows
    private WebBrowserConfig createBrowserConfig(String profileName, boolean headless, boolean fingerprintEnabled) {
        WebBrowserConfig config = BeanMapper.DEFAULT.map(appConfig.getBrowser(), WebBrowserConfig.class);
        config.setProfileDataPath(profileManager.resolveProfileDataPath(profileName));
        config.setHeadless(headless);
        config.setFingerprintEnabled(fingerprintEnabled);
        config.setFingerprintHeadless(headless);
        if (Strings.isEmpty(config.getConfigureScriptExecutorType())) {
            config.setConfigureScriptExecutorType(ApiConfigureScriptExecutor.class.getName());
        }
        return config;
    }

    private boolean passBotCheck(Browser browser, String profileName) {
        CrawlEntryOptions options = new CrawlEntryOptions();
        options.setPreflightEnabled(true);
        options.setPreflightStrict(true);
        options.setForcePreflight(true);
        options.setPreflightUrl(SannysoftFingerprintEvaluator.DEFAULT_URL);
        options.setProfileName(profileName);
        options.setInitialPageTimeoutSeconds(appConfig.getCustom().getLoginKeepAlive().getPageTimeoutSeconds());
        BrowserPreflightResult preflight = new BrowserPreflightService().check(browser, options, true);
        return preflight.isPassed();
    }

    private void notifyLoginRequired(String taskType, String profileName, String initialUrl, String currentUrl,
            String message, int loginWaitSeconds, int keepBrowserOpenSeconds) {
        LoginNotificationContext context = new LoginNotificationContext();
        context.setTaskType(taskType);
        context.setProfileName(profileName);
        context.setInitialUrl(initialUrl);
        context.setCurrentUrl(currentUrl);
        context.setMessage(message);
        context.setLoginWaitSeconds(loginWaitSeconds);
        context.setKeepBrowserOpenSeconds(keepBrowserOpenSeconds);
        entryService.notifyLoginRequired(context);
    }

    boolean tryJdPasswordLogin(Browser browser) {
        JdUnionConfig config = appConfig.getCustom().getJdUnion();
        return new JdUnionPasswordLogin().attempt(browser, config, null,
                candidate -> isLoginUnhealthy(JD_PLATFORM, candidate.getCurrentUrl(), bodySnippet(candidate)));
    }

    private void addUrl(List<String> urls, String url) {
        if (!Strings.isEmpty(url)) {
            urls.add(url);
        }
    }

    /** 每轮访问的页面数，来自 app.custom.loginKeepAlive.urlsPerRun，至少 1。 */
    int urlsPerRun() {
        AppConfig.LoginKeepAliveConfig config = appConfig.getCustom().getLoginKeepAlive();
        return config == null || config.getUrlsPerRun() < 1 ? 1 : config.getUrlsPerRun();
    }

    /**
     * 从候选页面里随机挑出本轮要访问的页面：去重后整体打乱，取前 urlsPerRun 个；候选不足时全部访问。
     */
    List<String> pickUrls(List<String> urls) {
        if (urls == null || urls.isEmpty()) {
            throw new IllegalStateException("Login keep-alive url is empty");
        }
        List<String> shuffled = new ArrayList<String>(new LinkedHashSet<String>(urls));
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = shuffled.size() - 1; i > 0; i--) {
            Collections.swap(shuffled, i, random.nextInt(i + 1));
        }
        int count = Math.min(urlsPerRun(), shuffled.size());
        return new ArrayList<String>(shuffled.subList(0, count));
    }

    private String bodySnippet(Browser browser) {
        String body = "";
        try {
            body = browser.executeScript("return document.body ? document.body.innerText : '';");
        } catch (Exception e) {
            return "";
        }
        return Strings.isEmpty(body) || body.length() <= 2000 ? body : body.substring(0, 2000);
    }

    private boolean containsAny(String value, String... keywords) {
        if (Strings.isEmpty(value)) {
            return false;
        }
        for (String keyword : keywords) {
            if (!Strings.isEmpty(keyword) && value.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private String value(String value) {
        return value == null ? "" : value;
    }
}
