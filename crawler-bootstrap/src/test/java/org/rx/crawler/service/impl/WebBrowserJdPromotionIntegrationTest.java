package org.rx.crawler.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.rx.crawler.config.AppConfig;
import org.rx.crawler.task.common.BrowserPreflightService;
import org.rx.crawler.task.common.BrowserProfileManager;
import org.rx.crawler.task.common.CrawlEntryService;
import org.rx.crawler.task.common.ProductInfoDto;
import org.rx.crawler.task.jd.JdUnionConfig;
import org.rx.crawler.task.jd.JdUnionProductItem;
import org.rx.crawler.task.jd.JdUnionPromotionTask;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Installed visible Chrome; inline local modal fixture and no external requests. */
@EnabledIfSystemProperty(named = "browser.jd.promotion.integration", matches = "true")
class WebBrowserJdPromotionIntegrationTest {
    @TempDir Path profile;

    @Test
    void rateLimitedSearchUsesThreeSpacedNativeClicksAndStopsWhenResultsArrive() throws Exception {
        try (Playwright playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             BrowserContext context = playwright.chromium().launchPersistentContext(profile,
                     new BrowserType.LaunchPersistentContextOptions().setChannel("chrome").setHeadless(false))) {
            Page page = context.pages().getFirst();
            page.setContent("""
                    <div><input data-rx-jd-search-input="1" value="100256373049"><button id="search">搜索全部商品</button></div>
                    <div id="result">访问频繁，请稍后重试 抱歉，没有找到相关商品</div>
                    <script>window.clickTimes=[];document.querySelector('#search').onclick=function(event){
                    if(!event.isTrusted)throw new Error('Synthetic search click');
                    window.clickTimes.push(Date.now());
                    if(window.clickTimes.length===3)setTimeout(()=>document.querySelector('#result').textContent='所有结果 共1件商品 100256373049',200);
                    };</script>
                    """);
            WebBrowser browser = mock(WebBrowser.class, CALLS_REAL_METHODS);
            WebBrowserConfig settings = new WebBrowserConfig();
            settings.setHumanActionMinDelayMillis(0); settings.setHumanActionMaxDelayMillis(0);
            settings.setOperationRandomMinDelayMillis(0); settings.setOperationRandomMaxDelayMillis(0);
            settings.setMouseMoveMinSteps(1); settings.setMouseMoveMaxSteps(1);
            ReflectionTestUtils.setField(browser, "page", page);
            ReflectionTestUtils.setField(browser, "config", settings);
            ReflectionTestUtils.setField(browser, "injectedScript", ConcurrentHashMap.<String>newKeySet());
            AppConfig config = new AppConfig(); config.getCustom().setDebugEnabled(true);
            JdUnionPromotionTask task = new JdUnionPromotionTask(config, new BrowserProfileManager(config),
                    new CrawlEntryService(new BrowserPreflightService()), new ObjectMapper());
            var result = new org.rx.crawler.task.common.PromotionUrlResult();
            String body = ReflectionTestUtils.invokeMethod(task, "waitPromotionSearchResult", browser,
                    config.getCustom().getJdUnion(), "100256373049", result);
            assertTrue(body.contains("共1件商品"));
            assertEquals(3, result.getDiagnostics().get("searchRateLimitRetryCount"));
            assertEquals(3, ((Number) page.evaluate("clickTimes.length")).intValue());
            assertEquals(true, page.evaluate("clickTimes.slice(1).every((t,i)=>t-clickTimes[i]>=3000)"));
        }
    }

