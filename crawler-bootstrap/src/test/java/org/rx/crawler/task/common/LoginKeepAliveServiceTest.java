package org.rx.crawler.task.common;

import org.junit.jupiter.api.Test;
import org.rx.crawler.config.AppConfig;
import org.rx.crawler.service.Browser;
import org.rx.crawler.task.price.PriceCodes;
import org.rx.crawler.task.price.ProductVisitBudget;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class LoginKeepAliveServiceTest {
    @Test void tbChallengeFailureIsUnhealthyAndUsesTheSelectedKeepAliveUrlForRecovery() {
        var entry = mock(CrawlEntryService.class);
        var service = new LoginKeepAliveService(new AppConfig(), null, entry);
        var handler = mock(org.rx.crawler.task.tb.SliderVerifyHandler.class);
        var browser = mock(org.rx.crawler.service.Browser.class);
        ReflectionTestUtils.setField(service, "tbSliderVerifyHandler", handler);
        when(handler.isSliderVerifyPage(browser)).thenReturn(true);
        String target = "https://pub.alimama.com/portal/v2/union-lab.htm?pageKey=analysic";
        var result = new LoginKeepAliveResult();
        assertFalse(service.clearTbSlider(browser, result, "tbLoginKeepAlive", "common", target, 30, 30));
        assertFalse(result.isHealthy());
        assertEquals(CustomCrawlStatus.PAGE_CHANGED, result.getStatus());
        verify(handler).checkAndHandle(eq(browser), eq("keepalive-tb-slider"), eq(5), anyLong(), isNull(), eq(target));
        verify(entry).notifySliderFailed(argThat(context -> target.equals(context.getInitialUrl())));
    }
    @Test
    public void jdHealthShouldDetectLoginUrl() {
        LoginKeepAliveService service = new LoginKeepAliveService(new AppConfig(), null, null);

        assertTrue(service.isLoginUnhealthy("jd", "https://union.jd.com/index?returnUrl=https%3A%2F%2Funion.jd.com%2Foverview", ""));
        assertTrue(service.isLoginUnhealthy("jd", "https://passport.jd.com/new/login.aspx", ""));
        assertFalse(service.isLoginUnhealthy("jd", "https://union.jd.com/overview", "京东联盟 我要推广 订单"));
    }

    @Test
    public void tbHealthShouldDetectLoginUrl() {
        LoginKeepAliveService service = new LoginKeepAliveService(new AppConfig(), null, null);

        assertTrue(service.isLoginUnhealthy("tb", "https://pub.alimama.com/portal/v2/home/plus/index.htm/_____tmd_____/page/login_jump", ""));
        assertTrue(service.isLoginUnhealthy("tb", "https://login.taobao.com/havanaone/login/login.htm", ""));
        assertFalse(service.isLoginUnhealthy("tb", "https://pub.alimama.com/portal/v2/home/plus/index.htm", "阿里妈妈 淘宝联盟 选品广场"));
        assertTrue(service.isLoginUnhealthy("tb", "https://pub.alimama.com/?forward=example", "确认登录 快速进入"));
    }

    @Test
    public void timeRangeShouldDetermineIfKeepAliveRuns() {
        LoginKeepAliveService service = new LoginKeepAliveService(new AppConfig(), null, null);

        // Case 1: Neither configured -> Should return true
        AppConfig.LoginKeepAliveConfig config1 = new AppConfig.LoginKeepAliveConfig();
        config1.setStartTime(null);
        config1.setEndTime(null);
        assertTrue(service.isInKeepAliveTimeRange(config1));

        // Case 2: Only startTime configured -> Should return true
        AppConfig.LoginKeepAliveConfig config2 = new AppConfig.LoginKeepAliveConfig();
        config2.setStartTime("08:00");
        config2.setEndTime(null);
        assertTrue(service.isInKeepAliveTimeRange(config2));

        // Case 3: Both configured and now is within range
        AppConfig.LoginKeepAliveConfig config3 = new AppConfig.LoginKeepAliveConfig();
        java.time.LocalTime now = java.time.LocalTime.now();
        java.time.LocalTime start = now.minusHours(1);
        java.time.LocalTime end = now.plusHours(1);
        config3.setStartTime(start.toString().substring(0, 5));
        config3.setEndTime(end.toString().substring(0, 5));
        assertTrue(service.isInKeepAliveTimeRange(config3));

        // Case 4: Both configured and now is outside range
        AppConfig.LoginKeepAliveConfig config4 = new AppConfig.LoginKeepAliveConfig();
        java.time.LocalTime start2 = now.plusHours(1);
        java.time.LocalTime end2 = now.plusHours(2);
        config4.setStartTime(start2.toString().substring(0, 5));
        config4.setEndTime(end2.toString().substring(0, 5));
        
        // Wait, if now is e.g. 23:30, now.plusHours(1) will cross midnight and be 00:30, which would wrap.
        // To prevent test flakiness due to midnight wrapping during current time:
        if (now.getHour() < 22) {
            assertFalse(service.isInKeepAliveTimeRange(config4));
        }
    }

    @Test
    public void pickUrlsReturnsConfiguredNumberOfDistinctPagesInRandomOrder() {
        AppConfig config = new AppConfig();
        LoginKeepAliveService service = new LoginKeepAliveService(config, null, null);
        assertEquals(3, service.urlsPerRun());
        config.getCustom().getLoginKeepAlive().setUrlsPerRun(3);
        List<String> urls = List.of("a", "b", "c", "d", "e", "a");
        Set<String> firstPages = new HashSet<>();
        Set<List<String>> orders = new HashSet<>();
        for (int i = 0; i < 40; i++) {
            List<String> picked = service.pickUrls(urls);
            assertEquals(3, picked.size());
            assertEquals(3, new HashSet<>(picked).size());
            assertTrue(urls.containsAll(picked));
            firstPages.add(picked.get(0));
            orders.add(picked);
        }
        assertTrue(firstPages.size() > 1, "first page should vary between runs");
        assertTrue(orders.size() > 1, "visiting order should vary between runs");
        // 候选不足时全部访问
        assertEquals(2, service.pickUrls(List.of("x", "y")).size());
        // 配置无效时退回 1 个
        config.getCustom().getLoginKeepAlive().setUrlsPerRun(0);
        assertEquals(1, service.urlsPerRun());
        assertEquals(1, service.pickUrls(urls).size());
        assertThrows(IllegalStateException.class, () -> service.pickUrls(List.of()));
    }

    @Test
    public void visitPagesOpensEverySelectedPageWithHumanPausesWhileHealthy() throws Exception {
        CrawlEntryService entry = mock(CrawlEntryService.class);
        LoginKeepAliveService service = spy(new LoginKeepAliveService(new AppConfig(), null, entry));
        ProductVisitBudget budget = mock(ProductVisitBudget.class);
        ReflectionTestUtils.setField(service, "visitBudget", budget);
        Browser browser = mock(Browser.class);
        List<String> urls = List.of("https://union.jd.com/entire", "https://union.jd.com/order", "https://union.jd.com/overview");
        when(browser.getCurrentUrl()).thenReturn(urls.get(0), urls.get(1), urls.get(2));
        doNothing().when(service).humanDwell(any(), anyString());
        LoginKeepAliveResult result = new LoginKeepAliveResult();
        BrowserProfileManager.ProfileLease lease = mock(BrowserProfileManager.ProfileLease.class);
        service.visitPages(browser, "jd", "jdLoginKeepAlive", "common", urls, 30, 30, result, lease);
        assertTrue(result.isHealthy());
        assertEquals(CustomCrawlStatus.SUCCESS, result.getStatus());
        assertEquals("Login keep-alive healthy", result.getMessage());
        assertEquals(urls, result.getCheckedUrls());
        assertEquals(urls.get(2), result.getCurrentUrl());
        for (String url : urls) {
            verify(browser).navigateUrl(eq(url), eq(Browser.BODY_SELECTOR), eq(60));
        }
        // 两个页面之间的停顿各一次，最后一页之后不停；每个额外页面占一次访问预算
        verify(service, times(2)).humanDwell(eq(browser), eq("jd-keepalive"));
        verify(budget, times(2)).reserve(eq(PriceCodes.platform("jd")), anyBoolean());
        verify(lease, never()).keepOpen(anyLong());
        verify(entry, never()).notifyLoginRequired(any());
    }

    @Test
    public void visitPagesStopsAndKeepsBrowserOpenWhenALaterPageHitsTheLoginWall() throws Exception {
        CrawlEntryService entry = mock(CrawlEntryService.class);
        LoginKeepAliveService service = spy(new LoginKeepAliveService(new AppConfig(), null, entry));
        ProductVisitBudget budget = mock(ProductVisitBudget.class);
        ReflectionTestUtils.setField(service, "visitBudget", budget);
        Browser browser = mock(Browser.class);
        List<String> urls = List.of("https://union.jd.com/entire", "https://union.jd.com/order", "https://union.jd.com/overview");
        String loginWall = "https://union.jd.com/index?returnUrl=https%3A%2F%2Funion.jd.com%2Forder";
        when(browser.getCurrentUrl()).thenReturn(urls.get(0), loginWall);
        doReturn(false).when(service).tryJdPasswordLogin(browser);
        doNothing().when(service).humanDwell(any(), anyString());
        BrowserProfileManager.ProfileLease lease = mock(BrowserProfileManager.ProfileLease.class);
        LoginKeepAliveResult result = new LoginKeepAliveResult();
        service.visitPages(browser, "jd", "jdLoginKeepAlive", "common", urls, 30, 180, result, lease);
        assertFalse(result.isHealthy());
        assertTrue(result.isLoginRequired());
        assertEquals(CustomCrawlStatus.LOGIN_REQUIRED, result.getStatus());
        assertEquals(urls.subList(0, 2), result.getCheckedUrls());
        verify(browser, never()).navigateUrl(eq(urls.get(2)), any(), anyInt());
        verify(lease).keepOpen(180);
        verify(service, times(1)).humanDwell(any(), anyString());
        verify(entry).notifyLoginRequired(argThat(context -> "jdLoginKeepAlive".equals(context.getTaskType())
                && urls.get(1).equals(context.getInitialUrl())));
    }

    @Test
    public void visitPagesStopsAfterPasswordLoginRecoversTheSession() throws Exception {
        CrawlEntryService entry = mock(CrawlEntryService.class);
        LoginKeepAliveService service = spy(new LoginKeepAliveService(new AppConfig(), null, entry));
        Browser browser = mock(Browser.class);
        List<String> urls = List.of("https://union.jd.com/entire", "https://union.jd.com/order", "https://union.jd.com/overview");
        String loginWall = "https://union.jd.com/index?returnUrl=https%3A%2F%2Funion.jd.com%2Fentire";
        when(browser.getCurrentUrl()).thenReturn(loginWall, urls.get(0));
        doReturn(true).when(service).tryJdPasswordLogin(browser);
        BrowserProfileManager.ProfileLease lease = mock(BrowserProfileManager.ProfileLease.class);
        LoginKeepAliveResult result = new LoginKeepAliveResult();
        service.visitPages(browser, "jd", "jdLoginKeepAlive", "common", urls, 30, 180, result, lease);
        assertTrue(result.isHealthy());
        assertFalse(result.isLoginRequired());
        assertEquals(CustomCrawlStatus.SUCCESS, result.getStatus());
        assertEquals("Login keep-alive recovered by password login", result.getMessage());
        assertEquals(List.of(urls.get(0)), result.getCheckedUrls());
        assertEquals(Boolean.TRUE, result.getDiagnostics().get("passwordLoginCompleted"));
        verify(browser, never()).navigateUrl(eq(urls.get(1)), any(), anyInt());
        verify(lease, never()).keepOpen(anyLong());
        verify(entry, never()).notifyLoginRequired(any());
    }

    @Test
    public void visitPagesStopsAndKeepsBrowserOpenWhenTbSliderFailsOnALaterPage() throws Exception {
        CrawlEntryService entry = mock(CrawlEntryService.class);
        LoginKeepAliveService service = spy(new LoginKeepAliveService(new AppConfig(), null, entry));
        org.rx.crawler.task.tb.SliderVerifyHandler handler = mock(org.rx.crawler.task.tb.SliderVerifyHandler.class);
        ReflectionTestUtils.setField(service, "tbSliderVerifyHandler", handler);
        Browser browser = mock(Browser.class);
        List<String> urls = List.of("https://pub.alimama.com/", "https://pub.alimama.com/portal/v2/tool/links/page/home/index.htm", "https://pub.alimama.com/portal/v2/home");
        when(browser.getCurrentUrl()).thenReturn(urls.get(0), urls.get(1), urls.get(2));
        when(handler.isSliderVerifyPage(browser)).thenReturn(false, true);
        doNothing().when(service).humanDwell(any(), anyString());
        BrowserProfileManager.ProfileLease lease = mock(BrowserProfileManager.ProfileLease.class);
        LoginKeepAliveResult result = new LoginKeepAliveResult();
        service.visitPages(browser, "tb", "tbLoginKeepAlive", "common", urls, 30, 60, result, lease);
        assertFalse(result.isHealthy());
        assertEquals(CustomCrawlStatus.PAGE_CHANGED, result.getStatus());
        assertEquals(urls.subList(0, 2), result.getCheckedUrls());
        verify(handler).checkAndHandle(eq(browser), eq("keepalive-tb-slider"), eq(5), anyLong(), isNull(), eq(urls.get(1)));
        verify(browser, never()).navigateUrl(eq(urls.get(2)), any(), anyInt());
        verify(lease).keepOpen(60);
        verify(entry).notifySliderFailed(argThat(context -> urls.get(1).equals(context.getInitialUrl())));
    }

    @Test
    public void visitPagesStopsEarlyAndStaysHealthyWhenTheVisitBudgetRefusesTheNextPage() throws Exception {
        CrawlEntryService entry = mock(CrawlEntryService.class);
        LoginKeepAliveService service = spy(new LoginKeepAliveService(new AppConfig(), null, entry));
        ProductVisitBudget budget = mock(ProductVisitBudget.class);
        ReflectionTestUtils.setField(service, "visitBudget", budget);
        Browser browser = mock(Browser.class);
        List<String> urls = List.of("https://union.jd.com/entire", "https://union.jd.com/order", "https://union.jd.com/overview");
        when(browser.getCurrentUrl()).thenReturn(urls.get(0), urls.get(1));
        doNothing().when(service).humanDwell(any(), anyString());
        doThrow(new TaskApiException(429, "DAILY_VISIT_LIMIT", "DAILY_VISIT_LIMIT"))
                .when(budget).reserve(anyInt(), anyBoolean());
        BrowserProfileManager.ProfileLease lease = mock(BrowserProfileManager.ProfileLease.class);
        LoginKeepAliveResult result = new LoginKeepAliveResult();
        service.visitPages(browser, "jd", "jdLoginKeepAlive", "common", urls, 30, 180, result, lease);
        assertTrue(result.isHealthy());
        assertFalse(result.isLoginRequired());
        assertEquals(CustomCrawlStatus.SUCCESS, result.getStatus());
        assertEquals("Login keep-alive healthy, stopped early on visit budget", result.getMessage());
        assertEquals(List.of(urls.get(0)), result.getCheckedUrls());
        assertEquals("VISIT_BUDGET", result.getDiagnostics().get("stoppedEarly"));
        // 第 1 页之后照常停顿一次，然后才发现第 2 页没有名额
        verify(service, times(1)).humanDwell(any(), anyString());
        verify(browser, never()).navigateUrl(eq(urls.get(2)), any(), anyInt());
        verify(lease, never()).keepOpen(anyLong());
        verify(entry, never()).notifyLoginRequired(any());
    }

    private LoginKeepAliveService scheduledService(BrowserOwnerExecutor owner) {
        AppConfig config = new AppConfig();
        config.getCustom().getLoginKeepAlive().setEnabled(true);
        config.getCustom().getLoginKeepAlive().setJdEnabled(true);
        config.getCustom().getLoginKeepAlive().setTbEnabled(false);
        config.getCustom().getLoginKeepAlive().setStartTime(null);
        config.getCustom().getLoginKeepAlive().setEndTime(null);
        LoginKeepAliveService service = spy(new LoginKeepAliveService(config, null, null));
        ReflectionTestUtils.setField(service, "ownerExecutor", owner);
        return service;
    }

    @Test
    void scheduledCheckReturnsWhileOwnerBusyAndDeduplicatesPendingChecks() throws Exception {
        BrowserOwnerExecutor owner = new BrowserOwnerExecutor();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        LoginKeepAliveService service = scheduledService(owner);
        doReturn(new LoginKeepAliveResult()).when(service).checkJd();
        try {
            owner.execute(() -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
                service.scheduledKeepAlive();
                service.scheduledKeepAlive();
            });
            verify(service, never()).checkJd();
            assertEquals(2, owner.getPendingCount());
            release.countDown();
            owner.call(() -> null);
            verify(service, times(1)).checkJd();
        } finally { release.countDown(); owner.shutdown(); }
    }

    @Test
    void scheduledFailureClearsDeduplicationFlag() {
        BrowserOwnerExecutor owner = new BrowserOwnerExecutor();
        LoginKeepAliveService service = scheduledService(owner);
        doThrow(new IllegalStateException("simulated failure"))
                .doReturn(new LoginKeepAliveResult()).when(service).checkJd();
        try {
            service.scheduledKeepAlive();
            owner.call(() -> null);
            service.scheduledKeepAlive();
            owner.call(() -> null);
            verify(service, times(2)).checkJd();
        } finally { owner.shutdown(); }
    }

    @Test
    void queuedKeepAliveRechecksExecutionGateBeforeOpeningBrowser() throws Exception {
        BrowserOwnerExecutor owner = new BrowserOwnerExecutor();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        LoginKeepAliveService service = scheduledService(owner);
        java.util.concurrent.atomic.AtomicBoolean gate = new java.util.concurrent.atomic.AtomicBoolean(true);
        service.setExecutionGate(gate::get);
        doReturn(new LoginKeepAliveResult()).when(service).checkJd();
        try {
            owner.execute(() -> {
                entered.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            service.scheduledKeepAlive();
            gate.set(false);
            release.countDown();
            owner.call(() -> null);
            verify(service, never()).checkJd();
        } finally { release.countDown(); owner.shutdown(); }
    }
}
