package org.rx.crawler.task.jd;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.rx.core.Extends;
import org.rx.core.Strings;
import org.rx.crawler.service.Browser;
import org.rx.crawler.config.AppConfig;
import org.rx.crawler.service.impl.ApiConfigureScriptExecutor;
import org.rx.crawler.service.impl.WebBrowserConfig;
import org.rx.crawler.task.common.BrowserProfileManager;
import org.rx.crawler.task.common.DebugSnapshots;
import org.rx.crawler.task.common.HumanPageNoise;
import org.rx.crawler.task.common.CrawlEntryOptions;
import org.rx.crawler.task.common.CrawlEntryResult;
import org.rx.crawler.task.common.CrawlEntryService;
import org.rx.crawler.task.common.CustomCrawlStatus;
import org.rx.crawler.task.common.CustomCrawlTask;
import org.rx.crawler.task.common.KeepAliveUrlStore;
import org.rx.crawler.task.common.LoginNotificationContext;
import org.rx.crawler.task.common.ProductInfoDto;
import org.rx.crawler.task.common.PromotionOrderItem;
import org.rx.crawler.task.common.PromotionSlots;
import org.rx.crawler.task.common.PromotionSlot;
import org.rx.crawler.task.common.PromotionUrlRequest;
import org.rx.crawler.task.common.PromotionUrlResult;
import org.rx.crawler.task.price.PriceCodes;
import org.rx.exception.InvalidException;
import org.rx.util.BeanMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.rx.core.Extends.tryClose;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class JdUnionPromotionTask  implements CustomCrawlTask<PromotionUrlRequest, PromotionUrlResult> {
    private static final String TASK_TYPE = "getPromotionUrl";
    private static final String SEARCH_TASK_TYPE = "jdUnionSearchProducts";
    private static final String ORDERS_TASK_TYPE = "getPromotionOrders";
    private static final String PRIMARY_PROMOTE_SELECTOR = "[data-rx-jd-primary-promote='1']";
    /**
     * 联盟商品卡片底部的店铺行（页面 Card 组件）：
     * {@code <div class="shop-detail" title="店铺名"><span class="left"><i/>店铺名</span>按钮区</div>}。
     * title 属性就是接口给的店铺名；没有 title 时读左侧文字。「京东好货」是页面在没有店铺名时的占位，不当成店铺。
     * 使用它的脚本要先定义 norm()。
     */
    private static final String UNION_CARD_SHOP_SCRIPT = "function shopName(card){" +
            "var root=card.closest&&card.closest('.card')?card.closest('.card'):card;" +
            "var box=root.querySelector('.shop-detail');if(!box){return '';}" +
            "var t=norm(box.getAttribute('title')||'');if(t){return t;}" +
            "var left=box.querySelector('.left');if(!left){return '';}" +
            "var clone=left.cloneNode(true);clone.querySelectorAll('i,svg,img').forEach(function(e){e.remove();});" +
            "t=norm(clone.textContent||'');return /^京东好货$/.test(t)?'':t;}";
    private static final Pattern SEARCH_RESULT_COUNT_PATTERN = Pattern.compile("所有结果\\s*共\\s*(\\d+)\\s*件商品");
    private static final DateTimeFormatter DEBUG_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS");
    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final AppConfig appConfig;
    private final BrowserProfileManager profileManager;
    private final CrawlEntryService entryService;
    private final ObjectMapper objectMapper;
    private final KeepAliveUrlStore keepAliveUrlStore;
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private org.rx.crawler.task.price.ProductIdentityResolver identities;
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private org.rx.crawler.task.price.ProductCacheService productCache;

    private String effectiveProfileName(String requested) {
        JdUnionConfig config = appConfig.getCustom().getJdUnion();
        String profile = Strings.isEmpty(requested)
                ? (Strings.isEmpty(config.getProfileName())
                        ? (profileManager == null ? "common" : profileManager.defaultProfileName())
                        : config.getProfileName())
                : requested;
        return profileManager == null
                ? (Strings.isEmpty(profile) ? "common" : profile)
                : profileManager.normalizeProfileName(profile);
    }

    private void normalizeIdentity(PromotionUrlRequest request) {
        if (identities != null && request != null) {
            if (Strings.isEmpty(request.getProfileName())) {
                request.setProfileName(effectiveProfileName(null));
            }
            String value = org.rx.crawler.task.price.ProductIdentityParser.normalizeInput(request.getKeyword());
            request.setKeyword(value);
            if (org.rx.crawler.task.price.ProductIdentityResolver.isEncrypted(value) || (value != null && (value.regionMatches(true, 0, "https://", 0, 8) || value.regionMatches(true, 0, "http://", 0, 7))))
                request.setKeyword(identities.resolve(org.rx.crawler.task.price.PriceCodes.JD, request.getProfileName(), value));
        }
    }

    private PromotionUrlResult cachedPromotion(PromotionUrlRequest request) {
        if (productCache == null || request == null || Boolean.FALSE.equals(request.getUseCache())
                || !org.rx.crawler.task.price.ProductIdentityParser.isNumeric(request.getKeyword())) {
            return null;
        }
        PromotionUrlRequest normalized = normalizeRequest(request, appConfig.getCustom().getJdUnion());
        return productCache.freshPromotion(TASK_TYPE, normalized, normalized.getKeyword());
    }

    @Autowired(required = false)
    private org.rx.crawler.task.price.ProductVisitBudget visitBudget;
    private void reserveProductVisit() {
        if (visitBudget != null) visitBudget.reserve(org.rx.crawler.task.price.PriceCodes.JD,
                org.rx.crawler.task.price.ProductVisitBudget.isBackground());
    }

    private final ThreadLocal<Long> taskDeadlineHolder = new ThreadLocal<Long>();

    public JdUnionPromotionTask(AppConfig appConfig, BrowserProfileManager profileManager, CrawlEntryService entryService,
            ObjectMapper objectMapper) {
        this(appConfig, profileManager, entryService, objectMapper, KeepAliveUrlStore.NOOP);
    }

    @Override
    public String taskType() {
        return TASK_TYPE;
    }

    @Override
    public PromotionUrlResult execute(PromotionUrlRequest request) {
        return getPromotionUrl(request);
    }

    public PromotionUrlResult getPromotionUrl(PromotionUrlRequest request) {
        normalizeIdentity(request);
        PromotionUrlResult cached = cachedPromotion(request);
        if (cached != null) return cached;
        try (var scope = org.rx.crawler.task.common.SensitiveCrawlScope.open()) {
            return executeInternal(request, true);
        }
    }

    public JdUnionPromotionOrdersResult getPromotionOrders(JdUnionPromotionOrdersRequest request) {
        return executeOrdersInternal(request);
    }

    public PromotionUrlResult loginCheck(PromotionUrlRequest request) {
        return executeInternal(request, false);
    }

    public boolean closeProfile(String profileName) {
        return profileManager.closeSession(profileName);
    }

    public List<PromotionUrlResult> getPromotionUrls(List<String> keywords) {
        try (var scope = org.rx.crawler.task.common.SensitiveCrawlScope.open()) {
            return executeBatchInternal(keywords);
        }
    }

    public JdUnionProductSearchResult searchProducts(JdUnionProductSearchRequest request) {
        if (identities != null && request != null) {
            if (Strings.isEmpty(request.getProfileName())) {
                request.setProfileName(effectiveProfileName(null));
            }
            String value = org.rx.crawler.task.price.ProductIdentityParser.normalizeInput(request.getKeyword());
            request.setKeyword(value);
            if (org.rx.crawler.task.price.ProductIdentityResolver.isEncrypted(value) || (value != null && (value.regionMatches(true, 0, "https://", 0, 8) || value.regionMatches(true, 0, "http://", 0, 7))))
                request.setKeyword(identities.resolve(org.rx.crawler.task.price.PriceCodes.JD, request.getProfileName(), value));
        }
        try (var scope = org.rx.crawler.task.common.SensitiveCrawlScope.open()) {
            return executeSearchInternal(request);
        }
    }

    private JdUnionPromotionOrdersResult executeOrdersInternal(JdUnionPromotionOrdersRequest rawRequest) {
        JdUnionConfig jdConfig = appConfig.getCustom().getJdUnion();
        JdUnionPromotionOrdersRequest request = normalizeOrdersRequest(rawRequest, jdConfig);
        JdUnionPromotionOrdersResult result = createOrdersResult(request);
        PromotionUrlRequest debugRequest = toDebugRequest(request);
        DebugRecorder debug = new DebugRecorder(debugRequest, jdConfig, objectMapper, ORDERS_TASK_TYPE);
        if (debug.enabled()) {
            result.getDiagnostics().put("debugEnabled", true);
            result.getDiagnostics().put("debugOutputDir", debug.getTaskDir().toString());
        }
        BrowserProfileManager.ProfileLease lease = null;
        taskDeadlineHolder.set(System.currentTimeMillis()
                + TimeUnit.MINUTES.toMillis(Math.max(1, appConfig.getCustom().getMaxTaskMinutes())));
        try {
            lease = profileManager.acquire(request.getProfileName(), createBrowserConfig(debugRequest, jdConfig));
            Browser browser = lease.getBrowser();

            CrawlEntryResult entry = entryService.enter(browser, lease,
                    entryOptions(browser, debugRequest, jdConfig, jdConfig.getEntireUrl(), ORDERS_TASK_TYPE, debug));
            applyEntryResult(result, entry);
            debug.snapshot(browser, "01-entry");
            if (!entry.isPassed()) {
                debug.snapshotText("01-entry-failed", result.getMessage());
                return result;
            }
            runOrdersFlow(browser, request, jdConfig, result, debug);
            return result;
        } catch (TimeoutException e) {
            fail(result, CustomCrawlStatus.TIMEOUT, e.getMessage());
            debug.snapshotText("99-timeout", result.getMessage());
            return result;
        } catch (Exception e) {
            log.warn("JD union promotion orders fail, startTime={}, endTime={}, profile={}, error={}",
                    request.getStartTime(), request.getEndTime(), request.getProfileName(), e.getMessage(), e);
            fail(result, CustomCrawlStatus.FAILED, e.getMessage());
            debug.snapshotText("99-failed", result.getMessage());
            return result;
        } finally {
            tryClose(lease);
            taskDeadlineHolder.remove();
        }
    }

    private PromotionUrlResult executeInternal(PromotionUrlRequest rawRequest, boolean doPromotion) {
        if (doPromotion) reserveProductVisit();
        boolean fast = doPromotion && rawRequest != null && Boolean.TRUE.equals(rawRequest.getFast());
        JdUnionConfig jdConfig = promotionConfig(appConfig.getCustom().getJdUnion(), fast);
        PromotionUrlRequest request = normalizeRequest(rawRequest, jdConfig);
        if (doPromotion && Strings.isEmpty(request.getKeyword())) {
            throw new InvalidException("keyword is required");
        }
        PromotionUrlResult result = createResult(request);
        if (doPromotion) result.getDiagnostics().put("fast", fast);
        long started = System.nanoTime();
        DebugRecorder debug = new DebugRecorder(request, jdConfig, objectMapper);
        if (debug.enabled()) {
            result.getDiagnostics().put("debugEnabled", true);
            result.getDiagnostics().put("debugOutputDir", debug.getTaskDir().toString());
        }
        BrowserProfileManager.ProfileLease lease = null;
        taskDeadlineHolder.set(System.currentTimeMillis()
                + TimeUnit.MINUTES.toMillis(Math.max(1, appConfig.getCustom().getMaxTaskMinutes())));
        try {
            lease = profileManager.acquire(request.getProfileName(), createBrowserConfig(request, jdConfig));
            Browser browser = lease.getBrowser();

            CrawlEntryResult entry = entryService.enter(browser, lease, (fast || !doPromotion)
                    ? entryOptions(browser, request, jdConfig, jdConfig.getWorkbenchUrl(), TASK_TYPE, debug)
                    : entryOptions(browser, request, jdConfig, jdConfig.getEntireUrl(), TASK_TYPE, debug));
            applyEntryResult(result, entry);
            debug.snapshot(browser, "01-entry");
            if (!entry.isPassed()) {
                debug.snapshotText("01-entry-failed", result.getMessage());
                return result;
            }
            if (!doPromotion) {
                boolean verified = false;
                for (int attempt = 0; attempt < 20; attempt++) {
                    ensureTaskDeadline("jd.loginCheck");
                    String url = browser.getCurrentUrl();
                    String body = bodySnippet(browser);
                    String cookie = browser instanceof org.rx.crawler.service.impl.WebBrowser local
                            ? local.getRawCookie("https://union.jd.com") + "; " + local.getRawCookie("https://www.jd.com")
                            : browser.getRawCookie();
                    if (verifiedUnionLogin(url, body, cookie, jdConfig.getLoginUrlPrefix())) {
                        verified = true;
                        break;
                    }
                    browser.waitForEvents(500);
                }
                if (!verified) {
                    fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union login state could not be verified");
                    result.setErrorCode("LOGIN_NOT_VERIFIED");
                    return result;
                }
                result.getDiagnostics().put("loginVerified", true);
                result.setStatus(CustomCrawlStatus.SUCCESS);
                result.setMessage("JD Union login state is valid");
                keepAliveUrlStore.collect("jd", browser, result.getDiagnostics());
                return result;
            }
            runPromotionFlow(browser, request, jdConfig, result, debug);
            return result;
        } catch (TimeoutException e) {
            fail(result, CustomCrawlStatus.TIMEOUT, e.getMessage());
            debug.snapshotText("99-timeout", result.getMessage());
            return result;
        } catch (Exception e) {
            log.warn("JD union promotion fail, keyword={}, profile={}, error={}",
                    "[product]", request.getProfileName(), e.getClass().getSimpleName());
            fail(result, CustomCrawlStatus.FAILED, e.getMessage());
            debug.snapshotText("99-failed", result.getMessage());
            return result;
        } finally {
            tryClose(lease);
            taskDeadlineHolder.remove();
            if (doPromotion) result.getDiagnostics().put("promotionElapsedMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
    }

    static boolean verifiedUnionLogin(String url, String body, String cookie, String loginPrefix) {
        try {
            if (!"union.jd.com".equalsIgnoreCase(java.net.URI.create(url).getHost())) return false;
        } catch (RuntimeException invalid) { return false; }
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("riskinfo") || lower.contains("/verify")) return false;
        for (String blocked : new String[]{"访问受限", "访问异常", "请完成验证", "安全验证"}) {
            if (body != null && body.contains(blocked)) return false;
        }
        return JdLoginState.unionReady(url, body, cookie, loginPrefix);
    }

    /** Request-local pacing only; never change shared settings used by orders, search or another task. */
    static JdUnionConfig promotionConfig(JdUnionConfig original, boolean fast) {
        if (!fast) return original;
        JdUnionConfig local = new JdUnionConfig();
        org.springframework.beans.BeanUtils.copyProperties(original, local);
        local.setStepDelayMillis(Math.max(0, Math.min(160, original.getStepDelayMillis())));
        local.setStepDelayRandomMillis(Math.max(0, Math.min(80, original.getStepDelayRandomMillis())));
        return local;
    }

    private JdUnionProductSearchResult executeSearchInternal(JdUnionProductSearchRequest rawRequest) {
        reserveProductVisit();
        JdUnionConfig jdConfig = appConfig.getCustom().getJdUnion();
        JdUnionProductSearchRequest request = normalizeSearchRequest(rawRequest, jdConfig);
        if (Strings.isEmpty(request.getKeyword())) {
            throw new InvalidException("keyword is required");
        }
        JdUnionProductSearchResult result = createSearchResult(request);
        PromotionUrlRequest entryRequest = toPromotionRequest(request, jdConfig);
        DebugRecorder debug = new DebugRecorder(entryRequest, jdConfig, objectMapper, SEARCH_TASK_TYPE);
        if (debug.enabled()) {
            result.getDiagnostics().put("debugEnabled", true);
            result.getDiagnostics().put("debugOutputDir", debug.getTaskDir().toString());
        }
        BrowserProfileManager.ProfileLease lease = null;
        taskDeadlineHolder.set(System.currentTimeMillis()
                + TimeUnit.MINUTES.toMillis(Math.max(1, appConfig.getCustom().getMaxTaskMinutes())));
        try {
            lease = profileManager.acquire(request.getProfileName(), createBrowserConfig(entryRequest, jdConfig));
            Browser browser = lease.getBrowser();
            CrawlEntryResult entry = entryService.enter(browser, lease,
                    entryOptions(browser, entryRequest, jdConfig, jdConfig.getEntireUrl(), SEARCH_TASK_TYPE, debug));
            PromotionUrlResult gate = createResult(entryRequest);
            applyEntryResult(gate, entry);
            copyGate(result, gate);
            debug.snapshot(browser, "01-entry");
            if (!entry.isPassed()) {
                debug.snapshotText("01-entry-failed", result.getMessage());
                return result;
            }
            if (!preparePromotionWorkbench(browser, jdConfig, gate, debug)) {
                copyGate(result, gate);
                return result;
            }
            runProductSearchFlow(browser, request, jdConfig, result, debug);
            return result;
        } catch (TimeoutException e) {
            fail(result, CustomCrawlStatus.TIMEOUT, e.getMessage());
            debug.snapshotText("99-timeout", result.getMessage());
            return result;
        } catch (Exception e) {
            log.warn("JD union product search fail, keyword={}, profile={}, error={}",
                    "[product]", request.getProfileName(), e.getClass().getSimpleName());
            fail(result, CustomCrawlStatus.FAILED, e.getMessage());
            debug.snapshotText("99-failed", result.getMessage());
            return result;
        } finally {
            tryClose(lease);
            taskDeadlineHolder.remove();
        }
    }

    private void runProductSearchFlow(Browser browser, JdUnionProductSearchRequest request, JdUnionConfig config,
            JdUnionProductSearchResult result, DebugRecorder debug) throws TimeoutException {
        JdUnionPageApi.SearchHit ajax = new JdUnionPageApi(objectMapper)
                .searchProducts(browser, request.getKeyword(), request.getMaxResults());
        result.getDiagnostics().put("ajaxSearch", ajax.diagnostic);
        if (ajax.success) {
            if (ajax.items.isEmpty()) {
                fail(result, CustomCrawlStatus.NOT_FOUND, "JD Union product not found");
                result.getDiagnostics().put("channel", "ajax");
                debug.snapshot(browser, "06-search-no-result");
                return;
            }
            if (publishSearchItems(result, ajax.items, "ajax")) {
                result.setCurrentUrl(browser.getCurrentUrl());
                keepAliveUrlStore.collect("jd", browser, result.getDiagnostics());
                debug.snapshot(browser, "06-search-cards-collected");
                return;
            }
            result.getDiagnostics().put("ajaxSearchValidation", result.getDiagnostics().get("validationErrors"));
        }
        result.getDiagnostics().put("channel", "page");
        if (!nativeSetSearchValue(browser, request.getKeyword())) {
            fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union search input not found or value not applied");
            result.getDiagnostics().put("body", bodySnippet(browser));
            debug.snapshot(browser, "03-search-input-missing");
            return;
        }
        debug.snapshot(browser, "03-search-input-ready");
        if (!nativeClickSearchButton(browser)) {
            fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union search button not found");
            result.getDiagnostics().put("body", bodySnippet(browser));
            debug.snapshot(browser, "04-search-button-missing");
            return;
        }
        String searchBody = waitPromotionCardBody(browser, config, 20);
        debug.snapshot(browser, "04-search-clicked");
        result.setCurrentUrl(browser.getCurrentUrl());
        if (containsAny(searchBody, "抱歉，没有找到相关商品", "没有找到相关商品", "暂无相关商品")) {
            fail(result, CustomCrawlStatus.NOT_FOUND, "JD Union product not found");
            result.getDiagnostics().put("body", searchBody);
            debug.snapshot(browser, "05-search-no-result");
            return;
        }
        List<JdUnionProductItem> items = readPromotionCards(browser, request.getMaxResults());
        if (items.isEmpty()) {
            Extends.sleep(Math.max(300, config.nextStepDelayMillis() / 2));
            items = readPromotionCards(browser, request.getMaxResults());
        }
        result.getDiagnostics().put("searchResultCount", readSearchResultCount(searchBody));
        if (items.isEmpty()) {
            fail(result, CustomCrawlStatus.NOT_FOUND, "JD Union promotion cards not found");
            result.getDiagnostics().put("body", bodySnippet(browser));
            debug.snapshot(browser, "06-search-cards-missing");
            return;
        }
        if (!publishSearchItems(result, items, "page")) {
            fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union search cards missing required fields");
            result.getDiagnostics().put("body", bodySnippet(browser));
            debug.snapshot(browser, "06-search-cards-invalid");
            return;
        }
        keepAliveUrlStore.collect("jd", browser, result.getDiagnostics());
        debug.snapshot(browser, "06-search-cards-collected");
    }

    private boolean publishSearchItems(JdUnionProductSearchResult result, List<JdUnionProductItem> items, String channel) {
        List<String> errors = new ArrayList<String>();
        List<JdUnionProductItem> complete = JdResultChecks.completeSearchItems(items, errors);
        if (complete.isEmpty()) {
            result.getDiagnostics().put("validationErrors", errors);
            return false;
        }
        if (!errors.isEmpty()) {
            result.getDiagnostics().put("droppedIncompleteItems", errors.size());
        }
        result.setItems(complete);
        result.setResultCount(complete.size());
        result.setStatus(CustomCrawlStatus.SUCCESS);
        result.setMessage("");
        result.setLoginRequired(false);
        result.getDiagnostics().put("channel", channel);
        result.getDiagnostics().put("searchResultCount", complete.size());
        return true;
    }

    private boolean publishPromotion(PromotionUrlResult result, String promotionUrl, ProductInfoDto info,
            String keyword, String channel) {
        List<String> errors = JdResultChecks.promotion(promotionUrl, info, keyword);
        if (!errors.isEmpty()) {
            result.getDiagnostics().put("validationErrors", errors);
            return false;
        }
        result.setProductInfo(info);
        result.setPromotionUrl(promotionUrl);
        result.setStatus(CustomCrawlStatus.SUCCESS);
        result.setMessage("");
        result.getDiagnostics().put("channel", channel);
        return true;
    }

    /** Bind only material generated for an exact, complete Union SKU selection in this profile. */
    void rememberGeneratedIdentity(PromotionUrlRequest request, PromotionUrlResult result) {
        if (identities == null || result.getStatus() != CustomCrawlStatus.SUCCESS
                || Strings.isEmpty(result.getShortUrl()) || Strings.isEmpty(result.getPromotionToken())
                || !org.rx.crawler.task.price.ProductIdentityParser.isNumeric(request.getKeyword())
                || !JdResultChecks.promotion(result.getPromotionUrl(), result.getProductInfo(), request.getKeyword()).isEmpty()) {
            return;
        }
        var selected = org.rx.crawler.task.price.ProductIdentityParser.inspect(
                org.rx.crawler.task.price.PriceCodes.JD, result.getProductInfo().getProductLink());
        if (!request.getKeyword().equals(selected.productId)) return;
        // The Union output belongs to the selected SKU. Reopening it on the retail site may
        // demand a separate login, even though the Union promotion has already succeeded.
        identities.remember(org.rx.crawler.task.price.PriceCodes.JD, request.getProfileName(),
                result.getPromotionUrl(), selected.productId);
        identities.remember(org.rx.crawler.task.price.PriceCodes.JD, request.getProfileName(),
                result.getShortUrl(), selected.productId);
        identities.remember(org.rx.crawler.task.price.PriceCodes.JD, request.getProfileName(),
                result.getPromotionToken(), selected.productId);
        Object ordinary = result.getDiagnostics().get("identityPromotionUrl");
        if (ordinary instanceof String url && !url.isBlank()) {
            identities.remember(org.rx.crawler.task.price.PriceCodes.JD, request.getProfileName(), url, selected.productId);
        }
    }

    private String waitPromotionCardBody(Browser browser, JdUnionConfig config, int maxSeconds) throws TimeoutException {
        long deadline = System.currentTimeMillis() + Math.max(1, maxSeconds) * 1000L;
        String body = "";
        while (System.currentTimeMillis() < deadline) {
            ensureTaskDeadline("jdUnionSearchProducts.waitCards");
            body = bodySnippet(browser);
            if (containsAny(body, "抱歉，没有找到相关商品", "没有找到相关商品", "暂无相关商品")) {
                return body;
            }
            if (!readPromotionCards(browser, 1).isEmpty()) {
                return body;
            }
            int count = readSearchResultCount(body);
            if (count == 0) {
                return body;
            }
            Extends.sleep(Math.max(400, config.nextStepDelayMillis()));
        }
        return body;
    }

    private List<JdUnionProductItem> readPromotionCards(Browser browser, int maxResults) {
        int limit = Math.max(1, maxResults);
        String script = "var limit=arguments[0];" +
                "function norm(s){return (s||'').replace(/\\s+/g,' ').trim();}" +
                "function visible(el){if(!el){return false;}var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "function text(el){return norm(el.innerText||el.textContent||'');}" +
                "function hrefOf(a){var href=a.href||a.getAttribute('href')||'';" +
                "return href.indexOf('//')===0?location.protocol+href:href;}" +
                "function skuOf(href){var m=String(href||'').match(/item\\.jd\\.(com|hk)\\/(\\d+)/);return m?m[2]:'';}" +
                "var cards=Array.prototype.slice.call(document.querySelectorAll('.card.search-card'));" +
                "var out=[];var seen={};" +
                "for(var i=0;i<cards.length&&out.length<limit;i++){var card=cards[i];" +
                "if(card.closest&&card.closest('.recommend-goods,[class*=\"recommend\"]')){continue;}" +
                "var raw=text(card);if(raw.indexOf('我要推广')<0&&raw.indexOf('一键领链')<0){continue;}" +
                "var anchors=Array.prototype.slice.call(card.querySelectorAll('a[href*=\"item.jd.com\"],a[href*=\"item.jd.hk\"]'));" +
                "var link='',name='',sku='';" +
                "for(var a=0;a<anchors.length;a++){var node=anchors[a];if(!visible(node)){continue;}" +
                "var href=hrefOf(node),id=skuOf(href);if(!id){continue;}" +
                "var title=norm(node.getAttribute('title')||node.innerText||'');" +
                "if(/我要推广|一键领链|查看全部|更多|清空|奖励活动|去报名/.test(title)){continue;}" +
                "if(!sku||title.length>name.length){link=href;sku=id;if(title.length>4){name=title;}}}" +
                "if(!sku||seen[sku]){continue;}seen[sku]=1;" +
                "if(!name){var titled=card.querySelector('p.two a[title],p[class*=two] a[title]');" +
                "if(titled){name=norm(titled.getAttribute('title')||titled.innerText||'');}}" +
                "var priceM=raw.match(/到手价\\s*[￥¥]?\\s*([0-9.]+)/)||raw.match(/[￥¥]\\s*([0-9.]+)/);" +
                "var rateM=raw.match(/佣金比例[:：]?\\s*([0-9.]+%)/);" +
                "var img=card.querySelector('img');" +
                "var image=img?(img.currentSrc||img.getAttribute('data-src')||img.src||''):'';" +
                UNION_CARD_SHOP_SCRIPT +
                "var store=shopName(card);if(!store){var nodes=card.querySelectorAll('a,span');" +
                "for(var s=0;s<nodes.length;s++){var st=text(nodes[s]);" +
                "if(st&&st.length<=50&&/旗舰店|专卖店|官方|店铺|专区|店$/.test(st)&&st.indexOf('我要推广')<0){store=st;break;}}" +
                "}" +
                "out.push({skuId:sku,productName:name,productLink:link,price:priceM?priceM[1]:''," +
                "priceText:raw,commissionRate:rateM?rateM[1]:'',storeName:store,imageUrl:image});}" +
                "return out;";
        try {
            Object raw = browser.executeScript(script, limit);
            if (raw == null) {
                return new ArrayList<JdUnionProductItem>();
            }
            com.fasterxml.jackson.databind.JsonNode rows = objectMapper.valueToTree(raw);
            for (com.fasterxml.jackson.databind.JsonNode row : rows) {
                if (row instanceof com.fasterxml.jackson.databind.node.ObjectNode item) {
                    String text = item.path("priceText").asText("");
                    item.remove("priceText");
                    JdPagePrice.Price price = JdPagePrice.read(text, item.path("price").asText(""));
                    item.put("price", price.amount());
                    item.put("priceField", price.field());
                }
            }
            List<JdUnionProductItem> items = objectMapper.convertValue(rows,
                    new TypeReference<List<JdUnionProductItem>>() {
                    });
            List<JdUnionProductItem> ready = new ArrayList<JdUnionProductItem>();
            if (items == null) {
                return ready;
            }
            for (JdUnionProductItem item : items) {
                if (item == null || Strings.isEmpty(item.getSkuId()) || !item.getSkuId().matches("\\d+")) {
                    continue;
                }
                if (Strings.isEmpty(item.getProductLink())) {
                    item.setProductLink("https://item.jd.com/" + item.getSkuId() + ".html");
                } else if (item.getProductLink().startsWith("//")) {
                    item.setProductLink("https:" + item.getProductLink());
                }
                item.setImageUrl(normalizeHttpUrl(item.getImageUrl()));
                String linkedSku = JdLoginState.skuIdFromLink(item.getProductLink());
                if (!item.getSkuId().equals(linkedSku) && !Strings.isEmpty(linkedSku)) {
                    item.setSkuId(linkedSku);
                }
                ready.add(item);
            }
            return ready;
        } catch (Exception e) {
            log.warn("Read JD union promotion cards fail, error={}", e.getMessage());
            return new ArrayList<JdUnionProductItem>();
        }
    }

    private JdUnionProductSearchRequest normalizeSearchRequest(JdUnionProductSearchRequest request, JdUnionConfig config) {
        if (request == null) {
            request = new JdUnionProductSearchRequest();
        }
        if (request.getMaxResults() == null || request.getMaxResults() <= 0) {
            request.setMaxResults(20);
        }
        if (request.getMaxResults() > 40) {
            request.setMaxResults(40);
        }
        if (Strings.isEmpty(request.getProfileName())) {
            request.setProfileName(Strings.isEmpty(config.getProfileName())
                    ? profileManager.defaultProfileName() : config.getProfileName());
        }
        request.setProfileName(profileManager.normalizeProfileName(request.getProfileName()));
        return request;
    }

    private PromotionUrlRequest toPromotionRequest(JdUnionProductSearchRequest request, JdUnionConfig config) {
        PromotionUrlRequest entryRequest = new PromotionUrlRequest();
        entryRequest.setKeyword(request.getKeyword());
        entryRequest.setAdSiteName(config.getDefaultAdSiteName());
        entryRequest.setMediaName(config.getDefaultMediaName());
        entryRequest.setProfileName(request.getProfileName());
        entryRequest.setForcePreflight(request.getForcePreflight());
        entryRequest.setKeepBrowserOpenOnLoginRequired(request.getKeepBrowserOpenOnLoginRequired());
        entryRequest.setDebugEnabled(request.getDebugEnabled());
        entryRequest.setDebugOutputDir(request.getDebugOutputDir());
        return normalizeRequest(entryRequest, config);
    }

    private JdUnionProductSearchResult createSearchResult(JdUnionProductSearchRequest request) {
        JdUnionProductSearchResult result = new JdUnionProductSearchResult();
        result.setTaskType(SEARCH_TASK_TYPE);
        result.setStatus(CustomCrawlStatus.FAILED);
        result.setKeyword(request.getKeyword());
        result.setProfileName(request.getProfileName());
        return result;
    }

    private void copyGate(JdUnionProductSearchResult result, PromotionUrlResult gate) {
        result.setCurrentUrl(gate.getCurrentUrl());
        result.setLoginRequired(gate.isLoginRequired());
        result.setFingerprintPassed(gate.isFingerprintPassed());
        result.getDiagnostics().putAll(gate.getDiagnostics());
        if (gate.getStatus() != null && gate.getStatus() != CustomCrawlStatus.FAILED) {
            result.setStatus(gate.getStatus());
        }
        if (!Strings.isEmpty(gate.getMessage())) {
            result.setMessage(gate.getMessage());
        }
    }

    private void fail(JdUnionProductSearchResult result, CustomCrawlStatus status, String message) {
        result.setStatus(status);
        result.setMessage(message == null ? "" : message);
        if (status == CustomCrawlStatus.LOGIN_REQUIRED) {
            result.setLoginRequired(true);
        }
    }

    private List<PromotionUrlResult> executeBatchInternal(List<String> keywords) {
        JdUnionConfig jdConfig = appConfig.getCustom().getJdUnion();
        List<PromotionUrlRequest> requests = createBatchRequests(keywords, jdConfig);
        List<PromotionUrlResult> results = new ArrayList<PromotionUrlResult>();
        List<DebugRecorder> debugs = new ArrayList<DebugRecorder>();
        for (PromotionUrlRequest request : requests) {
            PromotionUrlResult result = createResult(request);
            DebugRecorder debug = new DebugRecorder(request, jdConfig, objectMapper);
            if (debug.enabled()) {
                result.getDiagnostics().put("debugEnabled", true);
                result.getDiagnostics().put("debugOutputDir", debug.getTaskDir().toString());
            }
            results.add(result);
            debugs.add(debug);
        }
        if (requests.isEmpty()) {
            return results;
        }

        BrowserProfileManager.ProfileLease lease = null;
        taskDeadlineHolder.set(System.currentTimeMillis()
                + TimeUnit.MINUTES.toMillis(Math.max(1, appConfig.getCustom().getMaxTaskMinutes())
                * Math.max(1, requests.size())));
        try {
            lease = profileManager.acquire(requests.get(0).getProfileName(), createBrowserConfig(requests.get(0), jdConfig));
            Browser browser = lease.getBrowser();

            CrawlEntryResult entry = entryService.enter(browser, lease,
                    entryOptions(browser, requests.get(0), jdConfig, jdConfig.getEntireUrl(), TASK_TYPE, debugs.get(0)));
            for (PromotionUrlResult result : results) {
                applyEntryResult(result, entry);
            }
            debugs.get(0).snapshot(browser, "01-entry");
            if (!entry.isPassed()) {
                for (DebugRecorder debug : debugs) {
                    debug.snapshotText("01-entry-failed", entry.getMessage());
                }
                return results;
            }

            if (!preparePromotionWorkbench(browser, jdConfig, results.get(0), debugs.get(0))) {
                copyFailureToRemaining(results);
                return results;
            }

            for (int i = 0; i < requests.size(); i++) {
                PromotionUrlRequest request = requests.get(i);
                PromotionUrlResult result = results.get(i);
                DebugRecorder debug = debugs.get(i);
                try {
                    reserveProductVisit();
                    if (i > 0 && !ensurePromotionWorkbenchForNextJdKeyword(browser, jdConfig, result, debug)) {
                        continue;
                    }
                    runPromotionKeywordFlow(browser, request, jdConfig, result, debug);
                } catch (TimeoutException e) {
                    fail(result, CustomCrawlStatus.TIMEOUT, e.getMessage());
                    debug.snapshotText("99-timeout", result.getMessage());
                    failRemaining(results, i + 1, CustomCrawlStatus.TIMEOUT, e.getMessage());
                    return results;
                } catch (Exception e) {
                    log.warn("JD union batch promotion fail, keyword={}, profile={}, error={}",
                            "[product]", request.getProfileName(), e.getClass().getSimpleName());
                    fail(result, CustomCrawlStatus.FAILED, e.getMessage());
                    debug.snapshotText("99-failed", result.getMessage());
                }
            }
            return results;
        } catch (TimeoutException e) {
            failRemaining(results, 0, CustomCrawlStatus.TIMEOUT, e.getMessage());
            debugs.get(0).snapshotText("99-timeout", e.getMessage());
            return results;
        } catch (Exception e) {
            log.warn("JD union batch promotion fail, profile={}, error={}",
                    requests.get(0).getProfileName(), e.getMessage(), e);
            failRemaining(results, 0, CustomCrawlStatus.FAILED, e.getMessage());
            debugs.get(0).snapshotText("99-failed", e.getMessage());
            return results;
        } finally {
            tryClose(lease);
            taskDeadlineHolder.remove();
        }
    }

    private List<PromotionUrlRequest> createBatchRequests(List<String> keywords, JdUnionConfig config) {
        List<PromotionUrlRequest> requests = new ArrayList<PromotionUrlRequest>();
        if (keywords == null) {
            return requests;
        }
        for (String keyword : keywords) {
            if (Strings.isEmpty(keyword)) {
                throw new InvalidException("keyword is required");
            }
            PromotionUrlRequest request = new PromotionUrlRequest();
            request.setKeyword(keyword);
            request.setAdSiteName(config.getDefaultAdSiteName());
            requests.add(normalizeRequest(request, config));
        }
        return requests;
    }

    private void copyFailureToRemaining(List<PromotionUrlResult> results) {
        if (results.isEmpty()) {
            return;
        }
        PromotionUrlResult source = results.get(0);
        for (int i = 1; i < results.size(); i++) {
            PromotionUrlResult result = results.get(i);
            result.setCurrentUrl(source.getCurrentUrl());
            result.setLoginRequired(source.isLoginRequired());
            result.setFingerprintPassed(source.isFingerprintPassed());
            result.getDiagnostics().putAll(source.getDiagnostics());
            fail(result, source.getStatus(), source.getMessage());
        }
    }

    private void failRemaining(List<PromotionUrlResult> results, int startIndex, CustomCrawlStatus status, String message) {
        for (int i = Math.max(0, startIndex); i < results.size(); i++) {
            PromotionUrlResult result = results.get(i);
            if (result.getStatus() == CustomCrawlStatus.SUCCESS) {
                continue;
            }
            fail(result, status, message);
        }
    }

    /**
     * @param debug 开启调试时，登录拼图的截图和拖动前后页面存进本次任务的调试目录
     */
    private CrawlEntryOptions entryOptions(Browser browser, PromotionUrlRequest request, JdUnionConfig config,
            String initialUrl, String taskType, DebugRecorder debug) {
        CrawlEntryOptions options = createEntryOptions(request, config, initialUrl, taskType);
        Path puzzleDumpDir = debug == null ? null : debug.getTaskDir();
        options.setAutomaticLogin(() -> {
            JdCaptchaHandler captchaHandler = new JdCaptchaHandler();
            captchaHandler.setPuzzleDumpDir(puzzleDumpDir);
            return new JdUnionPasswordLogin(captchaHandler).attempt(browser, config, debug::snapshot,
                    candidate -> looksLikeJdLogin(candidate, config));
        });
        return options;
    }

    private CrawlEntryOptions createEntryOptions(PromotionUrlRequest request, JdUnionConfig config) {
        return createEntryOptions(request, config, config.getEntireUrl(), TASK_TYPE);
    }

    private CrawlEntryOptions createEntryOptions(PromotionUrlRequest request, JdUnionConfig config, String initialUrl) {
        return createEntryOptions(request, config, initialUrl, TASK_TYPE);
    }

    private CrawlEntryOptions createEntryOptions(PromotionUrlRequest request, JdUnionConfig config, String initialUrl,
            String taskType) {
        CrawlEntryOptions options = new CrawlEntryOptions();
        options.setTaskType(taskType);
        options.setProfileName(request.getProfileName());
        options.setPreflightEnabled(config.isPreflightEnabled());
        options.setPreflightUrl(config.getPreflightUrl());
        options.setPreflightStrict(config.isPreflightStrict());
        options.setPreflightCacheMinutes(config.getPreflightCacheMinutes());
        options.setForcePreflight(request.getForcePreflight() == null ? config.isForcePreflight() : request.getForcePreflight());
        options.setInitialUrl(Strings.isEmpty(initialUrl) ? config.getOverviewUrl() : initialUrl);
        options.setLoginUrlPrefix(config.getLoginUrlPrefix());
        options.setInitialPageTimeoutSeconds(config.getInitialPageTimeoutSeconds());
        options.setLoginWaitSeconds(config.getLoginWaitSeconds());
        options.setStepDelayMillis(config.getStepDelayMillis());
        options.setStepDelayRandomMillis(config.getStepDelayRandomMillis());
        options.setKeepBrowserOpenOnLoginRequired(request.getKeepBrowserOpenOnLoginRequired() == null
                ? config.isKeepBrowserOpenOnLoginRequired() : request.getKeepBrowserOpenOnLoginRequired());
        options.setKeepBrowserOpenSecondsOnLoginRequired(config.getKeepBrowserOpenSecondsOnLoginRequired());
        options.setLoginRequiredUrlMatcher(url -> isLoginRequired(url, config));
        // body 判登录：解决 overview/promanager URL 上仍显示登录页、却不进人工等待的问题
        options.setLoginRequiredBodyMatcher(this::looksLikeJdLoginBody);
        options.setLoggedInUrlMatcher(url -> isLoggedInUrl(url) || isOverviewUrl(url, config));
        options.setLoggedInBodyMatcher(this::looksLikeJdLoggedInBody);
        return options;
    }

    private void applyEntryResult(PromotionUrlResult result, CrawlEntryResult entry) {
        result.setFingerprintPassed(entry.isFingerprintPassed());
        result.setCurrentUrl(entry.getCurrentUrl());
        result.setLoginRequired(entry.isLoginRequired());
        result.getDiagnostics().putAll(entry.getDiagnostics());
        if (!entry.isPassed()) {
            fail(result, entry.getStatus(), entry.getMessage());
        }
    }

    private void applyEntryResult(JdUnionPromotionOrdersResult result, CrawlEntryResult entry) {
        result.setFingerprintPassed(entry.isFingerprintPassed());
        result.setCurrentUrl(entry.getCurrentUrl());
        result.setLoginRequired(entry.isLoginRequired());
        result.getDiagnostics().putAll(entry.getDiagnostics());
        if (!entry.isPassed()) {
            fail(result, entry.getStatus(), entry.getMessage());
        }
    }

    private void runPromotionFlow(Browser browser, PromotionUrlRequest request, JdUnionConfig config,
            PromotionUrlResult result, DebugRecorder debug) throws TimeoutException {
        if (Boolean.TRUE.equals(request.getFast())) {
            result.getDiagnostics().put("fastAjaxBeforeWorkbench", true);
            JdUnionPageApi.PromotionHit ajax = tryAjaxPromotion(browser, request, config, result, debug);
            if (result.getStatus() == CustomCrawlStatus.SUCCESS) return;
            result.getDiagnostics().put("fastPageFallback", true);
            if (preparePromotionWorkbench(browser, config, result, debug)) {
                runPromotionPageFlow(browser, request, config, result, debug, ajax);
            } else {
                fail(result, CustomCrawlStatus.FAILED, "JD Union workbench preparation failed");
            }
            return;
        }
        if (!preparePromotionWorkbench(browser, config, result, debug)) {
            return;
        }
        runPromotionKeywordFlow(browser, request, config, result, debug);
    }

    private boolean preparePromotionWorkbench(Browser browser, JdUnionConfig config, PromotionUrlResult result,
            DebugRecorder debug) throws TimeoutException {
        if (!enterPromotionWorkbench(browser, config, result, debug)) {
            return false;
        }
        result.setCurrentUrl(browser.getCurrentUrl());
        debug.snapshot(browser, "02-workbench-ready");
        return true;
    }

    private void runPromotionKeywordFlow(Browser browser, PromotionUrlRequest request, JdUnionConfig config,
            PromotionUrlResult result, DebugRecorder debug) throws TimeoutException {
        JdUnionPageApi.PromotionHit ajax = tryAjaxPromotion(browser, request, config, result, debug);
        if (result.getStatus() != CustomCrawlStatus.SUCCESS) {
            runPromotionPageFlow(browser, request, config, result, debug, ajax);
        }
    }

    private JdUnionPageApi.PromotionHit tryAjaxPromotion(Browser browser, PromotionUrlRequest request, JdUnionConfig config,
            PromotionUrlResult result, DebugRecorder debug) {
        long started = System.nanoTime();
        JdUnionPageApi.PromotionHit ajax = new JdUnionPageApi(objectMapper).promote(browser, request.getKeyword(),
                request.getMediaName(), request.getAdSiteName(),
                PromotionSlots.idOf(config.getAdSites(), request.getAdSiteName()),
                config.getDefaultMediaId(), config.getDefaultMediaType());
        result.getDiagnostics().put("ajaxPromotion", ajax.diagnostic);
        result.getDiagnostics().put("ajaxPromotionMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        if (ajax.success && !Strings.isEmpty(ajax.shortUrl) && !Strings.isEmpty(ajax.promotionToken)
                && publishPromotion(result, ajax.promotionUrl, ajax.productInfo, request.getKeyword(), "ajax")) {
            result.setPromotionToken(ajax.promotionToken);
            result.setShortUrl(ajax.shortUrl);
            result.setLongUrl(ajax.longUrl);
            rememberGeneratedIdentity(request, result);
            result.setCurrentUrl(browser.getCurrentUrl());
            keepAliveUrlStore.collect("jd", browser, result.getDiagnostics());
            debug.snapshot(browser, "14-promotion-link-ready");
            return ajax;
        }
        if (ajax.success) {
            result.getDiagnostics().put("ajaxPromotionValidation", result.getDiagnostics().get("validationErrors"));
            result.getDiagnostics().put("ajaxPromotionMissingShortUrl", Strings.isEmpty(ajax.shortUrl));
            result.getDiagnostics().put("ajaxPromotionMissingShortToken", Strings.isEmpty(ajax.promotionToken));
        }
        return ajax;
    }

    private void runPromotionPageFlow(Browser browser, PromotionUrlRequest request, JdUnionConfig config,
            PromotionUrlResult result, DebugRecorder debug, JdUnionPageApi.PromotionHit ajax) throws TimeoutException {
        result.getDiagnostics().put("channel", "page");
        if (!nativeSetSearchValue(browser, request.getKeyword())) {
            fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union search input not found or value not applied");
            result.getDiagnostics().put("body", bodySnippet(browser));
            debug.snapshot(browser, "03-search-input-missing");
            return;
        }
        debug.snapshot(browser, "03-search-input-ready");
        if (!nativeClickSearchButton(browser)) {
            fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union search button not found");
            result.getDiagnostics().put("body", bodySnippet(browser));
            debug.snapshot(browser, "04-search-button-missing");
            return;
        }
        // 必须等到「所有结果 共N件商品」或明确无结果；禁止用页面泛化的「共/件商品」提前退出
        String searchBody = waitPromotionSearchResult(browser, config, request.getKeyword(), result);
        if (searchBody == null) return;
        debug.snapshot(browser, "04-search-clicked");

        if (containsAny(searchBody, "访问频繁", "请求频繁", "操作频繁")) {
            fail(result, CustomCrawlStatus.FAILED, "京东访问频繁，请稍后重试");
            result.setErrorCode("UPSTREAM_RATE_LIMITED");
            return;
        }
        if (containsAny(searchBody, "抱歉，没有找到相关商品", "没有找到相关商品", "暂无相关商品")) {
            fail(result, CustomCrawlStatus.NOT_FOUND, "JD Union product not found");
            result.getDiagnostics().put("body", searchBody);
            debug.snapshot(browser, "05-search-no-result");
            return;
        }

        int searchResultCount = readSearchResultCount(searchBody);
        result.getDiagnostics().put("searchResultCount", searchResultCount);
        if (searchResultCount < 0) {
            ProductInfoDto precheckInfo = readProductInfo(browser, request.getKeyword());
            if (precheckInfo != null && jdProductMatchesKeyword(precheckInfo, request.getKeyword())) {
                log.info("JD Union search count not matched in text but card resolved, keyword={}", request.getKeyword());
                searchResultCount = 1;
                result.getDiagnostics().put("searchResultCountFallback", true);
            } else {
                fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union search result not ready");
                result.getDiagnostics().put("body", searchBody);
                debug.snapshot(browser, "06-search-result-not-ready");
                return;
            }
        }
        if (searchResultCount == 0) {
            fail(result, CustomCrawlStatus.NOT_FOUND, "JD Union product not found");
            result.getDiagnostics().put("body", searchBody);
            debug.snapshot(browser, "06-search-result-count-zero");
            return;
        }
        if (searchResultCount > 1) {
            fail(result, CustomCrawlStatus.MULTIPLE_MATCHED, "JD Union search result is not unique");
            result.getDiagnostics().put("body", bodySnippet(browser));
            debug.snapshot(browser, "06-search-result-not-unique");
            return;
        }
        ProductInfoDto productInfo = readProductInfo(browser, request.getKeyword());
        if (productInfo == null) {
            // 结果区刚渲染时再采一次
            Extends.sleep(Math.max(300, config.nextStepDelayMillis() / 2));
            productInfo = readProductInfo(browser, request.getKeyword());
        }
        if (productInfo == null) {
            fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union product info not found on search card");
            result.getDiagnostics().put("productInfoMissing", true);
            result.getDiagnostics().put("body", bodySnippet(browser));
            debug.snapshot(browser, "06-product-info-missing");
            return;
        }
        result.setProductInfo(productInfo);
        if (!jdProductMatchesKeyword(productInfo, request.getKeyword())) {
            fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union search result does not match keyword");
            result.getDiagnostics().put("body", bodySnippet(browser));
            result.getDiagnostics().put("productName", productInfo.getProductName());
            result.getDiagnostics().put("productLink", productInfo.getProductLink());
            debug.snapshot(browser, "06-product-info-not-matched");
            return;
        }
        debug.snapshot(browser, "06-product-info-collected");
        // 滚动+点击合并：避免多次 mouse wheel 假滚动像乱点
        String promoteKind = locateAndClickPrimaryPromoteButton(browser, request.getKeyword());
        if (Strings.isEmpty(promoteKind)) {
            failPromotionPage(result, "PROMOTION_ENTRY_MISSING", "未能点击商品推广入口");
            result.getDiagnostics().put("primaryPromoteScroll", readPrimaryPromoteScrollMetrics(browser));
            result.getDiagnostics().put("body", bodySnippet(browser));
            debug.snapshot(browser, "07-primary-promote-missing");
            return;
        }
        result.getDiagnostics().put("promoteButtonKind", promoteKind);
        result.getDiagnostics().put("primaryPromoteScroll", readPrimaryPromoteScrollMetrics(browser));
        debug.snapshot(browser, "07-primary-promote-clicked");

        if (!"一键领链".equals(promoteKind)) {
            // 权益弹层可选：仅文案出现时点，避免模糊匹配「继续推广」误点其它按钮
            if (pageTextContains(browser, "已获取权益，继续推广")) {
                waitAndClickText(browser, "已获取权益，继续推广", true, config, 4);
            } else if (pageTextContains(browser, "继续推广") && pageTextContains(browser, "权益")) {
                waitAndClickText(browser, "继续推广", true, config, 3);
            }
            debug.snapshot(browser, "08-rights-confirmed");
        }
        String dialogState = waitPromotionDialog(browser, config);
        if (Strings.isEmpty(dialogState)) {
            failPromotionPage(result, "PROMOTION_DIALOG_MISSING", "点击推广入口后未出现推广弹窗");
            debug.snapshot(browser, "08-promotion-dialog-missing");
            return;
        }
        if ("settings".equals(dialogState)) {
            String promotionType = config.getDefaultMediaType();
            if (!selectDialogRadio(browser, promotionType)) {
                failPromotionPage(result, "PROMOTION_MEDIA_TYPE_FAILED", "未能选择推广媒体类型");
                return;
            }
            humanStepPause(config);
            debug.snapshot(browser, "09-media-type-selected");
            if (!waitTextVisible(browser, "所属导购媒体", config, 4)) {
                selectDialogRadio(browser, promotionType);
                waitTextVisible(browser, "所属导购媒体", config, 4);
            }
            if (!selectGuideMedia(browser, request.getMediaName(), config)) {
                failPromotionPage(result, "PROMOTION_MEDIA_FAILED", "未能选择导购媒体");
                return;
            }
            humanStepPause(config);
            debug.snapshot(browser, "10-guide-media-selected");
            if (!preparePromotionSlot(browser, request.getAdSiteName(), config)) {
                failPromotionPage(result, "PROMOTION_SLOT_FAILED", "未能选择推广位");
                return;
            }
            humanStepPause(config);
            debug.snapshot(browser, "12-slot-name-selected");
            if (!Boolean.TRUE.equals(request.getFast())) HumanPageNoise.applyRandomNoise(browser, "jd-promotion");
            if (!waitAndClickDialogButton(browser, "获取推广链接", config, 6)) {
                failPromotionPage(result, "PROMOTION_GENERATE_FAILED", "未能点击获取推广链接");
                return;
            }
            debug.snapshot(browser, "13-generate-link-clicked");
        }

        Map<String, String> outputs = readPromotionOutputs(browser, config);
        String promotionUrl = outputs.get("shortUrl");
        String token = outputs.get("promotionToken");
        if (Strings.isEmpty(promotionUrl) || Strings.isEmpty(token)) {
            result.getDiagnostics().put("missingShortUrl", Strings.isEmpty(promotionUrl));
            result.getDiagnostics().put("missingShortToken", Strings.isEmpty(token));
            failPromotionPage(result, "PROMOTION_OUTPUT_MISSING", "未能完整读取推广短链和口令");
            result.getDiagnostics().put("promotionDialog", collectPromotionDialogDiagnostics(browser));
            result.getDiagnostics().put("body", bodySnippet(browser));
            debug.snapshot(browser, "14-promotion-link-missing");
            return;
        }
        if (!publishPromotion(result, promotionUrl, result.getProductInfo(), request.getKeyword(), "page")) {
            fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union product info validation failed");
            result.getDiagnostics().put("body", bodySnippet(browser));
            debug.snapshot(browser, "14-product-info-invalid");
            return;
        }
        result.setShortUrl(promotionUrl);
        result.setPromotionToken(token);
        if (!Strings.isEmpty(outputs.get("identityPromotionUrl"))) {
            result.getDiagnostics().put("identityPromotionUrl", outputs.get("identityPromotionUrl"));
        }
        if (ajax.success) result.setLongUrl(ajax.longUrl);
        rememberGeneratedIdentity(request, result);
        keepAliveUrlStore.collect("jd", browser, result.getDiagnostics());
        debug.snapshot(browser, "14-promotion-link-ready");
    }

    private void failPromotionPage(PromotionUrlResult result, String code, String message) {
        fail(result, CustomCrawlStatus.PAGE_CHANGED, message);
        result.setErrorCode(code);
        log.warn("JD Union promotion page step failed, code={}", code);
    }

    private String waitPromotionDialog(Browser browser, JdUnionConfig config) throws TimeoutException {
        long deadline = System.currentTimeMillis() + 6000;
        do {
            ensureTaskDeadline("getPromotionUrl.waitPromotionDialog");
            String state = browser.executeScript("""
                    function visible(e){for(var p=e;p&&p.nodeType===1;p=p.parentElement){var s=getComputedStyle(p);if(s.display==='none'||s.visibility==='hidden')return false;}var r=e.getBoundingClientRect();return r.width>0&&r.height>0;}
                    var roots=Array.from(document.querySelectorAll('.el-dialog,[role="dialog"],.modal,.ant-modal')).filter(visible);
                    for(var i=roots.length-1;i>=0;i--){var t=roots[i].innerText||'';
                      if(t.indexOf('生成推广链接')<0)continue;
                      if(/获取推广链接|网站推广|导购媒体推广|所属导购媒体/.test(t))return 'settings';
                      if(/短链接|京口令/.test(t))return 'output';}
                    return '';
                    """);
            if (!Strings.isEmpty(state)) return state;
            Extends.sleep(Math.max(180, Math.min(350, config.nextStepDelayMillis() / 2)));
        } while (System.currentTimeMillis() < deadline);
        return "";
    }

    private void runOrdersFlow(Browser browser, JdUnionPromotionOrdersRequest request, JdUnionConfig config,
            JdUnionPromotionOrdersResult result, DebugRecorder debug) throws TimeoutException {
        HumanPageNoise.applyRandomNoise(browser, "jd-orders");
        JdUnionPageApi.OrdersHit ajax = new JdUnionPageApi(objectMapper)
                .listOrders(browser, request.getStartTime(), request.getEndTime());
        result.getDiagnostics().put("ajaxOrders", ajax.diagnostic);
        if (ajax.success) {
            for (PromotionOrderItem item : ajax.orders) {
                normalizeOrderPromotionPosition(item, config.getAdSites());
            }
            result.setOrders(ajax.orders);
            result.setComplete(ajax.complete);
            result.setHasMore(ajax.hasMore);
            result.setPagesFetched(ajax.pagesFetched);
            result.setTotalCount(ajax.orders.size());
            result.setIncompleteReason(ajax.incompleteReason);
            List<String> validationErrors = JdResultChecks.orders(result.getOrders());
            if (!validationErrors.isEmpty()) {
                result.getDiagnostics().put("ajaxOrderValidation", validationErrors);
            } else {
                result.setStatus(CustomCrawlStatus.SUCCESS);
                result.setMessage("");
                result.setCurrentUrl(browser.getCurrentUrl());
                result.getDiagnostics().put("channel", "ajax");
                result.getDiagnostics().put("orderCount", ajax.orders.size());
                keepAliveUrlStore.collect("jd", browser, result.getDiagnostics());
                debug.snapshot(browser, "05-orders-ajax");
                return;
            }
        }
        result.getDiagnostics().put("channel", "page");
        if (!enterOrderPage(browser, config, result, debug)) {
            return;
        }
        collapseMessageNotice(browser, config);
        debug.snapshot(browser, "02-order-page-ready");
        HumanPageNoise.applyRandomNoise(browser, "jd-orders-page");

        LocalDate startDate = LocalDate.parse(request.getStartTime(), DATE_FORMATTER);
        LocalDate endDate = LocalDate.parse(request.getEndTime(), DATE_FORMATTER);
        if (!selectOrderDateRange(browser, startDate, endDate, config)) {
            fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union order date range picker not found");
            result.getDiagnostics().put("body", bodySnippet(browser));
            debug.snapshot(browser, "03-date-range-missing");
            return;
        }
        collapseMessageNotice(browser, config);
        debug.snapshot(browser, "03-date-range-selected");

        if (!nativeClickOrderSearchButton(browser)) {
            fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union order search button not found");
            result.getDiagnostics().put("body", bodySnippet(browser));
            debug.snapshot(browser, "04-search-button-missing");
            return;
        }
        Extends.sleep(config.nextStepDelayMillis() * 2L);
        scrollOrderPageBottom(browser, config);
        debug.snapshot(browser, "04-search-clicked");

        LinkedHashMap<String, PromotionOrderItem> orders = new LinkedHashMap<String, PromotionOrderItem>();
        List<String> previousPageKeys = Collections.emptyList();
        for (int pageNo = 1; pageNo <= 200; pageNo++) {
            ensureTaskDeadline("getPromotionOrders.pageLoop");
            List<PromotionOrderItem> pageOrders = readOrderRowsByScrolling(browser, config);
            List<String> pageKeys = new ArrayList<String>();
            int beforeSize = orders.size();
            for (PromotionOrderItem item : pageOrders) {
                String key = rowKey(item);
                pageKeys.add(key);
                if (!orders.containsKey(key)) {
                    orders.put(key, item);
                }
            }
            result.getDiagnostics().put("lastPageNo", pageNo);
            result.getDiagnostics().put("lastPageSize", pageOrders.size());
            result.getDiagnostics().put("lastPageNewSize", orders.size() - beforeSize);
            result.getDiagnostics().put("orderCount", orders.size());
            result.setOrders(new ArrayList<PromotionOrderItem>(orders.values()));
            debug.snapshot(browser, String.format("05-page-%03d-collected", pageNo));
            if (pageNo > 1 && (!pageKeys.isEmpty() && pageKeys.equals(previousPageKeys) || orders.size() == beforeSize)) {
                result.getDiagnostics().put("duplicatePageStop", true);
                break;
            }
            previousPageKeys = pageKeys;
            scrollOrderPageBottom(browser, config);
            if (!hasNextOrderPage(browser)) {
                break;
            }
            if (!nativeClickNextOrderPage(browser)) {
                break;
            }
            Extends.sleep(config.nextStepDelayMillis() * 2L);
        }

        result.setOrders(new ArrayList<PromotionOrderItem>(orders.values()));
        List<String> validationErrors = JdResultChecks.orders(result.getOrders());
        if (!validationErrors.isEmpty()) {
            fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union order item validation failed");
            result.getDiagnostics().put("validationErrors", validationErrors);
            result.getDiagnostics().put("orderCount", orders.size());
            debug.snapshot(browser, "05-orders-invalid");
            return;
        }
        result.setStatus(CustomCrawlStatus.SUCCESS);
        result.setMessage("");
        result.setComplete(true);
        result.setHasMore(false);
        result.setTotalCount(orders.size());
        result.getDiagnostics().put("orderCount", orders.size());
        keepAliveUrlStore.collect("jd", browser, result.getDiagnostics());
    }

    private List<PromotionOrderItem> readOrderRowsByScrolling(Browser browser, JdUnionConfig config) throws TimeoutException {
        LinkedHashMap<String, PromotionOrderItem> rows = new LinkedHashMap<String, PromotionOrderItem>();
        scrollOrderTableTop(browser);
        Extends.sleep(Math.max(300, config.nextStepDelayMillis() / 2));
        for (int i = 0; i < 80; i++) {
            ensureTaskDeadline("getPromotionOrders.readOrderRows");
            List<PromotionOrderItem> visibleRows = readOrderRows(browser);
            for (PromotionOrderItem row : visibleRows) {
                normalizeOrderPromotionPosition(row, config.getAdSites());
                ensureTaskDeadline("getPromotionOrders.productIdentity");
                if (!rows.containsKey(rowKey(row))) {
                    org.rx.crawler.task.common.OrderProductLinkReader.resolve(browser, row,
                            org.rx.crawler.task.price.PriceCodes.JD, Math.min(8, config.getPageTimeoutSeconds()));
                }
                rows.putIfAbsent(rowKey(row), row);
            }
            if (!scrollOrderRowsDown(browser)) {
                break;
            }
            Extends.sleep(Math.max(250, config.nextStepDelayMillis() / 3));
        }
        scrollOrderPageBottom(browser, config);
        return new ArrayList<PromotionOrderItem>(rows.values());
    }

    private String rowKey(PromotionOrderItem row) {
        return String.valueOf(row.getOrderNo()) + "|" + row.getOrderStatus() + "|" + row.getTime() + "|" + row.getEstimatedBillingAmount() + "|"
                + row.getEstimatedCommission() + "|" + row.getActualCommission() + "|" + row.getPromotionInfo() + "|"
                ;
    }

    private void scrollOrderTableTop(Browser browser) {
        browser.executeScript("var detail=document.querySelector('.order-detail-wrap')||document.querySelector('.order-list-wrap');" +
                "if(detail){detail.scrollIntoView({block:'start',inline:'nearest'});}" +
                "Array.prototype.slice.call(document.querySelectorAll('.el-table__body-wrapper,.order-list-wrap')).forEach(function(e){" +
                "try{e.scrollTop=0;}catch(ex){}" +
                "});");
    }

    private boolean scrollOrderRowsDown(Browser browser) {
        Boolean moved = browser.executeScript("function maxRoot(){return document.scrollingElement||document.documentElement||document.body;}" +
                "var table=document.querySelector('.order-list-wrap')||document.querySelector('.order-detail-wrap');" +
                "var root=maxRoot(), target=root;" +
                "if(table){var p=table;while(p){if(p.scrollHeight&&p.clientHeight&&p.scrollHeight>p.clientHeight+8){target=p;break;}p=p.parentElement;}}" +
                "var before=target.scrollTop||window.pageYOffset||0;" +
                "var max=(target.scrollHeight||document.documentElement.scrollHeight)-(target.clientHeight||window.innerHeight);" +
                "var next=Math.min(max,before+Math.max(420,Math.floor(window.innerHeight*0.75)));" +
                "if(target===root){window.scrollTo(0,next);target.scrollTop=next;}else{target.scrollTop=next;}" +
                "return next>before+5;");
        return Boolean.TRUE.equals(moved);
    }

    private void scrollOrderPageBottom(Browser browser, JdUnionConfig config) throws TimeoutException {
        for (int i = 0; i < 3; i++) {
            ensureTaskDeadline("getPromotionOrders.scrollPageBottom");
            browser.executeScript("function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                    "function canScroll(e){return e&&e.scrollHeight&&e.clientHeight&&e.scrollHeight>e.clientHeight+8;}" +
                    "function visible(el){var st=getComputedStyle(el),r=el.getBoundingClientRect();return st.display!=='none'&&st.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                    "var roots=[document.scrollingElement,document.documentElement,document.body];" +
                    "Array.prototype.slice.call(document.querySelectorAll('*')).forEach(function(e){if(canScroll(e)){roots.push(e);}});" +
                    "roots.forEach(function(e){try{e.scrollTop=e.scrollHeight;}catch(ex){}});" +
                    "window.scrollTo(0,Math.max(document.body.scrollHeight,document.documentElement.scrollHeight));" +
                    "var nodes=Array.prototype.slice.call(document.querySelectorAll('button,a,li,span,div'));" +
                    "var target=null;for(var j=nodes.length-1;j>=0;j--){var e=nodes[j],t=norm(e.innerText||e.textContent||e.getAttribute('aria-label')||e.title);" +
                    "if(visible(e)&&(t==='下一页'||t.indexOf('下一页')>=0)){target=e.closest('button,a,li,.pagination-wrap')||e;break;}}" +
                    "if(target){var p=target.parentElement;while(p){try{if(canScroll(p)){p.scrollTop=p.scrollHeight;}}catch(ex){}p=p.parentElement;}" +
                    "target.scrollIntoView({block:'center',inline:'center'});}");
            Extends.sleep(Math.max(300, config.nextStepDelayMillis()));
        }
    }

    private boolean enterOrderPage(Browser browser, JdUnionConfig config, JdUnionPromotionOrdersResult result,
            DebugRecorder debug) throws TimeoutException {
        browser.navigateUrl(config.getEntireUrl(), Browser.BODY_SELECTOR, config.getPageTimeoutSeconds());
        Extends.sleep(config.nextStepDelayMillis());
        result.setCurrentUrl(browser.getCurrentUrl());
        debug.snapshot(browser, "00-entire-loaded");
        if (isLoginRequired(result.getCurrentUrl(), config) && !recoverOrderLogin(browser, config, result, debug,
                "00-entire-login-required",
                "JD Union login expired before entering entire page. Finish login in the opened Chrome profile, then retry.")) {
            return false;
        }

        if (nativeClickByText(browser, "订单明细", true) || clickByText(browser, "订单明细", false)) {
            Extends.sleep(config.nextStepDelayMillis());
            debug.snapshot(browser, "00-order-menu-opened");
            if (nativeClickByText(browser, "推客推广订单明细", true) || clickByText(browser, "推客推广订单明细", false)) {
                Extends.sleep(config.nextStepDelayMillis() * 2L);
            }
        }
        if (!waitOrderPageReady(browser, config)) {
            browser.navigateUrl(config.getOrderUrl(), Browser.BODY_SELECTOR, config.getPageTimeoutSeconds());
            Extends.sleep(config.nextStepDelayMillis() * 2L);
        }
        result.setCurrentUrl(browser.getCurrentUrl());
        if (isLoginRequired(result.getCurrentUrl(), config) && !recoverOrderLogin(browser, config, result, debug,
                "00-order-login-required",
                "JD Union login expired before entering order page. Finish login in the opened Chrome profile, then retry.")) {
            return false;
        }
        if (waitOrderPageReady(browser, config)) {
            return true;
        }
        fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union promotion order page not found");
        result.getDiagnostics().put("body", bodySnippet(browser));
        debug.snapshot(browser, "00-order-page-not-found");
        return false;
    }

    private boolean waitOrderPageReady(Browser browser, JdUnionConfig config) throws TimeoutException {
        long deadline = System.currentTimeMillis() + Math.max(1, config.getInitialPageTimeoutSeconds()) * 1000L;
        while (System.currentTimeMillis() < deadline) {
            ensureTaskDeadline("getPromotionOrders.waitOrderPageReady");
            Extends.sleep(Math.max(1000, config.nextStepDelayMillis()));
            String body = bodySnippet(browser);
            if (containsAny(body, "时间范围", "查找订单", "订单状态", "预估佣金", "推客推广订单明细")) {
                return true;
            }
        }
        return false;
    }

    private boolean selectOrderDateRange(Browser browser, LocalDate startDate, LocalDate endDate, JdUnionConfig config) throws TimeoutException {
        if (!nativeClickOrderDateRange(browser)) {
            return false;
        }
        Extends.sleep(Math.max(1000, config.nextStepDelayMillis()));
        YearMonth startMonth = YearMonth.from(startDate);
        YearMonth endMonth = YearMonth.from(endDate);
        boolean startMonthReady = false;
        for (int i = 0; i < 36; i++) {
            ensureTaskDeadline("getPromotionOrders.selectStartMonth");
            List<String> months = readDatePickerMonths(browser);
            if (months.isEmpty()) {
                return false;
            }
            if (startMonth.equals(parseYearMonthText(months.get(0)))) {
                startMonthReady = true;
                break;
            }
            YearMonth left = parseYearMonthText(months.get(0));
            boolean clicked;
            if (left != null && left.isAfter(startMonth)) {
                clicked = nativeClickDatePickerNav(browser, false);
            } else {
                clicked = nativeClickDatePickerNav(browser, true);
            }
            if (!clicked) {
                return false;
            }
            Extends.sleep(config.nextStepDelayMillis());
        }
        if (!startMonthReady) {
            return false;
        }
        if (!nativeClickDateInPicker(browser, startDate, true)) {
            return false;
        }
        Extends.sleep(config.nextStepDelayMillis());
        List<String> months = readDatePickerMonths(browser);
        YearMonth left = months.isEmpty() ? null : parseYearMonthText(months.get(0));
        if (endMonth.equals(left)) {
            return nativeClickDateInPicker(browser, endDate, true);
        }
        boolean endMonthReady = false;
        for (int i = 0; i < 36; i++) {
            ensureTaskDeadline("getPromotionOrders.selectEndMonth");
            months = readDatePickerMonths(browser);
            if (months.isEmpty()) {
                return false;
            }
            YearMonth right = months.size() > 1 ? parseYearMonthText(months.get(1)) : null;
            if (endMonth.equals(right)) {
                endMonthReady = true;
                break;
            }
            boolean clicked;
            if (right != null && right.isAfter(endMonth)) {
                clicked = nativeClickDatePickerNav(browser, false);
            } else {
                clicked = nativeClickDatePickerNav(browser, true);
            }
            if (!clicked) {
                return false;
            }
            Extends.sleep(config.nextStepDelayMillis());
        }
        if (!endMonthReady) {
            return false;
        }
        return nativeClickDateInPicker(browser, endDate, false);
    }

    private void collapseMessageNotice(Browser browser, JdUnionConfig config) {
        Boolean clicked = browser.executeScript("function visible(el){var st=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return st.display!=='none'&&st.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "var pops=Array.prototype.slice.call(document.querySelectorAll('.popover-msg-pop,.el-popover'));" +
                "for(var i=0;i<pops.length;i++){var pop=pops[i];if(!visible(pop)||norm(pop.innerText).indexOf('消息公告')<0){continue;}" +
                "var nodes=Array.prototype.slice.call(pop.querySelectorAll('button,a,span,div'));" +
                "for(var j=0;j<nodes.length;j++){var e=nodes[j];if(visible(e)&&norm(e.innerText||e.textContent)==='收起'){e.click();return true;}}" +
                "}" +
                "return false;");
        if (Boolean.TRUE.equals(clicked)) {
            Extends.sleep(Math.max(300, config.nextStepDelayMillis()));
        }
    }

    private boolean nativeClickOrderDateRange(Browser browser) {
        String selector = "[data-rx-jd-order-date-range='1']";
        Boolean marked = browser.executeScript("var attr='data-rx-jd-order-date-range';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var st=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return st.display!=='none'&&st.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled&&!el.readOnly;}" +
                "function rect(el){return el.getBoundingClientRect();}" +
                "var labels=Array.prototype.slice.call(document.querySelectorAll('label,span,div,p'));" +
                "var label=null;for(var i=0;i<labels.length;i++){var t=norm(labels[i].innerText||labels[i].textContent);" +
                "if(visible(labels[i])&&t.indexOf('时间范围')>=0&&t.length<=10){label=labels[i];break;}}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('input,.el-date-editor,.ant-picker,.date-picker,[role=\"combobox\"]'));" +
                "var best=null,bestScore=999999;" +
                "for(var j=0;j<nodes.length;j++){var e=nodes[j];if(!visible(e)){continue;}var meta=norm(e.innerText||e.value||e.getAttribute('placeholder')||e.className||'');" +
                "var er=rect(e),score=999999;if(label){var lr=rect(label),dy=Math.abs((er.top+er.bottom)/2-(lr.top+lr.bottom)/2),dx=er.left-lr.right;if(dx>=-30&&dy<60){score=dy*20+Math.max(0,dx)+er.width/10;}}" +
                "if(score===999999&&(/日期|时间|开始|结束|date|range/i).test(meta)){score=er.top+er.left/10;}" +
                "if(score<bestScore){best=e;bestScore=score;}}" +
                "if(!best){return false;}var target=best.closest('.el-date-editor,.ant-picker,[role=\"combobox\"]')||best;" +
                "target.setAttribute(attr,'1');target.scrollIntoView({block:'center',inline:'center'});return true;");
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private List<String> readDatePickerMonths(Browser browser) {
        List<String> months = browser.executeScript("function visible(el){var st=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return st.display!=='none'&&st.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "var picker=Array.prototype.slice.call(document.querySelectorAll('.el-date-range-picker,.ant-picker-dropdown')).filter(visible)[0];" +
                "if(!picker){return [];}" +
                "var nodes=Array.prototype.slice.call(picker.querySelectorAll('.el-date-range-picker__header div,.ant-picker-header-view'));" +
                "var items=[];for(var i=0;i<nodes.length;i++){var e=nodes[i],t=norm(e.innerText||e.textContent);" +
                "if(visible(e)&&/^\\d{4}年\\d{1,2}月$/.test(t)){var r=e.getBoundingClientRect();items.push({text:t,top:r.top,left:r.left});}}" +
                "items.sort(function(a,b){return Math.abs(a.top-b.top)>20?a.top-b.top:a.left-b.left;});" +
                "var out=[];for(var j=0;j<items.length;j++){if(out.indexOf(items[j].text)<0){out.push(items[j].text);}}" +
                "return out;");
        return months == null ? Collections.emptyList() : months;
    }

    private YearMonth parseYearMonthText(String text) {
        if (Strings.isEmpty(text)) {
            return null;
        }
        Matcher matcher = Pattern.compile("(\\d{4})年(\\d{1,2})月").matcher(text);
        if (!matcher.find()) {
            return null;
        }
        return YearMonth.of(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)));
    }

    private boolean nativeClickDatePickerNav(Browser browser, boolean next) {
        String selector = "[data-rx-jd-picker-nav='1']";
        Boolean marked = browser.executeScript("var next=arguments[0],attr='data-rx-jd-picker-nav';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function visible(el){var st=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return st.display!=='none'&&st.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled&&el.getAttribute('aria-disabled')!=='true';}" +
                "var picker=Array.prototype.slice.call(document.querySelectorAll('.el-date-range-picker,.ant-picker-dropdown')).filter(visible)[0];" +
                "if(!picker){return false;}" +
                "var nodes=next?picker.querySelectorAll('.el-icon-arrow-right,.ant-picker-header-next-btn'):picker.querySelectorAll('.el-icon-arrow-left,.ant-picker-header-prev-btn');" +
                "var best=null,bestScore=999999;" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)){continue;}var r=e.getBoundingClientRect();" +
                "var score=next?(window.innerWidth-r.left):r.left;if(score<bestScore){best=e;bestScore=score;}}" +
                "if(!best){return false;}best.setAttribute(attr,'1');best.scrollIntoView({block:'center',inline:'center'});return true;", next);
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean nativeClickDateInPicker(Browser browser, LocalDate date, boolean leftPanel) {
        String selector = "[data-rx-jd-picker-day='1']";
        Boolean marked = browser.executeScript("var day=String(arguments[0]),leftPanel=arguments[1],attr='data-rx-jd-picker-day';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function visible(el){var st=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return st.display!=='none'&&st.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled&&el.getAttribute('aria-disabled')!=='true';}" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function badClass(el){var c=((el.className||'')+'').toLowerCase();return /disabled|prev-month|next-month|off/.test(c);}" +
                "var picker=Array.prototype.slice.call(document.querySelectorAll('.el-date-range-picker,.ant-picker-dropdown')).filter(visible)[0];" +
                "if(!picker){return false;}" +
                "var panel=picker.querySelector(leftPanel?'.el-date-range-picker__content.is-left':'.el-date-range-picker__content.is-right')||picker;" +
                "var cells=Array.prototype.slice.call(panel.querySelectorAll('td,button,span,div'));" +
                "var candidates=[];for(var i=0;i<cells.length;i++){var e=cells[i];if(!visible(e)||badClass(e)){continue;}var t=norm(e.innerText||e.textContent||e.getAttribute('aria-label'));" +
                "if(t!==day){continue;}var r=e.getBoundingClientRect();if(r.width>80||r.height>80||r.top<80){continue;}candidates.push({el:e,left:r.left,top:r.top,area:r.width*r.height});}" +
                "if(candidates.length===0){return false;}candidates.sort(function(a,b){return leftPanel?(a.left-b.left):(b.left-a.left);});" +
                "var target=candidates[0].el.closest('td,button')||candidates[0].el;target.setAttribute(attr,'1');target.scrollIntoView({block:'center',inline:'center'});return true;", date.getDayOfMonth(), leftPanel);
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean nativeClickOrderSearchButton(Browser browser) {
        return nativeClickByText(browser, "查找订单", true) || clickByText(browser, "查询", true) || clickByText(browser, "搜索", true);
    }

    private List<PromotionOrderItem> readOrderRows(Browser browser) {
        String tableHtml = browser.executeScript("function norm(s){return (s||'').replace(/\\s+/g,' ').trim();}" +
                "function visible(el){var st=getComputedStyle(el),r=el.getBoundingClientRect();return st.display!=='none'&&st.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "function cellText(el){return norm(el.innerText||el.textContent||el.value||'');}" +
                "var bodies=Array.prototype.slice.call(document.querySelectorAll('table.el-table__body'));" +
                "for(var i=0;i<bodies.length;i++){var t=bodies[i];if(visible(t)&&t.querySelectorAll('tr').length>0){return t.outerHTML;}}" +
                "var tables=Array.prototype.slice.call(document.querySelectorAll('table'));" +
                "var best=null,bestScore=-1;for(var i=0;i<tables.length;i++){var t=tables[i];if(!visible(t)){continue;}var tx=cellText(t),score=0;" +
                "['订单状态','预估计佣金额','预估佣金','佣金比例','分成比例','实际计佣金额','实际佣金','推广信息','订单类型'].forEach(function(k){if(tx.indexOf(k)>=0){score++;}});" +
                "if(score>bestScore){best=t;bestScore=score;}}" +
                "return best&&bestScore>0?best.outerHTML:'';");
        List<PromotionOrderItem> items = parseOrderRowsFromHtml(tableHtml);
        if (!items.isEmpty()) {
            return items;
        }

        List<Map<String, Object>> rows = browser.executeScript("function norm(s){return (s||'').replace(/\\s+/g,' ').trim();}" +
                "function visible(el){var st=getComputedStyle(el),r=el.getBoundingClientRect();return st.display!=='none'&&st.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "function cellText(el){return norm(el.innerText||el.textContent||el.value||'');}" +
                "var bodies=Array.prototype.slice.call(document.querySelectorAll('table.el-table__body')).filter(visible);" +
                "var out=[];for(var b=0;b<bodies.length;b++){var trs=Array.prototype.slice.call(bodies[b].querySelectorAll('tr')).filter(visible);" +
                "for(var r=0;r<trs.length;r++){var cells=Array.prototype.slice.call(trs[r].querySelectorAll('td'));" +
                "if(cells.length<3){continue;}var all=cellText(trs[r]);if(!all||all.indexOf('暂无')>=0||all.indexOf('没有')>=0){continue;}" +
                "var product=cellText(cells[0]),order=cellText(cells[1]),time=cellText(cells[3]),qty=cellText(cells[10]),promo=cellText(cells[11]);" +
                "out.push({productName:product,orderNo:(order.match(/\\b\\d{10,24}\\b/)||[''])[0],orderStatus:cellText(cells[2]),time:time,orderTime:time,estimatedBillingAmount:cellText(cells[4])," +
                "estimatedCommission:cellText(cells[5]),commissionRate:cellText(cells[6]),shareRate:cellText(cells[7]),actualBillingAmount:cellText(cells[8])," +
                "actualCommission:cellText(cells[9]),quantity:qty,promotionInfo:promo,promotionPosition:promo,orderType:cellText(cells[12])});}}" +
                "if(out.length>0){return out;}" +
                "var tables=Array.prototype.slice.call(document.querySelectorAll('table'));" +
                "var best=null,bestScore=-1;for(var i=0;i<tables.length;i++){var t=tables[i];if(!visible(t)){continue;}var tx=cellText(t),score=0;" +
                "['订单状态','预估计佣金额','预估佣金','佣金比例','分成比例','实际计佣金额','实际佣金','推广信息','订单类型'].forEach(function(k){if(tx.indexOf(k)>=0){score++;}});" +
                "if(score>bestScore){best=t;bestScore=score;}}" +
                "if(!best||bestScore<=0){return [];}" +
                "var trs=Array.prototype.slice.call(best.querySelectorAll('tr')).filter(visible);if(trs.length===0){return [];}" +
                "for(var r=0;r<trs.length;r++){var cells=Array.prototype.slice.call(trs[r].querySelectorAll('td'));if(cells.length<3){continue;}" +
                "var all=cellText(trs[r]);if(!all||all.indexOf('暂无')>=0||all.indexOf('没有')>=0){continue;}" +
                "var product=cellText(cells[0]),order=cellText(cells[1]),time=cellText(cells[3]),qty=cellText(cells[10]),promo=cellText(cells[11]);" +
                "out.push({productName:product,orderNo:(order.match(/\\b\\d{10,24}\\b/)||[''])[0],orderStatus:cellText(cells[2]),time:time,orderTime:time,estimatedBillingAmount:cellText(cells[4])," +
                "estimatedCommission:cellText(cells[5]),commissionRate:cellText(cells[6]),shareRate:cellText(cells[7]),actualBillingAmount:cellText(cells[8])," +
                "actualCommission:cellText(cells[9]),quantity:qty,promotionInfo:promo,promotionPosition:promo,orderType:cellText(cells[12])});}" +
                "return out;");
        if (rows == null || rows.isEmpty()) {
            return new ArrayList<PromotionOrderItem>();
        }
        List<PromotionOrderItem> fallback = new ArrayList<PromotionOrderItem>();
        for (Map<String, Object> row : rows) {
            PromotionOrderItem item = objectMapper.convertValue(row, PromotionOrderItem.class);
            fillOrderNumbers(item, String.valueOf(row.get("orderNo")));
            fillTimeInfo(item, item.getTime());
            fillQuantityInfo(item, item.getQuantity());
            fillPromotionInfo(item, item.getPromotionInfo());
            fallback.add(item);
        }
        return fallback;
    }

    private List<PromotionOrderItem> parseOrderRowsFromHtml(String html) {
        if (Strings.isEmpty(html)) {
            return new ArrayList<PromotionOrderItem>();
        }
        try {
            Document document = Jsoup.parse(html);
            Element table = document.selectFirst("table.el-table__body");
            if (table == null) {
                table = document.selectFirst("table");
            }
            if (table == null) {
                return new ArrayList<PromotionOrderItem>();
            }

            Elements trs = table.select("tr");
            List<PromotionOrderItem> items = new ArrayList<PromotionOrderItem>();
            for (Element tr : trs) {
                Elements cells = tr.select("td");
                if (cells.size() < 3) {
                    continue;
                }
                String rowText = normalizeOrderCellText(tr.text());
                if (Strings.isEmpty(rowText) || containsAny(rowText, "暂无", "没有", "无数据")) {
                    continue;
                }

                PromotionOrderItem item = new PromotionOrderItem();
                fillProductInfo(item, cells.get(0));
                fillOrderNumbers(item, cellTextAt(cells, 1));
                item.setOrderStatus(cellTextAt(cells, 2));
                fillTimeInfo(item, cellTextAt(cells, 3));
                item.setEstimatedBillingAmount(cellTextAt(cells, 4));
                item.setEstimatedCommission(cellTextAt(cells, 5));
                item.setCommissionRate(cellTextAt(cells, 6));
                item.setShareRate(cellTextAt(cells, 7));
                item.setActualBillingAmount(cellTextAt(cells, 8));
                item.setActualCommission(cellTextAt(cells, 9));
                fillQuantityInfo(item, cellTextAt(cells, 10));
                fillPromotionInfo(item, cellTextAt(cells, 11));
                if (Strings.isEmpty(item.getOrderNo())) {
                    continue;
                }
                items.add(item);
            }
            return items;
        } catch (Exception e) {
            log.debug("Parse JD union order rows from html fail, error={}", e.getMessage());
            return new ArrayList<PromotionOrderItem>();
        }
    }

    private void fillProductInfo(PromotionOrderItem item, Element cell) {
        item.setProductName(elementText(cell, ".sku-name"));
        item.setProductLink(elementAttr(cell, "a[href]", "href"));
        for (Element link : cell.select("a[href]")) {
            if (!Strings.isEmpty(JdLoginState.skuIdFromLink(link.attr("href")))) {
                item.setProductLink(link.attr("href"));
                break;
            }
        }
        item.setSkuId(JdLoginState.skuIdFromLink(item.getProductLink()));
        item.setProductPrice(elementText(cell, ".price"));
        item.setStoreName(elementText(cell, ".shop-name"));
        if (Strings.isEmpty(item.getProductName())) {
            item.setProductName(cellTextAt(new Elements(cell), 0));
        }
    }

    private void fillOrderNumbers(PromotionOrderItem item, String orderText) {
        Matcher matcher = Pattern.compile("\\b\\d{10,24}\\b").matcher(orderText == null ? "" : orderText);
        if (matcher.find()) {
            item.setOrderNo(matcher.group());
        }
        Matcher mainMatcher = Pattern.compile("主单号[:：]?\\s*(\\d{10,24})").matcher(orderText == null ? "" : orderText);
        if (mainMatcher.find()) {
            item.setMainOrderNo(mainMatcher.group(1));
        }
    }

    private void fillTimeInfo(PromotionOrderItem item, String timeText) {
        item.setTime(timeText);
        item.setOrderTime(extractLabeledValue(timeText, "下单时间", "完成时间", "结算时间"));
        item.setFinishTime(extractLabeledValue(timeText, "完成时间", "结算时间"));
        if ("--".equals(item.getFinishTime())) {
            item.setFinishTime(null);
        }
        item.getExtensions().put("rawPlatformSettleTime", extractLabeledValue(timeText, "结算时间"));
        if (Strings.isEmpty(item.getOrderTime())) {
            Matcher clock = Pattern.compile("\\d{4}-\\d{2}-\\d{2}(?:\\s+\\d{2}:\\d{2}:\\d{2})?")
                    .matcher(timeText == null ? "" : timeText);
            if (clock.find()) {
                item.setOrderTime(clock.group());
            }
        }
        org.rx.crawler.task.order.OrderFields.applyTimeSemantics(item, "jd");
    }

    private void fillQuantityInfo(PromotionOrderItem item, String quantityText) {
        item.setQuantity(quantityText);
        item.setProductQuantity(quantityValue(quantityText, "商品数量"));
        item.setAfterSaleQuantity(quantityValue(quantityText, "售后数量"));
        item.setReturnQuantity(quantityValue(quantityText, "退货数量"));
        item.getExtensions().put("rawQuantity", quantityText);
        item.getExtensions().put("afterSaleQuantity", item.getAfterSaleQuantity());
        item.getExtensions().put("returnQuantity", item.getReturnQuantity());
        item.getExtensions().put("rawOrderStatus", item.getOrderStatus());
        if (positiveQuantity(item.getAfterSaleQuantity()) || positiveQuantity(item.getReturnQuantity())) {
            item.setNormalizedStatus("INVALID");
        } else {
            item.setNormalizedStatus(org.rx.crawler.task.order.OrderFields.normalizedStatus("jd", item.getOrderStatus(), item.getExtensions()));
        }
    }

    private String quantityValue(String text, String label) {
        Matcher matcher = Pattern.compile(Pattern.quote(label) + "[:：]?\\s*(\\d+)(?!\\d)")
                .matcher(text == null ? "" : text);
        return matcher.find() ? matcher.group(1) : "";
    }

    private boolean positiveQuantity(String value) {
        return value != null && value.matches("\\d+") && new java.math.BigInteger(value).signum() > 0;
    }

    private void fillPromotionInfo(PromotionOrderItem item, String promotionText) {
        item.setPromotionInfo(promotionText);
        String raw = promotionText == null ? "" : promotionText;
        Matcher id = Pattern.compile("推广位\\s*id[:：]?\\s*([A-Za-z0-9_-]+)", Pattern.CASE_INSENSITIVE).matcher(raw);
        String positionId = id.find() ? id.group(1) : "";
        String positionName = extractLabeledValue(raw, "推广位名称", "推广位id", "推广位Id", "pid", "PID").trim();
        item.setPromotionPosition(Strings.isEmpty(positionName) ? positionId : positionName);
        item.getExtensions().put("rawPromotionInfo", raw);
        item.getExtensions().put("rawPromotionPosition", item.getPromotionPosition());
        if (!Strings.isEmpty(positionId)) item.getExtensions().put("promotionPositionId", positionId);
        if (!Strings.isEmpty(positionName)) item.getExtensions().put("rawPromotionPositionName", positionName);
    }

    static void normalizeOrderPromotionPosition(PromotionOrderItem item, List<PromotionSlot> slots) {
        if (item == null) return;
        String raw = item.getPromotionPosition();
        if (Strings.isEmpty(raw)) return;
        item.getExtensions().putIfAbsent("rawPromotionPosition", raw);
        // An explicit page/API name wins, even when a different legacy ID is also present.
        Object explicitName = item.getExtensions().get("rawPromotionPositionName");
        if (explicitName != null && !explicitName.toString().isBlank()) return;
        String resolved = PromotionSlots.nameById(slots, raw);
        if (!Strings.isEmpty(resolved)) {
            item.getExtensions().putIfAbsent("promotionPositionId", raw);
            item.setPromotionPosition(resolved);
            item.setPromotionInfo("推广位名称: " + resolved);
        }
    }

    private String elementText(Element root, String selector) {
        if (root == null) {
            return "";
        }
        Element element = root.selectFirst(selector);
        return element == null ? "" : normalizeOrderCellText(element.hasAttr("title") ? element.attr("title") : element.text());
    }

    private String elementAttr(Element root, String selector, String attr) {
        if (root == null) {
            return "";
        }
        Element element = root.selectFirst(selector);
        return element == null ? "" : normalizeOrderCellText(element.attr(attr));
    }

    private String extractLabeledValue(String text, String label, String... nextLabels) {
        if (Strings.isEmpty(text)) {
            return "";
        }
        String escapedLabel = Pattern.quote(label);
        StringBuilder pattern = new StringBuilder(escapedLabel).append("[:：]?\\s*(.*?)");
        if (nextLabels == null || nextLabels.length == 0) {
            pattern.append("$");
        } else {
            pattern.append("(?=");
            for (int i = 0; i < nextLabels.length; i++) {
                if (i > 0) {
                    pattern.append("|");
                }
                pattern.append(Pattern.quote(nextLabels[i])).append("[:：]?");
            }
            pattern.append("|$)");
        }
        Matcher matcher = Pattern.compile(pattern.toString()).matcher(text);
        return matcher.find() ? normalizeOrderCellText(matcher.group(1)) : "";
    }

    private String cellTextAt(Elements cells, int index) {
        if (cells == null || index < 0 || index >= cells.size()) {
            return "";
        }
        return normalizeOrderCellText(cells.get(index).text());
    }

    private String normalizeOrderCellText(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").trim();
    }

    private boolean hasNextOrderPage(Browser browser) {
        Boolean ok = browser.executeScript("function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var st=getComputedStyle(el),r=el.getBoundingClientRect();return st.display!=='none'&&st.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "function disabled(el){var c=((el.className||'')+'').toLowerCase();return !!el.disabled||el.getAttribute('aria-disabled')==='true'||/disabled|stop-prev-next|is-disabled/.test(c);}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('.pagination-wrap .next,.pagination-wrap [class*=next]'));" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)){continue;}var t=norm(e.innerText||e.textContent||e.getAttribute('aria-label')||e.title);" +
                "if(t==='下一页'||/下一页/.test(t)||/next/.test(((e.className||'')+'').toLowerCase())){var target=e.closest('button,a,li,span')||e;if(!disabled(target)&&!disabled(e)){return true;}}}" +
                "return false;");
        return Boolean.TRUE.equals(ok);
    }

    private boolean nativeClickNextOrderPage(Browser browser) {
        String selector = "[data-rx-jd-next-page='1']";
        Boolean marked = browser.executeScript("var attr='data-rx-jd-next-page';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var st=getComputedStyle(el),r=el.getBoundingClientRect();return st.display!=='none'&&st.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "function disabled(el){var c=((el.className||'')+'').toLowerCase();return !!el.disabled||el.getAttribute('aria-disabled')==='true'||/disabled|stop-prev-next|is-disabled/.test(c);}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('.pagination-wrap .next,.pagination-wrap [class*=next]'));" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)){continue;}var t=norm(e.innerText||e.textContent||e.getAttribute('aria-label')||e.title);" +
                "if(t==='下一页'||/下一页/.test(t)||/next/.test(((e.className||'')+'').toLowerCase())){var target=e.closest('button,a,li,span')||e;if(!disabled(target)&&!disabled(e)){target.setAttribute(attr,'1');target.scrollIntoView({block:'center',inline:'center'});return true;}}}" +
                "return false;");
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean enterPromotionWorkbench(Browser browser, JdUnionConfig config, PromotionUrlResult result,
            DebugRecorder debug)
            throws TimeoutException {
        // entry 已打开 overview 时避免重复 navigate（减少无意义整页跳转/刷新感）
        if (!isAlreadyOnJdOverview(browser, config)) {
            browser.navigateUrl(config.getOverviewUrl(), Browser.BODY_SELECTOR, config.getPageTimeoutSeconds());
            Extends.sleep(Math.max(250, config.nextStepDelayMillis() / 2));
            debug.snapshot(browser, "00-overview-loaded");
        } else {
            result.getDiagnostics().put("overviewNavigateSkipped", true);
            debug.snapshot(browser, "00-overview-reused");
        }
        result.setCurrentUrl(browser.getCurrentUrl());
        if (!ensureLoggedInOrWait(browser, config, result, debug, "00-overview-login-required",
                "JD Union login required on overview. Finish login in the opened Chrome profile.")) {
            return false;
        }

        if (!nativeClickByText(browser, "我要推广", true) && !clickByText(browser, "我要推广", false)) {
            result.getDiagnostics().put("leftMenuMissing", true);
            result.getDiagnostics().put("overviewBody", bodySnippet(browser));
            debug.snapshot(browser, "00-left-menu-missing");
            // 未登录时禁止再跳 proManager（会触发站点登录页/刷新，且 URL 仍可能像工作台）
            if (looksLikeJdLogin(browser, config)) {
                if (!ensureLoggedInOrWait(browser, config, result, debug, "00-left-menu-login-required",
                        "JD Union login required (left menu missing). Finish login in the opened Chrome profile.")) {
                    return false;
                }
                // 登录完成后重试一次菜单
                if (nativeClickByText(browser, "我要推广", true) || clickByText(browser, "我要推广", false)) {
                    Extends.sleep(config.nextStepDelayMillis());
                    debug.snapshot(browser, "00-left-menu-opened-after-login");
                } else {
                    fail(result, CustomCrawlStatus.PAGE_CHANGED,
                            "JD Union left menu still missing after login");
                    result.getDiagnostics().put("body", bodySnippet(browser));
                    debug.snapshot(browser, "00-left-menu-still-missing");
                    return false;
                }
            } else {
                // 已登录但菜单结构变化时，才允许直达工作台 URL
                browser.navigateUrl(config.getWorkbenchUrl(), Browser.BODY_SELECTOR, config.getPageTimeoutSeconds());
                Extends.sleep(config.nextStepDelayMillis());
                result.setCurrentUrl(browser.getCurrentUrl());
                debug.snapshot(browser, "00-workbench-loaded");
                if (!ensureLoggedInOrWait(browser, config, result, debug, "00-workbench-login-required",
                        "JD Union login required on workbench. Finish login in the opened Chrome profile.")) {
                    return false;
                }
                if (waitPromotionWorkbenchReady(browser, config, result)) {
                    debug.snapshot(browser, "00-workbench-ready");
                    return true;
                }
                fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union promotion workbench not found");
                result.getDiagnostics().put("body", bodySnippet(browser));
                debug.snapshot(browser, "00-workbench-not-found");
                return false;
            }
        } else {
            Extends.sleep(Math.max(200, config.nextStepDelayMillis() / 2));
            debug.snapshot(browser, "00-left-menu-opened");
        }

        if (!nativeClickByText(browser, "商品推广", true) && !clickByText(browser, "商品推广", false)) {
            if (looksLikeJdLogin(browser, config)) {
                if (!ensureLoggedInOrWait(browser, config, result, debug, "00-product-menu-login-required",
                        "JD Union login required before product promotion menu.")) {
                    return false;
                }
                if (!nativeClickByText(browser, "商品推广", true) && !clickByText(browser, "商品推广", false)) {
                    fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union menu 商品推广 not found after login");
                    result.getDiagnostics().put("body", bodySnippet(browser));
                    debug.snapshot(browser, "00-product-menu-missing-after-login");
                    return false;
                }
            } else {
                fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union menu 商品推广 not found");
                result.getDiagnostics().put("body", bodySnippet(browser));
                debug.snapshot(browser, "00-product-menu-missing");
                return false;
            }
        }
        debug.snapshot(browser, "00-product-menu-clicked");

        for (int i = 0; i < 12; i++) {
            ensureTaskDeadline("getPromotionUrl.waitWorkbenchPage");
            result.setCurrentUrl(browser.getCurrentUrl());
            if (looksLikeJdLogin(browser, config)) {
                if (!ensureLoggedInOrWait(browser, config, result, debug, "00-product-page-login-required",
                        "JD Union login required on product promotion page.")) {
                    return false;
                }
            }
            if (isPromotionWorkbenchReady(browser)) {
                debug.snapshot(browser, "00-product-page-ready");
                return true;
            }
            Extends.sleep(Math.max(250, Math.min(500, config.nextStepDelayMillis() / 2)));
        }

        fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union 商品推广 page not reached");
        result.getDiagnostics().put("body", bodySnippet(browser));
        debug.snapshot(browser, "00-product-page-not-reached");
        return false;
    }

    private boolean ensurePromotionWorkbenchForNextJdKeyword(Browser browser, JdUnionConfig config,
            PromotionUrlResult result, DebugRecorder debug) throws TimeoutException {
        closeJdPromotionDialogIfNeeded(browser, config);
        if (looksLikeJdLogin(browser, config)) {
            if (!ensureLoggedInOrWait(browser, config, result, debug, "02-workbench-login-required-batch",
                    "JD Union login required before batch keyword search.")) {
                return false;
            }
        }
        // 已在商品推广工作台则不强制刷新
        if (isPromotionWorkbenchReady(browser)) {
            debug.snapshot(browser, "02-workbench-ready-batch-reused");
            return true;
        }
        browser.navigateUrl(config.getWorkbenchUrl(), Browser.BODY_SELECTOR, config.getPageTimeoutSeconds());
        Extends.sleep(config.nextStepDelayMillis());
        result.setCurrentUrl(browser.getCurrentUrl());
        if (!ensureLoggedInOrWait(browser, config, result, debug, "02-workbench-login-required-batch",
                "JD Union login expired before batch keyword search. Finish login in the opened Chrome profile, then retry.")) {
            return false;
        }
        if (waitPromotionWorkbenchReady(browser, config, result)) {
            debug.snapshot(browser, "02-workbench-ready-batch");
            return true;
        }
        fail(result, CustomCrawlStatus.PAGE_CHANGED, "JD Union promotion workbench not ready for next keyword");
        result.getDiagnostics().put("body", bodySnippet(browser));
        debug.snapshot(browser, "02-workbench-not-ready-batch");
        return false;
    }

    private void closeJdPromotionDialogIfNeeded(Browser browser, JdUnionConfig config) {
        for (int i = 0; i < 2; i++) {
            String selector = "[data-rx-jd-dialog-close='1']";
            Boolean marked = browser.executeScript("var attr='data-rx-jd-dialog-close';" +
                    "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                    "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                    "function visible(el){var st=getComputedStyle(el),r=el.getBoundingClientRect();return st.display!=='none'&&st.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                    "function text(el){return norm(el.innerText||el.textContent||el.value||el.getAttribute('title')||el.getAttribute('aria-label'));}" +
                    "var dialogs=Array.prototype.slice.call(document.querySelectorAll('[role=\"dialog\"],.el-dialog,.ant-modal,.modal,div'));" +
                    "var scope=null,bestTop=-999999;for(var d=0;d<dialogs.length;d++){var box=dialogs[d];if(!visible(box)){continue;}var t=text(box);if(t.indexOf('推广链接')<0&&t.indexOf('生成推广')<0&&t.indexOf('获取推广')<0){continue;}var r=box.getBoundingClientRect();if(r.top>bestTop){scope=box;bestTop=r.top;}}" +
                    "if(!scope){return false;}" +
                    "var nodes=Array.prototype.slice.call(scope.querySelectorAll('button,a,[role=\"button\"],i,span'));" +
                    "var best=null,bestScore=999999;for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)){continue;}var t=text(e),cls=String(e.className||'').toLowerCase();" +
                    "var closeText=t==='关闭'||t==='取消'||t==='×'||t==='x'||/close|el-dialog__close|icon-close/.test(cls);if(!closeText){continue;}" +
                    "var target=e.closest('button,a,[role=\"button\"]')||e,r=target.getBoundingClientRect(),score=(t==='关闭'||t==='×'||t==='x'?0:100)+r.width*r.height/1000+Math.abs(r.top-scope.getBoundingClientRect().top);" +
                    "if(score<bestScore){best=target;bestScore=score;}}" +
                    "if(!best){return false;}best.setAttribute(attr,'1');best.scrollIntoView({block:'center',inline:'center'});return true;");
            if (!Boolean.TRUE.equals(marked)) {
                return;
            }
            try {
                browser.elementClick(selector, false);
                Extends.sleep(Math.max(500, config.nextStepDelayMillis()));
            } catch (Exception e) {
                return;
            }
        }
    }

    @SneakyThrows
    private WebBrowserConfig createBrowserConfig(PromotionUrlRequest request, JdUnionConfig jdConfig) {
        WebBrowserConfig config = BeanMapper.DEFAULT.map(appConfig.getBrowser(), WebBrowserConfig.class);
        config.setProfileDataPath(profileManager.resolveProfileDataPath(request.getProfileName()));
        config.setHeadless(jdConfig.isHeadless());
        config.setFingerprintEnabled(jdConfig.isFingerprintEnabled());
        config.setFingerprintHeadless(jdConfig.isHeadless());
        if (Strings.isEmpty(config.getConfigureScriptExecutorType())) {
            config.setConfigureScriptExecutorType(ApiConfigureScriptExecutor.class.getName());
        }
        return config;
    }

    private PromotionUrlRequest normalizeRequest(PromotionUrlRequest request, JdUnionConfig config) {
        if (request == null) {
            request = new PromotionUrlRequest();
        }
        if (Strings.isEmpty(request.getAdSiteName())) {
            request.setAdSiteName(config.getDefaultAdSiteName());
        }
        if (Strings.isEmpty(request.getAdSiteName())) {
            throw new InvalidException("adSiteName is required");
        }
        PromotionSlots.require(config.getAdSites(), request.getAdSiteName());
        request.setProfileName(effectiveProfileName(request.getProfileName()));
        if (Strings.isEmpty(request.getMediaName())) {
            request.setMediaName(config.getDefaultMediaName());
        }
        return request;
    }

    private JdUnionPromotionOrdersRequest normalizeOrdersRequest(JdUnionPromotionOrdersRequest request, JdUnionConfig config) {
        if (request == null) {
            request = new JdUnionPromotionOrdersRequest();
        }
        if (Strings.isEmpty(request.getProfileName())) {
            request.setProfileName(Strings.isEmpty(config.getProfileName()) ? profileManager.defaultProfileName() : config.getProfileName());
        }
        request.setProfileName(profileManager.normalizeProfileName(request.getProfileName()));
        LocalDate startDate = LocalDate.parse(request.getStartTime(), DATE_FORMATTER);
        LocalDate endDate = LocalDate.parse(request.getEndTime(), DATE_FORMATTER);
        if (startDate.isAfter(endDate)) {
            throw new InvalidException("startTime must be less than or equal to endTime");
        }
        return request;
    }

    private PromotionUrlRequest toDebugRequest(JdUnionPromotionOrdersRequest request) {
        PromotionUrlRequest debugRequest = new PromotionUrlRequest();
        debugRequest.setKeyword("orders-" + request.getStartTime() + "-" + request.getEndTime());
        debugRequest.setAdSiteName("0");
        debugRequest.setProfileName(request.getProfileName());
        debugRequest.setForcePreflight(request.getForcePreflight());
        debugRequest.setKeepBrowserOpenOnLoginRequired(request.getKeepBrowserOpenOnLoginRequired());
        debugRequest.setDebugEnabled(request.getDebugEnabled());
        debugRequest.setDebugOutputDir(request.getDebugOutputDir());
        return debugRequest;
    }

    private PromotionUrlResult createResult(PromotionUrlRequest request) {
        PromotionUrlResult result = new PromotionUrlResult();
        result.setTaskType(TASK_TYPE);
        result.setStatus(CustomCrawlStatus.FAILED);
        result.setKeyword(request.getKeyword());
        result.setAdSiteName(request.getAdSiteName());
        result.setMediaName(request.getMediaName());
        result.setProfileName(request.getProfileName());
        return result;
    }

    private JdUnionPromotionOrdersResult createOrdersResult(JdUnionPromotionOrdersRequest request) {
        JdUnionPromotionOrdersResult result = new JdUnionPromotionOrdersResult();
        result.setTaskType(ORDERS_TASK_TYPE);
        result.setStatus(CustomCrawlStatus.FAILED);
        result.setStartTime(request.getStartTime());
        result.setEndTime(request.getEndTime());
        result.setProfileName(request.getProfileName());
        result.setSourceId(request.getSourceId());
        return result;
    }

    private boolean isLoginRequired(String currentUrl, JdUnionConfig config) {
        return JdLoginState.unionLoginWallUrl(currentUrl, config.getLoginUrlPrefix());
    }

    /**
     * 页面正文是否像登录页（URL 可能仍是 overview/promanager）。
     */
    public boolean looksLikeJdLoginBody(String body) {
        return JdLoginState.looksLikeUnionLoginBody(body);
    }

    public boolean looksLikeJdLoggedInBody(String body) {
        return JdLoginState.looksLikeUnionLoggedInBody(body);
    }

    private boolean looksLikeJdLogin(Browser browser, JdUnionConfig config) {
        String url = browser.getCurrentUrl();
        String body = bodySnippet(browser);
        return isLoginRequired(url, config) || looksLikeJdLoginBody(body);
    }

    private boolean isAlreadyOnJdOverview(Browser browser, JdUnionConfig config) {
        String url = browser.getCurrentUrl();
        if (Strings.isEmpty(url)) {
            return false;
        }
        return isOverviewUrl(url, config) || isLoggedInUrl(url);
    }

    private boolean tryPasswordLogin(Browser browser, JdUnionConfig config, DebugRecorder debug) {
        return new JdUnionPasswordLogin().attempt(browser, config,
                debug == null ? null : debug::snapshot,
                candidate -> looksLikeJdLogin(candidate, config));
    }

    private boolean recoverOrderLogin(Browser browser, JdUnionConfig config, JdUnionPromotionOrdersResult result,
            DebugRecorder debug, String snapshotName, String message) {
        if (tryPasswordLogin(browser, config, debug)) {
            result.setCurrentUrl(browser.getCurrentUrl());
            result.setLoginRequired(false);
            result.getDiagnostics().put("passwordLoginCompleted", true);
            return true;
        }
        fail(result, CustomCrawlStatus.LOGIN_REQUIRED, message);
        debug.snapshot(browser, snapshotName);
        return false;
    }

    /**
     * 若当前为登录页：先账号密码登录并解滑动拼图，仍失败再通知并等待人工登录。
     * @return true 表示已可继续业务
     */
    private boolean ensureLoggedInOrWait(Browser browser, JdUnionConfig config, PromotionUrlResult result,
            DebugRecorder debug, String snapshotName, String message) {
        if (!looksLikeJdLogin(browser, config)) {
            return true;
        }
        if (tryPasswordLogin(browser, config, debug)) {
            result.setCurrentUrl(browser.getCurrentUrl());
            result.setLoginRequired(false);
            result.getDiagnostics().put("passwordLoginCompleted", true);
            debug.snapshot(browser, snapshotName + "-after-password-login");
            return true;
        }
        result.setCurrentUrl(browser.getCurrentUrl());
        result.getDiagnostics().put("loginBodyDetected", true);
        result.getDiagnostics().put("loginBodySnippet", bodySnippet(browser));
        debug.snapshot(browser, snapshotName);

        CrawlEntryOptions waitOptions = createEntryOptions(toRequestFromResult(result), config);
        CrawlEntryResult waitResult = new CrawlEntryResult();
        waitResult.setCurrentUrl(browser.getCurrentUrl());
        entryService.notifyLoginRequired(waitOptions, browser.getCurrentUrl(), message);
        result.getDiagnostics().put("loginNotificationAttempted", true);
        result.getDiagnostics().put("loginWaitSeconds", config.getLoginWaitSeconds());

        if (config.isKeepBrowserOpenOnLoginRequired()
                && entryService.waitLoginCompleted(browser, waitOptions, waitResult)) {
            result.setCurrentUrl(browser.getCurrentUrl());
            result.setLoginRequired(false);
            result.getDiagnostics().put("loginWaitCompleted", true);
            debug.snapshot(browser, snapshotName + "-after-login");
            return true;
        }

        fail(result, CustomCrawlStatus.LOGIN_REQUIRED, message);
        result.setCurrentUrl(browser.getCurrentUrl());
        return false;
    }

    private PromotionUrlRequest toRequestFromResult(PromotionUrlResult result) {
        PromotionUrlRequest request = new PromotionUrlRequest();
        request.setKeyword(Strings.isEmpty(result.getKeyword()) ? "login-wait" : result.getKeyword());
        request.setAdSiteName(Strings.isEmpty(result.getAdSiteName()) ? PromotionSlots.DEFAULT_NAME : result.getAdSiteName());
        request.setMediaName(result.getMediaName());
        request.setProfileName(result.getProfileName());
        return request;
    }

    private boolean isLoggedInUrl(String currentUrl) {
        if (Strings.isEmpty(currentUrl)) {
            return false;
        }
        String lower = currentUrl.toLowerCase(Locale.ROOT);
        return lower.contains("union.jd.com/overview")
                || lower.contains("union.jd.com/entire")
                || lower.contains("union.jd.com/order")
                || lower.contains("union.jd.com/promanager")
                || lower.contains("union.jd.com/manager");
    }

    private boolean isOverviewUrl(String currentUrl, JdUnionConfig config) {
        if (Strings.isEmpty(currentUrl) || Strings.isEmpty(config.getOverviewUrl())) {
            return false;
        }
        return currentUrl.startsWith(config.getOverviewUrl());
    }

    private boolean waitPromotionWorkbenchReady(Browser browser, JdUnionConfig config, PromotionUrlResult result) throws TimeoutException {
        long deadline = System.currentTimeMillis() + Math.max(1, config.getInitialPageTimeoutSeconds()) * 1000L;
        while (System.currentTimeMillis() < deadline) {
            ensureTaskDeadline("getPromotionUrl.waitWorkbenchReady");
            Extends.sleep(Math.max(1000, config.nextStepDelayMillis()));
            result.setCurrentUrl(browser.getCurrentUrl());
            if (isPromotionWorkbenchReady(browser)) {
                return true;
            }
        }
        return false;
    }

    private boolean isPromotionWorkbenchReady(Browser browser) {
        Boolean ready = browser.executeScript("function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled&&!el.readOnly;}" +
                "function text(el){return ((el.innerText||el.value||el.getAttribute('title')||el.getAttribute('placeholder')||'')+'').replace(/\\s+/g,'');}" +
                "var inputs=Array.prototype.slice.call(document.querySelectorAll('input,textarea'));" +
                "var hasInput=false;for(var i=0;i<inputs.length;i++){var e=inputs[i],meta=text(e)+(e.name||'')+(e.id||'')+(e.className||'');" +
                "var box=e;for(var d=0;box&&d<5;d++,box=box.parentElement){meta+=text(box);}" +
                "if(visible(e)&&(/商品|sku|关键词|keyword|search/i).test(meta)){hasInput=true;break;}}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('button,a,span,div'));" +
                "var hasButton=false;for(var j=0;j<nodes.length;j++){var t=text(nodes[j]);" +
                "if(visible(nodes[j])&&(t==='搜索'||t==='搜索全部商品')){hasButton=true;break;}}" +
                "return hasInput&&hasButton;");
        return Boolean.TRUE.equals(ready);
    }

    private void fail(PromotionUrlResult result, CustomCrawlStatus status, String message) {
        result.setStatus(status);
        result.setMessage(message == null ? "" : message);
        if (status == CustomCrawlStatus.LOGIN_REQUIRED) {
            result.setLoginRequired(true);
            notifyLoginRequired(result.getDiagnostics(), TASK_TYPE, result.getProfileName(), result.getCurrentUrl(),
                    result.getMessage());
        }
    }

    private void fail(JdUnionPromotionOrdersResult result, CustomCrawlStatus status, String message) {
        result.setStatus(status);
        result.setMessage(message == null ? "" : message);
        if (status == CustomCrawlStatus.LOGIN_REQUIRED) {
            result.setLoginRequired(true);
            notifyLoginRequired(result.getDiagnostics(), ORDERS_TASK_TYPE, result.getProfileName(),
                    result.getCurrentUrl(), result.getMessage());
        }
    }

    private void notifyLoginRequired(Map<String, Object> diagnostics, String taskType, String profileName,
            String currentUrl, String message) {
        if (Boolean.TRUE.equals(diagnostics.get("loginNotificationAttempted"))) {
            return;
        }
        diagnostics.put("loginNotificationAttempted", true);
        LoginNotificationContext context = new LoginNotificationContext();
        context.setTaskType(taskType);
        context.setProfileName(profileName);
        context.setInitialUrl(appConfig.getCustom().getJdUnion().getOverviewUrl());
        context.setCurrentUrl(currentUrl);
        context.setMessage(message);
        context.setLoginWaitSeconds(appConfig.getCustom().getJdUnion().getLoginWaitSeconds());
        context.setKeepBrowserOpenSeconds(appConfig.getCustom().getJdUnion().getKeepBrowserOpenSecondsOnLoginRequired());
        entryService.notifyLoginRequired(context);
    }

    private boolean nativeSetSearchValue(Browser browser, String value) {
        String selector = "[data-rx-jd-search-input='1']";
        // 优先 placeholder 含「商品名称或商品ID」的主搜索框，避免点到侧栏其它 input
        Boolean marked = browser.executeScript("var attr='data-rx-jd-search-input';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled&&!el.readOnly;}" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function ph(el){return norm(el.getAttribute('placeholder')||el.getAttribute('aria-label')||'');}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('input,textarea'));" +
                "var chosen=null;" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)){continue;}" +
                "var p=ph(e);if(p.indexOf('商品名称或商品ID')>=0||p.indexOf('商品ID')>=0){chosen=e;break;}}" +
                "if(!chosen){for(var j=0;j<nodes.length;j++){var n=nodes[j];if(!visible(n)){continue;}" +
                "var m=ph(n)+(n.name||'')+(n.id||'')+(n.className||'');" +
                "if(/商品|sku|关键词|搜索|keyword|search/i.test(m)&&n.getBoundingClientRect().width>=160){chosen=n;break;}}}" +
                "if(!chosen){return false;}" +
                "chosen.setAttribute(attr,'1');chosen.scrollIntoView({block:'center',inline:'center'});chosen.focus();return true;");
        if (!Boolean.TRUE.equals(marked)) return false;
        try {
            browser.elementPress(selector, value, false);
            return searchInputEquals(browser, value);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean searchInputEquals(Browser browser, String expected) {
        Boolean ok = browser.executeScript("var exp=String(arguments[0]||'');" +
                "var el=document.querySelector('[data-rx-jd-search-input=\"1\"]');" +
                "if(!el){var nodes=document.querySelectorAll('input,textarea');" +
                "for(var i=0;i<nodes.length;i++){var p=(nodes[i].getAttribute('placeholder')||'');" +
                "if(p.indexOf('商品名称或商品ID')>=0||p.indexOf('商品ID')>=0){el=nodes[i];break;}}}" +
                "return !!el && String(el.value||'')===exp;", expected);
        return Boolean.TRUE.equals(ok);
    }

    private boolean jdProductMatchesKeyword(ProductInfoDto productInfo, String keyword) {
        if (productInfo == null || Strings.isEmpty(keyword)) {
            return true;
        }
        // 数字 SKU：链接必须含 skuId
        if (keyword.matches("\\d+")) {
            String link = productInfo.getProductLink();
            if (!Strings.isEmpty(link) && link.contains(keyword)) {
                return true;
            }
            // 有的卡片链接不含 sku，名称旁 HTML 已校验过；名称侧无法含纯数字时看 diagnostics 页
            return false;
        }
        String name = productInfo.getProductName();
        if (Strings.isEmpty(name)) {
            return false;
        }
        String n = name.replaceAll("\\s+", "");
        String k = keyword.replaceAll("\\s+", "");
        return n.contains(k) || k.contains(n) || n.contains(k.substring(0, Math.min(6, k.length())));
    }

    private boolean nativeClickSearchButton(Browser browser) {
        String selector = "[data-rx-jd-search-button='1']";
        Boolean marked = browser.executeScript("var attr='data-rx-jd-search-button';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "function text(el){return norm(el.innerText||el.value||el.getAttribute('title')||el.getAttribute('aria-label'));}" +
                "function mark(root){if(!root){return false;}var nodes=Array.prototype.slice.call(root.querySelectorAll('button,a,span,div'));" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i],t=text(e);if(visible(e)&&(t==='搜索全部商品'||t==='搜索')){e.setAttribute(attr,'1');e.scrollIntoView({block:'center',inline:'center'});return true;}}return false;}" +
                "var input=document.querySelector('[data-rx-jd-search-input=\"1\"]');" +
                "var p=input;for(var d=0;p&&d<7;d++,p=p.parentElement){if(mark(p)){return true;}}" +
                "return mark(document.body);");
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean nativeClickPrimaryPromoteButton(Browser browser) {
        return nativeClickPrimaryPromoteButton(browser, null);
    }

    private String locateAndClickPrimaryPromoteButton(Browser browser, String keyword) {
        String promoteKind = locatePrimaryPromoteKind(browser, keyword);
        if (Strings.isEmpty(promoteKind)) {
            return null;
        }
        // 仅用 JS scrollIntoView 对齐可视区，避免 scrollPage 拟人鼠标乱晃像“点到别处”
        ensurePrimaryPromoteInView(browser);
        Extends.sleep(350);
        try {
            browser.elementClick(PRIMARY_PROMOTE_SELECTOR, false);
            return promoteKind;
        } catch (Exception e) {
            log.info("JD Union native promotion entry click failed, kind={}", promoteKind);
            return null;
        }
    }

    private boolean nativeClickPrimaryPromoteButton(Browser browser, String keyword) {
        return locateAndClickPrimaryPromoteButton(browser, keyword) != null;
    }

    private boolean markPrimaryPromoteButton(Browser browser) {
        return markPrimaryPromoteButton(browser, null);
    }

    private boolean markPrimaryPromoteButton(Browser browser, String keyword) {
        return !Strings.isEmpty(locatePrimaryPromoteKind(browser, keyword));
    }

    private String locatePrimaryPromoteKind(Browser browser, String keyword) {
        Object result = browser.executeScript("var kw=arguments[0]||'';var attr='data-rx-jd-primary-promote';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,' ').trim();}" +
                "function visible(el){if(!el)return false;var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled;}" +
                "function text(el){return norm(el.innerText||el.value||el.getAttribute('title')||el.getAttribute('aria-label'));}" +
                "function isRecommend(el){return !!(el.closest&&el.closest('.recommend-goods,[class*=\"recommend\"]'));}" +
                "function isNavigation(el){return !!el.closest('nav,aside,[role=\"menu\"],.el-menu,.el-submenu,.el-submenu__title');}" +
                "function productBox(el){var p=el.closest('.card.search-card');" +
                "if(!p||isRecommend(p)||isNavigation(el))return null;" +
                "if(kw&&/^\\d+$/.test(kw)&&!p.querySelector('a[href*=\"'+kw+'\"]'))return null;return p;}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('button,a,div,span,[role=\"button\"]'));" +
                "var matchedPrimary=null,matchedOneClick=null,firstValidPrimary=null,firstValidOneClick=null;" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)||isRecommend(e)||isNavigation(e))continue;" +
                "var t=text(e);var isPromote=t==='我要推广';" +
                "var isOneClick=t==='一键领链';" +
                "if(!isPromote&&!isOneClick)continue;" +
                "if(!e.matches('button,a,[role=\"button\"]')&&Array.from(e.children).some(function(c){return text(c)===t;}))continue;" +
                "e=e.closest('button,a,[role=\"button\"]')||e;if(!visible(e))continue;" +
                "var box=productBox(e);if(!box)continue;" +
                "var hasSku=kw&&(norm(box.innerText).indexOf(kw)>=0||box.querySelector('a[href*=\"'+kw+'\"]'));" +
                "if(hasSku){if(isPromote&&!matchedPrimary)matchedPrimary=e;if(isOneClick&&!matchedOneClick)matchedOneClick=e;}" +
                "else{if(isPromote&&!firstValidPrimary)firstValidPrimary=e;if(isOneClick&&!firstValidOneClick)firstValidOneClick=e;}" +
                "}" +
                "var target=matchedPrimary||matchedOneClick||firstValidPrimary||firstValidOneClick;" +
                "if(target){target.setAttribute(attr,'1');var tt=text(target);return tt.indexOf('一键领链')>=0?'一键领链':'我要推广';}" +
                "return '';", keyword);
        return result != null ? result.toString().trim() : "";
    }

    /** 使用 Browser 原生滚动将具体推广按钮带入视口。 */
    private void ensurePrimaryPromoteInView(Browser browser) {
        browser.scrollToElement(PRIMARY_PROMOTE_SELECTOR, 0.45);
    }

    private Map<String, Object> readPrimaryPromoteScrollMetrics(Browser browser) {
        return adjustPrimaryPromoteScroll(browser, false);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> adjustPrimaryPromoteScroll(Browser browser, boolean scroll) {
        Object value = browser.executeScript("var doScroll=arguments[0]===true;" +
                "var target=document.querySelector('[data-rx-jd-primary-promote=\"1\"]');" +
                "function vh(){return window.innerHeight||document.documentElement.clientHeight||800;}" +
                "function vw(){return window.innerWidth||document.documentElement.clientWidth||1200;}" +
                "function pageY(){return window.pageYOffset||document.documentElement.scrollTop||document.body.scrollTop||0;}" +
                "function metric(){if(!target){return {found:false};}" +
                "var r=target.getBoundingClientRect(),h=vh(),w=vw(),safeTop=90,safeBottom=Math.max(180,h-135),center=r.top+r.height/2,targetY=h*0.45;" +
                "return {found:true,top:r.top,bottom:r.bottom,left:r.left,right:r.right,width:r.width,height:r.height,innerHeight:h,pageYOffset:pageY()," +
                "rootScrollTop:(document.scrollingElement||document.documentElement||document.body).scrollTop||0,bodyScrollTop:document.body?document.body.scrollTop||0:0," +
                "safeTop:safeTop,safeBottom:safeBottom,delta:center-targetY,clickable:r.top>=safeTop&&r.bottom<=safeBottom&&r.left>=0&&r.right<=w};}" +
                "function add(list,node){if(node&&list.indexOf(node)<0){list.push(node);}}" +
                "function roots(){var list=[];add(list,document.scrollingElement);add(list,document.documentElement);add(list,document.body);return list;}" +
                "function ancestors(){var list=[];for(var p=target&&target.parentElement;p;p=p.parentElement){if(p.scrollHeight>p.clientHeight+20){add(list,p);}}return list;}" +
                "function allScrollables(){var list=roots(),all=Array.prototype.slice.call(document.querySelectorAll('*'));" +
                "for(var i=0;i<all.length;i++){var n=all[i];if(n.scrollHeight>n.clientHeight+20){add(list,n);}}return list;}" +
                // 不派发合成 WheelEvent：isTrusted=false 会被风控 SDK 一行识别；滚动由下面的
                // scrollTo / scrollTop 完成，合成事件只增加暴露面、不产生实际位移。
                "function move(list,dy){var before=target.getBoundingClientRect().top;" +
                "try{window.scrollTo(window.pageXOffset||0,pageY()+dy);}catch(e){}" +
                "for(var i=0;i<list.length;i++){try{list[i].scrollTop=(list[i].scrollTop||0)+dy;}catch(e){}}" +
                "return Math.abs(target.getBoundingClientRect().top-before);}" +
                "if(target&&doScroll){try{target.scrollIntoView({block:'center',inline:'nearest',behavior:'auto'});}catch(e){}" +
                "for(var step=0;step<10;step++){var m=metric();if(m.clickable){break;}var dy=m.delta;" +
                "if(Math.abs(dy)<30){dy=m.bottom>m.safeBottom?260:-220;}dy=Math.max(-780,Math.min(780,dy));" +
                "var moved=move(roots().concat(ancestors()),dy);if(moved<1){move(allScrollables(),dy>0?420:-320);}}}" +
                "return metric();", scroll);
        return value instanceof Map ? (Map<String, Object>) value : Collections.<String, Object>emptyMap();
    }

    private double metricDouble(Map<String, Object> metrics, String key) {
        Object value = metrics.get(key);
        return value instanceof Number ? ((Number) value).doubleValue() : 0D;
    }

    private boolean selectGuideMedia(Browser browser, String mediaName, JdUnionConfig config) {
        if (Strings.isEmpty(mediaName)) {
            return true;
        }
        if (selectedGuideMediaEquals(browser, mediaName)) {
            return true;
        }
        if (!nativeClickGuideMediaDropdown(browser)) return false;
        // Wait for the open list; clicking the trigger again would close it while options load.
        long deadline = System.currentTimeMillis() + 4000;
        do {
            if (nativeClickElementSelectOption(browser, mediaName)
                    || nativeClickDropdownOption(browser, mediaName, "data-rx-jd-media-dropdown")) {
                humanStepPause(config);
                for (int attempt = 0; attempt < 10; attempt++) {
                    if (selectedGuideMediaEquals(browser, mediaName)) return true;
                    Extends.sleep(100);
                }
                return false;
            }
            Extends.sleep(200);
        } while (System.currentTimeMillis() < deadline);
        return false;
    }

    private String readGuideMediaText(Browser browser) {
        String value = browser.executeScript("function norm(s){return (s||'').replace(/\\s+/g,' ').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "var marked=document.querySelector('[data-rx-jd-media-dropdown=\"1\"],[data-rx-jd-media-input=\"1\"]');" +
                "if(marked){return norm(marked.value||marked.innerText||marked.getAttribute('title'));}" +
                "var labels=Array.prototype.slice.call(document.querySelectorAll('label,span,div,p'));" +
                "var label=null;for(var i=0;i<labels.length;i++){var t=norm(labels[i].innerText||labels[i].textContent);" +
                "if(visible(labels[i])&&t.indexOf('所属导购媒体')>=0&&t.length<=14){label=labels[i];break;}}" +
                "if(!label){return '';}var lr=label.getBoundingClientRect(),best='',bestScore=999999;" +
                "var inputs=Array.prototype.slice.call(document.querySelectorAll('input,.el-input__inner,.el-select'));" +
                "for(var j=0;j<inputs.length;j++){var e=inputs[j];if(!visible(e)){continue;}var r=e.getBoundingClientRect();" +
                "var dy=Math.abs((r.top+r.bottom)/2-(lr.top+lr.bottom)/2),dx=r.left-lr.right;" +
                "if(dx<-20||dy>50){continue;}var score=dy*20+Math.max(0,dx);if(score<bestScore){bestScore=score;best=norm(e.value||e.innerText||e.getAttribute('title'));}}" +
                "return best;");
        return value == null ? "" : value;
    }

    private boolean isRealGuideMedia(String value) {
        if (Strings.isEmpty(value)) {
            return false;
        }
        String compact = value.replace(" ", "");
        return !compact.contains("请选择") && !compact.contains("新增导购媒体") && !"所属导购媒体".equals(compact);
    }

    private void closeGuideMediaDropdown(Browser browser) {
        try {
            browser.elementClick("[data-rx-jd-media-dropdown='1'],[data-rx-jd-media-input='1']", false);
        } catch (Exception ignored) {
            // Keep the dialog open; a failed native interaction must not synthesize a click.
        }
    }

    private boolean nativeClickFirstGuideMedia(Browser browser) {
        String selector = "[data-rx-jd-dropdown-option='1']";
        Boolean marked = browser.executeScript("var attr='data-rx-jd-dropdown-option';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled;}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('.el-select-dropdown__item,[role=\"option\"],li'));" +
                "var best=null,bestTop=999999;for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)){continue;}" +
                "var text=norm(e.innerText||e.textContent||e.getAttribute('title'));" +
                "if(!text||text.indexOf('请选择')>=0||text.indexOf('新增导购媒体')>=0||text.indexOf('所属导购媒体')>=0){continue;}" +
                "var r=e.getBoundingClientRect();if(r.width<12||r.height<12||r.width*r.height>60000){continue;}" +
                "if(r.top<bestTop){best=e;bestTop=r.top;}}" +
                "if(!best){return false;}best.setAttribute(attr,'1');best.scrollIntoView({block:'nearest',inline:'center'});return true;");
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean nativeClickGuideMediaDropdown(Browser browser) {
        String selector = "[data-rx-jd-media-dropdown='1']";
        Boolean marked = browser.executeScript("var attr='data-rx-jd-media-dropdown';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+'],[data-rx-jd-media-input]')).forEach(function(e){e.removeAttribute(attr);e.removeAttribute('data-rx-jd-media-input');});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function cls(el){return ((el.className||'')+' '+(el.id||'')+' '+(el.getAttribute('role')||'')).toLowerCase();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled;}" +
                "function rect(el){return el.getBoundingClientRect();}" +
                "var inputs=Array.prototype.slice.call(document.querySelectorAll('input,textarea'));" +
                "var input=null;for(var i=0;i<inputs.length;i++){var e=inputs[i],meta=norm(e.getAttribute('placeholder')||e.value||e.getAttribute('aria-label'));" +
                "if(visible(e)&&meta.indexOf('导购媒体')>=0){input=e;break;}}" +
                "if(!input){var labels=Array.prototype.slice.call(document.querySelectorAll('label,span,div,p')),label=null;" +
                "for(var l=0;l<labels.length;l++){var lt=norm(labels[l].innerText||labels[l].textContent);if(visible(labels[l])&&lt.indexOf('所属导购媒体')>=0&&lt.length<=14){label=labels[l];break;}}" +
                "if(label){var lr=rect(label),best=null,bestScore=999999;for(var j=0;j<inputs.length;j++){var n=inputs[j];if(!visible(n)){continue;}var nr=rect(n),dy=Math.abs((nr.top+nr.bottom)/2-(lr.top+lr.bottom)/2),dx=nr.left-lr.right;" +
                "if(dx>=-20&&dy<50){var score=dy*20+Math.max(0,dx);if(score<bestScore){best=n;bestScore=score;}}}input=best;}}" +
                "if(!input){return false;}input.setAttribute('data-rx-jd-media-input','1');" +
                "var target=input;" +
                "target.setAttribute(attr,'1');target.scrollIntoView({block:'center',inline:'center'});return true;");
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean nativeClickElementSelectOption(Browser browser, String mediaName) {
        String selector = "[data-rx-jd-el-select-option='1']";
        Boolean marked = browser.executeScript("var target=norm(arguments[0]),attr='data-rx-jd-el-select-option';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled;}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('.el-select-dropdown__item, .el-select-dropdown li, [role=\"option\"]'));" +
                "var best=null,bestScore=999999;" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)){continue;}" +
                "var text=norm(e.innerText||e.textContent||e.getAttribute('title'));if(text!==target){continue;}" +
                "var r=e.getBoundingClientRect(),score=r.width*r.height/100+Math.abs(r.top-250);" +
                "if(score<bestScore){best=e;bestScore=score;}}" +
                "if(!best){return false;}" +
                "best.setAttribute(attr,'1');best.scrollIntoView({block:'nearest',inline:'center'});return true;", mediaName);
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean selectedGuideMediaEquals(Browser browser, String mediaName) {
        Boolean ok = browser.executeScript("var target=norm(arguments[0]);" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "var trigger=document.querySelector('[data-rx-jd-media-dropdown=\"1\"]');" +
                "if(!trigger||!visible(trigger)){return false;}" +
                "return norm(trigger.innerText||trigger.value||trigger.getAttribute('title'))===target;", mediaName);
        return Boolean.TRUE.equals(ok);
    }

    private boolean nativeClickLabelControl(Browser browser, String labelText, String attr) {
        String selector = "[" + attr + "='1']";
        Boolean marked = browser.executeScript("var labelText=norm(arguments[0]),attr=arguments[1];" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled;}" +
                "function rect(el){return el.getBoundingClientRect();}" +
                "function text(el){return norm(el.innerText||el.value||el.getAttribute('title')||el.getAttribute('placeholder'));}" +
                "var labels=Array.prototype.slice.call(document.querySelectorAll('label,span,div,p'));" +
                "var label=null;for(var i=0;i<labels.length;i++){var lt=text(labels[i]);" +
                "if(visible(labels[i])&&lt.indexOf(labelText)>=0&&lt.length<=labelText.length+8){label=labels[i];break;}}" +
                "if(!label){return false;}var lr=rect(label),nodes=Array.prototype.slice.call(document.querySelectorAll('button,a,input,textarea,div,span'));" +
                "var best=null,bestScore=999999;" +
                "for(var j=0;j<nodes.length;j++){var e=nodes[j];if(!visible(e)||e===label||label.contains(e)||e.contains(label)){continue;}" +
                "var t=text(e);if(t.indexOf(labelText)>=0||t.indexOf('新增导购媒体')>=0){continue;}" +
                "var er=rect(e),dy=Math.abs((er.top+er.bottom)/2-(lr.top+lr.bottom)/2),dx=er.left-lr.right,area=er.width*er.height;" +
                "if(dx<-20||dy>50||er.width<60||er.height<20||area>50000){continue;}" +
                "var score=dy*20+Math.max(0,dx)+area/500;" +
                "if(score<bestScore){best=e;bestScore=score;}}" +
                "if(!best){return false;}" +
                "var target=best.closest('[role=\"combobox\"],button,a')||best;" +
                "target.setAttribute(attr,'1');target.scrollIntoView({block:'center',inline:'center'});return true;", labelText, attr);
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean nativeClickDropdownOption(Browser browser, String optionText, String triggerAttr) {
        String selector = "[data-rx-jd-dropdown-option='1']";
        Boolean marked = browser.executeScript("var target=norm(arguments[0]),triggerAttr=arguments[1],attr='data-rx-jd-dropdown-option';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function cls(el){return ((el.className||'')+' '+(el.id||'')+' '+(el.getAttribute('role')||'')).toLowerCase();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled;}" +
                "function popupScore(el){for(var p=el;p&&p!==document.body;p=p.parentElement){if(/dropdown|popover|popper|popup|menu|select|option|list|combobox/.test(cls(p))){return 0;}}return 120;}" +
                "function clickTarget(el){var direct=el.closest('li,button,a,[role=\"option\"],[role=\"menuitem\"]');if(direct){return direct;}" +
                "var best=el;for(var p=el.parentElement,d=0;p&&p!==document.body&&d<4;d++,p=p.parentElement){var r=p.getBoundingClientRect(),t=norm(p.innerText||p.value||p.getAttribute('title'));" +
                "if(t.indexOf(target)>=0&&r.width<=420&&r.height<=80){best=p;}}return best;}" +
                "var trigger=document.querySelector('['+triggerAttr+'=\"1\"]'),tr=trigger?trigger.getBoundingClientRect():null;" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('li,div,span,p,a,button,[role=\"option\"],[role=\"menuitem\"]'));" +
                "var best=null,bestScore=999999;" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)){continue;}" +
                "var text=norm(e.innerText||e.value||e.getAttribute('title'));if(text!==target&&text.indexOf(target)<0){continue;}" +
                "if(text.indexOf('所属导购媒体')>=0||text.indexOf('新增导购媒体')>=0||text.indexOf('请选择导购媒体')>=0){continue;}" +
                "if(trigger&&(trigger.contains(e)||e.contains(trigger))){continue;}" +
                "var r=e.getBoundingClientRect(),area=r.width*r.height;" +
                "if(r.width<12||r.height<12||area>60000){continue;}" +
                "var score=(text===target?0:60)+popupScore(e)+area/80;" +
                "if(tr){if(r.top<tr.bottom-25){score+=220;}score+=Math.abs(r.left-tr.left)*0.7+Math.abs(r.top-tr.bottom);}" +
                "if(score<bestScore){best=e;bestScore=score;}}" +
                "if(!best){return false;}" +
                "var targetNode=clickTarget(best);" +
                "targetNode.setAttribute(attr,'1');targetNode.scrollIntoView({block:'nearest',inline:'center'});return true;", optionText, triggerAttr);
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean preparePromotionSlot(Browser browser, String slotName, JdUnionConfig config) throws TimeoutException {
        if (!waitTextVisible(browser, "投放推广位", config, 8) && !waitTextVisible(browser, "推广位名称", config, 3)) {
            return false;
        }
        if (promotionSlotChoiceEnabled(browser)) {
            if (!selectDialogRadio(browser, "选择推广位") && !clickByText(browser, "选择推广位", true)) {
                return false;
            }
            humanStepPause(config);
            return selectPromotionSlotName(browser, slotName, config);
        }
        return nativeSetPromotionSlotName(browser, slotName);
    }

    private boolean promotionSlotChoiceEnabled(Browser browser) {
        Boolean enabled = browser.executeScript("function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "var labels=Array.prototype.slice.call(document.querySelectorAll('label.el-radio,[role=\"radio\"]'));" +
                "for(var i=0;i<labels.length;i++){var e=labels[i];if(!visible(e)){continue;}" +
                "var t=norm(e.innerText||e.textContent);if(t!=='选择推广位'){continue;}" +
                "if(e.classList.contains('is-disabled')||e.getAttribute('aria-disabled')==='true'){return false;}" +
                "var input=e.querySelector('input');if(input&&input.disabled){return false;}" +
                "return true;}return false;");
        return Boolean.TRUE.equals(enabled);
    }

    private boolean selectPromotionSlotName(Browser browser, String slotName, JdUnionConfig config) {
        if (Strings.isEmpty(slotName)) {
            return false;
        }
        if (selectedPromotionSlotEquals(browser, slotName)) {
            return true;
        }
        if (nativeClickPromotionSlotDropdown(browser)) {
            Extends.sleep(Math.max(180, Math.min(350, config.nextStepDelayMillis() / 2)));
            if (nativeClickElementSelectOption(browser, slotName) || nativeClickDropdownOption(browser, slotName, "data-rx-jd-slot-dropdown")) {
                Extends.sleep(Math.max(150, Math.min(300, config.nextStepDelayMillis() / 2)));
                return true;
            }
        }
        return nativeSetPromotionSlotName(browser, slotName);
    }

    private boolean nativeClickPromotionSlotDropdown(Browser browser) {
        String selector = "[data-rx-jd-slot-dropdown='1']";
        Boolean marked = browser.executeScript("var attr='data-rx-jd-slot-dropdown';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled;}" +
                "function rect(el){return el.getBoundingClientRect();}" +
                "var labels=Array.prototype.slice.call(document.querySelectorAll('label,span,div,p'));" +
                "var label=null;for(var i=0;i<labels.length;i++){var lt=norm(labels[i].innerText||labels[i].textContent);" +
                "if(visible(labels[i])&&lt.indexOf('推广位名称')>=0&&lt.length<=10){label=labels[i];break;}}" +
                "if(!label){return false;}var lr=rect(label),nodes=Array.prototype.slice.call(document.querySelectorAll('input,textarea'));" +
                "var best=null,bestScore=999999;" +
                "for(var j=0;j<nodes.length;j++){var e=nodes[j];if(!visible(e)){continue;}var er=rect(e);" +
                "var dy=Math.abs((er.top+er.bottom)/2-(lr.top+lr.bottom)/2),dx=er.left-lr.right;" +
                "if(dx>=-20&&dy<50){var score=dy*20+Math.max(0,dx);if(score<bestScore){best=e;bestScore=score;}}}" +
                "if(!best){return false;}best.setAttribute(attr,'1');best.scrollIntoView({block:'center',inline:'center'});best.focus();return true;");
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean selectedPromotionSlotEquals(Browser browser, String slotName) {
        Boolean ok = browser.executeScript("var target=norm(arguments[0]);" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "var input=document.querySelector('[data-rx-jd-slot-dropdown=\"1\"],[data-rx-jd-slot-name-input=\"1\"]');" +
                "return !!input&&norm(input.value||input.innerText||input.getAttribute('title'))===target;", slotName);
        return Boolean.TRUE.equals(ok);
    }

    private boolean nativeSetPromotionSlotName(Browser browser, String value) {
        String selector = "[data-rx-jd-slot-name-input='1']";
        Boolean marked = browser.executeScript("var attr='data-rx-jd-slot-name-input';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled&&!el.readOnly;}" +
                "function rect(el){return el.getBoundingClientRect();}" +
                "var labels=Array.prototype.slice.call(document.querySelectorAll('label,span,div,p'));" +
                "var label=null;for(var i=0;i<labels.length;i++){var t=norm(labels[i].innerText||labels[i].textContent);" +
                "if(visible(labels[i])&&t.indexOf('推广位名称')>=0&&t.length<=8){label=labels[i];break;}}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('input,textarea'));" +
                "if(label){var lr=rect(label),best=null,bestScore=999999;" +
                "for(var j=0;j<nodes.length;j++){var e=nodes[j];if(!visible(e)){continue;}var er=rect(e);" +
                "var dy=Math.abs((er.top+er.bottom)/2-(lr.top+lr.bottom)/2),dx=er.left-lr.right;" +
                "if(dx>=-20&&dy<45){var score=dy*10+Math.max(0,dx);if(score<bestScore){best=e;bestScore=score;}}}" +
                "if(best){best.setAttribute(attr,'1');best.scrollIntoView({block:'center',inline:'center'});best.focus();return true;}}" +
                "var fallback=null,fallbackTop=-1;" +
                "for(var k=0;k<nodes.length;k++){var input=nodes[k],ir=rect(input);if(visible(input)&&!(input.value||'').trim()&&ir.top>fallbackTop){fallback=input;fallbackTop=ir.top;}}" +
                "if(fallback){fallback.setAttribute(attr,'1');fallback.scrollIntoView({block:'center',inline:'center'});fallback.focus();return true;}" +
                "return false;");
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementPress(selector, value, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean nativeClickByText(Browser browser, String text, boolean exact) {
        String selector = "[data-rx-jd-click-target='1']";
        Boolean marked = browser.executeScript("var attr='data-rx-jd-click-target', target=norm(arguments[0]), exact=arguments[1];" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('button,a,li,span,div,p'));" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)){continue;}" +
                "var txt=norm(e.innerText||e.value||e.getAttribute('title'));" +
                "if(!txt){continue;}var matched=exact?txt===target:txt.indexOf(target)>=0;" +
                "if(matched){e.setAttribute(attr,'1');e.scrollIntoView({block:'center',inline:'center'});return true;}}" +
                "return false;", text, exact);
        if (!Boolean.TRUE.equals(marked)) {
            return clickByText(browser, text, exact);
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return clickByText(browser, text, exact);
        }
    }

    /** 点弹窗里的 Element 单选，并确认它变成选中。点文字节点不会切换「网站推广」。 */
    private boolean selectDialogRadio(Browser browser, String text) {
        if (Strings.isEmpty(text)) {
            return false;
        }
        String selector = "[data-rx-jd-radio='1']";
        Boolean marked = browser.executeScript("var target=norm(arguments[0]),attr='data-rx-jd-radio';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "function checked(el){var input=el.querySelector('input[type=\"radio\"]');" +
                "return el.classList.contains('is-checked')||el.getAttribute('aria-checked')==='true'||(input&&input.checked);}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('label.el-radio,[role=\"radio\"]'));" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)){continue;}" +
                "if(norm(e.innerText||e.textContent)!==target){continue;}" +
                "var dialog=e.closest('.el-dialog,[role=\"dialog\"]');" +
                "if(!dialog||norm(dialog.innerText).indexOf('生成推广链接')<0){continue;}" +
                "var hit=e.querySelector('.el-radio__inner,.el-radio__input')||e;" +
                "hit.setAttribute(attr,'1');hit.scrollIntoView({block:'center',inline:'center'});return true;}" +
                "return false;", text);
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        String selectedScript = "var hit=document.querySelector('[data-rx-jd-radio=\"1\"]');" +
                "if(!hit){return false;}var el=hit.closest('label.el-radio,[role=\"radio\"]')||hit;" +
                "var input=el.querySelector('input[type=\"radio\"]');" +
                "return el.classList.contains('is-checked')||el.getAttribute('aria-checked')==='true'||!!(input&&input.checked);";
        if (Boolean.TRUE.equals(browser.executeScript(selectedScript))) return true;
        try {
            browser.elementClick(selector, false);
        } catch (Exception e) {
            return false;
        }
        for (int attempt = 0; attempt < 10; attempt++) {
            if (Boolean.TRUE.equals(browser.executeScript(selectedScript))) return true;
            Extends.sleep(100);
        }
        return false;
    }

    private boolean clickByText(Browser browser, String text, boolean exact) {
        if (Strings.isEmpty(text)) {
            return false;
        }
        String selector = "[data-rx-jd-click-target='1']";
        Boolean marked = browser.executeScript("var attr='data-rx-jd-click-target', target=norm(arguments[0]), exact=arguments[1];" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('button,a,li,span,div,p,input,textarea'));" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)){continue;}" +
                "var txt=norm(e.innerText||e.value||e.getAttribute('title')||e.getAttribute('placeholder'));" +
                "if(!txt){continue;}var matched=exact?txt===target:txt.indexOf(target)>=0;" +
                "if(matched){e.setAttribute(attr,'1');e.scrollIntoView({block:'center',inline:'center'});return true;}}" +
                "return false;", text, exact);
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean nativeClickDialogButton(Browser browser, String text) {
        if (Strings.isEmpty(text)) {
            return false;
        }
        String selector = "[data-rx-jd-dialog-button='1']";
        Boolean marked = browser.executeScript("var target=norm(arguments[0]),attr='data-rx-jd-dialog-button';" +
                "Array.prototype.slice.call(document.querySelectorAll('['+attr+']')).forEach(function(e){e.removeAttribute(attr);});" +
                "function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0&&!el.disabled&&el.getAttribute('aria-disabled')!=='true';}" +
                "function text(el){return norm(el.innerText||el.value||el.getAttribute('title')||el.getAttribute('aria-label'));}" +
                "function inDialog(el){for(var p=el;p&&p!==document.body;p=p.parentElement){var t=norm(p.innerText);" +
                "if(t.indexOf('生成推广链接')>=0){return true;}}return false;}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('button,a,[role=\"button\"],span,div'));" +
                "var best=null,bestScore=999999;" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)){continue;}" +
                "var t=text(e);if(!t){continue;}" +
                "var exact=t===target,contains=t.indexOf(target)>=0&&t.indexOf('取消')<0;" +
                "if(!exact&&!contains){continue;}" +
                "var button=e.closest('button,a,[role=\"button\"]')||e;if(!visible(button)){continue;}" +
                "var bt=text(button);if(bt.indexOf('取消')>=0&&target.indexOf('取消')<0){continue;}" +
                "var r=button.getBoundingClientRect(),score=(exact?0:100)+(inDialog(button)?0:200)+r.width*r.height/1000;" +
                "if(score<bestScore){best=button;bestScore=score;}}" +
                "if(!best){return false;}" +
                "best.setAttribute(attr,'1');best.scrollIntoView({block:'center',inline:'center'});return true;", text);
        if (!Boolean.TRUE.equals(marked)) {
            return false;
        }
        try {
            browser.elementClick(selector, false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private int readSearchResultCount(String body) {
        if (Strings.isEmpty(body)) {
            return -1;
        }
        Matcher matcher = SEARCH_RESULT_COUNT_PATTERN.matcher(body);
        if (!matcher.find()) {
            return -1;
        }
        return Integer.parseInt(matcher.group(1));
    }

    private boolean waitTextVisible(Browser browser, String text, JdUnionConfig config) throws TimeoutException {
        return waitTextVisible(browser, text, config, Math.max(8, config.getInitialPageTimeoutSeconds()));
    }

    private boolean waitTextVisible(Browser browser, String text, JdUnionConfig config, int maxSeconds) throws TimeoutException {
        long deadline = System.currentTimeMillis() + Math.max(1, maxSeconds) * 1000L;
        long poll = Math.max(180, Math.min(350, config.nextStepDelayMillis() / 2));
        while (System.currentTimeMillis() < deadline) {
            ensureTaskDeadline("getPromotionUrl.waitTextVisible");
            // 先检查再 sleep，避免就绪后仍白等一轮
            if (pageTextContains(browser, text)) {
                return true;
            }
            Extends.sleep(poll);
        }
        return false;
    }

    private boolean waitAndClickText(Browser browser, String text, boolean exact, JdUnionConfig config, int maxSeconds) throws TimeoutException {
        long deadline = System.currentTimeMillis() + Math.max(1, maxSeconds) * 1000L;
        long poll = Math.max(180, Math.min(350, config.nextStepDelayMillis() / 2));
        while (System.currentTimeMillis() < deadline) {
            ensureTaskDeadline("getPromotionUrl.waitAndClickText");
            if (clickByText(browser, text, exact)) {
                humanStepPause(config);
                return true;
            }
            Extends.sleep(poll);
        }
        return false;
    }

    private boolean waitAndClickDialogButton(Browser browser, String text, JdUnionConfig config, int maxSeconds) throws TimeoutException {
        long deadline = System.currentTimeMillis() + Math.max(1, maxSeconds) * 1000L;
        long poll = Math.max(180, Math.min(350, config.nextStepDelayMillis() / 2));
        while (System.currentTimeMillis() < deadline) {
            ensureTaskDeadline("getPromotionUrl.waitAndClickDialogButton");
            if (nativeClickDialogButton(browser, text)) {
                humanStepPause(config);
                return true;
            }
            Extends.sleep(poll);
        }
        return false;
    }

    private String waitSearchResultBody(Browser browser, JdUnionConfig config, int maxSeconds) throws TimeoutException {
        return waitSearchResultBody(browser, config, null, maxSeconds);
    }

    private String waitPromotionSearchResult(Browser browser, JdUnionConfig config, String keyword,
            PromotionUrlResult result) throws TimeoutException {
        String body = waitSearchResultBody(browser, config, keyword, 15);
        for (int retry = 1; retry <= 3 && searchRateLimited(body); retry++) {
            // Pump browser events while waiting, and retain cancellation/deadline boundaries.
            for (int remaining = 3000; remaining > 0; remaining -= 100) {
                org.rx.crawler.task.common.TaskCancellation.check();
                ensureTaskDeadline("getPromotionUrl.rateLimitRetry");
                browser.waitForEvents(100);
            }
            // A preceding click may have completed while its old rate-limit toast was visible.
            if (retry > 1) {
                String updated = bodySnippet(browser);
                if (promotionSearchResultReady(browser, updated, keyword)) return updated;
            }
            result.getDiagnostics().put("searchRateLimitRetryCount", retry);
            log.info("JD Union search rate limited, retry={}/3 after 3000ms", retry);
            if (!nativeClickSearchButton(browser)) {
                failPromotionPage(result, "PROMOTION_SEARCH_RETRY_FAILED", "访问频繁后未能重新点击搜索按钮");
                return null;
            }
            browser.waitForEvents(500);
            String updated = waitSearchResultBody(browser, config, keyword, 15);
            if (searchRateLimited(updated) || readSearchResultCount(updated) == 0
                    || promotionSearchResultReady(browser, updated, keyword)) body = updated;
        }
        // Give the final native click time to replace a lingering toast before reporting failure.
        if (searchRateLimited(body)) {
            for (int remaining = 3000; remaining > 0; remaining -= 100) {
                org.rx.crawler.task.common.TaskCancellation.check();
                ensureTaskDeadline("getPromotionUrl.rateLimitRetryResult");
                browser.waitForEvents(100);
            }
            String updated = bodySnippet(browser);
            if (promotionSearchResultReady(browser, updated, keyword)) body = updated;
        }
        return body;
    }

    private boolean promotionSearchResultReady(Browser browser, String body, String keyword) {
        return !searchRateLimited(body) && readSearchResultCount(body) > 0
                && (Strings.isEmpty(keyword) || !keyword.matches("\\d+")
                || body.contains(keyword) || pageContainsSkuLink(browser, keyword));
    }

    private boolean searchRateLimited(String body) {
        return containsAny(body, "访问频繁", "请求频繁", "操作频繁");
    }

    /**
     * 等搜索结果就绪。必须命中「所有结果 共N件商品」或明确无结果；
     * 数字 keyword 时还要求页面出现该 SKU（item.jd.com/{sku} 或正文含 sku）。
     */
    private String waitSearchResultBody(Browser browser, JdUnionConfig config, String keyword, int maxSeconds)
            throws TimeoutException {
        long deadline = System.currentTimeMillis() + Math.max(1, maxSeconds) * 1000L;
        long poll = Math.max(200, Math.min(400, config.nextStepDelayMillis() / 2));
        String body = bodySnippet(browser);
        boolean numericSku = !Strings.isEmpty(keyword) && keyword.matches("\\d+");
        while (System.currentTimeMillis() < deadline) {
            ensureTaskDeadline("getPromotionUrl.waitSearchResult");
            body = bodySnippet(browser);
            if (containsAny(body, "访问频繁", "请求频繁", "操作频繁")) return body;
            if (containsAny(body, "抱歉，没有找到相关商品", "没有找到相关商品", "暂无相关商品")) {
                return body;
            }
            int count = readSearchResultCount(body);
            if (count >= 0) {
                if (!numericSku || body.contains(keyword) || pageContainsSkuLink(browser, keyword)) {
                    return body;
                }
                // 计数出来了但还不是本次 SKU 结果（列表未刷新完）→ 继续等
            }
            Extends.sleep(poll);
        }
        return body;
    }

    private boolean pageContainsSkuLink(Browser browser, String sku) {
        if (Strings.isEmpty(sku)) {
            return false;
        }
        Boolean ok = browser.executeScript(
                "var sku=String(arguments[0]||'');" +
                "var as=document.querySelectorAll('a[href]');" +
                "for(var i=0;i<as.length;i++){var h=as[i].href||as[i].getAttribute('href')||'';" +
                "if(h.indexOf(sku)>=0){return true;}}return false;", sku);
        return Boolean.TRUE.equals(ok);
    }

    private boolean pageTextContains(Browser browser, String text) {
        if (Strings.isEmpty(text)) {
            return false;
        }
        return Boolean.TRUE.equals(browser.executeScript(
                "return (document.body && document.body.innerText || '').indexOf(arguments[0]) >= 0;", text));
    }

    /** 步骤间短暂停顿（拟人），比 nextStepDelay 全量更省时。 */
    private void humanStepPause(JdUnionConfig config) {
        Extends.sleep(Math.max(120, Math.min(320, config.nextStepDelayMillis() / 2)));
    }

    private String readPromotionUrl(Browser browser) {
        return browser.executeScript("function norm(s){return (s||'').replace(/\\s+/g,'').trim();}" +
                "function pick(v){if(!v){return '';}var m=String(v).match(/https?:\\/\\/[^\\s\"'<>]+/);return m?m[0]:'';}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "function score(el){var t=norm(el.innerText||el.value||el.getAttribute('title')||el.getAttribute('placeholder'));" +
                "var p=el;for(var i=0;i<5&&p;i++,p=p.parentElement){t+=norm(p.innerText||p.getAttribute('title'));}" +
                "var s=0;if(/优惠券|券|coupon/.test(t)){s+=1000;}if(/推广链接|短链接/.test(t)){s+=100;}return s;}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('input,textarea'));" +
                "var best='';var bestScore=-1;" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)){continue;}var v=pick(e.value||e.innerText);if(!v){continue;}" +
                "var sc=score(e);if(sc>bestScore){best=v;bestScore=sc;}}" +
                "if(best){return best;}" +
                "var body=document.body?document.body.innerText:'';" +
                "var coupon=body.match(/https?:\\/\\/[^\\s\"'<>]+/g)||[];" +
                "for(var j=0;j<coupon.length;j++){if(/u\\.jd\\.com/i.test(coupon[j])){return coupon[j];}}" +
                "return coupon[0]||'';");
    }

    private Map<String, String> readPromotionOutputs(Browser browser, JdUnionConfig config) throws TimeoutException {
        Map<String, String> outputs = new LinkedHashMap<>();
        // Generated dialog defaults to the short-link tab. Re-select it explicitly if present.
        nativeClickPromotionOutputTab(browser, "短链接");
        for (int attempt = 0; attempt < 10; attempt++) {
            ensureTaskDeadline("getPromotionUrl.shortLink");
            Map<String, String> links = readPromotionShortLinks(browser);
            String regular = links == null ? null : links.get("productUrl");
            String coupon = links == null ? null : links.get("couponUrl");
            String link = !Strings.isEmpty(coupon) ? coupon : regular;
            if (Strings.isEmpty(link)) link = org.rx.crawler.task.common.PromotionOutputParser.firstShortUrl(
                    readPromotionOutputText(browser, false), org.rx.crawler.task.price.PriceCodes.JD);
            if (!Strings.isEmpty(regular)) outputs.put("identityPromotionUrl", regular);
            if (!Strings.isEmpty(link)) { outputs.put("shortUrl", link); break; }
            browser.executeScript("return document.readyState;");
            Extends.sleep(Math.max(180, Math.min(350, config.nextStepDelayMillis() / 2)));
        }
        if (nativeClickPromotionOutputTab(browser, "京口令")) {
            for (int attempt = 0; attempt < 10; attempt++) {
                ensureTaskDeadline("getPromotionUrl.shortCommand");
                String token = org.rx.crawler.task.common.PromotionOutputParser.jdShortToken(readPromotionOutputText(browser, true));
                if (!Strings.isEmpty(token)) { outputs.put("promotionToken", token); break; }
                browser.executeScript("return document.readyState;");
                Extends.sleep(Math.max(180, Math.min(350, config.nextStepDelayMillis() / 2)));
            }
        }
        return outputs;
    }

    private Map<String, String> readPromotionShortLinks(Browser browser) {
        return browser.executeScript("""
                function visible(e){for(var p=e;p&&p.nodeType===1;p=p.parentElement){var s=getComputedStyle(p);if(s.display==='none'||s.visibility==='hidden')return false;}var r=e.getBoundingClientRect();return r.width>0&&r.height>0;}
                function norm(s){return (s||'').replace(/\\s+/g,'').replace(/[：:]$/,'');}
                function kind(e){var t=norm(e.innerText);return /^(优惠券链接|优惠券短链接|优惠券短链)$/.test(t)?'couponUrl':/^(推广链接|推广短链接|推广短链)$/.test(t)?'productUrl':'';}
                var roots=Array.from(document.querySelectorAll('.el-dialog,[role="dialog"],.modal,.ant-modal')).filter(visible);
                for(var ri=roots.length-1;ri>=0;ri--){var root=roots[ri],result={};
                  var labels=Array.from(root.querySelectorAll('label,span,div,p,dt,td')).filter(visible).filter(e=>kind(e));
                  for(var label of labels){var key=kind(label);
                    for(var block=label.parentElement,d=0;block&&block!==root&&d<4;block=block.parentElement,d++){
                      if(labels.some(e=>e!==label&&kind(e)!==key&&block.contains(e)))break;
                      var text=(block.innerText||'')+' '+Array.from(block.querySelectorAll('input,textarea')).filter(visible).map(e=>e.value||'').join(' ')
                        +' '+Array.from(block.querySelectorAll('a[href]')).filter(visible).map(e=>e.href).join(' ');
                      var links=Array.from(new Set(text.match(/https?:\\/\\/u\\.jd\\.com\\/[A-Za-z0-9_-]+/g)||[]));
                      if(links.length===1){result[key]=links[0];break;}
                    }
                  }
                  if(result.couponUrl||result.productUrl)return result;
                }
                return {};
                """);
    }

    private boolean nativeClickPromotionOutputTab(Browser browser, String label) {
        Boolean marked = browser.executeScript("""
                function visible(e){for(var p=e;p&&p.nodeType===1;p=p.parentElement){var s=getComputedStyle(p);if(s.display==='none'||s.visibility==='hidden')return false;}var r=e.getBoundingClientRect();return r.width>0&&r.height>0;}
                document.querySelectorAll('[data-rx-jd-output-tab]').forEach(e=>e.removeAttribute('data-rx-jd-output-tab'));
                var roots=Array.from(document.querySelectorAll('.el-dialog,[role="dialog"],.modal,.ant-modal')).filter(visible);
                for(var r=roots.length-1;r>=0;r--){
                  var nodes=Array.from(roots[r].querySelectorAll('[role="tab"],.el-tabs__item,button,a,span,div'));
                  for(var e of nodes){if(visible(e)&&(e.innerText||'').trim()===arguments[0]){
                    var target=e.closest('[role="tab"],.el-tabs__item,button,a')||e;
                    var anchor=target.closest('a[href]');
                    var href=anchor?(anchor.getAttribute('href')||'').trim():'';
                    if(href&&!/^#/.test(href)&&!/^javascript:\\s*(?:void\\(0\\)|;?)\\s*;?$/i.test(href))continue;
                    target.setAttribute('data-rx-jd-output-tab','1');return true;
                  }}
                }
                return false;
                """, label);
        if (!Boolean.TRUE.equals(marked)) return false;
        browser.elementClick("[data-rx-jd-output-tab='1']", false);
        return true;
    }

    private String readPromotionOutputText(Browser browser, boolean shortCommandOnly) {
        return browser.executeScript("""
                function visible(e){for(var p=e;p&&p.nodeType===1;p=p.parentElement){var s=getComputedStyle(p);if(s.display==='none'||s.visibility==='hidden')return false;}var r=e.getBoundingClientRect();return r.width>0&&r.height>0;}
                var roots=Array.from(document.querySelectorAll('.el-dialog,[role="dialog"],.modal,.ant-modal')).filter(visible);
                function content(root){return (root.innerText||'')+'\\n'+Array.from(root.querySelectorAll('input,textarea')).filter(visible).map(e=>e.value||'').join('\\n');}
                function commandText(block){var fields=Array.from(block.querySelectorAll('input,textarea')).filter(visible).map(e=>e.value||'').filter(Boolean);if(fields.length)return fields.join('\\n');var clone=block.cloneNode(true);clone.querySelectorAll('button,a,[role="button"]').forEach(e=>e.remove());return clone.textContent||'';}
                for(var ri=roots.length-1;ri>=0;ri--){var root=roots[ri];
                  if(!arguments[0])return content(root);
                  var labels=Array.from(root.querySelectorAll('label,span,div,p,dt,h3,h4')).filter(visible);
                  for(var label of labels){var value=(label.innerText||'').trim();if(!/^短口令[：:]?$/.test(value))continue;
                    for(var block=label.parentElement,d=0;block&&block!==root&&d<4;block=block.parentElement,d++){
                      if((block.innerText||'').includes('长口令'))break;
                      var text=commandText(block);if(/[!！]/.test(text))return text;
                    }
                  }
                }
                return '';
                """, shortCommandOnly);
    }

    private ProductInfoDto readProductInfo(Browser browser) {
        return readProductInfo(browser, null);
    }

    private ProductInfoDto readProductInfo(Browser browser, String keyword) {
        // 以「我要推广」按钮向上找商品卡；尺寸放宽；佣金+到手价+我要推广 即可（一键领链可选）
        String script = "var kw=String(arguments[0]||'');" +
                "function norm(s){return (s||'').replace(/\\s+/g,' ').trim();}" +
                "function visible(el){var s=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return s.display!=='none'&&s.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "function text(el){return norm(el.innerText||el.textContent||el.value||el.getAttribute('title')||el.getAttribute('aria-label'));}" +
                "function isRecommend(el){return !!(el.closest && el.closest('.recommend-goods,[class*=\"recommend\"]'));}" +
                "function cardScore(el){if(isRecommend(el)){return 999999;}var r=el.getBoundingClientRect(),t=text(el);" +
                "if(r.width<160||r.width>720||r.height<180||r.height>1200){return 999999;}" +
                "if(t.indexOf('佣金比例')<0&&t.indexOf('佣金')<0){return 999999;}" +
                "if(t.indexOf('到手价')<0&&t.indexOf('￥')<0){return 999999;}" +
                "if(t.indexOf('我要推广')<0&&t.indexOf('一键领链')<0){return 999999;}" +
                "var imgs=el.querySelectorAll('img').length,as=el.querySelectorAll('a[href]').length;" +
                "var sc=r.width*r.height - imgs*8000 - as*800;" +
                "if(el.classList&&el.classList.contains('search-card')){sc-=200000;}" +
                "if(kw&&(t.indexOf(kw)>=0||el.querySelector('a[href*=\"'+kw+'\"]'))){sc-=500000;}" +
                // 含 item.jd.com 标题链的卡优先
                "if(/item\\.jd\\.(com|hk)|jingdonghealth|jkcsjd/.test(t)||el.querySelector('a[href*=\"item.jd.com\"],a[href*=\"item.jd.hk\"],a[href*=\"jingdonghealth\"],a[href*=\"jkcsjd\"]')){sc-=50000;}" +
                "return sc;}" +
                "function hrefOf(a){var href=a.href||a.getAttribute('href')||'';return href.indexOf('//')===0?location.protocol+href:href;}" +
                "function anchorName(a){return norm(a.getAttribute('title')||a.innerText||a.textContent);}" +
                "function productAnchor(card){var selectors=['p.two a[href][title]','p[class*=two] a[href][title]','a[href][title]','a[href*=\"item.jd.com\"]','a[href*=\"item.jd.hk\"]','a[href*=\"jingdonghealth\"]','a[href*=\"jkcsjd\"]'];" +
                "if(kw){for(var si=0;si<selectors.length;si++){var as=Array.prototype.slice.call(card.querySelectorAll(selectors[si]));" +
                "for(var i=0;i<as.length;i++){var a=as[i],name=anchorName(a),href=hrefOf(a);" +
                "if(!visible(a)||!name||/我要推广|一键领链|查看全部|更多|清空|奖励活动|去报名/.test(name)){continue;}" +
                "if(/item\\.jd\\.(com|hk)|\\.jd\\.(com|hk)|jingdonghealth|jkcsjd/.test(href)&&!/proManager/.test(href)&&href.indexOf(kw)>=0){return {name:name,href:href};}}}}" +
                "for(var si=0;si<selectors.length;si++){var as=Array.prototype.slice.call(card.querySelectorAll(selectors[si]));" +
                "for(var i=0;i<as.length;i++){var a=as[i],name=anchorName(a),href=hrefOf(a);" +
                "if(!visible(a)||!name||/我要推广|一键领链|查看全部|更多|清空|奖励活动|去报名/.test(name)){continue;}" +
                "if(/item\\.jd\\.(com|hk)|\\.jd\\.(com|hk)|jingdonghealth|jkcsjd/.test(href)&&!/proManager/.test(href)){return {name:name,href:href};}}}" +
                "return null;}" +
                "function bestLink(card){var as=Array.prototype.slice.call(card.querySelectorAll('a[href]'));" +
                "var best='';var bestScore=-1;" +
                "for(var i=0;i<as.length;i++){var a=as[i];if(!visible(a)){continue;}var t=anchorName(a)||text(a);var href=hrefOf(a);" +
                "if(/我要推广|一键领链|查看全部|更多|清空|奖励活动|去报名/.test(t||'')){continue;}" +
                "var score=0;if(/item\\.jd\\.(com|hk)|jingdonghealth|jkcsjd/.test(href)){score+=200;}else if(/\\.jd\\.(com|hk)/.test(href)&&!/proManager/.test(href)){score+=80;}" +
                "if(kw&&href.indexOf(kw)>=0){score+=1000;}" +
                "score+=(t||'').length;if(score>bestScore){best=href;bestScore=score;}}" +
                "return best;}" +
                "function bestImage(card){var imgs=Array.prototype.slice.call(card.querySelectorAll('img'));" +
                "for(var i=0;i<imgs.length;i++){var img=imgs[i];if(!visible(img)){continue;}return img.currentSrc||img.src||img.getAttribute('data-src')||img.getAttribute('src')||'';}" +
                "return '';}" +
                "function extract(card, re){var m=text(card).match(re);return m?m[1]||m[0]:'';}" +
                "var nodes=Array.prototype.slice.call(document.querySelectorAll('button,a,span,div'));var card=null,bestCardScore=999999;" +
                "for(var i=0;i<nodes.length;i++){var e=nodes[i];if(!visible(e)||text(e)!=='我要推广'){continue;}" +
                "if(isRecommend(e)){continue;}" +
                "var p=e;for(var d=0;p&&d<12;d++,p=p.parentElement){var sc=cardScore(p);if(sc<bestCardScore){card=p;bestCardScore=sc;}}}" +
                "if(!card){return null;}" +
                "var titleAnchor=productAnchor(card),anchors=Array.prototype.slice.call(card.querySelectorAll('a[href]'));" +
                "var name=titleAnchor?titleAnchor.name:'',nameScore=name?999999:-1,link=titleAnchor?titleAnchor.href:'';" +
                "for(var n=0;n<anchors.length;n++){var a=anchors[n],t=anchorName(a)||text(a),href=hrefOf(a);" +
                "if(!visible(a)||!t||/我要推广|一键领链|查看全部|更多|清空|奖励活动|去报名/.test(t)){continue;}" +
                "if(/旗舰店|专卖店|店铺|自营|京配|促销|券/.test(t)&&t.length<=40){continue;}" +
                "var score=t.length;if(/item\\.jd\\.com|\\.jd\\.com/.test(href)&&!/proManager/.test(href)){score+=80;}" +
                "if(kw&&href.indexOf(kw)>=0){score+=1000;}" +
                "if(score>nameScore){name=t;nameScore=score;link=href;}}" +
                UNION_CARD_SHOP_SCRIPT +
                "var store=shopName(card);" +
                "if(!store){var storeNodes=Array.prototype.slice.call(card.querySelectorAll('a,span,div'));for(var s=0;s<storeNodes.length;s++){var se=storeNodes[s],st=text(se);" +
                "if(!visible(se)||!st||st==='我要推广'||st==='一键领链'){continue;}" +
                "if(/旗舰店|专卖店|店$|店铺|官方|专区/.test(st)&&st.length<=50){store=st;}}" +
                "}" +
                "return {" +
                "imageUrl: bestImage(card)," +
                "productName: name || extract(card,/([\\u4e00-\\u9fa5A-Za-z0-9【】\\(\\)\\[\\]\\-_.+·\\s]{6,120})/)," +
                "productLink: link || bestLink(card)," +
                "commissionRate: extract(card,/佣金比例[:：]?\\s*([0-9.]+%)/)||extract(card,/\\|\\s*佣金比例\\s*([0-9.]+%)/)," +
                "price: extract(card,/到手价\\s*[￥¥]?\\s*([0-9.]+(?:\\.[0-9]+)?(?:[万千]?)?)/)||extract(card,/[￥¥]\\s*([0-9.]+)/)," +
                "priceText: text(card)," +
                "storeName: store" +
                "};";
        Map<String, Object> raw = Strings.isEmpty(keyword)
                ? browser.executeScript(script)
                : browser.executeScript(script, keyword);
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        Map<String, Object> payload = new java.util.LinkedHashMap<>(raw);
        JdPagePrice.Price pagePrice = JdPagePrice.read(String.valueOf(payload.remove("priceText")),
                payload.get("price") == null ? null : payload.get("price").toString());
        payload.put("price", pagePrice.amount());
        payload.put("priceField", pagePrice.field());
        ProductInfoDto dto = objectMapper.convertValue(payload, ProductInfoDto.class);
        if (dto != null) {
            if (dto.getProductName() != null) {
                dto.setProductName(dto.getProductName().trim());
            }
            if (dto.getProductLink() != null && dto.getProductLink().startsWith("//")) {
                dto.setProductLink("https:" + dto.getProductLink());
            }
            dto.setImageUrl(normalizeHttpUrl(dto.getImageUrl()));
        }
        return dto;
    }

    private static String normalizeHttpUrl(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("//")) {
            return "https:" + trimmed;
        }
        if (trimmed.startsWith("jfs/")) {
            return "https://img14.360buyimg.com/n1/" + trimmed;
        }
        return trimmed;
    }

    private Map<String, Object> collectPromotionDialogDiagnostics(Browser browser) {
        return browser.executeScript("function norm(s){return (s||'').replace(/\\s+/g,' ').trim();}" +
                "function visible(el){var st=getComputedStyle(el),r=el.getBoundingClientRect();" +
                "return st.display!=='none'&&st.visibility!=='hidden'&&r.width>0&&r.height>0;}" +
                "function parents(el){var list=[];for(var p=el.parentElement;p&&p!==document.body&&list.length<5;p=p.parentElement){list.push({tag:p.tagName,role:p.getAttribute('role')||'',className:norm(p.className).substring(0,120),text:norm(p.innerText).substring(0,80)});}return list;}" +
                "function item(el){var r=el.getBoundingClientRect();return {tag:el.tagName,role:el.getAttribute('role')||'',className:norm(el.className).substring(0,120),text:norm(el.innerText||el.value||el.getAttribute('title')||el.getAttribute('placeholder')).substring(0,80)," +
                "value:norm(el.value).substring(0,120),placeholder:norm(el.getAttribute('placeholder')).substring(0,80),disabled:!!el.disabled,readOnly:!!el.readOnly,top:Math.round(r.top),left:Math.round(r.left),width:Math.round(r.width),height:Math.round(r.height),parents:parents(el)};}" +
                "return {url:location.href,inputs:Array.prototype.slice.call(document.querySelectorAll('input,textarea')).filter(visible).map(item)," +
                "buttons:Array.prototype.slice.call(document.querySelectorAll('button,a,[role=\"button\"],[role=\"option\"],li')).filter(visible).map(item)," +
                "body:norm(document.body?document.body.innerText:'').substring(0,1200)};");
    }

    private String bodySnippet(Browser browser) {
        String body = "";
        for (int i = 0; i < 3; i++) {
            try {
                body = browser.executeScript("return document.body ? document.body.innerText : '';");
                break;
            } catch (Exception e) {
                String message = e.getMessage();
                if (message != null && (message.contains("Execution context was destroyed") || message.contains("because of a navigation"))) {
                    log.debug("Read JD union body while navigating, retry={}", i + 1);
                    Extends.sleep(500L * (i + 1));
                    continue;
                }
                log.warn("Read JD union body fail, currentUrl={}, error={}", browser.getCurrentUrl(), message);
                return "";
            }
        }
        if (Strings.isEmpty(body) || body.length() <= 2000) {
            return body;
        }
        return body.substring(0, 2000);
    }

    private boolean containsAny(String value, String... keys) {
        if (Strings.isEmpty(value)) {
            return false;
        }
        for (String key : keys) {
            if (value.contains(key)) {
                return true;
            }
        }
        return false;
    }

    private boolean isDebugEnabled(PromotionUrlRequest request) {
        if (request != null && request.getDebugEnabled() != null) {
            return request.getDebugEnabled();
        }
        return appConfig.getCustom().isDebugEnabled();
    }

    private void ensureTaskDeadline(String stage) throws TimeoutException {
        Long deadline = taskDeadlineHolder.get();
        if (deadline != null && System.currentTimeMillis() > deadline) {
            throw new TimeoutException("JD union task timeout at " + stage);
        }
    }

    private String resolveDebugOutputDir(PromotionUrlRequest request, JdUnionConfig config) {
        if (request != null && !Strings.isEmpty(request.getDebugOutputDir())) {
            return request.getDebugOutputDir();
        }
        return config == null ? null : config.getDebugOutputDir();
    }

    private final class DebugRecorder {
        private final boolean enabled;
        private final Path taskDir;
        private int stepIndex;

        private DebugRecorder(PromotionUrlRequest request, JdUnionConfig config, ObjectMapper objectMapper) {
            this(request, config, objectMapper, TASK_TYPE);
        }

        private DebugRecorder(PromotionUrlRequest request, JdUnionConfig config, ObjectMapper objectMapper, String taskType) {
            this.enabled = isDebugEnabled(request);
            if (!enabled) {
                this.taskDir = null;
                return;
            }
            String baseDir = resolveDebugOutputDir(request, config);
            String profileName = Strings.isEmpty(request.getProfileName()) ? "default" : request.getProfileName();
            String keyword = Strings.isEmpty(request.getKeyword()) ? "unknown" : request.getKeyword();
            String time = LocalDateTime.now().format(DEBUG_TIME_FORMATTER);
            this.taskDir = Paths.get(baseDir, profileName, keyword + "-" + time);
            try {
                Files.createDirectories(this.taskDir);
                DebugSnapshots.writeUtf8(this.taskDir.resolve("_task.txt"),
                        "taskType=" + taskType + System.lineSeparator()
                                + "profileName=" + profileName + System.lineSeparator()
                                + "keyword=" + keyword + System.lineSeparator());
            } catch (Exception e) {
                log.warn("JD union debug directory init fail, path={}, error={}", this.taskDir, e.getMessage(), e);
            }
        }

        private boolean enabled() {
            return enabled;
        }

        private Path getTaskDir() {
            return taskDir;
        }

        private void snapshot(Browser browser, String step) {
            if (!enabled || browser == null || taskDir == null) {
                return;
            }
            String safeStep = step == null ? "step" : step.replaceAll("[^a-zA-Z0-9._-]+", "_");
            int index = ++stepIndex;
            String html = "";
            try {
                html = browser.executeScript("return document.documentElement ? document.documentElement.outerHTML : '';");
            } catch (Exception e) {
                log.warn("JD union debug snapshot fail, step={}, error={}", step, e.getMessage(), e);
            }
            DebugSnapshots.writeUtf8(taskDir.resolve(String.format("%02d_%s.html", index, safeStep)), html);
            String stem = String.format("%02d_%s", index, safeStep);
            DebugSnapshots.writeViewport(taskDir, stem, browser);
            DebugSnapshots.writeDesktop(taskDir, stem);
        }

        private void snapshotText(String step, String text) {
            if (!enabled || taskDir == null) {
                return;
            }
            String safeStep = step == null ? "step" : step.replaceAll("[^a-zA-Z0-9._-]+", "_");
            int index = ++stepIndex;
            String body = text == null ? "" : text;
            DebugSnapshots.writeUtf8(taskDir.resolve(String.format("%02d_%s.html", index, safeStep)),
                    "<html><body><pre>" + escapeHtml(body) + "</pre></body></html>");
        }

        private String escapeHtml(String value) {
            return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }
    }
}