    @Test
    void promotionEntryClicksTheButtonInsteadOfTheTwoButtonContainer() throws Exception {
        try (Playwright playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             BrowserContext context = playwright.chromium().launchPersistentContext(profile,
                     new BrowserType.LaunchPersistentContextOptions().setChannel("chrome").setHeadless(false))) {
            Page page = context.pages().getFirst();
            page.setContent("""
                    <style>#card{margin:30px;width:600px}#actions{display:flex;gap:80px;width:500px}
                    button{padding:12px}#dialog{display:none}</style>
                    <div id="app"><aside><div class="el-submenu__title"><span class="bolder">我要推广</span></div></aside>
                    <div id="card" class="card search-card"><a href="https://item.jd.com/100256373049.html">矿泉水</a><p>佣金 1%</p>
                      <div id="actions"><button id="promote" onclick="document.querySelector('#dialog').style.display='block'">我要推广</button>
                        <button id="one-click">一键领链</button></div></div>
                    <div id="dialog" class="el-dialog">生成推广链接 所属导购媒体</div></div>
                    """);
            WebBrowser browser = mock(WebBrowser.class, CALLS_REAL_METHODS);
            WebBrowserConfig settings = new WebBrowserConfig();
            settings.setHumanActionMinDelayMillis(0); settings.setHumanActionMaxDelayMillis(0);
            settings.setOperationRandomMinDelayMillis(0); settings.setOperationRandomMaxDelayMillis(0);
            settings.setMouseMoveMinSteps(1); settings.setMouseMoveMaxSteps(1);
            ReflectionTestUtils.setField(browser, "page", page);
            ReflectionTestUtils.setField(browser, "config", settings);
            ReflectionTestUtils.setField(browser, "injectedScript", ConcurrentHashMap.<String>newKeySet());
            AppConfig config = new AppConfig();
            JdUnionPromotionTask task = new JdUnionPromotionTask(config, new BrowserProfileManager(config),
                    new CrawlEntryService(new BrowserPreflightService()), new ObjectMapper());
            String kind = ReflectionTestUtils.invokeMethod(task, "locateAndClickPrimaryPromoteButton", browser, "100256373049");
            assertEquals("promote", page.locator("[data-rx-jd-primary-promote='1']").getAttribute("id"));
            assertEquals("我要推广", kind);
            assertTrue(page.locator("#dialog").isVisible());
            assertEquals("settings", ReflectionTestUtils.invokeMethod(task, "waitPromotionDialog", browser,
                    config.getCustom().getJdUnion()));
            page.setContent("""
                    <style>.el-dialog{padding:20px}.el-select{display:inline-block}.el-select-dropdown__item{padding:8px;width:100px}</style>
                    <div class="el-dialog">生成推广链接<div><label>所属导购媒体</label>
                    <span class="el-select"><input id="media" readonly value="请选择导购媒体" onclick="window.opens=(window.opens||0)+1;setTimeout(()=>document.querySelector('.el-select-dropdown').style.display='block',500)"></span></div></div>
                    <ul class="el-select-dropdown" style="display:none"><li class="el-select-dropdown__item" onclick="document.querySelector('#media').value='wx';this.parentElement.style.display='none'">wx</li></ul>
                    """);
            assertTrue((Boolean) ReflectionTestUtils.invokeMethod(task, "selectGuideMedia", browser, "wx",
                    config.getCustom().getJdUnion()), () -> page.content());
            assertEquals("wx", page.locator("#media").inputValue());
            assertEquals(1, ((Number) page.evaluate("window.opens")).intValue());
            page.setContent("""
                    <div class="el-dialog"><h2>生成推广链接</h2><div id="pending"></div></div>
                    <script>setTimeout(()=>document.querySelector('#pending').innerHTML='<button>获取推广链接</button>',250)</script>
                    """);
            assertEquals("settings", ReflectionTestUtils.invokeMethod(task, "waitPromotionDialog", browser,
                    config.getCustom().getJdUnion()));
            page.setContent("<div class='el-dialog'><h2>生成推广链接</h2><button role='tab'>短链接</button><button role='tab'>京口令</button></div>");
            assertEquals("output", ReflectionTestUtils.invokeMethod(task, "waitPromotionDialog", browser,
                    config.getCustom().getJdUnion()));
            page.setContent("""
                    <div id="card" class="card search-card">佣金 1%<a href="https://item.jd.com/100256373049.html">矿泉水</a>
                    <button onclick="document.querySelector('.el-dialog').style.display='block'">一键领链</button></div>
                    <div class="el-dialog" style="display:none">生成推广链接<button>获取推广链接</button></div>
                    """);
            assertEquals("一键领链", ReflectionTestUtils.invokeMethod(task, "locateAndClickPrimaryPromoteButton", browser, "100256373049"));
            assertEquals("settings", ReflectionTestUtils.invokeMethod(task, "waitPromotionDialog", browser,
                    config.getCustom().getJdUnion()));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void nativeTabsReturnShortLinkAndTheEntireShortCommandInsteadOfTheLongCommand() throws Exception {
        try (Playwright playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             BrowserContext context = playwright.chromium().launchPersistentContext(profile,
                     new BrowserType.LaunchPersistentContextOptions().setChannel("chrome").setHeadless(false))) {
            context.route("**/*", route -> route.fulfill(new Route.FulfillOptions().setStatus(404).setBody("local fixture only")));
            Page page = context.pages().getFirst();
            page.setContent("""
                    <style>body{font:18px sans-serif}.el-dialog{padding:30px;width:700px}textarea{display:block;width:500px;height:70px}button{padding:12px;margin:10px}</style>
                    <div class="el-dialog" role="dialog"><h2>生成推广链接</h2>
                    <a href="https://example.invalid/help">京口令</a>
                    <button role="tab" id="short-tab" onclick="document.querySelector('#links').style.display='block';document.querySelector('#commands').style.display='none';this.dataset.clicked='yes'">短链接</button>
                    <button role="tab" id="command-tab" onclick="document.querySelector('#commands').style.display='block';document.querySelector('#links').style.display='none';this.dataset.clicked='yes'">京口令</button>
                    <section id="links">
                      <div><label>优惠券链接</label><textarea readonly>https://u.jd.com/local-coupon</textarea></div>
                      <div><label>推广链接</label><textarea readonly>https://u.jd.com/local-short</textarea></div>
                    </section>
                    <section id="commands" style="display:none">
                      <div><label>长口令</label><textarea readonly>京东好物商品名称分享长文案 ! LONGcommand! ZH1000</textarea><button>复制</button></div>
                      <div><label>短口令</label><textarea readonly>! Z7V8shortCommand! ZH9112</textarea><button>复制</button></div>
                    </section></div>
                    """);
            WebBrowser browser = mock(WebBrowser.class, CALLS_REAL_METHODS);
            WebBrowserConfig browserConfig = new WebBrowserConfig();
            browserConfig.setHumanActionMinDelayMillis(0); browserConfig.setHumanActionMaxDelayMillis(0);
            browserConfig.setOperationRandomMinDelayMillis(0); browserConfig.setOperationRandomMaxDelayMillis(0);
            browserConfig.setMouseMoveMinSteps(1); browserConfig.setMouseMoveMaxSteps(1);
            ReflectionTestUtils.setField(browser, "page", page);
            ReflectionTestUtils.setField(browser, "config", browserConfig);
            ReflectionTestUtils.setField(browser, "injectedScript", ConcurrentHashMap.<String>newKeySet());
            AppConfig config = new AppConfig();
            JdUnionPromotionTask task = new JdUnionPromotionTask(config, new BrowserProfileManager(config),
                    new CrawlEntryService(new BrowserPreflightService()), new ObjectMapper());
            Method read = JdUnionPromotionTask.class.getDeclaredMethod("readPromotionOutputs", org.rx.crawler.service.Browser.class, JdUnionConfig.class);
            read.setAccessible(true);
            Map<String, String> output = (Map<String, String>) read.invoke(task, browser, config.getCustom().getJdUnion());
            assertEquals("https://u.jd.com/local-coupon", output.get("shortUrl"));
            assertEquals("https://u.jd.com/local-short", output.get("identityPromotionUrl"));
            assertEquals("! Z7V8shortCommand! ZH9112", output.get("promotionToken"));
            assertFalse(output.get("promotionToken").contains("LONGcommand"));
            assertFalse(output.get("promotionToken").contains("复制"));
            assertEquals("yes", page.locator("#short-tab").getAttribute("data-clicked"));
            assertEquals("yes", page.locator("#command-tab").getAttribute("data-clicked"));
            assertEquals(1, context.pages().size());
            assertEquals("about:blank", page.url());
            page.setContent("""
                    <style>body{font:16px sans-serif}.el-dialog{padding:24px;width:640px}label{display:inline-block;margin:8px}
                    .el-radio__input{display:inline-block;position:relative}.el-radio__inner{display:inline-block;width:16px;height:16px;border:1px solid}
                    input[type=radio]{position:absolute;opacity:0;width:0;height:0}</style>
                    <div class="el-dialog" role="dialog"><h2>生成推广链接</h2>
                    <label class="el-radio is-checked"><input type="radio" name="type" checked><span class="el-radio__label">网站推广</span></label>
                    <label class="el-radio" id="guide-radio"><span class="el-radio__input"><span class="el-radio__inner"></span><input type="radio" name="type"></span><span class="el-radio__label">导购媒体推广</span></label>
                    <div id="site">所属网站</div>
                    <div id="guide" style="display:none">所属导购媒体</div>
                    </div>
                    <script>
                    document.querySelectorAll('label.el-radio').forEach(function(label){
                      label.querySelector('input').addEventListener('change', function(event){
                        if(!event.isTrusted)throw new Error('Synthetic radio interaction');
                        document.querySelectorAll('label.el-radio').forEach(function(item){item.classList.remove('is-checked');});
                        label.classList.add('is-checked');
                        var guide=label.id==='guide-radio';
                        document.getElementById('guide').style.display=guide?'block':'none';
                        document.getElementById('site').style.display=guide?'none':'block';
                      });
                    });
                    </script>
                    """);
            assertTrue((Boolean) ReflectionTestUtils.invokeMethod(task, "selectDialogRadio", browser, "导购媒体推广"));
            assertTrue(page.locator("#guide-radio").getAttribute("class").contains("is-checked"));
            assertEquals("block", page.locator("#guide").evaluate("el => getComputedStyle(el).display"));
            assertFalse((Boolean) ReflectionTestUtils.invokeMethod(task, "selectDialogRadio", browser, "不存在的类型"));
            page.setContent("""
                    <div class="el-dialog"><div><label>推广短链接</label><input value="https://u.jd.com/only-product"></div></div>
                    <div class="el-dialog" style="display:none"><div><label>优惠券链接</label><input value="https://u.jd.com/stale"></div></div>
                    """);
            Map<String,String> onlyProduct=ReflectionTestUtils.invokeMethod(task,"readPromotionShortLinks",browser);
            assertEquals("https://u.jd.com/only-product",onlyProduct.get("productUrl"));
            assertFalse(onlyProduct.containsKey("couponUrl"));
        }
    }

    @Test
    void productInfoAndSearchCardsReadTheShopNameFromTheCardShopRow() throws Exception {
        try (Playwright playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             BrowserContext context = playwright.chromium().launchPersistentContext(profile,
                     new BrowserType.LaunchPersistentContextOptions().setChannel("chrome").setHeadless(false))) {
            context.route("**/*", route -> route.fulfill(new Route.FulfillOptions().setStatus(404).setBody("local fixture only")));
            Page page = context.pages().getFirst();
            WebBrowser browser = mock(WebBrowser.class, CALLS_REAL_METHODS);
            WebBrowserConfig settings = new WebBrowserConfig();
            settings.setHumanActionMinDelayMillis(0); settings.setHumanActionMaxDelayMillis(0);
            settings.setOperationRandomMinDelayMillis(0); settings.setOperationRandomMaxDelayMillis(0);
            settings.setMouseMoveMinSteps(1); settings.setMouseMoveMaxSteps(1);
            ReflectionTestUtils.setField(browser, "page", page);
            ReflectionTestUtils.setField(browser, "config", settings);
            ReflectionTestUtils.setField(browser, "injectedScript", ConcurrentHashMap.<String>newKeySet());
            AppConfig config = new AppConfig();
            JdUnionPromotionTask task = new JdUnionPromotionTask(config, new BrowserProfileManager(config),
                    new CrawlEntryService(new BrowserPreflightService()), new ObjectMapper());
            // Same shape as the Union page's Card component: under the price and the tags comes a shop row that
            // carries the shop name in its title attribute and in the link text, next to the promote buttons.
            String buttons = "<div><button class=\"el-button card-button\">我要推广</button>"
                    + "<button class=\"el-button card-button fr\">一键领链</button></div>";
            String card = """
                    <style>body{font:14px sans-serif;margin:0}#app{display:flex}aside{width:200px;padding:20px}
                    .card.search-card{margin:30px;width:600px;min-height:400px}
                    .imgbox{display:block;width:520px;height:220px;background:#eee}
                    .shop-detail{display:flex;justify-content:space-between;align-items:center;padding:8px 0}
                    .card-button{padding:8px 14px}</style>
                    <div id="app"><aside><div class="el-submenu__title"><span class="bolder">我要推广</span></div></aside>
                    <div class="card-box"><div class="card search-card">
                      <a class="imgbox" href="https://item.jd.com/100010923570.html" target="_blank">
                        <img class="goods-img" width="520" height="220" src="data:image/gif;base64,R0lGODlhAQABAAAAACw="></a>
                      <p class="two"><a href="https://item.jd.com/100010923570.html" target="_blank"
                        title="易下开塞露（含甘油）20ml*10支/盒 便秘孕妇儿童老人 润肠通便肠道健康">易下开塞露（含甘油）20ml*10支/盒 便秘孕妇儿童老人 润肠通便肠道健康</a></p>
                      <p class="three clearfix"><span class="real-price"><span class="price-text">到手价</span>￥8.9</span></p>
                      <div class="sku-tag-list"><span>佣金比例2.3%</span></div>
                      <!--SHOP_ROW-->
                    </div></div></div>
                    """;
            String[][] cases = {
                    // shopId present: the name is a router-link
                    {"京东大药房", "<div class=\"shop-detail\" title=\"京东大药房\"><span class=\"left\"><i class=\"el-icon-goods\"></i>"
                            + "<a href=\"#/proManager/shopPromotionDetail?shopId=1&amp;shopName=京东大药房\">京东大药房</a></span>"
                            + buttons + "</div>"},
                    // no title attribute: read the text on the left
                    {"京东自营", "<div class=\"shop-detail\"><span class=\"left\"><i class=\"el-icon-goods\"></i>"
                            + "<span>京东自营</span></span>" + buttons + "</div>"},
                    // the page's own placeholder when the interface gives no shop name is not a shop
                    {"", "<div class=\"shop-detail\"><span class=\"left\"><i class=\"el-icon-goods\"></i>"
                            + "<span>京东好货</span></span>" + buttons + "</div>"},
                    // a card without the shop row keeps the old shop-name keyword rule
                    {"KANS韩束京东自营旗舰店", "<span>KANS韩束京东自营旗舰店</span>" + buttons}
            };
            for (String[] expected : cases) {
                page.setContent(card.replace("<!--SHOP_ROW-->", expected[1]));
                ProductInfoDto info = ReflectionTestUtils.invokeMethod(task, "readProductInfo", browser, "100010923570");
                assertNotNull(info, () -> page.content());
                assertEquals(expected[0], info.getStoreName(), () -> page.content());
                assertEquals("https://item.jd.com/100010923570.html", info.getProductLink());
                assertEquals("8.9", info.getPrice());
                assertEquals("2.3%", info.getCommissionRate());
                List<JdUnionProductItem> items = ReflectionTestUtils.invokeMethod(task, "readPromotionCards", browser, 5);
                assertEquals(1, items.size());
                assertEquals(expected[0], items.get(0).getStoreName());
            }
        }
    }
}
