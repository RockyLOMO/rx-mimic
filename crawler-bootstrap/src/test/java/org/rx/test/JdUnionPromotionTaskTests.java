package org.rx.test;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.rx.crawler.config.AppConfig;
import org.rx.crawler.service.Browser;
import org.rx.crawler.task.common.BrowserPreflightService;
import org.rx.crawler.task.common.BrowserProfileManager;
import org.rx.crawler.task.common.CrawlEntryOptions;
import org.rx.crawler.task.common.CrawlResultValidator;
import org.rx.crawler.task.common.CrawlEntryService;
import org.rx.crawler.task.common.ProductInfoDto;
import org.rx.crawler.task.common.PromotionUrlRequest;
import org.rx.crawler.task.jd.JdMallTask;
import org.rx.crawler.task.jd.JdProductDetailRequest;
import org.rx.crawler.task.jd.JdProductDetailResult;
import org.rx.crawler.task.jd.JdSearchItem;
import org.rx.crawler.task.jd.JdSearchRequest;
import org.rx.crawler.task.jd.JdSearchResult;
import org.rx.crawler.task.jd.JdUnionProductItem;
import org.rx.crawler.task.jd.JdUnionProductSearchRequest;
import org.rx.crawler.task.jd.JdUnionProductSearchResult;
import org.rx.crawler.task.jd.JdUnionPromotionOrdersRequest;
import org.rx.crawler.task.jd.JdUnionPromotionOrdersResult;
import org.rx.crawler.task.common.PromotionUrlResult;
import org.rx.crawler.task.jd.JdUnionPromotionTask;
import org.rx.crawler.task.common.CustomCrawlStatus;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class JdUnionPromotionTaskTests {
    @TempDir
    Path tempDir;

    @Test
    public void commonChromeProfileShouldBeDefault() {
        AppConfig config = new AppConfig();
        config.getCustom().getChrome().setProfileBasePath(tempDir.toString());
        BrowserProfileManager manager = new BrowserProfileManager(config);

        assertEquals("common", manager.defaultProfileName());
        assertEquals(tempDir.resolve("common").toString(), manager.resolveProfileDataPath(null));
        assertEquals("jd-union-5", manager.normalizeProfileName("jd union/5"));
    }

    @Test
    public void jdUnionConfigShouldUseOverviewAsLoginEntry() {
        AppConfig config = new AppConfig();

        assertEquals("https://union.jd.com/overview", config.getCustom().getJdUnion().getOverviewUrl());
        assertEquals("https://union.jd.com/entire", config.getCustom().getJdUnion().getEntireUrl());
        assertEquals("https://union.jd.com/order", config.getCustom().getJdUnion().getOrderUrl());
        assertEquals("https://union.jd.com/overview", config.getCustom().getJdUnion().getLoginCheckUrl());
    }

    @Test
    public void jdUnionTaskTypeShouldBeGetPromotionUrl() {
        ObjectMapper objectMapper = new ObjectMapper();
        AppConfig config = new AppConfig();
        config.getCustom().setRemotingEnabled(false);
        JdUnionPromotionTask task = new JdUnionPromotionTask(config, new BrowserProfileManager(config),
                new CrawlEntryService(new BrowserPreflightService()), objectMapper);

        assertEquals("getPromotionUrl", task.taskType());
    }

    @Test
    public void overviewUrlShouldBeRecognizedAsLoggedInPage() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        AppConfig config = new AppConfig();
        config.getCustom().setRemotingEnabled(false);
        JdUnionPromotionTask task = new JdUnionPromotionTask(config, new BrowserProfileManager(config),
                new CrawlEntryService(new BrowserPreflightService()), objectMapper);

        Method isLoggedInUrl = JdUnionPromotionTask.class.getDeclaredMethod("isLoggedInUrl", String.class);
        isLoggedInUrl.setAccessible(true);
        assertTrue((Boolean) isLoggedInUrl.invoke(task, "https://union.jd.com/overview"));
        assertTrue((Boolean) isLoggedInUrl.invoke(task, "https://union.jd.com/proManager/index?pageNo=1"));
        assertFalse((Boolean) isLoggedInUrl.invoke(task, "https://union.jd.com/index?returnUrl=abc"));
    }

    @Test
    public void loginBodyShouldBeDetectedEvenOnWorkbenchUrl() {
        ObjectMapper objectMapper = new ObjectMapper();
        AppConfig config = new AppConfig();
        config.getCustom().setRemotingEnabled(false);
        JdUnionPromotionTask task = new JdUnionPromotionTask(config, new BrowserProfileManager(config),
                new CrawlEntryService(new BrowserPreflightService()), objectMapper);

        String marketingLogin = "账号登录扫码登录\n请使用京东商城账号登录\n跳过登录，先逛逛>";
        String passportLogin = "密码登录\n短信登录\n个人用户登录\n企业用户登录\n手机扫码安全登录";
        String loggedIn = "京东联盟\n我要推广\n商品推广\n推广管理";

        assertTrue(task.looksLikeJdLoginBody(marketingLogin));
        assertTrue(task.looksLikeJdLoginBody(passportLogin));
        assertFalse(task.looksLikeJdLoginBody(loggedIn));
        assertTrue(task.looksLikeJdLoggedInBody(loggedIn));
        assertFalse(task.looksLikeJdLoggedInBody(marketingLogin));
    }

    @Test
    public void crawlEntryNeedsLoginByBodyWhenUrlLooksLoggedIn() {
        CrawlEntryOptions options = new CrawlEntryOptions();
        options.setLoginUrlPrefix("https://union.jd.com/index?returnUrl=");
        options.setLoginRequiredUrlMatcher(url -> url != null && url.contains("index?returnUrl="));
        options.setLoginRequiredBodyMatcher(body -> body != null && body.contains("请使用京东商城账号登录"));
        options.setLoggedInUrlMatcher(url -> url != null && url.contains("promanager"));

        String workbenchUrl = "https://union.jd.com/proManager/index?pageNo=1";
        String loginBody = "请使用京东商城账号登录\n扫码登录";
        assertTrue(org.rx.crawler.task.common.CrawlEntryService.needsLogin(workbenchUrl, loginBody, options),
                "workbench URL + login body must require login wait");
        assertFalse(org.rx.crawler.task.common.CrawlEntryService.needsLogin(workbenchUrl, "我要推广\n商品推广", options));
        assertTrue(org.rx.crawler.task.common.CrawlEntryService.needsLogin(
                "https://union.jd.com/index?returnUrl=https%3A%2F%2Funion.jd.com%2Foverview", "", options));
    }

    @Test
    public void promotionOrdersTimeRangeShouldRequireStartBeforeEnd() {
        JdUnionPromotionOrdersRequest request = new JdUnionPromotionOrdersRequest();
        request.setStartTime("2026-04-15");
        request.setEndTime("2026-05-08");
        assertTrue(request.isTimeRangeValid());

        request.setStartTime("2026-05-09");
        request.setEndTime("2026-05-08");
        assertFalse(request.isTimeRangeValid());
    }

    @Test
    public void productInfoValidationShouldRejectBlankRequiredFields() {
        ProductInfoDto dto = new ProductInfoDto();
        dto.setProductName("测试商品");
        dto.setProductLink("");
        dto.setCommissionRate("1.50%");
        dto.setStoreName("测试店铺");

        List<String> errors = CrawlResultValidator.validateRequired("productInfo", dto);

        assertFalse(errors.isEmpty());
        assertTrue(errors.toString().contains("productLink"));
    }

    @Test
    public void jdProductInfoShouldPreferCardTitleAnchorName() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        AppConfig config = new AppConfig();
        JdUnionPromotionTask task = new JdUnionPromotionTask(config, new BrowserProfileManager(config),
                new CrawlEntryService(new BrowserPreflightService()), objectMapper);

        Map<String, Object> raw = new LinkedHashMap<String, Object>();
        raw.put("productName", "韩束白蛮腰美白防晒霜京东自营防紫外线防晒隔离三合一520礼物30ml");
        raw.put("productLink", "https://item.jd.com/100059484008.html");
        raw.put("commissionRate", "4.1%");
        raw.put("storeName", "KANS韩束京东自营旗舰店");
        raw.put("price", "35.91");
        raw.put("imageUrl", "https://img14.360buyimg.com/demo.jpg");

        Browser browser = mock(Browser.class);
        ArgumentCaptor<String> scriptCaptor = ArgumentCaptor.forClass(String.class);
        when(browser.<Map<String, Object>>executeScript(scriptCaptor.capture())).thenReturn(raw);

        Method method = JdUnionPromotionTask.class.getDeclaredMethod("readProductInfo", Browser.class);
        method.setAccessible(true);
        ProductInfoDto dto = (ProductInfoDto) method.invoke(task, browser);

        assertEquals(raw.get("productName"), dto.getProductName());
        assertEquals(raw.get("productLink"), dto.getProductLink());
        String script = scriptCaptor.getValue();
        assertTrue(script.contains("p.two a[href][title]"));
        assertTrue(script.contains("anchorName"));
        assertTrue(script.contains("奖励活动|去报名"));
    }

    @Test
    public void jdCardScriptsReadTheShopNameFromTheShopRowBeforeShopNameKeywords() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        AppConfig config = new AppConfig();
        JdUnionPromotionTask task = new JdUnionPromotionTask(config, new BrowserProfileManager(config),
                new CrawlEntryService(new BrowserPreflightService()), objectMapper);
        Browser browser = mock(Browser.class);
        ArgumentCaptor<String> scriptCaptor = ArgumentCaptor.forClass(String.class);
        when(browser.<Object>executeScript(scriptCaptor.capture(), org.mockito.ArgumentMatchers.any())).thenReturn(null);

        Method productInfo = JdUnionPromotionTask.class.getDeclaredMethod("readProductInfo", Browser.class, String.class);
        productInfo.setAccessible(true);
        productInfo.invoke(task, browser, "100010923570");
        Method cards = JdUnionPromotionTask.class.getDeclaredMethod("readPromotionCards", Browser.class, int.class);
        cards.setAccessible(true);
        cards.invoke(task, browser, 5);

        assertEquals(2, scriptCaptor.getAllValues().size());
        for (String script : scriptCaptor.getAllValues()) {
            // Shop names such as 京东大药房 or 京东自营 carry no shop keyword, so the shop row is read by structure.
            assertTrue(script.contains("function shopName(card){"));
            assertTrue(script.contains("querySelector('.shop-detail')"));
            assertTrue(script.contains("getAttribute('title')"));
            int call = script.indexOf("var store=shopName(card)");
            assertTrue(call > 0, "shop row must be read first");
            assertTrue(script.indexOf("旗舰店|专卖店", call) > call, "shop keywords stay as the fallback");
        }
    }

    @Test
    public void jdUnionAuthorizedIntegration() throws Exception {
        assumeTrue(Boolean.parseBoolean(System.getProperty("jd.union.integration", "false")));

        ObjectMapper objectMapper = new ObjectMapper();
        AppConfig config = new AppConfig();
        config.getCustom().setRemotingEnabled(false);
        // 集成验证默认开 debug（HTML 步骤快照），可用 -Dapp.custom.debugEnabled=false 关闭
        config.getCustom().setDebugEnabled(
                Boolean.parseBoolean(System.getProperty("app.custom.debugEnabled", "true")));
        org.rx.crawler.task.common.ChromeProfilePaths.applyBaseOverride(config.getCustom().getChrome());
        Path debugDir = Paths.get(System.getProperty("app.custom.jdUnion.debugOutputDir",
                "data/jd-union/debug")).toAbsolutePath();
        config.getCustom().getJdUnion().setDebugOutputDir(debugDir.toString());
        // 默认不强制预检（有缓存则快）；需要每次强制时再开 forcePreflight=true
        config.getCustom().getJdUnion().setForcePreflight(
                Boolean.parseBoolean(System.getProperty("app.custom.jdUnion.forcePreflight", "false")));
        config.getCustom().getJdUnion().setPreflightEnabled(
                Boolean.parseBoolean(System.getProperty("app.custom.jdUnion.preflightEnabled", "true")));
        config.getCustom().getJdUnion().setLoginWaitSeconds(
                Integer.parseInt(System.getProperty("jd.union.loginWaitSeconds", "180")));
        config.getCustom().getJdUnion().setKeepBrowserOpenOnLoginRequired(
                Boolean.parseBoolean(System.getProperty("jd.union.keepBrowserOpenOnLoginRequired", "true")));
        config.getCustom().getJdUnion().setKeepBrowserOpenSecondsOnLoginRequired(
                Integer.parseInt(System.getProperty("jd.union.keepBrowserOpenSecondsOnLoginRequired", "180")));

        JdUnionPromotionTask task = new JdUnionPromotionTask(config, new BrowserProfileManager(config),
                new CrawlEntryService(new BrowserPreflightService()), objectMapper);
        PromotionUrlRequest request = new PromotionUrlRequest();
        request.setKeyword(System.getProperty("jd.union.keyword",
                System.getProperty("jd.union.skuId", "100059484008")));
        request.setAdSiteName(System.getProperty("jd.union.adSiteName", "0"));
        request.setProfileName(System.getProperty("jd.union.profileName", "common"));
        request.setDebugEnabled(true);
        request.setDebugOutputDir(debugDir.toString());

        PromotionUrlResult result = task.getPromotionUrl(request);
        System.out.println("JD_UNION_RESULT=" + objectMapper.writeValueAsString(result));
        System.out.println("JD_UNION_DEBUG_DIR=" + result.getDiagnostics().get("debugOutputDir"));
        assertNotNull(result.getStatus());
        if (result.getStatus() == CustomCrawlStatus.LOGIN_REQUIRED) {
            Thread.sleep(Long.parseLong(System.getProperty("jd.union.loginWaitMillis", "300000")));
            if (Boolean.parseBoolean(System.getProperty("jd.union.retryAfterLogin", "true"))) {
                result = task.getPromotionUrl(request);
                System.out.println("JD_UNION_RESULT_RETRY=" + objectMapper.writeValueAsString(result));
                System.out.println("JD_UNION_DEBUG_DIR_RETRY=" + result.getDiagnostics().get("debugOutputDir"));
                assertNotNull(result.getStatus());
            }
        }
        if (result.getStatus() == CustomCrawlStatus.LOGIN_REQUIRED) {
            return;
        }
        assertEquals(CustomCrawlStatus.SUCCESS, result.getStatus(), "task status must be SUCCESS");
        assertNotNull(result.getPromotionUrl(), "promotionUrl must not be null");
        assertTrue(result.getPromotionUrl().startsWith("http"), "promotionUrl must be valid URL");
        assertNotNull(result.getProductInfo(), "productInfo must not be null");
        assertNotNull(result.getProductInfo().getProductName(), "productName must not be null");
        assertNotNull(result.getProductInfo().getProductLink(), "productLink must not be null");
        task.closeProfile(result.getProfileName());
    }

    @Test
    public void jdUnionPromotionUrlsIntegrationShouldPrintBatchResults() throws Exception {
        assumeTrue(Boolean.parseBoolean(System.getProperty("jd.union.batch.integration", "false")));

        ObjectMapper objectMapper = new ObjectMapper();
        AppConfig config = new AppConfig();
        config.getCustom().setRemotingEnabled(false);
        config.getCustom().setDebugEnabled(true);
        org.rx.crawler.task.common.ChromeProfilePaths.applyBaseOverride(config.getCustom().getChrome());
        Path debugDir = Paths.get("target", "jd-union-debug").toAbsolutePath();
        config.getCustom().getJdUnion().setDebugOutputDir(debugDir.toString());
        config.getCustom().getJdUnion().setForcePreflight(
                Boolean.parseBoolean(System.getProperty("app.custom.jdUnion.forcePreflight", "true")));
        config.getCustom().getJdUnion().setPreflightEnabled(
                Boolean.parseBoolean(System.getProperty("app.custom.jdUnion.preflightEnabled", "true")));
        config.getCustom().getJdUnion().setLoginWaitSeconds(
                Integer.parseInt(System.getProperty("jd.union.loginWaitSeconds", "180")));
        config.getCustom().getJdUnion().setKeepBrowserOpenOnLoginRequired(
                Boolean.parseBoolean(System.getProperty("jd.union.keepBrowserOpenOnLoginRequired", "true")));
        config.getCustom().getJdUnion().setKeepBrowserOpenSecondsOnLoginRequired(
                Integer.parseInt(System.getProperty("jd.union.keepBrowserOpenSecondsOnLoginRequired", "180")));

        JdUnionPromotionTask task = new JdUnionPromotionTask(config, new BrowserProfileManager(config),
                new CrawlEntryService(new BrowserPreflightService()), objectMapper);
        List<String> keywords = Arrays.asList(
                System.getProperty("jd.union.batch.keyword1", "100059484008"),
                System.getProperty("jd.union.batch.keyword2", "100002715968"));

        List<PromotionUrlResult> results = task.getPromotionUrls(keywords);
        System.out.println("JD_UNION_BATCH_RESULT=" + objectMapper.writeValueAsString(results));
        assertEquals(keywords.size(), results.size());
        for (PromotionUrlResult result : results) {
            assertNotNull(result.getStatus());
        }
        if (!results.isEmpty()) {
            task.closeProfile(results.get(0).getProfileName());
        }
    }

    @Test
    public void jdUnionPromotionOrdersIntegrationShouldSaveReadableDebugSnapshot() throws Exception {
        assumeTrue(Boolean.parseBoolean(System.getProperty("jd.union.orders.integration", "false")));

        ObjectMapper objectMapper = new ObjectMapper();
        AppConfig config = new AppConfig();
        config.getCustom().setRemotingEnabled(false);
        org.rx.crawler.task.common.ChromeProfilePaths.applyBaseOverride(config.getCustom().getChrome());
        Path debugDir = Paths.get("target", "jd-union-debug").toAbsolutePath();
        config.getCustom().setDebugEnabled(true);
        config.getCustom().getJdUnion().setDebugOutputDir(debugDir.toString());
        config.getCustom().getJdUnion().setForcePreflight(
                Boolean.parseBoolean(System.getProperty("app.custom.jdUnion.forcePreflight", "true")));
        config.getCustom().getJdUnion().setPreflightEnabled(
                Boolean.parseBoolean(System.getProperty("app.custom.jdUnion.preflightEnabled", "true")));

        JdUnionPromotionTask task = new JdUnionPromotionTask(config, new BrowserProfileManager(config),
                new CrawlEntryService(new BrowserPreflightService()), objectMapper);
        JdUnionPromotionOrdersRequest request = new JdUnionPromotionOrdersRequest();
        request.setStartTime(System.getProperty("jd.union.orders.startTime", LocalDate.now().minusMonths(1).toString()));
        request.setEndTime(System.getProperty("jd.union.orders.endTime", LocalDate.now().toString()));

        JdUnionPromotionOrdersResult result = task.getPromotionOrders(request);
        System.out.println("JD_UNION_ORDERS_RESULT=" + objectMapper.writeValueAsString(result));
        assertNotNull(result.getStatus());
        assertEquals(CustomCrawlStatus.SUCCESS, result.getStatus(), "orders task status must be SUCCESS");
        assertNotNull(result.getOrders(), "orders list must not be null");
        assertFalse(result.isLoginRequired(), "loginRequired should be false");

        Optional<Path> snapshot = Files.walk(debugDir)
                .filter(path -> path.getFileName().toString().endsWith(".html"))
                .sorted(Comparator.comparing(Path::toString))
                .findFirst();
        assertTrue(snapshot.isPresent());
        String html = new String(Files.readAllBytes(snapshot.get()), StandardCharsets.UTF_8);
        assertTrue(html.contains("<html") || html.contains("<body") || html.contains("京东联盟"));
        task.closeProfile(request.getProfileName());
    }

    /**
     * 闭环：联盟关键字搜索，随机取一条转链，再拉订单。
     * 然后主站按同一关键字搜索，随机取一条打开详情。
     * 订单只要任务成功返回即可。主站搜索和详情用主站登录判断。
     */
    @Test
    public void jdUnionChainShouldSearchPromoteAndOpenDetail() throws Exception {
        assumeTrue(Boolean.parseBoolean(System.getProperty("jd.union.chain.integration", "false")));

        ObjectMapper objectMapper = new ObjectMapper();
        AppConfig config = new AppConfig();
        config.getCustom().setRemotingEnabled(false);
        config.getCustom().setDebugEnabled(true);
        org.rx.crawler.task.common.ChromeProfilePaths.applyBaseOverride(config.getCustom().getChrome());
        Path debugDir = Paths.get("target", "jd-union-chain").toAbsolutePath();
        config.getCustom().getJdUnion().setDebugOutputDir(debugDir.toString());
        config.getBrowser().setHeadless(false);
        config.getBrowser().setFingerprintHeadless(false);
        config.getCustom().getJdUnion().setHeadless(false);
        config.getCustom().getJdMall().setHeadless(false);
        config.getCustom().getJdUnion().setForcePreflight(true);
        config.getCustom().getJdUnion().setLoginWaitSeconds(30);
        config.getCustom().getJdMall().setDebugOutputDir(debugDir.resolve("mall").toString());
        config.getCustom().getJdMall().setImageSaveDir(tempDir.resolve("jd-chain-images").toString());
        config.getCustom().getJdMall().setForcePreflight(true);
        config.getCustom().getJdMall().setLoginWaitSeconds(30);

        String profile = System.getProperty("jd.union.profileName", "common");
        JdUnionPromotionTask unionTask = new JdUnionPromotionTask(config, new BrowserProfileManager(config),
                new CrawlEntryService(new BrowserPreflightService()), objectMapper);
        JdUnionProductSearchRequest searchRequest = new JdUnionProductSearchRequest();
        searchRequest.setKeyword(System.getProperty("jd.union.chain.keyword", "抽纸"));
        searchRequest.setMaxResults(Integer.getInteger("jd.union.chain.maxResults", 8));
        searchRequest.setProfileName(profile);
        searchRequest.setForcePreflight(true);
        searchRequest.setDebugEnabled(true);
        searchRequest.setDebugOutputDir(debugDir.toString());

        JdUnionProductSearchResult searched = unionTask.searchProducts(searchRequest);
        System.out.println("JD_CHAIN_SEARCH=" + objectMapper.writeValueAsString(searched));
        assertEquals(CustomCrawlStatus.SUCCESS, searched.getStatus(), searched.getMessage());
        assertEquals("ajax", String.valueOf(searched.getDiagnostics().get("channel")));
        assertTrue(searched.getResultCount() > 0, "union search should return promotion cards");
        JdUnionProductItem picked = searched.getItems().get(
                ThreadLocalRandom.current().nextInt(searched.getItems().size()));
        assertTrue(picked.getSkuId() != null && picked.getSkuId().matches("\\d+"));
        assertTrue(picked.getProductName() != null && !picked.getProductName().trim().isEmpty());
        assertTrue(picked.getPrice() != null && picked.getPrice().matches(".*\\d.*"));
        System.out.println("JD_CHAIN_PICKED_SKU=" + picked.getSkuId());
        unionTask.closeProfile(profile);

        PromotionUrlRequest promotionRequest = new PromotionUrlRequest();
        promotionRequest.setKeyword(picked.getSkuId());
        promotionRequest.setAdSiteName(System.getProperty("jd.union.adSiteName", "0"));
        promotionRequest.setProfileName(profile);
        promotionRequest.setForcePreflight(true);
        promotionRequest.setDebugEnabled(true);
        promotionRequest.setDebugOutputDir(debugDir.toString());
        PromotionUrlResult promoted = unionTask.getPromotionUrl(promotionRequest);
        System.out.println("JD_CHAIN_PROMOTION=" + objectMapper.writeValueAsString(promoted));
        assertEquals(CustomCrawlStatus.SUCCESS, promoted.getStatus(), promoted.getMessage());
        assertEquals("ajax", String.valueOf(promoted.getDiagnostics().get("channel")));
        assertNotNull(promoted.getPromotionUrl());
        assertTrue(promoted.getPromotionUrl().startsWith("http"));
        assertNotNull(promoted.getProductInfo());
        assertTrue(promoted.getProductInfo().getProductLink().contains(picked.getSkuId()));
        unionTask.closeProfile(profile);

        JdUnionPromotionOrdersRequest ordersRequest = new JdUnionPromotionOrdersRequest();
        ordersRequest.setStartTime(System.getProperty("jd.union.orders.startTime", LocalDate.now().minusDays(7).toString()));
        ordersRequest.setEndTime(System.getProperty("jd.union.orders.endTime", LocalDate.now().toString()));
        ordersRequest.setProfileName(profile);
        ordersRequest.setForcePreflight(true);
        JdUnionPromotionOrdersResult orders = unionTask.getPromotionOrders(ordersRequest);
        System.out.println("JD_CHAIN_ORDERS=" + objectMapper.writeValueAsString(orders));
        assertEquals(CustomCrawlStatus.SUCCESS, orders.getStatus(), orders.getMessage());
        assertEquals("ajax", String.valueOf(orders.getDiagnostics().get("channel")));
        assertNotNull(orders.getOrders());
        unionTask.closeProfile(profile);

        JdMallTask mallTask = new JdMallTask(config, new BrowserProfileManager(config),
                new CrawlEntryService(new BrowserPreflightService()), objectMapper);
        JdSearchRequest mallSearchRequest = new JdSearchRequest();
        mallSearchRequest.setKeyword(searchRequest.getKeyword());
        mallSearchRequest.setMaxResults(Integer.getInteger("jd.union.chain.mallMaxResults", 10));
        mallSearchRequest.setProfileName(profile);
        mallSearchRequest.setForcePreflight(true);
        mallSearchRequest.setDebugEnabled(true);
        mallSearchRequest.setDebugOutputDir(debugDir.resolve("mall").toString());
        JdSearchResult mallSearched = mallTask.search(mallSearchRequest);
        System.out.println("JD_CHAIN_MALL_SEARCH=" + objectMapper.writeValueAsString(mallSearched));
        assertEquals(CustomCrawlStatus.SUCCESS, mallSearched.getStatus(), mallSearched.getMessage());
        assertTrue(mallSearched.getResultCount() > 0, "mall search should return items");
        JdSearchItem mallPicked = mallSearched.getItems().get(
                ThreadLocalRandom.current().nextInt(mallSearched.getItems().size()));
        assertTrue(mallPicked.getSkuId() != null && mallPicked.getSkuId().matches("\\d+"));
        assertTrue(mallPicked.getTitle() != null && !mallPicked.getTitle().trim().isEmpty());
        assertTrue(mallPicked.getPrice() != null && mallPicked.getPrice().matches(".*\\d.*"));
        assertTrue(mallPicked.getProductUrl() != null && mallPicked.getProductUrl().contains(mallPicked.getSkuId()));
        assertTrue(mallPicked.getShopName() != null && !mallPicked.getShopName().trim().isEmpty());
        assertTrue(mallPicked.getImageUrl() != null && mallPicked.getImageUrl().startsWith("http"));
        System.out.println("JD_CHAIN_MALL_PICKED_SKU=" + mallPicked.getSkuId());
        mallTask.closeProfile(profile);

        JdProductDetailRequest detailRequest = new JdProductDetailRequest();
        detailRequest.setSkuId(mallPicked.getSkuId());
        detailRequest.setProfileName(profile);
        detailRequest.setDownloadImages(false);
        detailRequest.setIncludeSpecs(true);
        detailRequest.setForcePreflight(true);
        detailRequest.setDebugEnabled(true);
        detailRequest.setDebugOutputDir(debugDir.resolve("mall").toString());
        JdProductDetailResult detail = mallTask.productDetail(detailRequest);
        System.out.println("JD_CHAIN_DETAIL=" + objectMapper.writeValueAsString(detail));
        assertEquals(CustomCrawlStatus.SUCCESS, detail.getStatus(), detail.getMessage());
        assertEquals(mallPicked.getSkuId(), detail.getSkuId());
        assertNotNull(detail.getTitle());
        assertFalse(detail.getTitle().trim().isEmpty());
        assertTrue(detail.getPrice() != null && detail.getPrice().matches(".*\\d.*"));
        assertTrue(detail.getShopName() != null && !detail.getShopName().trim().isEmpty());
        assertTrue(detail.getProductUrl() != null && detail.getProductUrl().contains(mallPicked.getSkuId()));
        assertTrue(detail.getMainImages() != null && !detail.getMainImages().isEmpty());
        assertTrue(detail.getMainImages().get(0).getUrl() != null
                && detail.getMainImages().get(0).getUrl().startsWith("http"));
        assertTrue(detail.getSpecs() != null && !detail.getSpecs().isEmpty());
        assertTrue(detail.getSpecs().get(0).getName() != null && !detail.getSpecs().get(0).getName().trim().isEmpty());
        assertTrue(detail.getSpecs().get(0).getValue() != null && !detail.getSpecs().get(0).getValue().trim().isEmpty());
        mallTask.closeProfile(profile);
        System.out.println("JD_CHAIN_COMPLETE keyword=" + searchRequest.getKeyword()
                + ", unionItems=" + searched.getResultCount()
                + ", orders=" + orders.getOrders().size()
                + ", mallItems=" + mallSearched.getResultCount()
                + ", detailTitle=" + detail.getTitle());
    }
}
